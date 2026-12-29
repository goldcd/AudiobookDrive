package com.goldcd.audiobookdrive.multiformat

import java.nio.charset.StandardCharsets
import java.util.Locale

data class ParsedNfoMetadata(
    val title: String? = null,
    val author: String? = null,
    val narrator: String? = null,
    val description: String? = null
)

data class InferredPathMetadata(
    val title: String,
    val author: String,
    val narrator: String? = null
)

/**
 * Fault-isolated best-effort text heuristics for:
 * - Natural alphanumeric ordering of multi-part paths & track numbers
 * - Tolerant `.nfo` sidecar extraction (ignoring unrecognized structures cleanly)
 * - Cleaning folder, dot-scene (`Author.-.Title.2020.Narrator.M4A.64k.-Group`), and underscore-scene
 *   names into readable Title / Author / Narrator / Chapter labels
 */
object SidecarAndPathHeuristics {

    private val CURLY_NARRATOR_REGEX = Regex("""\{([^}]{3,60})\}""")

    private val BRACKET_NOISE_REGEX = Regex(
        """[\(\[](?:audiobook|audio\s*book|unabridged|abridged|mp3|m4a|m4b|aac|flac|cbr|vbr|none|retail|[a-z]{2,4}\s+\d{2,3}k?|\d{2,3}\s*k(?:bps)?|(?:19|20)\d{2})[\)\]]""",
        RegexOption.IGNORE_CASE
    )
    private val SCENE_TAIL_NOISE_REGEX = Regex(
        """(?:[-.\s_]+(?:audiobook|web|por|eng|se|de|fr|es|mp3|m4a|m4b|\d{2,3}k(?:bps)?|(?:19|20)\d{2}|53life|bioma|cravings[\s_]*int)(?:\b|$))+.*$""",
        RegexOption.IGNORE_CASE
    )
    private val TRAILING_PARENS_HANDLE_REGEX = Regex("""\s*\([A-Za-z0-9._-]{3,20}\)\s*$""")
    private val TRACK_PART_SUFFIX_REGEX = Regex(
        """[\s._-]*(?:\(\s*\d+\s*(?:of|/)\s*\d+\s*\)|\[\s*\d+\s*(?:of|/)\s*\d+\s*\]|\b\d+\s+of\s+\d+|\b\d{1,3}-\d{1,3}|(?:part|pt|cd|disc|track|ch|chapter)[\s._-]*0*\d+(?:\b.*)?|(?<=[A-Za-z])\d{2,3})$""",
        RegexOption.IGNORE_CASE
    )
    private val LEADING_TRACK_NUM_REGEX = Regex("""^\s*(?:\d{1,3}[\s._-]+)+""")
    private val CAMEL_CASE_BOUNDARY_REGEX = Regex("""(?<=[a-z])(?=[A-Z])""")
    private val URL_REGEX = Regex("""https?://\S+""", RegexOption.IGNORE_CASE)
    private val BOX_DRAWING_REGEX = Regex("""[\u2500-\u259F]+""")
    private val NFO_KV_REGEX = Regex("""^\s*([A-Za-z][A-Za-z0-9 /_-]{1,24}?)\s*[.:]{1,30}\s*(.+?)\s*$""")
    private val DIVIDER_LINE_REGEX = Regex("""^\s*[*=~_-]{5,}\s*$""")

    /**
     * Compares two relative paths segment-by-segment using natural alphanumeric ordering so
     * `Part 2` precedes `Part 10` and `Disc 2/01.mp3` precedes `Disc 10/01.mp3`.
     */
    fun compareNaturalPaths(pathA: String, pathB: String): Int {
        val segsA = pathA.split('/', '\\')
        val segsB = pathB.split('/', '\\')
        val limit = minOf(segsA.size, segsB.size)
        for (i in 0 until limit) {
            val cmp = compareNaturalStrings(segsA[i], segsB[i])
            if (cmp != 0) return cmp
        }
        return segsA.size.compareTo(segsB.size)
    }

