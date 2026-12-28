package app.daiyu.android.storage

import app.daiyu.android.domain.*
import org.junit.Assert.*
import org.junit.Test

class CommitMessageDecodeReuseTest {
    private val raw = StoredMessageColumns("a", "c", "r", "assistant", "RUNNING", null,
        "[]", null, "[]", "[]")
    private fun message() = Message(MessageId("a"), ConversationId("c"), RunId("r"), "assistant",
        arrayListOf(MessageBlock.Text("t", "数🙂")), RunStatus.RUNNING,
        protocolItems = arrayListOf("protocol"), historySegments = arrayListOf(
            MessageHistorySegment(MessageId("a"), "assistant", arrayListOf(MessageBlock.Text("t", "数🙂")),
                arrayListOf("protocol"), reportedReasoning = arrayListOf(ReportedReasoning("thought", "reported")))))
    private fun rejected(work: () -> Unit) {
        assertNotNull("expected rejection", runCatching(work).exceptionOrNull())
    }

    @Test fun largeEqualSqlLeavesShareOnlyAfterComparisonWithIndependentFrozenLists() {
        val prefix = "中🙂".repeat(24000)
        fun fresh(tail: String) = String((prefix + tail).toCharArray())
        fun blocks(tail: String) = arrayListOf<MessageBlock>(MessageBlock.Text("t", fresh(tail)),
            MessageBlock.Tool(ToolInvocation(ToolCallId("call"), "fixture", "{}"), fresh(tail)))
        val original = message()
        val source = blocks("Aa")
        val items = arrayListOf(fresh("Aa"))
        val segment = original.historySegments.single().copy(blocks = source, protocolItems = items)
        val decoded = original.copy(blocks = blocks("Aa"), protocolItems = listOf(fresh("Aa")),
            historySegments = listOf(segment))
        assertNotSame(decoded.protocolItems.single(), items.single())
        assertNotSame(decoded.blocks[0], source[0])
        val row = raw.copy(blocks = fresh("Aa"), protocol = fresh("Aa"), history = fresh("Aa"))
        var checked = 0
        CommitMessageDecodeReuse().use { reuse ->
            val first = reuse.read(row, { decoded }) { checked++ }
            val history = first.historySegments.single()
            assertNotSame(first.blocks, history.blocks)
            assertNotSame(first.protocolItems, history.protocolItems)
            assertSame(first.blocks[0], history.blocks[0])
            assertSame(first.blocks[1], history.blocks[1])
            assertSame(first.protocolItems.single(), history.protocolItems.single())
            assertEquals(row.characterCount, reuse.retainedCharacters)
            assertSame(first, reuse.read(row, { error("miss") }) { checked++ })
            val changed = decoded.copy(blocks = blocks("BB"), protocolItems = listOf(fresh("BB")))
            assertEquals(changed.protocolItems.single().hashCode(), items.single().hashCode())
            val second = reuse.read(row.copy(protocol = fresh("BB"), blocks = fresh("BB")), { changed }) { checked++ }
            assertEquals(changed, second)
            assertNotEquals(second.protocolItems, second.historySegments.single().protocolItems)
            assertNotEquals(second.blocks, second.historySegments.single().blocks)
            source.clear(); items.clear()
            assertEquals(2, history.blocks.size)
            assertEquals(1, history.protocolItems.size)
            assertEquals(3, checked)
        }
    }

