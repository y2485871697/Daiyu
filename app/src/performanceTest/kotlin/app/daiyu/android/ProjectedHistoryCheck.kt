package app.daiyu.android

import app.daiyu.android.domain.*
import app.daiyu.android.domain.runtime.ExecutionPhase
import app.daiyu.android.domain.runtime.RunCheckpoint
import app.daiyu.android.domain.runtime.RunContextCheckpoint
import app.daiyu.android.storage.PackedSqlBytes
import app.daiyu.android.storage.CheckpointJsonWriter
import app.daiyu.android.storage.RunCheckpointCodec
import app.daiyu.android.storage.RuntimeCheckpointReuse
import org.json.JSONObject
import app.daiyu.android.ui.screens.chat.conversation.pinnedWindow
import app.daiyu.android.ui.screens.chat.conversation.segmentNearViewport

/** Run outside the timed intervals, on the same Android JSON and compression implementation. */
internal object ProjectedHistoryCheck {
    fun verifyLinkedReuse() {
        val pool = RuntimeCheckpointReuse().apply { enablePacking() }
        val writer = CheckpointJsonWriter(checkpointBuffers = pool)
        val row = Message(MessageId("live"), ConversationId("test"), RunId("owner"),
            Message.ASSISTANT_ROLE, emptyList(), RunStatus.RUNNING)
        val cp = RunCheckpoint(row, emptyList(), ExecutionPhase.STREAMING, owner = "writer", revision = 1L)
        fun root(n: Int) = JSONObject().put("body", "界".repeat(n))
        val a = writer.writeLinkedUtf8(root(3003), 16384)
        pool.committed(cp, "test", a, linked = true)
        val b = writer.writeLinkedUtf8(root(3002), 16384)
        check(b !== a && b.size == a.size && pool.expectedPayload("live") === a)
        pool.committed(cp.copy(revision = 2), "test", b, linked = true)
        val c = writer.writeLinkedUtf8(root(3001), 16384)
        check(c === a && pool.expectedPayload("live") === b)
        val exact = root(3001).toString().toByteArray()
        check(c.copyOf(exact.size).contentEquals(exact) && (exact.size until c.size).all { c[it] == 32.toByte() })
        check(writer.writeLinkedUtf8(root(3001), exact.size).contentEquals(exact))
        check(writer.writeRunningUtf8(root(3001), 16384).contentEquals(exact))
        pool.clear()
        check(pool.takeRetired(a.size) == null && pool.expectedPayload("live").isEmpty())
        val retained = app.daiyu.android.storage.RetainedHistory()
        val text = "文\u0000😃".repeat(8000)
        for (suffix in listOf("尾", "尾", "改")) {
            val before = row.copy(blocks = listOf(MessageBlock.Text("part", text + suffix)))
            val after = retained.add(before)
            check(after == before && after.blocks.single() == before.blocks.single())
        }
    }

    fun verifyLogicalTail() {
        val id = ConversationId("tail-test")
        val owner = Message(MessageId("current"), id, RunId("live"), Message.ASSISTANT_ROLE,
            emptyList(), RunStatus.RUNNING)
        val fragments = List(10) { i -> Message(MessageId("shared"), id, RunId("past"),
            Message.ASSISTANT_ROLE, listOf(MessageBlock.Text("item$i", "part-$i")), RunStatus.COMPLETED) }
        val cp = RunCheckpoint(owner, fragments, ExecutionPhase.STREAMING, owner = "writer",
            revision = 1L, logicalTail = true)
        val encoded = RunCheckpointCodec.encode(cp)
        check(JSONObject(encoded).getInt("version") == 12 && RunCheckpointCodec.decode(encoded) == cp)
        check(runCatching { RunCheckpointCodec.encode(cp.copy(logicalTail = false)) }.isFailure)
        check(runCatching { RunCheckpointCodec.decode(JSONObject(encoded).put("version", 6).toString()) }.isFailure)
        check(runCatching { RunCheckpointCodec.encode(cp.copy(history = fragments.map { it.copy(role = Message.USER_ROLE) })) }.isFailure)
        val physical = cp.copy(logicalTail = false, history = fragments.take(1))
        check(RunCheckpointCodec.decode(RunCheckpointCodec.encode(physical)) == physical)
        val metered = cp.copy(logicalTail = false, context = RunContextCheckpoint())
        check(RunCheckpointCodec.decode(RunCheckpointCodec.encode(metered)) == metered)
    }

