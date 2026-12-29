package com.goldcd.audiobookdrive.multiformat

import com.goldcd.audiobookdrive.drive.GoogleDriveClient
import com.goldcd.audiobookdrive.m4b.ByteRangeSource
import com.goldcd.audiobookdrive.m4b.FileByteRangeSource
import com.goldcd.audiobookdrive.m4b.M4bMetadataParser
import com.goldcd.audiobookdrive.m4b.ParsedM4bMetadata
import com.goldcd.audiobookdrive.model.AudioTrackFile
import com.goldcd.audiobookdrive.model.AudiobookEntry
import com.goldcd.audiobookdrive.model.BookMetadataOverride
import com.goldcd.audiobookdrive.model.ChapterInfo
import com.goldcd.audiobookdrive.model.ChapterSegmentationMode
import com.goldcd.audiobookdrive.model.LibraryMount
import com.goldcd.audiobookdrive.model.MetadataSourceStatus
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File
import java.util.Locale

/**
 * Isolated facade coordinating:
 * 1. Remote discovery & best-effort metadata/duration probing for non-M4B (`.mp3` / `.m4a`) books.
 * 2. Classification & dynamic chapter slicing (`EMBEDDED`, `FILE`, `DURATION`) + user override
 *    projection across all books (`AudiobookEntry`) without mutating cloud storage.
 * 3. Multi-track local directory downloads, hydration, storage measurement, and deletion.
 */
object MultiFormatBookFacade {

    private const val MAX_DIRECT_TRACK_PROBES = 12
    private const val DEFAULT_FALLBACK_BYTES_PER_MS = 16.0 // ~128 kbps fallback if header unreadable
    private const val MAX_SIDECAR_COVER_BYTES = 4 * 1024 * 1024L
    private const val MAX_NFO_BYTES = 64 * 1024
    private const val MAX_M3U_BYTES = 256 * 1024L

    /**
     * Fetches any `.m3u` / `.m3u8` playlist files discovered in the scanned tree (bounded 4x parallel,
     * 0 network calls if no playlists exist) so [BookFolderClusterer] can use them as the authoritative
     * definition of track membership and playback order.
     */
    suspend fun clusterScannedLibrary(
        rootFolderId: String,
        nodes: List<DriveScannedNode>,
        driveClient: GoogleDriveClient
    ): LibraryClusterResult {
        val m3uNodes = nodes.filter {
            it.kind == ScannedNodeKind.PLAYLIST_M3U && it.sizeBytes in 1L..MAX_M3U_BYTES
        }
        if (m3uNodes.isEmpty()) {
            return BookFolderClusterer.cluster(rootFolderId = rootFolderId, nodes = nodes)
        }

        val sem = Semaphore(4)
        val parsedList = coroutineScope {
            m3uNodes.map { plNode ->
                async {
                    sem.withPermit {
                        runCatching {
                            val bytes = driveClient.createRangeSource(plNode.id, plNode.sizeBytes)
                                .readRange(0L, plNode.sizeBytes.toInt())
                            M3uPlaylistParser.parse(
                                playlistFileId = plNode.id,
                                rawBytes = bytes,
                                isM3u8Extension = plNode.name.endsWith(".m3u8", ignoreCase = true)
                            )
                        }.getOrNull()
                    }
                }
            }.awaitAll()
        }.filterNotNull()

        val playlistsById = parsedList.associateBy { it.playlistFileId }
        return BookFolderClusterer.cluster(
            rootFolderId = rootFolderId,
            nodes = nodes,
            parsedPlaylists = playlistsById
        )
    }

    /**
     * Normalizes a newly parsed single-file `.m4b` entry so chapterless or filename-fallback M4Bs
     * automatically receive `GENERATED` status and 30-minute virtual chapters while rich M4Bs stay
     * `EMBEDDED`.
     */
    fun classifyParsedM4bEntry(
        entry: AudiobookEntry,
        hadEmbeddedTitleAndAuthor: Boolean
    ): AudiobookEntry {
        val embChaps = entry.embeddedChapters.ifEmpty { entry.chapters }
        val hasRealEmbeddedChapters = embChaps.size >= 2
        val baseStatus = if (hasRealEmbeddedChapters && hadEmbeddedTitleAndAuthor) {
            MetadataSourceStatus.EMBEDDED
        } else {
            MetadataSourceStatus.GENERATED
        }
        val defaultMode = if (hasRealEmbeddedChapters) {
            ChapterSegmentationMode.EMBEDDED
        } else {
            ChapterSegmentationMode.DURATION
        }
        return entry.copy(
            embeddedChapters = embChaps,
            baseTitle = entry.baseTitle.ifBlank { entry.title },
            baseAuthor = entry.baseAuthor.ifBlank { entry.author },
            baseNarrator = entry.baseNarrator.ifEmpty { entry.narrator },
            baseMetadataStatus = baseStatus,
            defaultChapterMode = defaultMode,
            metadataStatus = baseStatus,
            activeChapterMode = defaultMode
        )
    }

