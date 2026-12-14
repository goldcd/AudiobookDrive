package com.goldcd.audiobookdrive.m4b

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

/**
 * Generates real, playable multi-chapter .m4b audiobook files (AAC audio + embedded MP4 'ilst' tags,
 * JPEG cover artwork, and Nero 'chpl' chapters) so the entire player, elastic scrubber, chapter drawer,
 * Android Auto tree, and Local/Remote storage toggle can be tested immediately on a PC emulator.
 */
object DemoM4bGenerator {

    data class DemoBookSpec(
        val slug: String,
        val fileName: String,
        val relativePath: String,
        val title: String,
        val author: String,
        val narrator: String,
        val description: String,
        val primaryColor: Int,
        val secondaryColor: Int,
        val chapters: List<Pair<String, Int>>, // Title to durationSec
        val initiallyDownloaded: Boolean,
        val addedOffsetHoursAgo: Long
    )

    val specs = listOf(
        DemoBookSpec(
            slug = "project_hail_study",
            fileName = "Andy Weir - Stellar Drift (Sample).m4b",
            relativePath = "Sci-Fi/Andy Weir - Stellar Drift (Sample).m4b",
            title = "Stellar Drift",
            author = "A. V. Vance",
            narrator = "Ray Porterhouse",
            description = "A lone mission specialist wakes aboard a deep-space research vessel with only fragments of memory and a ticking orbital clock.",
            primaryColor = Color.parseColor("#1A2980"),
            secondaryColor = Color.parseColor("#26D0CE"),
            chapters = listOf(
                "Chapter 1: Awakening in Bay Four" to 18,
                "Chapter 2: Harmonics of Tau Ceti" to 22,
                "Chapter 3: The Elastic Horizon" to 25,
                "Chapter 4: Signal in the Static" to 20,
                "Chapter 5: Return Trajectory" to 19
            ),
            initiallyDownloaded = true,
            addedOffsetHoursAgo = 3
        ),
        DemoBookSpec(
            slug = "clockwork_archipelago",
            fileName = "Clara Bell - The Clockwork Archipelago.m4b",
            relativePath = "Fantasy/Clara Bell - The Clockwork Archipelago.m4b",
            title = "The Clockwork Archipelago",
            author = "Clara Bellweather",
            narrator = "Simon Prebbleton",
            description = "Across seventeen brass-bridged islands, an apprentice horologist uncovers the mainspring keeping the tides at bay.",
            primaryColor = Color.parseColor("#614385"),
            secondaryColor = Color.parseColor("#516395"),
            chapters = listOf(
                "Prologue: Salt and Escapements" to 15,
                "Chapter 1: The Guild of Gears" to 24,
                "Chapter 2: Under the Causeway" to 22,
                "Chapter 3: Midnight Calibration" to 26
            ),
            initiallyDownloaded = true,
            addedOffsetHoursAgo = 28
        ),
        DemoBookSpec(
            slug = "northern_lanterns",
            fileName = "Henrik Lind - Northern Lanterns.m4b",
            relativePath = "Mystery/Henrik Lind - Northern Lanterns.m4b",
            title = "Northern Lanterns",
            author = "Henrik Lindqvist",
            narrator = "Freya Holm",
            description = "When the winter ferry stalls off Tromsø, three passengers realize their sealed letters all share the same postmark.",
            primaryColor = Color.parseColor("#134E5E"),
            secondaryColor = Color.parseColor("#71B280"),
            chapters = listOf(
                "Part I: The Fjord Crossing" to 20,
                "Part II: Harbor Master's Ledger" to 22,
                "Part III: Whiteout at Dawn" to 24,
                "Epilogue: Spring Thaw" to 16
            ),
            initiallyDownloaded = false,
            addedOffsetHoursAgo = 72
        ),
        DemoBookSpec(
            slug = "histories_of_sound",
            fileName = "Eleanor Vance - A Short History of Sound.m4b",
            relativePath = "Non-Fiction/Eleanor Vance - A Short History of Sound.m4b",
            title = "A Short History of Sound",
            author = "Dr. Eleanor Vance",
            narrator = "Eleanor Vance",
            description = "From wax cylinders to modern psychoacoustics, an exploration of how recorded voice reshaped human memory.",
            primaryColor = Color.parseColor("#8E2DE2"),
            secondaryColor = Color.parseColor("#4A00E0"),
            chapters = listOf(
                "1. Tin Foil & Phonographs" to 16,
                "2. Radio Nights" to 20,
                "3. Magnetic Tape" to 18,
                "4. Digital Compression" to 20
            ),
            initiallyDownloaded = false,
            addedOffsetHoursAgo = 140
        )
    )

