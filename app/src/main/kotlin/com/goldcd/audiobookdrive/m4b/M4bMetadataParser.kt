package com.goldcd.audiobookdrive.m4b

import com.goldcd.audiobookdrive.model.ChapterInfo
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min

/**
 * Abstraction over local files and remote HTTP Range endpoints (e.g., Google Drive)
 * so M4B tags, chapters, duration, and cover art can be parsed by fetching only
 * the small MP4 metadata headers/tails without downloading multi-megabyte audio tables or mdat.
 */
interface ByteRangeSource {
    val totalSize: Long
    suspend fun readRange(offset: Long, length: Int): ByteArray
}

class FileByteRangeSource(private val file: File) : ByteRangeSource {
    override val totalSize: Long get() = file.length()

    override suspend fun readRange(offset: Long, length: Int): ByteArray {
        if (offset >= totalSize || length <= 0) return ByteArray(0)
        val safeLen = min(length.toLong(), totalSize - offset).toInt()
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(offset)
            val buf = ByteArray(safeLen)
            var readTotal = 0
            while (readTotal < safeLen) {
                val n = raf.read(buf, readTotal, safeLen - readTotal)
                if (n <= 0) break
                readTotal += n
            }
            return if (readTotal == safeLen) buf else buf.copyOf(readTotal)
        }
    }
}

/**
 * Wraps any ByteRangeSource with fixed-size 128 KB window caching so sparse header/tail reads
 * over Google Drive trigger only 2-3 small HTTP Range requests even on 700 MB audiobooks.
 */
class CachedByteRangeSource(
    private val delegate: ByteRangeSource,
    private val blockSize: Int = 128 * 1024
) : ByteRangeSource {
    override val totalSize: Long get() = delegate.totalSize
    var blocksFetchedCount: Int = 0
        private set
    var bytesFetchedTotal: Long = 0L
        private set

    private val blockCache = LinkedHashMap<Long, ByteArray>(12, 0.75f, true)

    override suspend fun readRange(offset: Long, length: Int): ByteArray {
        if (offset < 0 || offset >= totalSize || length <= 0) return ByteArray(0)
        val safeLen = min(length.toLong(), totalSize - offset).toInt()
        val out = ByteArray(safeLen)
        var written = 0
        while (written < safeLen) {
            val pos = offset + written
            val blockIndex = pos / blockSize
            val blockStart = blockIndex * blockSize
            val block = getOrLoadBlock(blockIndex, blockStart)
            if (block.isEmpty()) break
            val inBlockOffset = (pos - blockStart).toInt()
            if (inBlockOffset >= block.size) break
            val toCopy = min(safeLen - written, block.size - inBlockOffset)
            System.arraycopy(block, inBlockOffset, out, written, toCopy)
            written += toCopy
        }
        return if (written == safeLen) out else out.copyOf(written)
    }

    private suspend fun getOrLoadBlock(blockIndex: Long, blockStart: Long): ByteArray {
        blockCache[blockIndex]?.let { return it }
        val len = min(blockSize.toLong(), totalSize - blockStart).toInt()
        val fetched = delegate.readRange(blockStart, len)
        blocksFetchedCount++
        bytesFetchedTotal += fetched.size
        if (blockCache.size >= 12) {
            val eldest = blockCache.keys.firstOrNull()
            if (eldest != null) blockCache.remove(eldest)
        }
        blockCache[blockIndex] = fetched
        return fetched
    }
}

data class ParsedM4bMetadata(
    val title: String? = null,
    val author: String? = null,
    val narrator: String? = null,
    val album: String? = null,
    val description: String? = null,
    val durationMs: Long = 0L,
    val chapters: List<ChapterInfo> = emptyList(),
    val coverBytes: ByteArray? = null
)

object M4bMetadataParser {

    private const val MAX_METADATA_BOX_BYTES = 6 * 1024 * 1024 // 6 MB cap for udta/meta (covers high-res art)
    private const val MAX_CHAPTER_TRAK_BYTES = 512 * 1024      // Chapter tracks are tiny (~2-64 KB); audio traks are 2-15 MB

    private val ENCODER_SUFFIX_REGEX = Regex("_[A-Z0-9]{10}_LC_\\d+_\\d+(?:_Stereo|_Mono)?$", RegexOption.IGNORE_CASE)