    /**
     * Fills missing cover art, narrator, description, or fallback title/author on a standalone
     * `.m4b` file when it lives inside its own folder alongside a `cover.jpg` or `.nfo`.
     * Never overrides embedded `.m4b` tags or artwork when already present.
     */
    suspend fun enrichFolderWrappedM4bIfMissingFields(
        parsed: ParsedM4bMetadata,
        fileName: String,
        hadEmbeddedTitleAndAuthor: Boolean,
        folderContext: M4bFolderContext?,
        driveClient: GoogleDriveClient
    ): ParsedM4bMetadata = runCatching {
        if (folderContext == null) return parsed

        val sidecarCover = if (parsed.coverBytes == null) {
            folderContext.imageFiles
                .firstOrNull { it.sizeBytes in 512L..MAX_SIDECAR_COVER_BYTES }
                ?.let { img ->
                    runCatching {
                        driveClient.createRangeSource(img.id, img.sizeBytes)
                            .readRange(0L, img.sizeBytes.toInt())
                    }.getOrNull()
                }
        } else {
            null
        }

        val needsTextFallback = !hadEmbeddedTitleAndAuthor ||
            parsed.narrator.isNullOrBlank() ||
            parsed.description.isNullOrBlank()

        val nfo = if (needsTextFallback) {
            folderContext.nfoFiles.firstOrNull()?.let { nfoNode ->
                runCatching {
                    val len = nfoNode.sizeBytes.coerceIn(1L, MAX_NFO_BYTES.toLong()).toInt()
                    val bytes = driveClient.createRangeSource(nfoNode.id, nfoNode.sizeBytes.coerceAtLeast(len.toLong()))
                        .readRange(0L, len)
                    SidecarAndPathHeuristics.parseNfoBestEffort(bytes)
                }.getOrNull()
            } ?: ParsedNfoMetadata()
        } else {
            ParsedNfoMetadata()
        }

        val pathGuess = if (!hadEmbeddedTitleAndAuthor) {
            SidecarAndPathHeuristics.inferFromFolderAndFileNames(
                folderHierarchyNames = folderContext.folderHierarchyNames,
                ancestorHintNames = emptyList(),
                fileNames = listOf(fileName)
            )
        } else {
            null
        }

        parsed.copy(
            title = if (hadEmbeddedTitleAndAuthor) {
                parsed.title
            } else {
                nfo.title ?: pathGuess?.title ?: parsed.title
            },
            author = if (hadEmbeddedTitleAndAuthor) {
                parsed.author
            } else {
                nfo.author ?: pathGuess?.author ?: parsed.author
            },
            narrator = parsed.narrator?.takeIf { it.isNotBlank() }
                ?: nfo.narrator
                ?: pathGuess?.narrator,
            description = parsed.description?.takeIf { it.isNotBlank() } ?: nfo.description,
            coverBytes = parsed.coverBytes ?: sidecarCover
        )
    }.getOrDefault(parsed)

