package com.goldcd.audiobookdrive.multiformat

import java.util.Locale

enum class ScannedNodeKind {
    FOLDER,
    AUDIO_M4B,
    AUDIO_OTHER,
    IMAGE,
    NFO,
    PLAYLIST_M3U
}

data class DriveScannedNode(
    val id: String,
    val parentFolderId: String,
    val name: String,
    val relativePath: String,
    val kind: ScannedNodeKind,
    val sizeBytes: Long = 0L,
    val dateAddedEpochMs: Long = 0L
)

/**
 * Optional sibling/wrapper context attached to a standalone `.m4b` file when it lives inside its
 * own single-book subfolder, allowing fallback to sibling `cover.jpg`, `.nfo`, or clean folder
 * names ONLY when the `.m4b` itself is missing embedded artwork or tags.
 */
data class M4bFolderContext(
    val folderHierarchyNames: List<String> = emptyList(),
    val imageFiles: List<DriveScannedNode> = emptyList(),
    val nfoFiles: List<DriveScannedNode> = emptyList()
)

data class ClusteredMultiFormatBook(
    val bookId: String,
    val primaryFolderId: String?,
    val displayFolderName: String,
    val relativeFolderPath: String,
    val folderHierarchyNames: List<String>,
    val ancestorHintNames: List<String>,
    val audioFiles: List<DriveScannedNode>,
    val imageFiles: List<DriveScannedNode>,
    val nfoFiles: List<DriveScannedNode>,
    val totalSizeBytes: Long,
    val dateAddedEpochMs: Long,
    val m3uTrackHints: Map<String, M3uTrackHint> = emptyMap()
)

data class LibraryClusterResult(
    val standaloneM4bFiles: List<DriveScannedNode>,
    val m4bFolderContexts: Map<String, M4bFolderContext> = emptyMap(),
    val multiFormatBooks: List<ClusteredMultiFormatBook>
)

/**
 * Pure, stateless clustering engine that:
 * 1. Keeps every `.m4b` file as a standalone book (attaching optional [M4bFolderContext] if it sits
 *    inside a dedicated single-book subfolder with a `cover.jpg` or `.nfo`).
 * 2. Merges disc/part subfolders (`CD 1`, `Disc 2`, `<Book Title> - Disc 1`, etc.) into a single book.
 * 3. Never lets loose audio files in a parent folder swallow non-disc child book subfolders.
 * 4. Splits messy flat multi-book dumps (where distinct title prefixes + track numbers share one folder)
 *    into separate books while keeping normal leading-numbered chapter lists (`01 Intro..20 End`) intact.
 */
object BookFolderClusterer {

    private val AUDIO_OTHER_EXTENSIONS = setOf("mp3", "m4a")
    private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp")

    // Matches pure disc/part folder names such as "CD 1", "Disc 02", "Part 1", "Vol 1", "01"
    private val PURE_PART_SUBFOLDER_REGEX = Regex(
        """^(?:(?:cd|disc|disk|part|pt|vol|volume|book\s*\d+\s*part|tape|side|ch|chapter)[\s._-]*0*\d+|0*\d{1,3})$""",
        RegexOption.IGNORE_CASE
    )

    // Matches trailing disc/part suffix on prefixed folder names such as "The Laying On Of Hands - Disc 1"
    private val TRAILING_PART_SUBFOLDER_REGEX = Regex(
        """^(.+?)[\s._-]+(?:cd|disc|disk|part|pt|tape|side)[\s._-]*0*\d+\s*$""",
        RegexOption.IGNORE_CASE
    )

    private const val LEADING_NUMBERED_GROUP_KEY = "__leading_numbered_tracks__"

    fun classifyFileName(fileName: String): ScannedNodeKind? {
        val dot = fileName.lastIndexOf('.')
        if (dot <= 0 || dot == fileName.lastIndex) return null
        val ext = fileName.substring(dot + 1).lowercase(Locale.ROOT)
        return when {
            ext == "m4b" -> ScannedNodeKind.AUDIO_M4B
            ext in AUDIO_OTHER_EXTENSIONS -> ScannedNodeKind.AUDIO_OTHER
            ext in IMAGE_EXTENSIONS -> ScannedNodeKind.IMAGE
            ext == "nfo" -> ScannedNodeKind.NFO
            ext == "m3u" || ext == "m3u8" -> ScannedNodeKind.PLAYLIST_M3U
            else -> null
        }
    }

