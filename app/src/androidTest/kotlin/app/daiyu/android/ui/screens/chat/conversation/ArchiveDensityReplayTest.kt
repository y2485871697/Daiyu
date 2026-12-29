package app.daiyu.android.ui.screens.chat.conversation

import android.graphics.Bitmap
import android.util.Log
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Constraints
import app.daiyu.android.ChatOnboarding
import app.daiyu.android.WiredActivityTestCase
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.diagnostics.ChatGeometryTrace
import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.diagnostics.ScrollDrawTiming.Kind
import app.daiyu.android.diagnostics.ScrollTextTiming
import app.daiyu.android.domain.ConversationId
import app.daiyu.android.domain.RunStatus
import app.daiyu.android.storage.ChatHistoryIndex
import app.daiyu.android.timeline.TimelineAnchor
import app.daiyu.android.timeline.ChatTimelineEntry
import app.daiyu.android.timeline.ReconnectPosition
import app.daiyu.android.ui.app.AgentAppTheme
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import org.json.JSONObject

/** A single synthetic lazy item. The reference and candidate share publication,
 * dimensions and text. This measures work and pixels, not real-clock frame rate. */
class ArchiveDensityReplayTest : WiredActivityTestCase() {
    override val requiresWindowDraw = true

    // Use the focused activity rather than a first-use or release dialog.
    override fun createFixture() = super.createFixture().also { fixture ->
        val startup = fixture.controller.startupContext
        val visitor = ChatOnboarding(startup.getSharedPreferences(ChatOnboarding.PREFERENCES, 0)) { true }
        check(!visitor.needsMode(false))
        visitor.guideShown()
        check(startup.getSharedPreferences("release-reminders", 0).edit()
            .putBoolean("auto_check_releases", false).commit())
    }

    private fun publication(seal: Boolean = false, single: Boolean = false, mapped: Boolean = false): IndexedChatHistory {
        val perTurn = if (single) 69 else 3
        val turns = List(69 / perTurn) { row ->
            val content = buildList<MessageContentUi> {
                repeat(perTurn) { section ->
                    val n = row * perTurn + section
                    repeat(5) { step ->
                        add(MessageContentUi.Tool(WorkStepUi("step-$n-$step", "查询", "完成", WorkStepState.OK)))
                    }
                    val prose = List(6) { "第 $n 组 · 段落 $it，检查位置和顺序。" }.joinToString("\n\n")
                    val grid = if (n % 4 == 0 && n < 64) "\n\n| 编号 | 项目 |\n| --- | --- |\n" +
                        List(6) { "| $it | 表格 $n |" }.joinToString("\n") else ""
                    add(MessageContentUi.Text("text-$n", prose + grid))
                }
            }
            val id = "turn-$row"
            val key = if (mapped) TimelineAnchor("archive", "run", id, 0).listKey else id
            ChatTurnUi.Assistant(id, content = content, status = RunStatus.COMPLETED,
                ownerMessageId = if (mapped) "answer" else id, listKey = key, workflowPrefixSealed = seal)
        }
        val index = ChatHistoryIndex(ConversationId("archive"), listOf(
            ChatHistoryIndex.Row(1L, "answer", "run", "assistant", 0,
                if (mapped) turns.map { it.id } else emptyList(), if (mapped) turns.first().listKey else "bundle")))
        return IndexedChatHistory.prepare(index, 1, {}, load = {
            IndexedChatHistory.Content(turns, emptyList(), emptyMap(), emptyList(), 1000L)
        }, prepareMarkdown = { PreparedHistoryMarkdown(it.turns) {} }, detail = { _, _ -> error("unexpected detail") })
    }

