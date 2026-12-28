package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.MessageMediaVideoBinding
import app.daiyu.android.domain.ConversationId
import app.daiyu.android.domain.RunStatus
import app.daiyu.android.media.video.MessageVideoOwner
import app.daiyu.android.media.video.MessageVideoReference
import app.daiyu.android.storage.SQLiteText
import app.daiyu.android.storage.ChatHistoryIndex
import app.daiyu.android.timeline.ChatTimelineEntry
import app.daiyu.android.timeline.TimelineAnchor
import app.daiyu.android.timeline.ReconnectPosition
import org.junit.Assert.*
import org.junit.Test

class PreparedHistoryTest {
    private val index = ChatHistoryIndex(ConversationId("chat"), (0..239).map {
        ChatHistoryIndex.Row(it.toLong() + 1, "$it", "run", "user", 0, emptyList(), "row-$it")
    })
    private fun content(id: String) = IndexedChatHistory.Content(listOf(ChatTurnUi.User(id, id)), emptyList(),
        mapOf(id to id), emptyList(), 1024)

    @Test fun positionedArchiveNoticesKeepWholeRowPlacementAndJoinedKeys() {
        fun anchor(n: Int) = TimelineAnchor("chat", "run", "answer", n)
        val user = TimelineAnchor("chat", "run", "user", 0)
        fun reply(n: Int, body: String, start: Long): ChatTurnUi.Assistant {
            val items = listOf(MessageContentUi.Text("text-$n", body))
            return ChatTurnUi.Assistant("answer", content = items, listKey = anchor(n).listKey, segmentIndex = n,
                reconnectSource = ReconnectSourceUi(anchor(n), start, items))
        }
        val first = reply(0, "a🙂b", 0).copy(sourceListKeys = listOf(anchor(0).listKey, anchor(1).listKey),
            sourceSegmentIndices = listOf(0, 1))
        val last = reply(2, "second", 4)
        val rows = listOf(first, ChatTurnUi.User("user", "question", listKey = user.listKey, ownerMessageId = "answer"), last)
        fun cut(id: String, pos: Long) = ChatTimelineEntry.Reconnect(id, anchor(0), 1, "succeeded", 2,
            "network", 1, "model", ReconnectPosition(pos))
        val events = listOf(cut("late", 7), cut("zero", 0), cut("seam", 4),
            ChatTimelineEntry.Compression("alias", anchor(1), 1, "saved", null, 5, null, null),
            cut("hidden", 7).copy(noticeVisible = false), cut("legacy", 0).copy(position = null),
            ChatTimelineEntry.ContextLimit("limit", user, 1, 42, 36, 25),
            cut("outside", 200).copy(anchor = anchor(99)))
        val physical = ChatHistoryIndex(ConversationId("chat"), listOf(ChatHistoryIndex.Row(1L, "answer", "run",
            "assistant", 9, listOf("answer", "answer", "user", "answer"), first.listKey)))
        fun build(timeline: List<ChatTimelineEntry>, turns: List<ChatTurnUi> = rows) = IndexedChatHistory.prepare(
            physical, 1, {}, load = { content("answer").copy(turns = turns, timeline = timeline) },
            detail = { _, _ -> error("no read") })
        val whole = build(events)
        val view = whole.listView(false)
        assertSame(whole, whole.listView(true))
        assertEquals(3, view.listCount(1))
        val original = checkNotNull(whole.content(0))
        val reference = ArchiveRenderPlan(original, null)
        val expected = listOf(listOf("zero", "seam", "alias", "legacy"), listOf("limit"), listOf("late", "hidden", "outside"))
        for ((i, turn) in rows.withIndex()) {
            val slice = checkNotNull(view.content(i))
            val actual = ArchiveRenderPlan(slice, null)
            assertSame(turn, slice.turns.single())
            assertSame(original.copyText, slice.copyText)
            assertEquals(original.bytes, slice.bytes)
            assertEquals(expected[i], slice.timeline.map { it.id })
            for (event in slice.timeline) assertSame(events.single { it.id == event.id }, event)
            val key = turn.listKey
            assertEquals(reference.parts[key]?.parts.orEmpty(), actual.parts[key]?.parts.orEmpty())
            assertEquals(reference.fallback[key].orEmpty(), actual.fallback[key].orEmpty())
        }
        assertEquals(0, view.target(ChatScrollRequest(1, listKey = anchor(1).listKey), 3))
        assertEquals(2, view.target(ChatScrollRequest(1, messageId = "answer", segmentIndex = 2), 3))
        assertSame(last, view.visibleSuffix(2).content(0)?.turns?.single())
        for (unsafe in listOf(events + events.first(), events + cut("active", 6).copy(status = "running"),
            events + ChatTimelineEntry.Stopped("unknown", anchor(11), 1),
            events + cut("foreign", 1).copy(anchor = anchor(0).copy(runId = "another")))) {
            val fallback = build(unsafe)
            assertSame(fallback, fallback.listView(false))
        }
        for (unsafe in listOf(last.copy(status = RunStatus.RUNNING), last.copy(isStreaming = true),
            last.copy(cleanupUnconfirmed = true), last.copy(stopRequested = true),
            last.copy(reconnectSource = last.reconnectSource!!.copy(owner = anchor(0))))) {
            assertFalse(build(events, rows.dropLast(1) + unsafe).listView(false).separateTurns)
        }
    }