    fun cluster(
        rootFolderId: String,
        nodes: List<DriveScannedNode>,
        parsedPlaylists: Map<String, ParsedM3uPlaylist> = emptyMap()
    ): LibraryClusterResult {
        val standaloneM4bs = nodes.filter { it.kind == ScannedNodeKind.AUDIO_M4B }
        val otherAudios = nodes.filter { it.kind == ScannedNodeKind.AUDIO_OTHER }

        val foldersById = HashMap<String, DriveScannedNode>()
        val childFoldersByParent = HashMap<String, MutableList<DriveScannedNode>>()
        val audioByParent = HashMap<String, MutableList<DriveScannedNode>>()
        val m4bByParent = HashMap<String, MutableList<DriveScannedNode>>()
        val imagesByParent = HashMap<String, MutableList<DriveScannedNode>>()
        val nfosByParent = HashMap<String, MutableList<DriveScannedNode>>()
        val m3usByParent = HashMap<String, MutableList<DriveScannedNode>>()

        for (node in nodes) {
            when (node.kind) {
                ScannedNodeKind.FOLDER -> {
                    foldersById[node.id] = node
                    childFoldersByParent.getOrPut(node.parentFolderId) { mutableListOf() }.add(node)
                }
                ScannedNodeKind.AUDIO_OTHER -> {
                    audioByParent.getOrPut(node.parentFolderId) { mutableListOf() }.add(node)
                }
                ScannedNodeKind.AUDIO_M4B -> {
                    m4bByParent.getOrPut(node.parentFolderId) { mutableListOf() }.add(node)
                }
                ScannedNodeKind.IMAGE -> {
                    imagesByParent.getOrPut(node.parentFolderId) { mutableListOf() }.add(node)
                }
                ScannedNodeKind.NFO -> {
                    nfosByParent.getOrPut(node.parentFolderId) { mutableListOf() }.add(node)
                }
                ScannedNodeKind.PLAYLIST_M3U -> {
                    m3usByParent.getOrPut(node.parentFolderId) { mutableListOf() }.add(node)
                }
            }
        }

        val m4bContexts = buildM4bFolderContexts(
            rootFolderId = rootFolderId,
            standaloneM4bs = standaloneM4bs,
            foldersById = foldersById,
            childFoldersByParent = childFoldersByParent,
            m4bByParent = m4bByParent,
            otherAudioByParent = audioByParent,
            imagesByParent = imagesByParent,
            nfosByParent = nfosByParent
        )

        if (otherAudios.isEmpty()) {
            return LibraryClusterResult(
                standaloneM4bFiles = standaloneM4bs,
                m4bFolderContexts = m4bContexts,
                multiFormatBooks = emptyList()
            )
        }

        val hasAudioMemo = HashMap<String, Boolean>()
        fun hasOtherAudioInSubtree(folderId: String, visiting: MutableSet<String> = HashSet()): Boolean {
            hasAudioMemo[folderId]?.let { return it }
            if (!visiting.add(folderId)) return false
            val direct = !audioByParent[folderId].isNullOrEmpty()
            val inChild = childFoldersByParent[folderId].orEmpty().any {
                hasOtherAudioInSubtree(it.id, visiting)
            }
            val result = direct || inChild
            hasAudioMemo[folderId] = result
            return result
        }

        val results = mutableListOf<ClusteredMultiFormatBook>()

        // 0. Authoritative .m3u / .m3u8 Playlist Resolution:
        // When a valid playlist resolves >= 1 audio files, those exact files (in playlist order!)
        // form the authoritative audiobook definition, and are removed from heuristic clustering.
        val claimedAudioIds = HashSet<String>()
        val authoritativeFolders = HashSet<String>()
        val playlistNodes = nodes.filter { it.kind == ScannedNodeKind.PLAYLIST_M3U }
            .sortedWith { a, b -> SidecarAndPathHeuristics.compareNaturalPaths(a.relativePath, b.relativePath) }

        if (playlistNodes.isNotEmpty() && parsedPlaylists.isNotEmpty()) {
            val otherAudiosByNormRelPath = otherAudios.associateBy {
                it.relativePath.replace('\\', '/').lowercase(Locale.ROOT)
            }

            for (plNode in playlistNodes) {
                val parsed = parsedPlaylists[plNode.id] ?: continue
                if (parsed.entries.isEmpty()) continue

                val plFolderPrefix = plNode.relativePath.replace('\\', '/')
                    .substringBeforeLast('/', "")
                val subtreeAudios = collectSubtreeOtherAudios(
                    startFolderId = plNode.parentFolderId,
                    audioByParent = audioByParent,
                    childFoldersByParent = childFoldersByParent
                )

                val orderedTracks = mutableListOf<DriveScannedNode>()
                val trackHints = HashMap<String, M3uTrackHint>()
                val seenInThisPl = HashSet<String>()

                for (ref in parsed.entries) {
                    val resolved = resolveM3uTrackNode(
                        refPath = ref.normalizedPath,
                        playlistFolderRelPrefix = plFolderPrefix,
                        allByNormRelPath = otherAudiosByNormRelPath,
                        subtreeAudios = subtreeAudios
                    ) ?: continue

                    if (resolved.id !in claimedAudioIds && seenInThisPl.add(resolved.id)) {
                        orderedTracks += resolved
                        if (ref.durationMs != null || !ref.title.isNullOrBlank()) {
                            trackHints[resolved.id] = M3uTrackHint(
                                durationMs = ref.durationMs,
                                title = ref.title
                            )
                        }
                    }
                }

                if (orderedTracks.isEmpty()) continue
                claimedAudioIds += orderedTracks.map { it.id }

                val siblingPlaylistsCount = m3usByParent[plNode.parentFolderId]?.size ?: 1
                val plFolder = foldersById[plNode.parentFolderId]

                // Climb single-book wrapper parent folders if this playlist owns its subfolder
                var effectiveBookFolder: DriveScannedNode? = plFolder
                val hierarchyNames = mutableListOf<String>()
                val collectedImages = mutableListOf<DriveScannedNode>()
                val collectedNfos = mutableListOf<DriveScannedNode>()
                val ancestorHints = mutableListOf<String>()

                if (plFolder != null && siblingPlaylistsCount == 1) {
                    // Authoritative single playlist in this folder: mark its audio folders as owned
                    // so stray/sample files inside the same single-book folder don't spawn ghost books!
                    val distinctTrackFolders = orderedTracks.map { it.parentFolderId }.toSet()
                    val unreferencedInPlFolder = audioByParent[plFolder.id].orEmpty()
                        .filter { it.id !in claimedAudioIds }
                    // Only suppress unlisted files if they don't form a separate multi-file book prefix
                    if (unreferencedInPlFolder.size <= 1 ||
                        splitFlatDirectoryAudiosIfMultiBook(audioByParent[plFolder.id].orEmpty()).size <= 1
                    ) {
                        authoritativeFolders += plFolder.id
                        authoritativeFolders += distinctTrackFolders
                    }

                    hierarchyNames += plFolder.name
                    collectedImages += imagesByParent[plFolder.id].orEmpty()
                    collectedNfos += nfosByParent[plFolder.id].orEmpty()
                    for (tfId in distinctTrackFolders) {
                        if (tfId != plFolder.id) {
                            collectedImages += imagesByParent[tfId].orEmpty()
                            collectedNfos += nfosByParent[tfId].orEmpty()
                        }
                    }

                    // Climb single-child outer wrapper folders (below rootFolderId)
                    var cur: DriveScannedNode = plFolder
                    while (cur.parentFolderId != rootFolderId) {
                        val parent = foldersById[cur.parentFolderId] ?: break
                        val parentDirectAudios = audioByParent[parent.id].orEmpty()
                        val parentActiveChildren = childFoldersByParent[parent.id].orEmpty()
                            .filter { c ->
                                !audioByParent[c.id].isNullOrEmpty() ||
                                    !childFoldersByParent[c.id].isNullOrEmpty()
                            }
                        if (parentDirectAudios.isEmpty() && parentActiveChildren.size == 1 &&
                            (m3usByParent[parent.id]?.size ?: 0) == 0
                        ) {
                            effectiveBookFolder = parent
                            authoritativeFolders += parent.id
                            hierarchyNames.add(0, parent.name)
                            collectedImages.addAll(0, imagesByParent[parent.id].orEmpty())
                            collectedNfos.addAll(0, nfosByParent[parent.id].orEmpty())
                            cur = parent
                        } else {
                            break
                        }
                    }

                    // Collect remaining ancestors above effectiveBookFolder as Author/Series hints
                    var ancId = effectiveBookFolder?.parentFolderId
                    while (ancId != null && ancId != rootFolderId) {
                        val anc = foldersById[ancId] ?: break
                        ancestorHints.add(0, anc.name)
                        ancId = anc.parentFolderId
                    }
                } else {
                    // Playlist at library root or multiple playlists sharing one flat folder
                    val plStem = plNode.name.substringBeforeLast('.')
                    hierarchyNames += plStem
                    if (plFolder != null) {
                        ancestorHints += plFolder.name
                        collectedImages += filterSidecarsMatchingSubBook(
                            imagesByParent[plFolder.id].orEmpty(),
                            plStem,
                            orderedTracks
                        )
                        collectedNfos += filterSidecarsMatchingSubBook(
                            nfosByParent[plFolder.id].orEmpty(),
                            plStem,
                            orderedTracks
                        )
                    }
                }

                val plStemClean = plNode.name.substringBeforeLast('.')
                    .replace(Regex("""^\s*0+\s*[-._]+\s*"""), "")
                if (plStemClean.isNotBlank() && plStemClean !in hierarchyNames) {
                    hierarchyNames += plStemClean
                }

                val bookId = if (effectiveBookFolder != null && siblingPlaylistsCount == 1) {
                    buildFolderBookId(effectiveBookFolder.id)
                } else {
                    "m3u:${plNode.id}"
                }
                val displayFolder = effectiveBookFolder?.takeIf { siblingPlaylistsCount == 1 }?.name
                    ?: plStemClean.ifBlank { plNode.name }
                val relPath = effectiveBookFolder?.takeIf { siblingPlaylistsCount == 1 }?.relativePath
                    ?: plNode.relativePath

                results += ClusteredMultiFormatBook(
                    bookId = bookId,
                    primaryFolderId = effectiveBookFolder?.id,
                    displayFolderName = displayFolder,
                    relativeFolderPath = relPath,
                    folderHierarchyNames = hierarchyNames.distinct(),
                    ancestorHintNames = ancestorHints.distinct(),
                    audioFiles = orderedTracks,
                    imageFiles = rankCoverImages(collectedImages.distinctBy { it.id }),
                    nfoFiles = collectedNfos.distinctBy { it.id },
                    totalSizeBytes = orderedTracks.sumOf { it.sizeBytes },
                    dateAddedEpochMs = orderedTracks.maxOfOrNull { it.dateAddedEpochMs }
                        ?.takeIf { it > 0L } ?: plNode.dateAddedEpochMs,
                    m3uTrackHints = trackHints
                )
            }

            // Remove claimed tracks (and tracks in single-playlist authoritative folders) from heuristic pools
            for ((folderId, list) in audioByParent) {
                if (folderId in authoritativeFolders) {
                    list.clear()
                } else {
                    list.removeAll { it.id in claimedAudioIds }
                }
            }
            hasAudioMemo.clear()
        }

        // 1. Loose .mp3 / .m4a files sitting directly in the mounted library root remain standalone books
        val rootLooseAudios = audioByParent[rootFolderId].orEmpty()
            .sortedWith { a, b -> SidecarAndPathHeuristics.compareNaturalPaths(a.name, b.name) }
        for (audio in rootLooseAudios) {
            results += ClusteredMultiFormatBook(
                bookId = audio.id,
                primaryFolderId = null,
                displayFolderName = audio.name.substringBeforeLast('.'),
                relativeFolderPath = audio.relativePath,
                folderHierarchyNames = emptyList(),
                ancestorHintNames = emptyList(),
                audioFiles = listOf(audio),
                imageFiles = emptyList(),
                nfoFiles = emptyList(),
                totalSizeBytes = audio.sizeBytes,
                dateAddedEpochMs = audio.dateAddedEpochMs
            )
        }

        // Helper to flatten a validated single-book folder subtree (e.g. a book folder + its Disc 1 / Disc 2 children)
        fun flattenSubtreeAsBooks(
            bookRootFolder: DriveScannedNode,
            includedSubfolders: List<DriveScannedNode>,
            ancestorNames: List<String>,
            allowFlatMultiBookSplit: Boolean
        ): List<ClusteredMultiFormatBook> {
            val collectedAudios = mutableListOf<DriveScannedNode>()
            val collectedImages = mutableListOf<DriveScannedNode>()
            val collectedNfos = mutableListOf<DriveScannedNode>()
            val hierarchyNames = mutableListOf<String>()

            val queue = ArrayDeque<DriveScannedNode>()
            val seen = HashSet<String>()
            queue.add(bookRootFolder)

            // Only traverse subfolders that belong to this book (all descendants when flattening a disc tree,
            // or empty when separating direct loose files from independent child book folders)
            val allowedChildRoots = includedSubfolders.map { it.id }.toSet()

            while (queue.isNotEmpty()) {
                val current = queue.removeFirst()
                if (!seen.add(current.id)) continue
                if (!isPurePartOrDiscSubfolder(current.name) || current.id == bookRootFolder.id) {
                    val strippedDiscName = stripTrailingPartOrDiscLabel(current.name)
                    hierarchyNames += strippedDiscName
                }
                collectedAudios += audioByParent[current.id].orEmpty()
                collectedImages += imagesByParent[current.id].orEmpty()
                collectedNfos += nfosByParent[current.id].orEmpty()

                val sortedChildren = childFoldersByParent[current.id].orEmpty()
                    .filter { child ->
                        current.id != bookRootFolder.id || child.id in allowedChildRoots
                    }
                    .sortedWith { a, b -> SidecarAndPathHeuristics.compareNaturalPaths(a.name, b.name) }
                for (child in sortedChildren) {
                    queue.add(child)
                }
            }

            if (collectedAudios.isEmpty()) return emptyList()

            val sortedAudios = collectedAudios.sortedWith { a, b ->
                SidecarAndPathHeuristics.compareNaturalPaths(a.relativePath, b.relativePath)
            }

            // Check if a single flat directory actually has multiple distinct books mixed together
            val subGroups = if (allowFlatMultiBookSplit && includedSubfolders.isEmpty()) {
                splitFlatDirectoryAudiosIfMultiBook(sortedAudios)
            } else {
                listOf(null to sortedAudios)
            }

            if (subGroups.size <= 1) {
                val sortedImages = rankCoverImages(collectedImages)
                val totalBytes = sortedAudios.sumOf { it.sizeBytes }
                val latestAdded = sortedAudios.maxOfOrNull { it.dateAddedEpochMs }
                    ?.takeIf { it > 0L } ?: bookRootFolder.dateAddedEpochMs

                return listOf(
                    ClusteredMultiFormatBook(
                        bookId = buildFolderBookId(bookRootFolder.id),
                        primaryFolderId = bookRootFolder.id,
                        displayFolderName = bookRootFolder.name,
                        relativeFolderPath = bookRootFolder.relativePath,
                        folderHierarchyNames = hierarchyNames.distinct(),
                        ancestorHintNames = ancestorNames,
                        audioFiles = sortedAudios,
                        imageFiles = sortedImages,
                        nfoFiles = collectedNfos,
                        totalSizeBytes = totalBytes,
                        dateAddedEpochMs = latestAdded
                    )
                )
            }

            // Multiple distinct books detected inside the same flat folder (e.g. series dump)!
            val effectiveAncestors = (ancestorNames + hierarchyNames).distinct()
            return subGroups.map { (groupPrefixLabel, groupTracks) ->
                val displayLabel = groupPrefixLabel
                    ?: deriveDisplayLabelFromLeadingTrack(groupTracks.first().name, bookRootFolder.name)
                val matchedImages = rankCoverImages(
                    filterSidecarsMatchingSubBook(collectedImages, displayLabel, groupTracks)
                )
                val matchedNfos = filterSidecarsMatchingSubBook(collectedNfos, displayLabel, groupTracks)
                val totalBytes = groupTracks.sumOf { it.sizeBytes }
                val latestAdded = groupTracks.maxOfOrNull { it.dateAddedEpochMs }
                    ?.takeIf { it > 0L } ?: bookRootFolder.dateAddedEpochMs

                ClusteredMultiFormatBook(
                    bookId = "group:${groupTracks.first().id}",
                    primaryFolderId = bookRootFolder.id,
                    displayFolderName = displayLabel,
                    relativeFolderPath = "${bookRootFolder.relativePath}/$displayLabel",
                    folderHierarchyNames = listOf(displayLabel),
                    ancestorHintNames = effectiveAncestors,
                    audioFiles = groupTracks,
                    imageFiles = matchedImages,
                    nfoFiles = matchedNfos,
                    totalSizeBytes = totalBytes,
                    dateAddedEpochMs = latestAdded
                )
            }
        }

        // 2. Recursively walk subfolders below rootFolderId to detect exact book boundaries
        fun collectBooksFromFolder(
            folder: DriveScannedNode,
            ancestorNames: List<String>
        ): List<ClusteredMultiFormatBook> {
            val directAudios = audioByParent[folder.id].orEmpty()
            val activeChildren = childFoldersByParent[folder.id].orEmpty()
                .filter { hasOtherAudioInSubtree(it.id) }
                .sortedWith { a, b -> SidecarAndPathHeuristics.compareNaturalPaths(a.name, b.name) }

            // Case A: Leaf audio folder (no audio-bearing subfolders)
            if (activeChildren.isEmpty()) {
                return if (directAudios.isEmpty()) {
                    emptyList()
                } else {
                    flattenSubtreeAsBooks(
                        bookRootFolder = folder,
                        includedSubfolders = emptyList(),
                        ancestorNames = ancestorNames,
                        allowFlatMultiBookSplit = true
                    )
                }
            }

            // Case B: Folder has BOTH direct audio files AND audio-bearing child subfolders!
            // Merge children ONLY if the child subfolders are CD/Disc/Part subdivisions; otherwise keep
            // the child book folders independent (e.g. Ace Atkins series folder with Spenser 47/48/49 subfolders).
            if (directAudios.isNotEmpty()) {
                if (areSiblingDiscOrPartSubfolders(activeChildren)) {
                    return flattenSubtreeAsBooks(
                        bookRootFolder = folder,
                        includedSubfolders = activeChildren,
                        ancestorNames = ancestorNames,
                        allowFlatMultiBookSplit = false
                    )
                }
                val directBooks = flattenSubtreeAsBooks(
                    bookRootFolder = folder,
                    includedSubfolders = emptyList(),
                    ancestorNames = ancestorNames,
                    allowFlatMultiBookSplit = true
                )
                val childBooks = activeChildren.flatMap { child ->
                    collectBooksFromFolder(child, ancestorNames + folder.name)
                }
                return directBooks + childBooks
            }

            // Case C: Single audio-bearing child folder (e.g. Outer Wrapper / Inner Folder / *.mp3)
            if (activeChildren.size == 1) {
                val singleChild = activeChildren.first()
                val childBooks = collectBooksFromFolder(singleChild, ancestorNames + folder.name)
                if (childBooks.size == 1 && audioByParent[singleChild.id] != null) {
                    val onlyBook = childBooks.first()
                    // Absorb outer wrapper images, .nfo, and folder hierarchy into the single book!
                    val combinedImages = rankCoverImages(imagesByParent[folder.id].orEmpty() + onlyBook.imageFiles)
                    val combinedNfos = nfosByParent[folder.id].orEmpty() + onlyBook.nfoFiles
                    val combinedHierarchy = (listOf(folder.name) + onlyBook.folderHierarchyNames).distinct()
                    return listOf(
                        onlyBook.copy(
                            bookId = buildFolderBookId(folder.id),
                            primaryFolderId = folder.id,
                            displayFolderName = folder.name,
                            relativeFolderPath = folder.relativePath,
                            folderHierarchyNames = combinedHierarchy,
                            ancestorHintNames = ancestorNames,
                            imageFiles = combinedImages,
                            nfoFiles = combinedNfos
                        )
                    )
                }
                return childBooks
            }

            // Case D: Multiple audio-bearing child subfolders — merge ONLY if they are CD/Disc/Part subdivisions
            if (areSiblingDiscOrPartSubfolders(activeChildren)) {
                return flattenSubtreeAsBooks(
                    bookRootFolder = folder,
                    includedSubfolders = activeChildren,
                    ancestorNames = ancestorNames,
                    allowFlatMultiBookSplit = false
                )
            }

            // Otherwise this is a multi-book grouping folder (e.g. Author or Series); keep children separate
            return activeChildren.flatMap { child ->
                collectBooksFromFolder(child, ancestorNames + folder.name)
            }
        }

        val topSubfolders = childFoldersByParent[rootFolderId].orEmpty()
            .filter { hasOtherAudioInSubtree(it.id) }
            .sortedWith { a, b -> SidecarAndPathHeuristics.compareNaturalPaths(a.name, b.name) }

        for (sub in topSubfolders) {
            results += collectBooksFromFolder(sub, emptyList())
        }

        return LibraryClusterResult(
            standaloneM4bFiles = standaloneM4bs,
            m4bFolderContexts = m4bContexts,
            multiFormatBooks = results.filter { it.audioFiles.isNotEmpty() }
        )
    }

