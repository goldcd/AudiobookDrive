package com.goldcd.audiobookdrive.playback

import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import com.goldcd.audiobookdrive.MainActivity
import com.goldcd.audiobookdrive.AudiobookDriveApp
import com.goldcd.audiobookdrive.data.LibraryRepository
import com.goldcd.audiobookdrive.model.AudiobookEntry
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

/**
 * Foreground Media3 MediaLibraryService providing:
 * - Background M4B audio playback with CONTENT_TYPE_SPEECH (auto-pauses for GPS voice prompts in cars!)
 * - Lock screen, notification shade, and headset button controls
 * - Android Auto browse tree ("Continue Listening" and "Downloaded Books")
 * - Smart Auto-Rewind on resume after pauses and continuous JSON listening position persistence
 */
class PlaybackService : MediaLibraryService() {

    companion object {
        private const val NODE_ROOT = "audiobookdrive_root"
        private const val NODE_CONTINUE = "audiobookdrive_continue"
        private const val NODE_DOWNLOADED = "audiobookdrive_downloaded"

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
    private var lastPauseTimestampMs: Long = 0L

    private val repository: LibraryRepository
        get() = (application as AudiobookDriveApp).repository

    override fun onCreate() {
        super.onCreate()

        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
            .build()

        player = ExoPlayer.Builder(this)
            .setAudioAttributes(audioAttributes, /* handleAudioFocus = */ true)
            .setHandleAudioBecomingNoisy(true)
            .setSeekBackIncrementMs(30_000L)
            .setSeekForwardIncrementMs(30_000L)
            .build()

        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) {
                    applySmartRewindOnResumeIfNeeded()
                    startPeriodicPositionPersistence()
                } else {
                    lastPauseTimestampMs = System.currentTimeMillis()
                    stopPeriodicPositionPersistence()
                    saveCurrentPosition(immediateRemoteSync = true)
                }
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                lastPauseTimestampMs = 0L
                val bookId = mediaItem?.mediaId ?: return
                val savedState = repository.playerState.value.bookStates[bookId]
                val targetSpeed = savedState?.playbackSpeed
                    ?: repository.playerState.value.settings.defaultPlaybackSpeed
                if (player.playbackParameters.speed != targetSpeed) {
                    player.playbackParameters = PlaybackParameters(targetSpeed)
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) {
                    saveCurrentPosition(immediateRemoteSync = true)
                }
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

        mediaLibrarySession = MediaLibrarySession.Builder(this, player, LibrarySessionCallback())
            .setSessionActivity(sessionActivityIntent)
            .build()
    }

    private fun applySmartRewindOnResumeIfNeeded() {
        val settings = repository.playerState.value.settings
        if (!settings.smartRewindEnabled) return
        val now = System.currentTimeMillis()
        val refPause = lastPauseTimestampMs.takeIf { it > 0L } ?: return
        val pausedFor = now - refPause
        lastPauseTimestampMs = 0L
        val rewindMs = computeSmartRewindMs(pausedFor)
        if (rewindMs > 0L && player.currentPosition > 2_000L) {
            player.seekTo((player.currentPosition - rewindMs).coerceAtLeast(0L))
        }
    }

    private fun startPeriodicPositionPersistence() {
        positionSaveJob?.cancel()
        positionSaveJob = serviceScope.launch {
            while (isActive) {
                delay(4_000L)
                if (player.isPlaying) {
                    saveCurrentPosition(immediateRemoteSync = false)
                }
            }
        }
    }

    private fun stopPeriodicPositionPersistence() {
        positionSaveJob?.cancel()
        positionSaveJob = null
    }

