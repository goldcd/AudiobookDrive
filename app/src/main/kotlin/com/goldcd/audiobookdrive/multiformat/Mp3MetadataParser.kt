package com.goldcd.audiobookdrive.multiformat

import com.goldcd.audiobookdrive.m4b.ByteRangeSource
import com.goldcd.audiobookdrive.m4b.CachedByteRangeSource
import com.goldcd.audiobookdrive.model.ChapterInfo
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import kotlin.math.min

data class ParsedMp3Metadata(
    val title: String? = null,
    val album: String? = null,
    val author: String? = null,
    val albumArtist: String? = null,
    val narrator: String? = null,
    val description: String? = null,
    val durationMs: Long = 0L,
    val chapters: List<ChapterInfo> = emptyList(),
    val coverBytes: ByteArray? = null
)

/**
 * Pure-Kotlin, fault-isolated MP3 metadata, chapter & duration parser over [ByteRangeSource].
 * Supports:
 * - Sparse ID3v2.2, ID3v2.3, and ID3v2.4 walking (handles > 512 KB / multi-MB tags without truncating
 *   text or `CHAP` frames that follow large `APIC` artwork)
 * - Embedded ID3v2 `CHAP` chapter frames (startTimeMs, endTimeMs, and `TIT2` chapter sub-frames)
 * - ID3v1 128-byte footer fallback
 * - `Xing`, `Info`, and `VBRI` VBR frame headers for exact VBR duration
 * - MPEG-1 / MPEG-2 / MPEG-2.5 Layer III frame sync bitrate calculation for CBR duration
 */
object Mp3MetadataParser {

    private const val MAX_SINGLE_TEXT_FRAME_BYTES = 128 * 1024
    private const val MAX_COVER_BYTES = 5 * 1024 * 1024
    private const val MAX_ID3_FRAMES = 512

    private val BITRATES_MPEG1_L3 = intArrayOf(
        0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 0
    )
    private val BITRATES_MPEG2_L3 = intArrayOf(
        0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160, 0
    )

    private val SAMPLE_RATES_MPEG1 = intArrayOf(44100, 48000, 32000, 0)
    private val SAMPLE_RATES_MPEG2 = intArrayOf(22050, 24000, 16000, 0)
    private val SAMPLE_RATES_MPEG25 = intArrayOf(11025, 12000, 8000, 0)

    private data class RawId3Chapter(
        val startMs: Long,
        val endMs: Long,
        val title: String?
    )