    fun buildFolderBookId(folderId: String): String = "folder:$folderId"

    /**
     * Returns true if sibling subfolders represent discs/parts of a single book — either pure
     * `"CD 1"` / `"Disc 2"` names OR prefixed names like `"The Laying On Of Hands - Disc 1"` /
     * `"The Laying on of Hands - Disc 2"` sharing the same title prefix.
     */
    internal fun areSiblingDiscOrPartSubfolders(children: List<DriveScannedNode>): Boolean {
        if (children.isEmpty()) return false
        if (children.all { isPurePartOrDiscSubfolder(it.name) }) return true

        val extractedPrefixes = children.map { child ->
            val cleaned = child.name.trim().trim('(', ')', '[', ']')
            if (isPurePartOrDiscSubfolder(cleaned)) {
                ""
            } else {
                TRAILING_PART_SUBFOLDER_REGEX.matchEntire(cleaned)?.groupValues?.getOrNull(1)
                    ?.let(::normalizeMatchTokens)
                    ?: return false
            }
        }
        val nonBlankPrefixes = extractedPrefixes.filter { it.isNotBlank() }.distinct()
        return nonBlankPrefixes.size <= 1
    }

    internal fun isPurePartOrDiscSubfolder(folderName: String): Boolean {
        val cleaned = folderName.trim().trim('(', ')', '[', ']')
        return PURE_PART_SUBFOLDER_REGEX.matches(cleaned)
    }