    @Test fun failureKeepsItsOwnNoticeAndLastActionKeyOrFallsBackAsOneRow() {
        fun key(n: Int) = TimelineAnchor("chat", "run", "answer", n).listKey
        val step = WorkStepUi("read", "read", "failed", WorkStepState.FAILED)
        val work = WorkProcessUi(listOf(WorkSegmentUi(steps = listOf(step))), "流程失败")
        val first = ChatTurnUi.Assistant("answer", status = RunStatus.FAILED, error = "details",
            workProcess = work, content = listOf(MessageContentUi.Tool(step)), listKey = key(0),
            sourceListKeys = listOf(key(0), key(1)), sourceSegmentIndices = listOf(0, 1))
        val last = first.copy(segmentIndex = 2, listKey = key(2), sourceListKeys = emptyList(),
            sourceSegmentIndices = emptyList(), error = null)
        val physical = ChatHistoryIndex(ConversationId("chat"), listOf(ChatHistoryIndex.Row(1L, "answer", "run",
            "assistant", 9, List(3) { "answer" }, first.listKey)))
        val failedNotice = ChatTimelineEntry.Reconnect("notice", TimelineAnchor("chat", "run", "answer", 2),
            1, "failed", 2, "network", 1, "model", null)
        fun view(tail: ChatTurnUi.Assistant, explore: Boolean = false) = IndexedChatHistory.prepare(
            physical, 1, {}, load = { content("answer").copy(turns = listOf(first, tail), timeline = listOf(failedNotice)) },
            detail = { _, _ -> error("no read") }).listView(explore)
        val split = view(last)
        assertEquals(2, split.listCount(1))
        val original = checkNotNull(split.content(0))
        assertSame(first, original.turns.single())
        assertEquals(key(1), (original.turns.single() as ChatTurnUi.Assistant).actionKey)
        assertTrue(original.timeline.isEmpty())
        assertSame(last, split.content(1)?.turns?.single())
        assertSame(failedNotice, split.content(1)?.timeline?.single())
        assertEquals(0, split.target(ChatScrollRequest(1, listKey = key(1)), 2))
        assertFalse(view(last, explore = true).separateTurns)
        val live = app.daiyu.android.MarkdownSourceWindow("text", 0, 4, streaming = true)
        val text = MessageContentUi.Text("id", "text", live)
        for (blocked in listOf(last.copy(finalContent = listOf(text)), last.copy(leadingContent = listOf(text)),
            last.copy(workProcess = work.copy(segments = listOf(WorkSegmentUi(narrationWindow = live)))),
            last.copy(content = listOf(MessageContentUi.Tool(step.copy(liveWaitElapsedMillis = 1L)))),
            last.copy(isStreaming = true), last.copy(cleanupUnconfirmed = true),
            last.copy(status = RunStatus.COMPLETED), last.copy(status = RunStatus.STOPPED),
            last.copy(status = RunStatus.RUNNING), last.copy(stopRequested = true), last.copy(ownerMessageId = "other"),
            last.copy(workProcess = work.copy(running = true)), last.copy(workProcess = work.copy(controlActivity = ToolActivityUi.STOPPING)),
            last.copy(workProcess = work.copy(segments = listOf(WorkSegmentUi(steps = listOf(step.copy(awaitingDispatch = true)))))),
            last.copy(content = listOf(MessageContentUi.Tool(step.copy(state = WorkStepState.AWAITING_EXIT)))),
            last.copy(content = listOf(MessageContentUi.Tool(step.copy(activity = ToolActivityUi.WAITING)))))) {
            assertFalse(view(blocked).separateTurns)
        }
    }