    fun verify() {
        verifyHistoryFrames()
        verifyExactRanges()
        verifyPinnedWindows()
        PinnedGeometryCheck.verify()
        ReferenceHandoffCheck.verify()
        verifyRunningBuckets()
        verifyEscapeIndex()
        val cache = RuntimeCheckpointReuse().apply { enablePacking() }
        val writer = CheckpointJsonWriter(checkpointBuffers = cache)
        val reference = CheckpointJsonWriter(retainUtf8Fragments = false)
        val id = ConversationId("projection-test")
        val owner = Message(MessageId("current"), id, RunId("live"), Message.ASSISTANT_ROLE,
            emptyList(), RunStatus.RUNNING)
        val body = "界😃/\\\"\nABCDE".repeat(1200)
        val history = MutableList(32) { i ->
            Message(MessageId("m$i"), id, RunId("r$i"), Message.USER_ROLE,
                mutableListOf<MessageBlock>(MessageBlock.Text("t$i", "$i/$body")), RunStatus.COMPLETED)
        }
        val blocks = mutableListOf<MessageBlock>(MessageBlock.Text("first", "ABC"))
        history[0] = history[0].copy(blocks = blocks)
        val protocol = mutableListOf<String>()
        history[1] = history[1].copy(protocolItems = protocol)
        val pooled = "P".repeat(70000)
        val tail = owner.copy(status = RunStatus.COMPLETED, blocks = listOf(
            MessageBlock.Text("p1", pooled), MessageBlock.Text("p2", pooled)))
        var revision = 0L
        fun step(hit: Boolean, suffix: List<Message> = emptyList(), process: String = "lease") {
            val cp = RunCheckpoint(owner, history + suffix, ExecutionPhase.STREAMING, owner = "writer",
                revision = ++revision, context = RunContextCheckpoint())
            val plan = checkNotNull(cache.projectedHistory(cp, process))
            check(plan.reused == hit) { "projection_candidate_$revision" }
            val expected = RunCheckpointCodec.encodeUtf8(cp, reference)
            val raw = RunCheckpointCodec.encodeUtf8(cp, writer, projection = plan)
            check(raw.contentEquals(expected)) { "projection_bytes_$revision" }
            cache.committed(cp, process, raw, prefix = checkNotNull(plan.result))
            check(cache.expectedPayload(owner.id.value).contentEquals(expected)) { "projection_proof_$revision" }
        }
        step(false)
        step(true, listOf(tail)) // pooled tail must keep its original array index
        step(true)
        blocks[0] = MessageBlock.Text("first", "ACB")
        step(false)
        step(true)
        history[2] = history[2].copy(createdAt = 1234L)
        step(false)
        step(false, process = "other")
        step(true, process = "other")
        protocol.add("{}")
        val changed = RunCheckpoint(owner, history, ExecutionPhase.STREAMING, owner = "writer",
            revision = revision + 1, context = RunContextCheckpoint())
        check(!checkNotNull(cache.projectedHistory(changed, "other")).reused)
        protocol.clear()
        check(!checkNotNull(cache.projectedHistory(changed.copy(context = null), "other")).reused)
        cache.clear()
        check(!checkNotNull(cache.projectedHistory(changed, "other")).reused)
        val nested = mutableListOf(ReportedReasoning("reason", "first", 12L, blockOffset = 0))
        val answer = history[3].copy(role = Message.ASSISTANT_ROLE)
        val segments = mutableListOf(MessageHistorySegment(answer.id, answer.role, answer.blocks,
            reportedReasoning = nested))
        history[3] = answer.copy(historySegments = segments)
        fun physical(hit: Boolean) {
            val cp = changed.copy(context = null, revision = ++revision, history = history.toList())
            val plan = cache.projectedHistory(cp, "physical")
            check((plan?.reused == true) == hit) { "physical_candidate_$revision" }
            val expected = RunCheckpointCodec.encodeUtf8(cp, reference)
            val raw = RunCheckpointCodec.encodeUtf8(cp, writer, projection = plan)
            check(expected.contentEquals(raw)) { "physical_bytes_$revision" }
            cache.committed(cp, "physical", raw, prefix = plan?.result)
            check(expected.contentEquals(cache.expectedPayload(owner.id.value)))
        }
        physical(false) // cold lease
        physical(false) // capture the entire array
        physical(true)
        nested[0] = nested[0].copy(text = "other")
        physical(false)
        physical(true)
        segments[0] = segments[0].copy(createdAt = 42)
        physical(false)
        physical(true)
        val removed = history.removeAt(history.lastIndex)
        physical(false)
        history.add(removed)
        physical(false)
        physical(true)
        // Different mutable lists, initially sharing the very same leaves.
        // Replacing just one leaf with an equal copy must break either proof.
        val parent = answer.blocks.toMutableList()
        val child = parent.toMutableList()
        val original = parent.first() as MessageBlock.Text
        val shared = MessageHistorySegment(answer.id, answer.role, child)
        history[3] = answer.copy(blocks = parent, historySegments = listOf(shared))
        physical(false)
        val pending = changed.copy(context = null, revision = revision + 1, history = history.toList())
        fun eligible() = checkNotNull(cache.projectedHistory(pending, "physical")).reused
        check(eligible())
        child[0] = original.copy()
        check(!eligible())
        child[0] = original
        check(eligible())
        parent[0] = original.copy()
        check(!eligible())
        parent[0] = original
        check(eligible())
        physical(true)
        android.util.Log.i("DaiyuDbReplay", JSONObject().put("stage", "leaf_vector_verified").put("count", 5).toString())
        val duplicate = changed.copy(context = null, revision = revision + 1, history = history + history.first())
        val rejected = checkNotNull(cache.projectedHistory(duplicate, "physical"))
        check(!rejected.reused)
        try {
            RunCheckpointCodec.encodeUtf8(duplicate, writer, projection = rejected)
            error("physical_duplicate_accepted")
        } catch (_: IllegalArgumentException) { }
        cache.clear()
        android.util.Log.i("DaiyuDbReplay", JSONObject().put("stage", "physical_array_verified").put("count", 11).toString())
        writer.clear(); reference.clear()
        rotation(owner)
        android.util.Log.i("DaiyuDbReplay", JSONObject().put("stage", "projection_verified").put("count", 11).toString())
    }

