package com.goldcd.audiobookdrive.multiformat

import com.goldcd.audiobookdrive.m4b.ByteRangeSource
import com.goldcd.audiobookdrive.m4b.FileByteRangeSource
import com.goldcd.audiobookdrive.m4b.M4bMetadataParser
import com.goldcd.audiobookdrive.model.AudioTrackFile
import com.goldcd.audiobookdrive.model.AudiobookEntry
import com.goldcd.audiobookdrive.model.BookMetadataOverride
import com.goldcd.audiobookdrive.model.ChapterSegmentationMode
import com.goldcd.audiobookdrive.model.MetadataSourceStatus
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets

class MultiFormatIsolationTest {

    @Test
    fun `cluster separates m4bs, absorbs single-book wrappers, flattens CDs, and keeps sibling books apart`() {
        val rootId = "root_lib"
        val nodes = listOf(
            // 1. Standalone M4B at root
            DriveScannedNode("m4b_1", rootId, "Bosch1.m4b", "Bosch1.m4b", ScannedNodeKind.AUDIO_M4B, 100_000L),
            // 2. Loose MP3s at root -> must remain 2 separate books
            DriveScannedNode("loose_1", rootId, "StandaloneA.mp3", "StandaloneA.mp3", ScannedNodeKind.AUDIO_OTHER, 50_000L),
            DriveScannedNode("loose_2", rootId, "StandaloneB.mp3", "StandaloneB.mp3", ScannedNodeKind.AUDIO_OTHER, 60_000L),

            // 3. Two-level wrapper book (like The Brass Verdict)
            DriveScannedNode("wrap_1", rootId, "Michael Connelly - The Brass Verdict (AUDiOBOOK) (None)", "BrassWrapper", ScannedNodeKind.FOLDER),
            DriveScannedNode("cov_1", "wrap_1", "cover.jpg", "BrassWrapper/cover.jpg", ScannedNodeKind.IMAGE, 49_000L),
            DriveScannedNode("nfo_1", "wrap_1", "book.nfo", "BrassWrapper/book.nfo", ScannedNodeKind.NFO, 3_000L),
            DriveScannedNode("inner_1", "wrap_1", "Connelly, Michael - The Brass Verdict", "BrassWrapper/Inner", ScannedNodeKind.FOLDER),
            DriveScannedNode("t_10", "inner_1", "Track (10 of 69).mp3", "BrassWrapper/Inner/Track (10 of 69).mp3", ScannedNodeKind.AUDIO_OTHER, 6_000L),
            DriveScannedNode("t_2", "inner_1", "Track (02 of 69).mp3", "BrassWrapper/Inner/Track (02 of 69).mp3", ScannedNodeKind.AUDIO_OTHER, 6_000L),

            // 4. Author folder with 2 distinct books (one of which has CD 1 & CD 2 subfolders!)
            DriveScannedNode("author_dir", rootId, "Stephen King", "Stephen King", ScannedNodeKind.FOLDER),
            DriveScannedNode("book_shining", "author_dir", "The Shining", "Stephen King/The Shining", ScannedNodeKind.FOLDER),
            DriveScannedNode("sh_cd2", "book_shining", "CD 2", "Stephen King/The Shining/CD 2", ScannedNodeKind.FOLDER),
            DriveScannedNode("sh_cd1", "book_shining", "CD 1", "Stephen King/The Shining/CD 1", ScannedNodeKind.FOLDER),
            DriveScannedNode("sh_2", "sh_cd2", "01.mp3", "Stephen King/The Shining/CD 2/01.mp3", ScannedNodeKind.AUDIO_OTHER, 9_000L),
            DriveScannedNode("sh_1", "sh_cd1", "01.mp3", "Stephen King/The Shining/CD 1/01.mp3", ScannedNodeKind.AUDIO_OTHER, 8_000L),

            DriveScannedNode("book_misery", "author_dir", "Misery", "Stephen King/Misery", ScannedNodeKind.FOLDER),
            DriveScannedNode("mi_1", "book_misery", "Part1.m4a", "Stephen King/Misery/Part1.m4a", ScannedNodeKind.AUDIO_OTHER, 12_000L)
        )

        val result = BookFolderClusterer.cluster(rootId, nodes)

        assertEquals(1, result.standaloneM4bFiles.size)
        assertEquals("m4b_1", result.standaloneM4bFiles.first().id)

        // Expect: StandaloneA, StandaloneB, BrassVerdict, Misery, The Shining = 5 books
        assertEquals(5, result.multiFormatBooks.size)

        val brass = result.multiFormatBooks.first { it.bookId == "folder:wrap_1" }
        assertEquals(listOf("t_2", "t_10"), brass.audioFiles.map { it.id })
        assertEquals(1, brass.imageFiles.size)
        assertEquals(1, brass.nfoFiles.size)

        val shining = result.multiFormatBooks.first { it.bookId == "folder:book_shining" }
        assertEquals(listOf("sh_1", "sh_2"), shining.audioFiles.map { it.id })
        assertEquals(listOf("Stephen King"), shining.ancestorHintNames)

        val misery = result.multiFormatBooks.first { it.bookId == "folder:book_misery" }
        assertEquals(listOf("mi_1"), misery.audioFiles.map { it.id })
    }