    /**
     * Projects user overrides from `SyncedPlayerState.bookOverrides` and dynamically computes
     * `chapters` according to the active [ChapterSegmentationMode] and [generatedChapterMinutes].
     */
    fun applyOverridesAndChapters(
        rawEntry: AudiobookEntry,
        overrides: Map<String, BookMetadataOverride>,
        generatedChapterMinutes: Int
    ): AudiobookEntry {
        val rawTitle = rawEntry.baseTitle.ifBlank { rawEntry.title }
        val rawAuthor = rawEntry.baseAuthor.ifBlank { rawEntry.author }
        val rawNarrator = rawEntry.baseNarrator.ifEmpty { rawEntry.narrator }

        // Ensure legacy cached M4B entries loaded from disk have embeddedChapters populated
        val embChaps = when {
            rawEntry.embeddedChapters.isNotEmpty() -> rawEntry.embeddedChapters
            !rawEntry.isMultiTrack && rawEntry.chapters.size >= 2 &&
                rawEntry.defaultChapterMode == ChapterSegmentationMode.EMBEDDED -> rawEntry.chapters
            else -> emptyList()
        }

        val inferredDefaultMode = when {
            rawEntry.isMultiTrack -> {
                if (rawEntry.tracks.size >= 2) {
                    ChapterSegmentationMode.FILE
                } else if (embChaps.size >= 2) {
                    ChapterSegmentationMode.EMBEDDED
                } else {
                    ChapterSegmentationMode.DURATION
                }
            }
            embChaps.size >= 2 -> ChapterSegmentationMode.EMBEDDED
            rawEntry.durationMs > 0L -> ChapterSegmentationMode.DURATION
            else -> rawEntry.defaultChapterMode
        }

        val inferredBaseStatus = when {
            rawEntry.isMultiTrack -> MetadataSourceStatus.GENERATED
            rawEntry.baseMetadataStatus == MetadataSourceStatus.GENERATED -> MetadataSourceStatus.GENERATED
            embChaps.size < 2 && rawEntry.durationMs > 0L -> MetadataSourceStatus.GENERATED
            else -> MetadataSourceStatus.EMBEDDED
        }

        val activeOverride = overrides[rawEntry.id]?.takeIf { it.isActive }
        val resolvedTitle = activeOverride?.title?.trim()?.takeIf { it.isNotBlank() } ?: rawTitle
        val resolvedAuthor = activeOverride?.author?.trim()?.takeIf { it.isNotBlank() } ?: rawAuthor
        val resolvedNarrator = activeOverride?.narrator?.trim() ?: rawNarrator
        val resolvedMode = activeOverride?.chapterMode ?: inferredDefaultMode
        val resolvedStatus = if (activeOverride != null) {
            MetadataSourceStatus.EDITED
        } else {
            inferredBaseStatus
        }

        val totalDuration = if (rawEntry.isMultiTrack) {
            rawEntry.tracks.sumOf { it.durationMs.coerceAtLeast(0L) }.takeIf { it > 0L }
                ?: rawEntry.durationMs
        } else {
            rawEntry.durationMs
        }

        val resolvedChapters = buildChapters(
            mode = resolvedMode,
            embeddedChapters = embChaps,
            tracks = rawEntry.tracks,
            totalDurationMs = totalDuration,
            bookTitle = resolvedTitle,
            generatedChapterMinutes = generatedChapterMinutes
        )

        return rawEntry.copy(
            title = resolvedTitle,
            author = resolvedAuthor,
            narrator = resolvedNarrator,
            durationMs = totalDuration,
            chapters = resolvedChapters,
            embeddedChapters = embChaps,
            baseTitle = rawTitle,
            baseAuthor = rawAuthor,
            baseNarrator = rawNarrator,
            baseMetadataStatus = inferredBaseStatus,
            defaultChapterMode = inferredDefaultMode,
            metadataStatus = resolvedStatus,
            activeChapterMode = resolvedMode
        )
    }

    fun buildChapters(
        mode: ChapterSegmentationMode,
        embeddedChapters: List<ChapterInfo>,
        tracks: List<AudioTrackFile>,
        totalDurationMs: Long,
        bookTitle: String,
        generatedChapterMinutes: Int
    ): List<ChapterInfo> {
        return when (mode) {
            ChapterSegmentationMode.EMBEDDED -> {
                if (embeddedChapters.isNotEmpty()) {
                    embeddedChapters
                } else {
                    buildDurationChapters(totalDurationMs, generatedChapterMinutes)
                }
            }

            ChapterSegmentationMode.FILE -> {
                if (tracks.isNotEmpty()) {
                    var cursorMs = 0L
                    tracks.mapIndexed { idx, track ->
                        val dur = track.durationMs.coerceAtLeast(0L)
                        val label = track.trackTitle?.takeIf { it.isNotBlank() }
                            ?: SidecarAndPathHeuristics.buildFileChapterTitle(
                                indexZeroBased = idx,
                                totalTracks = tracks.size,
                                rawTrackTagTitle = null,
                                fileName = track.fileName,
                                bookTitle = bookTitle
                            )
                        val chap = ChapterInfo(
                            index = idx,
                            title = label,
                            startMs = cursorMs,
                            durationMs = dur
                        )
                        cursorMs += dur
                        chap
                    }
                } else if (embeddedChapters.isNotEmpty()) {
                    embeddedChapters
                } else if (totalDurationMs > 0L) {
                    listOf(ChapterInfo(0, bookTitle.ifBlank { "Chapter 1" }, 0L, totalDurationMs))
                } else {
                    emptyList()
                }
            }

            ChapterSegmentationMode.DURATION -> {
                buildDurationChapters(totalDurationMs, generatedChapterMinutes)
            }
        }
    }

