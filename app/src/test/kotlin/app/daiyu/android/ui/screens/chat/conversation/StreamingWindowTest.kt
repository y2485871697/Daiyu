package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.ChatPhysicalOwners
import app.daiyu.android.StreamingMessageRows
import app.daiyu.android.domain.*
import app.daiyu.android.timeline.*
import org.junit.Assert.*
import org.junit.Test

class StreamingWindowTest {
    private val conversation = ConversationId("chat")
    private val live = Message(MessageId("reply"), conversation, RunId("next"), Message.ASSISTANT_ROLE,
        listOf(MessageBlock.Text("answer", "one")), RunStatus.RUNNING)
    private val earlier = live.copy(id = MessageId("old"), runId = RunId("prior"), status = RunStatus.COMPLETED)
    private val question = live.copy(id = MessageId("user"), role = Message.USER_ROLE, status = RunStatus.COMPLETED)
    private val owner = WorkStepOwnerUi("chat", "next", "reply")
    private fun update(text: String) = live.copy(blocks = listOf(MessageBlock.Text("answer", text)))

    @Test fun samePhysicalSlotOnlyReusesOrderingNotLiveContentOrCompletion() {
        val rows = listOf(4L to earlier, 5L to live, 7L to question)
        val first = requireNotNull(StreamingMessageRows.replace(rows, update("two")))
        val last = update("three")
        val next = requireNotNull(StreamingMessageRows.replace(first, last))
        assertTrue(next.sharesSlot(first))
        assertEquals(listOf(4L, 5L, 7L), next.map { it.first })
        assertSame(last, next.messages[1])
        assertSame(question, next.messages[2])
        assertSame(next, StreamingMessageRows.replace(next, last))
        assertFalse(first.containsLive(last))
        assertEquals(setOf("old" to "prior"), ChatPhysicalOwners(next).completedIn(conversation))
        assertTrue(ChatPhysicalOwners(next).completedIn(ConversationId("other")).isEmpty())
        assertNull(StreamingMessageRows.replace(rows + (8L to live.copy()), last))
        assertNull(StreamingMessageRows.replace(rows, last.copy(status = RunStatus.COMPLETED)))
        assertNull(StreamingMessageRows.replace(rows, last.copy(runId = RunId("different"))))
        assertNull(StreamingMessageRows.replace(rows, last.copy(conversationId = ConversationId("other"))))
        assertNull(StreamingMessageRows.replace(listOf(4L to earlier, 5L to live.copy(status = RunStatus.COMPLETED)), last))
    }

    @Test fun incrementalMapperMatchesFullMappingAndRefusesAmbiguousOwnership() {
        val messages = listOf(earlier, question, live)
        val prefix = requireNotNull(TimelinePrefix.from(messages, live))
        fun publish(row: Message) = ChatTurnMapper.Publication(ChatTimelineRows(listOf(earlier, question, row), prefix))
        val first = publish(live)
        val rows = ChatTurnMapper.map(first)
        val old = requireNotNull(StreamingTurnPartition.from(first, live))
        val next = update("one two")
        val publication = publish(next)
        val boundary = requireNotNull(StreamingTurnPartition.from(publication, next))
        val cut = requireNotNull(boundary.prefixFrom(old, rows))
        val incremental = ChatTurnMapper.map(publication, prefix = cut)
        assertEquals(ChatTurnMapper.map(publication), incremental)
        assertTrue(incremental is StreamingTurns)
        assertSame(rows.first(), incremental.first())
        assertNull(StreamingTurnPartition.from(publication, next.copy()))
        assertNull(TimelinePrefix.from(messages + live, live))
        assertNull(TimelinePrefix.from(listOf(question, earlier, live), live))
        assertNull(TimelinePrefix.from(listOf(earlier.copy(status = RunStatus.RUNNING), live), live))
        val read = next.copy(blocks = listOf(MessageBlock.Tool(ToolInvocation(ToolCallId("call"), "terminal_read", "{}"), "ok")))
        assertNull(StreamingTurnPartition.from(publish(read), read))
    }

    @Test fun equalKeyReplacementRebindsCurrentCellsAndChangedRoleGetsFreshMembership() {
        val prior = ChatTurnUi.Assistant("old", finalText = "history")
        val active = ChatTurnUi.Assistant("reply", finalText = "one", status = RunStatus.RUNNING)
        val seed = StreamingTurns.join(listOf(prior), 1, listOf(active), owner)
        val a = ChatWindowRows(seed)
        val observed = ChatWindowRows.Observed(a.structure).publish(a)
        val copy = active.copy()
        val b = ChatWindowRows(StreamingTurns.join(seed, 1, listOf(copy), owner), a.basis)
        assertSame(a.basis, b.basis)
        observed.publish(b)
        assertSame(copy, observed.assistants["reply"])
        assertSame(prior, observed[0])
        val replacement = ChatTurnUi.User("reply", "replacement")
        val c = ChatWindowRows(StreamingTurns.join(seed, 1, listOf(replacement), owner), b.basis)
        assertNotSame(a.structure, c.structure)
        val rebound = ChatWindowRows.Observed(c.structure).publish(c)
        assertSame(prior, rebound[0])
        assertSame(replacement, rebound[1])
        assertNull(rebound.assistants["reply"])
        val reloaded = prior.copy(finalText = "different")
        val d = ChatWindowRows(listOf(reloaded, replacement), c.basis)
        rebound.publish(d)
        assertSame(reloaded, rebound[0])
    }

    @Test fun footersDependOnAliasesAndAConsumedIdCannotCrossTheStreamBoundary() {
        val anchor = TimelineAnchor("chat", "next", "reply", 0)
        val event = ChatTimelineEntry.Stopped("line", anchor, 1L)
        val joined = ChatTurnUi.Assistant("reply", sourceListKeys = listOf("head", anchor.listKey))
        val content = listOf(joined)
        val textOnly = listOf(joined.copy(finalText = "new text"))
        val changed = listOf(joined.copy(sourceListKeys = listOf("head")))
        assertEquals(TimelinePlacement.footerKeys(content), TimelinePlacement.footerKeys(textOnly))
        assertNotEquals(TimelinePlacement.footerKeys(content), TimelinePlacement.footerKeys(changed))
        fun after(rows: List<ChatTurnUi>) = TimelinePlacement.project(rows, listOf(event), emptyList()).after["reply"]
        assertEquals(listOf(event), after(textOnly))
        assertTrue(after(changed).isNullOrEmpty())
        val stream = StreamingTurns.join(listOf(ChatTurnUi.Assistant("old")), 1, content, owner)
        val earlierEvent = event.copy(anchor = TimelineAnchor("chat", "prior", "old", 0))
        assertNull(TimelinePlacement.split(stream, listOf(earlierEvent, event)))
        assertEquals(listOf(event), requireNotNull(TimelinePlacement.split(stream,
            listOf(earlierEvent.copy(id = "prior"), event))).current)
    }
}
