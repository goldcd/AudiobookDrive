package com.goldcd.audiobookdrive.multiformat

import java.nio.charset.StandardCharsets
import java.util.Locale

data class M3uTrackReference(
    val rawPath: String,
    val normalizedPath: String,
    val durationMs: Long? = null,
    val title: String? = null
)

data class ParsedM3uPlaylist(
    val playlistFileId: String,
    val entries: List<M3uTrackReference>
)

data class M3uTrackHint(
    val durationMs: Long? = null,
    val title: String? = null
)

/**
 * Fault-isolated `.m3u` / `.m3u8` playlist parser supporting both standard file-list M3Us and
 * Extended M3U (`#EXTM3U` / `#EXTINF:<seconds>,<title>`).
 */
object M3uPlaylistParser {

    private const val MAX_PLAYLIST_BYTES = 256 * 1024
    private val EXTINF_REGEX = Regex("""^#EXTINF:\s*(-?\d+(?:\.\d+)?)\s*(?:,\s*(.*))?$""", RegexOption.IGNORE_CASE)

    fun parse(
        playlistFileId: String,
        rawBytes: ByteArray,
        isM3u8Extension: Boolean = false
    ): ParsedM3uPlaylist = runCatching {
        if (rawBytes.isEmpty()) return ParsedM3uPlaylist(playlistFileId, emptyList())
        val slice = if (rawBytes.size > MAX_PLAYLIST_BYTES) {
            rawBytes.copyOf(MAX_PLAYLIST_BYTES)
        } else {
            rawBytes
        }

        val text = decodePlaylistText(slice, isM3u8Extension)
        val entries = mutableListOf<M3uTrackReference>()

        var pendingDurationMs: Long? = null
        var pendingTitle: String? = null

        for (rawLine in text.lines()) {
            val line = rawLine.trim().removePrefix("\uFEFF")
            if (line.isEmpty()) continue

            if (line.startsWith("#")) {
                val extMatch = EXTINF_REGEX.matchEntire(line)
                if (extMatch != null) {
                    val secs = extMatch.groupValues[1].toDoubleOrNull()
                    pendingDurationMs = if (secs != null && secs > 0.0) {
                        (secs * 1_000.0).toLong()
                    } else {
                        null
                    }
                    pendingTitle = extMatch.groupValues.getOrNull(2)?.trim()?.takeIf { it.isNotBlank() }
                }
                continue
            }

            // Skip remote web stream URLs; only local/Drive file references belong to an audiobook
            val lower = line.lowercase(Locale.ROOT)
            if (lower.startsWith("http://") || lower.startsWith("https://")) {
                pendingDurationMs = null
                pendingTitle = null
                continue
            }

            val normalized = normalizeReferencePath(line)
            if (normalized.isNotEmpty()) {
                entries += M3uTrackReference(
                    rawPath = line,
                    normalizedPath = normalized,
                    durationMs = pendingDurationMs,
                    title = pendingTitle
                )
            }
            pendingDurationMs = null
            pendingTitle = null
        }

        ParsedM3uPlaylist(playlistFileId = playlistFileId, entries = entries)
    }.getOrDefault(ParsedM3uPlaylist(playlistFileId, emptyList()))

    private fun decodePlaylistText(bytes: ByteArray, preferUtf8: Boolean): String {
        // UTF-8 BOM check
        if (bytes.size >= 3 &&
            (bytes[0].toInt() and 0xFF) == 0xEF &&
            (bytes[1].toInt() and 0xFF) == 0xBB &&
            (bytes[2].toInt() and 0xFF) == 0xBF
        ) {
            return String(bytes, 3, bytes.size - 3, StandardCharsets.UTF_8)
        }
        val utf8 = String(bytes, StandardCharsets.UTF_8)
        return if (preferUtf8 || !utf8.contains('\uFFFD')) {
            utf8
        } else {
            String(bytes, StandardCharsets.ISO_8859_1)
        }
    }

    internal fun normalizeReferencePath(rawLine: String): String {
        var path = rawLine.trim().trim('"')
        if (path.startsWith("file://", ignoreCase = true)) {
            path = path.substring(7)
        }
        // Decode %20 etc. if URL-encoded
        if (path.contains("%20") || path.contains("%5B", ignoreCase = true)) {
            runCatching {
                path = java.net.URLDecoder.decode(path.replace("+", "%2B"), "UTF-8")
            }
        }
        path = path.replace('\\', '/')
        // Strip Windows drive prefix like "C:/..." -> keep relative segments for tail matching
        path = path.replace(Regex("""^[A-Za-z]:/+"""), "")
        while (path.startsWith("./")) {
            path = path.substring(2)
        }
        path = path.trimStart('/')
        return path.trim()
    }
}