    @Test fun smallWorkflowBundlesSplitWithoutChangingPlainPairsOrSingleReplies() {
        fun history(count: Int, cards: Boolean): IndexedChatHistory {
            val turns = List(count) { n ->
                val key = TimelineAnchor("chat", "run", "answer", n).listKey
                ChatTurnUi.Assistant("answer", listKey = key, segmentIndex = n, finalText = "text-$n",
                    content = if (cards) listOf(MessageContentUi.Tool(WorkStepUi("t$n", "read", "done", WorkStepState.OK)))
                        else emptyList())
            }
            val physical = ChatHistoryIndex(ConversationId("chat"), listOf(ChatHistoryIndex.Row(1L, "answer", "run",
                "assistant", 9, turns.map { it.id }, turns.first().listKey)))
            return IndexedChatHistory.prepare(physical, 1, {}, load = { content("answer").copy(turns = turns) },
                detail = { _, _ -> error("no read") }).listView(false)
        }
        assertFalse(history(1, true).separateTurns)
        assertFalse(history(5, false).separateTurns)
        assertEquals(5, history(5, true).listCount(1))
        assertEquals(8, history(8, false).listCount(1))
    }

    @Test fun renderPagesRejectDifferentOwnersAndDifferentWindows() {
        val reply = ChatTurnUi.Assistant("a", finalText = "Hello **world**")
        val row = content("a").copy(turns = listOf(reply))
        val prepared = PreparedHistoryMarkdown(row.turns) {}
        val plan = ArchiveRenderPlan(row, prepared)
        val sources = listOf(reply.finalText)
        assertEquals(reply.workflowContent(), plan.workflow(reply))
        assertNull(plan.workflow(reply.copy()))
        assertNotNull(plan.projection(prepared, sources, emptyList()))
        assertNull(plan.projection(PreparedHistoryMarkdown(row.turns) {}, sources, emptyList()))
        assertNull(plan.projection(prepared, listOf("different"), emptyList()))
        assertNull(plan.projection(prepared, sources, listOf(app.daiyu.android.MarkdownSourceWindow(reply.finalText, 0, 1))))
        assertTrue(plan.parts.isEmpty() && plan.fallback.isEmpty())
    }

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

    @Test fun failedOrStoppedPrefixesNeedClosedUnambiguousToolSteps() {
        val step = WorkStepUi("tool", "read", "done", WorkStepState.OK)
        val work = WorkProcessUi(listOf(WorkSegmentUi(steps = listOf(step))), "done")
        val text = MessageContentUi.Text("intro", "saved")
        val section = AssistantWorkflowContent(work, listOf(MessageContentUi.Tool(step)), listOf(text))
        for (status in listOf(RunStatus.FAILED, RunStatus.STOPPED)) {
            val reply = ChatTurnUi.Assistant("row", workProcess = work, status = status)
            assertTrue(reply.staticArchivePrefix(section))
            for (excluded in listOf(reply.copy(stopRequested = true), reply.copy(isStreaming = true),
                reply.copy(cleanupUnconfirmed = true), reply.copy(workflowPrefixSealed = true),
                reply.copy(workProcess = work.copy(running = true)), reply.copy(status = RunStatus.RUNNING),
                reply.copy(workProcess = work.copy(controlActivity = ToolActivityUi.PAUSED)))) {
                assertFalse(excluded.staticArchivePrefix(section))
            }
            for (excluded in listOf(step.copy(state = WorkStepState.UNKNOWN), step.copy(activity = ToolActivityUi.PAUSING),
                step.copy(awaitingDispatch = true), step.copy(dedicatedKey = "question"), step.copy(deliveryReceipt = "file"),
                step.copy(liveWaitElapsedMillis = 1L))) {
                assertFalse(reply.staticArchivePrefix(section.copy(steps = listOf(MessageContentUi.Tool(excluded)))))
            }
            assertFalse(reply.staticArchivePrefix(section.copy(work = work.copy(running = true))))
            assertFalse(reply.staticArchivePrefix(section.copy(pending = listOf(text))))
            assertFalse(reply.staticArchivePrefix(section.copy(steps = listOf(text))))
            assertEquals(status, reply.status)
        }
    }