    fun buildDurationChapters(totalDurationMs: Long, generatedChapterMinutes: Int): List<ChapterInfo> {
        if (totalDurationMs <= 0L) return emptyList()
        val chunkMs = generatedChapterMinutes.coerceIn(5, 180) * 60_000L
        if (totalDurationMs <= chunkMs) {
            return listOf(ChapterInfo(index = 0, title = "Chapter 1", startMs = 0L, durationMs = totalDurationMs))
        }

        val slices = mutableListOf<ChapterInfo>()
        var start = 0L
        var index = 0
        while (start < totalDurationMs) {
            val remaining = totalDurationMs - start
            // Avoid a tiny < 60s trailing stub chapter by absorbing it into the final slice
            val dur = if (remaining <= chunkMs + 60_000L) remaining else chunkMs
            slices += ChapterInfo(
                index = index,
                title = "Chapter ${index + 1}",
                startMs = start,
                durationMs = dur
            )
            start += dur
            index++
        }
        return slices
    }

    /**
     * Builds an initial unindexed placeholder [AudiobookEntry] for immediate progressive UI display
     * before remote HTTP Range metadata probing runs.
     */
    fun createInitialOrCachedEntry(
        cluster: ClusteredMultiFormatBook,
        mount: LibraryMount,
        cached: AudiobookEntry?,
        audiobooksDir: File
    ): AudiobookEntry {
        if (cached != null &&
            cached.isMetadataLoaded &&
            cached.sizeBytes == cluster.totalSizeBytes &&
            cached.tracks.size == cluster.audioFiles.size
        ) {
            return hydrateMultiTrackLocalState(
                audiobooksDir,
                cached.copy(
                    provider = mount.provider,
                    libraryId = mount.id,
                    relativePath = cluster.relativeFolderPath,
                    dateAddedEpochMs = cluster.dateAddedEpochMs
                )
            )
        }

        val pathGuess = SidecarAndPathHeuristics.inferFromFolderAndFileNames(
            folderHierarchyNames = cluster.folderHierarchyNames,
            ancestorHintNames = cluster.ancestorHintNames,
            fileNames = cluster.audioFiles.map { it.name }
        )
        val initialTracks = cluster.audioFiles.map { node ->
            AudioTrackFile(
                id = node.id,
                fileName = node.name,
                relativePath = node.relativePath,
                sizeBytes = node.sizeBytes,
                durationMs = 0L
            )
        }
        val defaultMode = if (initialTracks.size >= 2) {
            ChapterSegmentationMode.FILE
        } else {
            ChapterSegmentationMode.DURATION
        }

        return hydrateMultiTrackLocalState(
            audiobooksDir,
            AudiobookEntry(
                id = cluster.bookId,
                provider = mount.provider,
                remoteFileId = cluster.primaryFolderId ?: cluster.audioFiles.first().id,
                driveFileId = cluster.primaryFolderId ?: cluster.audioFiles.first().id,
                libraryId = mount.id,
                fileName = cluster.displayFolderName,
                relativePath = cluster.relativeFolderPath,
                title = cached?.baseTitle?.takeIf { it.isNotBlank() } ?: pathGuess.title,
                author = cached?.baseAuthor?.takeIf { it.isNotBlank() } ?: pathGuess.author,
                sizeBytes = cluster.totalSizeBytes,
                dateAddedEpochMs = cluster.dateAddedEpochMs,
                tracks = initialTracks,
                baseTitle = pathGuess.title,
                baseAuthor = pathGuess.author,
                baseMetadataStatus = MetadataSourceStatus.GENERATED,
                defaultChapterMode = defaultMode,
                metadataStatus = MetadataSourceStatus.GENERATED,
                activeChapterMode = defaultMode,
                isMetadataLoaded = false
            )
        )
    }