    @Test
    fun `nfo and path heuristics extract clean author, title, narrator, and synopsis`() {
        val sampleNfo = """
            *******************************************************************************
               Title.............: The Brass Verdict
               Author............: Connelly, Michael
               Narrator..........: Peter Giles
               Store URL.........: https://example.com/item/12345
            *******************************************************************************
                                               Description
            *******************************************************************************
            Defense attorney Mickey Haller and Detective Harry Bosch investigate a Hollywood murder.
            *******************************************************************************
        """.trimIndent().toByteArray(StandardCharsets.UTF_8)

        val nfo = SidecarAndPathHeuristics.parseNfoBestEffort(sampleNfo)
        assertEquals("The Brass Verdict", nfo.title)
        assertEquals("Michael Connelly", nfo.author)
        assertEquals("Peter Giles", nfo.narrator)
        assertTrue(nfo.description!!.contains("Mickey Haller"))

        val inferred = SidecarAndPathHeuristics.inferFromFolderAndFileNames(
            folderHierarchyNames = listOf(
                "Michael Connelly - The Drop (AUDiOBOOK) (2011)",
                "Connelly, Michael - The Drop"
            ),
            ancestorHintNames = emptyList(),
            fileNames = listOf("TheDropUnabridgedPart1.mp3")
        )
        assertEquals("The Drop", inferred.title)
        assertEquals("Michael Connelly", inferred.author)
    }

    @Test
    fun `mp3 parser extracts ID3v2_3 tags and CBR duration`() = runTest {
        val out = ByteArrayOutputStream()
        // Build minimal ID3v2.3 header with TALB="The Reversal", TPE1="Michael Connelly", TCOM="Peter Giles"
        val frames = ByteArrayOutputStream()
        fun writeId3v23TextFrame(id: String, value: String) {
            val payload = byteArrayOf(3) + value.toByteArray(StandardCharsets.UTF_8)
            frames.write(id.toByteArray(StandardCharsets.ISO_8859_1))
            val sz = payload.size
            frames.write(byteArrayOf(((sz shr 24) and 0xFF).toByte(), ((sz shr 16) and 0xFF).toByte(), ((sz shr 8) and 0xFF).toByte(), (sz and 0xFF).toByte()))
            frames.write(byteArrayOf(0, 0))
            frames.write(payload)
        }
        writeId3v23TextFrame("TALB", "The Reversal")
        writeId3v23TextFrame("TPE1", "Michael Connelly")
        writeId3v23TextFrame("TCOM", "Peter Giles")

        val frameBytes = frames.toByteArray()
        val synchSize = frameBytes.size
        out.write("ID3".toByteArray(StandardCharsets.ISO_8859_1))
        out.write(byteArrayOf(3, 0, 0))
        out.write(
            byteArrayOf(
                ((synchSize shr 21) and 0x7F).toByte(),
                ((synchSize shr 14) and 0x7F).toByte(),
                ((synchSize shr 7) and 0x7F).toByte(),
                (synchSize and 0x7F).toByte()
            )
        )
        out.write(frameBytes)

        // Append two valid MPEG1 Layer3 128kbps 44.1kHz frames (FF FB 90 00, frame length = 417 bytes) + simulate 160,000 audio bytes (= 10,000 ms at 128 kbps)
        val firstFrame = ByteArray(417)
        firstFrame[0] = 0xFF.toByte()
        firstFrame[1] = 0xFB.toByte()
        firstFrame[2] = 0x90.toByte()
        firstFrame[3] = 0x00
        out.write(firstFrame)
        out.write(firstFrame)

        val headerBytes = out.toByteArray()
        val simulatedTotalSize = (10 + synchSize) + 160_000L // 160,000 bytes @ 128 kbps = 10,000 ms

        val fakeSource = object : ByteRangeSource {
            override val totalSize: Long = simulatedTotalSize
            override suspend fun readRange(offset: Long, length: Int): ByteArray {
                if (offset >= headerBytes.size) return ByteArray(length.coerceAtMost(128))
                val end = (offset.toInt() + length).coerceAtMost(headerBytes.size)
                return headerBytes.copyOfRange(offset.toInt(), end)
            }
        }

        val parsed = Mp3MetadataParser.parse(fakeSource, includeCoverArt = false, allowId3v1TailRead = false)
        assertEquals("The Reversal", parsed.album)
        assertEquals("Michael Connelly", parsed.author)
        assertEquals("Peter Giles", parsed.narrator)
        assertEquals(10_000L, parsed.durationMs)
    }