    // Independent fixtures, not a replay of a user's conversation. Reuse one
    // immutable publication for the unsliced control and the lazy list.
    private fun workflowPublication(positioned: Boolean, failed: Boolean, stopped: Boolean = false): IndexedChatHistory {
        val count = if (positioned) 12 else if (failed) 9 else 5
        val examples = checkNotNull(publication(seal = positioned).content(0)).turns
        val original = TimelineAnchor("archive", "run", "answer", 0)
        var offset = 0L
        var ordinal = 0
        val events = mutableListOf<ChatTimelineEntry>()
        val turns = List(count) { i ->
            if (positioned && i == count / 2) {
                ChatTurnUi.User("supplement", "补充说明", listKey = original.copy(messageId = "supplement").listKey,
                    ownerMessageId = "answer")
            } else {
                val anchor = original.copy(segment = ordinal++)
                val example = examples[i] as ChatTurnUi.Assistant
                // For the 9-turn case, keep 8 x 3 + 2 tool groups. The final
                // section alone owns the error. A failed reconnect owns its own notice.
                val sample = when {
                    stopped -> example.copy(status = RunStatus.STOPPED, content = if (i != count - 1) example.content
                        else example.content + MessageContentUi.Tool(WorkStepUi("undispatched", "查询", "已停止",
                            WorkStepState.UNKNOWN, activity = ToolActivityUi.STOPPED, awaitingDispatch = true)))
                    failed -> example.copy(status = RunStatus.FAILED,
                        content = if (!positioned && i == count - 1) example.content.dropLast(6) else example.content,
                        error = if (!positioned && i == count - 1) "synthetic failure" else null)
                    else -> example
                }
                val source = if (!positioned) null else ReconnectSourceUi(anchor, offset, sample.content)
                if (positioned && (i == 0 || i == count / 2 + 1)) {
                    // The second offset belongs to a later occurrence of the same reply,
                    // not the one named in the anchor. It must not also get a footer.
                    val hiddenStop = stopped && i > 0
                    events.add(ChatTimelineEntry.Reconnect("notice-$i", original, i.toLong(),
                        if (hiddenStop) "stopped" else if (failed && i > 0) "failed" else "succeeded", 1,
                        "network", 1, "model", ReconnectPosition(offset + 5), noticeVisible = !hiddenStop))
                }
                offset += sample.content.sumOf { if (it is MessageContentUi.Text) it.text.length.toLong() else 1L }
                val joinedTail = stopped && i == count - 1
                val tailAnchor = if (joinedTail) original.copy(segment = ordinal++) else anchor
                if (joinedTail) events.add(ChatTimelineEntry.Stopped("saved-stop", tailAnchor, i.toLong()))
                sample.copy(id = "answer", listKey = anchor.listKey, ownerMessageId = "answer",
                    segmentIndex = anchor.segment, reconnectSource = source,
                    sourceListKeys = if (joinedTail) listOf(anchor.listKey, tailAnchor.listKey) else emptyList(),
                    sourceSegmentIndices = if (joinedTail) listOf(anchor.segment, tailAnchor.segment) else emptyList())
            }
        }
        val segments = turns.map { it.id }.let { if (stopped) it + "answer" else it }
        val row = ChatHistoryIndex.Row(1L, "answer", "run", "assistant", 1L, segments, original.listKey)
        return IndexedChatHistory.prepare(ChatHistoryIndex(ConversationId("archive"), listOf(row)), 1, {}, load = {
            IndexedChatHistory.Content(turns, events, emptyMap(), emptyList(), 2048L)
        }, prepareMarkdown = { PreparedHistoryMarkdown(it.turns) {} }, detail = { _, _ -> error("unexpected detail") })
    }