    suspend fun parse(rawSource: ByteRangeSource, fallbackFileName: String = ""): ParsedM4bMetadata {
        val source = if (rawSource is CachedByteRangeSource) rawSource else CachedByteRangeSource(rawSource)
        if (source.totalSize < 16) {
            return fallbackFromFileName(fallbackFileName)
        }

        // 1. Walk top-level MP4 boxes sparsely to locate 'moov' without reading 'mdat'
        var cursor = 0L
        var moovPayloadOffset = -1L
        var moovPayloadEnd = 0L
        var steps = 0

        while (cursor + 8 <= source.totalSize && steps < 64) {
            steps++
            val boxHeader = readBoxHeaderFromSource(source, cursor, source.totalSize) ?: break
            if (boxHeader.type == "moov") {
                moovPayloadOffset = cursor + boxHeader.headerLen
                moovPayloadEnd = (cursor + boxHeader.boxSize).coerceAtMost(source.totalSize)
                break
            }
            cursor += boxHeader.boxSize
        }

        if (moovPayloadOffset < 0 || moovPayloadEnd <= moovPayloadOffset) {
            return fallbackFromFileName(fallbackFileName)
        }

        // 2. Walk 'moov' children sparsely so giant multi-MB audio 'trak' sample tables are skipped!
        val parsed = parseMoovSparsely(source, moovPayloadOffset, moovPayloadEnd)

        val fallback = fallbackFromFileName(fallbackFileName)
        val resolvedTitle = parsed.title?.takeIf { it.isNotBlank() }
            ?: parsed.album?.takeIf { it.isNotBlank() }
            ?: fallback.title
        val resolvedAuthor = parsed.author?.takeIf { it.isNotBlank() }
            ?: fallback.author

        val normalizedChapters = normalizeChapters(parsed.chapters, parsed.durationMs)
        return parsed.copy(
            title = resolvedTitle,
            author = resolvedAuthor,
            chapters = normalizedChapters
        )
    }

    private data class BoxHeader(val type: String, val boxSize: Long, val headerLen: Int)

    private suspend fun readBoxHeaderFromSource(source: ByteRangeSource, offset: Long, limitEnd: Long): BoxHeader? {
        if (offset + 8 > limitEnd) return null
        val hdr = source.readRange(offset, min(16L, limitEnd - offset).toInt())
        if (hdr.size < 8) return null
        val sz32 = hdr.readUInt32(0)
        val type = hdr.readFourCc(4)
        return when {
            sz32 == 1L -> {
                if (hdr.size < 16) return null
                val sz64 = hdr.readInt64(8)
                if (sz64 < 16L) null else BoxHeader(type, sz64, 16)
            }
            sz32 == 0L -> BoxHeader(type, limitEnd - offset, 8)
            sz32 < 8L -> null
            else -> BoxHeader(type, sz32, 8)
        }
    }

