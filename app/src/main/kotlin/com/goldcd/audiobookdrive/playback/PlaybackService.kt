package com.goldcd.audiobookdrive.playback

import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.CommandButton
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.goldcd.audiobookdrive.AudiobookDriveApp
import com.goldcd.audiobookdrive.MainActivity
import com.goldcd.audiobookdrive.data.LibraryRepository
import com.goldcd.audiobookdrive.data.RemotePositionSyncPolicy
import com.goldcd.audiobookdrive.model.AudiobookEntry
import com.goldcd.audiobookdrive.multiformat.BookTimelineMapper
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.guava.future
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

data class LiveServicePlaybackSnapshot(
    val isServiceActive: Boolean = false,
    val activeBookId: String? = null,
    val isPlaying: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val sleepEndEpochMs: Long? = null,
    val sleepEndOfChapter: Boolean = false
)

object PlaybackLiveRegistry {
    private val _snapshot = MutableStateFlow(LiveServicePlaybackSnapshot())
    val snapshot: StateFlow<LiveServicePlaybackSnapshot> = _snapshot.asStateFlow()

    fun update(snapshot: LiveServicePlaybackSnapshot) {
        _snapshot.value = snapshot
    }

    fun clear() {
        _snapshot.value = LiveServicePlaybackSnapshot(isServiceActive = false)
    }
}

/**
 * Foreground Media3 MediaLibraryService providing:
 * - Background M4B audio playback with CONTENT_TYPE_SPEECH (auto-pauses for GPS voice prompts in cars!)
 * - Lock screen, notification shade, home screen widget, and headset button controls
 * - Android Auto browse tree ("Continue Listening" and "Downloaded Books"), search, custom skip buttons,
 *   cross-process `content://` cover artwork URIs, and cold-start `onPlaybackResumption`
 * - Smart Auto-Rewind on resume after pauses and continuous JSON listening position persistence
 */
class PlaybackService : MediaLibraryService() {

