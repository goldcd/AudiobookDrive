package com.goldcd.audiobookdrive.model

import kotlinx.serialization.Serializable
import kotlin.math.roundToInt

@Serializable
enum class LibraryProvider(val label: String) {
    GOOGLE_DRIVE("Google Drive")
    // Future cloud providers (e.g. DROPBOX, ONEDRIVE, WEBDAV) plug in here
}

object LibraryColorPalette {
    const val OCEAN_BLUE: Long = 0xFF3B82F6L
    const val EMERALD: Long = 0xFF10B981L
    const val AMBER: Long = 0xFFF59E0BL
    const val VIOLET: Long = 0xFF8B5CF6L
    const val ROSE: Long = 0xFFF43F5EL
    const val TEAL: Long = 0xFF14B8A6L
    const val CORAL: Long = 0xFFF97316L
    const val INDIGO: Long = 0xFF6366F1L

    val presets: List<Pair<String, Long>> = listOf(
        "Blue" to OCEAN_BLUE,
        "Emerald" to EMERALD,
        "Amber" to AMBER,
        "Violet" to VIOLET,
        "Rose" to ROSE,
        "Teal" to TEAL,
        "Coral" to CORAL,
        "Indigo" to INDIGO
    )

    val DEFAULT_COLOR: Long = OCEAN_BLUE

    fun pickNextColor(existingColors: Collection<Long>): Long {
        val used = existingColors.toSet()
        return presets.firstOrNull { it.second !in used }?.second
            ?: presets[existingColors.size % presets.size].second
    }
}

@Serializable
data class LibraryMount(
    val id: String,
    val provider: LibraryProvider = LibraryProvider.GOOGLE_DRIVE,
    val remoteFolderId: String,
    val displayName: String,
    val colorArgb: Long = LibraryColorPalette.DEFAULT_COLOR,
    val folderPath: String = "",
    val ownerName: String? = null,
    val ownerEmail: String? = null,
    val isSharedWithMe: Boolean = false,
    val addedAtEpochMs: Long = 0L,
    val lastSyncEpochMs: Long = 0L,
    val lastSyncError: String? = null
) {
    companion object {
        fun buildId(provider: LibraryProvider, remoteFolderId: String): String =
            "${provider.name.lowercase()}_$remoteFolderId"
    }
}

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
enum class MetadataSourceStatus(val label: String) {
    EMBEDDED("Embedded"),
    GENERATED("Generated"),
    EDITED("Edited")
}

@Serializable
enum class ChapterSegmentationMode(val label: String) {
    EMBEDDED("Embedded"),
    FILE("By File"),
    DURATION("By Duration")
}

@Serializable
data class AudioTrackFile(
    val id: String,
    val fileName: String,
    val relativePath: String,
    val sizeBytes: Long = 0L,
    val durationMs: Long = 0L,
    val trackTitle: String? = null,
    val localFilePath: String? = null
)

@Serializable
data class BookMetadataOverride(
    val bookId: String,
    val title: String? = null,
    val author: String? = null,
    val narrator: String? = null,
    val chapterMode: ChapterSegmentationMode? = null,
    val isCleared: Boolean = false,
    val updatedAtEpochMs: Long = 0L
) {
    val isActive: Boolean
        get() = !isCleared && (
            !title.isNullOrBlank() ||
                !author.isNullOrBlank() ||
                narrator != null ||
                chapterMode != null
            )
}