    private fun stripTrailingPartOrDiscLabel(folderName: String): String {
        val match = TRAILING_PART_SUBFOLDER_REGEX.matchEntire(folderName.trim())
        return match?.groupValues?.getOrNull(1)?.trim() ?: folderName
    }

    /**
     * Splits a single folder's direct audio list into separate book groups ONLY when clear,
     * distinct book prefixes exist (e.g. `Cheap Shot 01-28`, `Broken Trust - 01..87`, `SlowBurn01..05`),
     * while keeping normal leading-numbered chapter lists (`01 Intro.mp3`, `02 Chapter One.mp3`)
     * grouped together as a single book.
     */
    private fun splitFlatDirectoryAudiosIfMultiBook(
        sortedAudios: List<DriveScannedNode>
    ): List<Pair<String?, List<DriveScannedNode>>> {
        if (sortedAudios.size <= 1) return listOf(null to sortedAudios)

        data class PrefixBucket(
            var displayPrefix: String?,
            val files: MutableList<DriveScannedNode> = mutableListOf()
        )

        val buckets = LinkedHashMap<String, PrefixBucket>()
        for (node in sortedAudios) {
            val stem = node.name.substringBeforeLast('.').trim()
            val (key, displayPrefix) = extractFlatBookGroupKey(stem)
            val bucket = buckets.getOrPut(key) { PrefixBucket(displayPrefix) }
            if (bucket.displayPrefix == null && displayPrefix != null) {
                bucket.displayPrefix = displayPrefix
            }
            bucket.files += node
        }

        if (buckets.size <= 1) {
            return listOf(null to sortedAudios)
        }
        return buckets.values.map { it.displayPrefix to it.files.toList() }
    }