    @Test fun smallUserScanStillValidatesAndCannotPinHistoryIndefinitely() {
        val histories = List(8) { i -> raw.copy(messageId = "assistant-$i", history = "",
            historyWitness = ByteArray(1024 * 1024)) }
        val users = List(8) { i -> raw.copy(role = "user", messageId = "user-$i", status = "COMPLETED") }
        var validations = 0
        CommitMessageDecodeReuse().use { cache ->
            fun visit(row: StoredMessageColumns) = cache.read(row, ::message) { validations++ }
            users.indices.forEach { visit(users[it]); visit(histories[it]) }
            val total = histories.sumOf { it.characterCount }
            assertEquals(total, cache.retainedCharacters)
            repeat(2) {
                users.indices.forEach { i ->
                    visit(users[i])
                    cache.read(histories[i], { error("history evicted") }) { validations++ }
                    assertEquals(8, cache.retainedEntries)
                    assertEquals(total, cache.retainedCharacters)
                }
            }
            assertEquals(48, validations)
            repeat(48) { visit(users[0].copy(messageId = "new-$it")) }
            assertTrue(cache.retainedCharacters < 64 * 1024)
            assertEquals(96, validations)
        }
    }

    @Test fun largeWitnessNeverOverridesBytePressureOrSupersededIds() {
        val row = raw.copy(history = "", historyWitness = ByteArray(1024 * 1024))
        val small = raw.copy(role = "user", messageId = "other")
        CommitMessageDecodeReuse(maxCharacters = row.characterCount, maxEntries = 1).use { cache ->
            cache.read(row, ::message) {}
            cache.read(small, { assertEquals(0, cache.retainedEntries); message() }) {}
            assertEquals(small.characterCount, cache.retainedCharacters)
            cache.read(row, ::message) {}
            rejected { cache.read(small.copy(messageId = row.messageId), ::message) { error("invalid") } }
            assertEquals(0L, cache.retainedCharacters)
        }
    }

    @Test fun exactKeyIncludesEveryColumnAndDistinguishesNullUnicodeAndEncodedSpelling() {
        CommitMessageDecodeReuse().use { reuse ->
            var validations = 0
            fun read(value: StoredMessageColumns) = reuse.read(value, ::message) { validations++ }
            val first = read(raw)
            assertSame(first, read(raw.copy()))
            assertEquals(1, reuse.decodeCount)
            val changes = listOf(raw.copy(messageId = "b"), raw.copy(conversationId = "d"),
                raw.copy(runId = "s"), raw.copy(role = "user"), raw.copy(status = "COMPLETED"),
                raw.copy(createdAt = 0), raw.copy(blocks = "[ ]"), raw.copy(error = ""),
                raw.copy(protocol = "[\"数🙂\"]"), raw.copy(history = "[ ]"),
                raw.copy(error = "null"), raw.copy(error = "数🙂"), raw.copy(error = "数🙃"),
                raw.copy(protocol = "[\"\\u6570\\ud83d\\ude42\"]"))
            changes.forEachIndexed { index, columns ->
                read(columns)
                assertEquals(index + 2, reuse.decodeCount)
            }
            assertEquals(changes.size + 2, validations)
        }
    }

    @Test fun budgetAndEntryLimitBypassOrEvictWithoutSkippingValidation() {
        val size = raw.characterCount
        CommitMessageDecodeReuse(maxCharacters = size, maxEntries = 1).use { reuse ->
            var validations = 0
            fun read(value: StoredMessageColumns) = reuse.read(value, ::message) { validations++ }
            read(raw); read(raw)
            assertEquals(1, reuse.decodeCount)
            val other = raw.copy(messageId = "b")
            read(other); read(raw)
            assertEquals(3, reuse.decodeCount)
            repeat(2) { read(raw.copy(error = "too big")) }
            assertEquals(5, reuse.decodeCount)
            assertEquals(0, reuse.retainedEntries)
            assertEquals(0L, reuse.retainedCharacters)
            assertEquals(6, validations)
        }
        CommitMessageDecodeReuse(maxCharacters = 0).use { reuse ->
            repeat(2) { reuse.read(raw, ::message) {} }
            assertEquals(2, reuse.decodeCount)
            assertEquals(0, reuse.retainedEntries)
        }
    }