    @Test fun interruptedSectionsRequireAPreparedInactiveArchiveAndKeepTheirRealStatus() {
        val unknown = WorkStepUi("call", "tool", "no receipt", WorkStepState.UNKNOWN, activity = ToolActivityUi.INTERRUPTED)
        val work = WorkProcessUi(listOf(WorkSegmentUi(steps = listOf(unknown))), "中断")
        val reply = ChatTurnUi.Assistant("m", status = RunStatus.INTERRUPTED, workProcess = work)
        val text = MessageContentUi.Text("body", "answer")
        val section = AssistantWorkflowContent(work, listOf(MessageContentUi.Tool(unknown)), listOf(text))
        assertTrue(reply.staticInterruptedArchive(15, section))
        assertFalse(reply.staticInterruptedArchive(0, section))
        assertTrue(reply.copy(workProcess = work.copy(controlActivity = ToolActivityUi.INTERRUPTED))
            .staticInterruptedArchive(15, section))
        // A closed section of a larger projection cannot hide its still-active owner.
        assertFalse(reply.copy(workProcess = work.copy(running = true)).staticInterruptedArchive(15, section))
        assertFalse(reply.copy(workProcess = work.copy(controlActivity = ToolActivityUi.PAUSING))
            .staticInterruptedArchive(15, section))
        val sizes = SegmentSizes()
        val width = androidx.compose.ui.unit.Constraints.fixedWidth(320)
        val height = androidx.compose.ui.unit.IntSize(320, 420)
        fun key(turn: ChatTurnUi.Assistant, ordinal: Int) = ReplySegment.Section(ReplySegment.Prose(turn), ordinal, false, false)
        sizes.record(key(reply, 1), width, height)
        assertEquals(height, sizes.lookup(key(reply, 1), width))
        assertNull(sizes.lookup(key(reply.copy(), 1), width))
        assertNull(sizes.lookup(key(reply, 2), width))
        assertNull(sizes.lookup(key(reply, 1), androidx.compose.ui.unit.Constraints.fixedWidth(321)))
        listOf(reply.copy(isStreaming = true), reply.copy(stopRequested = true),
            reply.copy(cleanupUnconfirmed = true), reply.copy(workflowPrefixSealed = true),
            reply.copy(status = RunStatus.RUNNING), reply.copy(status = RunStatus.STOPPED),
            reply.copy(status = RunStatus.FAILED)).forEach { assertFalse(it.staticInterruptedArchive(15, section)) }
        listOf(section.copy(work = null), section.copy(pending = listOf(text)),
            section.copy(work = work.copy(running = true)),
            section.copy(work = work.copy(controlActivity = ToolActivityUi.PAUSED)),
            section.copy(work = work.copy(controlActivity = ToolActivityUi.RUNNING))).forEach {
            assertFalse(reply.staticInterruptedArchive(15, it))
        }
        val history = IndexedChatHistory.prepare(index, 1, {}, load = { content("0").copy(turns = listOf(reply)) },
            detail = { _, _ -> error("no tool reads") })
        assertNull(history.retainableReplyKey(0))
        assertSame(reply, history.content(0)!!.turns.single())
        assertEquals(RunStatus.INTERRUPTED, reply.status)
        assertEquals(1, work.unconfirmedStepCount)
        assertEquals(WorkStepState.UNKNOWN, work.segments.single().steps.single().state)
    }

