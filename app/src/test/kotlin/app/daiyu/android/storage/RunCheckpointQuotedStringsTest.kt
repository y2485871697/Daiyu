package app.daiyu.android.storage

import app.daiyu.android.domain.*
import app.daiyu.android.domain.runtime.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

open class RunCheckpointQuotedStringsTest {
    private val call = ToolInvocation(ToolCallId("screen-call"), "screen", "{\"screen\":true}")
    private val result = ("screen 中文 \"\\/\n\u0000".repeat(2500)).take(30_000)
    private fun fresh(text: String) = String(text.toCharArray())
    private fun checkpoint(output: String = result, text: String = "stream"): RunCheckpoint {
        val message = Message(MessageId("assistant"), ConversationId("c"), RunId("r"), "assistant",
            listOf(MessageBlock.Tool(call, fresh(output)), MessageBlock.Text("text", text)), RunStatus.RUNNING)
        val prior = message.copy(id = MessageId("prior"), status = RunStatus.COMPLETED,
            blocks = listOf(MessageBlock.Tool(call, fresh(output))))
        return RunCheckpoint(message, listOf(prior), ExecutionPhase.STREAMING,
            listOf(ToolRecord(call, ToolDisposition.SUCCEEDED, fresh(output))),
            listOf(ToolOutput(call.id, fresh(output))), owner = "owner", revision = 1)
    }

    private fun assertEquivalent(value: RunCheckpoint, writer: CheckpointJsonWriter): String {
        val legacy = RunCheckpointCodec.encode(value)
        val actual = RunCheckpointCodec.encode(value, writer)
        assertArrayEquals(legacy.toByteArray(Charsets.UTF_8), RunCheckpointCodec.encodeUtf8(value, writer))
        assertEquals(legacy, actual)
        assertArrayEquals(legacy.toByteArray(Charsets.UTF_8), actual.toByteArray(Charsets.UTF_8))
        assertEquals(RunCheckpointCodec.decode(legacy), RunCheckpointCodec.decode(actual))
        return actual
    }

    @Test fun coldWireRequiresEveryCodeUnitAndDoesNotShareAcrossOwners() {
        val head = "{\"type\":\"function_call_output\",\"call_id\":\"call\",\"output\":\""
        val text = "Aa".repeat(1400) + "\b\u000c\t\n\r\u001a\"\\/🙂中\ud800"
        val raw = head + "Aa".repeat(1400) + "\\b\\f\\t\\n\\r\\u001a\\\"\\\\\\/🙂中\ud800\"}"
        val candidates = mutableMapOf("call" to text)
        val link = checkNotNull(ColdReceiptWire.match(raw, candidates) { null })
        assertEquals(raw, link.rebuild())
        for (alternate in listOf(raw.dropLast(2) + "x\"}", raw.replace("\\/", "/"),
            raw.replace("\\u001a", "\\u001A"), " $raw", raw + " ", raw.replace("call_id", "bad_id"))) {
            assertNull(ColdReceiptWire.match(alternate, candidates) { error("unproven result") })
        }
        val collision = text.replace("Aa", "BB")
        assertEquals(text.hashCode(), collision.hashCode())
        candidates["call"] = collision
        assertNull(ColdReceiptWire.match(raw, candidates) { null })
        assertEquals(raw, link.rebuild())
    }

    @Test fun structuralChecksDoNotInflateBodiesOrLoseImageAndToolIdentity() {
        fun unreadable(): String = error("payload requested during structure-only check")
        val text = HistoryLeafList.PackedText("id", ::unreadable)
        val tool = HistoryLeafList.PackedTool(MessageBlock.Tool(call), ::unreadable, ::unreadable)
        val owner = MessageImageOwner("c", "assistant")
        val image = MessageBlock.Image(MessageImageReference(owner, "12345678-0000-0000-0000-000000000001",
            "image/png", 4, "a".repeat(64), 1, 1))
        val imageLeaf: () -> MessageBlock = { image }
        fun make(vararg slots: () -> MessageBlock): List<MessageBlock> =
            object : HistoryLeafList<MessageBlock>(slots.toList()) {}
        val row = checkpoint().message
        fun withSegment(blocks: List<MessageBlock>) = row.copy(blocks = blocks, historySegments = listOf(
            MessageHistorySegment(row.id, row.role, blocks)))
        val good = withSegment(make(text, tool, imageLeaf))
        MessageHistory.validate(listOf(good))
        assertEquals(3, MessageHistory.expand(listOf(good)).single().blocks.size)
        fun rejects(block: () -> Unit) {
            assertTrue(runCatching(block).exceptionOrNull() is IllegalArgumentException)
        }
        rejects { MessageHistory.validateOwner(withSegment(make(tool, text, tool))) }
        rejects { MessageHistory.validateOwner(withSegment(make(HistoryLeafList.PackedText(" ", ::unreadable)))) }
        rejects { MessageHistory.validateOwner(withSegment(make(text, imageLeaf, imageLeaf))) }
        rejects { MessageImages.validate(good.copy(conversationId = ConversationId("different"))) }
        rejects { MessageHistory.validateSegment(good.historySegments.single().copy(role = Message.USER_ROLE)) }
        rejects { MessageHistory.validateOwner(withSegment(make(text, { MessageBlock.Video("opaque", "video/mp4",
            7, "b".repeat(64), 1000, 16, 8) }))) }
        assertTrue(runCatching { good.blocks.first() }.exceptionOrNull() is IllegalStateException)
    }