    private val LEADING_TRACK_REGEX = Regex("""^\s*\d{1,3}(?:[\s._)-]+)(.+)$""")

    private val TRAILING_TRACK_PATTERNS = listOf(
        // "... - Track 01 - Dramatic Audio" or "... - Chapter 02 ..."
        Regex("""^(.+?)[\s._-]+(?:track|ch|chapter|part|pt|disc|cd)[\s._-]*0*\d+\b.*$""", RegexOption.IGNORE_CASE),
        // "... (01 of 69)" or "... 01 of 75" or "... [01/12]"
        Regex("""^(.+?)[\s._-]*[\(\[]?\s*0*\d+\s*(?:of|/)\s*\d+\s*[\)\]]?\s*$""", RegexOption.IGNORE_CASE),
        // "... 01-28" (track-of-total with hyphen)
        Regex("""^(.+?)[\s._+]+\d{1,3}\s*-\s*\d{1,3}\s*$"""),
        // "... - 01" or "... 01" or "SlowBurn01" / "TheDropUnabridgedPart1"
        Regex("""^(.+?)(?:[\s._-]+(?:part|pt|cd|disc)?[\s._-]*\d{1,3}|(?:part|pt)\d{1,3}|(?<=[A-Za-z])\d{2,3})\s*$""", RegexOption.IGNORE_CASE)
    )

