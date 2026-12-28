package app.daiyu.android.ui.screens.chat.conversation

import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.unit.Constraints
import app.daiyu.android.storage.ChatHistoryIndex
import app.daiyu.android.WiredActivityTestCase
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.diagnostics.ScrollTextTiming
import app.daiyu.android.diagnostics.ScrollDrawTiming.Kind
import app.daiyu.android.domain.*
import app.daiyu.android.timeline.*
import app.daiyu.android.ui.app.AgentAppTheme
import app.daiyu.android.ui.navigation.PageRetainedContent
import java.io.File

/** One synthetic retained row. Count restarts, not display latency: the clock is controlled
 * and the return uses the real retained page but not the gesture compositor. */
class RetainedReplyWorkTest : WiredActivityTestCase() {
    override val requiresWindowDraw: Boolean get() = true

    fun testRetainedReconnectAndReaderMotion() {
        val anchor = TimelineAnchor("c", "r", "a", 0)
        val events = mutableListOf<ChatTimelineEntry.Reconnect>()
        val blocks = mutableListOf<MessageBlock>()
        var offset = 0L
        repeat(16) { group ->
            repeat(3) { step ->
                val id = "$group-$step"
                val text = "测试记录 $id：检查已读取的内容。\n\n"
                blocks += MessageBlock.Tool(ToolInvocation(ToolCallId("call-$id"), "search", "{}"), "done")
                blocks += MessageBlock.Text("text-$id", text)
                offset += 1L + text.length
            }
            if (group < 15) events += ChatTimelineEntry.Reconnect("cut-$group", anchor,
                1L, "succeeded", 10L, "network", 0, "model", ReconnectPosition(offset))
        }
        fun makeRows(suffix: String): List<ChatTurnUi> {
            val message = Message(MessageId("a"), ConversationId("c"), RunId("r"), Message.ASSISTANT_ROLE,
                blocks + MessageBlock.Text("tail", suffix), RunStatus.RUNNING)
            return ChatTurnMapper.map(listOf(message), reconnects = events)
        }
        var rows by mutableStateOf(makeRows("正在继续"))
        val tail = rows.last() as ChatTurnUi.Assistant
        assertEquals(16, reconnectParts(tail, events).parts.size)
        val updated = makeRows("正在继续，已增加内容。")
        val retention = ChatReplyPresentationRetention()
        val dir = File(activity.getExternalFilesDir(null), "visual-diagnostics/retained-reply")
        check(dir.mkdirs() || dir.isDirectory)
        val file = File(dir, "counts.csv")
        val fields = listOf("parts", "reply", "section", "workflow", "card", "gates", "clock", "settlement", "paint", "render",
            "paintGate", "paintInstall", "newBody", "newInput", "newReceipt", "newBinding", "newScope", "newFlags", "sameBody",
            "indexedTurns", "foldedArchive", "indexedBody")
        val counters = IntArray(fields.size)
        val clock = ScrollTextTiming()
        file.writeText("phase," + fields.joinToString(",") + ",reconnect_calls,reconnect_ns,workflow_calls,workflow_ns\n")
        var covered by mutableStateOf(false)
        var revision by mutableStateOf(0)
        val previous = RuntimeDiagnostics.enabled
        fun frames(count: Int) = repeat(count) {
            ui.mainClock.advanceTimeByFrame()
            awaitNativeWindowDraw(activity.window.decorView)
        }
        fun sample(name: String, count: Int = 6, action: () -> Unit) {
            mainThread { counters.fill(0) }
            val before = clock.draws.completedWork()
            action()
            frames(count)
            val after = clock.draws.completedWork()
            val times = listOf(Kind.RECONNECT_COMPOSE, Kind.WORKFLOW_COMPOSE).flatMap {
                val index = it.ordinal * 2
                listOf(after[index] - before[index], after[index + 1] - before[index + 1])
            }
            file.appendText("$name," + counters.joinToString(",") + "," + times.joinToString(",") + "\n")
        }
        fun capture(name: String) {
            val bitmap = ui.onRoot().captureToImage().asAndroidBitmap()
            File(dir, "$name.png").outputStream().use {
                check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
            }
        }
        ui.mainClock.autoAdvance = false
        try {
            mainThread {
                RuntimeDiagnostics.enabled = true
                ScrollTextTiming.beginReplay(clock)
                ChatPageHostProbe.sampleRebuild = { tag -> counters[fields.indexOf(tag)]++ }
            }
            sample("mount", 36) {
                mainThread { activity.setContent {
                    AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                        PageRetainedContent(!covered, !covered) { active ->
                            CompositionLocalProvider(LocalChatPresentationActive provides active) {
                                val version = revision
                                DaiyuChatScreen(ChatScreenState("测试记录", conversationKey = "test",
                                    turns = rows, timeline = events, scrollRequest = ChatScrollRequest(1),
                                    composer = ComposerUi(phase = ComposerPhase.RUNNING, controlOwnerKey = tail.listKey)),
                                    ChatScreenActions(onCopy = { check(version >= 0) }), presentationRetention = retention)
                            }
                        }
                    }
                } }
            }
            ui.onNodeWithTag("chat-messages").assertIsDisplayed()
            assertTrue("expected real reconnect sections", counters[1] >= 16 && counters[3] >= 16)
            capture("initial")
            sample("idle") {}
            sample("binding") { mainThread { revision++ } }
            repeat(3) { index ->
                sample("cover-$index") { mainThread { covered = true } }
                sample("return-$index") { mainThread { covered = false } }
            }
            ui.onNodeWithTag("chat-messages").assertIsDisplayed()
            capture("return")
            sample("older", 18) { ui.onNodeWithTag("chat-messages").performTouchInput { swipeDown(durationMillis = 310L) } }
            capture("older")
            sample("suffix", 12) { mainThread { rows = updated } }
            sample("newer", 18) { ui.onNodeWithTag("chat-messages").performTouchInput { swipeUp(durationMillis = 310L) } }
            capture("newer")
        } finally {
            mainThread {
                ChatPageHostProbe.sampleRebuild = null
                ScrollTextTiming.endReplay(clock)
                RuntimeDiagnostics.enabled = previous
            }
            ui.mainClock.autoAdvance = true
        }
    }

    /** One measured item, multiple historical turns. Isolate just the image lease from
     * cover, then remount the very same snapshots at both edges. No DB or device data.
     * Counts include restarts; inclusive times are work, not presented frame latency. */
    fun testIndexedHistoryCoverLeaseAndRemount() {
        val statuses = listOf(RunStatus.STOPPED, RunStatus.FAILED, RunStatus.INTERRUPTED, RunStatus.COMPLETED)
        val turns = List(13) { row ->
            val blocks = buildList<MessageContentUi> {
                repeat(if (row < 8) 3 else 2) { section ->
                    val id = "$row-$section"
                    repeat(12) { step ->
                        add(MessageContentUi.Tool(WorkStepUi("step-$id-$step", "检索", "完成", WorkStepState.OK)))
                    }
                    add(MessageContentUi.Text("body-$id", "记录 $id：核对已保存的段落。\n\n" +
                        if (section == 0) "| 项目 | 进度 |\n| --- | --- |\n| $id | 完成 |" else "继续查看历史记录。"))
                }
            }
            ChatTurnUi.Assistant("turn-$row", content = blocks, status = statuses[row % statuses.size])
        }
        val index = ChatHistoryIndex(ConversationId("archive"), listOf(
            ChatHistoryIndex.Row(1L, "answer", "run", "assistant", 0, emptyList(), "bundle")))
        val history = IndexedChatHistory.prepare(index, 1, {}, load = {
            IndexedChatHistory.Content(turns, emptyList(), emptyMap(), emptyList(), 1000L)
        }, prepareMarkdown = { PreparedHistoryMarkdown(it.turns) {} }, detail = { _, _ -> error("unexpected detail") })
        var viewport: LayoutCoordinates? = null
        val segments = ReplySegments { viewport }
        // Each replacement is a different capability; a text-only row must never load media.
        fun lease(id: Int) = MessageImageLoader { _, _, _ -> error("unexpected media request $id") }
        var loader by mutableStateOf<MessageImageLoader?>(lease(0))
        var covered by mutableStateOf(false)
        var visit by mutableIntStateOf(0)
        var bottom by mutableStateOf(false)
        var height = 0
        val dir = File(activity.getExternalFilesDir(null), "visual-diagnostics/indexed-motion")
        check(dir.mkdirs() || dir.isDirectory)
        val csv = File(dir, "counts.csv")
        val fields = listOf("reply", "section", "workflow", "card", "render", "clock", "settlement", "paint",
            "indexedTurns", "foldedArchive", "indexedBody")
        val counts = IntArray(fields.size)
        val timing = ScrollTextTiming()
        val previous = RuntimeDiagnostics.enabled
        csv.writeText("phase," + fields.joinToString(",") + ",height,workflow_calls,workflow_ns\n")
        fun sample(name: String, frames: Int = 8, action: () -> Unit) {
            val before = timing.draws.completedWork()
            mainThread { counts.fill(0); action() }
            repeat(frames) { ui.mainClock.advanceTimeByFrame(); awaitNativeWindowDraw(activity.window.decorView) }
            val after = timing.draws.completedWork()
            val i = Kind.WORKFLOW_COMPOSE.ordinal * 2
            csv.appendText("$name," + counts.joinToString(",") + ",$height,${after[i] - before[i]},${after[i+1] - before[i+1]}\n")
        }
        fun capture(name: String) {
            val bitmap = ui.onRoot().captureToImage().asAndroidBitmap()
            File(dir, "$name.png").outputStream().use { check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)) }
        }
        ui.mainClock.autoAdvance = false
        try {
            mainThread {
                RuntimeDiagnostics.enabled = true
                ScrollTextTiming.beginReplay(timing)
                ChatPageHostProbe.sampleRebuild = { tag -> fields.indexOf(tag).takeIf { it >= 0 }?.let { counts[it]++ } }
            }
            sample("cold", 32) {
                activity.setContent {
                    AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                        PageRetainedContent(!covered, !covered) { active ->
                            CompositionLocalProvider(LocalChatPresentationActive provides active) {
                                Layout(modifier = Modifier.onPlaced { viewport = it }, content = {
                                    key(visit) {
                                        IndexedHistoryRow(history, 0, ChatScreenActions(messageActionsCovered = !active),
                                            loader, {}, null, null, null, null, {}, segments) { }
                                    }
                                }) { children, constraints ->
                                    val row = children.single().measure(Constraints(maxWidth = constraints.maxWidth))
                                    height = row.height
                                    layout(constraints.maxWidth, constraints.maxHeight) {
                                        row.place(0, if (bottom) constraints.maxHeight - row.height else 0)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            val cold = height
            assertTrue("require all 34 workflows on cold mount", counts[2] >= 34 && cold > 0)
            assertTrue("require indexed body composition", counts[fields.indexOf("indexedBody")] > 0)
            assertTrue("require indexed turn composition", counts[fields.indexOf("indexedTurns")] > 0)
            assertTrue("exercise the folded detail path", counts[fields.indexOf("foldedArchive")] > 0)
            capture("cold")
            fun assertNoBodyRestart(phase: String) {
                for (tag in listOf("indexedBody", "indexedTurns", "reply", "section", "workflow", "card", "render")) {
                    assertEquals("unexpected $tag restart: $phase", 0, counts[fields.indexOf(tag)])
                }
                assertEquals(cold, height)
            }
            sample("idle") {}
            sample("lease-off") { loader = null }
            assertNoBodyRestart("lease-off")
            sample("lease-on") { loader = lease(1) }
            assertNoBodyRestart("lease-on")
            sample("cover-only") { covered = true }
            assertNoBodyRestart("cover-only")
            sample("return-only") { covered = false }
            assertNoBodyRestart("return-only")
            repeat(2) { i ->
                sample("cover-$i") { covered = true; loader = null }
                assertNoBodyRestart("cover-$i")
                sample("return-$i") { covered = false; loader = lease(i+2) }
                assertNoBodyRestart("return-$i")
                assertEquals(cold, height)
            }
            capture("return")
            sample("warm-end", 16) { visit++; bottom = true }
            assertEquals(cold, height)
            capture("end")
            sample("place-start", 16) { bottom = false }
            assertEquals(cold, height)
            capture("start")
            sample("warm-start", 16) { visit++ }
            assertEquals(cold, height)
            capture("remount")
        } finally {
            mainThread {
                ChatPageHostProbe.sampleRebuild = null
                ScrollTextTiming.endReplay(timing)
                RuntimeDiagnostics.enabled = previous
            }
            ui.mainClock.autoAdvance = true
        }
    }

    fun testIndexedRebindKeepsOneReconnectFooterAndLiveDeliveryOwner() {
        val owner = TimelineAnchor("archive", "run", "answer", 0)
        val line = ChatTimelineEntry.Reconnect("cut", owner, 1L, "succeeded", 10L, "network", 0,
            "model", ReconnectPosition(6L))
        val text = listOf(MessageContentUi.Text("text", "beforeafter"))
        val reply = ChatTurnUi.Assistant("answer", content = text,
            reconnectSource = ReconnectSourceUi(owner, 0L, text))
        assertEquals(2, reconnectParts(reply, listOf(line)).parts.size)
        // A separate receipt-bearing turn must not inherit the reconnect owner's footer.
        val step = WorkStepUi("file", "交付", "完成", WorkStepState.OK, deliveryReceipt = "{}")
        val delivery = ChatTurnUi.Assistant("file-owner", content = listOf(MessageContentUi.Tool(step)),
            workProcess = WorkProcessUi(listOf(WorkSegmentUi(steps = listOf(step))), "完成"))
        val index = ChatHistoryIndex(ConversationId("archive"), listOf(
            ChatHistoryIndex.Row(1L, "answer", "run", "assistant", 0, emptyList(), "bundle")))
        val history = IndexedChatHistory.prepare(index, 1, {}, load = {
            IndexedChatHistory.Content(listOf(ChatTurnUi.User("user", "问题"), reply, delivery),
                listOf(line), emptyMap(), emptyList(), 100L)
        }, prepareMarkdown = { PreparedHistoryMarkdown(it.turns) {} }, detail = { _, _ -> error("unexpected detail") })
        var generation by mutableIntStateOf(0)
        var covered by mutableStateOf(false)
        val clicks = mutableListOf<String>()
        var extras: Pair<Int, ChatTurnUi.Assistant>? = null
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                val version = generation
                val actions = ChatScreenActions(messageActionsCovered = covered,
                    onCopy = { clicks.add("$version:$it") }, onEditUser = { clicks.add("edit:$version:$it") })
                IndexedHistoryRow(history, 0, actions, null, {}, null, null, null, null,
                    { snapshot -> SideEffect { extras = version to snapshot.reply } }, null) {}
            }
        } }
        val copy = ui.onNode(hasContentDescription("复制回答") and hasAnyAncestor(hasTestTag("chat-turn:answer")))
        ui.waitUntil(5_000) { ui.onAllNodesWithText("after").fetchSemanticsNodes().size == 1 }
        ui.onAllNodesWithTag("timeline:cut").assertCountEquals(1)
        ui.onNodeWithText("before").assertExists()
        copy.assertIsEnabled()
        assertSame(delivery, extras?.second)
        ui.runOnIdle { covered = true; generation++ }
        copy.assertIsNotEnabled()
        ui.onNodeWithContentDescription("编辑").assertIsNotEnabled()
        ui.runOnIdle { covered = false; generation++ }
        copy.assertIsEnabled().performClick()
        ui.onNodeWithContentDescription("编辑").assertIsEnabled().performClick()
        ui.runOnIdle {
            assertEquals(listOf("2:answer", "edit:2:user"), clicks)
            assertEquals(2, extras?.first)
            assertSame(delivery, extras?.second)
        }
    }

    /** Same immutable input, fresh size book on each side. The initial measurement
     * is deliberately real. Move the existing row by placement alone, including
     * a reversal and a jump over untouched sections. No source chat or DB. */
    fun testColdArchiveSectionPlacementMatchesFullRow() {
        val turns = List(23) { turn ->
            val blocks = buildList<MessageContentUi> {
                repeat(2) { group ->
                    val id = turn * 2 + group
                    repeat(12) { step ->
                        add(MessageContentUi.Tool(WorkStepUi("step-$id-$step", "检索", "完成", WorkStepState.OK)))
                    }
                    val paragraphs = List(if (id < 24) 6 else 5) { "记录 $id / $it：检查已保存的段落。" }
                    add(MessageContentUi.Text("body-$id", paragraphs.joinToString("\n\n")))
                }
            }
            ChatTurnUi.Assistant("turn-$turn", content = blocks, status = RunStatus.COMPLETED)
        }
        val index = ChatHistoryIndex(ConversationId("archive"), listOf(
            ChatHistoryIndex.Row(1L, "answer", "run", "assistant", 0, emptyList(), "bundle")))
        val history = IndexedChatHistory.prepare(index, 1, {}, load = {
            IndexedChatHistory.Content(turns, emptyList(), emptyMap(), emptyList(), 1000L)
        }, prepareMarkdown = { PreparedHistoryMarkdown(it.turns) {} }, detail = { _, _ -> error("unexpected detail") })
        val dir = File(activity.getExternalFilesDir(null), "visual-diagnostics/cold-sections")
        check(dir.mkdirs() || dir.isDirectory)
        val csv = File(dir, "work.csv")
        csv.writeText("arm,position,height,first,inside,outside,complete_ink,measure_ns,placement_ns\n")
        val timing = ScrollTextTiming()
        var viewport: LayoutCoordinates? = null
        // This pair isolates *section placement*. A shared, not-yet-mounted header
        // has height zero and the real card won't paint even in the full arm.
        // Hold header sharing off on BOTH sides; ArchiveDensityReplayTest covers it.
        fun session(defer: Boolean) = ReplySegments(deferFirstArchivePlacement = defer,
            shareFoldedHeaders = false) { viewport }
        var segments by mutableStateOf(session(false))
        var position by mutableIntStateOf(0)
        var height = 0
        var measureNs = 0L
        var placementNs = 0L
        val firstIndex = (ScrollTextTiming.Part.entries.size + ScrollTextTiming.MeasurePath.entries.size +
            ScrollTextTiming.InputChange.FIRST_LAYOUT.ordinal) * 2
        val previous = RuntimeDiagnostics.enabled
        val shots = mutableMapOf<String, android.graphics.Bitmap>()
        var referenceHeight = 0
        var referenceFirst = 0L
        var referenceOutside = 0L
        fun sample(arm: String, label: String, change: () -> Unit) {
            val before = timing.draws.completedWork()
            val initial = timing.completedWork()[firstIndex]
            mainThread { measureNs = 0L; placementNs = 0L; change() }
            repeat(if (label == "start") 24 else 8) {
                ui.mainClock.advanceTimeByFrame()
                awaitNativeWindowDraw(activity.window.decorView)
            }
            val after = timing.draws.completedWork()
            fun count(kind: Kind) = after[2 * kind.ordinal] - before[2 * kind.ordinal]
            val first = timing.completedWork()[firstIndex] - initial
            val inside = count(Kind.CARD_INSIDE)
            val outside = count(Kind.CARD_OUTSIDE)
            val ink = count(Kind.COMPLETE_INK)
            csv.appendText("$arm,$label,$height,$first,$inside,$outside,$ink,$measureNs,$placementNs\n")
            val bitmap = ui.onRoot().captureToImage().asAndroidBitmap()
            File(dir, "$arm-$label.png").outputStream().use {
                check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
            }
            if (arm == "full") {
                if (label == "start") {
                    assertTrue("require a real offscreen control: $height/$first/$outside", height > bitmap.height && first > 0 && outside > 0)
                    referenceHeight = height; referenceFirst = first; referenceOutside = outside
                }
                shots[label] = bitmap
            } else {
                assertTrue("pixel mismatch at $label", checkNotNull(shots[label]).sameAs(bitmap))
                if (label == "start") {
                    assertEquals(referenceFirst, first)
                    assertTrue("expected fewer offscreen paints: $outside vs $referenceOutside", outside < referenceOutside)
                }
            }
            assertEquals(referenceHeight, height)
        }
        ui.mainClock.autoAdvance = false
        try {
            mainThread { RuntimeDiagnostics.enabled = true; ScrollTextTiming.beginReplay(timing) }
            for (arm in listOf("full", "near")) {
                sample(arm, "start") {
                    if (arm == "full") activity.setContent {
                        AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                            val session = segments
                            Layout(modifier = Modifier.onPlaced { viewport = it }, content = {
                                key(session) {
                                    IndexedHistoryRow(history, 0, ChatScreenActions(), null, {}, null,
                                        null, null, null, {}, session) { }
                                }
                            }) { children, constraints ->
                                val start = System.nanoTime()
                                val row = children.single().measure(Constraints(maxWidth = constraints.maxWidth))
                                height = row.height
                                measureNs += System.nanoTime() - start
                                layout(constraints.maxWidth, constraints.maxHeight) {
                                    val placed = System.nanoTime()
                                    row.placeWithLayer(0, (constraints.maxHeight - row.height) * position / 2)
                                    placementNs += System.nanoTime() - placed
                                }
                            }
                        }
                    } else segments = session(true)
                }
                sample(arm, "end") { position = 2 }
                sample(arm, "middle") { position = 1 }
                sample(arm, "return") { position = 0 }
            }
        } finally {
            mainThread { ScrollTextTiming.endReplay(timing); RuntimeDiagnostics.enabled = previous }
            ui.mainClock.autoAdvance = true
        }
    }
}