    @Test fun coldSqlComparisonsIncludeLastUnitEscapesNullsAndSegmentMetadata() {
        val text = ("abc\u0000界🙂\ud800\\/\"\n".repeat(20000)) + "A"
        val escaped = text.replace("\\", "\\\\").replace("/", "\\/").replace("\"", "\\\"")
            .replace("\n", "\\n").replace("\u0000", "\\u0000")
        val head = "{\"type\":\"function_call_output\",\"call_id\":\"screen-call\",\"output\":\""
        val raw = head + escaped + "\"}"
        val longCall = call.copy(arguments = "arg".repeat(20000))
        val blocks = listOf(MessageBlock.Text("text", "a".repeat(200000)), MessageBlock.Tool(longCall, text))
        val answers = listOf(raw, "item".repeat(44000))
        val original = MessageHistorySegment(MessageId("assistant"), "assistant", blocks, answers, createdAt = 7L)
        val packed = RetainedHistory().add(checkpoint().message.copy(blocks = blocks, protocolItems = answers,
            historySegments = listOf(original))).historySegments.single()
        assertEquals(1, (packed.protocolItems as ColdHistoryList<*>).linkedReceipts())
        val compare = ColdHistoryList.Comparison()
        assertTrue(compare.segment(packed, original))
        assertFalse(compare.segment(packed, original.copy(createdAt = 8L)))
        assertFalse(compare.segment(packed, original.copy(role = Message.USER_ROLE)))
        assertFalse(compare.segment(packed, original.copy(reportedReasoning = listOf(ReportedReasoning("r", "r")))))
        assertFalse(compare.block(packed.blocks, 0, MessageBlock.Text("text", "a".repeat(199999) + "b")))
        for (different in listOf(MessageBlock.Tool(longCall, null), MessageBlock.Tool(longCall, text.dropLast(1) + "B"),
            MessageBlock.Tool(longCall.copy(arguments = longCall.arguments.dropLast(1) + "x"), text),
            MessageBlock.Tool(longCall.copy(id = ToolCallId("other")), text))) {
            assertFalse(compare.block(packed.blocks, 1, different))
        }
        for (different in listOf(raw.replace("screen-call", "screen-calm"), raw.replace("\\/", "/"),
            raw.dropLast(3) + "B\"}", raw + " ")) assertFalse(compare.item(packed.protocolItems, 0, different))
        assertFalse(compare.item(packed.protocolItems, 1, answers[1].dropLast(1) + "x"))
        assertTrue(compare.segment(packed, original))
        assertFalse(ColdHistoryList.unresolved(packed.blocks))
        val pending = RetainedHistory().add(checkpoint().message.copy(blocks = listOf(MessageBlock.Tool(longCall))))
        assertTrue(ColdHistoryList.unresolved(pending.blocks))
        val huge = RetainedHistory().add(checkpoint().message.copy(historySegments = listOf(original.copy(
            protocolItems = listOf("a".repeat(1_000_001)))))).historySegments.single()
        assertTrue(runCatching { MessageHistoryCodec.validateSegment(huge) }.isFailure)
    }

    @Test fun coldPositionsKeepInvocationAndVideosWithoutReadingPackedBodies() {
        val large = "abc中文\u0000🙂".repeat(20000)
        val longCall = call.copy(arguments = "prefix$large")
        val video = MessageBlock.Video("opaque", "video/mp4", 7L, "a".repeat(64), 1000L, 16, 8)
        val blocks = listOf(MessageBlock.Text("small", "intro"), video, MessageBlock.Text("large", large),
            MessageBlock.Tool(call, large), MessageBlock.Tool(longCall, "short"), video)
        val original = checkpoint().message.copy(blocks = blocks)
        val cold = RetainedHistory().add(original).blocks
        assertTrue(cold is ColdHistoryList<*>)
        assertEquals(listOf(video, video), ColdHistoryList.videos(cold))
        var ordinary = 0
        val positions = ColdHistoryList.positions(cold) { block ->
            ordinary++
            when (block) {
                is MessageBlock.Text -> block.copy(text = "")
                is MessageBlock.Video -> block
                else -> error("unexpected packed leaf")
            }
        }
        assertEquals(3, ordinary)
        assertEquals(listOf(MessageBlock.Text("small", ""), video, MessageBlock.Text("large", ""),
            MessageBlock.Tool(call, null), MessageBlock.Tool(longCall, null), video), positions)
        assertEquals(blocks, cold)
    }