    fun compareNaturalStrings(a: String, b: String): Int {
        var ia = 0
        var ib = 0
        while (ia < a.length && ib < b.length) {
            val ca = a[ia]
            val cb = b[ib]
            if (ca.isDigit() && cb.isDigit()) {
                var startA = ia
                while (ia < a.length && a[ia].isDigit()) ia++
                var startB = ib
                while (ib < b.length && b[ib].isDigit()) ib++

                val rawRunA = a.substring(startA, ia)
                val rawRunB = b.substring(startB, ib)
                val trimmedA = rawRunA.trimStart('0').ifEmpty { "0" }
                val trimmedB = rawRunB.trimStart('0').ifEmpty { "0" }

                if (trimmedA.length != trimmedB.length) {
                    return trimmedA.length.compareTo(trimmedB.length)
                }
                val numCmp = trimmedA.compareTo(trimmedB)
                if (numCmp != 0) return numCmp
                val lenCmp = rawRunA.length.compareTo(rawRunB.length)
                if (lenCmp != 0) return lenCmp
            } else {
                val upA = ca.lowercaseChar()
                val upB = cb.lowercaseChar()
                if (upA != upB) return upA.compareTo(upB)
                ia++
                ib++
            }
        }
        return (a.length - ia).compareTo(b.length - ib)
    }

    /**
     * Best-effort parser for `.nfo` sidecar files. Completely fault-isolated: returns empty
     * fields if the file uses an unrecognized layout.
     */
    fun parseNfoBestEffort(rawBytes: ByteArray): ParsedNfoMetadata = runCatching {
        if (rawBytes.isEmpty()) return ParsedNfoMetadata()
        val capped = if (rawBytes.size > 64 * 1024) rawBytes.copyOf(64 * 1024) else rawBytes

        val text = run {
            val utf8 = String(capped, StandardCharsets.UTF_8)
            if (utf8.count { it == '\uFFFD' } > 6) {
                String(capped, StandardCharsets.ISO_8859_1)
            } else {
                utf8
            }
        }

        var title: String? = null
        var author: String? = null
        var narrator: String? = null
        val descLines = mutableListOf<String>()
        var inDescriptionSection = false
        var sawDescriptionHeader = false

        val lines = text.lines()
        for (rawLine in lines) {
            val strippedBox = BOX_DRAWING_REGEX.replace(rawLine, "").trim()
            if (DIVIDER_LINE_REGEX.matches(strippedBox)) {
                if (inDescriptionSection && descLines.isNotEmpty()) {
                    inDescriptionSection = false
                }
                continue
            }

            val lower = strippedBox.lowercase(Locale.ROOT)
            if (lower == "description" || lower == "summary" || lower == "synopsis" || lower == "plot") {
                sawDescriptionHeader = true
                inDescriptionSection = true
                continue
            }

            if (inDescriptionSection) {
                if (URL_REGEX.containsMatchIn(strippedBox)) continue
                if (lower.startsWith("ripped by") || lower.startsWith("uploaded by") || lower.startsWith("credit")) {
                    inDescriptionSection = false
                    continue
                }
                descLines += strippedBox
                continue
            }

            val kv = NFO_KV_REGEX.matchEntire(strippedBox) ?: continue
            val key = kv.groupValues[1].trim().lowercase(Locale.ROOT)
            val value = kv.groupValues[2].trim()
            if (value.isBlank() || value.equals("unknown", ignoreCase = true) ||
                value.equals("none", ignoreCase = true) || URL_REGEX.containsMatchIn(value)
            ) {
                continue
            }

            when (key) {
                "title", "book title", "book", "album" -> if (title == null) title = cleanDisplayValue(value)
                "author", "authors", "writer", "written by" -> if (author == null) author = normalizePersonName(value)
                "narrator", "narrated by", "read by", "reader", "voice" ->
                    if (narrator == null) narrator = normalizePersonName(value)
            }
        }

        val cleanedDesc = if (sawDescriptionHeader && descLines.isNotEmpty()) {
            descLines.joinToString("\n")
                .replace(Regex("""\n{3,}"""), "\n\n")
                .trim()
                .takeIf { it.length >= 20 }
        } else {
            null
        }

        ParsedNfoMetadata(
            title = title?.takeIf { it.isNotBlank() },
            author = author?.takeIf { it.isNotBlank() },
            narrator = narrator?.takeIf { it.isNotBlank() },
            description = cleanedDesc
        )
    }.getOrDefault(ParsedNfoMetadata())

