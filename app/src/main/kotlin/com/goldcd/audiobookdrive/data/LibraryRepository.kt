package com.goldcd.audiobookdrive.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import com.goldcd.audiobookdrive.drive.GoogleAuthManager
import com.goldcd.audiobookdrive.drive.GoogleDriveClient
import com.goldcd.audiobookdrive.m4b.FileByteRangeSource
import com.goldcd.audiobookdrive.m4b.M4bMetadataParser
import com.goldcd.audiobookdrive.m4b.ParsedM4bMetadata
import com.goldcd.audiobookdrive.model.AppSettings
import com.goldcd.audiobookdrive.model.AudiobookEntry
import com.goldcd.audiobookdrive.model.BookMetadataOverride
import com.goldcd.audiobookdrive.model.BookPlaybackState
import com.goldcd.audiobookdrive.model.ChapterSegmentationMode
import com.goldcd.audiobookdrive.model.DriveFolderItem
import com.goldcd.audiobookdrive.model.LibraryColorPalette
import com.goldcd.audiobookdrive.model.LibraryMount
import com.goldcd.audiobookdrive.model.LibraryProvider
import com.goldcd.audiobookdrive.model.LibrarySourceMode
import com.goldcd.audiobookdrive.model.SyncStatus
import com.goldcd.audiobookdrive.model.SyncedCatalog
import com.goldcd.audiobookdrive.model.SyncedPlayerState
import com.goldcd.audiobookdrive.multiformat.ClusteredMultiFormatBook
import com.goldcd.audiobookdrive.multiformat.MultiFormatBookFacade
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

enum class RemotePositionSyncPolicy {
    IMMEDIATE,
    DEBOUNCED_SEEK,
    PERIODIC_PLAYBACK
}