    private fun extractFlatBookGroupKey(stem: String): Pair<String, String?> {
        if (LEADING_TRACK_REGEX.matches(stem)) {
            return LEADING_NUMBERED_GROUP_KEY to null
        }
        for (regex in TRAILING_TRACK_PATTERNS) {
            val m = regex.matchEntire(stem)
            if (m != null) {
                val rawPrefix = m.groupValues[1].trim(' ', '-', '_', '.')
                val normKey = normalizeMatchTokens(rawPrefix)
                if (normKey.length >= 2) {
                    return normKey to SidecarAndPathHeuristics.cleanFolderOrStem(rawPrefix)
                }
            }
        }
        val cleaned = SidecarAndPathHeuristics.cleanFolderOrStem(stem)
        val fallbackKey = normalizeMatchTokens(cleaned).ifEmpty { stem.lowercase(Locale.ROOT) }
        return fallbackKey to cleaned
    }

    private fun deriveDisplayLabelFromLeadingTrack(firstFileName: String, fallbackFolderName: String): String {
        val stem = firstFileName.substringBeforeLast('.').trim()
        val afterNum = LEADING_TRACK_REGEX.matchEntire(stem)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        if (afterNum.isNotBlank() &&
            !Regex("""^(?:chapter|ch|track|part|pt|intro|introduction)\b""", RegexOption.IGNORE_CASE)
                .containsMatchIn(afterNum)
        ) {
            return SidecarAndPathHeuristics.cleanFolderOrStem(afterNum)
        }
        return SidecarAndPathHeuristics.cleanFolderOrStem(fallbackFolderName)
    }