    fun ensureDemoCloudFiles(context: Context): File {
        val cloudDir = File(context.filesDir, "demo_cloud_drive").apply { mkdirs() }
        specs.forEachIndexed { index, spec ->
            val target = File(cloudDir, "${spec.slug}.m4b")
            if (!target.exists() || target.length() < 1024L) {
                generatePlayableM4b(target, spec, baseFreqHz = 220.0 + index * 55.0)
            }
        }
        return cloudDir
    }

    private fun generatePlayableM4b(destFile: File, spec: DemoBookSpec, baseFreqHz: Double) {
        val tempRawMp4 = File(destFile.parentFile, "${destFile.name}.raw.mp4")
        if (tempRawMp4.exists()) tempRawMp4.delete()

        val sampleRate = 22050
        val bitRate = 48000
        val totalSeconds = spec.chapters.sumOf { it.second }

        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }

        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        encoder.start()

        val muxer = MediaMuxer(tempRawMp4.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var trackIndex = -1
        var muxerStarted = false

        val totalSamples = totalSeconds * sampleRate
        var samplesSubmitted = 0
        var inputDone = false
        var outputDone = false
        val bufferInfo = MediaCodec.BufferInfo()

        // Precompute chapter start sample boundaries so each chapter has a distinct gentle musical chord
        val chapterSampleStarts = IntArray(spec.chapters.size)
        var accSec = 0
        spec.chapters.forEachIndexed { idx, (_, sec) ->
            chapterSampleStarts[idx] = accSec * sampleRate
            accSec += sec
        }

        try {
            while (!outputDone) {
                if (!inputDone) {
                    val inBufIdx = encoder.dequeueInputBuffer(10_000)
                    if (inBufIdx >= 0) {
                        val inBuf = encoder.getInputBuffer(inBufIdx)!!
                        inBuf.clear()
                        val remaining = totalSamples - samplesSubmitted
                        if (remaining <= 0) {
                            val ptsUs = (samplesSubmitted * 1_000_000L) / sampleRate
                            encoder.queueInputBuffer(inBufIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            val maxSamplesInChunk = (inBuf.remaining() / 2).coerceAtMost(1024)
                            val chunkSamples = remaining.coerceAtMost(maxSamplesInChunk)
                            val ptsUs = (samplesSubmitted * 1_000_000L) / sampleRate

                            for (i in 0 until chunkSamples) {
                                val globalSample = samplesSubmitted + i
                                val chapIdx = chapterSampleStarts.indexOfLast { globalSample >= it }.coerceAtLeast(0)
                                val sampleInChapter = globalSample - chapterSampleStarts[chapIdx]
                                val t = globalSample.toDouble() / sampleRate.toDouble()

                                // Gentle ambient chord unique per chapter + soft chime at start of each chapter
                                val chapFreq = baseFreqHz * (1.0 + chapIdx * 0.125)
                                val chimeEnv = if (sampleInChapter < sampleRate * 2) {
                                    (1.0 - sampleInChapter.toDouble() / (sampleRate * 2.0)) * 0.25
                                } else {
                                    0.0
                                }
                                // Soft rhythmic pulse like narrated cadence so scrubbing/speed changes are audible
                                val cadence = 0.05 + 0.04 * sin(2.0 * PI * 1.8 * t)
                                val wave = (sin(2.0 * PI * chapFreq * t) * 0.6 +
                                    sin(2.0 * PI * (chapFreq * 1.5) * t) * 0.4) * (cadence + chimeEnv)

                                val pcm = (wave * Short.MAX_VALUE).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                                inBuf.put((pcm.toInt() and 0xFF).toByte())
                                inBuf.put(((pcm.toInt() shr 8) and 0xFF).toByte())
                            }
                            samplesSubmitted += chunkSamples
                            encoder.queueInputBuffer(inBufIdx, 0, chunkSamples * 2, ptsUs, 0)
                        }
                    }
                }

                val outBufIdx = encoder.dequeueOutputBuffer(bufferInfo, 10_000)
                when {
                    outBufIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        trackIndex = muxer.addTrack(encoder.outputFormat)
                        muxer.start()
                        muxerStarted = true
                    }
                    outBufIdx >= 0 -> {
                        val outBuf = encoder.getOutputBuffer(outBufIdx)!!
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                            bufferInfo.size = 0
                        }
                        if (bufferInfo.size > 0 && muxerStarted) {
                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + bufferInfo.size)
                            muxer.writeSampleData(trackIndex, outBuf, bufferInfo)
                        }
                        encoder.releaseOutputBuffer(outBufIdx, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }
                }
            }
        } finally {
            runCatching { encoder.stop() }
            runCatching { encoder.release() }
            if (muxerStarted) runCatching { muxer.stop() }
            runCatching { muxer.release() }
        }