    @Test fun multiToolLinksSurviveFreezeAndStreamedLegacyCutWithExactBytes() {
        val codec = app.daiyu.android.context.ArchiveCodec
        val id = MessageId("row")
        val body = "abc中文🙂".repeat(7000)
        fun block(i: Int) = MessageBlock.Tool(ToolInvocation(ToolCallId("call-$i"), "probe", "{}"), "$body$i")
        fun raw(i: Int) = "{\"type\":\"function_call_output\",\"call_id\":\"call-$i\",\"output\":\"$body$i\"}"
        val blocks = List(3, ::block)
        val items = listOf(raw(1), "extra", raw(0), raw(2) + " ")
        val a = MessageHistorySegment(id, Message.ASSISTANT_ROLE, blocks.take(2), items.take(3))
        val b = a.copy(blocks = blocks.drop(2), protocolItems = listOf(raw(2)))
        val row = Message(id, ConversationId("c"), RunId("r"), Message.ASSISTANT_ROLE,
            blocks, RunStatus.COMPLETED, protocolItems = items, historySegments = listOf(a, b))
        val cold = RetainedHistory().add(row)
        val frozen = app.daiyu.android.context.freezeContextMessages(listOf(cold)).single()
        assertEquals(row, frozen)
        assertEquals(2, (cold.protocolItems as ColdHistoryList<*>).linkedReceipts())
        assertEquals(3, frozen.historySegments.sumOf { (it.protocolItems as ColdHistoryList<*>).linkedReceipts() })
        assertEquals(3L * (body.length + 1), (frozen.blocks as ColdHistoryList<*>).bodyUnits)
        val user = Message(MessageId("user"), row.conversationId, row.runId, Message.USER_ROLE,
            listOf(MessageBlock.Text("q", "q\u0000\n")), RunStatus.COMPLETED)
        for (early in listOf(user, user.copy(blocks = listOf(MessageBlock.Text("q", "bad\ud800"))))) {
            val rows = listOf(early, frozen)
            val expected = codec.encodeDocument(listOf(early, row), 2)
            val sink = java.io.ByteArrayOutputStream()
            assertEquals(expected.size.toLong(), codec.writeActionPrefix(rows, 2, sink, expected.size))
            assertArrayEquals(expected, sink.toByteArray())
            reject { codec.writeActionPrefix(rows, 2, java.io.ByteArrayOutputStream(), expected.size - 1) }
        }
        reject { codec.writeActionPrefix(listOf(user, user), 1, java.io.ByteArrayOutputStream()) }
        reject { codec.writeActionPrefix(listOf(user), 2, java.io.ByteArrayOutputStream()) }
    }

    @Test fun coldListsKeepReusableIdentityAndExactBytesInBothHistoryModes() {
        val live = Message(MessageId("live"), ConversationId("cold"), RunId("live"), Message.ASSISTANT_ROLE,
            emptyList(), RunStatus.RUNNING)
        val retained = RetainedHistory()
        val history = List(8) { i ->
            retained.add(Message(MessageId("u$i"), live.conversationId, RunId("r$i"), Message.USER_ROLE,
                listOf(MessageBlock.Text("text", "归档$i".repeat(7000))), RunStatus.COMPLETED))
        }
        assertTrue(history.all { it.blocks is ColdHistoryList<*> })
        for (logical in listOf(false, true)) {
            val value = RunCheckpoint(live, history, ExecutionPhase.STREAMING, owner = "writer", revision = 1L,
                logicalTail = logical)
            val writer = CheckpointJsonWriter()
            val reference = RunCheckpointCodec.encodeUtf8(value, CheckpointJsonWriter())
            val initial = checkNotNull(ProjectedHistoryPrefix.plan(value, null) { error("no previous bytes") })
            val bytes = RunCheckpointCodec.encodeUtf8(value, writer, projection = initial)
            assertArrayEquals(reference, bytes)
            val prior = checkNotNull(initial.result)
            val hit = checkNotNull(ProjectedHistoryPrefix.plan(value, prior) { bytes })
            assertTrue(hit.reused)
            assertArrayEquals(reference, RunCheckpointCodec.encodeUtf8(value, writer, projection = hit))
            assertTrue(checkNotNull(hit.result).emittedFrom(prior))
        }
    }

    @Test fun segmentProofChecksParentAndChildIndependentlyAndStopsAtTheFrameBudget() {
        val leaf = MessageBlock.Text("id", "same")
        val parent = mutableListOf(leaf)
        val child = mutableListOf(leaf)
        val part = MessageHistorySegment(MessageId("old"), Message.ASSISTANT_ROLE, child)
        val segments = mutableListOf(part)
        val row = Message(part.messageId, ConversationId("c"), RunId("r"), part.role, parent, RunStatus.COMPLETED,
            historySegments = segments)
        val history = listOf(row)
        val (stable, proof) = checkNotNull(ProjectedHistoryPrefix.freezeEntire(history))
        assertTrue(proof.matchesEntire(history))
        assertEquals(256 + 256 + 64 + 128, proof.charge)
        child[0] = leaf.copy()
        assertFalse(proof.matchesEntire(history))
        child[0] = leaf
        parent[0] = leaf.copy()
        assertFalse(proof.matchesEntire(history))
        parent[0] = leaf
        segments[0] = part.copy()
        assertFalse(proof.matchesEntire(history))
        segments.clear(); parent.clear(); child.clear()
        assertSame(leaf, stable.single().blocks.single())
        assertSame(leaf, stable.single().historySegments.single().blocks.single())
        val large = part.copy(blocks = List(2048) { leaf })
        var visits = 0
        val many = object : AbstractList<MessageHistorySegment>() {
            override val size = 100
            override fun get(index: Int): MessageHistorySegment { visits++; return large }
        }
        assertNull(ProjectedHistoryPrefix.freezeEntire(listOf(row.copy(historySegments = many))))
        assertEquals(2, visits)
    }

