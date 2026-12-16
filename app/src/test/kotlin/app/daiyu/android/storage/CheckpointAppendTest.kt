package app.daiyu.android.storage

import app.daiyu.android.domain.*
import app.daiyu.android.domain.runtime.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CheckpointAppendTest {
    private val process = "test-process"
    private val limit = RunCheckpointCodec.MAX_BYTES - RunCheckpointCodec.RECOVERY_RESERVE
    private fun runFor(i: Int, revision: Long) = RunCheckpoint(
        Message(MessageId("m$i"), ConversationId("c$i"), RunId("r$i"), "assistant", emptyList(), RunStatus.RUNNING),
        emptyList(), ExecutionPhase.BOUNDARY, owner = "owner-$i", revision = revision,
    )
    private fun proof(cache: RuntimeCheckpointReuse, run: RunCheckpoint, equal: Boolean = true) =
        RuntimeCheckpointStamp.of(run, process).let { it to cache.preservation(it, equal) }

    @Test fun suffixMatchesIndependentEncodingAndMismatchesDoNotMutateProofs() {
        val writer = CheckpointJsonWriter()
        val long = "X".repeat(2_300_000)
        fun root(prefix: String, text: String) = JSONObject().put("history", prefix).put("message", text)
        val first = root(long, "first".repeat(200))
        val old = writer.writeCheckpointUtf8(first, limit, true)
        val backup = old.copyOf()
        val cache = RuntimeCheckpointReuse(old.size)
        val current = runFor(0, 1)
        val next = current.copy(revision = 2)
        cache.committed(current, process, old)
        assertNull(cache.appendCandidate(next.copy(owner = "different"), process))
        assertNull(cache.appendCandidate(next.copy(revision = 3), process))
        assertNull(cache.appendCandidate(next.copy(phase = ExecutionPhase.TERMINAL), process))
        assertNull(cache.appendCandidate(next, "new-lease"))
        val previous = checkNotNull(cache.appendCandidate(next, process))
        val changed = root(long, "\n\"\\</中🙂\u0000")
        val exact = CheckpointJsonWriter().writeCheckpointUtf8(changed, limit, true)
        val bad = writer.stageAppend(changed, limit, previous)
        assertTrue(bad.staged)
        assertArrayEquals(backup, old)
        val independent = bad.finish(cache, proof(cache, current, false))
        assertNotSame(old, independent)
        assertArrayEquals(exact, independent)
        for (input in listOf(root("Z" + long.drop(1), "new"), root(long, "z".repeat(190_000)))) {
            val fallback = writer.stageAppend(input, limit, previous)
            assertFalse(fallback.staged)
            assertArrayEquals(CheckpointJsonWriter().writeCheckpointUtf8(input, limit, true),
                fallback.finish(cache, proof(cache, current)))
            assertArrayEquals(backup, old)
        }
        assertTrue(runCatching { writer.stageAppend(changed, 100, old) }.isFailure)
        val result = writer.stageAppend(changed, limit, old)
        assertSame(old, cache.expectedPayload("m0"))
        assertArrayEquals(backup, old)
        assertSame(old, result.finish(cache, proof(cache, current)))
        assertTrue(result.reusedWitness)
        assertArrayEquals(exact, old)
        assertEquals(0, cache.expectedPayload("m0").size)
        assertNull(proof(cache, current).second)
        assertTrue(runCatching { result.finish(cache, null) }.isFailure)
    }

    @Test fun boundaryOffsetsPaddingAndAliasedProofsAreSafe() {
        val base = ByteArray(512 * 1024) { (it * 53 + 1).toByte() }
        val cache = RuntimeCheckpointReuse()
        val a = runFor(1, 1)
        cache.committed(a, process, base)
        cache.committed(runFor(2, 1), process, base)
        val logical = base.size - 4931
        val boundary = logical - CheckpointPayload.TAIL_BYTES
        val old = base.copyOf()
        for (at in listOf(0, 4095, 4096, boundary - 1, boundary, boundary + 1, logical - 1)) {
            val target = base.copyOf()
            target[at] = (target[at] + 1).toByte()
            val builder = CheckpointPayload.Prefix(base, logical)
            var offset = 0
            while (offset < logical) {
                val count = minOf(4096, logical - offset)
                builder.append(target, offset, count)
                offset += count
            }
            val result = builder.complete()
            assertEquals(at >= boundary, result.staged)
            target.fill(32, logical)
            assertArrayEquals(target, result.finish(cache, proof(cache, a)))
            assertFalse(result.reusedWitness)
            assertArrayEquals(old, base)
            assertSame(base, cache.expectedPayload("m1"))
            assertSame(base, cache.expectedPayload("m2"))
        }
        val short = CheckpointPayload.Prefix(base, logical)
        short.append(base, 0, logical - 1)
        assertTrue(runCatching { short.complete() }.isFailure)
        assertTrue(runCatching { short.append(base, 0, 2) }.isFailure)
    }

    /** Two independent leases, identical inputs. Keep the old writer as a control;
     * the synthetic stamp comparison here is NOT a substitute for the SQLite test. */
    @Test fun compareSameProcessMixedCheckpointAppends() {
        val api = Class.forName("com.sun.management.ThreadMXBean")
        val bean = Class.forName("java.lang.management.ManagementFactory").getMethod("getThreadMXBean").invoke(null)
        check(api.getMethod("isThreadAllocatedMemoryEnabled").invoke(bean) == true)
        val read = api.getMethod("getCurrentThreadAllocatedBytes")
        fun used() = (read.invoke(bean) as Long).also { check(it >= 0) }
        val sizes = listOf(7296, 3392, 720, 800)
        val prefixes = sizes.mapIndexed { i, size -> "$i:" + "x".repeat(size * 1024 - 2048) }
        val caches = List(2) { RuntimeCheckpointReuse() }
        val writers = caches.map { CheckpointJsonWriter(checkpointBuffers = it) }
        // The production leases use weak retired buffers. Pin nothing across rounds
        // beyond their own policies. Compare complete, padded outputs every turn.
        repeat(8) { wave ->
            val bytes = LongArray(2)
            val ns = LongArray(2)
            val full = LongArray(2)
            var hits = 0
            for (i in sizes.indices) {
                val next = runFor(i, wave + 1L)
                val body = JSONObject().put("history", prefixes[i]).put("message", "增🙂".repeat(wave + 1))
                val prior = if (wave > 0) runFor(i, wave.toLong()) else null
                for (index in 0..1) {
                    val arm = (index + wave) % 2
                    val cache = caches[arm]
                    val writer = writers[arm]
                    val before = used()
                    val started = System.nanoTime()
                    val candidate = if (arm == 1) cache.appendCandidate(next, process) else null
                    val payload = if (candidate == null) CheckpointPayload(writer.writeCheckpointUtf8(body, limit, true))
                        else writer.stageAppend(body, limit, candidate)
                    val stamp = prior?.let { proof(cache, it) }
                    if (prior != null) checkNotNull(stamp?.second).preserve(next)
                    val output = payload.finish(cache, stamp)
                    check(output.size == sizes[i] * 1024)
                    if (payload.reusedWitness) { check(arm == 1 && i == 0); hits++ }
                    if (!payload.reusedWitness && !writer.reusedPayload) full[arm] += output.size.toLong()
                    cache.committed(next, process, output)
                    ns[arm] += System.nanoTime() - started
                    bytes[arm] += used() - before
                }
                assertArrayEquals(caches[0].expectedPayload(next.message.id.value), caches[1].expectedPayload(next.message.id.value))
            }
            if (wave >= 2) {
                check(hits == 1 && full[0] > full[1] && bytes[0] > bytes[1])
                println("CP_APPEND n=${wave-1} old=${bytes[0]} next=${bytes[1]} full=${full[0]} new_full=${full[1]} " +
                    "old_ns=${ns[0]} new_ns=${ns[1]} hits=$hits")
            }
        }
    }
}
