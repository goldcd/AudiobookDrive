package com.goldcd.audiobookdrive.m4b

import com.goldcd.audiobookdrive.data.LibraryRepository
import com.goldcd.audiobookdrive.model.BookPlaybackState
import com.goldcd.audiobookdrive.model.SyncedPlayerState
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class M4bMetadataParserTest {

    @Test
    fun `parses synthetic M4B title, author, narrator, duration, cover art, and Nero chpl chapters`() = runTest {
        val fakeCover = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2, 3, 4)
        val m4bBytes = buildSyntheticM4b(
            title = "The Way of Kings",
            author = "Brandon Sanderson",
            narrator = "Michael Kramer",
            durationSeconds = 3600L,
            cover = fakeCover,
            chapters = listOf(
                0L to "Prelude to the Stormlight Archive",
                420_000L to "Prologue: To Kill",
                1_500_000L to "Chapter 1: Stormblessed"
            )
        )

        val rangeSource = object : ByteRangeSource {
            override val totalSize: Long = m4bBytes.size.toLong()
            override suspend fun readRange(offset: Long, length: Int): ByteArray {
                val end = (offset + length).coerceAtMost(totalSize).toInt()
                return m4bBytes.copyOfRange(offset.toInt(), end)
            }
        }

        val parsed = M4bMetadataParser.parse(rangeSource, "fallback.m4b")
        assertEquals("The Way of Kings", parsed.title)
        assertEquals("Brandon Sanderson", parsed.author)
        assertEquals("Michael Kramer", parsed.narrator)
        assertEquals(3_600_000L, parsed.durationMs)
        assertArrayEquals(fakeCover, parsed.coverBytes)
        assertEquals(3, parsed.chapters.size)
        assertEquals("Prelude to the Stormlight Archive", parsed.chapters[0].title)
        assertEquals(0L, parsed.chapters[0].startMs)
        assertEquals(420_000L, parsed.chapters[0].durationMs)
        assertEquals("Chapter 1: Stormblessed", parsed.chapters[2].title)
        assertEquals(1_500_000L, parsed.chapters[2].startMs)
        assertEquals(2_100_000L, parsed.chapters[2].durationMs)
    }

    @Test
    fun `parses real M4B files read-only from G Drive Audiobooks in minimal range blocks`() = runTest {
        val realDir = File("G:\\My Drive\\Audiobooks")
        assumeTrue("Local G:\\My Drive\\Audiobooks not mounted", realDir.exists() && realDir.isDirectory)

        val sampleFiles = realDir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".m4b", ignoreCase = true) }
            ?.take(6)
            .orEmpty()
        assumeTrue("No .m4b files found", sampleFiles.isNotEmpty())

        for (file in sampleFiles) {
            val cachedSource = CachedByteRangeSource(FileByteRangeSource(file))
            val parsed = M4bMetadataParser.parse(cachedSource, file.name)

            println(
                "REAL M4B: ${file.name} (${file.length() / (1024 * 1024)} MB) -> " +
                    "title='${parsed.title}', author='${parsed.author}', narrator='${parsed.narrator}', " +
                    "durationMin=${parsed.durationMs / 60000}, chapters=${parsed.chapters.size}, " +
                    "coverBytes=${parsed.coverBytes?.size ?: 0}, " +
                    "rangeBlocksFetched=${cachedSource.blocksFetchedCount} (${cachedSource.bytesFetchedTotal / 1024} KB)"
            )

            assertNotNull(parsed.title)
            assertTrue("Expected non-blank title for ${file.name}", !parsed.title.isNullOrBlank())
            assertTrue("Expected non-blank author for ${file.name}", !parsed.author.isNullOrBlank())
            assertTrue("Expected positive duration for ${file.name}", parsed.durationMs > 60_000L)
            assertTrue("Expected chapters for ${file.name}", parsed.chapters.isNotEmpty())
            assertTrue(
                "Expected <= 5 range blocks (<= 640 KB) even for >400 MB M4B, got ${cachedSource.blocksFetchedCount}",
                cachedSource.blocksFetchedCount <= 5
            )
        }
    }

    @Test
    fun `merges per-book listening positions keeping newest timestamp per book`() {
        val phoneA = SyncedPlayerState(
            updatedAtEpochMs = 1000L,
            bookStates = mapOf(
                "book1" to BookPlaybackState("book1", positionMs = 120_000L, lastPlayedEpochMs = 5000L),
                "book2" to BookPlaybackState("book2", positionMs = 30_000L, lastPlayedEpochMs = 2000L)
            )
        )
        val phoneB = SyncedPlayerState(
            updatedAtEpochMs = 6000L,
            bookStates = mapOf(
                "book1" to BookPlaybackState("book1", positionMs = 60_000L, lastPlayedEpochMs = 3000L),
                "book2" to BookPlaybackState("book2", positionMs = 95_000L, lastPlayedEpochMs = 7000L),
                "book3" to BookPlaybackState("book3", positionMs = 15_000L, lastPlayedEpochMs = 4000L)
            )
        )

        val merged = LibraryRepository.mergePlayerStates(phoneA, phoneB)
        assertEquals(120_000L, merged.bookStates["book1"]?.positionMs)
        assertEquals(95_000L, merged.bookStates["book2"]?.positionMs)
        assertEquals(15_000L, merged.bookStates["book3"]?.positionMs)
    }

    private fun buildSyntheticM4b(
        title: String,
        author: String,
        narrator: String,
        durationSeconds: Long,
        cover: ByteArray,
        chapters: List<Pair<Long, String>>
    ): ByteArray {
        val ftyp = box("ftyp", "M4B \u0000\u0000\u0000\u0000M4B mp42".toByteArray(Charsets.ISO_8859_1))

        val mvhdPayload = ByteBuffer.allocate(100).order(ByteOrder.BIG_ENDIAN).apply {
            putInt(0)
            putInt(0)
            putInt(0)
            putInt(1000)
            putInt((durationSeconds * 1000L).toInt())
        }.array()
        val mvhd = box("mvhd", mvhdPayload)

        val ilstPayload = ByteArrayOutputStream().apply {
            write(ilstString("\u00A9nam", title))
            write(ilstString("\u00A9ART", author))
            write(ilstString("\u00A9wrt", narrator))
            write(ilstBytes("covr", 13, cover))
        }.toByteArray()
        val meta = box("meta", ByteArray(4) + box("ilst", ilstPayload))

        val chplPayload = ByteArrayOutputStream().apply {
            write(
                ByteBuffer.allocate(9).order(ByteOrder.BIG_ENDIAN)
                    .put(1.toByte()).put(0).put(0).put(0)
                    .put(0.toByte())
                    .putInt(chapters.size)
                    .array()
            )
            for ((startMs, chapTitle) in chapters) {
                val tb = chapTitle.toByteArray(Charsets.UTF_8)
                write(
                    ByteBuffer.allocate(9).order(ByteOrder.BIG_ENDIAN)
                        .putLong(startMs * 10_000L)
                        .put(tb.size.toByte())
                        .array()
                )
                write(tb)
            }
        }.toByteArray()
        val chpl = box("chpl", chplPayload)

        val udta = box("udta", meta + chpl)
        val moov = box("moov", mvhd + udta)
        return ftyp + moov
    }

    private fun ilstString(fourCc: String, text: String): ByteArray =
        ilstBytes(fourCc, 1, text.toByteArray(Charsets.UTF_8))

    private fun ilstBytes(fourCc: String, typeCode: Int, data: ByteArray): ByteArray {
        val payload = ByteBuffer.allocate(8 + data.size).order(ByteOrder.BIG_ENDIAN)
            .putInt(typeCode).putInt(0).put(data).array()
        return box(fourCc, box("data", payload))
    }

    private fun box(type: String, payload: ByteArray): ByteArray {
        return ByteBuffer.allocate(8 + payload.size).order(ByteOrder.BIG_ENDIAN)
            .putInt(8 + payload.size)
            .put(type.toByteArray(Charsets.ISO_8859_1))
            .put(payload)
            .array()
    }
}