    /**
     * Infers best-effort Title, Author, and optional Narrator (e.g. `{Scott_Brick}`) from folder
     * hierarchy names, ancestor folders, and filenames.
     */
    fun inferFromFolderAndFileNames(
        folderHierarchyNames: List<String>,
        ancestorHintNames: List<String>,
        fileNames: List<String>
    ): InferredPathMetadata = runCatching {
        val curlyNarrator = (fileNames + folderHierarchyNames)
            .firstNotNullOfOrNull { name ->
                CURLY_NARRATOR_REGEX.find(name)?.groupValues?.getOrNull(1)
                    ?.replace('_', ' ')
                    ?.let(::cleanDisplayValue)
                    ?.takeIf { it.isNotBlank() }
            }

        val ancestorAuthor = ancestorHintNames.lastOrNull()?.let(::cleanFolderOrStem)
            ?.let { splitAuthorAndTitle(it)?.first ?: normalizePersonName(it) }
            ?.takeIf { it.isNotBlank() }

        // Check inner-to-outer book folder names first for "Author - Title" pattern
        for (folderName in folderHierarchyNames.asReversed() + folderHierarchyNames) {
            val cleaned = cleanFolderOrStem(folderName)
            val split = splitAuthorAndTitle(cleaned)
            if (split != null) {
                return InferredPathMetadata(
                    title = split.second,
                    author = split.first,
                    narrator = curlyNarrator
                )
            }
        }

        val bestFolderTitle = folderHierarchyNames.lastOrNull()?.let(::cleanFolderOrStem)
            ?.takeIf { it.isNotBlank() }

        if (bestFolderTitle != null) {
            return InferredPathMetadata(
                title = bestFolderTitle,
                author = ancestorAuthor ?: "Unknown Author",
                narrator = curlyNarrator
            )
        }

        val firstStem = fileNames.firstOrNull()?.substringBeforeLast('.')?.let(::cleanTrackStemForBookTitle)
            .orEmpty()
        val splitStem = splitAuthorAndTitle(firstStem)
        if (splitStem != null) {
            return InferredPathMetadata(
                title = splitStem.second,
                author = splitStem.first,
                narrator = curlyNarrator
            )
        }

        InferredPathMetadata(
            title = firstStem.ifBlank { "Untitled Audiobook" },
            author = ancestorAuthor ?: "Unknown Author",
            narrator = curlyNarrator
        )
    }.getOrDefault(InferredPathMetadata("Untitled Audiobook", "Unknown Author"))

    fun cleanFolderOrStem(raw: String): String {
        var s = raw.trim()
        val isDotSeparatedScene = !s.contains(' ') && s.count { it == '.' } >= 3
        // Strip {Narrator} blocks and URL-encoded __40_ / __41_ parentheses artifacts
        s = CURLY_NARRATOR_REGEX.replace(s, " ")
        s = s.replace("__40_", " (").replace("__41__", ") ").replace("_41_", ") ")
        // Normalize underscore-delimited "Author_-_Title" and dot-delimited "Author.-.Title"
        s = s.replace("_-_", " - ").replace(".-.", " - ")
        if (isDotSeparatedScene) {
            s = s.replace('.', ' ')
        }
        s = s.replace('_', ' ')
        s = BRACKET_NOISE_REGEX.replace(s, " ")
        s = SCENE_TAIL_NOISE_REGEX.replace(s, "")
        s = TRAILING_PARENS_HANDLE_REGEX.replace(s, "")
        s = BRACKET_NOISE_REGEX.replace(s, " ")
        // Handle "The Seeker By S. G. MacLean" -> "S. G. MacLean - The Seeker"
        Regex("""^(.+?)\s+by\s+([A-Z][A-Za-z.\s]{2,40}?)(?:\s+audiobook)?$""", RegexOption.IGNORE_CASE)
            .matchEntire(s.trim())
            ?.let { m ->
                s = "${m.groupValues[2].trim()} - ${m.groupValues[1].trim()}"
            }
        s = s.replace(Regex("""\s{2,}"""), " ").trim(' ', '-', '.')
        return s
    }