    @Test fun realCodecQuotesFourCopiesOnceAcrossOneHundredStreamingCheckpoints() {
        val writer = CheckpointJsonWriter()
        repeat(100) { tick ->
            val value = checkpoint(text = "new streamed text " + "x".repeat(tick)).copy(revision = tick + 1L)
            val wire = assertEquivalent(value, writer)
            if (tick == 0 || tick == 99) assertEquals(value, RunCheckpointCodec.decode(wire))
        }
        assertEquals(1L, writer.largeStringQuoteCalls)
        assertEquals(1, writer.cachedEntryCount)
        assertEquals(result.length.toLong() + JSONObject.quote(result).length, writer.retainedChars)
        // Same call ID is not a cache key: changed content must be re-quoted and emitted.
        val changed = checkpoint(output = "changed " + result)
        assertEquals(changed, RunCheckpointCodec.decode(assertEquivalent(changed, writer)))
        assertEquals(2L, writer.largeStringQuoteCalls)
        assertEquivalent(checkpoint(), writer)
        assertEquals(2L, writer.largeStringQuoteCalls)
    }

    @Test fun realCodecColdHitEvictedDisabledAndOversizedPathsAreIdentical() {
        val value = checkpoint()
        for (writer in listOf(CheckpointJsonWriter(), CheckpointJsonWriter(maxEntries = 0),
            CheckpointJsonWriter(maxRetainedChars = 0), CheckpointJsonWriter(maxRetainedChars = 1000),
            CheckpointJsonWriter(maxEntries = 1))) {
            repeat(2) { assertEquivalent(value, writer) }
            assertEquivalent(checkpoint(output = "other " + result), writer)
            assertEquivalent(value, writer)
            writer.clear()
            assertEquals(0L, writer.retainedChars)
            assertEquals(0, writer.cachedEntryCount)
            assertEquivalent(value, writer)
        }
    }

    @Test fun versionsContextDuplicatePhysicalIdsTransportAndReasoningRemainIdentical() {
        val base = checkpoint()
        val request = RequestCheckpoint("request", "attempt", base.owner, RequestOperation.RESUME)
        val summary = RequestCheckpoint("summary", "summary-attempt", base.owner, RequestOperation.NEXT)
        val transport = TransportCheckpoint("resp_test", 3,
            JSONObject().put("response_id", "resp_test").put("sequence", 3).put("text", "中\u0000\\/\u2028\u2029").toString())
        val resumed = base.copy(request = request, usageRequests = listOf(request), transport = transport)
        val usage = resumed.copy(usage = listOf(RequestUsageCheckpoint(request, ModelEvent.Usage(10, 5, 2, 1))))
        val reasoning = ReportedReasoning("reasoning", "reported 中\u0000", blockOffset = 0)
        val first = base.message.copy(historySegments = emptyList(), reportedReasoning = listOf(reasoning))
        val second = first.copy(blocks = listOf(MessageBlock.Text("later", "later text")))
        val context = usage.copy(history = listOf(first, second), context = RunContextCheckpoint(
            input = RequestInputCheckpoint(request, 12, historyTokens = 10),
            calibration = RequestInputCheckpoint(request, 12, 11, 10), pressure = request,
            summaries = listOf(summary), compactions = 1),
            usage = usage.usage + RequestUsageCheckpoint(summary, ModelEvent.Usage(7, 3), UsageRequestSource.SUMMARY))
        val segments = listOf(
            MessageHistorySegment(base.message.id, "assistant", base.message.blocks),
            MessageHistorySegment(base.message.id, "assistant", listOf(MessageBlock.Text("later", "later text"))))
        val capacity = context.copy(message = base.message.copy(historySegments = segments),
            context = context.context!!.copy(capacity = ContextCapacityCheckpoint("capacity", 1, 120, 100, 80, 1)))
        val writer = CheckpointJsonWriter()
        for ((version, value) in listOf(6 to base, 7 to resumed, 8 to usage, 9 to context, 10 to capacity)) {
            repeat(2) {
                val wire = assertEquivalent(value, writer)
                assertEquals(version, JSONObject(wire).getInt("version"))
                val parsed = RunCheckpointCodec.parseStorage(wire.reader())
                assertEquals(value, RunCheckpointCodec.decodeWithRecovery(parsed, wire.toByteArray().size).checkpoint)
                assertEquals(value, RunCheckpointCodec.decode(wire))
            }
        }
        assertEquals(1L, writer.largeStringQuoteCalls)
    }