    private suspend fun parseMoovSparsely(
        source: ByteRangeSource,
        moovPayloadStart: Long,
        moovPayloadEnd: Long
    ): ParsedM4bMetadata {
        var durationMs = 0L
        var title: String? = null
        var author: String? = null
        var albumArtist: String? = null
        var narrator: String? = null
        var composer: String? = null
        var album: String? = null
        var description: String? = null
        var coverBytes: ByteArray? = null
        var neroChapters: List<ChapterInfo> = emptyList()

        val referencedChapTrackIds = mutableSetOf<Int>()
        val tracks = mutableListOf<ParsedTrack>()

        var childOffset = moovPayloadStart
        var steps = 0
        while (childOffset + 8 <= moovPayloadEnd && steps < 128) {
            steps++
            val hdr = readBoxHeaderFromSource(source, childOffset, moovPayloadEnd) ?: break
            val payloadStart = childOffset + hdr.headerLen
            val payloadSize = (hdr.boxSize - hdr.headerLen).coerceAtLeast(0L)
            val nextChild = (childOffset + hdr.boxSize).coerceAtMost(moovPayloadEnd)

            when (hdr.type) {
                "mvhd" -> {
                    val len = min(payloadSize, 256L).toInt()
                    val buf = source.readRange(payloadStart, len)
                    durationMs = parseMvhdDurationMs(buf, 0, buf.size)
                }
                "udta" -> {
                    val len = min(payloadSize, MAX_METADATA_BOX_BYTES.toLong()).toInt()
                    val buf = source.readRange(payloadStart, len)
                    val udtaResult = parseUdta(buf, 0, buf.size)
                    if (udtaResult.title != null) title = udtaResult.title
                    if (udtaResult.author != null) author = udtaResult.author
                    if (udtaResult.albumArtist != null) albumArtist = udtaResult.albumArtist
                    if (udtaResult.narrator != null) narrator = udtaResult.narrator
                    if (udtaResult.composer != null) composer = udtaResult.composer
                    if (udtaResult.album != null) album = udtaResult.album
                    if (udtaResult.description != null) description = udtaResult.description
                    if (udtaResult.coverBytes != null) coverBytes = udtaResult.coverBytes
                    if (udtaResult.chapters.isNotEmpty()) neroChapters = udtaResult.chapters
                }
                "meta" -> {
                    val len = min(payloadSize, MAX_METADATA_BOX_BYTES.toLong()).toInt()
                    val buf = source.readRange(payloadStart, len)
                    val ilst = parseMetaBox(buf, 0, buf.size)
                    if (ilst.title != null && title == null) title = ilst.title
                    if (ilst.author != null && author == null) author = ilst.author
                    if (ilst.albumArtist != null && albumArtist == null) albumArtist = ilst.albumArtist
                    if (ilst.narrator != null && narrator == null) narrator = ilst.narrator
                    if (ilst.composer != null && composer == null) composer = ilst.composer
                    if (ilst.album != null && album == null) album = ilst.album
                    if (ilst.description != null && description == null) description = ilst.description
                    if (ilst.coverBytes != null && coverBytes == null) coverBytes = ilst.coverBytes
                }
                "trak" -> {
                    if (payloadSize <= MAX_CHAPTER_TRAK_BYTES) {
                        // Small track (e.g. 2-50 KB chapter track): read completely!
                        val buf = source.readRange(payloadStart, payloadSize.toInt())
                        val track = parseTrak(buf, 0, buf.size)
                        tracks += track
                        referencedChapTrackIds += track.chapRefTrackIds
                    } else {
                        // Multi-MB audio track: peek ONLY its small header boxes (tkhd, edts, tref)
                        // and skip past its multi-MB mdia sample table!
                        val peekLen = min(payloadSize, 1024L).toInt()
                        val peekBuf = source.readRange(payloadStart, peekLen)
                        val refs = parseTrakChapRefsOnly(peekBuf, 0, peekBuf.size)
                        referencedChapTrackIds += refs
                    }
                }
            }

            if (nextChild <= childOffset) break
            childOffset = nextChild
        }

        val chapters = if (neroChapters.isNotEmpty()) {
            neroChapters
        } else {
            val chapTrack = tracks.firstOrNull { it.trackId in referencedChapTrackIds }
                ?: tracks.firstOrNull {
                    it.handlerType == "text" || it.handlerType == "sbtl" || it.embeddedUdtaTitles.isNotEmpty()
                }
            if (chapTrack != null) {
                extractQuickTimeChapters(chapTrack, source)
            } else {
                emptyList()
            }
        }

        return ParsedM4bMetadata(
            title = title,
            author = author ?: albumArtist,
            narrator = narrator ?: composer,
            album = album,
            description = description,
            durationMs = durationMs,
            chapters = chapters,
            coverBytes = coverBytes
        )
    }

    private fun parseMvhdDurationMs(buf: ByteArray, start: Int, end: Int): Long {
        if (end - start < 20) return 0L
        val version = buf[start].toInt() and 0xFF
        return if (version == 1) {
            if (end - start < 32) return 0L
            val timescale = buf.readUInt32(start + 20)
            val duration = buf.readInt64(start + 24)
            if (timescale > 0 && duration > 0) (duration * 1000L) / timescale else 0L
        } else {
            val timescale = buf.readUInt32(start + 12)
            val duration = buf.readUInt32(start + 16)
            if (timescale > 0 && duration > 0) (duration * 1000L) / timescale else 0L
        }
    }

    private data class UdtaParseResult(
        val title: String? = null,
        val author: String? = null,
        val albumArtist: String? = null,
        val narrator: String? = null,
        val composer: String? = null,
        val album: String? = null,
        val description: String? = null,
        val coverBytes: ByteArray? = null,
        val chapters: List<ChapterInfo> = emptyList(),
        val allNamStrings: List<String> = emptyList()
    )

