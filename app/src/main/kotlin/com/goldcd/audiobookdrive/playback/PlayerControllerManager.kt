package com.goldcd.audiobookdrive.playback

import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import com.goldcd.audiobookdrive.data.LibraryRepository
import com.goldcd.audiobookdrive.data.RemotePositionSyncPolicy
import com.goldcd.audiobookdrive.model.AudiobookEntry
import com.goldcd.audiobookdrive.model.ChapterInfo
import com.goldcd.audiobookdrive.multiformat.BookTimelineMapper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

data class PlaybackUiState(
    val activeBook: AudiobookEntry? = null,
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val playbackSpeed: Float = 1.0f,
    val currentChapter: ChapterInfo? = null,
    val sleepTimerRemainingMs: Long? = null,
    val sleepEndOfChapter: Boolean = false
)

class PlayerControllerManager(
    private val context: Context,
    private val repository: LibraryRepository
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var controller: MediaController? = null
    private var tickerJob: Job? = null
    private var isUiVisible: Boolean = true

    private val _uiState = MutableStateFlow(PlaybackUiState())
    val uiState: StateFlow<PlaybackUiState> = _uiState.asStateFlow()

    init {
        scope.launch {
            connectMediaController()
            launch { observeBooksForInitialSelection() }
            launch { observeRemotePositionSyncWhenPaused() }
            launch { observeServiceSleepState() }
        }
    }

    /**
     * Pauses the 500ms UI position ticker completely when MainActivity goes to background / screen
     * turns off (0 background UI wakeups/hour!), and immediately refreshes when returning.
     */
    fun setUiVisible(visible: Boolean) {
        isUiVisible = visible
        if (visible) {
            syncSnapshotFromController()
            updateTickerState()
        } else {
            stopPositionTicker()
        }
    }

    private suspend fun connectMediaController() {
        val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
        val mc = runCatching {
            MediaController.Builder(context, token).buildAsync().await()
        }.getOrNull() ?: return

        controller = mc
        mc.addListener(object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                syncSnapshotFromController()
                updateTickerState()
            }
        })
        syncSnapshotFromController()
        updateTickerState()
    }

    private suspend fun observeServiceSleepState() {
        PlaybackLiveRegistry.snapshot.collectLatest {
            syncSnapshotFromController()
            updateTickerState()
        }
    }

    private suspend fun observeBooksForInitialSelection() {
        repository.books.collectLatest { books ->
            val downloaded = books.filter { it.isDownloaded && it.localFilePath != null }
            val currentActive = _uiState.value.activeBook

            if (currentActive != null) {
                val refreshed = downloaded.firstOrNull { it.id == currentActive.id }
                if (refreshed != null) {
                    _uiState.update { state ->
                        state.copy(
                            activeBook = refreshed,
                            durationMs = state.durationMs.takeIf { it > 0 } ?: refreshed.durationMs,
                            currentChapter = refreshed.chapterAt(state.positionMs)
                        )
                    }
                    return@collectLatest
                } else {
                    controller?.stop()
                    controller?.clearMediaItems()
                    _uiState.update { PlaybackUiState() }
                }
            }

            if (downloaded.isNotEmpty() && _uiState.value.activeBook == null) {
                val preferredId = repository.playerState.value.settings.lastActiveBookId
                val candidate = downloaded.firstOrNull { it.id == preferredId } ?: downloaded.first()
                loadBook(candidate, autoPlay = false)
            }
        }
    }

    /**
     * When the player is paused and a background/foreground sync pulls a newer listening position
     * from another device via `appDataFolder`, silently updates the paused playhead to match.
     */
    private suspend fun observeRemotePositionSyncWhenPaused() {
        var lastObservedTimestamp = 0L
        repository.playerState.collectLatest { synced ->
            val mc = controller ?: return@collectLatest
            if (mc.isPlaying) return@collectLatest
            val book = _uiState.value.activeBook ?: return@collectLatest
            val remoteBookState = synced.bookStates[book.id] ?: return@collectLatest
            if (remoteBookState.lastPlayedEpochMs <= lastObservedTimestamp) return@collectLatest
            lastObservedTimestamp = remoteBookState.lastPlayedEpochMs

            val currentPos = BookTimelineMapper.currentAbsoluteBookPositionMs(mc, book)
            if (kotlin.math.abs(remoteBookState.positionMs - currentPos) > 2_000L &&
                mc.currentMediaItem?.mediaId == book.id
            ) {
                BookTimelineMapper.seekPlayerToBookPosition(mc, book, remoteBookState.positionMs)
                _uiState.update {
                    it.copy(
                        positionMs = remoteBookState.positionMs,
                        currentChapter = book.chapterAt(remoteBookState.positionMs)
                    )
                }
            }
        }
    }

    private fun updateTickerState() {
        val live = PlaybackLiveRegistry.snapshot.value
        val hasActiveSleepCountdown = live.sleepEndEpochMs != null || live.sleepEndOfChapter
        val shouldTick = isUiVisible && (controller?.isPlaying == true || hasActiveSleepCountdown)

        if (shouldTick) {
            if (tickerJob?.isActive != true) {
                tickerJob = scope.launch {
                    while (isActive && isUiVisible) {
                        syncSnapshotFromController()
                        delay(500L)
                    }
                }
            }
        } else {
            stopPositionTicker()
        }
    }

    private fun stopPositionTicker() {
        tickerJob?.cancel()
        tickerJob = null
    }

    private fun syncSnapshotFromController() {
        val mc = controller ?: return
        val mediaId = mc.currentMediaItem?.mediaId
        val matchedBook = mediaId?.let { id -> repository.books.value.firstOrNull { it.id == id } }
            ?: _uiState.value.activeBook
        val pos = BookTimelineMapper.currentAbsoluteBookPositionMs(mc, matchedBook)
        val dur = BookTimelineMapper.totalBookDurationMs(mc, matchedBook)
        val speed = mc.playbackParameters.speed.coerceAtLeast(0.5f)
        val chap = matchedBook?.chapterAt(pos)
        val live = PlaybackLiveRegistry.snapshot.value

        val sleepRemainingMs: Long? = when {
            live.sleepEndOfChapter && chap != null ->
                ((chap.endMs - pos).coerceAtLeast(0L) / speed).toLong()
            live.sleepEndEpochMs != null ->
                (live.sleepEndEpochMs - System.currentTimeMillis()).coerceAtLeast(0L)
            else -> null
        }

        _uiState.update { prev ->
            prev.copy(
                activeBook = matchedBook,
                isPlaying = mc.isPlaying,
                isBuffering = mc.playbackState == Player.STATE_BUFFERING,
                positionMs = pos,
                durationMs = dur,
                playbackSpeed = speed,
                currentChapter = chap,
                sleepTimerRemainingMs = sleepRemainingMs,
                sleepEndOfChapter = live.sleepEndOfChapter
            )
        }
    }

    fun loadBook(book: AudiobookEntry, autoPlay: Boolean) {
        val existingMc = controller
        if (existingMc != null &&
            existingMc.currentMediaItem?.mediaId == book.id &&
            existingMc.playbackState != Player.STATE_IDLE
        ) {
            _uiState.update { it.copy(activeBook = book) }
            if (autoPlay && !existingMc.isPlaying) {
                if (existingMc.playbackState == Player.STATE_ENDED) {
                    existingMc.seekTo(0, 0L)
                }
                existingMc.volume = 1.0f
                existingMc.play()
            }
            syncSnapshotFromController()
            return
        }

        val localPath = book.localFilePath ?: return
        val localFile = File(localPath)
        if (!localFile.exists()) return

        val savedState = repository.playerState.value.bookStates[book.id]
        val startPos = savedState?.positionMs?.let { pos ->
            if (savedState.isCompleted && pos >= (book.durationMs - 5_000L).coerceAtLeast(1L)) 0L else pos
        } ?: 0L
        val speed = savedState?.playbackSpeed ?: repository.playerState.value.settings.defaultPlaybackSpeed
        val coverUri = CoverArtContentProvider.uriForFile(context, repository.getCoverFile(book))
        val items = BookTimelineMapper.buildPlayableMediaItems(
            book = book,
            coverUri = coverUri,
            subtitle = book.chapterAt(startPos)?.title ?: book.author
        )
        if (items.isEmpty()) return
        val seekTarget = BookTimelineMapper.resolvePlayerSeekTarget(book, startPos)

        _uiState.update {
            it.copy(
                activeBook = book,
                positionMs = startPos,
                durationMs = book.durationMs,
                playbackSpeed = speed,
                currentChapter = book.chapterAt(startPos)
            )
        }

        scope.launch {
            repository.updateSettings { it.copy(lastActiveBookId = book.id) }
            val mc = controller ?: run {
                connectMediaController()
                controller
            } ?: return@launch

            if (mc.currentMediaItem?.mediaId == book.id && mc.playbackState != Player.STATE_IDLE) {
                if (autoPlay && !mc.isPlaying) {
                    mc.volume = 1.0f
                    mc.play()
                }
                syncSnapshotFromController()
                return@launch
            }

            if (mc.currentMediaItem != null && mc.currentMediaItem?.mediaId != book.id) {
                val prevId = mc.currentMediaItem?.mediaId
                val prevBook = repository.books.value.firstOrNull { it.id == prevId }
                if (prevBook != null) {
                    repository.updateBookPosition(
                        book = prevBook,
                        positionMs = BookTimelineMapper.currentAbsoluteBookPositionMs(mc, prevBook),
                        durationMs = BookTimelineMapper.totalBookDurationMs(mc, prevBook),
                        playbackSpeed = mc.playbackParameters.speed,
                        syncPolicy = RemotePositionSyncPolicy.IMMEDIATE
                    )
                }
            }

            mc.setMediaItems(items, seekTarget.mediaItemIndex, seekTarget.trackPositionMs)
            mc.playbackParameters = PlaybackParameters(speed)
            mc.prepare()
            if (autoPlay) {
                mc.play()
            } else {
                mc.pause()
            }
            syncSnapshotFromController()
        }
    }

    fun togglePlayPause() {
        val mc = controller ?: return
        if (mc.mediaItemCount == 0) {
            val active = _uiState.value.activeBook ?: return
            loadBook(active, autoPlay = true)
            return
        }
        if (mc.isPlaying) {
            mc.pause()
        } else {
            if (mc.playbackState == Player.STATE_ENDED) {
                mc.seekTo(0, 0L)
            }
            mc.volume = 1.0f
            mc.play()
        }
    }

    fun seekTo(positionMs: Long) {
        val book = _uiState.value.activeBook
        val dur = _uiState.value.durationMs
        val clamped = if (dur > 0) positionMs.coerceIn(0L, dur) else positionMs.coerceAtLeast(0L)
        val mc = controller
        if (mc != null && book != null) {
            BookTimelineMapper.seekPlayerToBookPosition(mc, book, clamped)
        } else {
            mc?.seekTo(clamped)
        }
        _uiState.update {
            it.copy(
                positionMs = clamped,
                currentChapter = book?.chapterAt(clamped)
            )
        }
        if (book != null) {
            scope.launch {
                repository.updateBookPosition(
                    book = book,
                    positionMs = clamped,
                    durationMs = dur,
                    playbackSpeed = _uiState.value.playbackSpeed,
                    syncPolicy = RemotePositionSyncPolicy.DEBOUNCED_SEEK
                )
            }
        }
    }

    fun skipRelative(deltaMs: Long) {
        val book = _uiState.value.activeBook
        val mc = controller
        val base = if (mc != null) {
            BookTimelineMapper.currentAbsoluteBookPositionMs(mc, book)
        } else {
            _uiState.value.positionMs
        }
        seekTo(base + deltaMs)
    }

    fun previousChapter() {
        val book = _uiState.value.activeBook ?: return
        val chapters = book.chapters
        val mc = controller
        val pos = if (mc != null) {
            BookTimelineMapper.currentAbsoluteBookPositionMs(mc, book)
        } else {
            _uiState.value.positionMs
        }
        if (chapters.size <= 1) {
            seekTo(0L)
            return
        }
        val current = book.chapterAt(pos) ?: chapters.first()
        if (pos - current.startMs > 4_000L || current.index <= 0) {
            seekTo(current.startMs)
        } else {
            val prev = chapters.getOrElse(current.index - 1) { chapters.first() }
            seekTo(prev.startMs)
        }
    }

    fun nextChapter() {
        val book = _uiState.value.activeBook ?: return
        val chapters = book.chapters
        if (chapters.isEmpty()) return
        val mc = controller
        val pos = if (mc != null) {
            BookTimelineMapper.currentAbsoluteBookPositionMs(mc, book)
        } else {
            _uiState.value.positionMs
        }
        val current = book.chapterAt(pos) ?: chapters.first()
        val next = chapters.getOrNull(current.index + 1) ?: return
        seekTo(next.startMs)
    }

    fun jumpToChapter(chapter: ChapterInfo) {
        seekTo(chapter.startMs)
    }

    fun setPlaybackSpeed(speed: Float) {
        val clamped = speed.coerceIn(0.5f, 3.0f)
        val mc = controller
        mc?.playbackParameters = PlaybackParameters(clamped)
        _uiState.update { it.copy(playbackSpeed = clamped) }
        val book = _uiState.value.activeBook
        if (book != null) {
            val pos = if (mc != null) {
                BookTimelineMapper.currentAbsoluteBookPositionMs(mc, book)
            } else {
                _uiState.value.positionMs
            }
            scope.launch {
                repository.updateBookPosition(
                    book = book,
                    positionMs = pos,
                    durationMs = _uiState.value.durationMs,
                    playbackSpeed = clamped,
                    syncPolicy = RemotePositionSyncPolicy.DEBOUNCED_SEEK
                )
            }
        }
    }

    fun startSleepTimerMinutes(minutes: Int) {
        val mc = controller ?: return
        val args = Bundle().apply {
            putInt(PlaybackService.EXTRA_SLEEP_MINUTES, minutes)
        }
        mc.sendCustomCommand(SessionCommand(PlaybackService.CMD_START_SLEEP_MINUTES, Bundle.EMPTY), args)
    }

    fun startSleepEndOfChapter() {
        val mc = controller ?: return
        mc.sendCustomCommand(SessionCommand(PlaybackService.CMD_START_SLEEP_EOC, Bundle.EMPTY), Bundle.EMPTY)
    }

    fun cancelSleepTimer() {
        val mc = controller ?: return
        mc.sendCustomCommand(SessionCommand(PlaybackService.CMD_CANCEL_SLEEP, Bundle.EMPTY), Bundle.EMPTY)
    }

    fun release() {
        stopPositionTicker()
        controller?.release()
        controller = null
    }
}
