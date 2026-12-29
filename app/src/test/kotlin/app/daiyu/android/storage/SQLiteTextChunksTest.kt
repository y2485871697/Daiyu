package app.daiyu.android.storage

import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test

class SQLiteTextChunksTest {
    private fun decode(bytes: ByteArray, checks: () -> Unit = {}): Pair<String, List<Long>> {
        val offsets = mutableListOf<Long>()
        val first = bytes.copyOfRange(0, minOf(bytes.size, SQLiteText.CHUNK_BYTES))
        val text = SQLiteText.decodeChunks(bytes.size.toLong(), first, checks) { consumed ->
            offsets += consumed
            bytes.copyOfRange(consumed.toInt(), minOf(bytes.size, consumed.toInt() + SQLiteText.CHUNK_BYTES))
        }
        return text to offsets
    }

    @Test fun smallValuesUseOnlyTheAlreadyReadFirstChunk() {
        for (size in listOf(0, 1, 65535, 65536, 65537, SQLiteText.CHUNK_BYTES - 1, SQLiteText.CHUNK_BYTES)) {
            val text = "a".repeat(size)
            val (actual, offsets) = decode(text.toByteArray())
            assertEquals(text, actual)
            assertEquals(emptyList<Long>(), offsets)
        }
    }

    @Test fun mediumColumnsDecodeExactScalarBoundariesAndRejectBadTails() {
        for (size in listOf(4095, 4096, 4097, 8191, 8192, 8193, 16384, 65535)) {
            for (tail in listOf("ASCII", "\u0000", "é", "数", "🙂", "中🙂é")) {
                val text = "a".repeat(size - tail.toByteArray().size) + tail
                val bytes = text.toByteArray()
                assertEquals(text, decode(bytes).first)
                assertEquals(text, SQLiteText.decodeBoundUtf8(bytes))
            }
            for (tail in listOf(byteArrayOf(0xc0.toByte(), 0x80.toByte()),
                byteArrayOf(0xe2.toByte(), 0x82.toByte()), byteArrayOf(0xff.toByte()))) {
                val bytes = ByteArray(size - tail.size) { 97 } + tail
                assertTrue(runCatching { decode(bytes) }.exceptionOrNull() is java.nio.charset.CharacterCodingException)
                assertTrue(runCatching { SQLiteText.decodeBoundUtf8(bytes) }.exceptionOrNull() is java.nio.charset.CharacterCodingException)
            }
        }
        val boundary = "x".repeat(8191) + "🙂中" + "y".repeat(4096)
        assertEquals(boundary, decode(boundary.toByteArray()).first)
    }

    @Test fun largeValuesNeverReadTheFirstChunkTwiceAndKeepCrossChunkUnicode() {
        val boundaries = listOf(65536, SQLiteText.CHUNK_BYTES)
        for (boundary in boundaries) for (prefix in boundary - 3..boundary + 1) {
            for (suffix in listOf("数🙂e\u0301\u0000", "🙂数e\u0301\u0000")) {
                val text = "x".repeat(prefix) + suffix + "中".repeat(50_000)
                val bytes = text.toByteArray(Charsets.UTF_8)
                val (actual, offsets) = decode(bytes)
                assertEquals(text, actual)
                assertArrayEquals(bytes, actual.toByteArray(Charsets.UTF_8))
                val chunk = SQLiteText.CHUNK_BYTES.toLong()
                assertEquals((chunk until bytes.size.toLong() step chunk).toList(), offsets)
            }
        }
    }

    @Test fun chunkCapacityAccountsForSplitScalarsWithoutReadingTheContinuation() {
        val n = SQLiteText.CHUNK_BYTES
        for (glyph in listOf("é", "数", "🙂")) {
            for (split in 1 until glyph.toByteArray().size) {
                val prefix = "中".repeat((n - split) / 3) + "x".repeat((n - split) % 3)
                val text = prefix + glyph + "abc"
                val bytes = text.toByteArray()
                val units = SQLiteText.chunkCapacity(bytes.size, bytes.copyOf(n)) {}
                assertEquals(text.length, units)
                assertTrue(bytes.size - units > n / 2)
                assertEquals(text to listOf(n.toLong()), decode(bytes))
            }
        }
        assertEquals(n + 1, SQLiteText.chunkCapacity(n + 1, ByteArray(n)) {})
        val broken = ByteArray(n + 1) { 0xff.toByte() }
        assertTrue(runCatching { decode(broken) }.exceptionOrNull() is java.nio.charset.CharacterCodingException)
    }