    private fun parseUdta(buf: ByteArray, start: Int, end: Int): UdtaParseResult {
        var res = UdtaParseResult()
        forEachChildBox(buf, start, end) { type, pStart, pEnd ->
            when (type) {
                "meta" -> {
                    val metaRes = parseMetaBox(buf, pStart, pEnd)
                    res = res.copy(
                        title = metaRes.title ?: res.title,
                        author = metaRes.author ?: res.author,
                        albumArtist = metaRes.albumArtist ?: res.albumArtist,
                        narrator = metaRes.narrator ?: res.narrator,
                        composer = metaRes.composer ?: res.composer,
                        album = metaRes.album ?: res.album,
                        description = metaRes.description ?: res.description,
                        coverBytes = metaRes.coverBytes ?: res.coverBytes,
                        allNamStrings = metaRes.allNamStrings.ifEmpty { res.allNamStrings }
                    )
                }
                "chpl" -> {
                    val chaps = parseNeroChpl(buf, pStart, pEnd)
                    if (chaps.isNotEmpty()) {
                        res = res.copy(chapters = chaps)
                    }
                }
            }
        }
        return res
    }

    private fun parseMetaBox(buf: ByteArray, start: Int, end: Int): UdtaParseResult {
        if (end - start < 8) return UdtaParseResult()
        val probeType = if (start + 8 <= end) buf.readFourCc(start + 4) else ""
        val childrenStart = if (probeType == "hdlr" || probeType == "ilst" || probeType == "keys") {
            start
        } else {
            (start + 4).coerceAtMost(end)
        }

        var res = UdtaParseResult()
        forEachChildBox(buf, childrenStart, end) { type, pStart, pEnd ->
            if (type == "ilst") {
                res = parseIlst(buf, pStart, pEnd)
            }
        }
        return res
    }

    private fun parseIlst(buf: ByteArray, start: Int, end: Int): UdtaParseResult {
        var title: String? = null
        var author: String? = null
        var albumArtist: String? = null
        var narrator: String? = null
        var composer: String? = null
        var album: String? = null
        var description: String? = null
        var coverBytes: ByteArray? = null
        val allNam = mutableListOf<String>()

        forEachChildBox(buf, start, end) { rawType, pStart, pEnd ->
            val normalizedType = rawType.replace('\u00A9', '@')
            when (normalizedType) {
                "@nam" -> {
                    val v = extractDataString(buf, pStart, pEnd)
                    if (v != null) {
                        if (title == null) title = v
                        allNam += v
                    }
                }
                "@ART" -> author = extractDataString(buf, pStart, pEnd) ?: author
                "aART" -> albumArtist = extractDataString(buf, pStart, pEnd) ?: albumArtist
                "@nrt" -> narrator = extractDataString(buf, pStart, pEnd) ?: narrator
                "@wrt" -> composer = extractDataString(buf, pStart, pEnd) ?: composer
                "@alb" -> album = extractDataString(buf, pStart, pEnd) ?: album
                "desc", "ldes", "@des", "@cmt" -> {
                    val str = extractDataString(buf, pStart, pEnd)?.let(::stripHtmlIfPresent)
                    if (!str.isNullOrBlank() && (description == null || str.length > description!!.length)) {
                        description = str
                    }
                }
                "covr" -> {
                    if (coverBytes == null) {
                        coverBytes = extractDataBytes(buf, pStart, pEnd)
                    }
                }
            }
        }

        return UdtaParseResult(
            title = title,
            author = author,
            albumArtist = albumArtist,
            narrator = narrator,
            composer = composer,
            album = album,
            description = description,
            coverBytes = coverBytes,
            allNamStrings = allNam
        )
    }

    private fun extractDataString(buf: ByteArray, start: Int, end: Int): String? {
        val bytes = extractDataBytes(buf, start, end) ?: return null
        return bytes.toString(Charsets.UTF_8).trim('\u0000', ' ', '\t', '\r', '\n').takeIf { it.isNotEmpty() }
    }

    private fun stripHtmlIfPresent(text: String): String {
        if ('<' !in text && '&' !in text) return text
        return text
            .replace(Regex("""(?i)<br\s*/?>"""), "\n")
            .replace(Regex("""(?i)</p\s*>"""), "\n\n")
            .replace(Regex("""<[^>]{1,120}>"""), "")
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace(Regex("""\n{3,}"""), "\n\n")
            .trim()
    }

