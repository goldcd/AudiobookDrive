package com.goldcd.audiobookdrive.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import com.goldcd.audiobookdrive.drive.GoogleAuthManager
import com.goldcd.audiobookdrive.drive.GoogleDriveClient
import com.goldcd.audiobookdrive.m4b.DemoM4bGenerator
import com.goldcd.audiobookdrive.m4b.FileByteRangeSource
import com.goldcd.audiobookdrive.m4b.M4bMetadataParser
import com.goldcd.audiobookdrive.m4b.ParsedM4bMetadata
import com.goldcd.audiobookdrive.model.AppSettings
import com.goldcd.audiobookdrive.model.AudiobookEntry
import com.goldcd.audiobookdrive.model.BookPlaybackState
import com.goldcd.audiobookdrive.model.LibrarySourceMode
import com.goldcd.audiobookdrive.model.SyncStatus
import com.goldcd.audiobookdrive.model.SyncedCatalog
import com.goldcd.audiobookdrive.model.SyncedPlayerState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.ConcurrentHashMap

class LibraryRepository(
    private val context: Context,
    val authManager: GoogleAuthManager,
    val driveClient: GoogleDriveClient
) {
    companion object {
        const val STATE_JSON_FILENAME = "audiobookdrive_state.json"
        const val CATALOG_JSON_FILENAME = "audiobookdrive_catalog.json"

        fun mergePlayerStates(local: SyncedPlayerState, remote: SyncedPlayerState): SyncedPlayerState {
            val mergedBooks = HashMap<String, BookPlaybackState>()
            for ((id, state) in local.bookStates) {
                mergedBooks[id] = state
            }
            for ((id, rState) in remote.bookStates) {
                val lState = mergedBooks[id]
                if (lState == null || rState.lastPlayedEpochMs > lState.lastPlayedEpochMs) {
                    mergedBooks[id] = rState
                }
            }
            val newerSettings = if (remote.settings.settingsUpdatedEpochMs > local.settings.settingsUpdatedEpochMs) {
                remote.settings.copy(
                    accountEmail = local.settings.accountEmail ?: remote.settings.accountEmail
                )
            } else {
                local.settings
            }
            return SyncedPlayerState(
                schemaVersion = 1,
                updatedAtEpochMs = maxOf(local.updatedAtEpochMs, remote.updatedAtEpochMs, System.currentTimeMillis()),
                settings = newerSettings,
                bookStates = mergedBooks
            )
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val diskMutex = Mutex()
    private val syncMutex = Mutex()

    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val audiobooksDir: File by lazy {
        (context.getExternalFilesDir("audiobooks") ?: File(context.filesDir, "audiobooks")).apply { mkdirs() }
    }

    private val coversDir: File by lazy {
        File(context.filesDir, "covers").apply { mkdirs() }
    }

    private val localStateFile: File by lazy { File(context.filesDir, STATE_JSON_FILENAME) }
    private val localCatalogFile: File by lazy { File(context.filesDir, CATALOG_JSON_FILENAME) }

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
            loadFromLocalDisk()
        }
    }

    private suspend fun loadFromLocalDisk() {
        diskMutex.withLock {
            if (localStateFile.exists()) {
                runCatching {
                    json.decodeFromString<SyncedPlayerState>(localStateFile.readText())
                }.onSuccess { loaded ->
                    _playerState.value = loaded
                }
            }
            if (localCatalogFile.exists()) {
                runCatching {
                    json.decodeFromString<SyncedCatalog>(localCatalogFile.readText())
                }.onSuccess { catalog ->
                    val hydrated = catalog.books.values.map { hydrateLocalFiles(it) }
                    _books.value = hydrated
                }
            }
        }

        // Ensure all locally downloaded .m4b files have full-resolution cover artwork extracted
        upgradeDownloadedBookCovers()

        // If already configured for Demo mode, ensure demo cloud files exist; if Drive mode, trigger background refresh
        when (_playerState.value.settings.sourceMode) {
            LibrarySourceMode.DEMO_LIBRARY -> {
                if (_books.value.isEmpty()) {
                    activateDemoLibrary()
                }
            }
            LibrarySourceMode.GOOGLE_DRIVE -> {
                if (!_playerState.value.settings.driveFolderId.isNullOrBlank()) {
                    syncLibraryWithRemote(pushOnly = false)
                }
            }
            LibrarySourceMode.UNCONFIGURED -> Unit
        }
    }

    private fun safeFileStem(bookId: String): String =
        bookId.replace(Regex("[^A-Za-z0-9._-]"), "_")

    private fun localAudioFileFor(bookId: String): File {
        return File(audiobooksDir, "${safeFileStem(bookId)}.m4b")
    }

    private fun fullCoverFileFor(bookId: String): File =
        File(coversDir, "${safeFileStem(bookId)}_full.jpg")

    private fun thumbCoverFileFor(bookId: String): File =
        File(coversDir, "${safeFileStem(bookId)}_thumb.jpg")

    fun getCoverFile(book: AudiobookEntry): File? {
        // 1. Prefer untouched full-resolution embedded M4B cover artwork whenever available
        val fullFile = fullCoverFileFor(book.id)
        if (fullFile.exists() && fullFile.length() > 0L) return fullFile

        // 2. Fall back to compact synced catalog thumbnail only for remote-only books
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

    private fun hydrateLocalFiles(entry: AudiobookEntry): AudiobookEntry {
        val localFile = localAudioFileFor(entry.id)
        val exists = localFile.exists() && localFile.length() > 0L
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
        return entry.copy(
            coverCacheFileName = activeCoverName,
            isDownloaded = exists,
            localFilePath = if (exists) localFile.absolutePath else null
        )
    }

    private suspend fun upgradeDownloadedBookCovers() {
        val snapshot = _books.value
        for (book in snapshot) {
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
        return audiobooksDir.listFiles()?.filter { it.isFile && it.name.endsWith(".m4b") }
            ?.sumOf { it.length() } ?: 0L
    }

    fun exportPlayerStateJsonString(): String = json.encodeToString(_playerState.value)

    suspend fun updateSettings(transform: (AppSettings) -> AppSettings) {
        val now = System.currentTimeMillis()
        _playerState.update { current ->
            current.copy(
                updatedAtEpochMs = now,
                settings = transform(current.settings).copy(settingsUpdatedEpochMs = now)
            )
        }
        persistStateLocally()
        scheduleRemoteStateBackup(delayMs = 1_500L)
    }

    suspend fun updateBookPosition(
        book: AudiobookEntry,
        positionMs: Long,
        durationMs: Long,
        playbackSpeed: Float,
        immediateRemoteSync: Boolean = false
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
        if (immediateRemoteSync) {
            scheduleRemoteStateBackup(delayMs = 300L)
        } else {
            scheduleRemoteStateBackup(delayMs = 15_000L)
        }
    }

    private suspend fun persistStateLocally() {
        val snapshot = _playerState.value
        diskMutex.withLock {
            withContext(Dispatchers.IO) {
                val tmp = File(localStateFile.parentFile, "$STATE_JSON_FILENAME.tmp")
                tmp.writeText(json.encodeToString(snapshot))
                if (localStateFile.exists()) localStateFile.delete()
                if (!tmp.renameTo(localStateFile)) {
                    tmp.copyTo(localStateFile, overwrite = true)
                    tmp.delete()
                }
            }
        }
    }

    private suspend fun persistCatalogLocally(folderId: String, entries: List<AudiobookEntry>) {
        val catalog = SyncedCatalog(
            schemaVersion = 1,
            folderId = folderId,
            updatedAtEpochMs = System.currentTimeMillis(),
            books = entries.associateBy { it.id }.mapValues { (_, b) ->
                // Strip device-local paths before persisting shared catalog JSON
                b.copy(isDownloaded = false, localFilePath = null)
            }
        )
        diskMutex.withLock {
            withContext(Dispatchers.IO) {
                val tmp = File(localCatalogFile.parentFile, "$CATALOG_JSON_FILENAME.tmp")
                tmp.writeText(json.encodeToString(catalog))
                if (localCatalogFile.exists()) localCatalogFile.delete()
                if (!tmp.renameTo(localCatalogFile)) {
                    tmp.copyTo(localCatalogFile, overwrite = true)
                    tmp.delete()
                }
            }
        }
    }

    private fun scheduleRemoteStateBackup(delayMs: Long) {
        if (_playerState.value.settings.sourceMode != LibrarySourceMode.GOOGLE_DRIVE) return
        debouncedRemoteSyncJob?.cancel()
        debouncedRemoteSyncJob = scope.launch {
            delay(delayMs)
            runCatching {
                val folderId = _playerState.value.settings.driveFolderId
                val remoteRaw = driveClient.readSyncJson(folderId, STATE_JSON_FILENAME)
                if (!remoteRaw.isNullOrBlank()) {
                    val remoteDecoded = json.decodeFromString<SyncedPlayerState>(remoteRaw)
                    val merged = mergePlayerStates(_playerState.value, remoteDecoded)
                    _playerState.value = merged
                    persistStateLocally()
                }
                driveClient.writeSyncJson(folderId, STATE_JSON_FILENAME, json.encodeToString(_playerState.value))
            }
        }
    }

    /**
     * Activates the built-in playable multi-chapter M4B sample library for immediate testing on PC / phone.
     */
    suspend fun activateDemoLibrary() {
        syncMutex.withLock {
            _syncStatus.value = SyncStatus(isSyncing = true, message = "Generating playable multi-chapter M4B sample books...")
            try {
                val cloudDir = withContext(Dispatchers.Default) {
                    DemoM4bGenerator.ensureDemoCloudFiles(context)
                }
                val now = System.currentTimeMillis()
                val builtEntries = mutableListOf<AudiobookEntry>()

                DemoM4bGenerator.specs.forEachIndexed { idx, spec ->
                    _syncStatus.value = SyncStatus(
                        isSyncing = true,
                        message = "Indexing ${spec.title}...",
                        completedCount = idx,
                        totalCount = DemoM4bGenerator.specs.size
                    )
                    val cloudFile = File(cloudDir, "${spec.slug}.m4b")
                    val bookId = "demo_${spec.slug}"
                    val parsed = M4bMetadataParser.parse(FileByteRangeSource(cloudFile), spec.fileName)
                    val (coverFileName, thumbB64) = cacheCoverArt(bookId, parsed.coverBytes)

                    val localDest = localAudioFileFor(bookId)
                    if (spec.initiallyDownloaded && !localDest.exists()) {
                        cloudFile.copyTo(localDest, overwrite = true)
                    }

                    val entry = hydrateLocalFiles(
                        AudiobookEntry(
                            id = bookId,
                            driveFileId = null,
                            fileName = spec.fileName,
                            relativePath = spec.relativePath,
                            title = parsed.title ?: spec.title,
                            author = parsed.author ?: spec.author,
                            narrator = parsed.narrator ?: spec.narrator,
                            description = parsed.description ?: spec.description,
                            sizeBytes = cloudFile.length(),
                            dateAddedEpochMs = now - spec.addedOffsetHoursAgo * 3_600_000L,
                            durationMs = parsed.durationMs,
                            chapters = parsed.chapters,
                            coverCacheFileName = coverFileName,
                            coverBase64Thumb = thumbB64,
                            isMetadataLoaded = true
                        )
                    )
                    builtEntries += entry
                }

                _books.value = builtEntries
                persistCatalogLocally("demo_root", builtEntries)

                val firstLocal = builtEntries.firstOrNull { it.isDownloaded }
                updateSettings { s ->
                    s.copy(
                        sourceMode = LibrarySourceMode.DEMO_LIBRARY,
                        driveFolderName = "Sample M4B Cloud Library",
                        lastActiveBookId = s.lastActiveBookId?.takeIf { id -> builtEntries.any { it.id == id && it.isDownloaded } }
                            ?: firstLocal?.id
                    )
                }

                _syncStatus.value = SyncStatus(
                    isSyncing = false,
                    message = "Sample M4B library ready (${builtEntries.size} books)",
                    lastSyncEpochMs = System.currentTimeMillis()
                )
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                _syncStatus.value = SyncStatus(
                    isSyncing = false,
                    errorMessage = "Failed to generate sample library: ${e.localizedMessage}"
                )
            }
        }
    }

    /**
     * Selects a Google Drive folder as the audiobook library root and performs a full metadata + JSON state sync.
     */
    suspend fun selectGoogleDriveFolder(folderId: String, folderName: String, accountEmail: String?) {
        updateSettings { s ->
            s.copy(
                sourceMode = LibrarySourceMode.GOOGLE_DRIVE,
                driveFolderId = folderId,
                driveFolderName = folderName,
                accountEmail = accountEmail ?: s.accountEmail
            )
        }
        syncLibraryWithRemote(pushOnly = false)
    }

    /**
     * Syncs listening state JSON + discovers all `.m4b` files in the selected Google Drive folder,
     * extracting M4B tags/chapters/cover art via partial HTTP Range reads for any newly added files.
     */
    suspend fun syncLibraryWithRemote(pushOnly: Boolean = false) {
        val settings = _playerState.value.settings
        if (settings.sourceMode == LibrarySourceMode.DEMO_LIBRARY) {
            activateDemoLibrary()
            return
        }
        val folderId = settings.driveFolderId
        if (settings.sourceMode != LibrarySourceMode.GOOGLE_DRIVE || folderId.isNullOrBlank()) return

        syncMutex.withLock {
            _syncStatus.value = SyncStatus(isSyncing = true, message = "Syncing listening positions with Google Drive...")
            try {
                // 1. Sync & merge listening positions + settings JSON
                val remoteStateJson = driveClient.readSyncJson(folderId, STATE_JSON_FILENAME)
                if (!remoteStateJson.isNullOrBlank()) {
                    runCatching {
                        json.decodeFromString<SyncedPlayerState>(remoteStateJson)
                    }.onSuccess { remoteState ->
                        _playerState.value = mergePlayerStates(_playerState.value, remoteState)
                        persistStateLocally()
                    }
                }
                driveClient.writeSyncJson(folderId, STATE_JSON_FILENAME, json.encodeToString(_playerState.value))

                if (pushOnly) {
                    _syncStatus.value = SyncStatus(
                        isSyncing = false,
                        message = "Listening progress backed up to Google Drive",
                        lastSyncEpochMs = System.currentTimeMillis()
                    )
                    return
                }

                // 2. Load cached catalog JSON from Drive (if available) to avoid re-probing known M4Bs
                _syncStatus.value = SyncStatus(isSyncing = true, message = "Scanning Google Drive folder for .m4b audiobooks...")
                val existingById = HashMap<String, AudiobookEntry>()
                _books.value.forEach { existingById[it.id] = it }

                val remoteCatalogJson = driveClient.readSyncJson(folderId, CATALOG_JSON_FILENAME)
                if (!remoteCatalogJson.isNullOrBlank()) {
                    runCatching {
                        json.decodeFromString<SyncedCatalog>(remoteCatalogJson)
                    }.onSuccess { remoteCat ->
                        for ((id, entry) in remoteCat.books) {
                            if (existingById[id]?.isMetadataLoaded != true) {
                                existingById[id] = entry
                            }
                        }
                    }
                }

                // 3. Recursively list all .m4b files in the Google Drive folder
                val driveFiles = driveClient.listM4bFilesRecursive(folderId)
                val provisionalList = driveFiles.map { df ->
                    val cached = existingById[df.id]
                    if (cached != null && cached.sizeBytes == df.sizeBytes && cached.isMetadataLoaded) {
                        hydrateLocalFiles(
                            cached.copy(
                                fileName = df.name,
                                relativePath = df.relativePath,
                                dateAddedEpochMs = df.dateAddedEpochMs
                            )
                        )
                    } else {
                        val fb = M4bMetadataParser.fallbackFromFileName(df.name)
                        hydrateLocalFiles(
                            AudiobookEntry(
                                id = df.id,
                                driveFileId = df.id,
                                fileName = df.name,
                                relativePath = df.relativePath,
                                title = cached?.title ?: fb.title ?: df.name,
                                author = cached?.author ?: fb.author ?: "Unknown Author",
                                sizeBytes = df.sizeBytes,
                                dateAddedEpochMs = df.dateAddedEpochMs,
                                isMetadataLoaded = false
                            )
                        )
                    }
                }.toMutableList()

                _books.value = provisionalList.toList()

                // 4. Extract M4B metadata via partial HTTP Range requests for unindexed books
                val unindexedIndices = provisionalList.indices.filter { !provisionalList[it].isMetadataLoaded }
                var catalogChanged = unindexedIndices.isNotEmpty() || provisionalList.size != existingById.size

                unindexedIndices.forEachIndexed { stepIdx, listIndex ->
                    val item = provisionalList[listIndex]
                    _syncStatus.value = SyncStatus(
                        isSyncing = true,
                        message = "Reading M4B tags (${stepIdx + 1}/${unindexedIndices.size}): ${item.fileName}",
                        completedCount = stepIdx,
                        totalCount = unindexedIndices.size
                    )

                    val parsed: ParsedM4bMetadata = runCatching {
                        val localFile = item.localFilePath?.let(::File)?.takeIf { it.exists() }
                        val rangeSource = if (localFile != null) {
                            FileByteRangeSource(localFile)
                        } else {
                            driveClient.createRangeSource(item.driveFileId ?: item.id, item.sizeBytes)
                        }
                        M4bMetadataParser.parse(rangeSource, item.fileName)
                    }.getOrElse {
                        M4bMetadataParser.fallbackFromFileName(item.fileName)
                    }

                    val (coverFile, thumbB64) = cacheCoverArt(item.id, parsed.coverBytes)
                    val enriched = hydrateLocalFiles(
                        item.copy(
                            title = parsed.title ?: item.title,
                            author = parsed.author ?: item.author,
                            narrator = parsed.narrator.orEmpty(),
                            description = parsed.description.orEmpty(),
                            durationMs = parsed.durationMs,
                            chapters = parsed.chapters,
                            coverCacheFileName = coverFile ?: item.coverCacheFileName,
                            coverBase64Thumb = thumbB64 ?: item.coverBase64Thumb,
                            isMetadataLoaded = true
                        )
                    )
                    provisionalList[listIndex] = enriched
                    _books.value = provisionalList.toList()
                    catalogChanged = true
                }

                persistCatalogLocally(folderId, provisionalList)
                if (catalogChanged) {
                    runCatching {
                        val localCatRaw = localCatalogFile.readText()
                        driveClient.writeSyncJson(folderId, CATALOG_JSON_FILENAME, localCatRaw)
                    }
                }

                _syncStatus.value = SyncStatus(
                    isSyncing = false,
                    message = "Synced ${provisionalList.size} audiobooks from Google Drive",
                    completedCount = provisionalList.size,
                    totalCount = provisionalList.size,
                    lastSyncEpochMs = System.currentTimeMillis()
                )
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                _syncStatus.value = SyncStatus(
                    isSyncing = false,
                    errorMessage = e.localizedMessage ?: "Google Drive sync failed."
                )
            }
        }
    }

    /**
     * Toggles whether a local copy of [book] is stored on this device.
     * Turning OFF deletes ONLY the local cached `.m4b` file; the Google Drive file is untouched.
     */
    fun setBookLocalStorage(book: AudiobookEntry, storeLocally: Boolean) {
        if (storeLocally) {
            if (book.isDownloaded || activeDownloads.containsKey(book.id)) return
            val job = scope.launch {
                try {
                    _downloadProgress.update { it + (book.id to 0.01f) }
                    val destFile = localAudioFileFor(book.id)

                    if (book.driveFileId != null) {
                        driveClient.downloadM4bFile(
                            fileId = book.driveFileId,
                            destFile = destFile,
                            expectedBytes = book.sizeBytes
                        ) { downloaded, total ->
                            val frac = if (total > 0) (downloaded.toFloat() / total.toFloat()).coerceIn(0.01f, 0.99f) else 0.5f
                            _downloadProgress.update { it + (book.id to frac) }
                        }
                    } else if (book.id.startsWith("demo_")) {
                        // Simulate cloud download progress from demo cloud directory
                        val slug = book.id.removePrefix("demo_")
                        val cloudDir = DemoM4bGenerator.ensureDemoCloudFiles(context)
                        val src = File(cloudDir, "$slug.m4b")
                        for (step in 1..10) {
                            delay(80)
                            _downloadProgress.update { it + (book.id to (step / 10f)) }
                        }
                        src.copyTo(destFile, overwrite = true)
                    }

                    // Always extract full-resolution cover art (& metadata if missing) from the downloaded .m4b
                    val needsFullCover = !fullCoverFileFor(book.id).exists()
                    val updatedBook = if (!book.isMetadataLoaded || book.durationMs <= 0L || needsFullCover) {
                        val parsed = M4bMetadataParser.parse(FileByteRangeSource(destFile), book.fileName)
                        val (coverFile, thumbB64) = cacheCoverArt(book.id, parsed.coverBytes)
                        book.copy(
                            title = parsed.title ?: book.title,
                            author = parsed.author ?: book.author,
                            narrator = parsed.narrator ?: book.narrator,
                            description = parsed.description ?: book.description,
                            durationMs = if (parsed.durationMs > 0) parsed.durationMs else book.durationMs,
                            chapters = parsed.chapters.ifEmpty { book.chapters },
                            coverCacheFileName = coverFile ?: book.coverCacheFileName,
                            coverBase64Thumb = thumbB64 ?: book.coverBase64Thumb,
                            isDownloaded = true,
                            localFilePath = destFile.absolutePath,
                            isMetadataLoaded = true
                        )
                    } else {
                        book.copy(
                            coverCacheFileName = fullCoverFileFor(book.id).name,
                            isDownloaded = true,
                            localFilePath = destFile.absolutePath
                        )
                    }

                    _books.update { list ->
                        list.map { if (it.id == book.id) updatedBook else it }
                    }
                    if (_playerState.value.settings.lastActiveBookId == null) {
                        updateSettings { it.copy(lastActiveBookId = book.id) }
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
            // Cancel in-progress download if active, or delete ONLY the local copy
            activeDownloads.remove(book.id)?.cancel()
            _downloadProgress.update { it - book.id }
            scope.launch {
                val localFile = localAudioFileFor(book.id)
                if (localFile.exists()) {
                    localFile.delete()
                }
                _books.update { list ->
                    list.map {
                        if (it.id == book.id) it.copy(isDownloaded = false, localFilePath = null) else it
                    }
                }
            }
        }
    }

    fun cancelDownload(bookId: String) {
        activeDownloads.remove(bookId)?.cancel()
        _downloadProgress.update { it - bookId }
    }

    fun clearSyncError() {
        _syncStatus.update { it.copy(errorMessage = null) }
    }

    private fun cacheCoverArt(bookId: String, coverBytes: ByteArray?): Pair<String?, String?> {
        if (coverBytes == null || coverBytes.isEmpty()) return null to null
        return try {
            // Save untouched original full-resolution M4B cover bytes (e.g. 600x600+) for crisp Player display
            val fullFile = fullCoverFileFor(bookId)
            fullFile.writeBytes(coverBytes)

            // Also save a compact 160x160 JPEG thumbnail strictly for remote catalog JSON sync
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
