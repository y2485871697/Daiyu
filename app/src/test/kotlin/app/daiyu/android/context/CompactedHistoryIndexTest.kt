package app.daiyu.android.context

import app.daiyu.android.domain.*
import org.junit.Assert.*
import org.junit.Test

class CompactedHistoryIndexTest {
    private val time = 1_730_000_000_000L
    private fun row(i: Int, text: String) = Message(MessageId("row-$i"), ConversationId("owner"),
        RunId("run-$i"), Message.USER_ROLE, listOf(MessageBlock.Text("body", text)), RunStatus.COMPLETED)

    @Test fun toolAndTimePredicatesMatchTheSameCallWithoutSerializingPayloads() {
        val row = row(1, "").copy(role = Message.ASSISTANT_ROLE, createdAt = time,
            protocolItems = listOf("protocol-only"), blocks = listOf(
                MessageBlock.Tool(ToolInvocation(ToolCallId("first"), "find", "other"), "wrong result"),
                MessageBlock.Tool(ToolInvocation(ToolCallId("second"), "fetch", "args"),
                    "x".repeat(100_000) + "Needle" + "😀".repeat(400))))
        val filter = ArchiveFilter("needle", "assistant", "row-1", "second", time, time)
        val hit = requireNotNull(filter.entry(row, 8))
        assertEquals(8, hit.getInt("offset"))
        assertEquals(time, hit.getLong("created_at_ms"))
        assertEquals("second", hit.getJSONArray("tool_call_ids").getString(0))
        val preview = hit.getString("preview")
        assertTrue(preview.contains("Needle")); assertTrue(preview.length <= 256)
        assertFalse(preview.last().isHighSurrogate())
        assertFalse(hit.toString().contains("protocol-only"))
        assertNull(filter.entry(row.copy(createdAt = null), 8))
        assertNull(filter.entry(row.copy(createdAt = time - 1), 8))
        assertNull(filter.entry(row.copy(createdAt = time + 1), 8))
        assertNull(ArchiveFilter("wrong", toolCallId = "second").entry(row, 8))
        assertNull(ArchiveFilter("protocol-only").entry(row, 8))
        assertNotNull(ArchiveFilter("fetch").entry(row, 8))
        assertNotNull(ArchiveFilter("args").entry(row, 8))
    }

    @Test fun supplementPreservesOwnerOffsetAndDoesNotInheritItsTimestamp() {
        val supplement = MessageHistorySegment(MessageId("supplement"), "user", listOf(MessageBlock.Text("q", "detail")))
        val owner = row(0, "answer").copy(role = "assistant", createdAt = time, historySegments = listOf(supplement))
        val hit = requireNotNull(ArchiveFilter("detail", "user", "supplement").entry(owner, 6))
        assertEquals(6, hit.getInt("offset")); assertEquals(0, hit.getInt("segment_index"))
        assertTrue(hit.isNull("created_at_ms"))
        assertNull(ArchiveFilter("detail", "user", fromMs = 0).entry(owner, 6))
    }

    @Test fun sparsePagesAdvanceByScannedRowsAndLimitStopsAtFirstUnreadOffset() {
        val page = ArchivePage(listOf(row(2, "no"), row(3, "hit"), row(4, "hit")), 5, 9)
        val empty = ModelArchivePage.index("id", 2, 1, page, ArchiveFilter("absent"))
        assertEquals(0, empty.getJSONArray("index").length()); assertEquals(5, empty.getInt("next_offset"))
        val first = ModelArchivePage.index("id", 2, 1, page, ArchiveFilter("hit"))
        assertEquals(3, first.getJSONArray("index").getJSONObject(0).getInt("offset"))
        assertEquals(4, first.getInt("next_offset"))
    }

    @Test fun escapedIndexEntriesStopAtByteLimitAndResumeWithoutSkipping() {
        val rows = List(200) { row(it, "\u0000".repeat(256)) }
        var offset = 0
        while (offset < rows.size) {
            val result = ModelArchivePage.index("id", offset, 200,
                ArchivePage(rows.drop(offset), null, rows.size), ArchiveFilter())
            assertTrue(result.toString().toByteArray().size <= ModelArchivePage.MAX_RECEIPT_BYTES)
            val entries = result.getJSONArray("index")
            assertTrue(entries.length() in 1..199)
            for (i in 0 until entries.length()) assertEquals(offset + i, entries.getJSONObject(i).getInt("offset"))
            offset += entries.length()
            if (offset < rows.size) assertEquals(offset, result.getInt("next_offset"))
            else assertTrue(result.isNull("next_offset"))
        }
    }
}