    @Test
    fun `toggling FILE and DURATION chapter modes reslices chapters while preserving absolute positionMs`() {
        val ninetyMinsMs = 90 * 60_000L
        val twoPartBook = AudiobookEntry(
            id = "folder:drop",
            fileName = "The Drop",
            relativePath = "The Drop",
            title = "The Drop",
            author = "Michael Connelly",
            durationMs = ninetyMinsMs * 2,
            tracks = listOf(
                AudioTrackFile("f1", "Part1.mp3", "The Drop/Part1.mp3", 50_000_000L, ninetyMinsMs),
                AudioTrackFile("f2", "Part2.mp3", "The Drop/Part2.mp3", 50_000_000L, ninetyMinsMs)
            ),
            baseTitle = "The Drop",
            baseAuthor = "Michael Connelly",
            baseMetadataStatus = MetadataSourceStatus.GENERATED,
            defaultChapterMode = ChapterSegmentationMode.FILE
        )

        // 1. Default FILE mode: 2 chapters of 90m each
        val asFile = MultiFormatBookFacade.applyOverridesAndChapters(twoPartBook, emptyMap(), 30)
        assertEquals(MetadataSourceStatus.GENERATED, asFile.metadataStatus)
        assertEquals(2, asFile.chapters.size)

        // 2. Override to DURATION mode with 30m Settings -> 6 chapters of 30m each
        val ovDuration = mapOf(
            "folder:drop" to BookMetadataOverride(
                bookId = "folder:drop",
                title = "The Drop (Unabridged)",
                author = "Michael Connelly",
                narrator = "Len Cariou",
                chapterMode = ChapterSegmentationMode.DURATION,
                updatedAtEpochMs = 100L
            )
        )
        val as30m = MultiFormatBookFacade.applyOverridesAndChapters(twoPartBook, ovDuration, 30)
        assertEquals(MetadataSourceStatus.EDITED, as30m.metadataStatus)
        assertEquals("The Drop (Unabridged)", as30m.title)
        assertEquals("Len Cariou", as30m.narrator)
        assertEquals(6, as30m.chapters.size)

        // 3. Listener is at 105 minutes elapsed (15 minutes into File 2):
        val listenerAbsolutePosMs = 105 * 60_000L
        assertEquals(1, asFile.chapterAt(listenerAbsolutePosMs)!!.index) // File 2 in FILE mode
        assertEquals(3, as30m.chapterAt(listenerAbsolutePosMs)!!.index)  // Chapter 4 (90m..120m) in 30m mode

        // 4. Changing Settings to 45m slices into 4 chapters without altering listenerAbsolutePosMs
        val as45m = MultiFormatBookFacade.applyOverridesAndChapters(twoPartBook, ovDuration, 45)
        assertEquals(4, as45m.chapters.size)
        assertEquals(2, as45m.chapterAt(listenerAbsolutePosMs)!!.index)  // Chapter 3 (90m..135m) in 45m mode

        // 5. BookTimelineMapper maps 105m -> (trackIndex = 1, trackPositionMs = 15m) and back to 105m
        val seekTarget = BookTimelineMapper.resolvePlayerSeekTarget(as30m, listenerAbsolutePosMs)
        assertEquals(1, seekTarget.mediaItemIndex)
        assertEquals(15 * 60_000L, seekTarget.trackPositionMs)
        assertEquals(
            listenerAbsolutePosMs,
            BookTimelineMapper.computeAbsoluteBookPositionMs(as30m, seekTarget.mediaItemIndex, seekTarget.trackPositionMs)
        )
    }

