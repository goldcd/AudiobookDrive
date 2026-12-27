package com.goldcd.audiobookdrive.multiformat

import java.util.Locale

enum class ScannedNodeKind {
    FOLDER,
    AUDIO_M4B,
    AUDIO_OTHER,
    IMAGE,
    NFO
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
    val dateAddedEpochMs: Long
)

data class LibraryClusterResult(
    val standaloneM4bFiles: List<DriveScannedNode>,
    val multiFormatBooks: List<ClusteredMultiFormatBook>
)

/**
 * Pure, stateless clustering engine that separates standard `.m4b` files from folder/file-based
 * `.mp3` and `.m4a` audiobooks without ever merging distinct sibling books under an Author/Series folder.
 */
object BookFolderClusterer {

    private val AUDIO_OTHER_EXTENSIONS = setOf("mp3", "m4a")
    private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp")

    // Matches disc/part subdivision folders such as "CD 1", "CD02", "Disc 1", "Part 2", "Vol 1", "01"
    private val PART_SUBFOLDER_REGEX = Regex(
        """^(?:(?:cd|disc|disk|part|pt|vol|volume|book\s*\d+\s*part|tape|side|ch|chapter)[\s._-]*0*\d+|0*\d{1,3})$""",
        RegexOption.IGNORE_CASE
    )

    fun classifyFileName(fileName: String): ScannedNodeKind? {
        val dot = fileName.lastIndexOf('.')
        if (dot <= 0 || dot == fileName.lastIndex) return null
        val ext = fileName.substring(dot + 1).lowercase(Locale.ROOT)
        return when {
            ext == "m4b" -> ScannedNodeKind.AUDIO_M4B
            ext in AUDIO_OTHER_EXTENSIONS -> ScannedNodeKind.AUDIO_OTHER
            ext in IMAGE_EXTENSIONS -> ScannedNodeKind.IMAGE
            ext == "nfo" -> ScannedNodeKind.NFO
            else -> null
        }
    }

