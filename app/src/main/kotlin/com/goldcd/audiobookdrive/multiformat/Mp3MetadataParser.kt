package com.goldcd.audiobookdrive.multiformat

import com.goldcd.audiobookdrive.m4b.ByteRangeSource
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
    val coverBytes: ByteArray? = null
)

/**
 * Pure-Kotlin, fault-isolated MP3 metadata & duration parser over [ByteRangeSource].
 * Supports:
 * - ID3v2.2, ID3v2.3, and ID3v2.4 text tags + `APIC`/`PIC` cover art
 * - ID3v1 128-byte footer fallback
 * - `Xing`, `Info`, and `VBRI` VBR frame headers for exact VBR duration
 * - MPEG-1 / MPEG-2 / MPEG-2.5 Layer III frame sync bitrate calculation for CBR duration
 */
object Mp3MetadataParser {

    private const val INITIAL_PROBE_BYTES = 64 * 1024
    private const val MAX_TAG_READ_BYTES = 512 * 1024
    private const val MAX_COVER_BYTES = 5 * 1024 * 1024

    // Bitrate tables in kbps [versionIndex][bitrateIndex] for Layer III
    private val BITRATES_MPEG1_L3 = intArrayOf(
        0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 0
    )
    private val BITRATES_MPEG2_L3 = intArrayOf(
        0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160, 0
    )

    private val SAMPLE_RATES_MPEG1 = intArrayOf(44100, 48000, 32000, 0)
    private val SAMPLE_RATES_MPEG2 = intArrayOf(22050, 24000, 16000, 0)
    private val SAMPLE_RATES_MPEG25 = intArrayOf(11025, 12000, 8000, 0)