    @Test fun progressCountsUseTheTerminalProjectionWithoutInferringToolSuccess() {
        for (state in WorkStepState.entries) for (activity in ToolActivityUi.entries) {
            val step = WorkStepUi("id", "name", "", state, activity = activity)
            val work = WorkProcessUi(listOf(WorkSegmentUi(steps = listOf(step)), WorkSegmentUi(narration = "n")), "")
            val expected = state in setOf(WorkStepState.OK, WorkStepState.FAILED, WorkStepState.NOT_EXECUTED) ||
                state == WorkStepState.UNKNOWN && activity in setOf(ToolActivityUi.UNKNOWN, ToolActivityUi.STOPPED,
                    ToolActivityUi.INTERRUPTED)
            assertEquals("$state $activity", if (expected) 1 else 0, work.completedStepCount)
        }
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

    @Test fun independentPreviewIsReusedOnlyForMatchingSuffix() {
        val suffix = ChatHistoryIndex(index.conversation, index.rows.subList(216, 220))
        val detail: suspend (Int, String) -> WorkStepUi? = { _, _ -> null }
        val preview = IndexedChatHistory.prepare(suffix, 4, {}, load = { content(it.id) },
            previewOnly = true, detail = detail)
        assertTrue(preview.preview)
        assertEquals(4, preview.prefixSize(221))
        val loaded = mutableListOf<String>()
        fun complete(source: ChatHistoryIndex) = IndexedChatHistory.prepare(source, 220, {},
            load = { loaded += it.id; content(it.id) }, readySuffix = preview, detail = detail)
        val full = complete(index)
        assertFalse(full.preview)
        assertEquals((0..215).map { it.toString() }, loaded)
        assertSame(preview.content(0), full.content(216))
        loaded.clear()
        val changed = index.rows.toMutableList().apply { this[218] = this[218].copy(revision = 42) }
        val refreshed = complete(ChatHistoryIndex(index.conversation, changed))
        assertEquals((0..219).map { it.toString() }, loaded)
        assertNotSame(preview.content(0), refreshed.content(216))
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

    @Test fun mediaIndexPreservesPhysicalBoundariesDuplicatesAndNestedSuffixes() {
        val owner = MessageVideoOwner("chat", "user")
        val video = MessageVideoUi(owner, MessageVideoReference(owner,
            "00000000-0000-0000-0000-000000000002", "video/mp4", 123, "b".repeat(64), 1000, 20, 10))
        val blocks = listOf(MessageContentUi.Video(video))
        val user = ChatTurnUi.User("user", "caption", content = blocks)
        val reply = ChatTurnUi.Assistant("reply", content = blocks)
        val binding = MessageMediaVideoBinding("user", "run", video)
        val rows = List(14) { n ->
            val item = content(n.toString())
            if (n in listOf(1, 4, 9, 10, 13)) item.copy(turns = listOf(user, item.turns.single(), reply),
                videos = listOf(binding, binding.copy(physicalMessageId = n.toString()))) else item
        }
        fun verify(history: IndexedChatHistory, start: Int) {
            for (prefix in 0..(rows.size + 1)) {
                val section = rows.drop(start).take(prefix)
                assertEquals(section.flatMap { it.turns }.filter { it == user || it == reply }, history.mediaTurns(prefix))
                assertEquals(section.flatMap { it.videos }, history.mediaBindings(prefix))
            }
        }
        var preview = false
        val history = IndexedChatHistory.prepare(index, rows.size, {}, load = { rows[it.id.toInt()] },
            onPreview = { preview = true; verify(it, 10) }, detail = { _, _ -> error("unexpected detail read") })
        assertTrue(preview)
        verify(history, 0)
        verify(history.visibleSuffix(2).visibleSuffix(2), 4)
        assertSame(history.mediaTurns(14), history.mediaTurns(14))
        assertSame(history.mediaBindings(14), history.mediaBindings(14))
        assertThrows(UnsupportedOperationException::class.java) { (history.mediaTurns(14) as MutableList<*>).clear() }
        verify(history, 0)
    }

    @Test fun streamReadsV2EnvelopesAndRejectsBadUtf8UnknownTagsAndTrailingData() {
        val text = "正文🪶<&>\n".repeat(5400)
        val item = content("id").copy(turns = listOf(ChatTurnUi.User("id", text)), copyText = mapOf("id" to text))
        // Reference encoder from the v2 writer, independent of the streaming adapter.
        val legacy = com.google.gson.GsonBuilder().registerTypeAdapter(ChatTurnUi::class.java,
            com.google.gson.JsonSerializer<ChatTurnUi> { turn, _, ctx -> com.google.gson.JsonObject().apply {
                addProperty("t", 0); add("v", ctx.serialize(turn, ChatTurnUi.User::class.java))
            } }).create().toJson(item)
        assertEquals(legacy, PreparedHistoryCodec.encode(item))
        val blob = legacy.toByteArray()
        val saved = blob.copyOf()
        assertEquals(item, SQLiteText.readBoundUtf8(blob, PreparedHistoryCodec::decode))
        assertArrayEquals(saved, blob)
        assertThrows(Exception::class.java) { SQLiteText.readBoundUtf8(blob + 0x80.toByte(), PreparedHistoryCodec::decode) }
        assertThrows(Exception::class.java) { PreparedHistoryCodec.decode(legacy + "{}") }
        assertThrows(Exception::class.java) { PreparedHistoryCodec.decode(legacy.replaceFirst("\"t\":0", "\"t\":99")) }
        val cancelled = java.util.concurrent.CancellationException("cancel mid-field")
        val reader = object : java.io.StringReader(legacy) {
            var total = 0
            override fun read(buffer: CharArray, offset: Int, length: Int): Int {
                if (total > 4096) throw cancelled
                return super.read(buffer, offset, length).also { total += it }
            }
        }
        assertSame(cancelled, assertThrows(java.util.concurrent.CancellationException::class.java) {
            PreparedHistoryCodec.decode(reader)
        })
        assertThrows(java.util.concurrent.CancellationException::class.java) {
            Thread.currentThread().interrupt()
            try { SQLiteText.readBoundUtf8(blob, PreparedHistoryCodec::decode) } finally { Thread.interrupted() }
        }
    }
}