    /**
     * Remotely probes tags, `.nfo` sidecars, cover images, and track durations for a non-M4B
     * book candidate. Completely fault-isolated: returns a playable path-derived entry even if
     * individual HTTP Range probes fail.
     */
    suspend fun enrichClusteredBook(
        cluster: ClusteredMultiFormatBook,
        placeholder: AudiobookEntry,
        audiobooksDir: File,
        driveClient: GoogleDriveClient,
        cacheCoverArt: (bookId: String, coverBytes: ByteArray?) -> Pair<String?, String?>
    ): AudiobookEntry = runCatching {
        val pathGuess = SidecarAndPathHeuristics.inferFromFolderAndFileNames(
            folderHierarchyNames = cluster.folderHierarchyNames,
            ancestorHintNames = cluster.ancestorHintNames,
            fileNames = cluster.audioFiles.map { it.name }
        )

        // 1. Best-effort .nfo sidecar parse (if present and small)
        val nfoMeta = cluster.nfoFiles.firstOrNull()?.let { nfoNode ->
            runCatching {
                val len = nfoNode.sizeBytes.coerceIn(1L, MAX_NFO_BYTES.toLong()).toInt()
                val bytes = driveClient.createRangeSource(nfoNode.id, nfoNode.sizeBytes.coerceAtLeast(len.toLong()))
                    .readRange(0L, len)
                SidecarAndPathHeuristics.parseNfoBestEffort(bytes)
            }.getOrNull()
        } ?: ParsedNfoMetadata()

        // 2. Sidecar cover image check (preferring cover.jpg / largest image in book folder)
        val sidecarCoverBytes = cluster.imageFiles
            .firstOrNull { it.sizeBytes in 512L..MAX_SIDECAR_COVER_BYTES }
            ?.let { imgNode ->
                runCatching {
                    driveClient.createRangeSource(imgNode.id, imgNode.sizeBytes)
                        .readRange(0L, imgNode.sizeBytes.toInt())
                }.getOrNull()
            }

        // 3. Probe Track 1 for embedded tags, embedded cover (if no sidecar image), and bitrate/duration
        val firstNode = cluster.audioFiles.first()
        val firstLocal = localTrackFileFor(audiobooksDir, placeholder.id, 0, firstNode.name)
            .takeIf { it.exists() && it.length() > 0L }
        val firstSource: ByteRangeSource = if (firstLocal != null) {
            FileByteRangeSource(firstLocal)
        } else {
            driveClient.createRangeSource(firstNode.id, firstNode.sizeBytes)
        }

        val isFirstM4a = firstNode.name.endsWith(".m4a", ignoreCase = true)
        var firstAlbum: String? = null
        var firstTrackTitle: String? = null
        var firstAuthor: String? = null
        var firstNarrator: String? = null
        var firstDesc: String? = null
        var firstDurationMs = 0L
        var embeddedCoverBytes: ByteArray? = null
        var singleFileEmbeddedChapters: List<ChapterInfo> = emptyList()

        if (isFirstM4a) {
            val m4a = runCatching { M4bMetadataParser.parse(firstSource, firstNode.name) }.getOrNull()
            if (m4a != null) {
                firstAlbum = m4a.album
                firstTrackTitle = m4a.title
                firstAuthor = m4a.author
                firstNarrator = m4a.narrator
                firstDesc = m4a.description
                firstDurationMs = m4a.durationMs
                if (sidecarCoverBytes == null) embeddedCoverBytes = m4a.coverBytes
                if (cluster.audioFiles.size == 1 && m4a.chapters.size >= 2) {
                    singleFileEmbeddedChapters = m4a.chapters
                }
            }
        } else {
            val mp3 = Mp3MetadataParser.parse(
                source = firstSource,
                includeCoverArt = sidecarCoverBytes == null,
                allowId3v1TailRead = true
            )
            firstAlbum = mp3.album
            firstTrackTitle = mp3.title
            firstAuthor = mp3.author
            firstNarrator = mp3.narrator
            firstDesc = mp3.description
            firstDurationMs = mp3.durationMs
            embeddedCoverBytes = mp3.coverBytes
            if (cluster.audioFiles.size == 1 && mp3.chapters.size >= 2) {
                singleFileEmbeddedChapters = mp3.chapters
            }
        }

        // Resolve best-effort Book Title, Author, Narrator, and Description
        val singleTrackCleanTagTitle = if (cluster.audioFiles.size == 1) {
            firstTrackTitle?.takeUnless {
                Regex("""\b(?:part|pt|track|ch|chapter)\s*0*\d+\s*$""", RegexOption.IGNORE_CASE).containsMatchIn(it)
            }
        } else {
            null
        }

        val resolvedBookTitle = listOfNotNull(
            nfoMeta.title,
            firstAlbum?.let(SidecarAndPathHeuristics::cleanDisplayValue),
            singleTrackCleanTagTitle?.let(SidecarAndPathHeuristics::cleanDisplayValue),
            pathGuess.title
        ).firstOrNull { it.isNotBlank() } ?: "Untitled Audiobook"

        val resolvedAuthor = listOfNotNull(
            firstAuthor?.let(SidecarAndPathHeuristics::normalizePersonName)
                ?.takeUnless { it.equals("Unknown Author", ignoreCase = true) },
            nfoMeta.author,
            pathGuess.author
        ).firstOrNull { it.isNotBlank() } ?: "Unknown Author"

        val resolvedNarrator = listOfNotNull(
            nfoMeta.narrator,
            firstNarrator?.let(SidecarAndPathHeuristics::normalizePersonName),
            pathGuess.narrator
        ).firstOrNull { it.isNotBlank() }.orEmpty()

        val resolvedDescription = listOfNotNull(
            nfoMeta.description,
            firstDesc
        ).firstOrNull { it.isNotBlank() }.orEmpty()

        // 4. Resolve per-track durations & chapter labels across all tracks
        val bytesPerMsEstimate = if (firstDurationMs > 0L && firstNode.sizeBytes > 0L) {
            (firstNode.sizeBytes.toDouble() / firstDurationMs.toDouble()).coerceAtLeast(1.0)
        } else {
            DEFAULT_FALLBACK_BYTES_PER_MS
        }

        val totalTracks = cluster.audioFiles.size
        val firstHint = cluster.m3uTrackHints[firstNode.id]
        val enrichedTracks = if (totalTracks == 1) {
            val dur = firstDurationMs.takeIf { it > 0L }
                ?: firstHint?.durationMs?.takeIf { it > 0L }
                ?: (firstNode.sizeBytes / bytesPerMsEstimate).toLong()
            listOf(
                AudioTrackFile(
                    id = firstNode.id,
                    fileName = firstNode.name,
                    relativePath = firstNode.relativePath,
                    sizeBytes = firstNode.sizeBytes,
                    durationMs = dur,
                    trackTitle = SidecarAndPathHeuristics.buildFileChapterTitle(
                        indexZeroBased = 0,
                        totalTracks = 1,
                        rawTrackTagTitle = firstTrackTitle ?: firstHint?.title,
                        fileName = firstNode.name,
                        bookTitle = resolvedBookTitle
                    )
                )
            )
        } else if (totalTracks <= MAX_DIRECT_TRACK_PROBES) {
            val sem = Semaphore(4)
            coroutineScope {
                cluster.audioFiles.mapIndexed { idx, node ->
                    async {
                        val hint = cluster.m3uTrackHints[node.id]
                        if (idx == 0) {
                            val dur0 = firstDurationMs.takeIf { it > 0L }
                                ?: hint?.durationMs?.takeIf { it > 0L }
                                ?: (node.sizeBytes / bytesPerMsEstimate).toLong()
                            AudioTrackFile(
                                id = node.id,
                                fileName = node.name,
                                relativePath = node.relativePath,
                                sizeBytes = node.sizeBytes,
                                durationMs = dur0,
                                trackTitle = SidecarAndPathHeuristics.buildFileChapterTitle(
                                    indexZeroBased = 0,
                                    totalTracks = totalTracks,
                                    rawTrackTagTitle = firstTrackTitle ?: hint?.title,
                                    fileName = node.name,
                                    bookTitle = resolvedBookTitle
                                )
                            )
                        } else {
                            sem.withPermit {
                                probeSingleTrackSummary(
                                    idx = idx,
                                    totalTracks = totalTracks,
                                    node = node,
                                    m3uHint = hint,
                                    bookId = placeholder.id,
                                    bookTitle = resolvedBookTitle,
                                    audiobooksDir = audiobooksDir,
                                    driveClient = driveClient,
                                    fallbackBytesPerMs = bytesPerMsEstimate
                                )
                            }
                        }
                    }
                }.awaitAll()
            }
        } else {
            // > 12 tracks: use #EXTINF duration/title from .m3u when present, else scale from Track 1 bitrate
            cluster.audioFiles.mapIndexed { idx, node ->
                val hint = cluster.m3uTrackHints[node.id]
                val dur = when {
                    idx == 0 && firstDurationMs > 0L -> firstDurationMs
                    hint?.durationMs != null && hint.durationMs > 0L -> hint.durationMs
                    else -> (node.sizeBytes / bytesPerMsEstimate).toLong().coerceAtLeast(1_000L)
                }
                AudioTrackFile(
                    id = node.id,
                    fileName = node.name,
                    relativePath = node.relativePath,
                    sizeBytes = node.sizeBytes,
                    durationMs = dur,
                    trackTitle = SidecarAndPathHeuristics.buildFileChapterTitle(
                        indexZeroBased = idx,
                        totalTracks = totalTracks,
                        rawTrackTagTitle = (if (idx == 0) firstTrackTitle else null) ?: hint?.title,
                        fileName = node.name,
                        bookTitle = resolvedBookTitle
                    )
                )
            }
        }

        val (coverName, thumbB64) = cacheCoverArt(
            placeholder.id,
            sidecarCoverBytes ?: embeddedCoverBytes
        )

        val defaultMode = when {
            totalTracks >= 2 -> ChapterSegmentationMode.FILE
            singleFileEmbeddedChapters.size >= 2 -> ChapterSegmentationMode.EMBEDDED
            else -> ChapterSegmentationMode.DURATION
        }
        val totalDuration = enrichedTracks.sumOf { it.durationMs.coerceAtLeast(0L) }

        hydrateMultiTrackLocalState(
            audiobooksDir,
            placeholder.copy(
                title = resolvedBookTitle,
                author = resolvedAuthor,
                narrator = resolvedNarrator,
                description = resolvedDescription,
                durationMs = totalDuration,
                tracks = enrichedTracks,
                embeddedChapters = singleFileEmbeddedChapters,
                baseTitle = resolvedBookTitle,
                baseAuthor = resolvedAuthor,
                baseNarrator = resolvedNarrator,
                baseMetadataStatus = MetadataSourceStatus.GENERATED,
                defaultChapterMode = defaultMode,
                metadataStatus = MetadataSourceStatus.GENERATED,
                activeChapterMode = defaultMode,
                coverCacheFileName = coverName ?: placeholder.coverCacheFileName,
                coverBase64Thumb = thumbB64 ?: placeholder.coverBase64Thumb,
                isMetadataLoaded = true
            )
        )
    }.getOrElse {
        hydrateMultiTrackLocalState(
            audiobooksDir,
            placeholder.copy(isMetadataLoaded = true)
        )
    }