    fun testMappedOwnerKeepsOriginalKeysAndExactRestoreAcrossPrepend() {
        val owner = "answer"
        fun key(id: String, n: Int) = TimelineAnchor("archive", "run", id, n).listKey
        val pieces = List(9) { i ->
            val id = if (i % 2 == 0) owner else "user-$i"
            val n = i / 2 + if (i > 0) 1 else 0
            if (id != owner) ChatTurnUi.User(id, "正文", ownerMessageId = owner, listKey = key(id, 0))
            else ChatTurnUi.Assistant(id, finalText = "回答 $i", segmentIndex = n, listKey = key(id, n),
                sourceListKeys = if (i == 0) listOf(key(id, 0), key(id, 1)) else listOf(key(id, n)),
                sourceSegmentIndices = if (i == 0) listOf(0, 1) else listOf(n))
        }
        val ids = listOf(owner) + pieces.map { it.id }
        val dense = ChatHistoryIndex.Row(2, owner, "run", "assistant", 1, ids, key(owner, 0))
        val after = ChatTurnUi.Assistant("after", finalText = "尾行", listKey = key("after", 0))
        val rows = listOf(dense.copy(seq = 1, id = "before", key = key("before", 0), segments = emptyList()),
            dense, dense.copy(seq = 3, id = after.id, key = after.listKey, segments = emptyList()))
        val calls = mutableListOf<Int>()
        fun prepare(items: List<ChatTurnUi>, table: List<ChatHistoryIndex.Row> = rows) = IndexedChatHistory.prepare(
            ChatHistoryIndex(ConversationId("archive"), table), 3, {}, load = { row ->
                val turns = when (row.seq) {
                    1L -> listOf(ChatTurnUi.Assistant(row.id, listKey = row.key))
                    2L -> items
                    else -> listOf(after)
                }
                IndexedChatHistory.Content(turns, emptyList(), emptyMap(), emptyList(), 4096L)
            }, prepareMarkdown = { PreparedHistoryMarkdown(it.turns) {} }, detail = { pos, _ -> calls.add(pos); null })
        val original = prepare(pieces)
        val view = original.listView(false)
        assertSame(original.index, view.index)
        assertEquals(11, view.listCount(3))
        assertEquals(10, view.listCount(2))
        assertEquals(9, original.content(1)?.turns?.size)
        assertSame(original.markdown(2), view.expandedMarkdown(10, after))
        assertEquals(after.listKey, view.retainableReplyKey(10))
        assertNull(view.retainableReplyKey(9))
        for (i in pieces.indices) {
            val slot = i + 1
            val turn = pieces[i]
            assertEquals(i != pieces.lastIndex, view.continuedAfter(slot))
            assertSame(turn, view.content(slot)?.turns?.single())
            assertEquals(owner, view.slotOwner(slot))
            assertEquals(turn.listKey, view.slotKey(slot))
            val request = ChatScrollRequest(1, listKey = turn.listKey, ownerMessageId = owner, viewportOffsetPx = 13)
            assertEquals(slot, view.target(request, 11))
            assertEquals(-1, view.target(request, slot))
            assertEquals(-1, view.target(request.copy(ownerMessageId = "before"), 11))
            assertEquals(slot, view.target(request.copy(messageId = turn.id, listKey = null,
                segmentIndex = turn.segmentIndex, viewportOffsetPx = null), 11))
        }
        assertEquals(1, view.target(ChatScrollRequest(2, listKey = key(owner, 1)), 11))
        assertEquals(-1, view.target(ChatScrollRequest(3, messageId = owner, segmentIndex = 99), 11))
        val tail = view.visibleSuffix(4)
        assertEquals(7, tail.listCount(3))
        assertEquals(after.listKey, tail.retainableReplyKey(6))
        assertEquals(4, relocatedArchiveIndex(7, 11, 0, tail.slotKey(0), view))
        assertEquals(-1, relocatedArchiveIndex(7, 11, 0, "unknown", view))
        kotlinx.coroutines.runBlocking {
            view.loadToolDetail(9, "a"); tail.loadToolDetail(0, "b"); tail.loadToolDetail(6, "c")
        }
        assertEquals(listOf(1, 1, 2), calls)
        assertFalse(prepare(pieces.dropLast(1)).listView(false).separateTurns)
        assertFalse(prepare(pieces.toMutableList().also { it[1] = (it[1] as ChatTurnUi.User).copy(pending = true) })
            .listView(false).separateTurns)
        assertFalse(prepare(pieces, rows.dropLast(1) + rows.last().copy(key = pieces[2].listKey)).listView(false).separateTurns)
        for (scale in listOf(1f, 1.15625f, 1.375f, 2.625f, 3.5f)) with(androidx.compose.ui.unit.Density(scale)) {
            assertEquals(26.dp.roundToPx(), 10.dp.roundToPx() + archiveExtraPx().toDp().roundToPx())
        }
    }