class LibraryRepository(
    private val context: Context,
    val authManager: GoogleAuthManager,
    val driveClient: GoogleDriveClient
) {
    companion object {
        const val STATE_JSON_FILENAME = "audiobookdrive_state.json"
        const val LEGACY_CATALOG_JSON_FILENAME = "audiobookdrive_catalog.json"
        const val UNLINKED_LOCAL_JSON_FILENAME = "audiobookdrive_unlinked_local.json"
        const val CURRENT_CATALOG_SCHEMA_VERSION = 3

        fun mergePlayerStates(local: SyncedPlayerState, remote: SyncedPlayerState): SyncedPlayerState {
            val localNorm = local.migratedIfNeeded()
            val remoteNorm = remote.migratedIfNeeded()

            val mergedBooks = HashMap<String, BookPlaybackState>()
            for ((id, state) in localNorm.bookStates) {
                mergedBooks[id] = state
            }
            for ((id, rState) in remoteNorm.bookStates) {
                val lState = mergedBooks[id]
                if (lState == null || rState.lastPlayedEpochMs > lState.lastPlayedEpochMs) {
                    mergedBooks[id] = rState
                }
            }
            val mergedOverrides = HashMap<String, BookMetadataOverride>()
            for ((id, ov) in localNorm.bookOverrides) {
                mergedOverrides[id] = ov
            }
            for ((id, rOv) in remoteNorm.bookOverrides) {
                val lOv = mergedOverrides[id]
                if (lOv == null || rOv.updatedAtEpochMs > lOv.updatedAtEpochMs) {
                    mergedOverrides[id] = rOv
                }
            }
            val newerSettings = when {
                remoteNorm.settings.settingsUpdatedEpochMs > localNorm.settings.settingsUpdatedEpochMs -> {
                    remoteNorm.settings.copy(
                        accountEmail = localNorm.settings.accountEmail ?: remoteNorm.settings.accountEmail
                    )
                }
                localNorm.settings.libraries.isEmpty() && remoteNorm.settings.libraries.isNotEmpty() &&
                    localNorm.settings.settingsUpdatedEpochMs == 0L -> {
                    remoteNorm.settings.copy(
                        accountEmail = localNorm.settings.accountEmail ?: remoteNorm.settings.accountEmail
                    )
                }
                else -> localNorm.settings
            }
            return SyncedPlayerState(
                schemaVersion = 2,
                updatedAtEpochMs = maxOf(
                    localNorm.updatedAtEpochMs,
                    remoteNorm.updatedAtEpochMs,
                    System.currentTimeMillis()
                ),
                settings = newerSettings,
                bookStates = mergedBooks,
                bookOverrides = mergedOverrides
            )
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val diskMutex = Mutex()
    private val syncMutex = Mutex()
    private val stateSyncMutex = Mutex()
    private val initialLoadDeferred = CompletableDeferred<Unit>()

    @Volatile
    private var lastRemoteStateSyncEpochMs: Long = 0L
    private var periodicCheckpointJob: Job? = null

    @Volatile
    var onExternalWidgetRefreshRequested: ((Boolean) -> Unit)? = null

    private val json = Json {
        prettyPrint = false
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val audiobooksDir: File by lazy {
        (context.getExternalFilesDir("audiobooks") ?: File(context.filesDir, "audiobooks")).apply { mkdirs() }
    }

    val coversDir: File by lazy {
        File(context.filesDir, "covers").apply { mkdirs() }
    }

    private val localStateFile: File by lazy { File(context.filesDir, STATE_JSON_FILENAME) }
    private val legacyCatalogFile: File by lazy { File(context.filesDir, LEGACY_CATALOG_JSON_FILENAME) }
    private val unlinkedLocalFile: File by lazy { File(context.filesDir, UNLINKED_LOCAL_JSON_FILENAME) }

    private val _playerState = MutableStateFlow(SyncedPlayerState())
    val playerState: StateFlow<SyncedPlayerState> = _playerState.asStateFlow()

    private val _books = MutableStateFlow<List<AudiobookEntry>>(emptyList())
    val books: StateFlow<List<AudiobookEntry>> = _books.asStateFlow()

    private val _syncStatus = MutableStateFlow(SyncStatus())
    val syncStatus: StateFlow<SyncStatus> = _syncStatus.asStateFlow()

    private val _downloadProgress = MutableStateFlow<Map<String, Float>>(emptyMap())
    val downloadProgress: StateFlow<Map<String, Float>> = _downloadProgress.asStateFlow()

    private val activeDownloads = ConcurrentHashMap<String, Job>()
    private var debouncedRemoteSyncJob: Job? = null

    init {
        scope.launch {
            try {
                loadFromLocalDisk()
            } finally {
                initialLoadDeferred.complete(Unit)
            }
            upgradeDownloadedBookCovers()
            notifyWidgetsChanged()

            if (_playerState.value.settings.hasConfiguredLibraries ||
                !_playerState.value.settings.accountEmail.isNullOrBlank()
            ) {
                syncLibraryWithRemote(pushOnly = false)
            }
        }
    }

    suspend fun awaitInitialLoad() {
        initialLoadDeferred.await()
    }

    private fun notifyWidgetsChanged(forceEvenIfScreenOff: Boolean = false) {
        onExternalWidgetRefreshRequested?.invoke(forceEvenIfScreenOff)
    }

    private fun catalogFileNameFor(libraryId: String): String =
        "audiobookdrive_catalog_${safeFileStem(libraryId)}.json"

    private fun localCatalogFileFor(libraryId: String): File =
        File(context.filesDir, catalogFileNameFor(libraryId))

    private suspend fun loadFromLocalDisk() {
        var didMigrateState = false
        diskMutex.withLock {
            if (localStateFile.exists()) {
                runCatching {
                    json.decodeFromString<SyncedPlayerState>(localStateFile.readText())
                }.onSuccess { rawLoaded ->
                    val migrated = rawLoaded.migratedIfNeeded()
                    didMigrateState = migrated != rawLoaded
                    _playerState.value = migrated
                }
            }

            val libraries = _playerState.value.settings.libraries
            val assembled = LinkedHashMap<String, AudiobookEntry>()

            // Migrate legacy v1 catalog file into the single migrated library if needed
            if (libraries.size == 1 && legacyCatalogFile.exists()) {
                val firstLib = libraries.first()
                val targetFile = localCatalogFileFor(firstLib.id)
                if (!targetFile.exists()) {
                    runCatching {
                        val legacyCat = json.decodeFromString<SyncedCatalog>(legacyCatalogFile.readText())
                        val upgradedBooks = legacyCat.books.mapValues { (_, entry) ->
                            entry.copy(
                                provider = firstLib.provider,
                                remoteFileId = entry.effectiveRemoteFileId ?: entry.id,
                                libraryId = firstLib.id
                            )
                        }
                        val migratedCat = SyncedCatalog(
                            schemaVersion = 2,
                            libraryId = firstLib.id,
                            folderId = firstLib.remoteFolderId,
                            updatedAtEpochMs = legacyCat.updatedAtEpochMs,
                            books = upgradedBooks
                        )
                        targetFile.writeText(json.encodeToString(migratedCat))
                    }
                }
            }

            // 1. Load cached catalogs for all currently mounted libraries
            for (lib in libraries) {
                val catFile = localCatalogFileFor(lib.id)
                if (catFile.exists()) {
                    runCatching {
                        json.decodeFromString<SyncedCatalog>(catFile.readText())
                    }.onSuccess { catalog ->
                        for (rawEntry in catalog.books.values) {
                            val entry = sanitizeLoadedCatalogEntry(rawEntry, catalog.schemaVersion)
                            if (!assembled.containsKey(entry.id)) {
                                assembled[entry.id] = hydrateLocalFiles(
                                    entry.copy(
                                        libraryId = lib.id,
                                        provider = lib.provider,
                                        remoteFileId = entry.effectiveRemoteFileId ?: entry.id
                                    )
                                )
                            }
                        }
                    }
                }
            }

            // 2. Load any unlinked local-only books (downloaded books whose source library was later removed)
            if (unlinkedLocalFile.exists()) {
                runCatching {
                    json.decodeFromString<SyncedCatalog>(unlinkedLocalFile.readText())
                }.onSuccess { unlinkedCat ->
                    for (entry in unlinkedCat.books.values) {
                        if (!assembled.containsKey(entry.id)) {
                            val hydrated = hydrateLocalFiles(entry.copy(libraryId = null))
                            if (hydrated.isDownloaded && hydrated.localFilePath != null) {
                                assembled[hydrated.id] = hydrated
                            }
                        }
                    }
                }
            }

            _books.value = assembled.values.toList()
        }

        if (didMigrateState) {
            persistStateLocally()
        }
    }

    private fun safeFileStem(value: String): String =
        value.replace(Regex("[^A-Za-z0-9._-]"), "_")

    private fun localAudioFileFor(bookId: String): File {
        return File(audiobooksDir, "${safeFileStem(bookId)}.m4b")
    }

    private fun fullCoverFileFor(bookId: String): File =
        File(coversDir, "${safeFileStem(bookId)}_full.jpg")

    private fun thumbCoverFileFor(bookId: String): File =
        File(coversDir, "${safeFileStem(bookId)}_thumb.jpg")

    fun getCoverFile(book: AudiobookEntry): File? {
        val fullFile = fullCoverFileFor(book.id)
        if (fullFile.exists() && fullFile.length() > 0L) return fullFile

        val thumbFile = thumbCoverFileFor(book.id)
        if (thumbFile.exists() && thumbFile.length() > 0L) return thumbFile

        if (!book.coverBase64Thumb.isNullOrBlank()) {
            runCatching {
                val bytes = Base64.decode(book.coverBase64Thumb, Base64.DEFAULT)
                thumbFile.writeBytes(bytes)
                return thumbFile
            }
        }
        return null
    }

    fun isBookUnlinked(book: AudiobookEntry): Boolean {
        val libId = book.libraryId ?: return true
        return _playerState.value.settings.libraries.none { it.id == libId }
    }

    private fun sanitizeLoadedCatalogEntry(
        entry: AudiobookEntry,
        catalogSchemaVersion: Int
    ): AudiobookEntry {
        if (!entry.isMultiTrack && entry.isMetadataLoaded) {
            if (entry.durationMs <= 0L) {
                return entry.copy(isMetadataLoaded = false)
            }
            if (catalogSchemaVersion < CURRENT_CATALOG_SCHEMA_VERSION) {
                val fb = M4bMetadataParser.fallbackFromFileName(entry.fileName)
                val fbTitle = fb.title ?: entry.fileName
                val fbAuthor = fb.author ?: "Unknown Author"
                val curTitle = entry.baseTitle.ifBlank { entry.title }
                val curAuthor = entry.baseAuthor.ifBlank { entry.author }
                if (curTitle == fbTitle && curAuthor == fbAuthor) {
                    // Heal v1.3.0-v1.3.2 entries where placeholder baseTitle/baseAuthor
                    // masked the parsed embedded M4B title and author.
                    return entry.copy(
                        title = fbTitle,
                        author = fbAuthor,
                        baseTitle = "",
                        baseAuthor = "",
                        isMetadataLoaded = false
                    )
                }
            }
        }
        return entry
    }

    private fun projectEntry(entry: AudiobookEntry): AudiobookEntry {
        val state = _playerState.value
        return MultiFormatBookFacade.applyOverridesAndChapters(
            rawEntry = entry,
            overrides = state.bookOverrides,
            generatedChapterMinutes = state.settings.generatedChapterMinutes
        )
    }

    private fun reprojectAllBooks() {
        _books.update { list -> list.map { projectEntry(it) } }
    }

    private fun hydrateLocalFiles(entry: AudiobookEntry): AudiobookEntry {
        if (!entry.coverBase64Thumb.isNullOrBlank()) {
            val thumbFile = thumbCoverFileFor(entry.id)
            if (!thumbFile.exists()) {
                runCatching {
                    thumbFile.writeBytes(Base64.decode(entry.coverBase64Thumb, Base64.DEFAULT))
                }
            }
        }
        val activeCoverName = when {
            fullCoverFileFor(entry.id).exists() -> fullCoverFileFor(entry.id).name
            thumbCoverFileFor(entry.id).exists() -> thumbCoverFileFor(entry.id).name
            else -> entry.coverCacheFileName
        }

        val hydrated = if (entry.isMultiTrack) {
            MultiFormatBookFacade.hydrateMultiTrackLocalState(
                audiobooksDir,
                entry.copy(
                    remoteFileId = entry.effectiveRemoteFileId ?: entry.id,
                    coverCacheFileName = activeCoverName
                )
            )
        } else {
            val localFile = localAudioFileFor(entry.id)
            val exists = localFile.exists() && localFile.length() > 0L
            entry.copy(
                remoteFileId = entry.effectiveRemoteFileId ?: entry.id,
                coverCacheFileName = activeCoverName,
                isDownloaded = exists,
                localFilePath = if (exists) localFile.absolutePath else null
            )
        }
        return projectEntry(hydrated)
    }

    private suspend fun upgradeDownloadedBookCovers() {
        val snapshot = _books.value
        for (book in snapshot) {
            if (book.isMultiTrack) continue
            val localPath = book.localFilePath ?: continue
            val localFile = File(localPath)
            val fullCover = fullCoverFileFor(book.id)
            if (localFile.exists() && (!fullCover.exists() || fullCover.length() == 0L)) {
                runCatching {
                    val parsed = M4bMetadataParser.parse(FileByteRangeSource(localFile), book.fileName)
                    val (coverName, _) = cacheCoverArt(book.id, parsed.coverBytes)
                    if (coverName != null) {
                        _books.update { list ->
                            list.map {
                                if (it.id == book.id) it.copy(coverCacheFileName = coverName) else it
                            }
                        }
                    }
                }
            }
        }
    }

    fun getLocalStorageUsedBytes(): Long {
        val m4bBytes = audiobooksDir.listFiles()?.filter { it.isFile && it.name.endsWith(".m4b") }
            ?.sumOf { it.length() } ?: 0L
        val multiTrackBytes = MultiFormatBookFacade.measureMultiTrackLocalBytes(audiobooksDir)
        return m4bBytes + multiTrackBytes
    }

    fun exportPlayerStateJsonString(): String = json.encodeToString(_playerState.value)

    suspend fun updateSettings(transform: (AppSettings) -> AppSettings) {
        val prevMinutes = _playerState.value.settings.generatedChapterMinutes
        val now = System.currentTimeMillis()
        _playerState.update { current ->
            val updated = transform(current.settings)
            val effectiveMode = if (updated.libraries.isNotEmpty()) {
                LibrarySourceMode.GOOGLE_DRIVE
            } else {
                LibrarySourceMode.UNCONFIGURED
            }
            current.copy(
                updatedAtEpochMs = now,
                settings = updated.copy(
                    sourceMode = effectiveMode,
                    settingsUpdatedEpochMs = now
                )
            )
        }
        if (_playerState.value.settings.generatedChapterMinutes != prevMinutes) {
            reprojectAllBooks()
        }
        persistStateLocally()
        notifyWidgetsChanged()
        scheduleRemoteStateBackup(delayMs = 1_500L)
    }

    suspend fun saveBookMetadataOverride(
        bookId: String,
        title: String,
        author: String,
        narrator: String,
        chapterMode: ChapterSegmentationMode
    ) {
        val now = System.currentTimeMillis()
        val override = BookMetadataOverride(
            bookId = bookId,
            title = title.trim(),
            author = author.trim(),
            narrator = narrator.trim(),
            chapterMode = chapterMode,
            isCleared = false,
            updatedAtEpochMs = now
        )
        _playerState.update { current ->
            current.copy(
                updatedAtEpochMs = now,
                bookOverrides = current.bookOverrides + (bookId to override)
            )
        }
        reprojectAllBooks()
        persistStateLocally()
        notifyWidgetsChanged()
        scheduleRemoteStateBackup(delayMs = 1_500L)
    }

    suspend fun clearBookMetadataOverride(bookId: String) {
        val now = System.currentTimeMillis()
        val tombstone = BookMetadataOverride(
            bookId = bookId,
            isCleared = true,
            updatedAtEpochMs = now
        )
        _playerState.update { current ->
            current.copy(
                updatedAtEpochMs = now,
                bookOverrides = current.bookOverrides + (bookId to tombstone)
            )
        }
        reprojectAllBooks()
        persistStateLocally()
        notifyWidgetsChanged()
        scheduleRemoteStateBackup(delayMs = 1_500L)
    }

    suspend fun updateBookPosition(
        book: AudiobookEntry,
        positionMs: Long,
        durationMs: Long,
        playbackSpeed: Float,
        syncPolicy: RemotePositionSyncPolicy = RemotePositionSyncPolicy.DEBOUNCED_SEEK
    ) {
        val now = System.currentTimeMillis()
        val resolvedDuration = durationMs.takeIf { it > 0 } ?: book.durationMs
        val completed = resolvedDuration > 0 && positionMs >= (resolvedDuration - 5_000L).coerceAtLeast(1L)

        _playerState.update { current ->
            val updatedBookState = BookPlaybackState(
                bookId = book.id,
                fileName = book.fileName,
                title = book.title,
                positionMs = positionMs.coerceAtLeast(0L),
                durationMs = resolvedDuration,
                playbackSpeed = playbackSpeed,
                lastPlayedEpochMs = now,
                isCompleted = completed
            )
            current.copy(
                updatedAtEpochMs = now,
                settings = current.settings.copy(lastActiveBookId = book.id),
                bookStates = current.bookStates + (book.id to updatedBookState)
            )
        }
        persistStateLocally()
        when (syncPolicy) {
            RemotePositionSyncPolicy.IMMEDIATE -> {
                notifyWidgetsChanged()
                scheduleRemoteStateBackup(delayMs = 300L)
            }
            RemotePositionSyncPolicy.DEBOUNCED_SEEK -> {
                scheduleRemoteStateBackup(delayMs = 8_000L)
            }
            RemotePositionSyncPolicy.PERIODIC_PLAYBACK -> {
                // Non-chatty 10-minute safety checkpoint during continuous playback
                val elapsedSinceLastSync = now - lastRemoteStateSyncEpochMs
                if (elapsedSinceLastSync >= 10 * 60_000L && periodicCheckpointJob?.isActive != true) {
                    periodicCheckpointJob = scope.launch {
                        runCatching { syncStateWithAppDataFolder() }
                    }
                }
            }
        }
    }

    private suspend fun persistStateLocally() {
        val snapshot = _playerState.value
        diskMutex.withLock {
            withContext(Dispatchers.IO) {
                atomicWriteText(localStateFile, json.encodeToString(snapshot))
            }
        }
    }

    private suspend fun persistLibraryCatalogLocally(
        library: LibraryMount,
        entries: List<AudiobookEntry>
    ): String {
        val catalog = SyncedCatalog(
            schemaVersion = CURRENT_CATALOG_SCHEMA_VERSION,
            libraryId = library.id,
            folderId = library.remoteFolderId,
            updatedAtEpochMs = System.currentTimeMillis(),
            books = entries.associateBy { it.id }.mapValues { (_, b) ->
                b.copy(
                    libraryId = library.id,
                    isDownloaded = false,
                    localFilePath = null,
                    tracks = b.tracks.map { t -> t.copy(localFilePath = null) }
                )
            }
        )
        val encoded = json.encodeToString(catalog)
        diskMutex.withLock {
            withContext(Dispatchers.IO) {
                atomicWriteText(localCatalogFileFor(library.id), encoded)
            }
        }
        return encoded
    }

    private suspend fun persistUnlinkedLocalBooks(entries: List<AudiobookEntry>) {
        val unlinkedDownloaded = entries.filter {
            isBookUnlinked(it) && it.isDownloaded && !it.localFilePath.isNullOrBlank()
        }
        diskMutex.withLock {
            withContext(Dispatchers.IO) {
                if (unlinkedDownloaded.isEmpty()) {
                    if (unlinkedLocalFile.exists()) unlinkedLocalFile.delete()
                } else {
                    val cat = SyncedCatalog(
                        schemaVersion = 2,
                        libraryId = "",
                        folderId = "",
                        updatedAtEpochMs = System.currentTimeMillis(),
                        books = unlinkedDownloaded.associateBy { it.id }.mapValues { (_, b) ->
                            b.copy(libraryId = null)
                        }
                    )
                    atomicWriteText(unlinkedLocalFile, json.encodeToString(cat))
                }
            }
        }
    }

    private fun atomicWriteText(targetFile: File, content: String) {
        targetFile.parentFile?.mkdirs()
        val tmp = File(targetFile.parentFile, "${targetFile.name}.tmp")
        tmp.writeText(content)
        if (targetFile.exists()) targetFile.delete()
        if (!tmp.renameTo(targetFile)) {
            tmp.copyTo(targetFile, overwrite = true)
            tmp.delete()
        }
    }

    private fun scheduleRemoteStateBackup(delayMs: Long) {
        debouncedRemoteSyncJob?.cancel()
        debouncedRemoteSyncJob = scope.launch {
            delay(delayMs)
            runCatching {
                syncStateWithAppDataFolder()
            }
        }
    }

    /**
     * Triggered when the app returns to the foreground so listening progress or library changes
     * made on another device are automatically pulled and merged without needing a manual sync button.
     */
    fun onAppForegrounded() {
        scope.launch {
            awaitInitialLoad()
            val settings = _playerState.value.settings
            if (!settings.hasConfiguredLibraries && settings.accountEmail.isNullOrBlank()) return@launch
            if (_syncStatus.value.isSyncing) return@launch
            if (System.currentTimeMillis() - lastRemoteStateSyncEpochMs < 20_000L) return@launch

            val beforeLibIds = settings.libraries.map { it.id }
            runCatching {
                syncStateWithAppDataFolder()
            }.onSuccess {
                val afterLibIds = _playerState.value.settings.libraries.map { it.id }
                if (afterLibIds != beforeLibIds && afterLibIds.isNotEmpty()) {
                    syncLibraryWithRemote(pushOnly = false)
                }
            }
        }
    }

    /**
     * Reads `audiobookdrive_state.json` from Google Drive's hidden `appDataFolder` (falling back
     * once to a user-owned legacy My Drive state file if `appDataFolder` is brand-new), merges
     * settings & per-book listening progress, and writes the merged state back to `appDataFolder`.
     */
    private suspend fun syncStateWithAppDataFolder() {
        stateSyncMutex.withLock {
            var remoteRaw = driveClient.readAppDataJson(STATE_JSON_FILENAME)
            if (remoteRaw.isNullOrBlank()) {
                // One-time read-only migration from legacy v1 My Drive file if user is upgrading/reinstalling
                remoteRaw = driveClient.readLegacyMyDriveJsonOnce(STATE_JSON_FILENAME)
            }
            if (!remoteRaw.isNullOrBlank()) {
                runCatching {
                    json.decodeFromString<SyncedPlayerState>(remoteRaw)
                }.onSuccess { remoteDecoded ->
                    val merged = mergePlayerStates(_playerState.value, remoteDecoded)
                    _playerState.value = merged
                    reprojectAllBooks()
                    persistStateLocally()
                    notifyWidgetsChanged()
                }
            }
            driveClient.writeAppDataJson(STATE_JSON_FILENAME, json.encodeToString(_playerState.value))
            lastRemoteStateSyncEpochMs = System.currentTimeMillis()
        }
    }

    // --- Library Mount Management ---

    /**
     * Adds a Google Drive folder (from My Drive, Shared with me, or a pasted Drive share link)
     * as a read-only audiobook library mount and triggers an immediate sync.
     */
    suspend fun addGoogleDriveLibrary(
        folder: DriveFolderItem,
        folderPath: String,
        accountEmail: String?
    ): LibraryMount {
        val mountId = LibraryMount.buildId(LibraryProvider.GOOGLE_DRIVE, folder.id)
        val currentSettings = _playerState.value.settings
        val existing = currentSettings.libraries.firstOrNull { it.id == mountId }
        if (existing != null) {
            if (!accountEmail.isNullOrBlank() && currentSettings.accountEmail != accountEmail) {
                updateSettings { it.copy(accountEmail = accountEmail) }
            }
            syncLibraryWithRemote(pushOnly = false)
            return existing
        }

        val effectiveEmail = accountEmail ?: currentSettings.accountEmail
        val defaultName = GoogleDriveClient.suggestLibraryDisplayName(
            folder = folder,
            folderPath = folderPath,
            signedInEmail = effectiveEmail
        )
        val nextColor = LibraryColorPalette.pickNextColor(
            currentSettings.libraries.map { it.colorArgb }
        )
        val resolvedPath = folderPath.ifBlank { folder.name }
        val newMount = LibraryMount(
            id = mountId,
            provider = LibraryProvider.GOOGLE_DRIVE,
            remoteFolderId = folder.id,
            displayName = defaultName,
            colorArgb = nextColor,
            folderPath = resolvedPath,
            ownerName = folder.ownerName,
            ownerEmail = folder.ownerEmail ?: effectiveEmail,
            isSharedWithMe = folder.isShared,
            addedAtEpochMs = System.currentTimeMillis()
        )

        updateSettings { s ->
            s.copy(
                libraries = s.libraries + newMount,
                accountEmail = effectiveEmail,
                driveFolderId = null,
                driveFolderName = null
            )
        }
        syncLibraryWithRemote(pushOnly = false)
        return newMount
    }

    /**
     * Updates a library's user-chosen display name and colour swatch.
     */
    suspend fun updateLibraryMount(libraryId: String, newName: String, newColorArgb: Long) {
        val trimmed = newName.trim()
        updateSettings { s ->
            s.copy(
                libraries = s.libraries.map { lib ->
                    if (lib.id == libraryId) {
                        lib.copy(
                            displayName = trimmed.ifEmpty { lib.displayName },
                            colorArgb = newColorArgb
                        )
                    } else {
                        lib
                    }
                }
            )
        }
    }

    /**
     * Removes a library mount without touching any locally downloaded `.m4b` books from that library.
     * Downloaded books become unlinked ("Local only") and remain playable.
     */
    suspend fun removeLibraryMount(libraryId: String) {
        // Cancel any in-progress downloads belonging to this library
        val inLibraryBookIds = _books.value.filter { it.libraryId == libraryId }.map { it.id }
        for (bookId in inLibraryBookIds) {
            activeDownloads.remove(bookId)?.cancel()
            _downloadProgress.update { it - bookId }
        }

        // Update settings first so isBookUnlinked reflects the removal
        updateSettings { s ->
            s.copy(libraries = s.libraries.filterNot { it.id == libraryId })
        }

        // Keep downloaded books (marking libraryId = null), drop remote-only books from the removed library
        val updatedBooks = _books.value.mapNotNull { book ->
            if (book.libraryId != libraryId) {
                book
            } else {
                val localFile = book.localFilePath?.let(::File)
                if (book.isDownloaded && localFile != null && localFile.exists()) {
                    book.copy(libraryId = null)
                } else {
                    null
                }
            }
        }
        _books.value = updatedBooks
        persistUnlinkedLocalBooks(updatedBooks)

        diskMutex.withLock {
            withContext(Dispatchers.IO) {
                val catFile = localCatalogFileFor(libraryId)
                if (catFile.exists()) catFile.delete()
            }
        }
        notifyWidgetsChanged()
    }

    /**
     * Signs in / connects to Google Drive `appDataFolder` to restore or sync libraries & progress
     * (useful on a fresh install or second device before picking any folder manually).
     */
    suspend fun syncAccountAndRestoreFromAppData(accountEmail: String?) {
        if (!accountEmail.isNullOrBlank() && _playerState.value.settings.accountEmail != accountEmail) {
            _playerState.update { current ->
                current.copy(settings = current.settings.copy(accountEmail = accountEmail))
            }
            persistStateLocally()
        }
        syncLibraryWithRemote(pushOnly = false)
    }

    /**
     * Syncs private config & listening state JSON via `appDataFolder`, then scans all mounted
     * libraries (isolating per-library errors so one unavailable share never breaks others).
     */
    suspend fun syncLibraryWithRemote(pushOnly: Boolean = false) {
        syncMutex.withLock {
            _syncStatus.value = SyncStatus(
                isSyncing = true,
                message = "Syncing config & listening progress..."
            )
            try {
                // 1. Sync & merge listening positions + library mounts via private appDataFolder
                syncStateWithAppDataFolder()

                val libraries = _playerState.value.settings.libraries
                if (pushOnly) {
                    _syncStatus.value = SyncStatus(
                        isSyncing = false,
                        message = "Config & listening progress synced",
                        lastSyncEpochMs = System.currentTimeMillis()
                    )
                    return
                }

                if (libraries.isEmpty()) {
                    _syncStatus.value = SyncStatus(
                        isSyncing = false,
                        message = "No cloud libraries configured",
                        lastSyncEpochMs = System.currentTimeMillis()
                    )
                    return
                }

                // Snapshot existing in-memory books (including any unlinked local books)
                val existingById = HashMap<String, AudiobookEntry>()
                _books.value.forEach { existingById[it.id] = it }

                // Pre-seed per-library buckets with currently displayed books so progressive updates
                // never hide Library B's books while Library A is still scanning!
                val perMountBuckets = LinkedHashMap<String, List<AudiobookEntry>>()
                for (lib in libraries) {
                    perMountBuckets[lib.id] = _books.value.filter { it.libraryId == lib.id }
                }

                fun buildMergedSnapshot(): List<AudiobookEntry> {
                    val liveById = _books.value.associateBy { it.id }
                    val deduped = LinkedHashMap<String, AudiobookEntry>()
                    for (lib in libraries) {
                        for (entry in perMountBuckets[lib.id].orEmpty()) {
                            if (!deduped.containsKey(entry.id)) {
                                val live = liveById[entry.id]
                                val reconciled = if (live != null) {
                                    val base = if (!entry.isMetadataLoaded && live.isMetadataLoaded) {
                                        entry.copy(
                                            title = live.title,
                                            author = live.author,
                                            narrator = live.narrator,
                                            description = live.description,
                                            durationMs = live.durationMs,
                                            chapters = live.chapters,
                                            coverCacheFileName = live.coverCacheFileName ?: entry.coverCacheFileName,
                                            coverBase64Thumb = live.coverBase64Thumb ?: entry.coverBase64Thumb,
                                            isMetadataLoaded = true
                                        )
                                    } else {
                                        entry
                                    }
                                    base.copy(
                                        isDownloaded = live.isDownloaded,
                                        localFilePath = live.localFilePath,
                                        tracks = if (live.isMultiTrack && live.isDownloaded) live.tracks else base.tracks,
                                        coverCacheFileName = live.coverCacheFileName ?: base.coverCacheFileName
                                    )
                                } else {
                                    entry
                                }
                                deduped[entry.id] = reconciled
                            }
                        }
                    }
                    for ((id, oldBook) in (existingById + liveById)) {
                        if (!deduped.containsKey(id)) {
                            val localFile = oldBook.localFilePath?.let(::File)
                            if (isBookUnlinked(oldBook) && oldBook.isDownloaded && localFile != null && localFile.exists()) {
                                deduped[id] = hydrateLocalFiles(oldBook.copy(libraryId = null))
                            }
                        }
                    }
                    return deduped.values.toList()
                }

                val mountErrors = HashMap<String, String?>()

                // 2. Scan each mounted library with fault isolation and live progressive UI emission
                libraries.forEachIndexed { libIdx, mount ->
                    _syncStatus.value = SyncStatus(
                        isSyncing = true,
                        message = "Scanning library (${libIdx + 1}/${libraries.size}): ${mount.displayName}..."
                    )

                    val catFileName = catalogFileNameFor(mount.id)
                    val cachedForMount = HashMap<String, AudiobookEntry>()

                    // Pre-populate from in-memory + local disk catalog + remote appDataFolder catalog
                    _books.value.filter { it.libraryId == mount.id }.forEach { cachedForMount[it.id] = it }
                    val localCatFile = localCatalogFileFor(mount.id)
                    if (localCatFile.exists()) {
                        runCatching {
                            json.decodeFromString<SyncedCatalog>(localCatFile.readText())
                        }.onSuccess { cat ->
                            for ((id, rawEntry) in cat.books) {
                                val entry = sanitizeLoadedCatalogEntry(rawEntry, cat.schemaVersion)
                                if (cachedForMount[id]?.isMetadataLoaded != true) {
                                    cachedForMount[id] = entry
                                }
                            }
                        }
                    }
                    val remoteCatRaw = runCatching { driveClient.readAppDataJson(catFileName) }.getOrNull()
                    if (!remoteCatRaw.isNullOrBlank()) {
                        runCatching {
                            json.decodeFromString<SyncedCatalog>(remoteCatRaw)
                        }.onSuccess { remoteCat ->
                            for ((id, rawEntry) in remoteCat.books) {
                                val entry = sanitizeLoadedCatalogEntry(rawEntry, remoteCat.schemaVersion)
                                if (cachedForMount[id]?.isMetadataLoaded != true) {
                                    cachedForMount[id] = entry
                                }
                            }
                        }
                    }

                    val scanResult = runCatching {
                        when (mount.provider) {
                            LibraryProvider.GOOGLE_DRIVE ->
                                driveClient.listLibraryNodesRecursive(mount.remoteFolderId)
                        }
                    }

                    if (scanResult.isFailure) {
                        val errText = scanResult.exceptionOrNull()?.localizedMessage
                            ?: "Unable to access library folder."
                        mountErrors[mount.id] = errText
                        // Preserve previously known cached books for this mount so transient failure doesn't wipe them
                        perMountBuckets[mount.id] = cachedForMount.values.map { cachedEntry ->
                            hydrateLocalFiles(cachedEntry.copy(libraryId = mount.id, provider = mount.provider))
                        }
                        _books.value = buildMergedSnapshot()
                        return@forEachIndexed
                    }

                    mountErrors[mount.id] = null
                    val clustered = MultiFormatBookFacade.clusterScannedLibrary(
                        rootFolderId = mount.remoteFolderId,
                        nodes = scanResult.getOrThrow(),
                        driveClient = driveClient
                    )

                    val multiFormatClustersById = HashMap<String, ClusteredMultiFormatBook>()
                    val mountEntries = mutableListOf<AudiobookEntry>()

                    // 2A. Existing standalone .m4b entries (preserved 100%)
                    for (rf in clustered.standaloneM4bFiles) {
                        val cached = cachedForMount[rf.id] ?: existingById[rf.id]
                        if (cached != null && cached.sizeBytes == rf.sizeBytes && cached.isMetadataLoaded) {
                            mountEntries += hydrateLocalFiles(
                                cached.copy(
                                    provider = mount.provider,
                                    remoteFileId = rf.id,
                                    driveFileId = rf.id,
                                    libraryId = mount.id,
                                    fileName = rf.name,
                                    relativePath = rf.relativePath,
                                    dateAddedEpochMs = rf.dateAddedEpochMs
                                )
                            )
                        } else {
                            val fb = M4bMetadataParser.fallbackFromFileName(rf.name)
                            mountEntries += hydrateLocalFiles(
                                AudiobookEntry(
                                    id = rf.id,
                                    provider = mount.provider,
                                    remoteFileId = rf.id,
                                    driveFileId = rf.id,
                                    libraryId = mount.id,
                                    fileName = rf.name,
                                    relativePath = rf.relativePath,
                                    title = cached?.title ?: fb.title ?: rf.name,
                                    author = cached?.author ?: fb.author ?: "Unknown Author",
                                    sizeBytes = rf.sizeBytes,
                                    dateAddedEpochMs = rf.dateAddedEpochMs,
                                    isMetadataLoaded = false
                                )
                            )
                        }
                    }

                    // 2B. Isolated multi-format (.mp3 / .m4a) single-file & folder-grouped books
                    for (cluster in clustered.multiFormatBooks) {
                        multiFormatClustersById[cluster.bookId] = cluster
                        val cached = cachedForMount[cluster.bookId] ?: existingById[cluster.bookId]
                        mountEntries += projectEntry(
                            MultiFormatBookFacade.createInitialOrCachedEntry(
                                cluster = cluster,
                                mount = mount,
                                cached = cached,
                                audiobooksDir = audiobooksDir
                            )
                        )
                    }

                    // Emit discovered files immediately so new/removed books show up right away
                    perMountBuckets[mount.id] = mountEntries.toList()
                    _books.value = buildMergedSnapshot()

                    // Extract metadata via bounded parallel (4x) HTTP Range requests for newly discovered items
                    val unindexedIndices = mountEntries.indices.filter { !mountEntries[it].isMetadataLoaded }
                    var catalogChanged = unindexedIndices.isNotEmpty() || mountEntries.size != cachedForMount.size

                    if (unindexedIndices.isNotEmpty()) {
                        val probeSemaphore = Semaphore(4)
                        val entryUpdateMutex = Mutex()
                        val completedCounter = AtomicInteger(0)

                        coroutineScope {
                            unindexedIndices.map { listIndex ->
                                async {
                                    probeSemaphore.withPermit {
                                        val item = entryUpdateMutex.withLock { mountEntries[listIndex] }
                                        val mfCluster = multiFormatClustersById[item.id]

                                        val enriched = if (mfCluster != null) {
                                            projectEntry(
                                                MultiFormatBookFacade.enrichClusteredBook(
                                                    cluster = mfCluster,
                                                    placeholder = item,
                                                    audiobooksDir = audiobooksDir,
                                                    driveClient = driveClient,
                                                    cacheCoverArt = ::cacheCoverArt
                                                )
                                            )
                                        } else {
                                            var probeSucceeded = false
                                            var hadEmbeddedTitleAndAuthor = false
                                            val rawParsed: ParsedM4bMetadata = runCatching {
                                                val localFile = item.localFilePath?.let(::File)?.takeIf { it.exists() }
                                                val rangeSource = if (localFile != null) {
                                                    FileByteRangeSource(localFile)
                                                } else {
                                                    driveClient.createRangeSource(
                                                        item.effectiveRemoteFileId ?: item.id,
                                                        item.sizeBytes
                                                    )
                                                }
                                                val res = M4bMetadataParser.parse(rangeSource, item.fileName)
                                                probeSucceeded = res.durationMs > 0L || res.chapters.isNotEmpty()
                                                val fb = M4bMetadataParser.fallbackFromFileName(item.fileName)
                                                hadEmbeddedTitleAndAuthor =
                                                    !res.title.isNullOrBlank() &&
                                                        !res.author.isNullOrBlank() &&
                                                        !res.author.equals("Unknown Author", ignoreCase = true) &&
                                                        (res.chapters.isNotEmpty() || res.durationMs > 0L || res.title != fb.title)
                                                res
                                            }.getOrElse {
                                                M4bMetadataParser.fallbackFromFileName(item.fileName)
                                            }

                                            val parsed = MultiFormatBookFacade.enrichFolderWrappedM4bIfMissingFields(
                                                parsed = rawParsed,
                                                fileName = item.fileName,
                                                hadEmbeddedTitleAndAuthor = hadEmbeddedTitleAndAuthor,
                                                folderContext = clustered.m4bFolderContexts[item.id],
                                                driveClient = driveClient
                                            )

                                            val resolvedTitle = parsed.title ?: item.title
                                            val resolvedAuthor = parsed.author ?: item.author
                                            val resolvedNarrator = parsed.narrator.orEmpty()
                                            val (coverFile, thumbB64) = cacheCoverArt(item.id, parsed.coverBytes)
                                            val classifiedM4b = MultiFormatBookFacade.classifyParsedM4bEntry(
                                                entry = item.copy(
                                                    title = resolvedTitle,
                                                    author = resolvedAuthor,
                                                    narrator = resolvedNarrator,
                                                    baseTitle = resolvedTitle,
                                                    baseAuthor = resolvedAuthor,
                                                    baseNarrator = resolvedNarrator,
                                                    description = parsed.description.orEmpty(),
                                                    durationMs = parsed.durationMs,
                                                    chapters = parsed.chapters,
                                                    embeddedChapters = parsed.chapters,
                                                    coverCacheFileName = coverFile ?: item.coverCacheFileName,
                                                    coverBase64Thumb = thumbB64 ?: item.coverBase64Thumb,
                                                    isMetadataLoaded = probeSucceeded
                                                ),
                                                hadEmbeddedTitleAndAuthor = hadEmbeddedTitleAndAuthor
                                            )
                                            hydrateLocalFiles(classifiedM4b)
                                        }

                                        val doneNow = completedCounter.incrementAndGet()
                                        entryUpdateMutex.withLock {
                                            mountEntries[listIndex] = enriched
                                            perMountBuckets[mount.id] = mountEntries.toList()
                                            _books.value = buildMergedSnapshot()
                                        }
                                        _syncStatus.value = SyncStatus(
                                            isSyncing = true,
                                            message = "${mount.displayName} ($doneNow/${unindexedIndices.size}): ${enriched.title}",
                                            completedCount = doneNow,
                                            totalCount = unindexedIndices.size
                                        )
                                    }
                                }
                            }.awaitAll()
                        }
                        catalogChanged = true
                    }

                    val encodedCat = persistLibraryCatalogLocally(mount, mountEntries)
                    if (catalogChanged || remoteCatRaw.isNullOrBlank()) {
                        runCatching {
                            driveClient.writeAppDataJson(catFileName, encodedCat)
                        }
                    }
                }

                val finalBooks = buildMergedSnapshot().map { hydrateLocalFiles(it) }
                _books.value = finalBooks
                persistUnlinkedLocalBooks(finalBooks)

                // Record per-mount sync timestamps & error badges locally
                val now = System.currentTimeMillis()
                _playerState.update { current ->
                    val updatedLibs = current.settings.libraries.map { lib ->
                        if (mountErrors.containsKey(lib.id)) {
                            val err = mountErrors[lib.id]
                            lib.copy(
                                lastSyncEpochMs = if (err == null) now else lib.lastSyncEpochMs,
                                lastSyncError = err
                            )
                        } else {
                            lib
                        }
                    }
                    current.copy(settings = current.settings.copy(libraries = updatedLibs))
                }
                persistStateLocally()
                notifyWidgetsChanged()

                val failedCount = mountErrors.values.count { !it.isNullOrBlank() }
                val firstErr = mountErrors.values.firstOrNull { !it.isNullOrBlank() }
                _syncStatus.value = SyncStatus(
                    isSyncing = false,
                    message = "Synced ${finalBooks.size} audiobooks across ${libraries.size} librar${if (libraries.size == 1) "y" else "ies"}",
                    completedCount = finalBooks.size,
                    totalCount = finalBooks.size,
                    lastSyncEpochMs = now,
                    errorMessage = if (failedCount > 0) {
                        "$failedCount library unavailable: $firstErr"
                    } else {
                        null
                    }
                )
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                _syncStatus.value = SyncStatus(
                    isSyncing = false,
                    errorMessage = e.localizedMessage ?: "Cloud sync failed."
                )
            }
        }
    }

    /**
     * Toggles whether a local copy of [book] is stored on this device.
     * Turning OFF deletes ONLY the local cached `.m4b` file; remote cloud files are never modified.
     * If [book] is unlinked from all mounted libraries, turning OFF removes the unlinked book entry.
     */
    fun setBookLocalStorage(book: AudiobookEntry, storeLocally: Boolean) {
        if (storeLocally) {
            if (book.isDownloaded || activeDownloads.containsKey(book.id) || isBookUnlinked(book)) return
            val job = scope.launch {
                try {
                    _downloadProgress.update { it + (book.id to 0.01f) }

                    val updatedBook: AudiobookEntry = if (book.isMultiTrack) {
                        projectEntry(
                            MultiFormatBookFacade.downloadMultiTrackBook(
                                book = book,
                                audiobooksDir = audiobooksDir,
                                driveClient = driveClient
                            ) { frac ->
                                _downloadProgress.update { it + (book.id to frac) }
                            }
                        )
                    } else {
                        val destFile = localAudioFileFor(book.id)
                        val remoteId = book.effectiveRemoteFileId ?: return@launch
                        when (book.provider) {
                            LibraryProvider.GOOGLE_DRIVE -> {
                                driveClient.downloadM4bFile(
                                    fileId = remoteId,
                                    destFile = destFile,
                                    expectedBytes = book.sizeBytes
                                ) { downloaded, total ->
                                    val frac = if (total > 0) {
                                        (downloaded.toFloat() / total.toFloat()).coerceIn(0.01f, 0.99f)
                                    } else {
                                        0.5f
                                    }
                                    _downloadProgress.update { it + (book.id to frac) }
                                }
                            }
                        }

                        val needsFullCover = !fullCoverFileFor(book.id).exists()
                        if (!book.isMetadataLoaded || book.durationMs <= 0L || needsFullCover) {
                            val parsed = M4bMetadataParser.parse(FileByteRangeSource(destFile), book.fileName)
                            val (coverFile, thumbB64) = cacheCoverArt(book.id, parsed.coverBytes)
                            val newTitle = parsed.title ?: book.title
                            val newAuthor = parsed.author ?: book.author
                            val newNarrator = parsed.narrator ?: book.narrator
                            projectEntry(
                                book.copy(
                                    title = newTitle,
                                    author = newAuthor,
                                    narrator = newNarrator,
                                    baseTitle = newTitle,
                                    baseAuthor = newAuthor,
                                    baseNarrator = newNarrator,
                                    description = parsed.description ?: book.description,
                                    durationMs = if (parsed.durationMs > 0) parsed.durationMs else book.durationMs,
                                    chapters = parsed.chapters.ifEmpty { book.chapters },
                                    embeddedChapters = parsed.chapters.ifEmpty { book.embeddedChapters },
                                    coverCacheFileName = coverFile ?: book.coverCacheFileName,
                                    coverBase64Thumb = thumbB64 ?: book.coverBase64Thumb,
                                    isDownloaded = true,
                                    localFilePath = destFile.absolutePath,
                                    isMetadataLoaded = true
                                )
                            )
                        } else {
                            projectEntry(
                                book.copy(
                                    coverCacheFileName = fullCoverFileFor(book.id).name,
                                    isDownloaded = true,
                                    localFilePath = destFile.absolutePath
                                )
                            )
                        }
                    }

                    _books.update { list ->
                        list.map { cur ->
                            if (cur.id == book.id) {
                                // Preserve latest libraryId in case library was removed mid-download
                                updatedBook.copy(libraryId = cur.libraryId)
                            } else {
                                cur
                            }
                        }
                    }
                    persistUnlinkedLocalBooks(_books.value)
                    if (_playerState.value.settings.lastActiveBookId == null) {
                        updateSettings { it.copy(lastActiveBookId = book.id) }
                    } else {
                        notifyWidgetsChanged()
                    }
                } catch (e: Exception) {
                    if (e !is CancellationException) {
                        _syncStatus.update {
                            it.copy(errorMessage = "Download failed for ${book.title}: ${e.localizedMessage}")
                        }
                    }
                } finally {
                    activeDownloads.remove(book.id)
                    _downloadProgress.update { it - book.id }
                }
            }
            activeDownloads[book.id] = job
        } else {
            activeDownloads.remove(book.id)?.cancel()
            _downloadProgress.update { it - book.id }
            scope.launch {
                if (book.isMultiTrack) {
                    MultiFormatBookFacade.deleteMultiTrackLocalFiles(audiobooksDir, book.id)
                } else {
                    val localFile = localAudioFileFor(book.id)
                    if (localFile.exists()) {
                        localFile.delete()
                    }
                    val partFile = File(localFile.parentFile, "${localFile.name}.part")
                    if (partFile.exists()) {
                        partFile.delete()
                    }
                }
                val unlinked = isBookUnlinked(book)
                if (unlinked) {
                    // Remove unlinked book entry since it no longer exists locally or in any mounted library
                    fullCoverFileFor(book.id).takeIf { it.exists() }?.delete()
                    thumbCoverFileFor(book.id).takeIf { it.exists() }?.delete()
                    _books.update { list -> list.filterNot { it.id == book.id } }
                    persistUnlinkedLocalBooks(_books.value)
                } else {
                    _books.update { list ->
                        list.map {
                            if (it.id == book.id) {
                                it.copy(
                                    isDownloaded = false,
                                    localFilePath = null,
                                    tracks = it.tracks.map { t -> t.copy(localFilePath = null) }
                                )
                            } else {
                                it
                            }
                        }
                    }
                }
                notifyWidgetsChanged()
            }
        }
    }

    fun cancelDownload(bookId: String) {
        activeDownloads.remove(bookId)?.cancel()
        _downloadProgress.update { it - bookId }
        val localFile = localAudioFileFor(bookId)
        File(localFile.parentFile, "${localFile.name}.part").takeIf { it.exists() }?.delete()
        val mfDir = MultiFormatBookFacade.bookDirectoryFor(audiobooksDir, bookId)
        if (mfDir.exists()) {
            mfDir.listFiles()?.filter { it.name.endsWith(".part") }?.forEach { it.delete() }
        }
    }

    fun clearSyncError() {
        _syncStatus.update { it.copy(errorMessage = null) }
    }

    private fun cacheCoverArt(bookId: String, coverBytes: ByteArray?): Pair<String?, String?> {
        if (coverBytes == null || coverBytes.isEmpty()) return null to null
        return try {
            val fullFile = fullCoverFileFor(bookId)
            fullFile.writeBytes(coverBytes)

            val decoded = BitmapFactory.decodeByteArray(coverBytes, 0, coverBytes.size)
            val thumbB64 = if (decoded != null) {
                val scaled = Bitmap.createScaledBitmap(decoded, 160, 160, true)
                val out = ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.JPEG, 78, out)
                if (scaled !== decoded) scaled.recycle()
                decoded.recycle()
                val thumbBytes = out.toByteArray()
                thumbCoverFileFor(bookId).writeBytes(thumbBytes)
                Base64.encodeToString(thumbBytes, Base64.NO_WRAP)
            } else {
                null
            }
            fullFile.name to thumbB64
        } catch (_: Exception) {
            null to null
        }
    }
}