    private fun saveCurrentPosition(immediateRemoteSync: Boolean) {
        val currentId = player.currentMediaItem?.mediaId ?: return
        val book = repository.books.value.firstOrNull { it.id == currentId } ?: return
        val pos = player.currentPosition.coerceAtLeast(0L)
        val dur = player.duration.takeIf { it > 0 } ?: book.durationMs
        val speed = player.playbackParameters.speed
        serviceScope.launch {
            repository.updateBookPosition(
                book = book,
                positionMs = pos,
                durationMs = dur,
                playbackSpeed = speed,
                immediateRemoteSync = immediateRemoteSync
            )
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? {
        return mediaLibrarySession
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        saveCurrentPosition(immediateRemoteSync = true)
        if (!player.playWhenReady || player.mediaItemCount == 0) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        saveCurrentPosition(immediateRemoteSync = true)
        stopPeriodicPositionPersistence()
        mediaLibrarySession?.run {
            player.release()
            release()
        }
        mediaLibrarySession = null
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun buildPlayableMediaItem(book: AudiobookEntry): MediaItem {
        val localFile = book.localFilePath?.let(::File)
        val uri = if (localFile != null && localFile.exists()) {
            Uri.fromFile(localFile)
        } else {
            Uri.EMPTY
        }
        val coverUri = repository.getCoverFile(book)?.let { Uri.fromFile(it) }
        val currentChap = book.chapterAt(
            repository.playerState.value.bookStates[book.id]?.positionMs ?: 0L
        )
        val metadata = MediaMetadata.Builder()
            .setTitle(book.title)
            .setArtist(book.author)
            .setAlbumTitle(book.title)
            .setSubtitle(currentChap?.title ?: book.author)
            .setArtworkUri(coverUri)
            .setIsBrowsable(false)
            .setIsPlayable(true)
            .setMediaType(MediaMetadata.MEDIA_TYPE_AUDIO_BOOK)
            .build()

        return MediaItem.Builder()
            .setMediaId(book.id)
            .setUri(uri)
            .setMediaMetadata(metadata)
            .build()
    }

    private fun buildFolderItem(id: String, title: String, mediaType: Int): MediaItem {
        return MediaItem.Builder()
            .setMediaId(id)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(title)
                    .setIsBrowsable(true)
                    .setIsPlayable(false)
                    .setMediaType(mediaType)
                    .build()
            )
            .build()
    }

    /**
     * Exposes downloaded audiobooks to Android Auto and external MediaBrowser clients.
     */
    private inner class LibrarySessionCallback : MediaLibrarySession.Callback {

        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<MediaItem>> {
            val root = buildFolderItem(NODE_ROOT, "Audiobook Drive", MediaMetadata.MEDIA_TYPE_FOLDER_AUDIO_BOOKS)
            return Futures.immediateFuture(LibraryResult.ofItem(root, params))
        }

        override fun onGetChildren(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            val downloaded = repository.books.value.filter { it.isDownloaded && it.localFilePath != null }
            val bookStates = repository.playerState.value.bookStates

            val items: List<MediaItem> = when (parentId) {
                NODE_ROOT -> listOf(
                    buildFolderItem(NODE_CONTINUE, "Continue Listening", MediaMetadata.MEDIA_TYPE_FOLDER_AUDIO_BOOKS),
                    buildFolderItem(NODE_DOWNLOADED, "Downloaded Books", MediaMetadata.MEDIA_TYPE_FOLDER_AUDIO_BOOKS)
                )
                NODE_CONTINUE -> {
                    downloaded
                        .sortedByDescending { bookStates[it.id]?.lastPlayedEpochMs ?: it.dateAddedEpochMs }
                        .map { buildPlayableMediaItem(it) }
                }
                NODE_DOWNLOADED -> {
                    downloaded
                        .sortedBy { it.title.lowercase() }
                        .map { buildPlayableMediaItem(it) }
                }
                else -> emptyList()
            }
            return Futures.immediateFuture(LibraryResult.ofItemList(ImmutableList.copyOf(items), params))
        }

        override fun onGetItem(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            mediaId: String
        ): ListenableFuture<LibraryResult<MediaItem>> {
            val book = repository.books.value.firstOrNull { it.id == mediaId && it.isDownloaded }
                ?: return Futures.immediateFuture(LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE))
            return Futures.immediateFuture(LibraryResult.ofItem(buildPlayableMediaItem(book), null))
        }

        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>
        ): ListenableFuture<MutableList<MediaItem>> {
            val resolved = mediaItems.mapNotNull { item ->
                if (item.localConfiguration?.uri != null && item.localConfiguration?.uri != Uri.EMPTY) {
                    item
                } else {
                    repository.books.value.firstOrNull { it.id == item.mediaId && it.isDownloaded }
                        ?.let { buildPlayableMediaItem(it) }
                }
            }.toMutableList()
            return Futures.immediateFuture(resolved)
        }

        override fun onSetMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
            startIndex: Int,
            startPositionMs: Long
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val resolved = mediaItems.mapNotNull { item ->
                if (item.localConfiguration?.uri != null && item.localConfiguration?.uri != Uri.EMPTY) {
                    item
                } else {
                    repository.books.value.firstOrNull { it.id == item.mediaId && it.isDownloaded }
                        ?.let { buildPlayableMediaItem(it) }
                }
            }
            val firstId = resolved.firstOrNull()?.mediaId
            val effectiveStartPos = if (startPositionMs != C.TIME_UNSET && startPositionMs > 0L) {
                startPositionMs
            } else if (firstId != null) {
                val saved = repository.playerState.value.bookStates[firstId]
                val rawPos = saved?.positionMs ?: 0L
                val rewind = if (repository.playerState.value.settings.smartRewindEnabled && (saved?.lastPlayedEpochMs ?: 0L) > 0L) {
                    computeSmartRewindMs(System.currentTimeMillis() - saved!!.lastPlayedEpochMs)
                } else {
                    0L
                }
                (rawPos - rewind).coerceAtLeast(0L)
            } else {
                0L
            }

            return Futures.immediateFuture(
                MediaSession.MediaItemsWithStartPosition(
                    resolved,
                    startIndex.coerceAtLeast(0),
                    effectiveStartPos
                )
            )
        }
    }
}
