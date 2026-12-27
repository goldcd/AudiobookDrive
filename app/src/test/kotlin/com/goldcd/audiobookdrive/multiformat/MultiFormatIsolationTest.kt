package com.goldcd.audiobookdrive.multiformat

import com.goldcd.audiobookdrive.m4b.ByteRangeSource
import com.goldcd.audiobookdrive.model.AudioTrackFile
import com.goldcd.audiobookdrive.model.AudiobookEntry
import com.goldcd.audiobookdrive.model.BookMetadataOverride
import com.goldcd.audiobookdrive.model.ChapterSegmentationMode
import com.goldcd.audiobookdrive.model.MetadataSourceStatus
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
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
}