    @Test fun failedDecodeOrValidationIsNeverRetainedAndHitValidationRunsAgain() {
        CommitMessageDecodeReuse().use { reuse ->
            rejected { reuse.read(raw, { error("bad JSON") }) {} }
            rejected { reuse.read(raw, ::message) { error("bad witness") } }
            assertEquals(0, reuse.retainedEntries)
            reuse.read(raw, ::message) {}
            rejected { reuse.read(raw, { error("must hit") }) { error("witness changed") } }
            assertEquals(3, reuse.decodeCount)
            assertEquals(0, reuse.retainedEntries)
            reuse.read(raw, ::message) {}
            assertEquals(4, reuse.decodeCount)
        }
    }

    @Test fun retainedGraphAndReturnedGraphCannotBePollutedThroughAnyListLevel() {
        val source = message()
        val reuse = CommitMessageDecodeReuse()
        val first = reuse.read(raw, { source }) {}
        (source.blocks as MutableList<*>).clear()
        (source.historySegments.single().blocks as MutableList<*>).clear()
        (source.historySegments.single().reportedReasoning as MutableList<*>).clear()
        fun immutable(values: List<*>) = rejected { (values as MutableList<*>).clear() }
        immutable(first.blocks); immutable(first.protocolItems); immutable(first.historySegments)
        immutable(first.reportedReasoning)
        first.historySegments.single().let {
            immutable(it.blocks); immutable(it.protocolItems); immutable(it.reportedReasoning)
        }
        assertEquals("数🙂", (first.blocks.single() as MessageBlock.Text).text)
        assertEquals(1, first.historySegments.single().blocks.size)
        assertEquals(1, first.historySegments.single().reportedReasoning.size)
        assertSame(first, reuse.read(raw, { error("must hit") }) {})
        reuse.close()
        assertEquals(0L, reuse.retainedCharacters)
        rejected { reuse.read(raw, ::message) {} }
        CommitMessageDecodeReuse().use { fresh ->
            fresh.read(raw, ::message) {}
            assertEquals(1, fresh.decodeCount)
        }
    }

    @Test fun emptySingleAndMultiSegmentSnapshotsNeverBorrowTheMutableInput() {
        for (n in 0..3) {
            val fields = MutableList(n) { "entry-$it" }
            val blocks = MutableList<MessageBlock>(n) { MessageBlock.Text("item-$it", "x") }
            val reports = MutableList(n) { ReportedReasoning("reason-$it", "x") }
            val rows = MutableList(n) { MessageHistorySegment(MessageId("a"), "assistant", blocks, fields,
                reportedReasoning = reports) }
            val value = message().copy(blocks = blocks, protocolItems = fields, historySegments = rows,
                reportedReasoning = reports)
            CommitMessageDecodeReuse().use { reuse ->
                val saved = reuse.read(raw, { value }) {}
                fields.clear(); blocks.clear(); reports.clear(); rows.clear()
                fields.add("later"); blocks.add(MessageBlock.Text("later", "changed"))
                reports.add(ReportedReasoning("later", "changed")); rows.add(message().historySegments.single())
                assertEquals(n, saved.historySegments.size)
                assertEquals(List(n) { "entry-$it" }, saved.protocolItems)
                assertEquals(n, saved.blocks.size); assertEquals(n, saved.reportedReasoning.size)
                saved.historySegments.forEach {
                    assertEquals(saved.protocolItems, it.protocolItems); assertEquals(saved.blocks, it.blocks)
                    assertEquals(saved.reportedReasoning, it.reportedReasoning)
                    rejected { (it.protocolItems as MutableList<String>).add("mutated") }
                }
                rejected { (saved.historySegments as MutableList<MessageHistorySegment>).add(rows.single()) }
                assertSame(saved, reuse.read(raw, { error("unexpected miss") }) {})
            }
        }
    }