@Serializable
data class AudiobookEntry(
    val id: String,
    val provider: LibraryProvider = LibraryProvider.GOOGLE_DRIVE,
    val remoteFileId: String? = null,
    val driveFileId: String? = null, // retained for v1 catalog JSON compatibility
    val libraryId: String? = null,   // null when source library was removed (local-only book)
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
    val tracks: List<AudioTrackFile> = emptyList(),
    val embeddedChapters: List<ChapterInfo> = emptyList(),
    val baseTitle: String = "",
    val baseAuthor: String = "",
    val baseNarrator: String = "",
    val baseMetadataStatus: MetadataSourceStatus = MetadataSourceStatus.EMBEDDED,
    val defaultChapterMode: ChapterSegmentationMode = ChapterSegmentationMode.EMBEDDED,
    val metadataStatus: MetadataSourceStatus = MetadataSourceStatus.EMBEDDED,
    val activeChapterMode: ChapterSegmentationMode = ChapterSegmentationMode.EMBEDDED,
    val coverCacheFileName: String? = null,
    val coverBase64Thumb: String? = null,
    val isDownloaded: Boolean = false,
    val localFilePath: String? = null,
    val isMetadataLoaded: Boolean = false
) {
    val effectiveRemoteFileId: String?
        get() = remoteFileId ?: driveFileId

    val isMultiTrack: Boolean
        get() = tracks.isNotEmpty()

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
    val libraries: List<LibraryMount> = emptyList(),
    // Legacy v1 single-folder fields retained strictly for automatic migration
    val sourceMode: LibrarySourceMode = LibrarySourceMode.UNCONFIGURED,
    val driveFolderId: String? = null,
    val driveFolderName: String? = null,
    val theme: ThemePreference = ThemePreference.SYSTEM,
    val accountEmail: String? = null,
    val skipForwardSec: Int = 30,
    val skipBackSec: Int = 30,
    val smartRewindEnabled: Boolean = true,
    val warnOnMobileDataDownload: Boolean = true,
    val generatedChapterMinutes: Int = 30,
    val defaultPlaybackSpeed: Float = 1.0f,
    val showChapterRemainingTime: Boolean = false,
    val defaultSort: LibrarySortOption = LibrarySortOption.DATE_ADDED,
    val sortAscending: Boolean = false,
    val lastActiveBookId: String? = null,
    val settingsUpdatedEpochMs: Long = 0L
) {
    val hasConfiguredLibraries: Boolean
        get() = libraries.isNotEmpty()

    /**
     * Automatically migrates v1 single-folder settings into the unified multi-library list.
     */
    fun migratedIfNeeded(): AppSettings {
        if (libraries.isEmpty() && !driveFolderId.isNullOrBlank()) {
            val migratedMount = LibraryMount(
                id = LibraryMount.buildId(LibraryProvider.GOOGLE_DRIVE, driveFolderId),
                provider = LibraryProvider.GOOGLE_DRIVE,
                remoteFolderId = driveFolderId,
                displayName = driveFolderName?.takeIf { it.isNotBlank() } ?: "My Audiobooks",
                colorArgb = LibraryColorPalette.DEFAULT_COLOR,
                folderPath = driveFolderName.orEmpty(),
                ownerEmail = accountEmail,
                isSharedWithMe = false,
                addedAtEpochMs = settingsUpdatedEpochMs.takeIf { it > 0L } ?: System.currentTimeMillis()
            )
            return copy(
                libraries = listOf(migratedMount),
                sourceMode = LibrarySourceMode.GOOGLE_DRIVE,
                driveFolderId = null,
                driveFolderName = null
            )
        }
        return this
    }
}

@Serializable
data class SyncedPlayerState(
    val schemaVersion: Int = 2,
    val updatedAtEpochMs: Long = 0L,
    val settings: AppSettings = AppSettings(),
    val bookStates: Map<String, BookPlaybackState> = emptyMap(),
    val bookOverrides: Map<String, BookMetadataOverride> = emptyMap()
) {
    fun migratedIfNeeded(): SyncedPlayerState {
        val migratedSettings = settings.migratedIfNeeded()
        return if (migratedSettings !== settings || schemaVersion < 2) {
            copy(schemaVersion = 2, settings = migratedSettings)
        } else {
            this
        }
    }
}

@Serializable
data class SyncedCatalog(
    val schemaVersion: Int = 2,
    val libraryId: String = "",
    val folderId: String = "",
    val updatedAtEpochMs: Long = 0L,
    val books: Map<String, AudiobookEntry> = emptyMap()
)

data class DriveFolderItem(
    val id: String,
    val name: String,
    val modifiedEpochMs: Long = 0L,
    val ownerName: String? = null,
    val ownerEmail: String? = null,
    val isShared: Boolean = false
)

data class SyncStatus(
    val isSyncing: Boolean = false,
    val message: String = "",
    val completedCount: Int = 0,
    val totalCount: Int = 0,
    val lastSyncEpochMs: Long = 0L,
    val errorMessage: String? = null
)
