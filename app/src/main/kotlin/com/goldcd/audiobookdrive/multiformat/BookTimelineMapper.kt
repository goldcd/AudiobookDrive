package com.goldcd.audiobookdrive.multiformat

import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import com.goldcd.audiobookdrive.model.AudiobookEntry
import java.io.File

/**
 * Stateless adapter between a logical [AudiobookEntry] (1 file or N concatenated files) and
 * Media3 [Player] playlist indices + per-track positions.
 *
 * When `book.tracks` is empty (standard single-file `.m4b`), every method acts as a direct 1:1
 * passthrough (`mediaItemIndex = 0`, `offsetMs = bookPositionMs`).
 */
object BookTimelineMapper {

    data class PlayerSeekTarget(
        val mediaItemIndex: Int,
        val trackPositionMs: Long
    )

    fun buildPlayableMediaItems(
        book: AudiobookEntry,
        coverUri: Uri?,
        subtitle: String? = null
    ): List<MediaItem> {
        val resolvedSubtitle = subtitle ?: book.author
        val sharedMetadata = MediaMetadata.Builder()
            .setTitle(book.title)
            .setArtist(book.author)
            .setAlbumTitle(book.title)
            .setSubtitle(resolvedSubtitle)
            .setArtworkUri(coverUri)
            .setIsBrowsable(false)
            .setIsPlayable(true)
            .setMediaType(MediaMetadata.MEDIA_TYPE_AUDIO_BOOK)
            .build()

        if (!book.isMultiTrack) {
            val localFile = book.localFilePath?.let(::File)
            val uri = if (localFile != null && localFile.exists()) {
                Uri.fromFile(localFile)
            } else {
                Uri.EMPTY
            }
            return listOf(
                MediaItem.Builder()
                    .setMediaId(book.id)
                    .setUri(uri)
                    .setMediaMetadata(sharedMetadata)
                    .build()
            )
        }

        val trackItems = book.tracks.mapNotNull { track ->
            val file = track.localFilePath?.let(::File)
            if (file == null || !file.exists()) return@mapNotNull null
            MediaItem.Builder()
                .setMediaId(book.id)
                .setUri(Uri.fromFile(file))
                .setMediaMetadata(sharedMetadata)
                .build()
        }
        return trackItems
    }

    /**
     * Converts an absolute elapsed book position (`0 .. book.durationMs`) into
     * `(mediaItemIndex, inTrackPositionMs)` across concatenated audio tracks.
     */
    fun resolvePlayerSeekTarget(
        book: AudiobookEntry,
        bookPositionMs: Long
    ): PlayerSeekTarget {
        val totalDur = book.durationMs
        val clampedBookPos = if (totalDur > 0L) {
            bookPositionMs.coerceIn(0L, totalDur)
        } else {
            bookPositionMs.coerceAtLeast(0L)
        }

        if (!book.isMultiTrack) {
            return PlayerSeekTarget(mediaItemIndex = 0, trackPositionMs = clampedBookPos)
        }

        var cumulativeStartMs = 0L
        for (idx in book.tracks.indices) {
            val trackDur = book.tracks[idx].durationMs.coerceAtLeast(0L)
            val isLast = idx == book.tracks.lastIndex
            if (isLast || (trackDur > 0L && clampedBookPos < cumulativeStartMs + trackDur)) {
                val offsetInTrack = (clampedBookPos - cumulativeStartMs).coerceAtLeast(0L)
                val boundedOffset = if (!isLast && trackDur > 0L) {
                    offsetInTrack.coerceAtMost(trackDur)
                } else {
                    offsetInTrack
                }
                return PlayerSeekTarget(mediaItemIndex = idx, trackPositionMs = boundedOffset)
            }
            cumulativeStartMs += trackDur
        }
        return PlayerSeekTarget(mediaItemIndex = 0, trackPositionMs = 0L)
    }

    /**
     * Converts `(mediaItemIndex, inTrackPositionMs)` reported by ExoPlayer/MediaController back
     * into the single absolute elapsed book position (`0 .. book.durationMs`).
     */
    fun computeAbsoluteBookPositionMs(
        book: AudiobookEntry?,
        mediaItemIndex: Int,
        trackPositionMs: Long
    ): Long {
        val safeTrackPos = trackPositionMs.coerceAtLeast(0L)
        if (book == null || !book.isMultiTrack) {
            return safeTrackPos
        }
        val safeIdx = mediaItemIndex.coerceIn(0, book.tracks.lastIndex)
        var prefixMs = 0L
        for (i in 0 until safeIdx) {
            prefixMs += book.tracks[i].durationMs.coerceAtLeast(0L)
        }
        val total = prefixMs + safeTrackPos
        return if (book.durationMs > 0L) total.coerceAtMost(book.durationMs) else total
    }

    fun currentAbsoluteBookPositionMs(player: Player, book: AudiobookEntry?): Long {
        return computeAbsoluteBookPositionMs(
            book = book,
            mediaItemIndex = player.currentMediaItemIndex,
            trackPositionMs = player.currentPosition
        )
    }

    fun totalBookDurationMs(player: Player, book: AudiobookEntry?): Long {
        if (book != null && book.isMultiTrack && book.durationMs > 0L) {
            return book.durationMs
        }
        return player.duration.takeIf { it > 0L } ?: book?.durationMs ?: 0L
    }

    fun seekPlayerToBookPosition(player: Player, book: AudiobookEntry, targetBookPositionMs: Long) {
        val target = resolvePlayerSeekTarget(book, targetBookPositionMs)
        if (!book.isMultiTrack || player.mediaItemCount <= 1) {
            player.seekTo(target.trackPositionMs)
        } else {
            val boundedIdx = target.mediaItemIndex.coerceIn(0, player.mediaItemCount - 1)
            player.seekTo(boundedIdx, target.trackPositionMs)
        }
    }
}