    @Test fun multiMiBValuesRoundTripAllBytesWithOneLoadPerContinuationChunk() {
        val text = "a".repeat(SQLiteText.CHUNK_BYTES - 1) + "🙂数\u0000" + "数🙂".repeat(340_000) + " \n"
        val bytes = text.toByteArray(Charsets.UTF_8)
        val (actual, offsets) = decode(bytes)
        assertEquals(text, actual)
        assertArrayEquals(bytes, actual.toByteArray(Charsets.UTF_8))
        assertEquals(listOf(1L, 2L, 3L).map { it * SQLiteText.CHUNK_BYTES }, offsets)
        assertEquals(4, 1 + offsets.size)
        val legacyReads = (bytes.size + 65535) / 65536
        assertTrue("loads=${1 + offsets.size}, legacy=$legacyReads", (1 + offsets.size) * 8 <= legacyReads)
    }

    @Test fun shortAndChunkedInputsRejectMalformedUtf8() {
        val malformed = listOf(byteArrayOf(0x80.toByte()), byteArrayOf(0xc0.toByte(), 0xaf.toByte()),
            byteArrayOf(0xed.toByte(), 0xa0.toByte(), 0x80.toByte()),
            byteArrayOf(0xf0.toByte(), 0x9f.toByte(), 0x99.toByte()))
        for (bytes in malformed) for (prefix in listOf(0, 65535, 65536,
            SQLiteText.CHUNK_BYTES - 1, SQLiteText.CHUNK_BYTES)) {
            val failure = runCatching { decode(ByteArray(prefix) { 0x61 } + bytes) }.exceptionOrNull()
            assertTrue("prefix=$prefix: $failure", failure is java.nio.charset.CharacterCodingException)
        }
    }

    @Test fun truncatedFirstAndLaterChunksCannotReturnPartialText() {
        val chunk = SQLiteText.CHUNK_BYTES
        assertTrue(runCatching { SQLiteText.decodeChunks(3, byteArrayOf(1), {}, { error("not read") }) }.isFailure)
        for (last in listOf(byteArrayOf(), byteArrayOf(1, 2))) {
            assertTrue(runCatching { SQLiteText.decodeChunks(chunk + 1L, ByteArray(chunk), {}, { last }) }.isFailure)
        }
        for (size in listOf(chunk - 1, chunk + 1)) {
            assertTrue(runCatching {
                SQLiteText.decodeChunks(3L * chunk, ByteArray(chunk), {}, { ByteArray(size) })
            }.exceptionOrNull() is IllegalStateException)
        }
    }

    @Test fun cancellationIsCheckedBeforeDecodeDuringStreamingAndBeforeReturn() {
        for (size in listOf(1, 65536, 65537, SQLiteText.CHUNK_BYTES,
            SQLiteText.CHUNK_BYTES + 1, 2 * SQLiteText.CHUNK_BYTES + 17)) {
            var checks = 0
            decode(ByteArray(size) { 0x61 }) { checks++ }
            for (cancelAt in setOf(1, checks / 2 + 1, checks)) {
                var current = 0
                val failure = runCatching { decode(ByteArray(size) { 0x61 }) {
                    if (++current == cancelAt) throw CancellationException("cancelled")
                } }.exceptionOrNull()
                assertTrue("size=$size check=$cancelAt", failure is CancellationException)
            }
        }
    }