    // Outside the timed windows. This device must exercise the new implementation,
    // not silently pass by running only the portable fallback.
    private fun verifyExactRanges() {
        val codec = app.daiyu.android.storage.HistoryRange
        val width = 128 * 1024
        val length = width * 4 + 17
        val a = ByteArray(length + 5)
        java.util.Random(241L).nextBytes(a)
        val b = ByteArray(length + 63)
        a.copyInto(b, 61, 5, a.size)
        val before = a.copyOf()
        val copy = b.copyOf()
        var cases = 0
        for (size in intArrayOf(1, width - 1, width, width + 1, length)) {
            check(codec.compare(a, 5, b, 61, size) == true)
            cases++
        }
        for (at in intArrayOf(0, 8191, width - 1, width, width * 2, width * 3 - 1, width * 4, length - 1)) {
            b[61 + at] = (b[61 + at].toInt() xor 128).toByte()
            check(codec.compare(a, 5, b, 61, length) == false)
            b[61 + at] = copy[61 + at]
            cases++
        }
        check(codec.compare(a, 6, b, 61, length) == null)
        check(codec.compare(a, -1, b, 61, length) == null)
        check(codec.compare(a, 5, b, Int.MAX_VALUE, length) == null)
        check(codec.compare(a, 5, b, 61, Int.MAX_VALUE) == null)
        check(codec.compare(a, 5, b, 61, 0) == null)
        check(cases == 13 && a.contentEquals(before) && b.contentEquals(copy))
        android.util.Log.i("DaiyuDbReplay", JSONObject().put("stage", "exact_range_verified").put("count", cases).toString())
    }