    private fun cleanTrackStemForBookTitle(rawStem: String): String {
        var s = cleanFolderOrStem(rawStem)
        s = TRACK_PART_SUFFIX_REGEX.replace(s, "").trim(' ', '-', '_')
        s = LEADING_TRACK_NUM_REGEX.replace(s, "").trim(' ', '-', '_')
        if (!s.contains(' ') && s.length > 8) {
            s = CAMEL_CASE_BOUNDARY_REGEX.replace(s, " ")
        }
        s = s.replace(Regex("""\bUnabridged\b""", RegexOption.IGNORE_CASE), "").trim(' ', '-', '_')
        return s.replace(Regex("""\s{2,}"""), " ").trim()
    }

    /**
     * Splits `"Author - Title"` or `"Author - Series 01 - Title"` cleanly into `(Author, Title)`.
     */
    private fun splitAuthorAndTitle(cleaned: String): Pair<String, String>? {
        val segments = cleaned.split(" - ").map { it.trim() }.filter { it.isNotBlank() }
        if (segments.size < 2) return null
        val author = normalizePersonName(segments.first())
        // For "Author - Series 04 - Book Title", keep "Series 04 - Book Title" (or clean title)
        val rawTitle = segments.drop(1).joinToString(" - ")
        val cleanedTitle = cleanDisplayValue(
            rawTitle.replace(Regex("""\s+(?:19|20)\d{2}\b.*$"""), "")
        ).ifBlank { cleanDisplayValue(rawTitle) }
        if (author.isBlank() || cleanedTitle.isBlank()) return null
        return author to cleanedTitle
    }

    /**
     * Converts `"Connelly, Michael"` -> `"Michael Connelly"` while leaving multi-author strings intact.
     */
    fun normalizePersonName(raw: String): String {
        val trimmed = cleanDisplayValue(raw.replace(" - translator", " (translator)"))
        val parts = trimmed.split(',')
        if (parts.size == 2) {
            val last = parts[0].trim()
            val first = parts[1].trim()
            val lastWords = last.split(' ').filter { it.isNotBlank() }
            val firstWords = first.split(' ').filter { it.isNotBlank() }
            if (lastWords.size in 1..2 && firstWords.size in 1..3 &&
                !first.contains("translator", ignoreCase = true) &&
                !first.contains("editor", ignoreCase = true)
            ) {
                return "$first $last"
            }
        }
        return trimmed
    }

    fun cleanDisplayValue(raw: String): String {
        return raw.replace(Regex("""\s{2,}"""), " ").trim()
    }

    /**
     * Builds a clean per-file chapter label from an ID3 track title or filename.
     */
    fun buildFileChapterTitle(
        indexZeroBased: Int,
        totalTracks: Int,
        rawTrackTagTitle: String?,
        fileName: String,
        bookTitle: String
    ): String {
        val chapterNum = indexZeroBased + 1
        val candidateTag = rawTrackTagTitle?.trim()
            ?.takeIf { it.isNotBlank() && !it.equals("null", ignoreCase = true) }

        if (candidateTag != null) {
            val compactBook = bookTitle.replace(" ", "").lowercase(Locale.ROOT)
            val compactTag = candidateTag.replace(" ", "").lowercase(Locale.ROOT)
            if (compactBook.isNotEmpty() && compactTag == "$compactBook${chapterNum.toString().padStart(2, '0')}") {
                return "Part $chapterNum"
            }
            if (!candidateTag.equals(bookTitle, ignoreCase = true)) {
                return candidateTag
            }
        }

        val stem = fileName.substringBeforeLast('.').trim()
        Regex("""^\s*\d{1,3}[\s._-]+(.+)$""").matchEntire(stem)?.groupValues?.getOrNull(1)?.trim()
            ?.takeIf { it.isNotBlank() && !it.equals(bookTitle, ignoreCase = true) }
            ?.let { return it }
        Regex("""\(\s*0*(\d+)\s*of\s*\d+\s*\)""", RegexOption.IGNORE_CASE).find(stem)?.let {
            return "Chapter ${it.groupValues[1]}"
        }
        Regex("""(?:part|pt|cd|disc|track)[\s._-]*0*(\d+)""", RegexOption.IGNORE_CASE).find(stem)?.let {
            return "Part ${it.groupValues[1]}"
        }
        if (totalTracks == 1) return "Part 1"
        return "Chapter $chapterNum"
    }
}