    @Test fun archiveSurrogateNormalizationStillPrecedesTheWriter() {
        val malformed = "\ud800\"\\/\u0000\u2028\u2029中\udfff".repeat(500)
        val base = checkpoint(output = malformed, text = "Unicode 🙂\u0000\u0001\b\t\n\r\u001f\"\\/\u2028\u2029")
        val value = base.copy(message = base.message.copy(historySegments = listOf(
            MessageHistorySegment(base.message.id, "assistant", base.message.blocks, listOf(malformed)))))
        val writer = CheckpointJsonWriter()
        repeat(2) { assertEquivalent(value, writer) }
        // Compare with the legacy normalized envelope, not with the raw domain strings.
        val legacy = JSONObject(RunCheckpointCodec.encode(value))
        val cached = JSONObject(RunCheckpointCodec.encode(value, writer))
        assertEquals(legacy.getJSONArray("message").toString(), cached.getJSONArray("message").toString())
        assertEquals(legacy.getJSONArray("history").toString(), cached.getJSONArray("history").toString())
    }

    @Test fun warmedCacheNeverServesAsValidationOrSuccessEvidence() {
        val writer = CheckpointJsonWriter()
        val base = checkpoint()
        assertEquivalent(base, writer)
        val invalid = listOf(base.copy(owner = ""), base.copy(revision = 0), base.copy(messageReconciled = false),
            base.copy(phase = ExecutionPhase.TERMINAL),
            base.copy(tools = listOf(ToolRecord(call, ToolDisposition.UNKNOWN, result))),
            base.copy(outputs = listOf(ToolOutput(call.id, "wrong"))),
            base.copy(history = base.history + base.history),
            base.copy(history = listOf(base.history.single().copy(conversationId = ConversationId("foreign")))))
        for (value in invalid) {
            reject { RunCheckpointCodec.encode(value) }
            reject { RunCheckpointCodec.encode(value, writer) }
            reject { RunCheckpointCodec.encodeUtf8(value, writer) }
        }
        // CheckpointPreservation does not freeze these lists. Even the same object
        // graph must be rebuilt and revalidated after its caller changes a collection.
        val rows = base.history.toMutableList()
        val mutable = base.copy(history = rows)
        assertEquivalent(mutable, writer)
        rows.add(rows.single())
        reject { RunCheckpointCodec.encode(mutable, writer) }
        rows.removeAt(1)
        assertEquivalent(mutable, writer)
        for (disposition in listOf(ToolDisposition.SUCCEEDED, ToolDisposition.FAILED, ToolDisposition.NOT_EXECUTED)) {
            val confirmed = base.copy(tools = listOf(ToolRecord(call, disposition, result)))
            assertEquals(disposition, RunCheckpointCodec.decode(assertEquivalent(confirmed, writer)).tools.single().disposition)
        }
        assertEquals(1L, writer.largeStringQuoteCalls)
    }

    @Test fun encodedByteLimitAndRunningRecoveryReserveRemainUnchanged() {
        val max = RunCheckpointCodec.MAX_BYTES.toLong()
        val reserve = RunCheckpointCodec.RECOVERY_RESERVE
        RunCheckpointCodec.checkEncodedSize(max - reserve, true)
        reject { RunCheckpointCodec.checkEncodedSize(max - reserve + 1, true) }
        RunCheckpointCodec.checkEncodedSize(max, false)
        reject { RunCheckpointCodec.checkEncodedSize(max + 1, false) }
        val writer = CheckpointJsonWriter()
        val before = checkpoint().copy(owner = "x", revision = 9)
        val after = ProcessRecovery.interrupt(before).copy(owner = "recovery-owner", revision = 10, messageReconciled = true)
        val beforeBytes = assertEquivalent(before, writer).toByteArray(Charsets.UTF_8).size
        val afterBytes = assertEquivalent(after, writer).toByteArray(Charsets.UTF_8).size
        assertTrue(afterBytes - beforeBytes in 1 until reserve)
        assertEquals(RunStatus.INTERRUPTED, RunCheckpointCodec.decode(RunCheckpointCodec.encode(after, writer)).message.status)
    }

    private fun reject(block: () -> Unit) {
        try { block(); fail("invalid checkpoint accepted") } catch (_: Exception) { }
    }
    @Test fun largeRunningWritesKeepHistoryPagesStableAndDecodeEveryRevision() {
        val writer = CheckpointJsonWriter()
        for (pooled in listOf(false, true)) {
            val base = checkpoint(output = if (pooled) "x".repeat(600_000) else "small")
            val history = base.history.single().copy(blocks = listOf(MessageBlock.Text("old", "旧".repeat(200_000))))
            val snapshots = (1L..3L).map { revision ->
                val current = base.message.copy(blocks = base.message.blocks.dropLast(1) +
                    MessageBlock.Text("text", "增🙂".repeat(revision.toInt())))
                val cp = base.copy(message = current, history = listOf(history), revision = revision)
                val bytes = RunCheckpointCodec.encodeUtf8(cp, writer)
                assertEquals(cp, RunCheckpointCodec.decode(bytes.decodeToString()))
                assertEquals(0, bytes.size % 8192)
                bytes
            }
            for ((before, after) in snapshots.zipWithNext()) {
                assertEquals(before.size, after.size)
                assertTrue(before.indices.first { before[it] != after[it] } >= 590_000)
            }
        }
    }