    private fun verifyHistoryFrames() {
        val encoder = PackedSqlBytes.Encoder()
        val length = 512 * 1024 + 17
        val limit = 128 * 1024
        val raw = ByteArray(length + 2051) { (it % 37).toByte() }
        val base = checkNotNull(encoder.packHistory(raw, limit, 51, length, null, null))
        val restored = ByteArray(raw.size)
        base.restore(restored)
        check(raw.contentEquals(restored) && base.charge <= limit && base.segmented)
        val shifted = ByteArray(length + 4097) { 32 }
        raw.copyInto(shifted, 819, 51, 51 + length)
        raw.fill(0)
        fun verify(hit: Boolean, witness: ByteArray? = restored) {
            val next = checkNotNull(encoder.packHistory(shifted, limit, 819, length, base, witness))
            check(next.sharesHistory(base) == hit && next.charge <= limit)
            val out = ByteArray(shifted.size + 1) { 79 }
            next.restorePrefix(out)
            check(out.last().toInt() == 79 && out.copyOf(shifted.size).contentEquals(shifted))
        }
        verify(true)
        for (i in intArrayOf(0, 8191, 8192, length / 2, length - 1)) {
            val old = shifted[819 + i]
            shifted[819 + i] = (old.toInt() + 1).toByte()
            verify(false)
            shifted[819 + i] = old
        }
        verify(false, null)
        check(encoder.packHistory(shifted, limit, -1, length, base, restored) == null)
        check(encoder.packHistory(shifted, limit, 4097, length, base, restored) == null)
        java.util.Random(37L).nextBytes(shifted)
        check(encoder.packHistory(shifted, 8192, 819, length, base, restored) == null)
        android.util.Log.i("DaiyuDbReplay", JSONObject().put("stage", "history_frame_verified").put("count", 10).toString())
    }

    // Compare actual row identities to the old linear scan on the test device.
    private fun verifyPinnedWindows() {
        var cases = 0
        for (count in listOf(129, 385, 513)) {
            val edges = IntArray(count + 1)
            for (i in 0 until count) edges[i + 1] = edges[i] + 42 + (i * 17) % 103
            fun verify(top: Float, height: Int) {
                val span = pinnedWindow(edges, top, height, 216)
                var position = 0
                for (i in 0 until count) {
                    if (i == count - 1 || segmentNearViewport(top + edges[i], edges[i + 1] - edges[i], height, 216)) {
                        check(position < span.size && span.row(position) == i)
                        position++
                    }
                }
                check(position == span.size && span.row(position - 1) == count - 1)
                cases++
            }
            verify(Float.NaN, 2300); verify(Float.POSITIVE_INFINITY, 2300); verify(0f, 0)
            for (i in listOf(0, 1, count / 2, count - 1, count)) {
                for (delta in listOf(-.25f, 0f, .25f)) {
                    verify(-216f - edges[i] + delta, 2300)
                    verify(2516f - edges[i] + delta, 2300)
                }
            }
        }
        check(cases == 99)
        android.util.Log.i("DaiyuDbReplay", JSONObject().put("stage", "pinned_window_verified").put("count", cases).toString())
    }