        // Inject M4B metadata ('ilst') + cover art ('covr') + Nero chapters ('chpl') into MP4 'moov'
        val coverJpeg = renderCoverArtJpeg(spec)
        injectUdtaMetadataAndChapters(tempRawMp4, destFile, spec, coverJpeg)
        tempRawMp4.delete()
    }

    private fun renderCoverArtJpeg(spec: DemoBookSpec): ByteArray {
        val size = 512
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)

        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f, 0f, size.toFloat(), size.toFloat(),
                spec.primaryColor, spec.secondaryColor,
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawRect(0f, 0f, size.toFloat(), size.toFloat(), bgPaint)

        // Decorative geometric rings & frame
        val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(55, 255, 255, 255)
            style = Paint.Style.STROKE
            strokeWidth = 3f
        }
        canvas.drawRoundRect(RectF(28f, 28f, size - 28f, size - 28f), 24f, 24f, linePaint)
        canvas.drawCircle(size * 0.78f, size * 0.24f, 110f, linePaint)
        canvas.drawCircle(size * 0.78f, size * 0.24f, 70f, linePaint)

        val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(200, 255, 255, 255)
            textSize = 22f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            letterSpacing = 0.15f
        }
        canvas.drawText("AUDIOBOOK DRIVE M4B", 54f, 84f, badgePaint)

        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 46f
            typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD)
        }
        val words = spec.title.split(" ")
        var line = ""
        var y = 240f
        for (word in words) {
            val candidate = if (line.isEmpty()) word else "$line $word"
            if (titlePaint.measureText(candidate) > size - 108f && line.isNotEmpty()) {
                canvas.drawText(line, 54f, y, titlePaint)
                line = word
                y += 56f
            } else {
                line = candidate
            }
        }
        if (line.isNotEmpty()) {
            canvas.drawText(line, 54f, y, titlePaint)
        }

        val authorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(230, 255, 255, 255)
            textSize = 28f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
        }
        canvas.drawText(spec.author, 54f, size - 96f, authorPaint)

        val narratorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(180, 255, 255, 255)
            textSize = 21f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.ITALIC)
        }
        canvas.drawText("Narrated by ${spec.narrator}", 54f, size - 58f, narratorPaint)

        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 88, out)
        bmp.recycle()
        return out.toByteArray()
    }

    /**
     * Safely replaces the original `moov` box header in-place with `free` (preserving all `stco`/`co64`
     * audio sample offsets untouched!) and appends an enriched `moov` containing `udta` (`ilst` + `chpl`).
     */
    private fun injectUdtaMetadataAndChapters(
        sourceMp4: File,
        destM4b: File,
        spec: DemoBookSpec,
        coverJpeg: ByteArray
    ) {
        sourceMp4.copyTo(destM4b, overwrite = true)
        RandomAccessFile(destM4b, "rw").use { raf ->
            val fileLen = raf.length()
            var cursor = 0L
            var moovOffset = -1L
            var moovSize = 0L
            var moovHeaderLen = 8

            val hdr = ByteArray(16)
            while (cursor + 8 <= fileLen) {
                raf.seek(cursor)
                val read = raf.read(hdr, 0, minOf(16, (fileLen - cursor).toInt()))
                if (read < 8) break
                val sz32 = ByteBuffer.wrap(hdr, 0, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFFFFFFL
                val type = String(hdr, 4, 4, Charsets.ISO_8859_1)
                val boxSize: Long
                val hLen: Int
                when {
                    sz32 == 1L -> {
                        boxSize = ByteBuffer.wrap(hdr, 8, 8).order(ByteOrder.BIG_ENDIAN).long
                        hLen = 16
                    }
                    sz32 == 0L -> {
                        boxSize = fileLen - cursor
                        hLen = 8
                    }
                    else -> {
                        boxSize = sz32
                        hLen = 8
                    }
                }
                if (type == "moov") {
                    moovOffset = cursor
                    moovSize = boxSize
                    moovHeaderLen = hLen
                    break
                }
                if (boxSize < 8) break
                cursor += boxSize
            }

            if (moovOffset < 0 || moovSize <= moovHeaderLen) return

            val payloadLen = (moovSize - moovHeaderLen).toInt()
            val originalMoovChildren = ByteArray(payloadLen)
            raf.seek(moovOffset + moovHeaderLen)
            raf.readFully(originalMoovChildren)

            // Mark old moov as 'free' so mdat sample offsets remain 100% valid
            raf.seek(moovOffset + 4)
            raf.write("free".toByteArray(Charsets.ISO_8859_1))

            // Build custom 'udta' box containing 'meta -> ilst' and 'chpl'
            val udtaBox = buildUdtaBox(spec, coverJpeg)
            val newMoovPayloadSize = originalMoovChildren.size + udtaBox.size
            val newMoovTotalSize = 8 + newMoovPayloadSize

            raf.seek(fileLen)
            val moovHdr = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN)
                .putInt(newMoovTotalSize)
                .put("moov".toByteArray(Charsets.ISO_8859_1))
                .array()
            raf.write(moovHdr)
            raf.write(originalMoovChildren)
            raf.write(udtaBox)
        }
    }

    private fun buildUdtaBox(spec: DemoBookSpec, coverJpeg: ByteArray): ByteArray {
        val ilstChildren = ByteArrayOutputStream().apply {
            write(buildIlstTextAtom("\u00A9nam", spec.title))
            write(buildIlstTextAtom("\u00A9ART", spec.author))
            write(buildIlstTextAtom("\u00A9wrt", spec.narrator))
            write(buildIlstTextAtom("\u00A9alb", spec.title))
            write(buildIlstTextAtom("desc", spec.description))
            write(buildIlstBinaryAtom("covr", dataType = 13, payload = coverJpeg)) // 13 = JPEG
        }.toByteArray()

        val ilstBox = wrapBox("ilst", ilstChildren)

        // 'hdlr' for 'mdir' inside 'meta'
        val hdlrPayload = ByteBuffer.allocate(24).order(ByteOrder.BIG_ENDIAN)
            .putInt(0) // version + flags
            .putInt(0) // pre_defined
            .put("mdir".toByteArray(Charsets.ISO_8859_1))
            .put("appl".toByteArray(Charsets.ISO_8859_1))
            .putInt(0)
            .putInt(0)
            .array()
        val hdlrBox = wrapBox("hdlr", hdlrPayload)

        val metaPayload = ByteArrayOutputStream().apply {
            write(ByteArray(4)) // FullBox version/flags = 0
            write(hdlrBox)
            write(ilstBox)
        }.toByteArray()
        val metaBox = wrapBox("meta", metaPayload)

        val chplBox = buildChplBox(spec.chapters)

        val udtaPayload = ByteArrayOutputStream().apply {
            write(metaBox)
            write(chplBox)
        }.toByteArray()
        return wrapBox("udta", udtaPayload)
    }

    private fun buildIlstTextAtom(fourCc: String, value: String): ByteArray {
        return buildIlstBinaryAtom(fourCc, dataType = 1, payload = value.toByteArray(Charsets.UTF_8)) // 1 = UTF-8
    }

    private fun buildIlstBinaryAtom(fourCc: String, dataType: Int, payload: ByteArray): ByteArray {
        val dataPayload = ByteBuffer.allocate(8 + payload.size).order(ByteOrder.BIG_ENDIAN)
            .putInt(dataType)
            .putInt(0) // locale
            .put(payload)
            .array()
        val dataBox = wrapBox("data", dataPayload)
        return wrapBox(fourCc, dataBox)
    }

    private fun buildChplBox(chapters: List<Pair<String, Int>>): ByteArray {
        val out = ByteArrayOutputStream()
        val hdr = ByteBuffer.allocate(9).order(ByteOrder.BIG_ENDIAN)
            .put(1.toByte()) // version = 1
            .put(0.toByte()).put(0.toByte()).put(0.toByte()) // flags = 0
            .put(0.toByte()) // reserved
            .putInt(chapters.size)
            .array()
        out.write(hdr)

        var startSec = 0L
        for ((title, durSec) in chapters) {
            val start100ns = startSec * 10_000_000L
            val titleBytes = title.toByteArray(Charsets.UTF_8).let {
                if (it.size > 250) it.copyOf(250) else it
            }
            val entryHdr = ByteBuffer.allocate(9).order(ByteOrder.BIG_ENDIAN)
                .putLong(start100ns)
                .put(titleBytes.size.toByte())
                .array()
            out.write(entryHdr)
            out.write(titleBytes)
            startSec += durSec
        }
        return wrapBox("chpl", out.toByteArray())
    }

    private fun wrapBox(type: String, payload: ByteArray): ByteArray {
        val typeBytes = type.toByteArray(Charsets.ISO_8859_1)
        require(typeBytes.size == 4) { "FourCC must be 4 bytes: $type" }
        return ByteBuffer.allocate(8 + payload.size).order(ByteOrder.BIG_ENDIAN)
            .putInt(8 + payload.size)
            .put(typeBytes)
            .put(payload)
            .array()
    }
}
