package app.daiyu.android.storage

import app.daiyu.android.domain.ConversationId
import app.daiyu.android.domain.Message
import app.daiyu.android.domain.MessageId
import app.daiyu.android.domain.RunId
import app.daiyu.android.domain.RunStatus
import app.daiyu.android.domain.runtime.ExecutionPhase
import app.daiyu.android.domain.runtime.RunCheckpoint
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DmrCheckpointTest {
    private fun checkpoint(id: String) = RunCheckpoint(
        Message(MessageId(id), ConversationId("c"), RunId("r"), "assistant", emptyList(), RunStatus.RUNNING),
        emptyList(), ExecutionPhase.BOUNDARY, owner = "owner", revision = 1L,
    )

    @Test fun injectedSamplesStillPauseForThePendingCopyAndResumeOnlyAtABoundary() {
        var used = 0L
        var probes = 0
        val gate = CheckpointCachePressure(1024L) { probes++; used }
        used = gate.stopAt - 20
        assertFalse(gate.inspect(0, boundary = true))
        assertTrue(gate.inspect(20, boundary = false))
        used = gate.stopAt - 127
        assertTrue(gate.inspect(0, boundary = true))
        used--
        assertTrue(gate.inspect(0, boundary = false))
        assertFalse(gate.inspect(0, boundary = true))
        assertEquals(4, probes)
    }

    @Test fun removedPublicationDoesNotReleaseReaderCreditUntilTheLastLoanCloses() {
        // This ledger admits exactly one such optional value. The writer's erase
        // must not allow an overlapping replacement to escape that limit.
        val book = app.daiyu.android.memory.DmrBook(12L * 65536)
        val memory = DmrCheckpoint { bytes, owner ->
            book.cache(app.daiyu.android.memory.DmrArea.CHECKPOINT, bytes, owner)
        }
        val slot = DmrCheckpoint.Slot()
        try {
            assertTrue(slot.admit(memory, 65536L))
            checkNotNull(slot.share()).use {
                slot.close()
                assertFalse(slot.admit(memory, 65536L))
                assertNull(slot.share())
            }
            assertTrue(slot.admit(memory, 65536L))
        } finally { slot.close(); memory.close() }
    }

    @Test fun deniedCopiesLeaveCompletePayloadAndNoReusableWitness() {
        val memory = DmrCheckpoint { _, _ -> null }
        val cache = RuntimeCheckpointReuse().apply { enablePacking(memory) }
        val writer = CheckpointJsonWriter(checkpointBuffers = cache)
        val value = checkpoint("a")
        val tree = JSONObject().put("text", "中🙂</\"\n".repeat(75_000))
        val limit = RunCheckpointCodec.MAX_BYTES
        val reference = CheckpointJsonWriter(maxEntries = 0, retainUtf8Fragments = false)
        try {
            val expected = reference.writeRunningUtf8(tree, limit)
            val raw = writer.writeRunningUtf8(tree, limit)
            assertArrayEquals(expected, raw)
            assertEquals(0L, writer.optionalTextBytes)
            assertNull(LargeCheckpointRecipe.capture(tree, raw.size, writer.paddingBytes, memory))
            assertNull(writer.proposedColumn(JSONArray().put(tree), 1L..limit.toLong()))
            cache.committed(value, "process", raw)
            assertTrue(cache.expectedPayload("a").isEmpty())
            assertNull(cache.preservation(RuntimeCheckpointStamp.of(value, "process"), true))
            assertArrayEquals(expected, raw)
        } finally {
            writer.clear(); cache.clear(); memory.close()
        }
    }

    @Test fun deniedRowAdmissionStillFreezesAndValidatesEveryRead() {
        val message = checkpoint("a").message
        val c = StoredMessageColumns("a", "c", "r", "assistant", "RUNNING", null, "[]", null, "[]", "[]")
        DmrCheckpoint { _, _ -> null }.use { memory ->
            CommitMessageDecodeReuse().use { rows ->
                rows.enablePacking(rotatingRows = true, memory = memory)
                var validations = 0
                repeat(2) {
                    val read = rows.read(c, { message }) { validations++ }
                    assertEquals(message, read)
                    assertNotSame(message, read)
                }
                assertEquals(2, validations)
                assertEquals(2, rows.decodeCount)
                assertEquals(0, rows.retainedEntries)
            }
        }
    }

    @Test fun trimDoesNotMutateTheSurvivingProofOrRelaxItsStamp() {
        val cache = RuntimeCheckpointReuse()
        val first = checkpoint("a")
        val bytes = ByteArray(256 * 1024) { 42 }
        cache.committed(first, "p", bytes)
        cache.committed(checkpoint("b"), "p", bytes.copyOf())
        cache.trimForPressure(1, "a")
        assertSame(bytes, cache.expectedPayload("a"))
        assertTrue(cache.expectedPayload("b").isEmpty())
        val stamp = RuntimeCheckpointStamp.of(first, "p")
        assertNull(cache.preservation(stamp, false))
        assertNull(cache.preservation(stamp.copy(process = "q"), true))
        assertNotNull(cache.preservation(stamp, true))
        cache.trimForPressure(2, "a")
        assertNull(cache.preservation(stamp, true))
        assertTrue(bytes.all { it == 42.toByte() })
    }

    @Test fun streamedRecipeUsesTheSuppliedSlabThroughPaddingAndEscapes() {
        val text = "中🙂</\"\n\u0000".repeat(1000)
        val tree = JSONObject().put("message", JSONArray().put("").put(text).put("tail").put(text))
        val raw = CheckpointJsonWriter().writeRunningUtf8(tree, RunCheckpointCodec.MAX_BYTES)
        val padding = 8201
        val recipe = checkNotNull(LargeCheckpointRecipe.capture(tree, raw.size + padding, padding))
        val plan = checkNotNull(recipe.resolve())
        for (width in listOf(7, 8192, LargeSqlJson.SLAB)) {
            val slab = ByteArray(width)
            val result = ByteArray(plan.size)
            var position = 0
            plan.chunks(slab) { at, length ->
                assertEquals(position, at)
                assertTrue(length in 1..width)
                slab.copyInto(result, at, 0, length)
                position += length
            }
            assertEquals(result.size, position)
            assertArrayEquals(raw + ByteArray(padding) { 32 }, result)
        }
        assertSame(text, tree.getJSONArray("message").getString(1))
    }
}