    private suspend fun probeSingleTrackSummary(
        idx: Int,
        totalTracks: Int,
        node: DriveScannedNode,
        m3uHint: M3uTrackHint?,
        bookId: String,
        bookTitle: String,
        audiobooksDir: File,
        driveClient: GoogleDriveClient,
        fallbackBytesPerMs: Double
    ): AudioTrackFile = runCatching {
        val localFile = localTrackFileFor(audiobooksDir, bookId, idx, node.name)
            .takeIf { it.exists() && it.length() > 0L }
        val src: ByteRangeSource = if (localFile != null) {
            FileByteRangeSource(localFile)
        } else {
            driveClient.createRangeSource(node.id, node.sizeBytes)
        }

        val (rawTitle, durMs) = if (node.name.endsWith(".m4a", ignoreCase = true)) {
            val parsed = M4bMetadataParser.parse(src, node.name)
            parsed.title to parsed.durationMs
        } else {
            val parsed = Mp3MetadataParser.parse(
                source = src,
                includeCoverArt = false,
                allowId3v1TailRead = false
            )
            parsed.title to parsed.durationMs
        }

        val resolvedDur = durMs.takeIf { it > 0L }
            ?: m3uHint?.durationMs?.takeIf { it > 0L }
            ?: (node.sizeBytes / fallbackBytesPerMs).toLong()
        AudioTrackFile(
            id = node.id,
            fileName = node.name,
            relativePath = node.relativePath,
            sizeBytes = node.sizeBytes,
            durationMs = resolvedDur,
            trackTitle = SidecarAndPathHeuristics.buildFileChapterTitle(
                indexZeroBased = idx,
                totalTracks = totalTracks,
                rawTrackTagTitle = rawTitle ?: m3uHint?.title,
                fileName = node.name,
                bookTitle = bookTitle
            )
        )
    }.getOrElse {
        AudioTrackFile(
            id = node.id,
            fileName = node.name,
            relativePath = node.relativePath,
            sizeBytes = node.sizeBytes,
            durationMs = m3uHint?.durationMs?.takeIf { it > 0L }
                ?: (node.sizeBytes / fallbackBytesPerMs).toLong().coerceAtLeast(1_000L),
            trackTitle = SidecarAndPathHeuristics.buildFileChapterTitle(
                indexZeroBased = idx,
                totalTracks = totalTracks,
                rawTrackTagTitle = m3uHint?.title,
                fileName = node.name,
                bookTitle = bookTitle
            )
        )
    }

