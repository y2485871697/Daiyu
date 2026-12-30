package app.daiyu.android.storage

import app.daiyu.android.context.CheckpointPreservation
import app.daiyu.android.context.HistoryReceiptEvidence
import app.daiyu.android.context.SharedReceiptProtocol
import app.daiyu.android.diagnostics.CheckpointPressure
import app.daiyu.android.diagnostics.withCheckpointMonitor
import org.json.JSONObject
import app.daiyu.android.domain.*
import app.daiyu.android.domain.runtime.*
import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class RuntimeCheckpointReuseTest {
    @Test fun replyTurnsIncludePendingBatchBoundariesButNotOldReceiptsOrTerminalWrites() {
        val call = ToolInvocation(ToolCallId("c1"), "tool", "{}")
        val ready = ToolRecord(call, ToolDisposition.READY)
        val running = ready.copy(disposition = ToolDisposition.IN_FLIGHT)
        val done = ready.copy(disposition = ToolDisposition.SUCCEEDED, result = "ok")
        val boundary = checkpoint(2).copy(phase = ExecutionPhase.BOUNDARY, tools = listOf(done, ready.copy(
            invocation = call.copy(id = ToolCallId("c2")))))
        assertTrue(checkpoint(2).replyTurnEligible())
        assertTrue(boundary.replyTurnEligible())
        assertFalse(boundary.copy(revision = 1L).replyTurnEligible())
        assertFalse(boundary.copy(tools = listOf(done)).replyTurnEligible())
        assertFalse(boundary.copy(tools = listOf(running)).replyTurnEligible())
        val batch = boundary.copy(phase = ExecutionPhase.TOOL_EXECUTING)
        assertTrue(batch.replyTurnEligible())
        assertTrue(batch.copy(tools = listOf(running)).replyTurnEligible())
        assertFalse(batch.copy(tools = listOf(done)).replyTurnEligible())
        assertFalse(batch.copy(message = batch.message.copy(status = RunStatus.COMPLETED)).replyTurnEligible())
        for (phase in listOf(ExecutionPhase.PAUSED, ExecutionPhase.TERMINAL, ExecutionPhase.WAITING_USER,
                ExecutionPhase.RECONNECTING, ExecutionPhase.IDLE)) assertFalse(batch.copy(phase = phase).replyTurnEligible())
    }

    private val request = RequestCheckpoint("main", "attempt", "owner", RequestOperation.NEXT)
    private val summary = RequestCheckpoint("summary", "summary-attempt", "preparation", RequestOperation.NEXT)
    private fun checkpoint(revision: Long = 1) = RunCheckpoint(
        Message(MessageId("m"), ConversationId("c"), RunId("r"), "assistant", emptyList(), RunStatus.RUNNING),
        emptyList(), ExecutionPhase.STREAMING, owner = "owner", revision = revision,
        usageRequests = listOf(request),
        usage = listOf(RequestUsageCheckpoint(summary, ModelEvent.Usage(20, 5, 0), UsageRequestSource.SUMMARY)),
        context = RunContextCheckpoint(summaries = listOf(summary), compactions = 1),
    )

    @Test fun wideSpellingIsBoundedExactAndLeaseScoped() {
        val a = "x".repeat(1024 * 1024 - 17) + "</尾🙂\u0000\\\""
        val b = "界\"🙂".repeat(8000)
        val raw = JSONObject().put("history", org.json.JSONArray().put(a).put(b).put(a))
            .put("message", org.json.JSONArray().put("small")).put("revision", 2)
        val original = CheckpointJsonWriter().writeRunningUtf8(raw, RunCheckpointCodec.MAX_BYTES)
        val recipe = checkNotNull(LargeCheckpointRecipe.capture(raw, original.size,
            original.size - CheckpointJsonWriter().measureUtf8(raw, RunCheckpointCodec.MAX_BYTES)))
        raw.put("revision", 3)
        val actual = java.io.ByteArrayOutputStream()
        val slab = ByteArray(LargeSqlJson.SLAB) { 0x7f }
        val plan = checkNotNull(recipe.resolve())
        plan.chunks(slab) { at, n -> assertEquals(at, actual.size()); actual.write(slab, 0, n) }
        assertArrayEquals(original, actual.toByteArray())
        val released = ByteArray(original.size + 1) { 0x7f }
        plan.writeInto(released)
        assertArrayEquals(original, released.copyOf(original.size))
        assertEquals(127, released.last().toInt())
        assertTrue(runCatching { plan.writeInto(ByteArray(original.size - 1)) }.isFailure)
        assertTrue(recipe.charge in 1..8192)
        val cp = checkpoint(2)
        val cache = RuntimeCheckpointReuse(recipe.charge + 20).apply { enablePacking() }
        cache.admitWide(cp, "proc", recipe)
        assertEquals(20, cache.availableForRows())
        assertTrue(cache.expectedPayload("m").isEmpty())
        assertNull(cache.takeRetired(original.size))
        cache.discard(cp.message, cp.owner, "different")
        assertSame(recipe, cache.wideCandidate("m")?.recipe)
        cache.discard(cp.message, cp.owner, "proc")
        assertNull(cache.wideCandidate("m"))
        val tight = RuntimeCheckpointReuse(recipe.charge - 1).apply { enablePacking() }
        tight.admitWide(cp, "proc", recipe)
        assertNull(tight.wideCandidate("m"))
        // A complete slab, a final one-byte slab and padding crossing a slab.
        for (padding in listOf(0, 1, 200)) {
            val bytes = LargeSqlJson(LargeSqlJson.SLAB + padding, padding) { emit ->
                emit(slab, 0, slab.size)
            }
            var total = 0
            val out = ByteArray(slab.size)
            bytes.chunks(out) { at, n ->
                assertEquals(total, at)
                if (at == 0) assertArrayEquals(slab, out) else assertTrue((0 until n).all { out[it].toInt() == 32 })
                total += n
            }
            assertEquals(bytes.size, total)
        }
        val small = LargeSqlJson(5, 2) { it(byteArrayOf(1, 2, 3), 0, 3) }
        small.writeInto(released)
        assertArrayEquals(byteArrayOf(1, 2, 3, 32, 32), released.copyOf(5))
        assertEquals(original[5], released[5])
        val tooMany = JSONObject().put("values", org.json.JSONArray().apply { repeat(4097) { put(b) } })
        assertNull(LargeCheckpointRecipe.capture(tooMany, original.size, 0))
        assertTrue(a.isNotEmpty() && b.isNotEmpty())
    }

    @Test fun wideCandidateLosesRowWithoutLosingOldTailOrEmptyStrings() {
        val a = "x".repeat(5000) + "</尾🙂\u0000\\\""
        val b = "界\"🙂".repeat(80000)
        val cp = checkpoint(2)
        val blocks = listOf(MessageBlock.Text("a", a), MessageBlock.Text("b", b), MessageBlock.Text("tail", "old"))
        val items = listOf("", "[]", "", a, "")
        val part = MessageHistorySegment(cp.message.id, "assistant", blocks, items, createdAt = 123L)
        val row = cp.message.copy(blocks = blocks, protocolItems = items, historySegments = listOf(part), createdAt = 123L)
        for (pool in listOf(false, true)) {
            val raw = JSONObject().put("history", org.json.JSONArray().put("").put("\\\"").put(""))
                .put("message", app.daiyu.android.context.ArchiveCodec.checkpointArray(listOf(row)))
                .put("revision", 2)
            val writer = CheckpointJsonWriter()
            val scan = CheckpointStringPool.Scan()
            writer.measureUtf8(raw, RunCheckpointCodec.MAX_BYTES, scan)
            val tree = if (pool) scan.pack(raw) else raw
            assertEquals(pool, tree.has("checkpoint_storage"))
            val original = writer.writeRunningUtf8(tree, RunCheckpointCodec.MAX_BYTES)
            val recipe = checkNotNull(LargeCheckpointRecipe.capture(tree, original.size, writer.paddingBytes))
            val cache = RuntimeCheckpointReuse()
            cache.admitWide(cp.copy(message = row), "proc", recipe)
            val wide = checkNotNull(cache.wideCandidate("m"))
            wide.hint.clear()
            val resolved = checkNotNull(wide.recipe.resolve())
            val rebuilt = checkNotNull(wide.hint.get() ?: resolved.rowHint())
            assertNotSame(row, rebuilt)
            assertEquals(row, rebuilt)
            assertSame(a, (rebuilt.blocks.first() as MessageBlock.Text).text)
            assertSame(b, (rebuilt.historySegments.single().blocks[1] as MessageBlock.Text).text)
            val output = ByteArray(original.size)
            resolved.writeInto(output)
            assertArrayEquals(original, output)
            val pending = LargeCheckpoint(output.size, recipe) { output }
            assertSame(output, pending.finish())
            assertTrue(runCatching { pending.finish() }.isFailure)
        }
    }

    @Test fun discardRevokesOnlyExactOwnerAndRechecksOtherPackedOrPlainRows() {
        val one = checkpoint()
        val two = one.copy(message = one.message.copy(id = MessageId("peer"), conversationId = ConversationId("two")))
        for (length in listOf(64, 700_000)) {
            val cache = RuntimeCheckpointReuse().apply { enablePacking() }
            cache.committed(one, "proc", ByteArray(length) { 1 })
            cache.committed(two, "proc", ByteArray(length) { 2 })
            cache.discard(one.message, "other", "proc")
            cache.discard(one.message, one.owner, "other")
            cache.discard(one.message.copy(runId = RunId("stale")), one.owner, "proc")
            cache.discard(one.message.copy(conversationId = ConversationId("stale")), one.owner, "proc")
            assertArrayEquals(ByteArray(length) { 1 }, cache.expectedPayload("m"))
            assertNotNull(cache.preservation(RuntimeCheckpointStamp.of(one, "proc"), true))
            cache.discard(one.message, one.owner, "proc")
            assertTrue(cache.expectedPayload("m").isEmpty())
            assertNull(cache.preservation(RuntimeCheckpointStamp.of(one, "proc"), true))
            assertArrayEquals(ByteArray(length) { 2 }, cache.expectedPayload("peer"))
            val stamp = RuntimeCheckpointStamp.of(two, "proc")
            assertNull(cache.preservation(stamp, false))
            assertNotNull(cache.preservation(stamp, true))
            cache.clear()
            assertTrue(cache.expectedPayload("peer").isEmpty())
        }
    }

    @Test fun retireDropsOnlyTheMatchingConversationAndRunIncludingSecondaryIndexes() {
        val row = checkpoint().message
        val other = row.copy(id = MessageId("other"), conversationId = ConversationId("other"))
        val next = row.copy(id = MessageId("next"), runId = RunId("next"))
        val protocol = listOf("receipt")
        CommitMessageDecodeReuse().use { reuse ->
            for (m in listOf(row, other, next)) {
                reuse.begin(m)
                val columns = StoredMessageColumns(m.id.value, m.conversationId.value, m.runId.value,
                    m.role, m.status.name, null, "[]", null, " ".repeat(1024) + "[]", "[]")
                reuse.read(columns, { m }, {})
                assertTrue(reuse.historyReceipts.validate(protocol, emptyList(), 0) { true })
            }
            assertEquals(3L, reuse.historyReceipts.validationCalls)
            reuse.retire(row)
            assertEquals(2, reuse.retainedEntries)
            assertEquals(2052L, reuse.textReads.retainedCharacters)
            for (m in listOf(other, next)) {
                assertTrue(reuse.hasRow(m.id.value))
                reuse.begin(m)
                assertTrue(reuse.historyReceipts.validate(protocol, emptyList(), 0) { error("lost peer proof") })
            }
            reuse.begin(row)
            assertFalse(reuse.historyReceipts.validate(protocol, emptyList(), 0) { false })
            reuse.retire(other); reuse.retire(next)
            assertEquals(0L, reuse.textReads.retainedCharacters)
            assertEquals(0L, reuse.historyReceipts.retainedCharacters)
        }
    }

    @Test fun firstFrameMeasuresOnceAndPreservesExactBytesAndProofs() {
        val writer = CheckpointJsonWriter(maxEntries = 0, retainUtf8Fragments = false)
        val cp = checkpoint().copy(context = null, usage = emptyList(), usageRequests = emptyList())
        val row = cp.message.copy(id = MessageId("old"), runId = RunId("past"), status = RunStatus.COMPLETED,
            blocks = listOf(MessageBlock.Text("text", "界🌊</\n\"".repeat(32000))))
        for (logical in listOf(false, true)) {
            val history = if (logical) listOf(row, row) else listOf(row)
            val input = cp.copy(history = history, logicalTail = logical)
            val expected = org.json.JSONArray().apply {
                history.forEach { put(app.daiyu.android.context.ArchiveCodec.checkpointArray(listOf(it)).getJSONObject(0)) }
            }
            val bytes = CheckpointJsonWriter().writeJsonUtf8(expected, RunCheckpointCodec.MAX_BYTES)
            val before = writer.measuredLargeStrings
            val first = checkNotNull(RunningHistoryFrame.prepare(input, "p", null, writer))
            assertEquals(history.size.toLong(), writer.measuredLargeStrings - before)
            assertEquals(bytes.size, first.frame.size)
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            assertEquals((if (logical) "logical:" else "physical:") + digest, first.frame.key)
            assertArrayEquals(RunCheckpointCodec.linked(input, writer, first.frame), first.hot)
            val next = input.copy(revision = 2)
            assertTrue(first.frame.matches(next, "p"))
            assertFalse(first.frame.matches(next, "other"))
            assertFalse(first.frame.matches(next.copy(history = emptyList()), "p"))
            assertFalse(first.frame.matches(next.copy(owner = "other"), "p"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            RunningHistoryFrame.prepare(cp.copy(history = listOf(row, row)), "p", null, writer)
        }
    }

    @Test fun frameWindowIsInclusiveAndNeverReusesAnEarlierMeasurement() {
        val writer = CheckpointJsonWriter(maxEntries = 0, retainUtf8Fragments = false)
        val rows = org.json.JSONArray().put("界")
        val original = writer.writeJsonUtf8(rows, 100)
        val n = original.size
        assertNull(writer.writeFrameUtf8(rows, 1 until n))
        assertNull(writer.writeFrameUtf8(rows, (n + 1)..100))
        assertArrayEquals(original, writer.writeFrameUtf8(rows, n..n))
        rows.put("more")
        assertNull(writer.writeFrameUtf8(rows, n..n))
    }

    @Test fun extremeHistoryLeasesReleaseAfterReadFailureAndInterruptedWait() {
        val leases = app.daiyu.android.context.ContextService.Companion.HistoryLeases()
        val active = java.util.concurrent.CountDownLatch(3)
        val finish = java.util.concurrent.CountDownLatch(1)
        val workers = java.util.concurrent.Executors.newFixedThreadPool(4)
        val seconds = java.util.concurrent.TimeUnit.SECONDS
        try {
            val readers = List(3) { workers.submit { leases.snapshot {
                active.countDown(); check(finish.await(15, seconds))
            } } }
            assertTrue(active.await(5, seconds))
            val interrupted = workers.submit<Boolean> {
                Thread.currentThread().interrupt()
                try { leases.snapshot { false } } catch (_: java.util.concurrent.CancellationException) {
                    Thread.interrupted()
                }
            }
            assertTrue(interrupted.get(5, seconds))
            val waiting = workers.submit<Int> { leases.snapshot { 42 } }
            assertFalse(waiting.isDone)
            finish.countDown()
            readers.forEach { it.get(5, seconds) }
            assertEquals(42, waiting.get(5, seconds).toInt())
            assertTrue(runCatching { leases.snapshot<Unit> { error("read") } }.isFailure)
            val all = java.util.concurrent.CyclicBarrier(3)
            List(3) { workers.submit { leases.snapshot { all.await(5, seconds) } } }.forEach { it.get(8, seconds) }
        } finally { finish.countDown(); workers.shutdownNow() }
    }

    @Test fun compactReceiptChecksOriginalProofAndAllOwnerRelationships() {
        val result = "x".repeat(1_100_000)
        val block = MessageBlock.Tool(ToolInvocation(ToolCallId("tool"), "screen", "{}"), result)
        val items = listOf("call", "{\"output\":\"$result\"}")
        val part = MessageHistorySegment(MessageId("m"), "assistant", listOf(block), items, createdAt = 4L)
        val original = checkpoint().message.copy(status = RunStatus.COMPLETED, blocks = part.blocks,
            protocolItems = items, historySegments = listOf(part), createdAt = 4L)
        val compact = SharedReceiptProtocol.compact(original)
        val row = checkNotNull((compact.protocolItems as SharedReceiptProtocol).packed(compact, PackedSqlBytes.Encoder()))
        val proof = ScreenHistoryReceiptReuse()
        assertTrue(proof.validate(items, part.blocks, 1) { true })
        val receipt = checkNotNull(proof.compactCopy(row.historySegments.single()))
        HistoryReceiptEvidence.validateReceipt(row, receipt)
        assertEquals(1L, receipt.hits)
        HistoryReceiptEvidence.validateOwners(listOf(row))
        assertEquals(original, row)
        assertTrue(runCatching { HistoryReceiptEvidence.validateReceipt(row.copy(createdAt = 5L), receipt) }.isFailure)
        assertTrue(runCatching { HistoryReceiptEvidence.validateOwners(listOf(row, row)) }.isFailure)
        val claimant = row.copy(id = MessageId("other"), blocks = emptyList(), protocolItems = emptyList(),
            historySegments = listOf(MessageHistorySegment(row.id, "user", emptyList())))
        assertTrue(runCatching { HistoryReceiptEvidence.validateOwners(listOf(claimant, row)) }.isFailure)
        val other = checkNotNull((compact.protocolItems as SharedReceiptProtocol).packed(compact, PackedSqlBytes.Encoder()))
        assertFalse(receipt.provesSecond(other.historySegments.single()))
        assertEquals(1L, receipt.hits)
    }

    @Test fun receiptPrefixNeverCapturesLongerColumnOrAliasesLoan() {
        val encoder = PackedSqlBytes.Encoder()
        val loan = ByteArray(600_000) { 91 }
        for (fold in listOf(true, false)) {
            val data = ByteArray(540_013) { if (fold) 7 else (it % 91).toByte() }
            data.copyInto(loan)
            val saved = checkNotNull(encoder.packPrefix(loan, data.size, 128 * 1024))
            assertEquals(!fold, saved.deflated)
            assertEquals(data.size, saved.size)
            loan.fill(45)
            saved.restorePrefix(loan)
            assertArrayEquals(data, loan.copyOf(data.size))
            assertTrue((data.size until loan.size).all { loan[it] == 45.toByte() })
        }
        assertTrue(runCatching { encoder.packPrefix(loan, loan.size + 1, 128 * 1024) }.isFailure)
        val evidence = app.daiyu.android.context.HistoryReceiptEvidence
        val base = "abc".repeat(180000)
        for (text in listOf(base + "longer suffix", base + "🙂", "\u0000" + base, base)) {
            val saved = checkNotNull(evidence.packBody(text, encoder))
            assertEquals(text.toByteArray().size, saved.size)
            assertEquals(text, evidence.restoreBody(saved, saved.size == text.length))
        }
        assertNull(evidence.packBody(base + "\ud800", encoder))
    }

    @Test fun extremePrefixRestoreNeverOverwritesPreviousColumnTail() {
        val codec = PackedSqlBytes.Encoder()
        val slab = ByteArray(512 * 1024)
        val rows = listOf(ByteArray(slab.size) { 12 }, ByteArray(213451) { (it % 97).toByte() },
            ByteArray(175903) { 33 }, ByteArray(84921) { (it % 31).toByte() })
        for (row in rows) {
            val packed = checkNotNull(codec.pack(row, 128 * 1024))
            val tail = slab.copyOfRange(row.size, slab.size)
            packed.restorePrefix(slab)
            assertArrayEquals(row, slab.copyOf(packed.size))
            assertArrayEquals(tail, slab.copyOfRange(packed.size, slab.size))
            assertTrue(runCatching { packed.restorePrefix(ByteArray(row.size - 1)) }.isFailure)
            if (row.size < slab.size) assertTrue(runCatching { packed.restore(slab) }.isFailure)
        }
    }

    @Test fun smallStreamsKeepTwentySqlWitnessesWithoutExpandingTheLease() {
        val cache = RuntimeCheckpointReuse().apply { enablePacking() }
        val runs = List(21) { runFor("stream-$it") }
        val bytes = List(21) { ByteArray(256 * 1024) { offset -> (offset + it).toByte() } }
        repeat(20) { cache.committed(runs[it], "lease", bytes[it]) }
        repeat(20) { lane ->
            val stamp = RuntimeCheckpointStamp.of(runs[lane], "lease")
            assertSame(bytes[lane], cache.expectedPayload(stamp.message))
            assertNull(cache.preservation(stamp, false))
            assertNull(cache.preservation(stamp.copy(revision = 77), true))
            assertNotNull(cache.preservation(stamp, true))
        }
        cache.committed(runs.last(), "lease", bytes.last())
        assertTrue(cache.expectedPayload("stream-0").isEmpty())
        cache.committed(runs[0], "lease", ByteArray(256 * 1024 + 1))
        assertEquals(4, runs.count { cache.expectedPayload(it.message.id.value).isNotEmpty() })
        cache.clear()
        assertTrue(runs.all { cache.expectedPayload(it.message.id.value).isEmpty() })
        val tight = RuntimeCheckpointReuse(300 * 1024).apply { enablePacking() }
        repeat(5) { tight.committed(runs[it], "lease", bytes[it]) }
        assertEquals(1, runs.count { tight.expectedPayload(it.message.id.value).isNotEmpty() })
        tight.committed(runs[4].copy(phase = ExecutionPhase.TERMINAL), "lease", bytes[4])
        assertTrue(tight.expectedPayload("stream-4").isEmpty())
    }

    @Test fun extremePackedEvidenceRestoresExactBytesAcrossRotationAndDropsOnFailure() {
        val cache = RuntimeCheckpointReuse().apply { enablePacking() }
        val values = List(24) { n -> runFor("packed-$n") }
        fun raw(i: Int) = ByteArray(1_175_552) { 42 }.apply {
            this[3] = i.toByte(); this[8192 * 16 + i] = 0; this[lastIndex] = (i + 1).toByte()
        }
        values.forEachIndexed { i, value -> cache.committed(value, "lease", raw(i)) }
        values.forEachIndexed { i, value ->
            val stamp = RuntimeCheckpointStamp.of(value, "lease")
            assertArrayEquals(raw(i), cache.expectedPayload(stamp.message))
            assertNull(cache.preservation(stamp.copy(process = "other"), true))
            assertNull(cache.preservation(stamp, false))
            assertNotNull(cache.preservation(stamp, true))
        }
        cache.clear()
        assertTrue(values.all { cache.expectedPayload(it.message.id.value).isEmpty() })
        val codec = PackedSqlBytes.Encoder()
        val words = "多行🙂a\n\u0000".repeat(67001).toByteArray()
        val expected = words.copyOf()
        val bytes = checkNotNull(codec.pack(words, 131072))
        words.fill(3); bytes.restore(words); assertArrayEquals(expected, words)
        assertNull(codec.pack(kotlin.random.Random(19).nextBytes(512 * 1024), 8192))
    }

    // Fixed order separates a cache policy cliff from scheduler and transaction latency.
    @Test fun stressEqualBucketRotationAndMixedBudget() {
        for (sizes in listOf(listOf(1152), List(4) { 1152 }, List(8) { 1152 }, listOf(7296, 3392, 720, 800))) {
            val pressure = CheckpointPressure()
            val cache = RuntimeCheckpointReuse { pressure }
            val writer = CheckpointJsonWriter(checkpointBuffers = cache)
            val runs = sizes.indices.map { runFor("fixture-$it") }
            val prefixes = sizes.mapIndexed { i, size -> "$i:" + "x".repeat(size * 1024 - 2048) }
            val stats = JSONObject()
            var allocated = 0L
            var total = 0L
            repeat(8) { round ->
                for ((i, run) in runs.withIndex()) {
                    val key = run.message.id.value
                    val root = JSONObject().put("body", prefixes[i]).put("tail", "增🙂".repeat(round + 1))
                    val output = writer.writeRunningUtf8(root, RunCheckpointCodec.MAX_BYTES)
                    assertEquals(sizes[i] * 1024, output.size)
                    total += output.size
                    if (!writer.reusedPayload) allocated += output.size
                    check(runs.none { cache.expectedPayload(it.message.id.value) === output })
                    if (round > 0) {
                        val witness = cache.expectedPayload(key)
                        val stamp = RuntimeCheckpointStamp.of(run.copy(revision = round.toLong()), "process")
                        pressure.prior(cache.preservation(stamp, witness.isNotEmpty()) != null, witness.isNotEmpty())
                    }
                    cache.committed(run.copy(revision = round + 1L), "process", output)
                }
            }
            pressure.appendTo(stats)
            assertEquals(sizes.size * 7, stats.getInt("cp_proven_total") + stats.getInt("cp_absent_total"))
            stats.put("writers", sizes.size).put("largest_kib", sizes.maxOrNull()).put("writes", sizes.size * 8)
                .put("output_bytes", total).put("new_payload_bytes", allocated)
            println("CP_ROTATION $stats")
        }
    }

    @Test fun dictationWaitYieldsUntilLastTransactionEvenAfterFailureAndHonorsCancellation() = runBlocking {
        val writes = CheckpointWriteWindow()
        var saved = 0
        withTimeout(3000) {
            val waiting = writes.writing {
                val stopped = launch(start = CoroutineStart.UNDISPATCHED) { writes.awaitIdle(); saved += 100 }
                val next = launch(start = CoroutineStart.UNDISPATCHED) { writes.awaitIdle(); saved++ }
                assertEquals(0, saved)
                stopped.cancel()
                assertTrue(runCatching { writes.writing { error("rollback") } }.isFailure)
                kotlinx.coroutines.yield()
                assertEquals(0, saved)
                next
            }
            waiting.join()
            assertEquals(1, saved)
            assertTrue(runCatching { writes.writing { error("rollback") } }.isFailure)
            val idle = launch(start = CoroutineStart.UNDISPATCHED) { writes.awaitIdle(); saved++ }
            assertTrue(idle.isCompleted)
            assertEquals(2, saved)
        }
    }

    @Test fun evidenceHashesKeepExactUtf16UnitsAcrossCallsAndPartialChunks() {
        val hasher = CheckpointDisplayEvidence.EvidenceHasher()
        for (text in listOf("", "a".repeat(4095) + "🙂", "\uD800", "\uDC00", "中\u0000", "z".repeat(8192), "")) {
            val bytes = java.nio.ByteBuffer.allocate(2 * text.length)
            text.forEach { bytes.putChar(it) }
            val expected = java.security.MessageDigest.getInstance("SHA-256").digest(bytes.array())
                .joinToString("") { "%02x".format(it.toInt() and 255) }
            assertEquals(expected, hasher.hash(text))
        }
    }

    @Test fun displayHashesOnlyReuseTheSameImmutableInputAndNeverShareTheWorkingDigest() {
        val cache = CheckpointDisplayEvidence.DisplayHashes(1) // force every collision
        val original = "x".repeat(8192) + "尾\uD800"
        val equal = String(original.toCharArray())
        assertNotSame(original, equal)
        fun fresh() = lazy { CheckpointDisplayEvidence.EvidenceHasher() }
        val reference = CheckpointDisplayEvidence.EvidenceHasher()
        val first = fresh()
        assertEquals(reference.hash(original), cache.hash(original, first))
        assertTrue(first.isInitialized())
        val second = fresh()
        assertEquals(reference.hash(original), cache.hash(original, second))
        assertFalse(second.isInitialized())
        assertEquals(reference.hash(equal), cache.hash(equal, second))
        assertTrue(second.isInitialized())
        val changed = original.dropLast(1) + "\uDC00"
        assertEquals(reference.hash(changed), cache.hash(changed, fresh()))
        cache.clear()
        val after = fresh()
        assertEquals(reference.hash(changed), cache.hash(changed, after))
        assertTrue(after.isInitialized())
    }

    @Test fun capacityEvictionRetiresOnlyUnaliasedMatchingArraysWithinBudget() {
        val size = 512 * 1024
        val runs = (0..4).map { runFor("rotation-$it") }
        val payloads = runs.map { ByteArray(size) }
        fun fill(capacity: Int, arrays: List<ByteArray>): RuntimeCheckpointReuse {
            val reuse = RuntimeCheckpointReuse(capacity)
            runs.forEachIndexed { i, run -> reuse.committed(run, "process", arrays[i]) }
            return reuse
        }
        val cache = fill(5 * size, payloads)
        assertTrue(cache.expectedPayload(runs.first().message.id.value).isEmpty())
        val old = cache.takeRetired(size)
        assertSame(payloads.first(), old)
        assertNull(cache.takeRetired(size))
        checkNotNull(old).fill(1)
        for (i in 1..4) {
            assertSame(payloads[i], cache.expectedPayload(runs[i].message.id.value))
            assertEquals(0, payloads[i][0].toInt())
        }
        assertNull(fill(4 * size, payloads).takeRetired(size))
        assertNull(fill(5 * size, payloads.toMutableList().apply { this[1] = first() }).takeRetired(size))
        assertNull(fill(5 * size, payloads.toMutableList().apply { this[4] = first() }).takeRetired(size))
        assertNull(fill(6 * size, payloads.toMutableList().apply { this[4] = ByteArray(size + 1) }).takeRetired(size))
    }

    @Test fun smallAppendsDoNotForceEvictionOfALargerActiveBucket() {
        val n = 512 * 1024
        val a = runFor("big")
        val b = runFor("small")
        val cache = RuntimeCheckpointReuse(5 * n)
        val big = ByteArray(2 * n)
        val small = ByteArray(n)
        cache.committed(a, "process", big)
        cache.committed(b, "process", small)
        cache.committed(a.copy(revision = 2), "process", ByteArray(2 * n))
        cache.committed(b.copy(revision = 2), "process", ByteArray(n))
        assertNull(cache.takeRetired(n))
        assertSame(big, cache.takeRetired(2 * n))
        cache.committed(a.copy(revision = 3), "process", big)
        cache.committed(a.copy(revision = 4), "process", ByteArray(n))
        assertNull(cache.takeRetired(2 * n))
    }

    @Test fun onlyRetiredPayloadCanBeOverwrittenAndPaddingIsReset() {
        val cache = RuntimeCheckpointReuse()
        val writer = CheckpointJsonWriter(checkpointBuffers = cache)
        val limit = 1024 * 1024
        fun root(length: Int, fill: String) = org.json.JSONObject().put("body", fill.repeat(length))
        val first = writer.writeRunningUtf8(root(601000, "x"), limit)
        cache.committed(checkpoint(), "process", first)
        val second = writer.writeRunningUtf8(root(601000, "y"), limit)
        assertNotSame(first, second)
        cache.committed(checkpoint(2), "process", second)
        val next = root(600000, "z")
        val third = writer.writeRunningUtf8(next, limit)
        assertSame(first, third)
        assertTrue(writer.reusedPayload)
        assertArrayEquals(CheckpointJsonWriter().writeRunningUtf8(next, limit), third)
        assertSame(second, cache.expectedPayload("m"))
        assertArrayEquals(CheckpointJsonWriter().writeRunningUtf8(root(601000, "y"), limit), second)
        assertNull(cache.takeRetired(first.size))
        cache.committed(checkpoint(3), "process", third)
        assertNull(cache.takeRetired(third.size + 1))
        assertSame(second, cache.takeRetired(third.size))
        assertNull(cache.takeRetired(third.size))
        cache.committed(checkpoint(4), "process", second)
        cache.clear()
        assertNull(cache.takeRetired(third.size))
    }

    @Test fun fourAlternatingLengthsRetireWithinOneBudgetAndNeverReturnLiveProofs() {
        val n = 512 * 1024
        val runs = listOf("a", "b", "c", "d").map(::runFor)
        val cache = RuntimeCheckpointReuse(20 * n)
        val first = runs.indices.map { ByteArray((it + 1) * n) }
        val second = first.map { ByteArray(it.size) }
        runs.forEachIndexed { i, run -> cache.committed(run, "process", first[i]) }
        runs.forEachIndexed { i, run -> cache.committed(run.copy(revision = 2), "process", second[i]) }
        for (i in listOf(1, 3, 0, 2)) {
            assertSame(first[i], cache.takeRetired(first[i].size))
            assertNull(cache.takeRetired(first[i].size))
            assertSame(second[i], cache.expectedPayload(runs[i].message.id.value))
        }
        cache.committed(runs[0], "process", first[0])
        cache.committed(runs[1], "process", second[0])
        assertNull(cache.takeRetired(n))
        assertSame(second[0], cache.expectedPayload("b"))
        val tight = RuntimeCheckpointReuse(3 * n)
        tight.committed(runs[0], "process", first[0])
        tight.committed(runs[0], "process", second[0])
        tight.committed(runs[1], "process", first[1])
        assertNull(tight.takeRetired(n))
        assertSame(second[0], tight.expectedPayload("a"))
    }

    @Test fun retiredBuffersNeverDisplaceProofsOrAliasAnotherRun() {
        val n = 512 * 1024
        val one = ByteArray(n)
        val two = ByteArray(n)
        val cache = RuntimeCheckpointReuse(3 * n)
        cache.committed(runFor("a"), "process", one)
        cache.committed(runFor("b"), "process", one)
        cache.committed(runFor("a"), "process", two)
        assertNull(cache.takeRetired(n))
        assertSame(one, cache.expectedPayload("b"))
        cache.committed(runFor("a"), "process", two)
        assertNull(cache.takeRetired(n))
        cache.committed(runFor("a"), "process", ByteArray(n))
        cache.committed(runFor("a").copy(phase = ExecutionPhase.TERMINAL), "process", two)
        assertNull(cache.takeRetired(n))
        val tight = RuntimeCheckpointReuse(n)
        tight.committed(checkpoint(), "process", one)
        tight.committed(checkpoint(2), "process", two)
        assertNull(tight.takeRetired(n))
        assertSame(two, tight.expectedPayload("m"))
    }

    @Test fun aThousandCommittedAppendsReuseOnlyTheProvenPreviousFacts() {
        val cache = RuntimeCheckpointReuse()
        var previous = checkpoint()
        var encoded = "数🙂".repeat(120_000).toByteArray(Charsets.UTF_8)
        cache.committed(previous, "process", encoded)
        var misses = 0
        repeat(1_000) { index ->
            assertSame(encoded, cache.expectedPayload("m"))
            val facts = cache.preservation(RuntimeCheckpointStamp.of(previous, "process"), true)
            if (facts == null) misses++
            val next = previous.copy(revision = previous.revision + 1,
                message = previous.message.copy(blocks = listOf(MessageBlock.Text("text", "append-$index"))))
            facts?.preserve(next)
            encoded = encoded + index.toString().toByteArray(Charsets.UTF_8)
            cache.committed(next, "process", encoded)
            previous = next
        }
        assertEquals("Every byte-proven commit must reuse the previous facts", 0, misses)
        assertNull(cache.preservation(RuntimeCheckpointStamp.of(previous, "process"), false))
    }

    @Test fun screenshotSizedCheckpointsKeepOneBoundedPreviousPayloadAcrossStreamingCommits() {
        val cache = RuntimeCheckpointReuse()
        val encoded = ByteArray(13_709_122) { 'x'.code.toByte() }
        var previous = checkpoint()
        repeat(100) {
            cache.committed(previous, "process", encoded)
            assertSame(encoded, cache.expectedPayload("m"))
            val stamp = RuntimeCheckpointStamp.of(previous, "process")
            val facts = cache.preservation(stamp, true)
            assertNotNull(facts)
            assertNull(cache.preservation(stamp, false))
            previous = previous.copy(revision = previous.revision + 1)
            facts!!.preserve(previous)
        }
        cache.committed(previous, "process", ByteArray(16 * 1024 * 1024 + 1))
        assertArrayEquals(ByteArray(0), cache.expectedPayload("m"))
        assertNull(cache.preservation(RuntimeCheckpointStamp.of(previous, "process"), true))
        cache.committed(previous, "process", encoded)
        cache.committed(previous.copy(phase = ExecutionPhase.TERMINAL), "process", encoded)
        assertArrayEquals(ByteArray(0), cache.expectedPayload("m"))
    }

    @Test fun everyIdentityAndMetadataFieldMustMatchInsideTheTransaction() {
        val cache = RuntimeCheckpointReuse(); val value = checkpoint()
        cache.committed(value, "process", "encoded".toByteArray(Charsets.UTF_8))
        val stamp = RuntimeCheckpointStamp.of(value, "process")
        for (different in listOf(stamp.copy(message = "other"), stamp.copy(conversation = "other"),
            stamp.copy(run = "other"), stamp.copy(owner = "other"), stamp.copy(process = "other"),
            stamp.copy(revision = 2), stamp.copy(phase = ExecutionPhase.BOUNDARY.name))) {
            assertNull(cache.preservation(different, true))
        }
        assertArrayEquals(ByteArray(0), cache.expectedPayload("other"))
        assertNotNull(cache.preservation(stamp, true))
        assertNull(cache.preservation(stamp, false))
    }

    @Test fun clearTerminalOversizeAndNewLeaseCannotReuseOldFacts() {
        val value = checkpoint(); val stamp = RuntimeCheckpointStamp.of(value, "process")
        val cache = RuntimeCheckpointReuse(maxBytes = 3)
        cache.committed(value, "process", "123".toByteArray(Charsets.UTF_8)); assertNotNull(cache.preservation(stamp, true))
        cache.committed(value, "process", "1234".toByteArray(Charsets.UTF_8)); assertNull(cache.preservation(stamp, true))
        assertArrayEquals(ByteArray(0), cache.expectedPayload("m"))
        cache.committed(value, "process", "123".toByteArray(Charsets.UTF_8)); cache.clear(); assertNull(cache.preservation(stamp, true))
        assertNull(RuntimeCheckpointReuse().preservation(stamp, true))
        cache.committed(value.copy(phase = ExecutionPhase.TERMINAL), "process", "123".toByteArray(Charsets.UTF_8))
        assertArrayEquals(ByteArray(0), cache.expectedPayload("m"))
    }

    private fun runFor(id: String) = checkpoint().let { base ->
        base.copy(message = base.message.copy(id = MessageId(id), conversationId = ConversationId("c-$id"),
            runId = RunId("r-$id")), context = base.context!!.copy(compactions = if (id == "b") 2 else 1))
    }

    @Test fun preEntryClockStopsAtMonitorEvenAcrossVisitsAndOnRejectedAdmission() {
        val clock = CheckpointPressure.EventClock()
        assertEquals(0L, clock.beforeEntryNs())
        clock.submitting()
        val first = clock.beforeEntryNs()
        Thread.sleep(2)
        val second = clock.beforeEntryNs()
        assertTrue(second > first)
        clock.enter()
        val entered = clock.beforeEntryNs()
        assertTrue(entered >= second)
        clock.prepared()
        clock.acquired()
        clock.end()
        clock.endSubmission()
        assertEquals(entered, clock.beforeEntryNs())
        val previous = clock.snapshot()
        assertEquals(1L, previous[2])
        clock.submitting()
        Thread.sleep(2)
        clock.endSubmission()
        val rejected = clock.beforeEntryNs()
        assertTrue(rejected > entered)
        clock.endSubmission()
        assertEquals(rejected, clock.beforeEntryNs())
        assertArrayEquals(previous, clock.snapshot())
    }

    @Test fun speculativeWorkIsChargedBeforeMonitorAndFailureLeavesNoPendingAdmission() {
        val monitor = Any()
        val pressure = CheckpointPressure()
        val failure = IllegalStateException("preflight")
        fun snapshot() = JSONObject().also { pressure.appendTo(it) }
        val caught = runCatching {
            withCheckpointMonitor(monitor, pressure, beforeLock = { throw failure }) { fail() }
        }.exceptionOrNull()
        assertSame(failure, caught)
        assertEquals(0, snapshot().getInt("cp_pending"))
        assertEquals(0L, snapshot().getLong("cp_admitted_total"))
        withCheckpointMonitor(monitor, pressure, beforeLock = {
            assertFalse(Thread.holdsLock(monitor))
            assertEquals(1, snapshot().getInt("cp_pending"))
            Thread.sleep(5)
        }) {
            assertTrue(Thread.holdsLock(monitor))
            assertEquals(0, snapshot().getInt("cp_pending"))
            assertTrue(snapshot().getLong("cp_wait_us_total") >= 1000L)
        }
        var ran = false
        withCheckpointMonitor(monitor, null, beforeLock = { ran = true }) { assertTrue(ran) }
    }

    @Test fun checkpointPressureSeparatesMonitorEntryFromCommitAndPropagatesFailures() {
        val monitor = Any()
        val pressure = CheckpointPressure()
        fun snapshot() = JSONObject().also { pressure.appendTo(it) }
        val done = java.util.concurrent.FutureTask<Boolean> {
            withCheckpointMonitor(monitor, pressure) {
                Thread.holdsLock(monitor) && snapshot().getInt("cp_pending") == 0
            }
        }
        synchronized(monitor) {
            val worker = Thread(done).apply { isDaemon = true; start() }
            val start = System.nanoTime()
            while (worker.state != Thread.State.BLOCKED && System.nanoTime() - start < 5_000_000_000L) Thread.sleep(1)
            assertEquals(1, snapshot().getInt("cp_pending"))
            assertEquals(0L, snapshot().getLong("cp_admitted_total"))
        }
        assertTrue(done.get(5, java.util.concurrent.TimeUnit.SECONDS))
        val failure = IllegalStateException("test")
        try { withCheckpointMonitor(monitor, pressure) { throw failure } }
        catch (caught: IllegalStateException) { assertSame(failure, caught) }
        assertTrue(withCheckpointMonitor(monitor, null) { Thread.holdsLock(monitor) })
        assertEquals(2L, snapshot().getLong("cp_admitted_total"))
        val before = snapshot().getLong("cp_held_us_total")
        val caught = runCatching { withCheckpointMonitor(monitor, pressure) {
            val start = pressure.mark()
            Thread.sleep(5)
            pressure.encoded(start)
            throw failure
        } }.exceptionOrNull()
        assertSame(failure, caught)
        assertTrue(snapshot().getLong("cp_encode_us_total") > 0L)
        assertTrue(snapshot().getLong("cp_held_us_total") - before >= snapshot().getLong("cp_encode_us_total"))
        assertEquals(0, snapshot().getInt("cp_pending"))
        assertTrue(snapshot().getLong("cp_wait_us_total") > 0L)
    }

    @Test fun retiredBufferMetricsDistinguishBudgetLengthAndReuseWithoutChangingProofs() {
        val size = 512 * 1024
        val pressure = CheckpointPressure()
        val cache = RuntimeCheckpointReuse(size * 2) { pressure }
        val first = ByteArray(size)
        val second = ByteArray(size)
        val next = ByteArray(size)
        cache.committed(checkpoint(), "process", first)
        cache.committed(checkpoint(2), "process", second)
        assertNull(cache.takeRetired(size + 1))
        assertSame(first, cache.takeRetired(size))
        cache.committed(runFor("fixture"), "process", first)
        cache.committed(checkpoint(3), "process", next)
        assertNull(cache.takeRetired(size))
        assertSame(next, cache.expectedPayload("m"))
        val row = JSONObject().also { pressure.appendTo(it) }
        assertEquals(1L, row.getLong("cp_retire_budget_total"))
        assertEquals(1L, row.getLong("cp_retire_added_total"))
        assertEquals(1L, row.getLong("cp_retire_other_size_total"))
        assertEquals(1L, row.getLong("cp_retire_hit_total"))
        assertEquals(0L, row.getLong("cp_retire_cleared_total"))
    }

    @Test fun eightInterleavedRunsExposeMissingProofsWithoutKeepingPayloadsOrIdentitiesInMetrics() {
        val pressure = CheckpointPressure()
        val cache = RuntimeCheckpointReuse()
        val runs = (0 until 8).map { runFor("fixture-$it") }
        repeat(3) { round ->
            runs.forEach { run ->
                val stamp = RuntimeCheckpointStamp.of(run.copy(revision = round.toLong().coerceAtLeast(1L)), "process")
                val candidate = cache.expectedPayload(stamp.message)
                if (round != 0) {
                    val facts = cache.preservation(stamp, candidate.isNotEmpty())
                    pressure.prior(facts != null, candidate.isNotEmpty())
                }
                cache.committed(run.copy(revision = round + 1L), "process", byteArrayOf(1))
            }
        }
        val stamp = RuntimeCheckpointStamp.of(runs.last().copy(revision = 3L), "process")
        for (equal in listOf(true, false)) {
            pressure.prior(cache.preservation(stamp, equal) != null, cache.expectedPayload(stamp.message).isNotEmpty())
        }
        val row = JSONObject().also { pressure.appendTo(it) }
        assertEquals(16L, row.getLong("cp_absent_total"))
        assertEquals(1L, row.getLong("cp_proven_total"))
        assertEquals(1L, row.getLong("cp_mismatch_total"))
        // Exact privacy allowlist: a new metric needs review, even if it is numeric.
        val allowed = setOf(
            "cp_pending", "cp_admitted_total", "cp_index_charge_high",
            "cp_link_cold", "cp_link_writes", "cp_frame_reads",
            "cp_frame_bytes", "cp_wait_us_total", "cp_proven_total",
            "cp_absent_total", "cp_mismatch_total", "cp_retire_budget_total",
            "cp_retire_added_total", "cp_retire_cleared_total", "cp_retire_other_size_total",
            "cp_retire_hit_total", "cp_bound_blocks_bytes_total", "cp_history_read_bytes_total",
            "cp_wide_prior_b", "cp_wide_rebuilt_total",
            "cp_held_us_total", "cp_encode_us_total", "cp_prior_us_total",
            "cp_row_us_total", "cp_write_us_total", "cp_projected",
            "cp_new_payload_b", "cp_reuse_payload_b", "cp_new_column_b",
            "cp_reuse_column_b", "cp_new_scratch_b", "cp_reuse_scratch_b",
            "cp_packed", "cp_small", "cp_medium",
            "cp_large", "cp_four", "cp_before_rows_us",
            "cp_finish_us", "cp_publish_us",
        )
        assertEquals(allowed, row.keys().asSequence().toSet())
        assertTrue(row.keys().asSequence().all { row.get(it) is Number })
        assertFalse(row.toString().contains("fixture"))
        val fresh = JSONObject().also { CheckpointPressure().appendTo(it) }
        assertEquals(allowed, fresh.keys().asSequence().toSet())
        assertTrue(fresh.keys().asSequence().all { fresh.getLong(it) == 0L })
    }

    @Test fun alternatingRunsReuseOnlyTheirOwnByteProvenFacts() {
        val cache = RuntimeCheckpointReuse(maxBytes = 8)
        val runs = listOf(runFor("a"), runFor("b"))
        val payloads = listOf(ByteArray(5), ByteArray(3))
        repeat(100) { round ->
            runs.forEachIndexed { i, run ->
                if (round > 0) {
                    val previous = run.copy(revision = round.toLong())
                    val stamp = RuntimeCheckpointStamp.of(previous, "process")
                    assertSame(payloads[i], cache.expectedPayload(stamp.message))
                    assertNull(cache.preservation(stamp, false))
                    assertNull(cache.preservation(stamp.copy(revision = stamp.revision + 1), true))
                    val facts = checkNotNull(cache.preservation(stamp, true))
                    facts.preserve(previous)
                    assertEquals(i == 1, runCatching { facts.preserve(runs.first()) }.isFailure)
                }
                cache.committed(run.copy(revision = round + 1L), "process", payloads[i])
            }
        }
    }

    @Test fun totalBudgetAndEntryLimitFollowCommitOrderAndOnlyRetireTheAffectedRun() {
        val cache = RuntimeCheckpointReuse(maxBytes = 10)
        fun put(id: String, size: Int) = cache.committed(runFor(id), "process", ByteArray(size))
        fun sizes() = listOf("a", "b", "c", "d", "e").map { cache.expectedPayload(it).size }
        put("a", 4); put("b", 3); put("a", 5); put("c", 2)
        assertEquals(listOf(5, 3, 2, 0, 0), sizes())
        put("d", 4)
        assertEquals(listOf(0, 0, 2, 4, 0), sizes())
        put("c", 11)
        assertEquals(listOf(0, 0, 0, 4, 0), sizes())
        put("a", 1); put("b", 1); put("c", 1); put("e", 1)
        assertEquals(listOf(1, 1, 1, 0, 1), sizes())
        cache.committed(runFor("b").copy(phase = ExecutionPhase.TERMINAL), "process", ByteArray(1))
        assertEquals(listOf(1, 0, 1, 0, 1), sizes())
        cache.clear()
        assertEquals(List(5) { 0 }, sizes())
        put("b", 10)
        assertEquals(10, cache.expectedPayload("b").size)
    }

    @Test fun preservationKeepsAllFiveOriginalFailureConditions() {
        val prior = checkpoint(); val facts = CheckpointPreservation.capture(prior)
        fun rejected(code: String, next: RunCheckpoint) {
            val failure = runCatching { facts.preserve(next) }.exceptionOrNull()
            assertTrue(failure is IllegalStateException)
            assertEquals(code, failure!!.message)
        }
        facts.preserve(prior.copy(revision = 2))
        rejected("main_request_coverage_dropped", prior.copy(usageRequests = emptyList()))
        rejected("summary_usage_changed_after_handoff", prior.copy(usage = emptyList()))
        rejected("runtime_compaction_dropped", prior.copy(context = prior.context!!.copy(compactions = 0)))
        rejected("runtime_summary_admission_dropped", prior.copy(context = prior.context!!.copy(summaries = emptyList())))
        val unadmitted = RequestCheckpoint("unadmitted", "a", "owner", RequestOperation.NEXT)
        rejected("runtime_summary_without_admission", prior.copy(usage = prior.usage +
            RequestUsageCheckpoint(unadmitted, ModelEvent.Usage(3, 2, 0), UsageRequestSource.SUMMARY)))
    }

    @Test fun capturedFactsDoNotAliasCallerCollections() {
        val base = checkpoint()
        val requests = base.usageRequests.toMutableList(); val usage = base.usage.toMutableList()
        val summaries = base.context!!.summaries.toMutableList()
        val mutable = base.copy(usageRequests = requests, usage = usage,
            context = base.context!!.copy(summaries = summaries))
        val facts = CheckpointPreservation.capture(mutable)
        requests.clear(); usage.clear(); summaries.clear()
        val rejected = runCatching { facts.preserve(mutable) }.exceptionOrNull()
        assertEquals("main_request_coverage_dropped", rejected!!.message)
        assertEquals("summary_usage_changed_after_handoff",
            runCatching { facts.preserve(base.copy(usage = usage)) }.exceptionOrNull()!!.message)
        assertEquals("runtime_summary_admission_dropped",
            runCatching { facts.preserve(base.copy(context = base.context!!.copy(summaries = summaries))) }
                .exceptionOrNull()!!.message)
        facts.preserve(base)
    }

    @Test fun mutationBetweenEncodingAndCachePublicationCannotChangeTheFrozenFacts() {
        val base = checkpoint()
        val requests = base.usageRequests.toMutableList()
        val usage = base.usage.toMutableList()
        val summaries = base.context!!.summaries.toMutableList()
        val input = base.copy(usageRequests = requests, usage = usage,
            context = base.context!!.copy(summaries = summaries))
        val frozen = CheckpointPreservation.freeze(input)
        requests.clear(); usage.clear(); summaries.clear()
        assertEquals(base, frozen)
        val cache = RuntimeCheckpointReuse()
        cache.committed(frozen, "process", "encoded-from-frozen".toByteArray(Charsets.UTF_8))
        val facts = cache.preservation(RuntimeCheckpointStamp.of(frozen, "process"), true)!!
        facts.preserve(base)
        assertEquals("summary_usage_changed_after_handoff",
            runCatching { facts.preserve(base.copy(usage = emptyList())) }.exceptionOrNull()!!.message)
        assertEquals("runtime_summary_admission_dropped",
            runCatching { facts.preserve(base.copy(context = base.context!!.copy(summaries = emptyList()))) }
                .exceptionOrNull()!!.message)
    }

    @Test fun currentOwnerSummaryUsageMayGrowOnlyAfterAdmission() {
        val base = checkpoint(); val own = RequestCheckpoint("own-summary", "s", "owner", RequestOperation.NEXT)
        val next = base.copy(context = base.context!!.copy(summaries = base.context!!.summaries + own),
            usage = base.usage + RequestUsageCheckpoint(own, ModelEvent.Usage(8, 4, 0), UsageRequestSource.SUMMARY))
        CheckpointPreservation.capture(base).preserve(next)
        CheckpointPreservation.capture(next).preserve(next.copy(usage = base.usage))
    }
}
