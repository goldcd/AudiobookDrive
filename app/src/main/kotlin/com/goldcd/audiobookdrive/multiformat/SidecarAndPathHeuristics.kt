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
    val author: String
)

/**
 * Fault-isolated best-effort text heuristics for:
 * - Natural alphanumeric ordering of multi-part paths & track numbers
 * - Tolerant `.nfo` sidecar extraction (ignoring unrecognized structures cleanly)
 * - Cleaning folder & filename tokens into readable Title / Author / Chapter labels
 */
object SidecarAndPathHeuristics {

    private val BRACKET_NOISE_REGEX = Regex(
        """[\(\[](?:audiobook|audio\s*book|unabridged|abridged|mp3|m4a|m4b|aac|flac|cbr|vbr|none|retail|\d{2,3}\s*kbps|(?:19|20)\d{2})[\)\]]""",
        RegexOption.IGNORE_CASE
    )
    private val TRAILING_PARENS_HANDLE_REGEX = Regex("""\s*\([A-Za-z0-9._-]{3,20}\)\s*$""")
    private val TRACK_PART_SUFFIX_REGEX = Regex(
        """[\s._-]*(?:\(\s*\d+\s*(?:of|/)\s*\d+\s*\)|\[\s*\d+\s*(?:of|/)\s*\d+\s*\]|(?:part|pt|cd|disc|track|ch|chapter)[\s._-]*0*\d+|(?<=[A-Za-z])\d{2,3})$""",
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
     * `Part 2` precedes `Part 10` and `CD 2/01.mp3` precedes `CD 10/01.mp3`.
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

        // Detect UTF-8 vs legacy CP1252/ISO-8859-1 safely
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
     * Infers best-effort Title & Author from folder hierarchy names, ancestor folders, and filenames.
     */
    fun inferFromFolderAndFileNames(
        folderHierarchyNames: List<String>,
        ancestorHintNames: List<String>,
        fileNames: List<String>
    ): InferredPathMetadata = runCatching {
        // Check inner-to-outer book folder names first for "Author - Title" pattern
        for (folderName in folderHierarchyNames.asReversed() + folderHierarchyNames) {
            val cleaned = cleanFolderOrStem(folderName)
            val split = splitAuthorAndTitle(cleaned)
            if (split != null) {
                return InferredPathMetadata(title = split.second, author = split.first)
            }
        }

        // If folder name is just the Book Title, check if an ancestor folder provides the Author
        val bestFolderTitle = folderHierarchyNames.lastOrNull()?.let(::cleanFolderOrStem)
            ?.takeIf { it.isNotBlank() }
        val ancestorAuthor = ancestorHintNames.lastOrNull()?.let(::cleanFolderOrStem)
            ?.let(::normalizePersonName)
            ?.takeIf { it.isNotBlank() }

        if (bestFolderTitle != null) {
            return InferredPathMetadata(
                title = bestFolderTitle,
                author = ancestorAuthor ?: "Unknown Author"
            )
        }

        // Fall back to first filename stem
        val firstStem = fileNames.firstOrNull()?.substringBeforeLast('.')?.let(::cleanTrackStemForBookTitle)
            .orEmpty()
        val splitStem = splitAuthorAndTitle(firstStem)
        if (splitStem != null) {
            return InferredPathMetadata(title = splitStem.second, author = splitStem.first)
        }

        InferredPathMetadata(
            title = firstStem.ifBlank { "Untitled Audiobook" },
            author = ancestorAuthor ?: "Unknown Author"
        )
    }.getOrDefault(InferredPathMetadata("Untitled Audiobook", "Unknown Author"))

    fun cleanFolderOrStem(raw: String): String {
        var s = raw.trim()
        s = BRACKET_NOISE_REGEX.replace(s, " ")
        s = TRAILING_PARENS_HANDLE_REGEX.replace(s, "")
        s = BRACKET_NOISE_REGEX.replace(s, " ")
        s = s.replace('_', ' ')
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

    private fun splitAuthorAndTitle(cleaned: String): Pair<String, String>? {
        val dashIdx = cleaned.indexOf(" - ")
        if (dashIdx <= 1 || dashIdx >= cleaned.length - 3) return null
        val left = normalizePersonName(cleaned.substring(0, dashIdx).trim())
        val right = cleanDisplayValue(cleaned.substring(dashIdx + 3).trim())
        if (left.isBlank() || right.isBlank()) return null
        return left to right
    }

    /**
     * Converts `"Connelly, Michael"` -> `"Michael Connelly"` while leaving multi-author strings intact.
     */
    fun normalizePersonName(raw: String): String {
        val trimmed = cleanDisplayValue(raw)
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
            // If tag is e.g. "Chapter 4: The Verdict", keep it; if it's just "TheReversal01", tidy it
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
        // Match explicit "(01 of 69)" or "Part01"
        Regex("""\(\s*0*(\d+)\s*of\s*\d+\s*\)""", RegexOption.IGNORE_CASE).find(stem)?.let {
            return "Chapter ${it.groupValues[1]}"
        }
        Regex("""(?:part|pt|cd|disc)[\s._-]*0*(\d+)""", RegexOption.IGNORE_CASE).find(stem)?.let {
            return "Part ${it.groupValues[1]}"
        }
        if (totalTracks == 1) return "Part 1"
        return "Chapter $chapterNum"
    }
}