    private fun verifyRunningBuckets() {
        val writer = CheckpointJsonWriter(maxEntries = 0, retainUtf8Fragments = false)
        val min = 512 * 1024
        val step = 16 * 1024
        val sizes = intArrayOf(min - 1, min, min + 1, min + 8193, min + step, min + step + 1,
            2 * min - 1, 2 * min, 2 * min + 1)
        val expected = intArrayOf(min - 1, min, min + step, min + step, min + step, min + 2 * step,
            2 * min, 2 * min, 2 * min + 8192)
        val row = JSONObject().put("body", "")
        val overhead = row.toString().length
        sizes.forEachIndexed { i, size ->
            row.put("body", "z".repeat(size - overhead))
            val bytes = writer.writeRunningUtf8(row, 3 * min)
            check(bytes.size == expected[i] && writer.paddingBytes == bytes.size - size)
            check((size until bytes.size).all { bytes[it] == 32.toByte() })
            val raw = writer.writeUtf8(row, 3 * min)
            check(raw.size == size && raw.contentEquals(bytes.copyOf(size)))
            check(writer.writeRunningUtf8(row, size + 7).size == minOf(size + 7, expected[i]))
            try {
                writer.writeRunningUtf8(row, size - 1)
                error("running_bucket_limit_missed")
            } catch (_: CheckpointJsonWriter.ByteLimitExceeded) { }
        }
        android.util.Log.i("DaiyuDbReplay", JSONObject().put("stage", "bucket_verified").put("count", sizes.size).toString())
    }

    private fun rotation(owner: Message) {
        val first = RunCheckpoint(owner, emptyList(), ExecutionPhase.STREAMING, owner = "writer", revision = 1L)
        val second = first.copy(message = owner.copy(id = MessageId("alternate"), runId = RunId("second")))
        val a = owner.id.value
        val b = second.message.id.value
        fun verifyRoom(bytes: Int, extra: Boolean) {
            val counts = app.daiyu.android.diagnostics.CheckpointPressure()
            val pool = RuntimeCheckpointReuse(bytes) { counts }.apply { enablePacking() }
            val one = ByteArray(640 * 1024) { 41 }
            val two = ByteArray(704 * 1024) { 42 }
            pool.committed(first, "rotate", one)
            pool.committed(second, "rotate", two)
            val ra = pool.expectedPayload(a)
            val rb = pool.expectedPayload(b)
            check(ra !== one && rb !== two && ra.contentEquals(one) && rb.contentEquals(two))
            val restored = pool.expectedPayload(a)
            check((restored === ra) == extra && restored.contentEquals(one))
            if (extra) check(pool.availableForRows() == 10 * 1024 * 1024)
            check(pool.takeRetired(one.size - 1) == null)
            val oa = pool.takeRetired(one.size)
            check(if (extra) oa === one else oa == null)
            check(pool.takeRetired(one.size) == null && pool.takeRetired(two.size) === two)
            val counters = counts.bufferSnapshot()
            check(counters.size == 21 && counters.take(6).sum() == 4L && counters.slice(6..11).sum() == 3L)
            check(counters[0] == 1L && counters[8] == 1L)
            if (extra) {
                check(counters[1] == 1L && counters[5] == 1L && counters[7] == 1L && counters[9] == 1L)
                check(counters.drop(12).all { it == 0L })
            } else {
                check(counters[3] == 3L && counters[9] == 2L && counters[14] == 3L)
                check(counters[1] == 0L && counters[7] == 0L)
            }
            one.fill(0); two.fill(0)
            check(pool.expectedPayload(b).let { it.size == two.size && it.all { v -> v == 42.toByte() } })
            check(pool.expectedPayload(a).let { it.size == one.size && it.all { v -> v == 41.toByte() } })
            pool.clear()
            check(pool.expectedPayload(a).isEmpty() && pool.expectedPayload(b).isEmpty())
            check(pool.takeRetired(one.size) == null && pool.takeRetired(two.size) == null)
        }
        verifyRoom(16 * 1024 * 1024, true)
        verifyRoom(3 * 1024 * 1024, false)
        // Both optional arrays exceed the slack, but a single array fits.
        // With a smaller output and larger restore only the former can survive.
        fun verifySingle(restoreWins: Boolean) {
            val counts = app.daiyu.android.diagnostics.CheckpointPressure()
            val pool = RuntimeCheckpointReuse(13 * 1024 * 1024) { counts }.apply { enablePacking() }
            val one = ByteArray(if (restoreWins) 640 * 1024 else 512 * 1024) { 41 }
            val two = ByteArray(if (restoreWins) 704 * 1024 else 960 * 1024) { 42 }
            val third = first.copy(message = owner.copy(id = MessageId("middle"), runId = RunId("third")))
            if (!restoreWins) pool.committed(third, "rotate", ByteArray(704 * 1024) { 43 })
            pool.committed(first, "rotate", one)
            pool.committed(second, "rotate", two)
            val initial = pool.expectedPayload(if (restoreWins) a else b)
            val next = pool.expectedPayload(if (restoreWins) b else third.message.id.value)
            check(next.all { it == (if (restoreWins) 42 else 43).toByte() })
            check(initial !== next && initial !== one && initial !== two && next !== one && next !== two)
            check(pool.availableForRows() == 10 * 1024 * 1024)
            val events = counts.bufferSnapshot()
            check(events[15] == 1L && events[19] + events[20] == 1L && events[if (restoreWins) 20 else 19] == 1L)
            val output = pool.takeRetired(one.size)
            check(if (restoreWins) output == null else output === one)
            check(pool.takeRetired(two.size) === two)
            one.fill(0); two.fill(0)
            val again = pool.expectedPayload(if (restoreWins) a else b)
            check((again === initial) == restoreWins)
            check(again.all { it == (if (restoreWins) 41 else 42).toByte() })
            check(pool.expectedPayload(if (restoreWins) b else a).all { it == (if (restoreWins) 42 else 41).toByte() })
            pool.clear()
            check(pool.expectedPayload(a).isEmpty() && pool.expectedPayload(b).isEmpty())
        }
        verifySingle(true)
        verifySingle(false)
        android.util.Log.i("DaiyuDbReplay", JSONObject().put("stage", "single_slot_verified").put("count", 2).toString())
        android.util.Log.i("DaiyuDbReplay", JSONObject().put("stage", "rotation_verified").put("count", 2).toString())
    }