    @Test fun historyUtf8LimitsMatchOriginalReplacementAndUnicodeByteSemantics() {
        fun segment(text: String) = MessageHistorySegment(MessageId("a"), "assistant",
            listOf(MessageBlock.Text("t", text)))
        val limit = 4 * 1024 * 1024
        // 4-byte astral text and malformed UTF-16 use the existing UTF-8 replacement policy.
        val accepted = listOf("a".repeat(limit), "🙂".repeat(limit / 4),
            "数".repeat(limit / 3), "\uD800".repeat(limit))
        accepted.forEach { text ->
            assertTrue(text.toByteArray(Charsets.UTF_8).size <= limit)
            MessageHistoryCodec.encode(listOf(segment(text)))
        }
        listOf("a".repeat(limit + 1), "🙂".repeat(limit / 4 + 1), "数".repeat(limit / 3 + 1)).forEach { text ->
            assertTrue(text.toByteArray(Charsets.UTF_8).size > limit)
            rejected { MessageHistoryCodec.encode(listOf(segment(text))) }
        }
    }
    @Test fun leaseReuseCanBeClearedWithoutClosingAndStillRevalidatesEveryHit() {
        CommitMessageDecodeReuse().use { reuse ->
            var validations = 0
            val first = reuse.read(raw, ::message) { validations++ }
            assertSame(first, reuse.read(raw.copy(), { error("must reuse exact SQL columns") }) { validations++ })
            assertEquals(2, validations)
            reuse.clear()
            assertEquals(0, reuse.retainedEntries)
            assertEquals(0L, reuse.retainedCharacters)
            assertNotSame(first, reuse.read(raw, ::message) { validations++ })
            assertEquals(3, validations)
        }
    }

    @Test fun budgetEvictsPreviousLargeGraphBeforeConstructingTheNextOne() {
        val limit = raw.characterCount
        CommitMessageDecodeReuse(maxCharacters = limit, maxEntries = 1).use { reuse ->
            reuse.read(raw, ::message) {}
            assertEquals(1, reuse.retainedEntries)
            reuse.read(raw.copy(blocks = raw.blocks.reversed()), {
                assertEquals(0, reuse.retainedEntries)
                assertEquals(0L, reuse.retainedCharacters)
                message()
            }) {}
            assertEquals(1, reuse.retainedEntries)
        }
    }

    @Test fun successiveRevisionsDropOnlyTheirOwnOldGraphBeforeDecode() {
        CommitMessageDecodeReuse().use { reuse ->
            val other = raw.copy(messageId = "other")
            reuse.read(raw, ::message) {}
            val unrelated = reuse.read(other, ::message) {}
            repeat(12) { revision ->
                val columns = raw.copy(blocks = "revision-$revision")
                val latest = reuse.read(columns, {
                    assertEquals("Superseded graph must be released before decoding", 1, reuse.retainedEntries)
                    assertEquals(other.characterCount, reuse.retainedCharacters)
                    message()
                }) {}
                assertSame(latest, reuse.read(columns.copy(), { error("exact hit must reuse") }) {})
                assertSame(unrelated, reuse.read(other, { error("unrelated message must survive") }) {})
                assertEquals(2, reuse.retainedEntries)
            }
        }
    }

    @Test fun oversizedAndFailedRevisionsDoNotPinSupersededGraphs() {
        val limit = raw.characterCount
        CommitMessageDecodeReuse(maxCharacters = limit).use { reuse ->
            reuse.read(raw, ::message) {}
            val oversized = raw.copy(blocks = "x".repeat(limit.toInt() + 1))
            reuse.read(oversized, {
                assertEquals(0, reuse.retainedEntries)
                message()
            }) {}
            assertEquals(0, reuse.retainedEntries)
            reuse.read(raw, ::message) {}
            rejected { reuse.read(raw.copy(blocks = "changed"), {
                assertEquals(0, reuse.retainedEntries)
                error("corrupt revised row")
            }) {} }
            assertEquals(0L, reuse.retainedCharacters)
        }
    }

}