    private fun filterSidecarsMatchingSubBook(
        sidecars: List<DriveScannedNode>,
        displayLabel: String,
        tracks: List<DriveScannedNode>
    ): List<DriveScannedNode> {
        if (sidecars.isEmpty()) return emptyList()
        val targetNorm = normalizeMatchTokens(displayLabel)
        val shortTitleNorm = displayLabel.substringAfterLast(" - ").let(::normalizeMatchTokens)
        val firstTrackNorm = normalizeMatchTokens(tracks.first().name.substringBeforeLast('.'))

        return sidecars.filter { sc ->
            val scStemNorm = normalizeMatchTokens(sc.name.substringBeforeLast('.'))
            if (scStemNorm.length < 3 || scStemNorm == "cover" || scStemNorm == "folder") {
                false
            } else {
                (targetNorm.length >= 4 && (scStemNorm.contains(targetNorm) || targetNorm.contains(scStemNorm))) ||
                    (shortTitleNorm.length >= 4 && scStemNorm.contains(shortTitleNorm)) ||
                    (firstTrackNorm.length >= 5 && firstTrackNorm.contains(scStemNorm))
            }
        }
    }

    private fun buildM4bFolderContexts(
        rootFolderId: String,
        standaloneM4bs: List<DriveScannedNode>,
        foldersById: Map<String, DriveScannedNode>,
        childFoldersByParent: Map<String, List<DriveScannedNode>>,
        m4bByParent: Map<String, List<DriveScannedNode>>,
        otherAudioByParent: Map<String, List<DriveScannedNode>>,
        imagesByParent: Map<String, List<DriveScannedNode>>,
        nfosByParent: Map<String, List<DriveScannedNode>>
    ): Map<String, M4bFolderContext> {
        if (standaloneM4bs.isEmpty()) return emptyMap()
        val out = HashMap<String, M4bFolderContext>()

        for (m4b in standaloneM4bs) {
            val parentId = m4b.parentFolderId
            if (parentId == rootFolderId) continue
            val parentFolder = foldersById[parentId] ?: continue

            // Only attach folder context if this subfolder holds this single M4B (not a shared multi-M4B dump)
            if ((m4bByParent[parentId]?.size ?: 0) != 1 || !otherAudioByParent[parentId].isNullOrEmpty()) {
                continue
            }

            val hierarchy = mutableListOf(parentFolder.name)
            val imgs = ArrayList<DriveScannedNode>(imagesByParent[parentId].orEmpty())
            val nfos = ArrayList<DriveScannedNode>(nfosByParent[parentId].orEmpty())

            // Climb one outer single-child wrapper folder if present (e.g. Chelsea Field / Inner / book.m4b)
            val grandId = parentFolder.parentFolderId
            if (grandId != rootFolderId) {
                val grandFolder = foldersById[grandId]
                if (grandFolder != null &&
                    m4bByParent[grandId].isNullOrEmpty() &&
                    otherAudioByParent[grandId].isNullOrEmpty() &&
                    (childFoldersByParent[grandId]?.size ?: 0) == 1
                ) {
                    hierarchy.add(0, grandFolder.name)
                    imgs.addAll(0, imagesByParent[grandId].orEmpty())
                    nfos.addAll(0, nfosByParent[grandId].orEmpty())
                }
            }

            out[m4b.id] = M4bFolderContext(
                folderHierarchyNames = hierarchy.distinct(),
                imageFiles = rankCoverImages(imgs),
                nfoFiles = nfos
            )
        }
        return out
    }