    companion object {
        private const val NODE_ROOT = "audiobookdrive_root"
        private const val NODE_CONTINUE = "audiobookdrive_continue"
        private const val NODE_DOWNLOADED = "audiobookdrive_downloaded"
        private const val NODE_EMPTY_HINT = "audiobookdrive_empty_hint"

        // Android Auto content-style constants
        private const val EXTRA_CONTENT_STYLE_SUPPORTED = "android.media.browse.CONTENT_STYLE_SUPPORTED"
        private const val EXTRA_CONTENT_STYLE_BROWSABLE_HINT = "android.media.browse.CONTENT_STYLE_BROWSABLE_HINT"
        private const val EXTRA_CONTENT_STYLE_PLAYABLE_HINT = "android.media.browse.CONTENT_STYLE_PLAYABLE_HINT"
        private const val CONTENT_STYLE_LIST_ITEM_HINT_VALUE = 1

        // Custom SessionCommands shared by Android Auto custom buttons & Home Screen Glance Widgets
        const val CMD_WIDGET_TOGGLE_PLAY = "com.goldcd.audiobookdrive.CMD_WIDGET_TOGGLE_PLAY"
        const val CMD_SKIP_BACK = "com.goldcd.audiobookdrive.CMD_SKIP_BACK"
        const val CMD_SKIP_FORWARD = "com.goldcd.audiobookdrive.CMD_SKIP_FORWARD"
        const val CMD_PREV_CHAPTER = "com.goldcd.audiobookdrive.CMD_PREV_CHAPTER"
        const val CMD_NEXT_CHAPTER = "com.goldcd.audiobookdrive.CMD_NEXT_CHAPTER"
        const val CMD_START_SLEEP_MINUTES = "com.goldcd.audiobookdrive.CMD_START_SLEEP_MINUTES"
        const val CMD_START_SLEEP_EOC = "com.goldcd.audiobookdrive.CMD_START_SLEEP_EOC"
        const val CMD_CANCEL_SLEEP = "com.goldcd.audiobookdrive.CMD_CANCEL_SLEEP"
        const val EXTRA_SLEEP_MINUTES = "sleep_minutes"

        fun computeSmartRewindMs(pausedDurationMs: Long): Long {
            return when {
                pausedDurationMs >= 24 * 3_600_000L -> 20_000L // > 24h -> 20s back
                pausedDurationMs >= 15 * 60_000L -> 10_000L    // > 15m -> 10s back
                pausedDurationMs >= 60_000L -> 3_000L          // > 1m  -> 3s back
                else -> 0L
            }
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var player: ExoPlayer
    private var mediaLibrarySession: MediaLibrarySession? = null
    private var positionSaveJob: Job? = null
    private var sleepJob: Job? = null
    private var activeSleepEndEpochMs: Long? = null
    private var activeSleepEndOfChapter: Boolean = false
    private var sleepEocBookId: String? = null
    private var sleepEocStartChapterIndex: Int = -1
    private var lastPauseTimestampMs: Long = 0L

    private val repository: LibraryRepository
        get() = (application as AudiobookDriveApp).repository

    @OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()

        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
            .build()

        val initialSettings = repository.playerState.value.settings
        player = ExoPlayer.Builder(this)
            .setAudioAttributes(audioAttributes, /* handleAudioFocus = */ true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .setSeekBackIncrementMs(initialSettings.skipBackSec * 1_000L)
            .setSeekForwardIncrementMs(initialSettings.skipForwardSec * 1_000L)
            .build()

        // Enable low-power hardware audio DSP offload when supported by the device SoC
        val offloadPrefs = TrackSelectionParameters.AudioOffloadPreferences.Builder()
            .setAudioOffloadMode(TrackSelectionParameters.AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_ENABLED)
            .build()
        player.trackSelectionParameters = player.trackSelectionParameters
            .buildUpon()
            .setAudioOffloadPreferences(offloadPrefs)
            .build()

        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) {
                    applySmartRewindOnResumeIfNeeded()
                    startPeriodicPositionPersistence()
                    if (activeSleepEndOfChapter) {
                        rescheduleEndOfChapterSleepWatcher()
                    }
                } else {
                    lastPauseTimestampMs = System.currentTimeMillis()
                    stopPeriodicPositionPersistence()
                    saveCurrentPosition(RemotePositionSyncPolicy.IMMEDIATE)
                }
                publishLiveSnapshotAndRefreshWidgets(forceWidgetEvenIfScreenOff = true)
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                val bookId = mediaItem?.mediaId ?: run {
                    lastPauseTimestampMs = 0L
                    return
                }
                if (activeSleepEndOfChapter && bookId != sleepEocBookId) {
                    cancelServiceSleepTimer()
                }
                val savedState = repository.playerState.value.bookStates[bookId]
                lastPauseTimestampMs = if (!player.playWhenReady) {
                    savedState?.lastPlayedEpochMs ?: 0L
                } else {
                    0L
                }
                val targetSpeed = savedState?.playbackSpeed
                    ?: repository.playerState.value.settings.defaultPlaybackSpeed
                if (player.playbackParameters.speed != targetSpeed) {
                    player.playbackParameters = PlaybackParameters(targetSpeed)
                }
                publishLiveSnapshotAndRefreshWidgets(forceWidgetEvenIfScreenOff = true)
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int
            ) {
                if (activeSleepEndOfChapter) {
                    rescheduleEndOfChapterSleepWatcher()
                }
                publishLiveSnapshotAndRefreshWidgets(forceWidgetEvenIfScreenOff = false)
            }

            override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
                if (activeSleepEndOfChapter) {
                    rescheduleEndOfChapterSleepWatcher()
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) {
                    cancelServiceSleepTimer()
                    saveCurrentPosition(RemotePositionSyncPolicy.IMMEDIATE)
                }
                publishLiveSnapshotAndRefreshWidgets(forceWidgetEvenIfScreenOff = true)
            }
        })

        val sessionActivityIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val sessionPlayer = CarChapterForwardingPlayer(player)
        mediaLibrarySession = MediaLibrarySession.Builder(this, sessionPlayer, LibrarySessionCallback())
            .setSessionActivity(sessionActivityIntent)
            .setCustomLayout(buildCarCustomButtons())
            .build()

        observeRepositoryChangesForAutoAndWidgets()
    }

    /**
     * Wraps [ExoPlayer] so car steering-wheel / Bluetooth AVRCP / Android Auto hardware Next &
     * Previous track buttons step safely between chapters (or skip ±30s on single-chapter books)
     * instead of resetting a multi-hour M4B file back to 00:00:00.
     */
    @OptIn(UnstableApi::class)
    private inner class CarChapterForwardingPlayer(wrapped: ExoPlayer) : ForwardingPlayer(wrapped) {

        private fun hasPlayableBook(): Boolean =
            wrappedPlayer.mediaItemCount > 0 || repository.books.value.any { it.isDownloaded }

        override fun getAvailableCommands(): Player.Commands {
            val base = super.getAvailableCommands()
            if (!hasPlayableBook()) return base
            return base.buildUpon()
                .add(Player.COMMAND_SEEK_TO_PREVIOUS)
                .add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                .add(Player.COMMAND_SEEK_TO_NEXT)
                .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                .add(Player.COMMAND_SEEK_BACK)
                .add(Player.COMMAND_SEEK_FORWARD)
                .build()
        }

        override fun isCommandAvailable(command: Int): Boolean {
            return when (command) {
                Player.COMMAND_SEEK_TO_PREVIOUS,
                Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_NEXT,
                Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                Player.COMMAND_SEEK_BACK,
                Player.COMMAND_SEEK_FORWARD -> hasPlayableBook() || super.isCommandAvailable(command)
                else -> super.isCommandAvailable(command)
            }
        }

        override fun getSeekBackIncrement(): Long =
            repository.playerState.value.settings.skipBackSec * 1_000L

        override fun getSeekForwardIncrement(): Long =
            repository.playerState.value.settings.skipForwardSec * 1_000L

        override fun seekBack() {
            val book = ensureActiveBookLoadedInPlayer(applyColdSmartRewind = false) ?: return
            val curPos = BookTimelineMapper.currentAbsoluteBookPositionMs(wrappedPlayer, book)
            seekWithinLoadedBook(curPos - seekBackIncrement, book)
        }

        override fun seekForward() {
            val book = ensureActiveBookLoadedInPlayer(applyColdSmartRewind = false) ?: return
            val curPos = BookTimelineMapper.currentAbsoluteBookPositionMs(wrappedPlayer, book)
            seekWithinLoadedBook(curPos + seekForwardIncrement, book)
        }

        override fun seekToPrevious() {
            stepToPreviousChapterOrSkipBack()
        }

        override fun seekToPreviousMediaItem() {
            stepToPreviousChapterOrSkipBack()
        }

        override fun seekToNext() {
            stepToNextChapterOrSkipForward()
        }

        override fun seekToNextMediaItem() {
            stepToNextChapterOrSkipForward()
        }
    }

    private fun stepToPreviousChapterOrSkipBack() {
        val book = ensureActiveBookLoadedInPlayer(applyColdSmartRewind = false) ?: return
        val settings = repository.playerState.value.settings
        val chapters = book.chapters
        val pos = BookTimelineMapper.currentAbsoluteBookPositionMs(player, book)
        if (chapters.size <= 1) {
            // Single-chapter book: step back by user skip interval instead of wiping hours back to 0:00!
            seekWithinLoadedBook(pos - settings.skipBackSec * 1_000L, book)
        } else {
            val cur = book.chapterAt(pos) ?: chapters.first()
            val target = if (pos - cur.startMs > 4_000L || cur.index <= 0) {
                cur.startMs
            } else {
                chapters.getOrElse(cur.index - 1) { chapters.first() }.startMs
            }
            seekWithinLoadedBook(target, book)
        }
    }

    private fun stepToNextChapterOrSkipForward() {
        val book = ensureActiveBookLoadedInPlayer(applyColdSmartRewind = false) ?: return
        val settings = repository.playerState.value.settings
        val chapters = book.chapters
        val pos = BookTimelineMapper.currentAbsoluteBookPositionMs(player, book)
        if (chapters.size <= 1) {
            seekWithinLoadedBook(pos + settings.skipForwardSec * 1_000L, book)
        } else {
            val cur = book.chapterAt(pos) ?: chapters.first()
            val next = chapters.getOrNull(cur.index + 1)
            if (next != null) {
                seekWithinLoadedBook(next.startMs, book)
            }
        }
    }

    @OptIn(UnstableApi::class)
    private fun buildCarCustomButtons(): List<CommandButton> {
        val settings = repository.playerState.value.settings
        val skipBackBtn = CommandButton.Builder(CommandButton.ICON_SKIP_BACK)
            .setDisplayName("Rewind ${settings.skipBackSec}s")
            .setSessionCommand(SessionCommand(CMD_SKIP_BACK, Bundle.EMPTY))
            .build()
        val skipFwdBtn = CommandButton.Builder(CommandButton.ICON_SKIP_FORWARD)
            .setDisplayName("Forward ${settings.skipForwardSec}s")
            .setSessionCommand(SessionCommand(CMD_SKIP_FORWARD, Bundle.EMPTY))
            .build()
        return listOf(skipBackBtn, skipFwdBtn)
    }

    private fun observeRepositoryChangesForAutoAndWidgets() {
        // Pre-load last active downloaded book (strictly paused) so Android Auto's dashboard card
        // shows cover art & title immediately on cold start, and notify Auto as local books change.
        serviceScope.launch {
            repository.awaitInitialLoad()
            if (player.mediaItemCount == 0) {
                player.playWhenReady = false
                val preloaded = ensureActiveBookLoadedInPlayer(applyColdSmartRewind = false)
                if (preloaded != null) {
                    lastPauseTimestampMs =
                        repository.playerState.value.bookStates[preloaded.id]?.lastPlayedEpochMs ?: 0L
                    publishLiveSnapshotAndRefreshWidgets(forceWidgetEvenIfScreenOff = false)
                }
            }
            repository.books
                .map { list -> list.filter { it.isDownloaded }.map { it.id to it.coverCacheFileName } }
                .distinctUntilChanged()
                .collectLatest { downloadedPairs ->
                    val count = downloadedPairs.size.coerceAtLeast(1)
                    mediaLibrarySession?.notifyChildrenChanged(NODE_ROOT, 2, null)
                    mediaLibrarySession?.notifyChildrenChanged(NODE_CONTINUE, count, null)
                    mediaLibrarySession?.notifyChildrenChanged(NODE_DOWNLOADED, count, null)
                }
        }

        // Keep Android Auto custom skip button labels synced with user skip interval preferences
        serviceScope.launch {
            repository.playerState
                .map { it.settings.skipBackSec to it.settings.skipForwardSec }
                .distinctUntilChanged()
                .collectLatest {
                    mediaLibrarySession?.setCustomLayout(buildCarCustomButtons())
                }
        }
    }

    private fun publishLiveSnapshotAndRefreshWidgets(forceWidgetEvenIfScreenOff: Boolean = false) {
        val currentId = player.currentMediaItem?.mediaId
        val book = currentId?.let { id -> repository.books.value.firstOrNull { it.id == id } }
        val dur = BookTimelineMapper.totalBookDurationMs(player, book)
        val absPos = BookTimelineMapper.currentAbsoluteBookPositionMs(player, book)
        val effectivelyPlaying = player.isPlaying ||
            (player.playWhenReady && player.playbackState == Player.STATE_BUFFERING)
        PlaybackLiveRegistry.update(
            LiveServicePlaybackSnapshot(
                isServiceActive = currentId != null,
                activeBookId = currentId,
                isPlaying = effectivelyPlaying,
                positionMs = absPos,
                durationMs = dur,
                sleepEndEpochMs = activeSleepEndEpochMs,
                sleepEndOfChapter = activeSleepEndOfChapter
            )
        )
        repository.onExternalWidgetRefreshRequested?.invoke(forceWidgetEvenIfScreenOff)
    }

    // --- Service-Owned Zero-Polling Sleep Timer ---

    private fun startServiceSleepMinutes(minutes: Int) {
        cancelServiceSleepTimer(publish = false)
        if (minutes <= 0) {
            publishLiveSnapshotAndRefreshWidgets(forceWidgetEvenIfScreenOff = false)
            return
        }
        val endEpochMs = System.currentTimeMillis() + minutes * 60_000L
        activeSleepEndEpochMs = endEpochMs
        activeSleepEndOfChapter = false
        publishLiveSnapshotAndRefreshWidgets(forceWidgetEvenIfScreenOff = false)

        sleepJob = serviceScope.launch {
            val sleepUntilFadeMs = endEpochMs - System.currentTimeMillis() - 5_000L
            if (sleepUntilFadeMs > 0L) {
                // Zero CPU wakeups until the final 5-second gentle fade-out window!
                delay(sleepUntilFadeMs)
            }
            while (isActive) {
                val remaining = endEpochMs - System.currentTimeMillis()
                if (remaining <= 0L) {
                    fadeOutAndPauseServicePlayer()
                    break
                }
                if (remaining <= 5_000L && player.isPlaying) {
                    player.volume = (remaining / 5_000f).coerceIn(0.05f, 1.0f)
                }
                delay(250L)
            }
        }
    }

    private fun startServiceSleepEndOfChapter() {
        cancelServiceSleepTimer(publish = false)
        val currentId = player.currentMediaItem?.mediaId ?: return
        val book = repository.books.value.firstOrNull { it.id == currentId } ?: return
        val absPos = BookTimelineMapper.currentAbsoluteBookPositionMs(player, book)
        val curChap = book.chapterAt(absPos) ?: return

        activeSleepEndEpochMs = null
        activeSleepEndOfChapter = true
        sleepEocBookId = book.id
        sleepEocStartChapterIndex = curChap.index
        publishLiveSnapshotAndRefreshWidgets(forceWidgetEvenIfScreenOff = false)
        rescheduleEndOfChapterSleepWatcher()
    }

    private fun rescheduleEndOfChapterSleepWatcher() {
        sleepJob?.cancel()
        sleepJob = null
        if (!activeSleepEndOfChapter) return

        sleepJob = serviceScope.launch {
            while (isActive && activeSleepEndOfChapter) {
                if (!player.isPlaying) {
                    player.volume = 1.0f
                    return@launch
                }
                val book = sleepEocBookId?.let { id -> repository.books.value.firstOrNull { it.id == id } }
                    ?: run {
                        cancelServiceSleepTimer()
                        return@launch
                    }
                val pos = BookTimelineMapper.currentAbsoluteBookPositionMs(player, book)
                val chap = book.chapterAt(pos)
                if (chap == null ||
                    chap.index > sleepEocStartChapterIndex ||
                    (book.durationMs > 0 && pos >= book.durationMs - 600L)
                ) {
                    fadeOutAndPauseServicePlayer()
                    return@launch
                }

                val speed = player.playbackParameters.speed.coerceAtLeast(0.5f)
                val realMsToChapEnd = ((chap.endMs - pos).coerceAtLeast(0L) / speed).toLong()
                if (realMsToChapEnd > 5_250L) {
                    player.volume = 1.0f
                    // Sleep cleanly with zero polling until 5 seconds before chapter end!
                    delay(realMsToChapEnd - 5_000L)
                } else if (realMsToChapEnd <= 150L) {
                    fadeOutAndPauseServicePlayer()
                    return@launch
                } else {
                    player.volume = (realMsToChapEnd / 5_000f).coerceIn(0.05f, 1.0f)
                    delay(200L)
                }
            }
        }
    }

    private suspend fun fadeOutAndPauseServicePlayer() {
        if (player.isPlaying) {
            val startVol = player.volume.coerceIn(0.1f, 1.0f)
            for (step in 4 downTo 1) {
                player.volume = (startVol * (step / 5f)).coerceAtLeast(0.04f)
                delay(140L)
            }
            player.pause()
        }
        player.volume = 1.0f
        activeSleepEndEpochMs = null
        activeSleepEndOfChapter = false
        sleepEocBookId = null
        sleepEocStartChapterIndex = -1
        publishLiveSnapshotAndRefreshWidgets(forceWidgetEvenIfScreenOff = true)
    }

    private fun cancelServiceSleepTimer(publish: Boolean = true) {
        sleepJob?.cancel()
        sleepJob = null
        if (::player.isInitialized) {
            player.volume = 1.0f
        }
        activeSleepEndEpochMs = null
        activeSleepEndOfChapter = false
        sleepEocBookId = null
        sleepEocStartChapterIndex = -1
        if (publish && ::player.isInitialized) {
            publishLiveSnapshotAndRefreshWidgets(forceWidgetEvenIfScreenOff = false)
        }
    }

    private fun applySmartRewindOnResumeIfNeeded() {
        val settings = repository.playerState.value.settings
        if (!settings.smartRewindEnabled) return
        val now = System.currentTimeMillis()
        val refPause = lastPauseTimestampMs.takeIf { it > 0L } ?: return
        val pausedFor = now - refPause
        lastPauseTimestampMs = 0L
        val rewindMs = computeSmartRewindMs(pausedFor)
        val currentId = player.currentMediaItem?.mediaId
        val book = currentId?.let { id -> repository.books.value.firstOrNull { it.id == id } }
        val curPos = BookTimelineMapper.currentAbsoluteBookPositionMs(player, book)
        if (rewindMs > 0L && curPos > 2_000L) {
            if (book != null) {
                BookTimelineMapper.seekPlayerToBookPosition(player, book, (curPos - rewindMs).coerceAtLeast(0L))
            } else {
                player.seekTo((curPos - rewindMs).coerceAtLeast(0L))
            }
        }
    }

    private fun startPeriodicPositionPersistence() {
        positionSaveJob?.cancel()
        positionSaveJob = serviceScope.launch {
            var tick = 0
            while (isActive) {
                delay(15_000L)
                if (player.isPlaying) {
                    saveCurrentPosition(RemotePositionSyncPolicy.PERIODIC_PLAYBACK)
                    tick++
                    // Refresh home screen widget progress once per minute ONLY if screen is interactive
                    if (tick % 4 == 0) {
                        publishLiveSnapshotAndRefreshWidgets(forceWidgetEvenIfScreenOff = false)
                    }
                }
            }
        }
    }

    private fun stopPeriodicPositionPersistence() {
        positionSaveJob?.cancel()
        positionSaveJob = null
    }

    private fun saveCurrentPosition(syncPolicy: RemotePositionSyncPolicy) {
        val currentId = player.currentMediaItem?.mediaId ?: return
        val book = repository.books.value.firstOrNull { it.id == currentId } ?: return
        val pos = BookTimelineMapper.currentAbsoluteBookPositionMs(player, book)
        val dur = BookTimelineMapper.totalBookDurationMs(player, book)
        val speed = player.playbackParameters.speed
        serviceScope.launch {
            repository.updateBookPosition(
                book = book,
                positionMs = pos,
                durationMs = dur,
                playbackSpeed = speed,
                syncPolicy = syncPolicy
            )
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? {
        return mediaLibrarySession
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        saveCurrentPosition(RemotePositionSyncPolicy.IMMEDIATE)
        if (!player.playWhenReady || player.mediaItemCount == 0) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        saveCurrentPosition(RemotePositionSyncPolicy.IMMEDIATE)
        stopPeriodicPositionPersistence()
        cancelServiceSleepTimer(publish = false)
        PlaybackLiveRegistry.clear()
        repository.onExternalWidgetRefreshRequested?.invoke(true)
        mediaLibrarySession?.run {
            player.release()
            release()
        }
        mediaLibrarySession = null
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun pickDefaultResumptionBook(): AudiobookEntry? {
        val downloaded = repository.books.value.filter {
            it.isDownloaded && !it.localFilePath.isNullOrBlank() && File(it.localFilePath).exists()
        }
        if (downloaded.isEmpty()) return null
        val state = repository.playerState.value
        val preferredId = state.settings.lastActiveBookId
        return downloaded.firstOrNull { it.id == preferredId }
            ?: downloaded.maxByOrNull { state.bookStates[it.id]?.lastPlayedEpochMs ?: it.dateAddedEpochMs }
            ?: downloaded.first()
    }

    private fun computeStartPositionForBook(book: AudiobookEntry, applyColdSmartRewind: Boolean): Long {
        val saved = repository.playerState.value.bookStates[book.id]
        val rawPos = saved?.positionMs?.let { pos ->
            if (saved.isCompleted && pos >= (book.durationMs - 5_000L).coerceAtLeast(1L)) 0L else pos
        } ?: 0L
        val rewind = if (
            applyColdSmartRewind &&
            repository.playerState.value.settings.smartRewindEnabled &&
            (saved?.lastPlayedEpochMs ?: 0L) > 0L
        ) {
            computeSmartRewindMs(System.currentTimeMillis() - saved!!.lastPlayedEpochMs)
        } else {
            0L
        }
        return (rawPos - rewind).coerceAtLeast(0L)
    }

    private fun ensureActiveBookLoadedInPlayer(applyColdSmartRewind: Boolean): AudiobookEntry? {
        val existingId = player.currentMediaItem?.mediaId
        if (existingId != null && player.playbackState != Player.STATE_IDLE) {
            return repository.books.value.firstOrNull { it.id == existingId }
        }
        val candidate = pickDefaultResumptionBook() ?: return null
        val startPos = computeStartPositionForBook(candidate, applyColdSmartRewind)
        val savedSpeed = repository.playerState.value.bookStates[candidate.id]?.playbackSpeed
            ?: repository.playerState.value.settings.defaultPlaybackSpeed

        val items = buildPlayableMediaItemsForBook(candidate)
        if (items.isEmpty()) return null
        val target = BookTimelineMapper.resolvePlayerSeekTarget(candidate, startPos)

        player.setMediaItems(items, target.mediaItemIndex, target.trackPositionMs)
        player.playbackParameters = PlaybackParameters(savedSpeed)
        player.prepare()
        return candidate
    }

    private fun seekWithinLoadedBook(targetPosMs: Long, book: AudiobookEntry) {
        val totalDur = BookTimelineMapper.totalBookDurationMs(player, book)
        val clamped = if (totalDur > 0) targetPosMs.coerceIn(0L, totalDur) else targetPosMs.coerceAtLeast(0L)
        BookTimelineMapper.seekPlayerToBookPosition(player, book, clamped)
        saveCurrentPosition(RemotePositionSyncPolicy.IMMEDIATE)
        publishLiveSnapshotAndRefreshWidgets(forceWidgetEvenIfScreenOff = true)
    }

    private fun buildPlayableMediaItemsForBook(book: AudiobookEntry): List<MediaItem> {
        val coverUri = CoverArtContentProvider.uriForFile(this, repository.getCoverFile(book))
        val currentChap = book.chapterAt(
            repository.playerState.value.bookStates[book.id]?.positionMs ?: 0L
        )
        return BookTimelineMapper.buildPlayableMediaItems(
            book = book,
            coverUri = coverUri,
            subtitle = currentChap?.title ?: book.author
        )
    }

    private fun buildPlayableMediaItem(book: AudiobookEntry): MediaItem {
        return buildPlayableMediaItemsForBook(book).firstOrNull() ?: run {
            MediaItem.Builder().setMediaId(book.id).build()
        }
    }

    private fun buildFolderItem(
        id: String,
        title: String,
        mediaType: Int,
        subtitle: String? = null
    ): MediaItem {
        return MediaItem.Builder()
            .setMediaId(id)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(title)
                    .setSubtitle(subtitle)
                    .setIsBrowsable(true)
                    .setIsPlayable(false)
                    .setMediaType(mediaType)
                    .build()
            )
            .build()
    }

    /**
     * Exposes downloaded audiobooks, search, custom skip commands, and cold-start resumption
     * to Android Auto, Bluetooth headsets, and Jetpack Glance Home Screen Widgets.
     */
    private inner class LibrarySessionCallback : MediaLibrarySession.Callback {

        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo
        ): MediaSession.ConnectionResult {
            val base = super.onConnect(session, controller)
            val sessionCommands = base.availableSessionCommands.buildUpon()
                .add(SessionCommand(CMD_WIDGET_TOGGLE_PLAY, Bundle.EMPTY))
                .add(SessionCommand(CMD_SKIP_BACK, Bundle.EMPTY))
                .add(SessionCommand(CMD_SKIP_FORWARD, Bundle.EMPTY))
                .add(SessionCommand(CMD_PREV_CHAPTER, Bundle.EMPTY))
                .add(SessionCommand(CMD_NEXT_CHAPTER, Bundle.EMPTY))
                .add(SessionCommand(CMD_START_SLEEP_MINUTES, Bundle.EMPTY))
                .add(SessionCommand(CMD_START_SLEEP_EOC, Bundle.EMPTY))
                .add(SessionCommand(CMD_CANCEL_SLEEP, Bundle.EMPTY))
                .build()
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailableSessionCommands(sessionCommands)
                .setAvailablePlayerCommands(base.availablePlayerCommands)
                .build()
        }

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle
        ): ListenableFuture<SessionResult> = serviceScope.future {
            repository.awaitInitialLoad()
            val settings = repository.playerState.value.settings
            when (customCommand.customAction) {
                CMD_WIDGET_TOGGLE_PLAY -> {
                    if (player.isPlaying) {
                        player.pause()
                    } else {
                        val book = ensureActiveBookLoadedInPlayer(applyColdSmartRewind = true)
                            ?: return@future SessionResult(SessionError.ERROR_BAD_VALUE)
                        if (player.playbackState == Player.STATE_ENDED) {
                            player.seekTo(0, 0L)
                        }
                        player.volume = 1.0f
                        player.play()
                        repository.updateSettings { it.copy(lastActiveBookId = book.id) }
                    }
                    publishLiveSnapshotAndRefreshWidgets(forceWidgetEvenIfScreenOff = true)
                    SessionResult(SessionResult.RESULT_SUCCESS)
                }

                CMD_SKIP_BACK -> {
                    val book = ensureActiveBookLoadedInPlayer(applyColdSmartRewind = false)
                        ?: return@future SessionResult(SessionError.ERROR_BAD_VALUE)
                    val curPos = BookTimelineMapper.currentAbsoluteBookPositionMs(player, book)
                    seekWithinLoadedBook(curPos - settings.skipBackSec * 1_000L, book)
                    SessionResult(SessionResult.RESULT_SUCCESS)
                }

                CMD_SKIP_FORWARD -> {
                    val book = ensureActiveBookLoadedInPlayer(applyColdSmartRewind = false)
                        ?: return@future SessionResult(SessionError.ERROR_BAD_VALUE)
                    val curPos = BookTimelineMapper.currentAbsoluteBookPositionMs(player, book)
                    seekWithinLoadedBook(curPos + settings.skipForwardSec * 1_000L, book)
                    SessionResult(SessionResult.RESULT_SUCCESS)
                }

                CMD_PREV_CHAPTER -> {
                    if (pickDefaultResumptionBook() == null && player.mediaItemCount == 0) {
                        return@future SessionResult(SessionError.ERROR_BAD_VALUE)
                    }
                    stepToPreviousChapterOrSkipBack()
                    SessionResult(SessionResult.RESULT_SUCCESS)
                }

                CMD_NEXT_CHAPTER -> {
                    if (pickDefaultResumptionBook() == null && player.mediaItemCount == 0) {
                        return@future SessionResult(SessionError.ERROR_BAD_VALUE)
                    }
                    stepToNextChapterOrSkipForward()
                    SessionResult(SessionResult.RESULT_SUCCESS)
                }

                CMD_START_SLEEP_MINUTES -> {
                    val mins = args.getInt(EXTRA_SLEEP_MINUTES, 0)
                    startServiceSleepMinutes(mins)
                    SessionResult(SessionResult.RESULT_SUCCESS)
                }

                CMD_START_SLEEP_EOC -> {
                    startServiceSleepEndOfChapter()
                    SessionResult(SessionResult.RESULT_SUCCESS)
                }

                CMD_CANCEL_SLEEP -> {
                    cancelServiceSleepTimer()
                    SessionResult(SessionResult.RESULT_SUCCESS)
                }

                else -> SessionResult(SessionError.ERROR_NOT_SUPPORTED)
            }
        }

        @OptIn(UnstableApi::class)
        override fun onPlaybackResumption(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> = serviceScope.future {
            repository.awaitInitialLoad()
            val candidate = pickDefaultResumptionBook()
                ?: throw IllegalStateException("No downloaded audiobooks available for playback resumption.")
            val startPos = computeStartPositionForBook(candidate, applyColdSmartRewind = true)
            val items = buildPlayableMediaItemsForBook(candidate)
            val target = BookTimelineMapper.resolvePlayerSeekTarget(candidate, startPos)
            MediaSession.MediaItemsWithStartPosition(
                items,
                target.mediaItemIndex,
                target.trackPositionMs
            )
        }

        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<MediaItem>> {
            val rootExtras = Bundle().apply {
                putBoolean(EXTRA_CONTENT_STYLE_SUPPORTED, true)
                putInt(EXTRA_CONTENT_STYLE_BROWSABLE_HINT, CONTENT_STYLE_LIST_ITEM_HINT_VALUE)
                putInt(EXTRA_CONTENT_STYLE_PLAYABLE_HINT, CONTENT_STYLE_LIST_ITEM_HINT_VALUE)
            }
            val outParams = LibraryParams.Builder()
                .setExtras(rootExtras)
                .build()
            val root = buildFolderItem(NODE_ROOT, "Audiobook Drive", MediaMetadata.MEDIA_TYPE_FOLDER_AUDIO_BOOKS)
            return Futures.immediateFuture(LibraryResult.ofItem(root, outParams))
        }

        override fun onGetChildren(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = serviceScope.future {
            repository.awaitInitialLoad()
            val downloaded = repository.books.value.filter { it.isDownloaded && it.localFilePath != null }
            val bookStates = repository.playerState.value.bookStates

            val emptyHintList = listOf(
                buildFolderItem(
                    id = NODE_EMPTY_HINT,
                    title = "No local books downloaded",
                    mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_AUDIO_BOOKS,
                    subtitle = "Toggle a book to Local on your phone first"
                )
            )

            val items: List<MediaItem> = when (parentId) {
                NODE_ROOT -> listOf(
                    buildFolderItem(NODE_CONTINUE, "Continue Listening", MediaMetadata.MEDIA_TYPE_FOLDER_AUDIO_BOOKS),
                    buildFolderItem(NODE_DOWNLOADED, "Downloaded Books", MediaMetadata.MEDIA_TYPE_FOLDER_AUDIO_BOOKS)
                )
                NODE_CONTINUE -> {
                    if (downloaded.isEmpty()) {
                        emptyHintList
                    } else {
                        downloaded
                            .sortedByDescending { bookStates[it.id]?.lastPlayedEpochMs ?: it.dateAddedEpochMs }
                            .map { buildPlayableMediaItem(it) }
                    }
                }
                NODE_DOWNLOADED -> {
                    if (downloaded.isEmpty()) {
                        emptyHintList
                    } else {
                        downloaded
                            .sortedBy { it.title.lowercase() }
                            .map { buildPlayableMediaItem(it) }
                    }
                }
                NODE_EMPTY_HINT -> emptyList()
                else -> emptyList()
            }
            LibraryResult.ofItemList(ImmutableList.copyOf(items), params)
        }

        override fun onGetItem(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            mediaId: String
        ): ListenableFuture<LibraryResult<MediaItem>> = serviceScope.future {
            repository.awaitInitialLoad()
            val book = repository.books.value.firstOrNull { it.id == mediaId && it.isDownloaded }
                ?: return@future LibraryResult.ofError(SessionError.ERROR_BAD_VALUE)
            LibraryResult.ofItem(buildPlayableMediaItem(book), null)
        }

        override fun onSearch(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<Void>> = serviceScope.future {
            repository.awaitInitialLoad()
            val matches = searchDownloadedBooks(query)
            session.notifySearchResultChanged(browser, query, matches.size, params)
            LibraryResult.ofVoid(params)
        }

        override fun onGetSearchResult(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = serviceScope.future {
            repository.awaitInitialLoad()
            val items = searchDownloadedBooks(query).map { buildPlayableMediaItem(it) }
            LibraryResult.ofItemList(ImmutableList.copyOf(items), params)
        }

        private fun searchDownloadedBooks(query: String): List<AudiobookEntry> {
            val q = query.trim().lowercase()
            val downloaded = repository.books.value.filter { it.isDownloaded && it.localFilePath != null }
            if (q.isEmpty()) return downloaded
            return downloaded.filter { b ->
                b.title.lowercase().contains(q) ||
                    b.author.lowercase().contains(q) ||
                    b.narrator.lowercase().contains(q)
            }
        }

        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>
        ): ListenableFuture<MutableList<MediaItem>> = serviceScope.future {
            repository.awaitInitialLoad()
            mediaItems.mapNotNull { item ->
                if (item.localConfiguration?.uri != null && item.localConfiguration?.uri != Uri.EMPTY) {
                    item
                } else {
                    resolveMediaItemByIdOrSearchQuery(item)
                }
            }.toMutableList()
        }

        override fun onSetMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
            startIndex: Int,
            startPositionMs: Long
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> = serviceScope.future {
            repository.awaitInitialLoad()

            // When phone UI passes an already-expanded multi-track playlist (URIs already resolved),
            // forward startIndex & startPositionMs directly without re-expanding each track!
            val allHaveDirectUris = mediaItems.isNotEmpty() && mediaItems.all {
                it.localConfiguration?.uri != null && it.localConfiguration?.uri != Uri.EMPTY
            }
            if (allHaveDirectUris) {
                return@future MediaSession.MediaItemsWithStartPosition(
                    mediaItems,
                    startIndex.coerceIn(0, (mediaItems.size - 1).coerceAtLeast(0)),
                    startPositionMs.takeIf { it != C.TIME_UNSET && it >= 0L } ?: 0L
                )
            }

            // Android Auto / Voice search passes 1 catalog MediaItem ID or searchQuery -> expand full book tracks!
            val targetBook = mediaItems.firstNotNullOfOrNull { resolveBookByIdOrSearchQuery(it) }
                ?: pickDefaultResumptionBook()

            if (targetBook == null) {
                return@future MediaSession.MediaItemsWithStartPosition(emptyList(), 0, 0L)
            }

            val items = buildPlayableMediaItemsForBook(targetBook)
            val bookStartMs = if (startPositionMs != C.TIME_UNSET && startPositionMs > 0L) {
                startPositionMs
            } else {
                computeStartPositionForBook(targetBook, applyColdSmartRewind = true)
            }
            val seekTarget = BookTimelineMapper.resolvePlayerSeekTarget(targetBook, bookStartMs)

            MediaSession.MediaItemsWithStartPosition(
                items,
                seekTarget.mediaItemIndex,
                seekTarget.trackPositionMs
            )
        }

        private fun resolveBookByIdOrSearchQuery(item: MediaItem): AudiobookEntry? {
            if (item.mediaId.isNotBlank()) {
                repository.books.value.firstOrNull { it.id == item.mediaId && it.isDownloaded }
                    ?.let { return it }
            }
            val searchQuery = item.requestMetadata.searchQuery
            if (!searchQuery.isNullOrBlank()) {
                searchDownloadedBooks(searchQuery).firstOrNull()
                    ?.let { return it }
            }
            return null
        }

        private fun resolveMediaItemByIdOrSearchQuery(item: MediaItem): MediaItem? {
            return resolveBookByIdOrSearchQuery(item)?.let { buildPlayableMediaItem(it) }
        }
    }
}