    private fun extractDataBytes(buf: ByteArray, start: Int, end: Int): ByteArray? {
        var found: ByteArray? = null
        forEachChildBox(buf, start, end) { type, pStart, pEnd ->
            if (type == "data" && pEnd - pStart > 8 && found == null) {
                val valueStart = pStart + 8
                found = buf.copyOfRange(valueStart, pEnd)
            }
        }
        return found
    }

    private fun parseNeroChpl(buf: ByteArray, start: Int, end: Int): List<ChapterInfo> {
        if (end - start < 6) return emptyList()
        val version = buf[start].toInt() and 0xFF
        var cursor = start + 4 // version + flags
        if (cursor >= end) return emptyList()
        cursor += 1 // reserved byte

        val count: Int = if (version == 0) {
            if (cursor + 1 > end) return emptyList()
            val c = buf[cursor].toInt() and 0xFF
            cursor += 1
            c
        } else {
            if (cursor + 4 > end) return emptyList()
            val c = buf.readUInt32(cursor).toInt().coerceIn(0, 2000)
            cursor += 4
            c
        }

        val rawEntries = ArrayList<Pair<Long, String>>(count.coerceAtMost(1000))
        for (i in 0 until count) {
            if (cursor + 9 > end) break
            val start100ns = buf.readInt64(cursor)
            cursor += 8
            val titleLen = buf[cursor].toInt() and 0xFF
            cursor += 1
            if (cursor + titleLen > end) break
            val title = String(buf, cursor, titleLen, Charsets.UTF_8).trim().ifEmpty { "Chapter ${i + 1}" }
            cursor += titleLen
            val startMs = (start100ns / 10_000L).coerceAtLeast(0L)
            rawEntries += startMs to title
        }

        val sorted = rawEntries.sortedBy { it.first }
        return sorted.mapIndexed { idx, (startMs, chapTitle) ->
            val nextStart = sorted.getOrNull(idx + 1)?.first ?: startMs
            ChapterInfo(
                index = idx,
                title = chapTitle,
                startMs = startMs,
                durationMs = (nextStart - startMs).coerceAtLeast(0L)
            )
        }
    }

    // --- QuickTime Chapter Track Parsing (with trak->udta->ilst fast-path) ---

    private data class StscEntry(val firstChunk: Int, val samplesPerChunk: Int)

    private data class ParsedTrack(
        val trackId: Int = -1,
        val handlerType: String = "",
        val timescale: Long = 1000L,
        val chapRefTrackIds: List<Int> = emptyList(),
        val sampleDeltas: List<Pair<Int, Long>> = emptyList(),
        val sampleSizes: List<Int> = emptyList(),
        val defaultSampleSize: Int = 0,
        val sampleCount: Int = 0,
        val stsc: List<StscEntry> = emptyList(),
        val chunkOffsets: List<Long> = emptyList(),
        val embeddedUdtaTitles: List<String> = emptyList()
    )

    private fun parseTrakChapRefsOnly(buf: ByteArray, start: Int, end: Int): List<Int> {
        val refs = mutableListOf<Int>()
        forEachChildBox(buf, start, end, allowTruncatedLastBox = false) { type, pStart, pEnd ->
            if (type == "tref") {
                forEachChildBox(buf, pStart, pEnd) { refType, rStart, rEnd ->
                    if (refType == "chap") {
                        var c = rStart
                        while (c + 4 <= rEnd) {
                            refs += buf.readUInt32(c).toInt()
                            c += 4
                        }
                    }
                }
            }
        }
        return refs
    }