    // --- Isolated Multi-Track Local File Storage ---

    private fun safeStem(value: String): String =
        value.replace(Regex("[^A-Za-z0-9._-]"), "_")

    fun bookDirectoryFor(audiobooksDir: File, bookId: String): File =
        File(audiobooksDir, "mf_${safeStem(bookId)}")

    fun localTrackFileFor(
        audiobooksDir: File,
        bookId: String,
        trackIndex: Int,
        originalFileName: String
    ): File {
        val ext = originalFileName.substringAfterLast('.', "mp3").lowercase(Locale.ROOT)
        val padded = (trackIndex + 1).toString().padStart(4, '0')
        return File(bookDirectoryFor(audiobooksDir, bookId), "track_$padded.$ext")
    }

    fun hydrateMultiTrackLocalState(audiobooksDir: File, entry: AudiobookEntry): AudiobookEntry {
        if (!entry.isMultiTrack) return entry
        var allPresent = entry.tracks.isNotEmpty()
        val hydratedTracks = entry.tracks.mapIndexed { idx, track ->
            val f = localTrackFileFor(audiobooksDir, entry.id, idx, track.fileName)
            val exists = f.exists() && f.length() > 0L
            if (!exists) allPresent = false
            track.copy(localFilePath = if (exists) f.absolutePath else null)
        }
        return entry.copy(
            tracks = hydratedTracks,
            isDownloaded = allPresent,
            localFilePath = if (allPresent) hydratedTracks.firstOrNull()?.localFilePath else null
        )
    }