    suspend fun parse(
        source: ByteRangeSource,
        includeCoverArt: Boolean = true,
        allowId3v1TailRead: Boolean = true
    ): ParsedMp3Metadata = runCatching {
        val totalSize = source.totalSize
        if (totalSize < 32L) return ParsedMp3Metadata()

        val headLen = min(INITIAL_PROBE_BYTES.toLong(), totalSize).toInt()
        val head = source.readRange(0L, headLen)
        if (head.size < 16) return ParsedMp3Metadata()

        var title: String? = null
        var album: String? = null
        var author: String? = null
        var albumArtist: String? = null
        var narrator: String? = null
        var composer: String? = null
        var description: String? = null
        var coverBytes: ByteArray? = null
        var audioStartOffset = 0L

        // 1. Parse ID3v2 header if present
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
                val parseTagBytesLen = min(
                    (10L + tagPayloadSize).coerceAtMost(totalSize),
                    MAX_TAG_READ_BYTES.toLong()
                ).toInt()
                val tagBuf = if (parseTagBytesLen <= head.size) {
                    head
                } else {
                    source.readRange(0L, parseTagBytesLen)
                }

                var pos = 10
                // Skip optional extended header
                if ((flags and 0x40) != 0 && pos + 4 <= tagBuf.size) {
                    val extSize = if (majorVer == 4) readSynchsafeInt(tagBuf, pos) else readUInt32(tagBuf, pos).toInt()
                    if (extSize > 0) {
                        pos += if (majorVer == 3) 4 + extSize else extSize
                    }
                }

                val tagLimit = min(10 + tagPayloadSize, tagBuf.size)
                while (pos < tagLimit) {
                    if (tagBuf[pos].toInt() == 0) break // Padding reached
                    if (majorVer == 2) {
                        if (pos + 6 > tagLimit) break
                        val frameId = String(tagBuf, pos, 3, StandardCharsets.ISO_8859_1)
                        val frameSize = ((tagBuf[pos + 3].toInt() and 0xFF) shl 16) or
                            ((tagBuf[pos + 4].toInt() and 0xFF) shl 8) or
                            (tagBuf[pos + 5].toInt() and 0xFF)
                        if (frameSize <= 0) break
                        val dataStart = pos + 6
                        val dataEnd = dataStart + frameSize
                        if (dataEnd <= tagBuf.size) {
                            when (frameId) {
                                "TT2" -> title = decodeId3Text(tagBuf, dataStart, frameSize) ?: title
                                "TAL" -> album = decodeId3Text(tagBuf, dataStart, frameSize) ?: album
                                "TP1" -> author = decodeId3Text(tagBuf, dataStart, frameSize) ?: author
                                "TP2" -> albumArtist = decodeId3Text(tagBuf, dataStart, frameSize) ?: albumArtist
                                "TCM", "TP3" -> composer = decodeId3Text(tagBuf, dataStart, frameSize) ?: composer
                                "COM" -> description = decodeId3Comment(tagBuf, dataStart, frameSize) ?: description
                                "PIC" -> if (includeCoverArt && coverBytes == null) {
                                    coverBytes = extractPicV22(tagBuf, dataStart, frameSize)
                                }
                            }
                        }
                        pos = dataEnd
                    } else {
                        if (pos + 10 > tagLimit) break
                        val frameId = String(tagBuf, pos, 4, StandardCharsets.ISO_8859_1)
                        if (!frameId.all { it in 'A'..'Z' || it in '0'..'9' }) break
                        val frameSize = if (majorVer == 4) {
                            readSynchsafeInt(tagBuf, pos + 4)
                        } else {
                            readUInt32(tagBuf, pos + 4).toInt()
                        }
                        if (frameSize <= 0) break
                        val frameFlags2 = tagBuf[pos + 9].toInt() and 0xFF
                        val isCompressedOrEncrypted = (frameFlags2 and 0x0C) != 0
                        val dataStart = pos + 10
                        val dataEnd = dataStart + frameSize

                        if (!isCompressedOrEncrypted) {
                            if (frameId == "APIC" && includeCoverArt && coverBytes == null && frameSize <= MAX_COVER_BYTES) {
                                val apicBuf = if (dataEnd <= tagBuf.size) {
                                    tagBuf.copyOfRange(dataStart, dataEnd)
                                } else if (dataStart.toLong() + frameSize <= totalSize) {
                                    source.readRange(dataStart.toLong(), frameSize)
                                } else {
                                    null
                                }
                                if (apicBuf != null) {
                                    coverBytes = extractApicBytes(apicBuf)
                                }
                            } else if (dataEnd <= tagBuf.size) {
                                when (frameId) {
                                    "TIT2" -> title = decodeId3Text(tagBuf, dataStart, frameSize) ?: title
                                    "TALB" -> album = decodeId3Text(tagBuf, dataStart, frameSize) ?: album
                                    "TPE1" -> author = decodeId3Text(tagBuf, dataStart, frameSize) ?: author
                                    "TPE2" -> albumArtist = decodeId3Text(tagBuf, dataStart, frameSize) ?: albumArtist
                                    "TCOM", "TPE3" -> composer = decodeId3Text(tagBuf, dataStart, frameSize) ?: composer
                                    "TXXX" -> {
                                        val (descKey, txVal) = decodeId3Txxx(tagBuf, dataStart, frameSize)
                                        if (descKey.equals("narrator", ignoreCase = true) ||
                                            descKey.equals("reader", ignoreCase = true)
                                        ) {
                                            narrator = txVal ?: narrator
                                        }
                                    }
                                    "COMM", "USLT" -> {
                                        val comm = decodeId3Comment(tagBuf, dataStart, frameSize)
                                        if (!comm.isNullOrBlank() && description == null) {
                                            description = comm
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
        val audioInspectWindow = if (audioStartOffset + 4096L <= head.size) {
            head.copyOfRange(audioStartOffset.toInt(), min(head.size, audioStartOffset.toInt() + 16384))
        } else if (audioStartOffset < totalSize) {
            source.readRange(audioStartOffset, min(16384L, totalSize - audioStartOffset).toInt())
        } else {
            ByteArray(0)
        }

        var hasId3v1 = false
        if (allowId3v1TailRead && (title == null && album == null && author == null) && totalSize >= 128L) {
            val tail = source.readRange(totalSize - 128L, 128)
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
        val durationMs = parseMp3DurationMs(audioInspectWindow, audioBytes)

        ParsedMp3Metadata(
            title = title?.takeIf { it.isNotBlank() && !it.equals("null", ignoreCase = true) },
            album = album?.takeIf { it.isNotBlank() && !it.equals("null", ignoreCase = true) },
            author = (author ?: albumArtist)?.takeIf { it.isNotBlank() },
            albumArtist = albumArtist?.takeIf { it.isNotBlank() },
            narrator = (narrator ?: composer)?.takeIf { it.isNotBlank() },
            description = description?.takeIf { it.length >= 16 && !it.startsWith("Eng", ignoreCase = true) },
            durationMs = durationMs,
            coverBytes = coverBytes
        )
    }.getOrDefault(ParsedMp3Metadata())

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

                        // 1. Check Xing / Info VBR frame count header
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

                        // 2. Check VBRI header (always at frame + 36)
                        val vPos = i + 36
                        if (vPos + 18 <= buf.size && matchesFourCc(buf, vPos, "VBRI")) {
                            val totalFrames = readUInt32(buf, vPos + 14)
                            if (totalFrames > 0L) {
                                return (totalFrames * samplesPerFrame * 1000L) / sampleRate
                            }
                        }

                        // 3. Verify next frame sync if inside buffer to avoid false sync words, then use CBR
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

    private fun decodeId3Comment(buf: ByteArray, start: Int, len: Int): String? {
        // Encoding (1) + Language (3) + Short Desc (NUL-terminated) + Actual Comment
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
        // Find end of NUL-terminated MIME string
        var cursor = 1
        while (cursor < apicPayload.size && apicPayload[cursor].toInt() != 0) cursor++
        cursor++ // skip NUL
        cursor++ // skip Picture Type byte (1 byte)
        if (cursor >= apicPayload.size) return null

        // Skip NUL-terminated description (1-byte NUL for Latin1/UTF-8, 2-byte NUL for UTF-16)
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

        // Verify or scan slightly forward for JPEG (FF D8) or PNG (89 50 4E 47) magic bytes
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
            if (b0 == 0xFF && b1 == 0xD8) return i // JPEG
            if (b0 == 0x89 && b1 == 0x50 && buf[i + 2].toInt() == 0x4E && buf[i + 3].toInt() == 0x47) {
                return i // PNG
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