    private fun parseTrak(buf: ByteArray, start: Int, end: Int): ParsedTrack {
        var trackId = -1
        var handlerType = ""
        var timescale = 1000L
        val chapRefs = mutableListOf<Int>()
        var sampleDeltas: List<Pair<Int, Long>> = emptyList()
        var sampleSizes: List<Int> = emptyList()
        var defaultSampleSize = 0
        var sampleCount = 0
        var stsc: List<StscEntry> = emptyList()
        var chunkOffsets: List<Long> = emptyList()
        var embeddedTitles: List<String> = emptyList()

        forEachChildBox(buf, start, end) { type, pStart, pEnd ->
            when (type) {
                "tkhd" -> {
                    val ver = if (pEnd > pStart) buf[pStart].toInt() and 0xFF else 0
                    val idOffset = if (ver == 1) pStart + 20 else pStart + 12
                    if (idOffset + 4 <= pEnd) {
                        trackId = buf.readUInt32(idOffset).toInt()
                    }
                }
                "tref" -> {
                    forEachChildBox(buf, pStart, pEnd) { refType, rStart, rEnd ->
                        if (refType == "chap") {
                            var c = rStart
                            while (c + 4 <= rEnd) {
                                chapRefs += buf.readUInt32(c).toInt()
                                c += 4
                            }
                        }
                    }
                }
                "udta" -> {
                    val udtaRes = parseUdta(buf, pStart, pEnd)
                    if (udtaRes.allNamStrings.isNotEmpty()) {
                        embeddedTitles = udtaRes.allNamStrings
                    }
                }
                "mdia" -> {
                    forEachChildBox(buf, pStart, pEnd) { mType, mStart, mEnd ->
                        when (mType) {
                            "mdhd" -> {
                                val ver = if (mEnd > mStart) buf[mStart].toInt() and 0xFF else 0
                                val tsOffset = if (ver == 1) mStart + 20 else mStart + 12
                                if (tsOffset + 4 <= mEnd) {
                                    timescale = buf.readUInt32(tsOffset).coerceAtLeast(1L)
                                }
                            }
                            "hdlr" -> {
                                if (mStart + 12 <= mEnd) {
                                    handlerType = buf.readFourCc(mStart + 8)
                                }
                            }
                            "minf" -> {
                                forEachChildBox(buf, mStart, mEnd) { minfType, minfStart, minfEnd ->
                                    if (minfType == "stbl") {
                                        forEachChildBox(buf, minfStart, minfEnd) { stType, sStart, sEnd ->
                                            when (stType) {
                                                "stts" -> {
                                                    if (sStart + 8 <= sEnd) {
                                                        val cnt = buf.readUInt32(sStart + 4).toInt().coerceIn(0, 5000)
                                                        val list = ArrayList<Pair<Int, Long>>(cnt)
                                                        var c = sStart + 8
                                                        for (i in 0 until cnt) {
                                                            if (c + 8 > sEnd) break
                                                            val sCnt = buf.readUInt32(c).toInt().coerceIn(0, 5000)
                                                            val sDelta = buf.readUInt32(c + 4)
                                                            list += sCnt to sDelta
                                                            c += 8
                                                        }
                                                        sampleDeltas = list
                                                    }
                                                }
                                                "stsz" -> {
                                                    if (sStart + 12 <= sEnd) {
                                                        defaultSampleSize = buf.readUInt32(sStart + 4).toInt()
                                                        sampleCount = buf.readUInt32(sStart + 8).toInt().coerceIn(0, 5000)
                                                        if (defaultSampleSize == 0) {
                                                            val sizes = ArrayList<Int>(sampleCount)
                                                            var c = sStart + 12
                                                            for (i in 0 until sampleCount) {
                                                                if (c + 4 > sEnd) break
                                                                sizes += buf.readUInt32(c).toInt()
                                                                c += 4
                                                            }
                                                            sampleSizes = sizes
                                                        }
                                                    }
                                                }
                                                "stsc" -> {
                                                    if (sStart + 8 <= sEnd) {
                                                        val cnt = buf.readUInt32(sStart + 4).toInt().coerceIn(0, 5000)
                                                        val list = ArrayList<StscEntry>(cnt)
                                                        var c = sStart + 8
                                                        for (i in 0 until cnt) {
                                                            if (c + 12 > sEnd) break
                                                            val firstChunk = buf.readUInt32(c).toInt()
                                                            val spc = buf.readUInt32(c + 4).toInt()
                                                            list += StscEntry(firstChunk, spc)
                                                            c += 12
                                                        }
                                                        stsc = list
                                                    }
                                                }
                                                "stco" -> {
                                                    if (sStart + 8 <= sEnd) {
                                                        val cnt = buf.readUInt32(sStart + 4).toInt().coerceIn(0, 5000)
                                                        val list = ArrayList<Long>(cnt)
                                                        var c = sStart + 8
                                                        for (i in 0 until cnt) {
                                                            if (c + 4 > sEnd) break
                                                            list += buf.readUInt32(c)
                                                            c += 4
                                                        }
                                                        chunkOffsets = list
                                                    }
                                                }
                                                "co64" -> {
                                                    if (sStart + 8 <= sEnd) {
                                                        val cnt = buf.readUInt32(sStart + 4).toInt().coerceIn(0, 5000)
                                                        val list = ArrayList<Long>(cnt)
                                                        var c = sStart + 8
                                                        for (i in 0 until cnt) {
                                                            if (c + 8 > sEnd) break
                                                            list += buf.readInt64(c)
                                                            c += 8
                                                        }
                                                        chunkOffsets = list
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        return ParsedTrack(
            trackId = trackId,
            handlerType = handlerType,
            timescale = timescale,
            chapRefTrackIds = chapRefs,
            sampleDeltas = sampleDeltas,
            sampleSizes = sampleSizes,
            defaultSampleSize = defaultSampleSize,
            sampleCount = sampleCount,
            stsc = stsc,
            chunkOffsets = chunkOffsets,
            embeddedUdtaTitles = embeddedTitles
        )
    }

    private suspend fun extractQuickTimeChapters(track: ParsedTrack, source: ByteRangeSource): List<ChapterInfo> {
        if (track.sampleCount <= 0 && track.embeddedUdtaTitles.isEmpty()) return emptyList()
        val count = (if (track.sampleCount > 0) track.sampleCount else track.embeddedUdtaTitles.size).coerceAtMost(500)

        val durationsTicks = ArrayList<Long>(count)
        for ((sCnt, delta) in track.sampleDeltas) {
            repeat(sCnt) {
                if (durationsTicks.size < count) durationsTicks += delta
            }
        }

        // FAST PATH: If chapter titles are already embedded inside `trak -> udta -> meta -> ilst -> ©nam`,
        // avoid scattered `mdat` HTTP Range seeks!
        if (track.embeddedUdtaTitles.size >= count && durationsTicks.isNotEmpty()) {
            val chapters = ArrayList<ChapterInfo>(count)
            var runningTicks = 0L
            for (i in 0 until count) {
                val durTicks = durationsTicks.getOrElse(i) { 0L }
                val startMs = (runningTicks * 1000L) / track.timescale
                val durMs = (durTicks * 1000L) / track.timescale
                runningTicks += durTicks
                chapters += ChapterInfo(
                    index = i,
                    title = track.embeddedUdtaTitles[i].ifBlank { "Chapter ${i + 1}" },
                    startMs = startMs,
                    durationMs = durMs
                )
            }
            return chapters
        }

        if (track.chunkOffsets.isEmpty() || track.stsc.isEmpty()) return emptyList()

        // Fallback: Read QuickTime tx3g/text chapter title samples from mdat offsets
        val sampleOffsets = ArrayList<Long>(count)
        val resolvedSizes = ArrayList<Int>(count)
        var sampleIdx = 0
        for (chunkIndexZeroBased in track.chunkOffsets.indices) {
            if (sampleIdx >= count) break
            val chunkNumber = chunkIndexZeroBased + 1
            val stscEntry = track.stsc.lastOrNull { it.firstChunk <= chunkNumber } ?: track.stsc.first()
            var byteOffsetInChunk = track.chunkOffsets[chunkIndexZeroBased]
            for (s in 0 until stscEntry.samplesPerChunk) {
                if (sampleIdx >= count) break
                val sz = if (track.defaultSampleSize > 0) {
                    track.defaultSampleSize
                } else {
                    track.sampleSizes.getOrElse(sampleIdx) { 0 }
                }
                sampleOffsets += byteOffsetInChunk
                resolvedSizes += sz
                byteOffsetInChunk += sz
                sampleIdx++
            }
        }

        val chapters = ArrayList<ChapterInfo>(sampleOffsets.size)
        var runningTicks = 0L
        for (i in sampleOffsets.indices) {
            val durTicks = durationsTicks.getOrElse(i) { 0L }
            val startMs = (runningTicks * 1000L) / track.timescale
            val durMs = (durTicks * 1000L) / track.timescale
            runningTicks += durTicks

            val preloaded = track.embeddedUdtaTitles.getOrNull(i)
            var chapTitle = preloaded?.takeIf { it.isNotBlank() } ?: "Chapter ${i + 1}"
            if (preloaded.isNullOrBlank()) {
                val sz = resolvedSizes[i].coerceIn(0, 2048)
                if (sz >= 2) {
                    val sampleBytes = source.readRange(sampleOffsets[i], sz)
                    if (sampleBytes.size >= 2) {
                        val strLen = ((sampleBytes[0].toInt() and 0xFF) shl 8) or (sampleBytes[1].toInt() and 0xFF)
                        if (strLen in 1..(sampleBytes.size - 2)) {
                            val decoded = String(sampleBytes, 2, strLen, Charsets.UTF_8).trim()
                            if (decoded.isNotEmpty()) chapTitle = decoded
                        }
                    }
                }
            }
            chapters += ChapterInfo(
                index = i,
                title = chapTitle,
                startMs = startMs,
                durationMs = durMs
            )
        }
        return chapters
    }

    private fun normalizeChapters(raw: List<ChapterInfo>, totalDurationMs: Long): List<ChapterInfo> {
        if (raw.isEmpty()) {
            return if (totalDurationMs > 0L) {
                listOf(ChapterInfo(index = 0, title = "Full Audiobook", startMs = 0L, durationMs = totalDurationMs))
            } else {
                emptyList()
            }
        }
        return raw.mapIndexed { idx, chap ->
            val nextStart = raw.getOrNull(idx + 1)?.startMs ?: totalDurationMs.takeIf { it > chap.startMs } ?: chap.endMs
            chap.copy(
                index = idx,
                durationMs = (nextStart - chap.startMs).coerceAtLeast(chap.durationMs)
            )
        }
    }

    fun fallbackFromFileName(fileName: String): ParsedM4bMetadata {
        val rawBase = fileName.substringAfterLast('/').substringAfterLast('\\')
            .removeSuffix(".m4b").removeSuffix(".M4B").trim()
        val base = rawBase.replace(ENCODER_SUFFIX_REGEX, "").trim()
        return if (" - " in base) {
            val parts = base.split(" - ", limit = 2)
            ParsedM4bMetadata(
                author = parts[0].trim().ifEmpty { "Unknown Author" },
                title = parts[1].trim().ifEmpty { base }
            )
        } else {
            ParsedM4bMetadata(
                title = base.ifEmpty { "Untitled Audiobook" },
                author = "Unknown Author"
            )
        }
    }

    private inline fun forEachChildBox(
        buf: ByteArray,
        start: Int,
        end: Int,
        allowTruncatedLastBox: Boolean = true,
        block: (type: String, payloadStart: Int, payloadEnd: Int) -> Unit
    ) {
        var cursor = start
        while (cursor + 8 <= end) {
            val size32 = buf.readUInt32(cursor)
            val type = buf.readFourCc(cursor + 4)
            val headerLen: Int
            val boxSize: Long
            when {
                size32 == 1L -> {
                    if (cursor + 16 > end) break
                    boxSize = buf.readInt64(cursor + 8)
                    headerLen = 16
                }
                size32 == 0L -> {
                    boxSize = (end - cursor).toLong()
                    headerLen = 8
                }
                size32 < 8L -> break
                else -> {
                    boxSize = size32
                    headerLen = 8
                }
            }
            val nextCursorLong = cursor.toLong() + boxSize
            if (nextCursorLong <= cursor || nextCursorLong > end) {
                if (allowTruncatedLastBox && cursor + headerLen <= end) {
                    block(type, cursor + headerLen, end)
                }
                break
            }
            val nextCursor = nextCursorLong.toInt()
            block(type, cursor + headerLen, nextCursor)
            cursor = nextCursor
        }
    }

    private fun ByteArray.readUInt32(offset: Int): Long {
        return ((this[offset].toLong() and 0xFF) shl 24) or
            ((this[offset + 1].toLong() and 0xFF) shl 16) or
            ((this[offset + 2].toLong() and 0xFF) shl 8) or
            (this[offset + 3].toLong() and 0xFF)
    }

    private fun ByteArray.readInt64(offset: Int): Long {
        return ByteBuffer.wrap(this, offset, 8).order(ByteOrder.BIG_ENDIAN).long
    }

    private fun ByteArray.readFourCc(offset: Int): String {
        return String(this, offset, 4, Charsets.ISO_8859_1)
    }
}