    @Test fun runningMessageColumnsPreserveArrayOrderEscapesAndByteBudget() {
        val writer = CheckpointJsonWriter()
        val small = org.json.JSONArray().put("x")
        assertArrayEquals(small.toString().toByteArray(), writer.writeRunningColumnUtf8(small, 4096))
        val large = org.json.JSONArray().put(JSONObject().put("message", "x".repeat(120_000))
            .put("history", "末尾🙂  ")).put("换行\n  ")
        val raw = writer.writeJsonUtf8(large, 200_000)
        assertArrayEquals(raw, writer.writeRunningColumnUtf8(large, raw.size))
        val bytes = writer.writeRunningColumnUtf8(large, raw.size + 5)
        assertArrayEquals(raw + ByteArray(5) { 32 }, bytes)
        assertEquals(large.toString(), org.json.JSONArray(bytes.decodeToString()).toString())
        reject { writer.writeRunningColumnUtf8(large, raw.size - 1) }
    }

    @Test fun runningPaddingRespectsExactBudgetAndNeverChangesOrdinaryJson() {
        val writer = CheckpointJsonWriter()
        val root = JSONObject().put("text", "x".repeat(600_000))
        val raw = writer.writeUtf8(root, 700_000)
        assertArrayEquals(root.toString().toByteArray(), raw)
        assertArrayEquals(raw, writer.writeRunningUtf8(root, raw.size))
        val padded = writer.writeRunningUtf8(root, raw.size + 7)
        assertEquals(raw.size + 7, padded.size)
        assertTrue(padded.takeLast(7).all { it == 32.toByte() })
        reject { writer.writeRunningUtf8(root, raw.size - 1) }
    }

    @Test fun streamedCheckpointRequiresCompleteJsonAndPreservesReferenceTypesAndBudgets() {
        val original = checkpoint(output = "a".repeat(150_000) + "中🙂\n\u0000\"\\").copy(revision = 4294967301L)
        val packed = RunCheckpointCodec.encodeUtf8(original, CheckpointJsonWriter())
        fun parse(text: String) = RunCheckpointCodec.parseStorage(text.reader())
        val encoded = String(packed, Charsets.UTF_8)
        val root = parse(encoded)
        assertTrue(root.get("checkpoint_storage") is Int)
        assertTrue(root.getJSONObject("payload").get("revision") is Long)
        assertEquals(original, RunCheckpointCodec.decodeWithRecovery(root, packed.size).checkpoint)
        val decimal = parse(encoded)
        decimal.getJSONArray("references").getJSONArray(0).put(1, 0.0)
        reject { RunCheckpointCodec.decodeWithRecovery(decimal, packed.size) }
        reject { RunCheckpointCodec.decodeWithRecovery(parse(encoded), RunCheckpointCodec.MAX_BYTES + 1) }
        for (wire in listOf(encoded + " {}", encoded.trimEnd().dropLast(1), encoded + "\u0000",
            "{\"a\":0,\"\\u0061\":1}", "{\"a\":\"" + "b".repeat(65535) + "\\x\"}", "{\"a\":0} // tail")) {
            reject { parse(wire) }
        }
        val base = checkpoint(output = "small")
        for (logical in listOf(false, true)) {
            val expected = base.copy(logicalTail = logical)
            val raw = JSONObject(RunCheckpointCodec.encode(expected))
            val canonical = raw.getJSONArray("history").toString().toByteArray().size
            val wire = raw.put("history", "frame-🙂").toString() + " \n"
            val count = wire.toByteArray().size
            var calls = 0
            val restored = RunCheckpointCodec.decodeWithRecovery(parse(wire), count) { key, projected, limit ->
                calls++
                assertEquals("frame-🙂", key)
                assertEquals(logical, projected)
                assertEquals(RunCheckpointCodec.MAX_BYTES - RunCheckpointCodec.RECOVERY_RESERVE - count, limit)
                RunningHistoryFrame.Decoded(expected.history, canonical)
            }
            assertEquals(1, calls)
            assertEquals(expected, restored.checkpoint)
            reject { RunCheckpointCodec.decodeWithRecovery(parse(wire), count) { _, _, _ ->
                RunningHistoryFrame.Decoded(expected.history, RunCheckpointCodec.MAX_BYTES)
            } }
        }
    }

    @Test fun streamedReadSharesOnlyCompleteImmutableLeavesInOneTraversal() {
        val original = "x".repeat(8185) + "\n\"\\/中文🙂".repeat(12_000)
        val near = original.dropLast(2) + "AB"
        val row = checkpoint().message.copy(blocks = listOf(MessageBlock.Text("x", original)),
            protocolItems = listOf(near))
        fun wire(v: String) = JSONObject().put("v", v).toString()
        fun read(s: String) = RunCheckpointCodec.parseStorage(s.reader(), row).getString("v")
        // First escape straddles an 8192-char slab. The same long header is not proof.
        assertSame(original, read(wire(original)))
        assertSame(near, read(wire(near)))
        for (changed in listOf(original.dropLast(2), original + "!", original.dropLast(2) + "CD",
            original.take(80_000) + "\u0000", original.take(77_000) + "\t\\")) {
            val actual = read(wire(changed))
            assertEquals(changed, actual)
            assertNotSame(original, actual)
        }
        val repeated = JSONObject().put("a", original).put("b", original).toString()
        val parsed = RunCheckpointCodec.parseStorage(repeated.reader())
        assertSame(parsed.getString("a"), parsed.getString("b"))
        assertNotSame(original, parsed.getString("a"))
        val another = RunCheckpointCodec.parseStorage(repeated.reader())
        assertNotSame(another.getString("a"), parsed.getString("a"))
        val truncated = wire(original).dropLast(2)
        for (bad in listOf(truncated, truncated + "\\x\"}", wire(original) + "{}",
            wire(original).dropLast(1) + ",\"v\":true}")) reject { read(bad) }
    }

