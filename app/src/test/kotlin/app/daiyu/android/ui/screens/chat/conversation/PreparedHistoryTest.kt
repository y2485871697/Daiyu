package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.domain.ConversationId
import app.daiyu.android.storage.ChatHistoryIndex
import app.daiyu.android.timeline.ChatTimelineEntry
import app.daiyu.android.timeline.TimelineAnchor
import org.junit.Assert.*
import org.junit.Test

class PreparedHistoryTest {
    private val index = ChatHistoryIndex(ConversationId("chat"), (0..239).map {
        ChatHistoryIndex.Row(it.toLong() + 1, "$it", "run", "user", 0, emptyList(), "row-$it")
    })
    private fun content(id: String) = IndexedChatHistory.Content(listOf(ChatTurnUi.User(id, id)), emptyList(),
        mapOf(id to id), emptyList(), 1024)

    @Test fun archivePinsUseLazyKeysAndNeverHoldBundlesOrUnfinishedReplies() {
        val reply = ChatTurnUi.Assistant("message", listKey = "inner", finalText = "answer")
        val user = ChatTurnUi.User("user", "question")
        val cases = listOf(listOf(reply), listOf(user), listOf(reply, user), listOf(reply, reply.copy(id = "next")),
            listOf(reply.copy(isStreaming = true)), listOf(reply.copy(stopRequested = true)),
            listOf(reply.copy(workflowPrefixSealed = true)),
            listOf(reply.copy(status = app.daiyu.android.domain.RunStatus.RUNNING)))
        val history = IndexedChatHistory.prepare(index, cases.size, {}, load = { row ->
            content(row.id).copy(turns = cases[row.id.toInt()])
        }, detail = { _, _ -> error("no detail reads") })
        assertEquals("row-0", history.retainableReplyKey(0))
        for (i in 1..cases.size) assertNull(history.retainableReplyKey(i))
    }

    @Test fun fullPrefixExistsBeforePublicationAndNeverReloadsInEitherDirection() {
        val loaded = mutableListOf<String>()
        val archive = IndexedChatHistory.prepare(index, 220, {}, load = { loaded += it.id; content(it.id) },
            detail = { _, _ -> error("scroll must not load details") })
        assertEquals(220, loaded.size)
        assertEquals(220, archive.prefixSize(221))
        assertEquals(220, archive.prefixSize(230))
        for (position in (0..219).toList() + (219 downTo 0).toList()) {
            assertEquals("$position", archive.content(position)!!.turns.single().id)
        }
        assertEquals((0..219).map { "$it" }, loaded)
        assertNull(archive.content(220))
    }

    @Test fun settledMixedProjectionPersistsWithoutRawOrExpandedToolResults() {
        val step = WorkStepUi("step", "工具", "完成", sections = listOf(ToolDetailSectionUi("详情", "large-detail")))
        val body = MessageContentUi.Text("body", "正文 **加粗**")
        val full = ChatTurnUi.Assistant("3", finalText = body.text, finalContent = listOf(body),
            content = listOf(MessageContentUi.Tool(step, "raw-args", "raw-result"), body),
            workProcess = WorkProcessUi(listOf(WorkSegmentUi(steps = listOf(step))), "已完成"))
        val row = IndexedChatHistory.Content(listOf(full.archiveSummary(), ChatTurnUi.User("4", "下条")),
            listOf(ChatTimelineEntry.Stopped("stop", TimelineAnchor("chat", "run", "3", 0), 1)),
            mapOf("3" to body.text), emptyList(), 1024)
        val payload = PreparedHistoryCodec.encode(row)
        assertFalse(payload.contains("raw-args") || payload.contains("raw-result") || payload.contains("large-detail"))
        assertEquals(row, PreparedHistoryCodec.decode(payload))
        val restored = PreparedHistoryCodec.decode(payload).turns
        val parsed = PreparedHistoryMarkdown(restored) {}.projection(listOf(body.text), emptyList())
        assertNotNull(parsed?.blocksAt(0))
        assertEquals(step, listOf(full).archivedToolDetail(step.renderKey))
    }
}
