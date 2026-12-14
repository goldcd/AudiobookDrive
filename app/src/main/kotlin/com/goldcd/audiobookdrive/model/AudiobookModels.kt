package com.goldcd.audiobookdrive.model

import kotlinx.serialization.Serializable
import kotlin.math.roundToInt

@Serializable
data class ChapterInfo(
    val index: Int,
    val title: String,
    val startMs: Long,
    val durationMs: Long
) {
    val endMs: Long get() = startMs + durationMs
}

@Serializable
data class AudiobookEntry(
    val id: String,
    val driveFileId: String? = null,
    val fileName: String,
    val relativePath: String,
    val title: String,
    val author: String,
    val narrator: String = "",
    val description: String = "",
    val sizeBytes: Long = 0L,
    val dateAddedEpochMs: Long = 0L,
    val durationMs: Long = 0L,
    val chapters: List<ChapterInfo> = emptyList(),
    val coverCacheFileName: String? = null,
    val coverBase64Thumb: String? = null,
    val isDownloaded: Boolean = false,
    val localFilePath: String? = null,
    val isMetadataLoaded: Boolean = false
) {
    fun chapterAt(positionMs: Long): ChapterInfo? {
        if (chapters.isEmpty()) return null
        val clamped = positionMs.coerceAtLeast(0L)
        return chapters.lastOrNull { clamped >= it.startMs } ?: chapters.first()
    }

    fun progressFraction(state: BookPlaybackState?): Float {
        val total = (state?.durationMs?.takeIf { it > 0 } ?: durationMs).takeIf { it > 0 } ?: return 0f
        val pos = state?.positionMs ?: 0L
        return (pos.toFloat() / total.toFloat()).coerceIn(0f, 1f)
    }

    fun progressPercent(state: BookPlaybackState?): Int =
        (progressFraction(state) * 100f).roundToInt().coerceIn(0, 100)
}

@Serializable
data class BookPlaybackState(
    val bookId: String,
    val fileName: String = "",
    val title: String = "",
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val playbackSpeed: Float = 1.0f,
    val lastPlayedEpochMs: Long = 0L,
    val isCompleted: Boolean = false
)

@Serializable
enum class ThemePreference(val label: String) {
    SYSTEM("System Default"),
    LIGHT("Light"),
    DARK("Dark")
}

@Serializable
enum class LibrarySortOption(val label: String) {
    DATE_ADDED("Date Added"),
    NAME("Name"),
    AUTHOR("Author"),
    SIZE("Size"),
    DOWNLOADED_STATUS("Downloaded Status")
}

@Serializable
enum class LibrarySourceMode {
    UNCONFIGURED,
    GOOGLE_DRIVE,
    DEMO_LIBRARY
}

@Serializable
data class AppSettings(
    val sourceMode: LibrarySourceMode = LibrarySourceMode.UNCONFIGURED,
    val theme: ThemePreference = ThemePreference.SYSTEM,
    val driveFolderId: String? = null,
    val driveFolderName: String? = null,
    val accountEmail: String? = null,
    val skipForwardSec: Int = 30,
    val skipBackSec: Int = 30,
    val smartRewindEnabled: Boolean = true,
    val defaultPlaybackSpeed: Float = 1.0f,
    val showChapterRemainingTime: Boolean = false,
    val defaultSort: LibrarySortOption = LibrarySortOption.DATE_ADDED,
    val sortAscending: Boolean = false,
    val lastActiveBookId: String? = null,
    val settingsUpdatedEpochMs: Long = 0L
)

@Serializable
data class SyncedPlayerState(
    val schemaVersion: Int = 1,
    val updatedAtEpochMs: Long = 0L,
    val settings: AppSettings = AppSettings(),
    val bookStates: Map<String, BookPlaybackState> = emptyMap()
)

@Serializable
data class SyncedCatalog(
    val schemaVersion: Int = 1,
    val folderId: String = "",
    val updatedAtEpochMs: Long = 0L,
    val books: Map<String, AudiobookEntry> = emptyMap()
)

data class DriveFolderItem(
    val id: String,
    val name: String,
    val modifiedEpochMs: Long = 0L
)

data class SyncStatus(
    val isSyncing: Boolean = false,
    val message: String = "",
    val completedCount: Int = 0,
    val totalCount: Int = 0,
    val lastSyncEpochMs: Long = 0L,
    val errorMessage: String? = null
)