    suspend fun downloadMultiTrackBook(
        book: AudiobookEntry,
        audiobooksDir: File,
        driveClient: GoogleDriveClient,
        onOverallFraction: (Float) -> Unit
    ): AudiobookEntry {
        val bookDir = bookDirectoryFor(audiobooksDir, book.id).apply { mkdirs() }
        val totalBookBytes = book.tracks.sumOf { it.sizeBytes.coerceAtLeast(0L) }
            .takeIf { it > 0L } ?: book.sizeBytes

        var completedPriorBytes = 0L
        val updatedTracks = ArrayList<AudioTrackFile>(book.tracks.size)

        for ((idx, track) in book.tracks.withIndex()) {
            val destFile = localTrackFileFor(audiobooksDir, book.id, idx, track.fileName)
            val alreadyComplete = destFile.exists() &&
                destFile.length() > 0L &&
                (track.sizeBytes <= 0L || destFile.length() == track.sizeBytes)

            if (!alreadyComplete) {
                val priorSnapshot = completedPriorBytes
                driveClient.downloadM4bFile(
                    fileId = track.id,
                    destFile = destFile,
                    expectedBytes = track.sizeBytes
                ) { trackDownloaded, _ ->
                    val frac = if (totalBookBytes > 0L) {
                        ((priorSnapshot + trackDownloaded).toFloat() / totalBookBytes.toFloat())
                            .coerceIn(0.01f, 0.99f)
                    } else {
                        ((idx.toFloat() + 0.5f) / book.tracks.size.coerceAtLeast(1).toFloat())
                            .coerceIn(0.01f, 0.99f)
                    }
                    onOverallFraction(frac)
                }
            }

            completedPriorBytes += destFile.length().coerceAtLeast(track.sizeBytes)
            if (totalBookBytes > 0L) {
                onOverallFraction(
                    (completedPriorBytes.toFloat() / totalBookBytes.toFloat()).coerceIn(0.01f, 0.99f)
                )
            }

            // Upgrade to frame-accurate local duration & ID3 track title now that the file is on disk!
            val exactLocal = runCatching {
                val localSrc = FileByteRangeSource(destFile)
                if (destFile.name.endsWith(".m4a", ignoreCase = true)) {
                    val m4a = M4bMetadataParser.parse(localSrc, track.fileName)
                    m4a.durationMs to m4a.title
                } else {
                    val mp3 = Mp3MetadataParser.parse(
                        source = localSrc,
                        includeCoverArt = false,
                        allowId3v1TailRead = false
                    )
                    mp3.durationMs to mp3.title
                }
            }.getOrNull()

            val exactDur = exactLocal?.first?.takeIf { it > 0L } ?: track.durationMs
            val exactLabel = SidecarAndPathHeuristics.buildFileChapterTitle(
                indexZeroBased = idx,
                totalTracks = book.tracks.size,
                rawTrackTagTitle = exactLocal?.second,
                fileName = track.fileName,
                bookTitle = book.baseTitle.ifBlank { book.title }
            )

            updatedTracks += track.copy(
                sizeBytes = destFile.length(),
                durationMs = exactDur,
                trackTitle = track.trackTitle?.takeIf { it.isNotBlank() && !it.startsWith("Chapter ") }
                    ?: exactLabel,
                localFilePath = destFile.absolutePath
            )
        }

        // Remove any stale leftover .part files
        bookDir.listFiles()?.filter { it.name.endsWith(".part") }?.forEach { it.delete() }

        val totalExactDuration = updatedTracks.sumOf { it.durationMs.coerceAtLeast(0L) }
            .takeIf { it > 0L } ?: book.durationMs

        return book.copy(
            durationMs = totalExactDuration,
            tracks = updatedTracks,
            isDownloaded = true,
            localFilePath = updatedTracks.firstOrNull()?.localFilePath,
            isMetadataLoaded = true
        )
    }

    fun deleteMultiTrackLocalFiles(audiobooksDir: File, bookId: String) {
        val dir = bookDirectoryFor(audiobooksDir, bookId)
        if (dir.exists()) {
            dir.deleteRecursively()
        }
    }

    fun measureMultiTrackLocalBytes(audiobooksDir: File): Long {
        return audiobooksDir.listFiles()
            ?.filter { it.isDirectory && it.name.startsWith("mf_") }
            ?.sumOf { dir ->
                dir.listFiles()
                    ?.filter { f -> f.isFile && !f.name.endsWith(".part") }
                    ?.sumOf { f -> f.length() } ?: 0L
            } ?: 0L
    }
}