    @Test fun measuredHistoryUsesOneSlabAndPublishesOnlyExactCompleteBytes() {
        val width = 64 * 1024
        val text = "a".repeat(width - 1) + "🙂\u0000" + "中🙂e\u0301".repeat(180_000) + "   "
        val raw = text.toByteArray()
        var held: ByteArray? = null
        var offset = 0
        fun decode(bytes: ByteArray, limit: Long, short: Boolean = false, cancel: Boolean = false,
            partial: Boolean = false): SQLiteText.Streamed<String> {
            held = null
            offset = 0
            return try {
                SQLiteText.streamHistorySlabs(bytes.size, limit, {
                    if (cancel && offset >= width * 2) throw CancellationException()
                }, { slab, start, count ->
                    if (held != null) assertSame(held, slab)
                    held = slab
                    assertEquals(width, slab.size)
                    assertEquals(offset, start)
                    assertEquals(minOf(width, bytes.size - start), count)
                    bytes.copyInto(slab, 0, start, start + count)
                    offset += count
                    if (short && offset == bytes.size) count - 1 else count
                }) { if (partial) it.read().toChar().toString() else it.readText() }
            } finally { assertTrue(held!!.all { it == 0.toByte() }) }
        }
        val limit = raw.size.toLong()
        val exact = decode(raw, limit)
        assertEquals(text, exact.value)
        assertArrayEquals(raw, exact.witness)
        assertEquals(raw.size, offset)
        val cold = decode(raw, limit - 1)
        assertEquals(text, cold.value)
        assertNull(cold.witness)
        assertTrue(runCatching { decode(raw, limit, short = true) }.exceptionOrNull() is IllegalStateException)
        assertTrue(runCatching { decode(raw, limit, partial = true) }.exceptionOrNull() is IllegalStateException)
        assertTrue(runCatching { decode(raw, limit, cancel = true) }.exceptionOrNull() is CancellationException)
        assertTrue(runCatching { decode(raw + byteArrayOf(-16, -97, -103), limit + 3) }
            .exceptionOrNull() is java.nio.charset.CharacterCodingException)
    }

    @Test fun nativeColumnSlabsKeepExactBoundariesAndCannotReturnAPartialDecode() {
        val firstSize = SQLiteText.CHUNK_BYTES
        val slabSize = 64 * 1024
        val text = "a".repeat(firstSize - 1) + "🙂" + "b".repeat(slabSize - 4) +
            "数" + "\u0000e\u0301中🙂".repeat(12_345)
        val bytes = text.toByteArray()
        val offsets = mutableListOf<Int>()
        var borrowed: ByteArray? = null
        fun decodeColumn(raw: ByteArray, shortAt: Int = -1, cancelAt: Int = -1): String {
            offsets.clear()
            borrowed = null
            return SQLiteText.decodeColumnSlabs(raw.size, raw.copyOf(firstSize), {
                if (offsets.size == cancelAt) throw CancellationException()
            }) { slab, offset, count ->
                assertEquals(slabSize, slab.size)
                if (borrowed != null) assertSame(borrowed, slab)
                borrowed = slab
                offsets.add(offset)
                raw.copyInto(slab, 0, offset, offset + count)
                if (offsets.size == shortAt) count - 1 else count
            }
        }
        val pass = (firstSize until bytes.size step slabSize).toList()
        assertEquals(text, decodeColumn(bytes))
        assertEquals(pass + pass, offsets)
        assertTrue(borrowed!!.all { it == 0.toByte() })
        for (i in listOf(1, pass.size + 1, 2 * pass.size)) {
            assertTrue(runCatching { decodeColumn(bytes, shortAt = i) }.exceptionOrNull() is IllegalStateException)
            assertTrue(borrowed!!.all { it == 0.toByte() })
            assertTrue(runCatching { decodeColumn(bytes, cancelAt = i) }.exceptionOrNull() is CancellationException)
            assertTrue(borrowed!!.all { it == 0.toByte() })
        }
        for (bad in listOf(byteArrayOf(-128), byteArrayOf(-64, -81), byteArrayOf(-19, -96, -128),
            byteArrayOf(-16, -97, -103))) {
            val failure = runCatching { decodeColumn(bytes + bad) }.exceptionOrNull()
            assertTrue("$failure", failure is java.nio.charset.CharacterCodingException)
            assertTrue(borrowed!!.all { it == 0.toByte() })
        }
    }
}