    fun testProductionListRestoresInteriorSlotWithoutMountingWholeArchive() {
        val history = publication(seal = true, mapped = true)
        val turns = checkNotNull(history.content(0)).turns
        val target = turns[11]
        val visited = mutableSetOf<String>()
        val request = ChatScrollRequest(1, followBottom = false, listKey = target.listKey,
            ownerMessageId = target.ownerMessageId, viewportOffsetPx = 37)
        val dir = File(activity.getExternalFilesDir(null), "visual-diagnostics/dense-granularity")
        check(dir.mkdirs() || dir.isDirectory)
        mainThread {
            activity.setContent {
                AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    ChatMessageList(emptyList(), remember { ChatScreenActions() }, indexedHistory = history,
                        indexedPrefixSize = 1, scrollRequest = request, onTurnComposed = { visited.add(it) })
                }
            }
        }
        ui.waitForIdle()
        val read = ui.onNodeWithTag("chat-messages", useUnmergedTree = true).fetchSemanticsNode().config[ChatListMeasurePosition]
        mainThread {
            val position = read()
            assertEquals(11, position.index)
            assertEquals(37, position.offset)
            assertTrue(target.listKey in visited)
            assertTrue(visited.size < turns.size)
        }
        ui.onNodeWithTag("chat-turn:turn-11", useUnmergedTree = true).assertIsDisplayed()
        File(dir, "production-restore.png").outputStream().use {
            check(ui.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it))
        }
    }

    private class Visit(val history: IndexedChatHistory, val segments: ReplySegments) {
        val state = LazyListState()
        val pages = ArchiveRenderPages()
    }

    /** Same LazyColumn, same viewport, same data and same per-visit size budget.
     * Nested composition time is included in lazy measurement, not added to it.
     * The manual clock fences verify pixels, not real-time gesture smoothness. */
    fun testArchiveItemGranularity() = compareGranularity(workflowBundles = false)

    fun testWorkflowAndReconnectGranularity() = compareGranularity(workflowBundles = true)

    fun testFailedWorkflowAndReconnectGranularity() = compareGranularity(workflowBundles = true, failed = true)

    fun testStoppedWorkflowKeepsItsFooterAndPositionedReconnect() = compareGranularity(workflowBundles = true, stopped = true)

    private fun checkSavedStopSlots(whole: IndexedChatHistory, split: IndexedChatHistory, center: Int) {
        val physical = checkNotNull(whole.content(0))
        val tail = checkNotNull(split.content(physical.turns.lastIndex))
        val reply = tail.turns.single() as ChatTurnUi.Assistant
        val stop = physical.timeline.filterIsInstance<ChatTimelineEntry.Stopped>().single()
        assertEquals(reply.actionKey, stop.anchor.listKey)
        assertTrue(reply.listKey != reply.actionKey)
        assertEquals(physical.turns.lastIndex, split.target(ChatScrollRequest(1, listKey = reply.actionKey), physical.turns.size))
        assertTrue((0 until physical.turns.lastIndex).none { i ->
            checkNotNull(split.content(i)).timeline.any { it is ChatTimelineEntry.Stopped }
        })
        assertSame(stop, tail.timeline.single())
        val cut = physical.timeline.filterIsInstance<ChatTimelineEntry.Reconnect>().single { !it.noticeVisible }
        val cutSlot = checkNotNull(split.content(center + 1))
        assertSame(cut, cutSlot.timeline.single())
        assertEquals(setOf(cut.id), reconnectParts(cutSlot.turns.single() as ChatTurnUi.Assistant, listOf(cut)).placedIds)
        assertEquals(setOf(cut.id), reconnectPartsForTurns(physical.turns, listOf(cut)).values.flatMap { it.placedIds }.toSet())

        fun keepsWhole(content: IndexedChatHistory.Content) =
            assertNull(ArchiveTurnSlots.prepare(whole.index, 0, listOf(content), {}))
        keepsWhole(physical.copy(timeline = physical.timeline + stop.copy(id = "duplicate-stop")))
        val earlier = physical.timeline.filterIsInstance<ChatTimelineEntry.Reconnect>().first().anchor
        keepsWhole(physical.copy(timeline = physical.timeline.dropLast(1) + stop.copy(anchor = earlier)))
        keepsWhole(physical.copy(turns = physical.turns.dropLast(1) + reply.copy(cleanupUnconfirmed = true)))
        val held = (reply.content.last() as MessageContentUi.Tool).step.copy(awaitingExecutionTarget = true)
        keepsWhole(physical.copy(turns = physical.turns.dropLast(1) +
            reply.copy(content = reply.content.dropLast(1) + MessageContentUi.Tool(held))))
    }

    private fun compareGranularity(workflowBundles: Boolean, failed: Boolean = false, stopped: Boolean = false) {
        val group = when {
            stopped -> "stopped-granularity"
            failed -> "failed-granularity"
            workflowBundles -> "workflow-granularity"
            else -> "dense-granularity"
        }
        val dir = File(activity.getExternalFilesDir(null), "visual-diagnostics/$group")
        check(dir.mkdirs() || dir.isDirectory)
        val csv = File(dir, "cost.csv")
        csv.writeText("sealed,split,phase,visible,turns,workflows,bypass,direct,slots,tables,compose_ns,measure_ns,place_ns,match\n")
        val timing = ScrollTextTiming()
        val previous = RuntimeDiagnostics.enabled
        val records = CopyOnWriteArrayList<JSONObject>()
        val listener = ChatGeometryTrace.observe { event ->
            when (event.optString("event")) {
                "archive_render_mount", "history_table_mount" -> records.add(event)
            }
        }
        var viewport: LayoutCoordinates? = null
        var measure = 0L
        var place = 0L
        var workflows = 0
        val turns = mutableSetOf<String>()
        var current by mutableStateOf<Visit?>(null)
        ui.mainClock.autoAdvance = false
        try {
            mainThread {
                RuntimeDiagnostics.enabled = true
                ScrollTextTiming.beginReplay(timing)
                ChatPageHostProbe.sampleRebuild = { if (it == "workflow") workflows++ }
                activity.setContent {
                    AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                        val visit = current
                        if (visit != null) key(visit) {
                            val history = visit.history
                            val count = history.listCount(1)
                            val actions = remember { ChatScreenActions() }
                            LazyColumn(state = visit.state, verticalArrangement = Arrangement.spacedBy(10.dp),
                                modifier = Modifier.fillMaxSize().onPlaced { viewport = it }.layout { child, constraints ->
                                    val start = System.nanoTime()
                                    val list = child.measure(constraints)
                                    measure += System.nanoTime() - start
                                    layout(list.width, list.height) {
                                        val before = System.nanoTime()
                                        list.place(0, 0)
                                        place += System.nanoTime() - before
                                    }
                                }) {
                                items(count, key = { checkNotNull(history.slotKey(it)) }, contentType = { "indexed-history" }) { i ->
                                    IndexedHistoryRow(history, i, actions, null, {}, null, null, null,
                                        { turns.add(it) }, {}, visit.segments, pages = visit.pages) { }
                                }
                            }
                        }
                    }
                }
            }
            for (seal in if (stopped) listOf(true) else listOf(true, false)) {
                val whole = if (workflowBundles) workflowPublication(positioned = seal, failed = failed, stopped = stopped)
                    else publication(seal, mapped = true)
                val split = whole.listView(touchExploration = false)
                assertSame(whole, whole.listView(touchExploration = true))
                val total = if (!workflowBundles) 23 else if (seal) 12 else if (failed) 9 else 5
                val center = total / 2
                assertEquals(total, split.listCount(1))
                val source = checkNotNull(whole.content(0)).turns
                check(source.size == total && source.indices.all {
                    checkNotNull(split.content(it)).turns.single() === source[it] && split.markdown(it) === whole.markdown(0)
                })
                if (stopped) checkSavedStopSlots(whole, split, center)
                val refs = mutableMapOf<String, Bitmap>()
                var middle = 0
                fun sample(byTurn: Boolean, phase: String, target: String, cold: Boolean = false, remount: Boolean = false) {
                    val before = timing.draws.completedWork()
                    mainThread {
                        measure = 0L; place = 0L; workflows = 0; turns.clear(); records.clear()
                        if (cold || remount) {
                            viewport = null
                            // Keep both original controls fixed so lazy item granularity is the only variable.
                            val segments = if (cold) ReplySegments(shareFoldedHeaders = false, reuseSealedSections = false) { viewport }
                                else checkNotNull(current).segments
                            current = Visit(if (byTurn) split else whole, segments)
                        }
                        val state = checkNotNull(current).state
                        when (target) {
                            "bottom" -> state.requestScrollToItem(if (byTurn) source.lastIndex else 0, Int.MAX_VALUE / 4)
                            "middle" -> if (byTurn) state.requestScrollToItem(center) else state.requestScrollToItem(0, middle)
                            "seam" -> if (byTurn) state.requestScrollToItem(center, -120) else state.requestScrollToItem(0, middle - 120)
                            else -> state.requestScrollToItem(0)
                        }
                    }
                    repeat(if (cold || remount) 22 else 10) {
                        ui.mainClock.advanceTimeByFrame()
                        awaitNativeWindowDraw(activity.window.decorView)
                    }
                    val shot = ui.onRoot().captureToImage().asAndroidBitmap()
                    val i = 2 * Kind.INDEXED_TURNS.ordinal + 1
                    val compose = timing.draws.completedWork()[i] - before[i]
                    val mounted = records.filter { it.optString("event") == "archive_render_mount" }
                    fun count(field: String) = mounted.sumOf { it.getInt("section_$field") }
                    val tables = records.count { it.optString("event") == "history_table_mount" }
                    val visible = checkNotNull(current).state.layoutInfo.visibleItemsInfo.size
                    val ref = refs[target]
                    if (ref == null) { check(!byTurn); refs[target] = shot }
                    val match = ref == null || ref.sameAs(shot)
                    val line = listOf(seal, byTurn, phase, visible, turns.size, workflows, count("bypass"),
                        count("direct"), count("slot"), tables, compose, measure, place, match).joinToString(",")
                    csv.appendText(line + "\n")
                    Log.i("DenseGranularity", line)
                    if (phase in setOf("start", "middle", "seam", "bottom") || !match) {
                        File(dir, "$seal-$byTurn-$phase.png").outputStream().use { check(shot.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                    }
                    assertTrue("pixel mismatch: $line", match)
                    assertTrue("empty view: $line", visible > 0)
                    if (failed && !seal && phase == "bottom") {
                        val last = source.last() as ChatTurnUi.Assistant
                        val key = workflowSectionKey(last.listKey, last.workflowContent().presentationSections().lastIndex)
                        ui.onAllNodesWithTag("timeline:request-error:$key", useUnmergedTree = true).assertCountEquals(1)
                    }
                    if (stopped && phase == "bottom") {
                        ui.onAllNodesWithTag("timeline:saved-stop", useUnmergedTree = true).assertCountEquals(1)
                        ui.onAllNodesWithTag("timeline:notice-${center + 1}", useUnmergedTree = true).assertCountEquals(0)
                    }
                    if (failed && seal && phase == "start" && !byTurn) {
                        ui.onAllNodesWithTag("timeline:notice-${center + 1}", useUnmergedTree = true).assertCountEquals(1)
                    }
                    if (cold) {
                        if (workflowBundles) {
                            assertTrue("unexpected mounted turns: $line", if (byTurn) turns.size in 1 until total else turns.size == total)
                            assertTrue("empty workflow: $line", workflows > 0)
                            if (failed && !seal) assertTrue("26-group failure: $line",
                                if (byTurn) workflows < 26 else workflows >= 26)
                        } else {
                            assertTrue("unexpected lazy work: $line", if (byTurn) turns.size in 1 until source.size && workflows in 1..68
                                else turns.size == source.size && workflows >= 69)
                            if (!byTurn) assertEquals("section path: $line", 69, if (seal) count("bypass") else count("direct"))
                        }
                    }
                    if (phase == "start" && !byTurn) {
                        fun y(n: Int): Float {
                            val id = source[n].id
                            val occurrence = source.take(n).count { it.id == id }
                            return ui.onAllNodesWithTag("chat-turn:$id", useUnmergedTree = true)[occurrence]
                                .fetchSemanticsNode().positionInRoot.y
                        }
                        middle = (y(center) - y(0)).toInt()
                        check(middle > 120)
                    }
                }
                for (byTurn in listOf(false, true)) {
                    sample(byTurn, "start", "top", cold = true)
                    sample(byTurn, "middle", "middle")
                    sample(byTurn, "seam", "seam")
                    sample(byTurn, "bottom", "bottom")
                    sample(byTurn, "reverse", "middle")
                    sample(byTurn, "remount", "top", remount = true)
                }
                repeat(if (stopped) 1 else 4) { round ->
                    for (byTurn in listOf(round % 2 == 1, round % 2 == 0)) {
                        sample(byTurn, "cold-$round", "top", cold = true)
                    }
                }
            }
        } finally {
            mainThread {
                ChatPageHostProbe.sampleRebuild = null
                ScrollTextTiming.endReplay(timing)
                RuntimeDiagnostics.enabled = previous
                listener.close()
            }
            ui.mainClock.autoAdvance = true
        }
    }

    fun testDenseRowReentryAndReversal() = denseReplay(sealedRow = false, single = false)

    fun testSealedBundleReentry() = denseReplay(sealedRow = true, single = false)

    fun testSealedSingleReplyReentry() = denseReplay(sealedRow = true, single = true)

    private fun denseReplay(sealedRow: Boolean, single: Boolean) {
        val history = publication(sealedRow, single)
        val pages = ArchiveRenderPages()
        if (sealedRow) {
            val reply = checkNotNull(history.content(0)).turns.first() as ChatTurnUi.Assistant
            val section = reply.workflowContent().presentationSections().first()
            val step = (section.steps.first() as MessageContentUi.Tool).step
            assertTrue(reply.staticSealedArchive(section))
            for (status in RunStatus.values()) if (status != RunStatus.COMPLETED) {
                assertFalse(reply.copy(status = status).staticSealedArchive(section))
            }
            for (changed in listOf(reply.copy(workflowPrefixSealed = false), reply.copy(isStreaming = true),
                reply.copy(stopRequested = true), reply.copy(cleanupUnconfirmed = true), reply.copy(error = "error"))) {
                assertFalse(changed.staticSealedArchive(section))
            }
            for (changed in listOf(step.copy(dedicatedKey = "question"), step.copy(deliveryReceipt = "result"),
                step.copy(state = WorkStepState.UNKNOWN), step.copy(awaitingDispatch = true),
                step.copy(waitStartedAtNanos = 1L), step.copy(liveWaitElapsedMillis = 1L))) {
                assertFalse(reply.staticSealedArchive(section.copy(steps = listOf(MessageContentUi.Tool(changed)))))
            }
            assertFalse(reply.staticSealedArchive(section.copy(pending = section.body)))
            assertFalse(reply.staticSealedArchive(section.copy(work = checkNotNull(section.work).copy(running = true))))
        }
        val group = if (!sealedRow) "dense-archive" else if (single) "sealed-single" else "sealed-bundle"
        val dir = File(activity.getExternalFilesDir(null), "visual-diagnostics/$group")
        check(dir.mkdirs() || dir.isDirectory)
        var viewport: LayoutCoordinates? = null
        var segments by mutableStateOf(ReplySegments(deferFirstArchivePlacement = false,
            shareFoldedHeaders = false, reuseSealedSections = false) { viewport })
        var position by mutableIntStateOf(0)
        var visit by mutableIntStateOf(0)
        var height = 0
        var refHeight = 0
        var workflows = 0
        var traversal = 0L
        var placement = 0L
        val rows = CopyOnWriteArrayList<JSONObject>()
        val timing = ScrollTextTiming()
        val previous = RuntimeDiagnostics.enabled
        val references = mutableMapOf<Int, Bitmap>()
        val listener = ChatGeometryTrace.observe { event ->
            when (event.optString("event")) {
                "archive_render_mount", "history_table_mount", "workflow_presentation_binding" -> rows.add(event)
            }
        }
        val csv = File(dir, "work.csv")
        csv.writeText("phase,height,workflows,mounts,table_mounts,bypass,direct,slots,forced,inside,outside,compose_ns,measure_ns,placement_ns,headers,header_ns,work_ns\n")
        fun sample(phase: String, target: Int, remount: Boolean = false, action: () -> Unit = {}) {
            val before = timing.draws.completedWork()
            mainThread {
                rows.clear(); workflows = 0; traversal = 0L; placement = 0L
                if (remount) visit++
                position = target
                action()
            }
            repeat(if (remount || phase == "full") 22 else 10) {
                ui.mainClock.advanceTimeByFrame()
                awaitNativeWindowDraw(activity.window.decorView)
            }
            val shot = ui.onRoot().captureToImage().asAndroidBitmap()
            val after = timing.draws.completedWork()
            fun diff(kind: Kind, offset: Int = 0): Long {
                val i = 2 * kind.ordinal + offset
                return after[i] - before[i]
            }
            val trace = rows.lastOrNull { it.optString("event") == "archive_render_mount" }
            val stamp = trace?.getLong("lookup_ns")
            val bound = rows.filter { stamp != null && it.optLong("archive_ns", -1L) == stamp }
            val mounts = bound.count { it.optString("phase") == "mount" }
            val tables = bound.count { it.optString("event") == "history_table_mount" }
            fun sectionCount(name: String) = trace?.getInt("section_$name") ?: -1
            val line = listOf(phase, height, workflows, mounts, tables, sectionCount("bypass"), sectionCount("direct"),
                sectionCount("slot"), sectionCount("forced"), diff(Kind.CARD_INSIDE), diff(Kind.CARD_OUTSIDE),
                diff(Kind.INDEXED_TURNS, 1), traversal, placement, diff(Kind.CARD_HEADER),
                diff(Kind.CARD_HEADER, 1), diff(Kind.WORKFLOW_COMPOSE, 1)).joinToString(",")
            csv.appendText(line + "\n")
            Log.i("DenseArchive", line)
            File(dir, "$phase.png").outputStream().use { check(shot.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            if (phase == "full") {
                refHeight = height
                assertTrue("control must mount all sections: $line", workflows >= 69 && height > shot.height)
                assertNotNull("missing mount: $line", trace)
                assertEquals("workflow association: $line", 69, mounts)
                assertEquals("table association: $line", 16, tables)
                assertEquals(69, sectionCount(if (sealedRow) "bypass" else "direct"))
            }
            if (phase == "share-cold" || phase.startsWith("base-")) {
                val headers = diff(Kind.CARD_HEADER)
                // The exact same 69 workflows must still be rendered. Only offscreen
                // copies of the same collapsed header may skip first measurement.
                assertEquals(line, 69, mounts)
                assertEquals(line, 69, sectionCount("direct"))
                if (phase == "share-cold") assertTrue(line, headers in 1L..68L)
                else assertTrue(line, headers >= 69L)
            }
            if (sealedRow && phase == "cold") assertEquals(line, 69, sectionCount("direct"))
            if (sealedRow && phase.startsWith("eager-")) {
                assertEquals(line, 69, sectionCount("bypass"))
                assertTrue(line, workflows >= 69)
            }
            if (sealedRow && (phase.startsWith("reenter-") || phase.startsWith("reuse-"))) {
                assertEquals(line, 69, sectionCount("slot"))
                assertTrue(line, workflows in 1..68 && tables < 16)
            }
            assertEquals("row height: $phase", refHeight, height)
            val reference = references[target]
            if (reference == null) references[target] = shot else assertTrue("pixel mismatch at $phase", reference.sameAs(shot))
        }
        ui.mainClock.autoAdvance = false
        try {
            mainThread {
                RuntimeDiagnostics.enabled = true
                ScrollTextTiming.beginReplay(timing)
                ChatPageHostProbe.sampleRebuild = { if (it == "workflow") workflows++ }
            }
            sample("full", 0) {
                activity.setContent {
                    AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                        val current = segments
                        Layout(modifier = Modifier.onPlaced { viewport = it }, content = {
                            key(visit) {
                                IndexedHistoryRow(history, 0, ChatScreenActions(), null, {}, null,
                                    null, null, null, {}, current, pages = pages) { }
                            }
                        }) { children, constraints ->
                            val start = System.nanoTime()
                            val row = children.single().measure(Constraints(maxWidth = constraints.maxWidth))
                            traversal += System.nanoTime() - start
                            height = row.height
                            layout(constraints.maxWidth, constraints.maxHeight) {
                                val beforePlacement = System.nanoTime()
                                row.place(0, (constraints.maxHeight - row.height) * position / 2)
                                placement += System.nanoTime() - beforePlacement
                            }
                        }
                    }
                }
            }
            sample("full-bottom", 2)
            sample("full-middle", 1)
            val eager = segments
            // Keep the section-only comparison independent of folded header sharing.
            val candidate = ReplySegments(shareFoldedHeaders = false) { viewport }
            sample("cold", 0, true) { segments = candidate }
            sample("reenter-bottom", 2, true)
            sample("jump", 0)
            sample("reenter-middle", 1, true)
            sample("reverse", 2)
            sample("reenter-start", 0, true)
            if (sealedRow) {
                // Same immutable owner, same offsets, both budgets already visited. Include
                // both ends and a reversal, alternating which arm goes first on remount.
                for ((round, target) in listOf(2, 1, 0, 1).withIndex()) {
                    for (reuse in listOf(round % 2 == 1, round % 2 == 0)) {
                        val arm = if (reuse) "reuse" else "eager"
                        sample("$arm-$round", target, true) { segments = if (reuse) candidate else eager }
                    }
                }
                return
            }
            // Measure the full controls and candidate on the same row, each with a fresh
            // size budget. Alternate order, then exercise a move without measurement.
            repeat(4) { round ->
                for (shared in listOf(round % 2 == 1, round % 2 == 0)) {
                    val name = if (shared) "share" else "base"
                    sample("$name-$round", 0, true) {
                        segments = ReplySegments(shareFoldedHeaders = shared) { viewport }
                    }
                }
            }
            // Exercise the production default, not a forced-on probe.
            sample("share-cold", 0, true) { segments = ReplySegments { viewport } }
            sample("share-jump", 2)
            sample("share-reverse", 1)
            sample("share-return", 0)
            sample("share-reentry", 2, true)
        } finally {
            mainThread {
                ChatPageHostProbe.sampleRebuild = null
                ScrollTextTiming.endReplay(timing)
                RuntimeDiagnostics.enabled = previous
                listener.close()
            }
            ui.mainClock.autoAdvance = true
        }
    }
}