    @Test fun mediumReceiptsVerifyTheDecodedTailAndHaveAnIndependentRing() {
        val prefix = "\"\\\n" + "中".repeat(8192 - 4) + "🙂" + "x".repeat(30_000)
        val a = prefix + "a"
        val b = prefix + "b"
        val large = "x".repeat(80_000)
        val row = checkpoint().message.copy(blocks = listOf(MessageBlock.Text("t", large),
            MessageBlock.Text("a", a), MessageBlock.Text("b", b)))
        fun read(value: String) = RunCheckpointCodec.parseStorage(JSONObject().put("v", value).toString().reader(), row).getString("v")
        assertSame(a, read(a))
        assertSame(b, read(b))
        assertEquals(prefix, read(prefix))
        assertEquals(prefix + "c", read(prefix + "c"))
        assertEquals(b + "\u0000", read(b + "\u0000"))
        val pool = CheckpointReadStrings(row)
        repeat(150) { pool.add("r".repeat(8192) + it) }
        assertSame(large, pool.exact(StringBuilder(large)))
        assertNull(pool.exact(StringBuilder(a)))
        val repeated = JSONObject().put("a", a).put("same", fresh(a)).toString()
        val freshRead = RunCheckpointCodec.parseStorage(repeated.reader())
        assertSame(freshRead.getString("a"), freshRead.getString("same"))
        assertNotSame(a, freshRead.getString("a"))
        reject { RunCheckpointCodec.parseStorage(repeated.dropLast(2).reader(), row) }
    }

    @Test fun staleReceiptsCannotDisplaceUnreadHintsInEitherOrder() {
        val body = "X".repeat(8192) + "数\n\""
        val values = List(128) { "tool:$it:$body!" }
        val hints = values.mapIndexed { i, text -> if (i % 8 == 0) text.dropLast(1) + "?" else text }
        for (count in listOf(120, 128)) {
            val row = checkpoint().message.copy(blocks = hints.take(count).mapIndexed { i, text ->
                MessageBlock.Text("t$i", text)
            })
            for (order in listOf(0 until count, (0 until count).reversed())) {
                val items = org.json.JSONArray()
                for (i in order) items.put(values[i])
                val raw = JSONObject().put("items", items).toString()
                val decoded = RunCheckpointCodec.parseStorage(raw.reader(), row).getJSONArray("items")
                order.forEachIndexed { index, i ->
                    val actual = decoded.getString(index)
                    assertEquals(values[i], actual)
                    if (i % 8 == 0) assertNotSame(hints[i], actual) else assertSame(hints[i], actual)
                }
            }
        }
        val row = checkpoint().message.copy(blocks = hints.take(120).mapIndexed { i, t -> MessageBlock.Text("t$i", t) })
        val pool = CheckpointReadStrings(row)
        val extra = List(9) { "extra:$it:$body" }
        extra.forEach(pool::rememberDecoded)
        assertNull(pool.exact(StringBuilder(extra.first())))
        assertSame(extra.last(), pool.exact(StringBuilder(extra.last())))
        assertSame(hints[119], pool.exact(StringBuilder(hints[119])))
    }

    @Test fun pressureDefersOnlyTheIndependentRunningBindingAndKeepsExactBytes() {
        val cache = RuntimeCheckpointReuse()
        val pressure = CheckpointCachePressure(512L * 1024 * 1024) { 420L * 1024 * 1024 }
        val writer = CheckpointJsonWriter(checkpointBuffers = cache, pressure = pressure)
        writer.trimBeforeCheckpoint()
        val value = checkpoint(text = "流式\n".repeat(350_000)).copy(revision = 2)
        val expected = RunCheckpointCodec.encodeUtf8(value, CheckpointJsonWriter())
        val staged = RunCheckpointCodec.stageRunning(value, writer, ScreenHistoryReceiptReuse(), null)
        assertTrue(staged.deferred)
        assertNull(staged.stream)
        assertFalse(staged.staged)
        assertEquals(expected.size, staged.size)
        writer.endAppend()
        assertArrayEquals(expected, staged.finish(cache, null))
        assertFalse(staged.deferred)
        assertTrue(runCatching { staged.finish(cache, null) }.isFailure)
        val small = RunCheckpointCodec.stageRunning(checkpoint().copy(revision = 2), writer, ScreenHistoryReceiptReuse(), null)
        assertFalse(small.deferred)
        val normal = CheckpointJsonWriter(checkpointBuffers = cache, pressure = CheckpointCachePressure(512L * 1024 * 1024) { 0L })
        val unpressured = RunCheckpointCodec.stageRunning(value, normal, ScreenHistoryReceiptReuse(), null)
        assertFalse(unpressured.deferred)
        assertArrayEquals(expected, unpressured.finish(cache, null))
    }

