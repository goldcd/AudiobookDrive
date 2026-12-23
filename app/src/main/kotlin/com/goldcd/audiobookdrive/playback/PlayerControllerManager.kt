package com.goldcd.audiobookdrive.playback

import android.content.ComponentName
import android.content.Context
import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.goldcd.audiobookdrive.data.LibraryRepository
import com.goldcd.audiobookdrive.data.RemotePositionSyncPolicy
import com.goldcd.audiobookdrive.model.AudiobookEntry
import com.goldcd.audiobookdrive.model.ChapterInfo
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
    private var sleepJob: Job? = null

    private val _uiState = MutableStateFlow(PlaybackUiState())
    val uiState: StateFlow<PlaybackUiState> = _uiState.asStateFlow()

    init {
        scope.launch {
            connectMediaController()
            launch { observeBooksForInitialSelection() }
            launch { observeRemotePositionSyncWhenPaused() }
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
            }
        })
        startPositionTicker()
        syncSnapshotFromController()
    }

    private suspend fun observeBooksForInitialSelection() {
        repository.books.collectLatest { books ->
            val downloaded = books.filter { it.isDownloaded && it.localFilePath != null }
            val currentActive = _uiState.value.activeBook

            // Keep activeBook metadata refreshed if book entry updated, or unload if its local copy was deleted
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
                    // Active book's local copy was removed! Stop player and pick next available local book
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
     * Never seeks while actively playing so playback is never interrupted.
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

            val currentPos = mc.currentPosition.coerceAtLeast(0L)
            if (kotlin.math.abs(remoteBookState.positionMs - currentPos) > 2_000L &&
                mc.currentMediaItem?.mediaId == book.id
            ) {
                mc.seekTo(remoteBookState.positionMs)
                _uiState.update {
                    it.copy(
                        positionMs = remoteBookState.positionMs,
                        currentChapter = book.chapterAt(remoteBookState.positionMs)
                    )
                }
            }
        }
    }

    private fun startPositionTicker() {
        tickerJob?.cancel()
        tickerJob = scope.launch {
            while (isActive) {
                if (controller?.isPlaying == true) {
                    syncSnapshotFromController()
                }
                delay(200L)
            }
        }
    }

    private fun syncSnapshotFromController() {
        val mc = controller ?: return
        val mediaId = mc.currentMediaItem?.mediaId
        val matchedBook = mediaId?.let { id -> repository.books.value.firstOrNull { it.id == id } }
            ?: _uiState.value.activeBook
        val pos = mc.currentPosition.coerceAtLeast(0L)
        val dur = mc.duration.takeIf { it > 0 } ?: matchedBook?.durationMs ?: 0L
        val speed = mc.playbackParameters.speed
        val chap = matchedBook?.chapterAt(pos)

        _uiState.update { prev ->
            val eocRemaining = if (prev.sleepEndOfChapter && chap != null) {
                ((chap.endMs - pos).coerceAtLeast(0L) / speed).toLong()
            } else {
                prev.sleepTimerRemainingMs
            }
            prev.copy(
                activeBook = matchedBook,
                isPlaying = mc.isPlaying,
                isBuffering = mc.playbackState == Player.STATE_BUFFERING,
                positionMs = pos,
                durationMs = dur,
                playbackSpeed = speed,
                currentChapter = chap,
                sleepTimerRemainingMs = eocRemaining
            )
        }
    }

    fun loadBook(book: AudiobookEntry, autoPlay: Boolean) {
        val existingMc = controller
        // Fast-path: if this book is already loaded in ExoPlayer, keep playback completely uninterrupted!
        if (existingMc != null &&
            existingMc.currentMediaItem?.mediaId == book.id &&
            existingMc.playbackState != Player.STATE_IDLE
        ) {
            _uiState.update { it.copy(activeBook = book) }
            if (autoPlay && !existingMc.isPlaying) {
                if (existingMc.playbackState == Player.STATE_ENDED) {
                    existingMc.seekTo(0L)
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

        val item = MediaItem.Builder()
            .setMediaId(book.id)
            .setUri(Uri.fromFile(localFile))
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(book.title)
                    .setArtist(book.author)
                    .setAlbumTitle(book.title)
                    .setArtworkUri(coverUri)
                    .build()
            )
            .build()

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

            // Save outgoing book's exact position before switching
            if (mc.currentMediaItem != null && mc.currentMediaItem?.mediaId != book.id) {
                val prevId = mc.currentMediaItem?.mediaId
                val prevBook = repository.books.value.firstOrNull { it.id == prevId }
                if (prevBook != null) {
                    repository.updateBookPosition(
                        book = prevBook,
                        positionMs = mc.currentPosition,
                        durationMs = mc.duration.takeIf { it > 0 } ?: prevBook.durationMs,
                        playbackSpeed = mc.playbackParameters.speed,
                        syncPolicy = RemotePositionSyncPolicy.IMMEDIATE
                    )
                }
            }

            mc.setMediaItem(item, startPos)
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
                mc.seekTo(0L)
            }
            mc.volume = 1.0f
            mc.play()
        }
    }

    fun seekTo(positionMs: Long) {
        val dur = _uiState.value.durationMs
        val clamped = if (dur > 0) positionMs.coerceIn(0L, dur) else positionMs.coerceAtLeast(0L)
        controller?.seekTo(clamped)
        val book = _uiState.value.activeBook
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
        val base = controller?.currentPosition ?: _uiState.value.positionMs
        seekTo(base + deltaMs)
    }

    fun previousChapter() {
        val book = _uiState.value.activeBook ?: return
        val chapters = book.chapters
        if (chapters.isEmpty()) {
            seekTo(0L)
            return
        }
        val pos = controller?.currentPosition ?: _uiState.value.positionMs
        val current = book.chapterAt(pos) ?: chapters.first()
        // If > 4 seconds into current chapter, restart current chapter; else go to previous chapter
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
        val pos = controller?.currentPosition ?: _uiState.value.positionMs
        val current = book.chapterAt(pos) ?: chapters.first()
        val next = chapters.getOrNull(current.index + 1) ?: return
        seekTo(next.startMs)
    }

    fun jumpToChapter(chapter: ChapterInfo) {
        seekTo(chapter.startMs)
    }

    fun setPlaybackSpeed(speed: Float) {
        val clamped = speed.coerceIn(0.5f, 3.0f)
        controller?.playbackParameters = PlaybackParameters(clamped)
        _uiState.update { it.copy(playbackSpeed = clamped) }
        val book = _uiState.value.activeBook
        if (book != null) {
            scope.launch {
                repository.updateBookPosition(
                    book = book,
                    positionMs = controller?.currentPosition ?: _uiState.value.positionMs,
                    durationMs = _uiState.value.durationMs,
                    playbackSpeed = clamped,
                    syncPolicy = RemotePositionSyncPolicy.DEBOUNCED_SEEK
                )
            }
        }
    }

    fun startSleepTimerMinutes(minutes: Int) {
        cancelSleepTimer()
        if (minutes <= 0) return
        val endEpochMs = System.currentTimeMillis() + minutes * 60_000L
        sleepJob = scope.launch {
            while (isActive) {
                val remaining = endEpochMs - System.currentTimeMillis()
                if (remaining <= 0L) {
                    fadeOutAndPause()
                    break
                }
                // Gentle 5-second fade-out before sleeping
                if (remaining <= 5_000L) {
                    controller?.volume = (remaining / 5_000f).coerceIn(0.05f, 1.0f)
                }
                _uiState.update {
                    it.copy(sleepTimerRemainingMs = remaining, sleepEndOfChapter = false)
                }
                delay(500L)
            }
        }
    }

    fun startSleepEndOfChapter() {
        cancelSleepTimer()
        val startChapIndex = _uiState.value.currentChapter?.index ?: return
        _uiState.update { it.copy(sleepEndOfChapter = true) }
        sleepJob = scope.launch {
            while (isActive) {
                val mc = controller
                val book = _uiState.value.activeBook
                if (mc != null && book != null) {
                    val pos = mc.currentPosition
                    val chap = book.chapterAt(pos)
                    if (chap != null) {
                        if (chap.index > startChapIndex || (book.durationMs > 0 && pos >= book.durationMs - 800L)) {
                            fadeOutAndPause()
                            break
                        }
                        val msToChapEnd = (chap.endMs - pos).coerceAtLeast(0L)
                        if (msToChapEnd in 1L..5_000L && mc.isPlaying) {
                            mc.volume = (msToChapEnd / 5_000f).coerceIn(0.05f, 1.0f)
                        }
                    }
                }
                delay(300L)
            }
        }
    }

    fun cancelSleepTimer() {
        sleepJob?.cancel()
        sleepJob = null
        controller?.volume = 1.0f
        _uiState.update {
            it.copy(sleepTimerRemainingMs = null, sleepEndOfChapter = false)
        }
    }

    private suspend fun fadeOutAndPause() {
        val mc = controller
        if (mc != null && mc.isPlaying) {
            for (step in 5 downTo 1) {
                mc.volume = step / 6f
                delay(180L)
            }
            mc.pause()
        }
        mc?.volume = 1.0f
        _uiState.update {
            it.copy(sleepTimerRemainingMs = null, sleepEndOfChapter = false)
        }
    }

    fun release() {
        tickerJob?.cancel()
        sleepJob?.cancel()
        controller?.release()
        controller = null
    }
}