    // Real Android strings, after collection. Check the cold reconstruction, not
    // a weak hit on the original JSON string. Include UTF-16 and gap boundaries.
    private fun verifyEscapeIndex() {
        val id = MessageId("escape-index")
        val call = ToolInvocation(ToolCallId("retained"), "screen", "{}")
        var cases = 0
        for (gap in listOf(1, 127, 128, 16383, 16384, 2097151, 2097152)) {
            val value = "\"" + "x".repeat(gap - 1) + "\\\"/🙂" + "z".repeat(270000) + "\""
            val tool = MessageBlock.Tool(call, value)
            val raw = JSONObject().put("output", value).put("more", 1).toString()
            val items = listOf("{}", raw)
            val blocks = listOf(tool)
            val original = Message(id, ConversationId("index-test"), RunId("index-run"), Message.ASSISTANT_ROLE,
                blocks, RunStatus.COMPLETED, protocolItems = items,
                historySegments = listOf(MessageHistorySegment(id, Message.ASSISTANT_ROLE, blocks, items)))
            val encoded = app.daiyu.android.context.SharedReceiptProtocol.compact(original)
            val protocol = encoded.protocolItems as app.daiyu.android.context.SharedReceiptProtocol
            check(protocol.reconstructed() == raw && encoded == original)
            check(protocol.escapeIndexBytes in 1..protocol.originalIndexBytes(value))
            val changed = items.dropLast(1) + raw.replaceFirst("zzz", "zyz")
            val bad = original.copy(protocolItems = changed, historySegments = listOf(
                original.historySegments.single().copy(protocolItems = changed)))
            check(app.daiyu.android.context.SharedReceiptProtocol.compact(bad) === bad)
            cases++
        }
        android.util.Log.i("DaiyuDbReplay", JSONObject().put("stage", "escape_index_verified").put("count", cases).toString())
    }
}