    fun cluster(rootFolderId: String, nodes: List<DriveScannedNode>): LibraryClusterResult {
        val standaloneM4bs = nodes.filter { it.kind == ScannedNodeKind.AUDIO_M4B }
        val otherAudios = nodes.filter { it.kind == ScannedNodeKind.AUDIO_OTHER }
        if (otherAudios.isEmpty()) {
            return LibraryClusterResult(
                standaloneM4bFiles = standaloneM4bs,
                multiFormatBooks = emptyList()
            )
        }

        val foldersById = HashMap<String, DriveScannedNode>()
        val childFoldersByParent = HashMap<String, MutableList<DriveScannedNode>>()
        val audioByParent = HashMap<String, MutableList<DriveScannedNode>>()
        val imagesByParent = HashMap<String, MutableList<DriveScannedNode>>()
        val nfosByParent = HashMap<String, MutableList<DriveScannedNode>>()

        for (node in nodes) {
            when (node.kind) {
                ScannedNodeKind.FOLDER -> {
                    foldersById[node.id] = node
                    childFoldersByParent.getOrPut(node.parentFolderId) { mutableListOf() }.add(node)
                }
                ScannedNodeKind.AUDIO_OTHER -> {
                    audioByParent.getOrPut(node.parentFolderId) { mutableListOf() }.add(node)
                }
                ScannedNodeKind.IMAGE -> {
                    imagesByParent.getOrPut(node.parentFolderId) { mutableListOf() }.add(node)
                }
                ScannedNodeKind.NFO -> {
                    nfosByParent.getOrPut(node.parentFolderId) { mutableListOf() }.add(node)
                }
                ScannedNodeKind.AUDIO_M4B -> Unit
            }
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

        // Helper to flatten an entire folder subtree into a single ClusteredMultiFormatBook
        fun flattenSubtreeAsSingleBook(
            bookRootFolder: DriveScannedNode,
            ancestorNames: List<String>
        ): ClusteredMultiFormatBook {
            val collectedAudios = mutableListOf<DriveScannedNode>()
            val collectedImages = mutableListOf<DriveScannedNode>()
            val collectedNfos = mutableListOf<DriveScannedNode>()
            val hierarchyNames = mutableListOf<String>()

            val queue = ArrayDeque<DriveScannedNode>()
            val seen = HashSet<String>()
            queue.add(bookRootFolder)

            while (queue.isNotEmpty()) {
                val current = queue.removeFirst()
                if (!seen.add(current.id)) continue
                if (!isPartOrDiscSubfolder(current.name) || current.id == bookRootFolder.id) {
                    hierarchyNames += current.name
                }
                collectedAudios += audioByParent[current.id].orEmpty()
                collectedImages += imagesByParent[current.id].orEmpty()
                collectedNfos += nfosByParent[current.id].orEmpty()

                val sortedChildren = childFoldersByParent[current.id].orEmpty()
                    .sortedWith { a, b -> SidecarAndPathHeuristics.compareNaturalPaths(a.name, b.name) }
                for (child in sortedChildren) {
                    queue.add(child)
                }
            }

            val sortedAudios = collectedAudios.sortedWith { a, b ->
                SidecarAndPathHeuristics.compareNaturalPaths(a.relativePath, b.relativePath)
            }
            val sortedImages = rankCoverImages(collectedImages)
            val totalBytes = sortedAudios.sumOf { it.sizeBytes }
            val latestAdded = sortedAudios.maxOfOrNull { it.dateAddedEpochMs }
                ?.takeIf { it > 0L } ?: bookRootFolder.dateAddedEpochMs

            return ClusteredMultiFormatBook(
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

            // Case A: Leaf audio folder, or folder directly containing audio plus nested bonus/part folders
            if (activeChildren.isEmpty() || directAudios.isNotEmpty()) {
                return if (directAudios.isEmpty() && activeChildren.isEmpty()) {
                    emptyList()
                } else {
                    listOf(flattenSubtreeAsSingleBook(folder, ancestorNames))
                }
            }

            // Case B: Single audio-bearing child folder (e.g. Outer Wrapper / Inner Folder / *.mp3)
            if (activeChildren.size == 1) {
                val childBooks = collectBooksFromFolder(activeChildren.first(), ancestorNames + folder.name)
                if (childBooks.size == 1) {
                    // Absorb this single-book wrapper folder so outer cover.jpg / .nfo / folder name are included!
                    return listOf(flattenSubtreeAsSingleBook(folder, ancestorNames))
                }
                return childBooks
            }

            // Case C: Multiple audio-bearing child subfolders — merge ONLY if they are CD/Disc/Part subdivisions
            if (activeChildren.all { isPartOrDiscSubfolder(it.name) }) {
                return listOf(flattenSubtreeAsSingleBook(folder, ancestorNames))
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
            multiFormatBooks = results.filter { it.audioFiles.isNotEmpty() }
        )
    }

    fun buildFolderBookId(folderId: String): String = "folder:$folderId"

    internal fun isPartOrDiscSubfolder(folderName: String): Boolean {
        val cleaned = folderName.trim().trim('(', ')', '[', ']')
        return PART_SUBFOLDER_REGEX.matches(cleaned)
    }

    private fun rankCoverImages(images: List<DriveScannedNode>): List<DriveScannedNode> {
        if (images.size <= 1) return images
        return images.sortedWith(
            compareByDescending<DriveScannedNode> { img ->
                val stem = img.name.substringBeforeLast('.').lowercase(Locale.ROOT)
                val priorityName = stem == "cover" || stem == "folder" || stem == "front" ||
                    stem.contains("cover")
                // Prefer reasonably sized cover images; avoid tiny <15KB thumbnails when a bigger cover exists
                val sizeTier = if (img.sizeBytes >= 18_000L) 2 else 1
                (if (priorityName) 10 else 0) + sizeTier
            }.thenByDescending { it.sizeBytes }
        )
    }
}