    private fun normalizeMatchTokens(raw: String): String =
        raw.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]"), "")

    private fun collectSubtreeOtherAudios(
        startFolderId: String,
        audioByParent: Map<String, List<DriveScannedNode>>,
        childFoldersByParent: Map<String, List<DriveScannedNode>>
    ): List<DriveScannedNode> {
        val out = mutableListOf<DriveScannedNode>()
        val queue = ArrayDeque<String>()
        val seen = HashSet<String>()
        queue.add(startFolderId)
        while (queue.isNotEmpty()) {
            val fid = queue.removeFirst()
            if (!seen.add(fid)) continue
            out += audioByParent[fid].orEmpty()
            for (c in childFoldersByParent[fid].orEmpty()) {
                queue.add(c.id)
            }
        }
        return out
    }

    private fun resolveM3uTrackNode(
        refPath: String,
        playlistFolderRelPrefix: String,
        allByNormRelPath: Map<String, DriveScannedNode>,
        subtreeAudios: List<DriveScannedNode>
    ): DriveScannedNode? {
        val combinedRel = if (playlistFolderRelPrefix.isEmpty()) {
            refPath
        } else {
            "$playlistFolderRelPrefix/$refPath"
        }.lowercase(Locale.ROOT)

        allByNormRelPath[combinedRel]?.let { return it }
        allByNormRelPath[refPath.lowercase(Locale.ROOT)]?.let { return it }

        // Fallback for playlists exported with absolute local paths (match trailing path / filename in subtree)
        val refLower = refPath.lowercase(Locale.ROOT)
        val refLeaf = refLower.substringAfterLast('/')
        return subtreeAudios.firstOrNull { node ->
            val nodeRel = node.relativePath.replace('\\', '/').lowercase(Locale.ROOT)
            nodeRel.endsWith("/$refLower") || node.name.lowercase(Locale.ROOT) == refLeaf
        }
    }

    private fun rankCoverImages(images: List<DriveScannedNode>): List<DriveScannedNode> {
        if (images.size <= 1) return images
        return images.sortedWith(
            compareByDescending<DriveScannedNode> { img ->
                val stem = img.name.substringBeforeLast('.').lowercase(Locale.ROOT)
                val priorityName = stem == "cover" || stem == "folder" || stem == "front" ||
                    stem.contains("cover")
                val sizeTier = if (img.sizeBytes >= 18_000L) 2 else 1
                (if (priorityName) 10 else 0) + sizeTier
            }.thenByDescending { it.sizeBytes }
        )
    }
}