    @Test
    fun `cluster handles prefixed Disc subfolders, flat multi-book series dumps, and M4B sibling covers`() {
        val rootId = "root_2"
        val nodes = listOf(
            // 1. Alan Bennett style: "<Book Title> - Disc 1" and "<Book Title> - Disc 2"
            DriveScannedNode("ab_root", rootId, "Alan Bennett - The Laying On Of Hands (AUDiOBOOK)", "AB", ScannedNodeKind.FOLDER),
            DriveScannedNode("ab_d1", "ab_root", "The Laying On Of Hands - Disc 1", "AB/D1", ScannedNodeKind.FOLDER),
            DriveScannedNode("ab_d2", "ab_root", "The Laying on of Hands - Disc 2", "AB/D2", ScannedNodeKind.FOLDER),
            DriveScannedNode("ab_t1", "ab_d1", "01 - 'I just thought.' said Carl.mp3", "AB/D1/01.mp3", ScannedNodeKind.AUDIO_OTHER, 5_000L),
            DriveScannedNode("ab_t2", "ab_d1", "02 - Next Scene.mp3", "AB/D1/02.mp3", ScannedNodeKind.AUDIO_OTHER, 5_000L),
            DriveScannedNode("ab_t3", "ab_d2", "01 - Part Two Opening.mp3", "AB/D2/01.mp3", ScannedNodeKind.AUDIO_OTHER, 5_000L),

            // 2. Ace Atkins style: parent folder has 3 distinct books dumped flat + 2 child book subfolders
            DriveScannedNode("ace_root", rootId, "Ace Atkins - Spenser Series", "Ace", ScannedNodeKind.FOLDER),
            DriveScannedNode("ace_sub47", "ace_root", "Ace Atkins (2019) Spenser 47", "Ace/S47", ScannedNodeKind.FOLDER),
            DriveScannedNode("s47_1", "ace_sub47", "001 Angel Eyes.mp3", "Ace/S47/001.mp3", ScannedNodeKind.AUDIO_OTHER, 4_000L),
            DriveScannedNode("ace_sub48", "ace_root", "Ace Atkins (2021) Spenser 48", "Ace/S48", ScannedNodeKind.FOLDER),
            DriveScannedNode("s48_1", "ace_sub48", "001 Someone to Watch.mp3", "Ace/S48/001.mp3", ScannedNodeKind.AUDIO_OTHER, 4_000L),
            // Flat Book A (leading numbered 01..02)
            DriveScannedNode("hp_1", "ace_root", "01 Hot Property.mp3", "Ace/01 Hot Property.mp3", ScannedNodeKind.AUDIO_OTHER, 3_000L),
            DriveScannedNode("hp_2", "ace_root", "02 Chapter One.mp3", "Ace/02 Chapter One.mp3", ScannedNodeKind.AUDIO_OTHER, 3_000L),
            DriveScannedNode("hp_jpg", "ace_root", "Hot Property.jpg", "Ace/Hot Property.jpg", ScannedNodeKind.IMAGE, 30_000L),
            // Flat Book B ("Broken Trust - 01..02")
            DriveScannedNode("bt_1", "ace_root", "Broken Trust - 01.mp3", "Ace/Broken Trust - 01.mp3", ScannedNodeKind.AUDIO_OTHER, 3_000L),
            DriveScannedNode("bt_2", "ace_root", "Broken Trust - 02.mp3", "Ace/Broken Trust - 02.mp3", ScannedNodeKind.AUDIO_OTHER, 3_000L),
            DriveScannedNode("bt_jpg", "ace_root", "Broken Trust.jpg", "Ace/Broken Trust.jpg", ScannedNodeKind.IMAGE, 32_000L),
            // Flat Book C ("SlowBurn01..02")
            DriveScannedNode("sb_1", "ace_root", "SlowBurn01.mp3", "Ace/SlowBurn01.mp3", ScannedNodeKind.AUDIO_OTHER, 3_000L),
            DriveScannedNode("sb_2", "ace_root", "SlowBurn02.mp3", "Ace/SlowBurn02.mp3", ScannedNodeKind.AUDIO_OTHER, 3_000L),

            // 3. M4B wrapped in single-book folder with sibling cover.jpg
            DriveScannedNode("m4b_dir", rootId, "Shunmyo Masuno - How to Let Things Go", "Masuno", ScannedNodeKind.FOLDER),
            DriveScannedNode("m4b_cov", "m4b_dir", "cover.jpg", "Masuno/cover.jpg", ScannedNodeKind.IMAGE, 17_000L),
            DriveScannedNode("m4b_file", "m4b_dir", "How_to_Let_Things_Go_A.m4b", "Masuno/How_to_Let_Things_Go_A.m4b", ScannedNodeKind.AUDIO_M4B, 140_000_000L)
        )

        val clustered = BookFolderClusterer.cluster(rootId, nodes)

        // M4B gets its folder context with cover.jpg
        assertEquals(1, clustered.standaloneM4bFiles.size)
        val m4bCtx = clustered.m4bFolderContexts["m4b_file"]
        assertNotNull(m4bCtx)
        assertEquals(1, m4bCtx!!.imageFiles.size)
        assertEquals("m4b_cov", m4bCtx.imageFiles.first().id)

        // Alan Bennett merges Disc 1 + Disc 2 into 1 book (3 tracks)
        val alanBooks = clustered.multiFormatBooks.filter { it.primaryFolderId == "ab_root" }
        assertEquals(1, alanBooks.size)
        assertEquals(3, alanBooks.first().audioFiles.size)

        // Ace Atkins yields 3 flat books + 2 subfolder books = 5 books (never swallowing Spenser 47/48!)
        val aceBooks = clustered.multiFormatBooks.filter { it.bookId != "folder:ab_root" }
        assertEquals(5, aceBooks.size)
        val brokenTrust = aceBooks.first { it.displayFolderName.contains("Broken Trust") }
        assertEquals(2, brokenTrust.audioFiles.size)
        assertEquals(listOf("bt_jpg"), brokenTrust.imageFiles.map { it.id })
    }