    @Test fun checkpointHeaderCollisionsDoNotBuildAnotherLongString() {
        // {"v":" occupies 6 characters. Put the first mismatching escape exactly
        // at the last position of the eleventh 8192-character input slab.
        val common = "界".repeat(11 * 8192 - 7)
        val short = common
        val slash = common + "\\" + "末".repeat(70_000)
        val escaped = common + "\n" + "末".repeat(70_000)
        val extended = escaped + "!"
        val unrelated = "错" + extended.drop(1)
        fun read(candidates: List<String>, value: String): String {
            val pool = CheckpointReadStrings(null)
            candidates.forEach(pool::add)
            val scratch = HistoryStringReader.Scratch(checkpoint = pool)
            val tokens = HistoryStringReader(JSONObject().put("v", value).toString().reader(), scratch)
            val decoded = com.google.gson.stream.JsonReader(tokens).use { reader ->
                reader.strictness = com.google.gson.Strictness.STRICT
                val root = app.daiyu.android.context.readJsonValue(reader, 0, Int.MAX_VALUE,
                    tokens::restore, preserveInt = true) as JSONObject
                assertEquals(com.google.gson.stream.JsonToken.END_DOCUMENT, reader.peek())
                tokens.finish()
                root.getString("v")
            }
            // A post-copy identity hit alone would not prove the allocation was avoided.
            assertEquals(8192, scratch.spare?.capacity())
            return decoded
        }
        assertSame(short, read(listOf(extended, short), short))
        assertSame(escaped, read(listOf(short, slash, extended, escaped), escaped))
        assertSame(extended, read(listOf(slash, escaped, unrelated, extended), extended))
        val owner = checkpoint().message.copy(blocks = listOf(MessageBlock.Text("x", slash)),
            protocolItems = listOf(escaped, unrelated))
        val changed = extended.dropLast(2) + "尾!"
        for (different in listOf(changed, extended, escaped + "\u0000", common + "\tZ")) {
            val wire = JSONObject().put("v", different).toString()
            assertEquals(different, RunCheckpointCodec.parseStorage(wire.reader(), owner).getString("v"))
        }
        val prefix = "{\"v\":\"" + common + "\\n" + "末".repeat(70_000)
        for (bad in listOf(prefix, prefix + "\\x\"}", prefix + "\"}{}", prefix + "\",\"v\":0}")) {
            reject { RunCheckpointCodec.parseStorage(bad.reader(), owner) }
        }
    }

    @Test fun pooledStorageCanBorrowTheMessageButCannotTrustItsValue() {
        val output = "first:" + "正文🙂\\\n\"".repeat(25_000)
        val value = checkpoint(output)
        val encoded = RunCheckpointCodec.encodeUtf8(value, CheckpointJsonWriter())
        val candidate = (value.message.blocks.first() as MessageBlock.Tool).result!!
        val root = RunCheckpointCodec.parseStorage(encoded.inputStream().reader(Charsets.UTF_8), value.message)
        assertSame(candidate, root.getJSONArray("strings").getString(0))
        assertEquals(value, RunCheckpointCodec.decodeWithRecovery(root, encoded.size).checkpoint)
        val wrong = checkpoint(output.dropLast(1) + "X")
        val actual = RunCheckpointCodec.parseStorage(encoded.inputStream().reader(Charsets.UTF_8), wrong.message)
        assertEquals(value, RunCheckpointCodec.decodeWithRecovery(actual, encoded.size).checkpoint)
    }

    @Test fun actualCheckpointLargePoolRestoresLegacyAndNewFormatsWithoutChangingTools() {
        val value = checkpoint(output = "screenshot 中文🙂".repeat(100_000))
        val writer = CheckpointJsonWriter()
        val encoded = RunCheckpointCodec.encodeUtf8(value, writer)
        val envelope = JSONObject(String(encoded, Charsets.UTF_8))
        assertEquals(1, envelope.getInt("checkpoint_storage"))
        val streamed = RunCheckpointCodec.parseStorage(encoded.inputStream().reader(Charsets.UTF_8))
        assertEquals(value, RunCheckpointCodec.decodeWithRecovery(streamed, encoded.size).checkpoint)
        assertTrue(encoded.size < RunCheckpointCodec.encode(value).toByteArray(Charsets.UTF_8).size / 2)
        assertEquals(value, RunCheckpointCodec.decode(String(encoded, Charsets.UTF_8)))
        assertEquals(value, RunCheckpointCodec.decode(RunCheckpointCodec.encode(value)))
        assertEquals(value.tools, RunCheckpointCodec.decode(String(encoded, Charsets.UTF_8)).tools)
    }

}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 35], manifest = Config.NONE)
class AndroidRunCheckpointQuotedStringsTest : RunCheckpointQuotedStringsTest()