    suspend fun parse(
        source: ByteRangeSource,
        includeCoverArt: Boolean = true,
        allowId3v1TailRead: Boolean = true
    ): ParsedMp3Metadata = runCatching {
        val totalSize = source.totalSize
        if (totalSize < 32L) return ParsedMp3Metadata()

        val cached = if (source is CachedByteRangeSource) {
            source
        } else {
            CachedByteRangeSource(source, blockSize = 64 * 1024)
        }

        val head = cached.readRange(0L, min(32L, totalSize).toInt())
        if (head.size < 16) return ParsedMp3Metadata()

        var title: String? = null
        var album: String? = null
        var author: String? = null
        var albumArtist: String? = null
        var narrator: String? = null
        var composer: String? = null
        val candidateComments = mutableListOf<String>()
        var coverBytes: ByteArray? = null
        val rawChapters = mutableListOf<RawId3Chapter>()
        var audioStartOffset = 0L

        // 1. Walk ID3v2 frames sparsely (handles tags of any size, e.g. 735 KB+ with embedded art & CHAPs)
        if (head.size >= 10 &&
            head[0] == 'I'.code.toByte() &&
            head[1] == 'D'.code.toByte() &&
            head[2] == '3'.code.toByte()
        ) {
            val majorVer = head[3].toInt() and 0xFF
            val flags = head[5].toInt() and 0xFF
            val tagPayloadSize = readSynchsafeInt(head, 6)
            val hasFooter = (flags and 0x10) != 0
            audioStartOffset = (10L + tagPayloadSize + if (hasFooter) 10L else 0L).coerceAtMost(totalSize)

            if (majorVer in 2..4 && tagPayloadSize > 0) {
                var pos = 10L
                val tagLimit = (10L + tagPayloadSize).coerceAtMost(totalSize)

                if ((flags and 0x40) != 0 && pos + 4L <= tagLimit) {
                    val extHdr = cached.readRange(pos, 4)
                    if (extHdr.size == 4) {
                        val extSize = if (majorVer == 4) readSynchsafeInt(extHdr, 0) else readUInt32(extHdr, 0).toInt()
                        if (extSize > 0) {
                            pos += if (majorVer == 3) 4L + extSize else extSize.toLong()
                        }
                    }
                }

                var frameSteps = 0
                while (pos < tagLimit && frameSteps < MAX_ID3_FRAMES) {
                    frameSteps++
                    if (majorVer == 2) {
                        if (pos + 6L > tagLimit) break
                        val fHdr = cached.readRange(pos, 6)
                        if (fHdr.size < 6 || fHdr[0].toInt() == 0) break
                        val frameId = String(fHdr, 0, 3, StandardCharsets.ISO_8859_1)
                        val frameSize = ((fHdr[3].toInt() and 0xFF) shl 16) or
                            ((fHdr[4].toInt() and 0xFF) shl 8) or
                            (fHdr[5].toInt() and 0xFF)
                        if (frameSize <= 0) break
                        val dataStart = pos + 6L
                        val dataEnd = dataStart + frameSize
                        if (dataEnd > tagLimit) break

                        if (frameId == "PIC") {
                            if (includeCoverArt && coverBytes == null && frameSize <= MAX_COVER_BYTES) {
                                val picBuf = cached.readRange(dataStart, frameSize)
                                coverBytes = extractPicV22(picBuf, 0, picBuf.size)
                            }
                        } else if (frameSize <= MAX_SINGLE_TEXT_FRAME_BYTES &&
                            frameId in setOf("TT2", "TAL", "TP1", "TP2", "TCM", "TP3", "COM")
                        ) {
                            val payload = cached.readRange(dataStart, frameSize)
                            when (frameId) {
                                "TT2" -> title = decodeId3Text(payload, 0, payload.size) ?: title
                                "TAL" -> album = decodeId3Text(payload, 0, payload.size) ?: album
                                "TP1" -> author = decodeId3Text(payload, 0, payload.size) ?: author
                                "TP2" -> albumArtist = decodeId3Text(payload, 0, payload.size) ?: albumArtist
                                "TCM", "TP3" -> composer = decodeId3Text(payload, 0, payload.size) ?: composer
                                "COM" -> decodeId3Comment(payload, 0, payload.size)?.let {
                                    candidateComments += it
                                }
                            }
                        }
                        pos = dataEnd
                    } else {
                        if (pos + 10L > tagLimit) break
                        val fHdr = cached.readRange(pos, 10)
                        if (fHdr.size < 10 || fHdr[0].toInt() == 0) break
                        val frameId = String(fHdr, 0, 4, StandardCharsets.ISO_8859_1)
                        if (!frameId.all { it in 'A'..'Z' || it in '0'..'9' }) break
                        val frameSize = if (majorVer == 4) {
                            readSynchsafeInt(fHdr, 4)
                        } else {
                            readUInt32(fHdr, 4).toInt()
                        }
                        if (frameSize <= 0) break
                        val frameFlags2 = fHdr[9].toInt() and 0xFF
                        val isCompressedOrEncrypted = (frameFlags2 and 0x0C) != 0
                        val dataStart = pos + 10L
                        val dataEnd = dataStart + frameSize
                        if (dataEnd > tagLimit) break

                        if (!isCompressedOrEncrypted) {
                            when {
                                frameId == "APIC" -> {
                                    if (includeCoverArt && coverBytes == null && frameSize <= MAX_COVER_BYTES) {
                                        val apicBuf = cached.readRange(dataStart, frameSize)
                                        coverBytes = extractApicBytes(apicBuf)
                                    }
                                }
                                frameId == "CHAP" && frameSize in 17..MAX_SINGLE_TEXT_FRAME_BYTES -> {
                                    val chapBuf = cached.readRange(dataStart, frameSize)
                                    parseId3ChapFrame(chapBuf, majorVer)?.let { rawChapters += it }
                                }
                                frameSize <= MAX_SINGLE_TEXT_FRAME_BYTES &&
                                    frameId in setOf("TIT2", "TALB", "TPE1", "TPE2", "TCOM", "TPE3", "TXXX", "COMM", "USLT") -> {
                                    val payload = cached.readRange(dataStart, frameSize)
                                    when (frameId) {
                                        "TIT2" -> title = decodeId3Text(payload, 0, payload.size) ?: title
                                        "TALB" -> album = decodeId3Text(payload, 0, payload.size) ?: album
                                        "TPE1" -> author = decodeId3Text(payload, 0, payload.size) ?: author
                                        "TPE2" -> albumArtist = decodeId3Text(payload, 0, payload.size) ?: albumArtist
                                        "TCOM", "TPE3" -> composer = decodeId3Text(payload, 0, payload.size) ?: composer
                                        "TXXX" -> {
                                            val (descKey, txVal) = decodeId3Txxx(payload, 0, payload.size)
                                            if (descKey.equals("narrator", ignoreCase = true) ||
                                                descKey.equals("reader", ignoreCase = true)
                                            ) {
                                                narrator = txVal ?: narrator
                                            }
                                        }
                                        "COMM", "USLT" -> {
                                            decodeId3Comment(payload, 0, payload.size)?.let {
                                                candidateComments += it
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        pos = dataEnd
                    }
                }
            }
        }

        // 2. Parse MPEG audio frame header right after ID3v2 for VBR (Xing/Info/VBRI) or CBR duration
        val audioInspectWindow = if (audioStartOffset < totalSize) {
            cached.readRange(audioStartOffset, min(16384L, totalSize - audioStartOffset).toInt())
        } else {
            ByteArray(0)
        }

        var hasId3v1 = false
        if (allowId3v1TailRead && (title == null && album == null && author == null) && totalSize >= 128L) {
            val tail = cached.readRange(totalSize - 128L, 128)
            if (tail.size == 128 &&
                tail[0] == 'T'.code.toByte() &&
                tail[1] == 'A'.code.toByte() &&
                tail[2] == 'G'.code.toByte()
            ) {
                hasId3v1 = true
                title = decodeFixedLatin(tail, 3, 30) ?: title
                author = decodeFixedLatin(tail, 33, 30) ?: author
                album = decodeFixedLatin(tail, 63, 30) ?: album
            }
        }

        val audioBytes = (totalSize - audioStartOffset - if (hasId3v1) 128L else 0L).coerceAtLeast(0L)
        val parsedDurationMs = parseMp3DurationMs(audioInspectWindow, audioBytes)
        val maxChapEndMs = rawChapters.maxOfOrNull { it.endMs.takeIf { e -> e in 1L..360_000_000L } ?: 0L } ?: 0L
        val durationMs = parsedDurationMs.takeIf { it > 0L } ?: maxChapEndMs

        val normalizedChapters = normalizeId3Chapters(rawChapters, durationMs)
        val bestDescription = selectBestDescription(candidateComments)

        ParsedMp3Metadata(
            title = title?.takeIf { it.isNotBlank() && !it.equals("null", ignoreCase = true) },
            album = album?.takeIf { it.isNotBlank() && !it.equals("null", ignoreCase = true) },
            author = (author ?: albumArtist)?.takeIf { it.isNotBlank() },
            albumArtist = albumArtist?.takeIf { it.isNotBlank() },
            narrator = (narrator ?: composer)?.takeIf { it.isNotBlank() },
            description = bestDescription,
            durationMs = durationMs,
            chapters = normalizedChapters,
            coverBytes = coverBytes
        )
    }.getOrDefault(ParsedMp3Metadata())

    /**
     * Parses an ID3v2.3 / ID3v2.4 `CHAP` frame:
     * `<element_id>\0` + `startTimeMs (4B)` + `endTimeMs (4B)` + `startOffset (4B)` + `endOffset (4B)`
     * followed by optional embedded ID3 sub-frames (typically `TIT2` for the chapter title).
     */
    private fun parseId3ChapFrame(buf: ByteArray, majorVer: Int): RawId3Chapter? {
        var nulPos = 0
        while (nulPos < buf.size && buf[nulPos].toInt() != 0) nulPos++
        val headerAfterId = nulPos + 1
        if (headerAfterId + 16 > buf.size) return null

        val startMs = readUInt32(buf, headerAfterId)
        val rawEndMs = readUInt32(buf, headerAfterId + 4)
        if (startMs == 0xFFFFFFFFL) return null
        val endMs = if (rawEndMs == 0xFFFFFFFFL || rawEndMs < startMs) 0L else rawEndMs

        var chapTitle: String? = null
        var subPos = headerAfterId + 16
        while (subPos + 10 <= buf.size) {
            if (buf[subPos].toInt() == 0) break
            val subId = String(buf, subPos, 4, StandardCharsets.ISO_8859_1)
            if (!subId.all { it in 'A'..'Z' || it in '0'..'9' }) break
            val subSize = if (majorVer == 4) {
                readSynchsafeInt(buf, subPos + 4)
            } else {
                readUInt32(buf, subPos + 4).toInt()
            }
            if (subSize <= 0 || subPos + 10 + subSize > buf.size) break
            if (subId == "TIT2" || subId == "TIT3") {
                val decoded = decodeId3Text(buf, subPos + 10, subSize)
                if (!decoded.isNullOrBlank() && (subId == "TIT2" || chapTitle == null)) {
                    chapTitle = decoded
                }
            }
            subPos += 10 + subSize
        }

        return RawId3Chapter(startMs = startMs, endMs = endMs, title = chapTitle)
    }

    private fun normalizeId3Chapters(
        raw: List<RawId3Chapter>,
        totalDurationMs: Long
    ): List<ChapterInfo> {
        if (raw.size < 2) return emptyList()
        val sorted = raw.sortedBy { it.startMs }.distinctBy { it.startMs }
        if (sorted.size < 2) return emptyList()

        return sorted.mapIndexed { idx, item ->
            val nextStart = sorted.getOrNull(idx + 1)?.startMs
            val resolvedEnd = when {
                nextStart != null && nextStart > item.startMs -> nextStart
                item.endMs > item.startMs -> item.endMs
                totalDurationMs > item.startMs -> totalDurationMs
                else -> item.startMs + 60_000L
            }
            ChapterInfo(
                index = idx,
                title = item.title?.takeIf { it.isNotBlank() } ?: "Chapter ${idx + 1}",
                startMs = item.startMs,
                durationMs = (resolvedEnd - item.startMs).coerceAtLeast(1_000L)
            )
        }
    }

    private fun parseMp3DurationMs(buf: ByteArray, totalAudioBytes: Long): Long {
        if (buf.size < 8 || totalAudioBytes <= 0L) return 0L
        val limit = buf.size - 4
        var i = 0
        while (i <= limit) {
            val b0 = buf[i].toInt() and 0xFF
            val b1 = buf[i + 1].toInt() and 0xFF
            if (b0 == 0xFF && (b1 and 0xE0) == 0xE0) {
                val versionBits = (b1 shr 3) and 0x03 // 3 = MPEG1, 2 = MPEG2, 0 = MPEG2.5
                val layerBits = (b1 shr 1) and 0x03   // 1 = Layer III
                val b2 = buf[i + 2].toInt() and 0xFF
                val bitrateIdx = (b2 shr 4) and 0x0F
                val sampleRateIdx = (b2 shr 2) and 0x03
                val b3 = buf[i + 3].toInt() and 0xFF
                val channelMode = (b3 shr 6) and 0x03 // 3 = Mono

                if (versionBits != 1 && layerBits == 1 && bitrateIdx in 1..14 && sampleRateIdx in 0..2) {
                    val isMpeg1 = versionBits == 3
                    val bitrateKbps = if (isMpeg1) {
                        BITRATES_MPEG1_L3[bitrateIdx]
                    } else {
                        BITRATES_MPEG2_L3[bitrateIdx]
                    }
                    val sampleRate = when (versionBits) {
                        3 -> SAMPLE_RATES_MPEG1[sampleRateIdx]
                        2 -> SAMPLE_RATES_MPEG2[sampleRateIdx]
                        else -> SAMPLE_RATES_MPEG25[sampleRateIdx]
                    }
                    if (bitrateKbps > 0 && sampleRate > 0) {
                        val samplesPerFrame = if (isMpeg1) 1152L else 576L

                        val xingRelOffset = if (isMpeg1) {
                            if (channelMode == 3) 21 else 36
                        } else {
                            if (channelMode == 3) 13 else 21
                        }
                        val xPos = i + xingRelOffset
                        if (xPos + 12 <= buf.size &&
                            (matchesFourCc(buf, xPos, "Xing") || matchesFourCc(buf, xPos, "Info"))
                        ) {
                            val xFlags = readUInt32(buf, xPos + 4).toInt()
                            if ((xFlags and 0x01) != 0) {
                                val totalFrames = readUInt32(buf, xPos + 8)
                                if (totalFrames > 0L) {
                                    return (totalFrames * samplesPerFrame * 1000L) / sampleRate
                                }
                            }
                        }

                        val vPos = i + 36
                        if (vPos + 18 <= buf.size && matchesFourCc(buf, vPos, "VBRI")) {
                            val totalFrames = readUInt32(buf, vPos + 14)
                            if (totalFrames > 0L) {
                                return (totalFrames * samplesPerFrame * 1000L) / sampleRate
                            }
                        }

                        val padding = (b2 shr 1) and 0x01
                        val frameLen = if (isMpeg1) {
                            ((144 * bitrateKbps * 1000) / sampleRate) + padding
                        } else {
                            ((72 * bitrateKbps * 1000) / sampleRate) + padding
                        }
                        if (frameLen > 24 && i + frameLen + 2 <= buf.size) {
                            val nb0 = buf[i + frameLen].toInt() and 0xFF
                            val nb1 = buf[i + frameLen + 1].toInt() and 0xFF
                            if (nb0 != 0xFF || (nb1 and 0xE0) != 0xE0) {
                                i++
                                continue
                            }
                        }

                        return (totalAudioBytes * 8L) / bitrateKbps.toLong()
                    }
                }
            }
            i++
        }
        return 0L
    }

    private fun decodeId3Text(buf: ByteArray, start: Int, len: Int): String? {
        if (len <= 1 || start + len > buf.size) return null
        val enc = buf[start].toInt() and 0xFF
        val charset = charsetForId3Encoding(enc)
        val raw = String(buf, start + 1, len - 1, charset)
        return raw.trim { it <= ' ' || it == '\u0000' || it == '\uFEFF' }.takeIf { it.isNotBlank() }
    }

    private fun decodeId3Txxx(buf: ByteArray, start: Int, len: Int): Pair<String, String?> {
        if (len <= 2 || start + len > buf.size) return "" to null
        val enc = buf[start].toInt() and 0xFF
        val charset = charsetForId3Encoding(enc)
        val str = String(buf, start + 1, len - 1, charset).trim('\u0000', '\uFEFF')
        val nul = str.indexOf('\u0000')
        return if (nul >= 0) {
            str.substring(0, nul).trim() to str.substring(nul + 1).trim().takeIf { it.isNotBlank() }
        } else {
            "" to str.trim().takeIf { it.isNotBlank() }
        }
    }

    private val HEX_NOISE_COMMENT_REGEX = Regex("""^(?:\s*[0-9A-Fa-f]{8}\s*){3,}$""")
    private val ENCODER_SPAM_COMMENT_REGEX = Regex(
        """^(?:fre:ac\b.*|exact audio copy.*|lame\b.*|lavf\d+.*|overdrive.*|eng<p>\s*)$""",
        RegexOption.IGNORE_CASE
    )

    private fun selectBestDescription(candidates: List<String>): String? {
        if (candidates.isEmpty()) return null
        return candidates
            .map { cleanHtmlAndEntities(it) }
            .filter { text ->
                text.length >= 20 &&
                    !HEX_NOISE_COMMENT_REGEX.matches(text) &&
                    !ENCODER_SPAM_COMMENT_REGEX.matches(text)
            }
            .maxByOrNull { it.length }
    }

    private fun cleanHtmlAndEntities(raw: String): String {
        var s = raw
        s = s.replace(Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE), "\n")
        s = s.replace(Regex("""</p\s*>""", RegexOption.IGNORE_CASE), "\n\n")
        s = s.replace(Regex("""<[^>]{1,40}>"""), "")
        s = s.replace("&rsquo;", "'")
            .replace("&lsquo;", "'")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&ldquo;", "\"")
            .replace("&rdquo;", "\"")
            .replace("&quot;", "\"")
            .replace("&ndash;", "–")
            .replace("&mdash;", "—")
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
        return s.replace(Regex("""\n{3,}"""), "\n\n").trim()
    }

    private fun decodeId3Comment(buf: ByteArray, start: Int, len: Int): String? {
        if (len <= 5 || start + len > buf.size) return null
        val enc = buf[start].toInt() and 0xFF
        val charset = charsetForId3Encoding(enc)
        val body = String(buf, start + 4, len - 4, charset)
        val nul = body.indexOf('\u0000')
        val text = if (nul >= 0) body.substring(nul + 1) else body
        return text.trim { it <= ' ' || it == '\u0000' || it == '\uFEFF' }.takeIf { it.isNotBlank() }
    }

    private fun extractApicBytes(apicPayload: ByteArray): ByteArray? {
        if (apicPayload.size < 16) return null
        val enc = apicPayload[0].toInt() and 0xFF
        var cursor = 1
        while (cursor < apicPayload.size && apicPayload[cursor].toInt() != 0) cursor++
        cursor++
        cursor++
        if (cursor >= apicPayload.size) return null

        if (enc == 1 || enc == 2) {
            while (cursor + 1 < apicPayload.size &&
                !(apicPayload[cursor].toInt() == 0 && apicPayload[cursor + 1].toInt() == 0)
            ) {
                cursor += 2
            }
            cursor += 2
        } else {
            while (cursor < apicPayload.size && apicPayload[cursor].toInt() != 0) cursor++
            cursor++
        }

        if (cursor >= apicPayload.size) return null
        val imgStart = findImageMagicOffset(apicPayload, cursor) ?: cursor
        return if (apicPayload.size - imgStart >= 64) {
            apicPayload.copyOfRange(imgStart, apicPayload.size)
        } else {
            null
        }
    }

    private fun extractPicV22(buf: ByteArray, start: Int, len: Int): ByteArray? {
        if (len < 16 || start + len > buf.size) return null
        val slice = buf.copyOfRange(start, start + len)
        val imgStart = findImageMagicOffset(slice, 5) ?: return null
        return slice.copyOfRange(imgStart, slice.size).takeIf { it.size >= 64 }
    }

    private fun findImageMagicOffset(buf: ByteArray, from: Int): Int? {
        val searchEnd = min(buf.size - 4, from + 64)
        for (i in from.coerceAtLeast(0)..searchEnd) {
            val b0 = buf[i].toInt() and 0xFF
            val b1 = buf[i + 1].toInt() and 0xFF
            if (b0 == 0xFF && b1 == 0xD8) return i
            if (b0 == 0x89 && b1 == 0x50 && buf[i + 2].toInt() == 0x4E && buf[i + 3].toInt() == 0x47) {
                return i
            }
        }
        return null
    }

    private fun decodeFixedLatin(buf: ByteArray, offset: Int, len: Int): String? {
        val raw = String(buf, offset, len, StandardCharsets.ISO_8859_1)
        return raw.trim { it <= ' ' || it == '\u0000' }.takeIf { it.isNotBlank() }
    }

    private fun charsetForId3Encoding(enc: Int): Charset = when (enc) {
        1 -> StandardCharsets.UTF_16
        2 -> StandardCharsets.UTF_16BE
        3 -> StandardCharsets.UTF_8
        else -> StandardCharsets.ISO_8859_1
    }

    private fun matchesFourCc(buf: ByteArray, pos: Int, fourCc: String): Boolean {
        return pos + 4 <= buf.size &&
            buf[pos] == fourCc[0].code.toByte() &&
            buf[pos + 1] == fourCc[1].code.toByte() &&
            buf[pos + 2] == fourCc[2].code.toByte() &&
            buf[pos + 3] == fourCc[3].code.toByte()
    }

    private fun readSynchsafeInt(buf: ByteArray, pos: Int): Int {
        return ((buf[pos].toInt() and 0x7F) shl 21) or
            ((buf[pos + 1].toInt() and 0x7F) shl 14) or
            ((buf[pos + 2].toInt() and 0x7F) shl 7) or
            (buf[pos + 3].toInt() and 0x7F)
    }

    private fun readUInt32(buf: ByteArray, pos: Int): Long {
        return ((buf[pos].toLong() and 0xFFL) shl 24) or
            ((buf[pos + 1].toLong() and 0xFFL) shl 16) or
            ((buf[pos + 2].toLong() and 0xFFL) shl 8) or
            (buf[pos + 3].toLong() and 0xFFL)
    }
}