    @Test
    fun `dot and underscore scene names and large ID3v2 with CHAP frames parse cleanly`() = runTest {
        val sceneGuess = SidecarAndPathHeuristics.inferFromFolderAndFileNames(
            folderHierarchyNames = listOf("Clive.Cussler.-.Dirk.Pitt.25.-.Celtic.Empire.2019.Scott.Brick.M4A.64k.-53Life"),
            ancestorHintNames = emptyList(),
            fileNames = listOf("Clive_Cussler_-_Dirk_Pitt_25_-_Celtic_Empire_(2019)_{Scott_Brick}_[M4A_64k]-53Life.m4a")
        )
        assertEquals("Clive Cussler", sceneGuess.author)
        assertEquals("Scott Brick", sceneGuess.narrator)
        assertTrue(sceneGuess.title.contains("Celtic Empire"))

        // Build a synthetic > 600 KB ID3v2.4 tag where a 600 KB dummy frame comes BEFORE TIT2 and 2 CHAP frames!
        val frames = ByteArrayOutputStream()
        fun synchsafe4(sz: Int): ByteArray = byteArrayOf(
            ((sz shr 21) and 0x7F).toByte(),
            ((sz shr 14) and 0x7F).toByte(),
            ((sz shr 7) and 0x7F).toByte(),
            (sz and 0x7F).toByte()
        )
        fun writeV24Frame(id: String, payload: ByteArray) {
            frames.write(id.toByteArray(StandardCharsets.ISO_8859_1))
            frames.write(synchsafe4(payload.size))
            frames.write(byteArrayOf(0, 0))
            frames.write(payload)
        }
        fun buildChapPayload(elemId: String, startMs: Int, endMs: Int, title: String): ByteArray {
            val b = ByteArrayOutputStream()
            b.write(elemId.toByteArray(StandardCharsets.ISO_8859_1))
            b.write(0)
            for (v in intArrayOf(startMs, endMs, -1, -1)) {
                b.write(byteArrayOf(((v shr 24) and 0xFF).toByte(), ((v shr 16) and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte(), (v and 0xFF).toByte()))
            }
            val tit2Payload = byteArrayOf(3) + title.toByteArray(StandardCharsets.UTF_8)
            b.write("TIT2".toByteArray(StandardCharsets.ISO_8859_1))
            b.write(synchsafe4(tit2Payload.size))
            b.write(byteArrayOf(0, 0))
            b.write(tit2Payload)
            return b.toByteArray()
        }

        // 600 KB binary frame BEFORE text & CHAP frames
        writeV24Frame("PRIV", ByteArray(600 * 1024))
        writeV24Frame("TALB", byteArrayOf(3) + "Frankenstein".toByteArray(StandardCharsets.UTF_8))
        writeV24Frame("TPE1", byteArrayOf(3) + "Mary Shelley".toByteArray(StandardCharsets.UTF_8))
        writeV24Frame("CHAP", buildChapPayload("ch0", 0, 300_000, "Letters"))
        writeV24Frame("CHAP", buildChapPayload("ch1", 300_000, 600_000, "Chapter 1"))

        val frameBytes = frames.toByteArray()
        val fullMp3 = ByteArrayOutputStream()
        fullMp3.write("ID3".toByteArray(StandardCharsets.ISO_8859_1))
        fullMp3.write(byteArrayOf(4, 0, 0))
        fullMp3.write(synchsafe4(frameBytes.size))
        fullMp3.write(frameBytes)

        val mp3Frame = ByteArray(417).apply {
            this[0] = 0xFF.toByte()
            this[1] = 0xFB.toByte()
            this[2] = 0x90.toByte()
        }
        fullMp3.write(mp3Frame)
        fullMp3.write(mp3Frame)
        val raw = fullMp3.toByteArray()

        val src = object : ByteRangeSource {
            override val totalSize: Long = (10 + frameBytes.size) + 9_600_000L // 600,000 ms @ 128kbps
            override suspend fun readRange(offset: Long, length: Int): ByteArray {
                if (offset >= raw.size) return ByteArray(0)
                val end = (offset.toInt() + length).coerceAtMost(raw.size)
                return raw.copyOfRange(offset.toInt(), end)
            }
        }

        val parsed = Mp3MetadataParser.parse(src, includeCoverArt = false, allowId3v1TailRead = false)
        assertEquals("Frankenstein", parsed.album)
        assertEquals("Mary Shelley", parsed.author)
        assertEquals(600_000L, parsed.durationMs)
        assertEquals(2, parsed.chapters.size)
        assertEquals("Letters", parsed.chapters[0].title)
        assertEquals("Chapter 1", parsed.chapters[1].title)
    }

    @Test
    fun `live local smoke test against G_My_Drive_Audiobooks2 if present`() = runTest {
        val dir = File("G:/My Drive/Audiobooks2")
        assumeTrue(dir.exists() && dir.isDirectory)

        val nodes = mutableListOf<DriveScannedNode>()
        fun walk(folder: File, parentId: String, prefix: String) {
            val children = folder.listFiles() ?: return
            for (child in children) {
                val rel = if (prefix.isEmpty()) child.name else "$prefix/${child.name}"
                if (child.isDirectory) {
                    val fid = child.absolutePath
                    nodes += DriveScannedNode(fid, parentId, child.name, rel, ScannedNodeKind.FOLDER)
                    walk(child, fid, rel)
                } else {
                    val kind = BookFolderClusterer.classifyFileName(child.name) ?: continue
                    nodes += DriveScannedNode(
                        id = child.absolutePath,
                        parentFolderId = parentId,
                        name = child.name,
                        relativePath = rel,
                        kind = kind,
                        sizeBytes = child.length()
                    )
                }
            }
        }
        walk(dir, "root_audiobooks2", "")

        val clustered = BookFolderClusterer.cluster("root_audiobooks2", nodes)
        // 8 M4Bs + 32 playable non-M4B books (24 single/folder books + 10 Ace Atkins Spenser books - 2 non-audio zip/empty folders = 40 total playable books!)
        assertEquals(8, clustered.standaloneM4bFiles.size)
        assertEquals(33, clustered.multiFormatBooks.size)

        // Verify Alan Bennett merged Disc 1 + Disc 2 into 1 book of 20 tracks
        val alan = clustered.multiFormatBooks.first { it.displayFolderName.contains("Alan Bennett") }
        assertEquals(20, alan.audioFiles.size)

        // Verify Frankenstein MP3 embedded CHAP chapters parse cleanly from real disk file
        val frankNode = clustered.multiFormatBooks
            .first { it.displayFolderName.contains("Mary.Shelley") }
            .audioFiles.first()
        val frankParsed = Mp3MetadataParser.parse(FileByteRangeSource(File(frankNode.id)), includeCoverArt = false)
        assertEquals(6, frankParsed.chapters.size)
        assertTrue(frankParsed.durationMs > 3_600_000L)

        // Verify Clive Cussler M4A parses embedded chapters & duration cleanly via M4bMetadataParser
        val cusslerNode = clustered.multiFormatBooks
            .first { it.displayFolderName.contains("Clive.Cussler") }
            .audioFiles.first()
        val cusslerParsed = M4bMetadataParser.parse(FileByteRangeSource(File(cusslerNode.id)), cusslerNode.name)
        assertTrue(cusslerParsed.durationMs > 3_600_000L)
        assertTrue(cusslerParsed.chapters.size >= 2)

        // Verify Hot Property MP3 ignores "fre:ac" encoder COMM and extracts clean HTML-stripped synopsis
        val hotPropFile = File(dir, "Ace Atkins - Robert B Parkers Spenser Novel series (AUDiOBOOK) (VielBiern)/01 Robert B. Parker’s Hot Property.mp3")
        if (hotPropFile.exists()) {
            val hpParsed = Mp3MetadataParser.parse(FileByteRangeSource(hotPropFile), includeCoverArt = false)
            assertNotNull(hpParsed.description)
            assertTrue(hpParsed.description!!.contains("Boston snowstorm"))
            assertTrue(!hpParsed.description!!.contains("<b>"))
        }

        // Regression test for Layla Frost - Broken and all 8 M4Bs through the placeholder -> classify -> project pipeline
        for (m4bNode in clustered.standaloneM4bFiles) {
            val fb = M4bMetadataParser.fallbackFromFileName(m4bNode.name)
            // 1. Simulate Step 2A unindexed placeholder projected via applyOverridesAndChapters
            val placeholder = MultiFormatBookFacade.applyOverridesAndChapters(
                rawEntry = AudiobookEntry(
                    id = m4bNode.id,
                    fileName = m4bNode.name,
                    relativePath = m4bNode.relativePath,
                    title = fb.title ?: m4bNode.name,
                    author = fb.author ?: "Unknown Author",
                    sizeBytes = m4bNode.sizeBytes,
                    isMetadataLoaded = false
                ),
                overrides = emptyMap(),
                generatedChapterMinutes = 30
            )
            // 2. Parse actual M4B tags and classify + re-project
            val parsedM4b = M4bMetadataParser.parse(FileByteRangeSource(File(m4bNode.id)), m4bNode.name)
            val hadEmbedded = !parsedM4b.title.isNullOrBlank() &&
                !parsedM4b.author.isNullOrBlank() &&
                !parsedM4b.author.equals("Unknown Author", ignoreCase = true)
            val classified = MultiFormatBookFacade.classifyParsedM4bEntry(
                entry = placeholder.copy(
                    title = parsedM4b.title ?: placeholder.title,
                    author = parsedM4b.author ?: placeholder.author,
                    narrator = parsedM4b.narrator.orEmpty(),
                    description = parsedM4b.description.orEmpty(),
                    durationMs = parsedM4b.durationMs,
                    chapters = parsedM4b.chapters,
                    embeddedChapters = parsedM4b.chapters,
                    isMetadataLoaded = true
                ),
                hadEmbeddedTitleAndAuthor = hadEmbedded
            )
            val projected = MultiFormatBookFacade.applyOverridesAndChapters(
                rawEntry = classified,
                overrides = emptyMap(),
                generatedChapterMinutes = 30
            )
            assertTrue("Expected positive duration for ${m4bNode.name}", projected.durationMs > 60_000L)
            if (m4bNode.name.contains("Broken")) {
                assertEquals("Broken - The Four, Book 3", projected.title)
                assertTrue(projected.author.contains("Layla Frost"))
                assertTrue(!projected.description.contains("<p>"))
            }
        }
    }

    @Test
    fun `m3u and m3u8 playlists authoritatively define book membership, unnumbered order, and EXTINF hints`() {
        val rootId = "root_m3u"
        val nodes = listOf(
            // Folder 1: Single book with unnumbered tracks that would sort wrong alphabetically + stray sample.mp3
            DriveScannedNode("f_novel", rootId, "Jane Doe - Nightfall", "Nightfall", ScannedNodeKind.FOLDER),
            DriveScannedNode("pl_1", "f_novel", "Nightfall.m3u", "Nightfall/Nightfall.m3u", ScannedNodeKind.PLAYLIST_M3U, 200L),
            DriveScannedNode("tr_ep", "f_novel", "Epilogue.mp3", "Nightfall/Epilogue.mp3", ScannedNodeKind.AUDIO_OTHER, 3_000L),
            DriveScannedNode("tr_mid", "f_novel", "Middle_Act.mp3", "Nightfall/Middle_Act.mp3", ScannedNodeKind.AUDIO_OTHER, 9_000L),
            DriveScannedNode("tr_pro", "f_novel", "Prologue.mp3", "Nightfall/Prologue.mp3", ScannedNodeKind.AUDIO_OTHER, 4_000L),
            DriveScannedNode("tr_junk", "f_novel", "promo_sample.mp3", "Nightfall/promo_sample.mp3", ScannedNodeKind.AUDIO_OTHER, 500L),

            // Folder 2: Shared folder containing two separate .m3u8 playlists defining two books
            DriveScannedNode("f_shared", rootId, "Shared Collection", "Shared", ScannedNodeKind.FOLDER),
            DriveScannedNode("pl_a", "f_shared", "Book Alpha.m3u8", "Shared/Book Alpha.m3u8", ScannedNodeKind.PLAYLIST_M3U, 120L),
            DriveScannedNode("pl_b", "f_shared", "Book Beta.m3u8", "Shared/Book Beta.m3u8", ScannedNodeKind.PLAYLIST_M3U, 120L),
            DriveScannedNode("a_2", "f_shared", "omega.mp3", "Shared/omega.mp3", ScannedNodeKind.AUDIO_OTHER, 5_000L),
            DriveScannedNode("a_1", "f_shared", "alpha_intro.mp3", "Shared/alpha_intro.mp3", ScannedNodeKind.AUDIO_OTHER, 5_000L),
            DriveScannedNode("b_1", "f_shared", "beta_one.mp3", "Shared/beta_one.mp3", ScannedNodeKind.AUDIO_OTHER, 6_000L)
        )

        val m3u1Text = """
            #EXTM3U
            #EXTINF:420,Opening Prologue
            Prologue.mp3
            #EXTINF:905,The Middle Act
            Middle_Act.mp3
            #EXTINF:310,Final Epilogue
            Epilogue.mp3
        """.trimIndent().toByteArray(StandardCharsets.UTF_8)

        val m3uAText = "alpha_intro.mp3\nomega.mp3\n".toByteArray(StandardCharsets.UTF_8)
        val m3uBText = "beta_one.mp3\n".toByteArray(StandardCharsets.UTF_8)

        val playlists = mapOf(
            "pl_1" to M3uPlaylistParser.parse("pl_1", m3u1Text, isM3u8Extension = false),
            "pl_a" to M3uPlaylistParser.parse("pl_a", m3uAText, isM3u8Extension = true),
            "pl_b" to M3uPlaylistParser.parse("pl_b", m3uBText, isM3u8Extension = true)
        )

        val result = BookFolderClusterer.cluster(rootId, nodes, playlists)
        assertEquals(3, result.multiFormatBooks.size)

        val nightfall = result.multiFormatBooks.first { it.bookId == "folder:f_novel" }
        // Exact M3U order (Prologue -> Middle_Act -> Epilogue) and unlisted promo_sample.mp3 excluded!
        assertEquals(listOf("tr_pro", "tr_mid", "tr_ep"), nightfall.audioFiles.map { it.id })
        assertEquals(420_000L, nightfall.m3uTrackHints["tr_pro"]?.durationMs)
        assertEquals("Opening Prologue", nightfall.m3uTrackHints["tr_pro"]?.title)

        val alpha = result.multiFormatBooks.first { it.bookId == "m3u:pl_a" }
        assertEquals(listOf("a_1", "a_2"), alpha.audioFiles.map { it.id })

        val beta = result.multiFormatBooks.first { it.bookId == "m3u:pl_b" }
        assertEquals(listOf("b_1"), beta.audioFiles.map { it.id })
    }
}
