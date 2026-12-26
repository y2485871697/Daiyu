package app.daiyu.android.storage

import app.daiyu.android.model.generation.*
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class GenerationAttemptInlineEncodingTest {
    @Test fun inlineOffsetsMatchVersionOneWithInterleavedAndTrailingMetadata() {
        val media = byteArrayOf(0, -1, 42)
        val source = GenerationSource.Inline(media, "图")
        val value = Submission.Completed(listOf(
            GenerationOutput(31, failure = GenerationFailure.HTTP),
            GenerationOutput(7, source),
            GenerationOutput(2, GenerationSource.Remote("u", true)),
            GenerationOutput(0, source),
        ))
        // Independent v1 fixture in index order, including UTF-8 byte lengths.
        val wire = ByteBuffer.allocate(9 + 2 * 19 + 11 + 13).apply {
            putInt(1).put(1).putInt(4)
            fun inlineItem(index: Int) {
                putInt(index).put(1).putInt(3).put("图".toByteArray()).putInt(3).put(media)
            }
            inlineItem(0)
            putInt(2).put(2).putInt(1).put('u'.code.toByte()).put(1)
            inlineItem(7)
            putInt(31).put(3).putInt(4).put("HTTP".toByteArray())
            check(!hasRemaining())
        }.array()
        media.fill(1)
        source.bytes.fill(2)
        val first = GenerationAttemptCodec.encode(value)
        assertArrayEquals(wire, first)
        first.fill(3)
        assertArrayEquals(wire, GenerationAttemptCodec.encode(value))
        assertArrayEquals(byteArrayOf(0, -1, 42), source.bytes)
    }

    @Test fun allSlotsCanBeConsecutiveInlinePayloadsOfDifferentSizes() {
        val data = List(32) { n -> ByteArray(1 + n * 37) { (it xor n).toByte() } }
        val value = Submission.Completed(data.indices.reversed().map {
            GenerationOutput(it, GenerationSource.Inline(data[it], "image/png"))
        })
        val decoded = GenerationAttemptCodec.decode(GenerationAttemptCodec.encode(value)) as Submission.Completed
        assertEquals(data.indices.toList(), decoded.outputs.map { it.index })
        decoded.outputs.forEachIndexed { index, item ->
            assertArrayEquals(data[index], (item.source as GenerationSource.Inline).bytes)
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun emptyInlineStillRejected() {
        GenerationAttemptCodec.encode(Submission.Completed(listOf(
            GenerationOutput(0, GenerationSource.Inline(byteArrayOf(), "image/png")))))
    }
}
