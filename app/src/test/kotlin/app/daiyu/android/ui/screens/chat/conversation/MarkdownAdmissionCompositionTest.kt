package app.daiyu.android.ui.screens.chat.conversation

import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.Constraints
import org.robolectric.Robolectric
import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composition
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.LocalContext
import app.daiyu.android.MarkdownParser
import app.daiyu.android.diagnostics.ScrollTextTiming
import app.daiyu.android.domain.ConversationId
import app.daiyu.android.storage.ChatHistoryIndex
import top.yukonga.miuix.kmp.theme.MiuixTheme
import app.daiyu.android.domain.RunStatus
import app.daiyu.android.timeline.ChatTimelineEntry
import app.daiyu.android.timeline.ReconnectPosition
import app.daiyu.android.timeline.TimelineAnchor
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [30])
class MarkdownAdmissionCompositionTest {
    private class NoNodes : AbstractApplier<Unit>(Unit) {
        override fun insertBottomUp(index: Int, instance: Unit) = Unit
        override fun insertTopDown(index: Int, instance: Unit) = Unit
        override fun move(from: Int, to: Int, count: Int) = Unit
        override fun remove(index: Int, count: Int) = Unit
        override fun onClear() = Unit
    }

    @Test
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Config(sdk = [34], qualifiers = "zh-rCN-w400dp-h800dp-xhdpi")
    fun refusedLaunchStillDrawsItsOwnWorkflowHeader() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val view = ComposeView(controller.get())
        controller.get().setContentView(view)
        try {
            val step = WorkStepUi("launch", "提交应用启动", "", WorkStepState.NOT_EXECUTED,
                toolName = "launch_app", category = "gui", operationGlyph = "appOpen", awaitingDispatch = true)
            view.setContent { MiuixTheme { Column { WorkStepRow(step) } } }
            view.measure(View.MeasureSpec.makeMeasureSpec(704, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.AT_MOST))
            view.layout(0, 0, 704, view.measuredHeight)
            assertTrue(view.height >= 88)
            val image = android.graphics.Bitmap.createBitmap(view.width, view.height, android.graphics.Bitmap.Config.ARGB_8888)
            image.eraseColor(android.graphics.Color.WHITE)
            view.draw(android.graphics.Canvas(image))
            assertTrue((0 until image.height).any { y -> (0 until image.width).any { x ->
                image.getPixel(x, y) != android.graphics.Color.WHITE
            } })
            System.getenv("GITHUB_WORKSPACE")?.let { root ->
                val file = java.io.File(root, "workflow-checks/refused-launch.png")
                file.parentFile?.mkdirs()
                file.outputStream().use { assertTrue(image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)) }
            }
        } finally {
            view.disposeComposition()
            controller.pause().stop().destroy()
        }
    }

    @Test fun collapsedArchiveDoesNotAllocateStepAdmissionsOnEachRemount() {
        val tools = List(80) { MessageContentUi.Tool(WorkStepUi("s$it", "tool", "done", WorkStepState.OK)) }
        val reply = ChatTurnUi.Assistant("archived", content = tools)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val loader = ArchivedToolDetailLoader { error("collapsed cards must not load details") }
        fun measureHeader(archive: Boolean): Int {
            val scope = WorkflowVisualScope(baseline = true)
            val view = ComposeView(controller.get())
            controller.get().setContentView(view)
            try {
                view.setContent {
                    MiuixTheme {
                        CompositionLocalProvider(LocalWorkflowVisualScope provides scope,
                            LocalArchivedToolDetail provides loader.takeIf { archive }) {
                            AssistantTurn(reply, ChatScreenActions())
                        }
                    }
                }
                view.measure(View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(4000, View.MeasureSpec.AT_MOST))
                view.layout(0, 0, 720, view.measuredHeight)
                val admitted = scope.admittedWorkflowSteps(reply.listKey, tools)
                if (archive) assertNull("a closed archive must not build 80 entries", admitted)
                else assertEquals(tools.size, admitted)
                assertTrue(view.measuredHeight > 0)
                return view.measuredHeight
            } finally { view.disposeComposition() }
        }
        try {
            val full = measureHeader(false)
            repeat(2) { assertEquals(full, measureHeader(true)) }
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun coldEarlierBodyDoesNotInitializeHiddenStepsWhileWaitingForMarkdown() {
        val tools = List(13) { MessageContentUi.Tool(WorkStepUi("cold$it", "tool", "done", WorkStepState.OK)) }
        val reply = ChatTurnUi.Assistant("cold-body", content = tools + MessageContentUi.Text("body", "**cold**"))
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val trace = app.daiyu.android.diagnostics.ChatGeometryTrace
        fun mount(earlier: Boolean) {
            val scope = WorkflowVisualScope(baseline = true)
            val view = ComposeView(controller.get())
            controller.get().setContentView(view)
            val mounts = mutableListOf<Boolean>()
            var awaitingBody = false
            val listener = trace.observe { row ->
                if (row.optString("event") == "workflow_presentation_binding" && row.optString("phase") == "mount")
                    mounts.add(row.getBoolean("deferred_detail"))
                if (row.optString("event") == "reply_body_state" && !row.getBoolean("content_ready")) awaitingBody = true
            }
            // A fresh parser identity has no warm projection, even after the previous mount.
            val parser: (String) -> List<app.daiyu.android.MarkdownBlock> = MarkdownParser::parse
            val session = ReplySegments { null }
            try {
                view.setContent {
                    MiuixTheme {
                        CompositionLocalProvider(LocalWorkflowVisualScope provides scope,
                            LocalReplySegments provides session, LocalEarlierHistory provides earlier,
                            LocalMarkdownParser provides parser) { AssistantTurn(reply, ChatScreenActions()) }
                    }
                }
                view.measure(View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(4000, View.MeasureSpec.AT_MOST))
                view.layout(0, 0, 720, view.measuredHeight)
                assertTrue("cold body must still owe its projection", awaitingBody)
                assertEquals(listOf(earlier), mounts)
                val admitted = scope.admittedWorkflowSteps(reply.listKey, tools)
                if (earlier) assertNull(admitted) else assertEquals(tools.size, admitted)
                assertTrue(view.measuredHeight > 0)
            } finally { listener.close(); view.disposeComposition() }
        }
        try { mount(true); mount(false) } finally { controller.pause().stop().destroy() }
    }

    @Test fun deferredHistoryDetailStartsCompleteAndReopensWithoutReplay() {
        val scope = WorkflowVisualScope(baseline = true)
        val steps = List(80) { MessageContentUi.Tool(WorkStepUi("s$it", "tool", "done", WorkStepState.OK)) }
        val owner = scope.owner("archive", steps, running = false)
        val motions = scope.motions("archive", steps, running = false)
        assertTrue(owner.settled(steps))
        steps.forEachIndexed { i, item ->
            val key = item.workflowKey(i)
            assertFalse(motions.appear(key))
            assertTrue(motions.terminalSeen(key))
        }
        assertFalse(motions.connect(WorkflowEdge("tool:s0", "tool:s1")))
        assertSame(owner, scope.owner("archive", steps, running = false))
        assertSame(motions, scope.motions("archive", steps, running = false))
    }

    @Test fun earlierCompletedTurnSkipsOnlyDistantHeadersAndTextWhileKeepingRealOwners() {
        val counts = listOf(25, 29, 24)
        // Robolectric may measure a single long paragraph as one line. Separate
        // paragraphs guarantee that the last header is beyond the 96dp margin.
        val texts = counts.indices.map { group ->
            (1..7).joinToString("\n\n") { "Recent paragraph $group, line $it." }
        }
        val items = buildList<MessageContentUi> {
            counts.forEachIndexed { group, count ->
                repeat(count) { step ->
                    add(MessageContentUi.Tool(WorkStepUi("s$group-$step", "tool", "done", WorkStepState.OK)))
                }
                add(MessageContentUi.Text("body$group", texts[group]))
            }
        }
        val turn = ChatTurnUi.Assistant("recent", content = items)
        runBlocking { texts.forEach { projectMarkdown(listOf(it)) } }
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        var viewport: LayoutCoordinates? = null
        val session = ReplySegments { viewport }
        val trace = app.daiyu.android.diagnostics.ChatGeometryTrace
        val previous = ScrollTextTiming.active
        val sections = turn.workflowContent().presentationSections()
        fun mount(earlier: Boolean, offset: Int, width: Int = 520): Triple<Int, Int, Int> {
            val scope = WorkflowVisualScope(baseline = true)
            val view = ComposeView(controller.get())
            controller.get().setContentView(view)
            val timing = ScrollTextTiming()
            ScrollTextTiming.active = timing
            val owners = mutableSetOf<Long>()
            val headers = mutableSetOf<Long>()
            val listener = trace.observe { row ->
                when (row.optString("event")) {
                    "workflow_presentation_binding" -> if (row.optString("phase") == "mount") owners += row.getLong("row")
                    "earlier_workflow_header_mount" -> headers += row.getLong("row")
                    else -> Unit
                }
            }
            var height = 0
            try {
                view.setContent {
                    MiuixTheme {
                        CompositionLocalProvider(LocalWorkflowVisualScope provides scope,
                            LocalEarlierHistory provides earlier, LocalReplySegments provides session,
                            LocalScrollTextOrigin provides ScrollTextTiming.Origin(ScrollTextTiming.RowKind.EARLIER, 0L)) {
                            Layout(modifier = Modifier.onPlaced { viewport = it }, content = {
                                AssistantTurn(turn, ChatScreenActions())
                            }) { children, constraints ->
                                val row = children.single().measure(Constraints(maxWidth = constraints.maxWidth))
                                height = row.height
                                layout(constraints.maxWidth, constraints.maxHeight) {
                                    row.place(0, if (offset < 0) constraints.maxHeight - row.height else offset)
                                }
                            }
                        }
                    }
                }
                view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(200, View.MeasureSpec.EXACTLY))
                view.layout(0, 0, width, 200)
                assertEquals("real handoff owners must survive", counts.size, owners.size)
                sections.forEachIndexed { i, section ->
                    val admitted = scope.admittedWorkflowSteps(workflowSectionKey(turn.listKey, i), section.steps)
                    if (earlier) assertNull(admitted) else assertEquals(counts[i], admitted)
                }
                val inputs = timing.sample(0, Long.MAX_VALUE, countMeasureInputs = true).measureCounts
                return Triple(height, headers.size, checkNotNull(inputs)[ScrollTextTiming.InputChange.FIRST_LAYOUT.ordinal])
            } finally { listener.close(); view.disposeComposition(); viewport = null }
        }
        try {
            val full = mount(false, 0)
            val cold = mount(true, 0)
            assertEquals(full.first, cold.first)
            assertTrue("fixture must extend well beyond both viewport edges: $cold", cold.first > 600)
            assertEquals(3, cold.second)
            assertTrue("cold=$cold", cold.third >= 21)
            assertEquals(Triple(cold.first, 0, 0), mount(true, 4000))
            val top = mount(true, 0)
            assertEquals(cold.first, top.first)
            assertTrue("top=$top", top.second in 1..2 && top.third in 1 until cold.third)
            val bottom = mount(true, -1)
            assertEquals(cold.first, bottom.first)
            assertTrue("bottom=$bottom", bottom.third in 1 until cold.third)
            val resized = mount(true, 4000, 460)
            assertEquals(3, resized.second)
            assertTrue(resized.third >= 3)
            assertEquals(full, mount(false, 4000))
        } finally { ScrollTextTiming.active = previous; controller.pause().stop().destroy() }
    }

    @Test fun bundledArchiveRemountSkipsOffscreenWorkflowSectionsAtEitherEnd() {
        // The slow frame contained five turns in one lazy item, not one 392-step workflow.
        val counts = listOf(26, 67, 80, 47, 12, 1, 65, 24, 19, 51)
        var next = 0
        val turns = listOf(1, 3, 2, 3, 1).mapIndexed { ordinal, sections ->
            val items = buildList<MessageContentUi> {
                repeat(sections) {
                    val group = next++
                    repeat(counts[group]) { step ->
                        add(MessageContentUi.Tool(WorkStepUi("s$group-$step", "tool", "done", WorkStepState.OK)))
                    }
                    add(MessageContentUi.Text("body$group", "Paragraph $group. ".repeat(12)))
                }
            }
            ChatTurnUi.Assistant("turn$ordinal", content = items)
        }
        val index = ChatHistoryIndex(ConversationId("archive"), listOf(
            ChatHistoryIndex.Row(1L, "answer", "run", "assistant", 0, emptyList(), "bundle")))
        val history = IndexedChatHistory.prepare(index, 1, {}, load = {
            IndexedChatHistory.Content(turns, emptyList(), emptyMap(), emptyList(), 1000L)
        }, prepareMarkdown = { PreparedHistoryMarkdown(it.turns) {} }, detail = { _, _ -> error("unexpected detail") })
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        var viewport: LayoutCoordinates? = null
        val session = ReplySegments { viewport }
        fun mount(segments: ReplySegments?, bottom: Boolean, width: Int = 720): Pair<Int, List<Int>> {
            val view = ComposeView(controller.get())
            controller.get().setContentView(view)
            val mounted = mutableListOf<Int>()
            val observer = app.daiyu.android.diagnostics.ChatGeometryTrace.observe { row ->
                if (row.optString("event") == "workflow_presentation_binding" && row.optString("phase") == "mount")
                    mounted += row.getInt("steps")
            }
            var height = 0
            try {
                view.setContent {
                    MiuixTheme {
                        Layout(modifier = Modifier.onPlaced { viewport = it }, content = {
                            IndexedHistoryRow(history, 0, ChatScreenActions(), null, {}, null, null, null,
                                null, {}, segments) { }
                        }) { children, constraints ->
                            val row = children.single().measure(Constraints(maxWidth = constraints.maxWidth))
                            height = row.height
                            layout(constraints.maxWidth, constraints.maxHeight) {
                                row.place(0, if (bottom) constraints.maxHeight - row.height else 0)
                            }
                        }
                    }
                }
                view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY))
                view.layout(0, 0, width, 320)
                return height to mounted.toList()
            } finally { observer.close(); view.disposeComposition(); viewport = null }
        }
        try {
            val cold = mount(session, false)
            assertEquals(counts.sorted(), cold.second.sorted())
            for (bottom in listOf(true, false)) {
                val warm = mount(session, bottom)
                assertEquals(cold.first, warm.first)
                assertTrue("expected only nearby workflows: $warm", warm.second.size in 1..5)
                assertTrue((if (bottom) counts.last() else counts.first()) in warm.second)
                assertFalse((if (bottom) counts.first() else counts.last()) in warm.second)
            }
            assertEquals(counts.sorted(), mount(session, false, 600).second.sorted())
            val accessible = mount(null, false)
            assertEquals(cold.first, accessible.first)
            assertEquals(counts.sorted(), accessible.second.sorted())
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun interactedArchiveSectionRestoresOffscreenWithoutChangingCollapsedSize() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        var viewport: LayoutCoordinates? = null
        val session = ReplySegments { viewport }
        val reply = ChatTurnUi.Assistant("test")
        val key = ReplySegment.Section(ReplySegment.Prose(reply), 0, true, false)
        var saved: Map<String, List<Any?>>? = null
        fun mount(touch: Boolean, expanded: Boolean, visible: Boolean): Pair<Int, Boolean> {
            val registry = androidx.compose.runtime.saveable.SaveableStateRegistry(saved) { true }
            val view = ComposeView(controller.get())
            controller.get().setContentView(view)
            var height = 0
            var built = false
            try {
                view.setContent {
                    CompositionLocalProvider(LocalReplySegments provides session,
                        androidx.compose.runtime.saveable.LocalSaveableStateRegistry provides registry) {
                        Layout(modifier = Modifier.onPlaced { viewport = it }, content = {
                            ArchiveSectionSlot(key, force = false) { modifier ->
                                val interaction = checkNotNull(LocalSectionInteraction.current)
                                val disclosure = androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
                                SideEffect {
                                    built = true
                                    if (touch) { interaction.value = true; disclosure.value = true }
                                    if (expanded) assertTrue("lost descendant disclosure key", disclosure.value)
                                }
                                Layout(modifier = modifier, content = {}) { _, _ -> layout(320, if (expanded) 800 else 80) {} }
                            }
                        }) { children, constraints ->
                            val row = children.single().measure(Constraints(maxWidth = 320))
                            height = row.height
                            layout(constraints.maxWidth, constraints.maxHeight) { row.place(0, if (visible) 0 else 3000) }
                        }
                    }
                }
                view.measure(View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY))
                view.layout(0, 0, 320, 320)
                saved = registry.performSave()
                return height to built
            } finally { view.disposeComposition(); viewport = null }
        }
        try {
            assertEquals(80 to true, mount(touch = true, expanded = false, visible = true))
            assertEquals(800 to true, mount(touch = false, expanded = true, visible = false))
            saved = null
            assertEquals(80 to false, mount(touch = false, expanded = false, visible = false))
            // An interaction first made on the warm path must also restore its own subtree.
            assertEquals(80 to true, mount(touch = true, expanded = false, visible = true))
            assertEquals(800 to true, mount(touch = false, expanded = true, visible = false))
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun indexedTableRemountMeasuresFewerCellsWithoutChangingHeight() {
        val text = "a | b\n--- | ---\n" + (1..40).joinToString("\n") {
            if (it % 5 == 0) "**row $it** | `value $it`" else "row $it | value $it"
        }
        val body = MessageContentUi.Text("body", text)
        val reply = ChatTurnUi.Assistant("answer", finalText = text, finalContent = listOf(body), content = listOf(body))
        val index = ChatHistoryIndex(ConversationId("archive"), listOf(
            ChatHistoryIndex.Row(1L, "answer", "run", "assistant", 0, emptyList(), "archive-row")))
        val history = IndexedChatHistory.prepare(index, 1, {}, load = {
            IndexedChatHistory.Content(listOf(reply), emptyList(), emptyMap(), emptyList(), 1000L)
        }, prepareMarkdown = { PreparedHistoryMarkdown(it.turns) {} }, detail = { _, _ -> error("unexpected detail") })
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        var viewport: LayoutCoordinates? = null
        val session = ReplySegments { viewport }
        val previous = ScrollTextTiming.active
        val directMounts = mutableListOf<Boolean>()
        val listener = app.daiyu.android.diagnostics.ChatGeometryTrace.observe { row ->
            if (row.optString("event") == "history_table_mount") directMounts += row.getBoolean("direct")
        }
        fun measureRow(segments: ReplySegments?, bottom: Boolean): Pair<Int, Int> {
            val view = ComposeView(controller.get())
            controller.get().setContentView(view)
            var height = 0
            val timing = ScrollTextTiming()
            ScrollTextTiming.active = timing
            try {
                view.setContent {
                    MiuixTheme {
                        Layout(modifier = Modifier.onPlaced { viewport = it }, content = {
                            IndexedHistoryRow(history, 0, ChatScreenActions(), null, {}, null, null, null,
                                null, {}, segments) { }
                        }) { children, constraints ->
                            val row = children.single().measure(Constraints(maxWidth = constraints.maxWidth))
                            height = row.height
                            layout(constraints.maxWidth, constraints.maxHeight) {
                                row.place(0, if (bottom) constraints.maxHeight - row.height else 0)
                            }
                        }
                    }
                }
                view.measure(View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY))
                view.layout(0, 0, 720, 320)
                val group = timing.sample(0, Long.MAX_VALUE, countMeasureInputs = true).firstGroup
                assertEquals(ScrollTextTiming.RowKind.INDEXED, group?.kind)
                return height to checkNotNull(group).inkFirst
            } finally { view.disposeComposition(); viewport = null }
        }
        try {
            val cold = measureRow(session, false)
            assertEquals(listOf(true), directMounts)
            assertTrue("expected a tall table: $cold", cold.first > 640 && cold.second >= 80)
            for (bottom in listOf(true, false)) {
                val warm = measureRow(session, bottom)
                assertEquals(cold.first, warm.first)
                assertTrue("cold=$cold warm=$warm", warm.second in 1 until cold.second)
            }
            // The screen reader fallback must still measure the whole subtree.
            assertEquals(cold, measureRow(null, false))
            assertEquals(listOf(true, false, false), directMounts)
        } finally { listener.close(); ScrollTextTiming.active = previous; controller.pause().stop().destroy() }
    }

    @Test fun warmSegmentMountUsesTheActualViewportOnPlacementOnlyJumps() = verifyPlacementJumps(null)

    @Test fun coldProseComposesWithBodyThenDefersDistantParagraphsOnRemount() =
        verifyPlacementJumps(List(64) { Any() })

    @Test fun coldArchiveSectionsAndBodiesMountTogetherAndStillDeferAtEitherEnd() {
        verifyPlacementJumps(List(64) { Any() }) { i, key -> ReplySegment.Section(key, i, i == 0, i == 63) }
        verifyPlacementJumps(List(64) { Any() }) { _, key -> ReplySegment.RestoredBody(key) }
    }

    private fun verifyPlacementJumps(blocks: List<Any>?,
        wrap: (Int, ReplySegment.Prose) -> ReplySegment = { _, key -> key }) {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        var viewport: LayoutCoordinates? = null
        val segments = ReplySegments { viewport }
        val built = mutableSetOf<Int>()
        val placed = mutableSetOf<Int>()
        var offset = 0
        var coldMount = true
        fun mount(): ComposeView {
            val view = ComposeView(controller.get())
            controller.get().setContentView(view)
            view.setContent {
                CompositionLocalProvider(LocalReplySegments provides segments) {
                    Layout(modifier = Modifier.onPlaced { viewport = it }, content = {
                        Column {
                            repeat(64) { i ->
                                val segment = if (blocks == null) ReplySegment.Tool("step$i", "ok", false)
                                    else wrap(i, ReplySegment.Prose(blocks[i]))
                                ReplySegmentSlot(segment) {
                                    SideEffect { built.add(i) }
                                    Layout(content = {}) { _, _ -> layout(320, 200) { placed.add(i) } }
                                }
                            }
                        }
                    }) { children, constraints ->
                        // All cold leaves and groups have composed with the parent before measure.
                        if (coldMount) {
                            assertEquals(64, built.size)
                        }
                        val column = children.single().measure(Constraints(maxWidth = 320))
                        check(column.height == 64 * 200)
                        layout(constraints.maxWidth, constraints.maxHeight) { column.place(0, -offset) }
                    }
                }
            }
            return view
        }
        fun ComposeView.show(height: Int) {
            measure(View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            layout(0, 0, 320, height)
        }
        try {
            val cold = mount()
            cold.show(600)
            assertEquals(64, built.size)
            if (blocks != null && wrap(0, ReplySegment.Prose(blocks[0])) is ReplySegment.Section) {
                assertTrue("visible top missing: $placed", placed.containsAll(listOf(0, 1, 2)))
                assertTrue("cold placement traversed the archive: $placed", placed.size < 10)
                offset = 12_200
                cold.show(601)
                assertTrue("cold jump did not reach end: $placed", placed.containsAll(listOf(61, 62, 63)))
                assertFalse(30 in placed)
                offset = 0
            } else assertEquals(64, placed.size)
            cold.disposeComposition()
            coldMount = false
            built.clear()
            offset = 12_200
            val warm = mount()
            warm.show(600)
            assertTrue(built.containsAll(listOf(61, 62, 63)))
            assertTrue("offscreen bodies were rebuilt: $built", built.size < 10)
            offset = 0
            warm.show(601)
            assertTrue("jump must place the top in this pass: $built", built.containsAll(listOf(0, 1, 2, 3)))
            assertFalse(30 in built)
            warm.disposeComposition()
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun shortBandHolesPreserveOnlyMountedNeighbours() = runBlocking {
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(coroutineContext + clock)
        val runner = launch(clock, start = CoroutineStart.UNDISPATCHED) { recomposer.runRecomposeAndApplyChanges() }
        val composition = Composition(NoNodes(), recomposer)
        val mounted = mutableMapOf<Int, Any>()
        val starts = IntArray(4)
        val ends = IntArray(4)
        fun row(i: Int): NativeSlot = {
            val owner = remember { Any() }
            DisposableEffect(Unit) {
                check(mounted.put(i, owner) == null)
                starts[i]++
                onDispose { check(mounted.remove(i) === owner); ends[i]++ }
            }
        }
        val rows = List(4) { row(it) }
        fun band(bits: Int, size: Int = 4) = rowBand(4, Array<NativeSlot?>(size) { i ->
            rows[i].takeIf { bits and (1 shl i) != 0 }
        })
        val content = mutableStateOf(band(13))
        var time = 0L
        suspend fun show(bits: Int, size: Int = 4) {
            content.value = band(bits, size)
            repeat(4) {
                Snapshot.sendApplyNotifications()
                repeat(12) { yield() }
                time += 16_000_000L
                if (clock.hasAwaiters) clock.sendFrame(time)
                repeat(12) { yield() }
            }
            assertEquals((0 until size).filter { bits and (1 shl it) != 0 }.toSet(), mounted.keys)
        }
        try {
            composition.setContent { content.value.invoke() }
            show(13)
            val initial = mounted.toMap()
            show(6)
            assertSame(initial[2], mounted[2])
            show(15)
            assertSame(initial[2], mounted[2])
            assertNotSame(initial[0], mounted[0])
            assertNotSame(initial[3], mounted[3])
            show(1, 1)
            assertArrayEquals(intArrayOf(2, 1, 1, 2), starts)
        } finally { composition.dispose(); recomposer.close(); runner.cancelAndJoin() }
        assertTrue(mounted.isEmpty())
        assertArrayEquals(starts, ends)
    }

    @Test fun settlementDuringFlingKeepsOnlyTheExistingReplyPinUntilIdle() = runBlocking {
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(coroutineContext + clock)
        val runner = launch(clock, start = CoroutineStart.UNDISPATCHED) { recomposer.runRecomposeAndApplyChanges() }
        val composition = Composition(NoNodes(), recomposer)
        val live = mutableStateOf(true)
        val scrolling = mutableStateOf(true)
        val owner = mutableStateOf("answer")
        val epoch = mutableStateOf(1L)
        var current: LongHistoryPin? = null
        var time = 1_000_000_000L
        suspend fun applyFrames() {
            repeat(4) {
                Snapshot.sendApplyNotifications()
                repeat(12) { yield() }
                time += 16_000_000L
                if (clock.hasAwaiters) clock.sendFrame(time)
                repeat(12) { yield() }
            }
        }
        try {
            composition.setContent {
                val pin = rememberReplyScrollPin(owner.value, epoch.value, live.value) { scrolling.value }
                SideEffect { current = pin }
            }
            applyFrames()
            val original = checkNotNull(current)
            live.value = false
            applyFrames()
            assertSame(original, current)
            scrolling.value = false
            applyFrames()
            assertNull(current)
            scrolling.value = true
            applyFrames()
            assertNull("Ordinary history scrolling must not rearm retention", current)
            live.value = true
            applyFrames()
            assertNotNull(current)
            assertNotSame(original, current)
            owner.value = "replacement"
            live.value = false
            applyFrames()
            assertNull(current)
            live.value = true
            applyFrames()
            assertNotNull(current)
            epoch.value++
            live.value = false
            applyFrames()
            assertNull(current)
        } finally { composition.dispose(); recomposer.close(); runner.cancelAndJoin() }
    }

    @Test fun terminalRowRemountUsesTheInkAlreadySpentOutsideTheViewport() = runBlocking {
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(coroutineContext + clock)
        val runner = launch(clock, start = CoroutineStart.UNDISPATCHED) { recomposer.runRecomposeAndApplyChanges() }
        val composition = Composition(NoNodes(), recomposer)
        val prefix = "已经绘制"
        val full = prefix + "终态正文😀".repeat(80)
        val turn = ChatTurnUi.Assistant("answer", status = RunStatus.COMPLETED, finalText = full)
        val control = ReplyPresentationControl(turn.listKey, true)
        control.updateFeedback(turn.copy(status = RunStatus.RUNNING))
        val playback = ReplyPlayback(control, false)
        val scope = WorkflowVisualScope(false)
        val lane = control.lane("body:${turn.listKey}", MarkdownParserIdentity(defaultMarkdownParser), 0L) { emptyList() }
        val firstSource = MarkdownTypingSource("final", prefix)
        lane.motion.receive(listOf(firstSource), 1_000_000_000L)
        val first = lane.motion.update(listOf(MarkdownTypingPart(firstSource, prefix.length)), 0, true, false)!!
        lane.motion.advance(first, 1_000_000_000L, first.total, streamSnapshot = true)
        val ink = MarkdownInk(prefix.length, firstSource)
        ink.reportDraw(0, prefix.length, MarkdownTextBoundaries(prefix))
        lane.inks["final"] = ink
        val detached = mutableStateOf(true)
        val projection = projectMarkdown(listOf(full))
        var reveal: MarkdownReveal? = null
        var pulses = 0
        var time = 1_100_000_000L
        suspend fun frame() {
            Snapshot.sendApplyNotifications()
            repeat(12) { yield() }
            time += 16_000_000L
            if (clock.hasAwaiters) clock.sendFrame(time)
            repeat(12) { yield() }
        }
        try {
            composition.setContent {
                CompositionLocalProvider(LocalReplyPlayback provides playback, LocalMarkdownReceiptClock provides { time }) {
                    if (detached.value) {
                        DetachedReplyBody(turn, null, scope, playback, 0L, false, { detached.value }) { pulses++ }
                    } else {
                        reveal = rememberMarkdownReveal(listOf(MarkdownTypingSource("final", full)), projection,
                            streaming = false, terminal = true, paceTerminal = true, streamSnapshot = true,
                            initialBaseline = emptyList(), presentationLane = "body:${turn.listKey}",
                            onVisibleAdvance = { error("Admission must not generate a second haptic stream") })
                    }
                }
            }
            repeat(500) { frame() }
            val length = projection.displayTextAt(0).length
            assertEquals(length.toDouble(), ink.position, 0.0)
            assertTrue("The retained cursor must actually emit detached feedback", pulses > 2)
            assertFalse(control.pending(turn))
            val completedPulses = pulses
            detached.value = false
            repeat(4) { frame() }
            assertSame(ink, reveal!!.inkFor("final", false))
            assertEquals("Remount must not type an already spent admission prefix", length, reveal!!.limit("final"))
            repeat(30) { frame() }
            assertEquals(completedPulses, pulses)
            assertEquals(length, reveal!!.limit("final"))
            assertFalse(control.permitsTerminalFeedback(turn))
        } finally { composition.dispose(); recomposer.close(); runner.cancelAndJoin() }
    }

    @Test fun runningDetachedBodyKeepsTheUnpaintedRetainedCursorAcrossReceiptUpdates() = runBlocking {
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(coroutineContext + clock)
        val runner = launch(clock, start = CoroutineStart.UNDISPATCHED) { recomposer.runRecomposeAndApplyChanges() }
        val composition = Composition(NoNodes(), recomposer)
        val first = "离屏正文😀".repeat(80)
        val source = MarkdownTypingSource("final", first)
        val turn = mutableStateOf(ChatTurnUi.Assistant("detached-live", status = RunStatus.RUNNING,
            finalText = first, isStreaming = true))
        val control = ReplyPresentationControl(turn.value.listKey, true)
        val playback = ReplyPlayback(control, false)
        val scope = WorkflowVisualScope(false)
        val lane = control.lane("body:${turn.value.listKey}", MarkdownParserIdentity(defaultMarkdownParser), 0L) { emptyList() }
        val ink = MarkdownInk(0, source)
        lane.inks[source.id] = ink
        projectMarkdown(listOf(first), streamingMarkdownParser)
        val detached = mutableStateOf(true)
        var pulses = 0
        var time = 1_000_000_000L
        suspend fun frame() {
            Snapshot.sendApplyNotifications()
            repeat(12) { yield() }
            time += 16_000_000L
            if (clock.hasAwaiters) clock.sendFrame(time)
            repeat(12) { yield() }
        }
        try {
            composition.setContent {
                if (detached.value) DetachedReplyBody(turn.value, null, scope, playback, 0L, false,
                    { detached.value }) { pulses++ }
            }
            repeat(12) { frame() }
            assertSame(ink, lane.inks[source.id])
            assertTrue("An off-screen live source must progress even before its first native draw", pulses >= 3)
            assertTrue(ink.position in 1.0..(first.length - 1).toDouble())
            assertFalse(ink.hasPaintedGlyph)
            val before = ink.position
            val count = pulses
            val full = first + "后续正文".repeat(60)
            projectMarkdown(listOf(full), streamingMarkdownParser)
            turn.value = turn.value.copy(finalText = full)
            repeat(12) { frame() }
            assertSame(ink, lane.inks[source.id])
            assertTrue(ink.position > before)
            assertTrue(pulses >= count + 3)
            control.pause(true)
            repeat(2) { frame() }
            val paused = ink.position
            repeat(12) { frame() }
            assertEquals(paused, ink.position, 0.0)
            control.pause(false)
            repeat(12) { frame() }
            assertTrue(ink.position > paused)
            detached.value = false
            repeat(2) { frame() }
            assertFalse(ink.detached)
            val returned = ink.position
            val returnedPulses = pulses
            repeat(12) { frame() }
            assertEquals(returned, ink.position, 0.0)
            assertEquals(returnedPulses, pulses)
        } finally { composition.dispose(); recomposer.close(); runner.cancelAndJoin() }
    }

    @Test fun frontierInstallationWaitsForItsExactTargetAndEveryPaintOwner() {
        val publication = MarkdownPaintPublication().apply { active = true }
        val target = MarkdownTypingTarget(listOf(MarkdownTypingPart(MarkdownTypingSource("answer", "abcd"), 4)),
            0, streaming = true, terminal = false)
        val old = MarkdownTypingTarget(target.parts, 0, streaming = true, terminal = false)
        val first = Any()
        val second = Any()
        publication.start(target)
        publication.reserve(target, 0, 1)
        assertFalse("Publishing a frontier must close admission before leaf installation", publication.readySignal.value)
        publication.setPending(first, false)
        publication.applied(old, "answer", 1)
        publication.applied(target, "answer", 0)
        assertFalse("An old draw or mismatched frontier cannot acknowledge new installation", publication.ready)
        publication.setPending(first, true)
        publication.setPending(second, true)
        publication.start(target)
        assertFalse("Restarting the same target must preserve installation debt", publication.ready)
        publication.applied(target, "answer", 1)
        assertFalse("Installation does not replace real paint admission", publication.ready)
        publication.setPending(first, false)
        assertFalse(publication.ready)
        publication.setPending(second, false)
        assertTrue(publication.readySignal.value)
        publication.reserve(target, 1, 2)
        publication.applied(target, "answer", 1)
        assertFalse("A late acknowledgement cannot release the next frontier", publication.ready)
        publication.start(old)
        assertTrue("A replacement producer cancels only the obsolete installation", publication.ready)
        publication.reserve(target, 1, 2)
        assertTrue("A replaced target cannot reserve the current producer", publication.ready)
    }

    @Test fun directPaintWakeupRechecksDebtAndResumesWithoutAForwardingCollector() = runBlocking {
        val publication = MarkdownPaintPublication().apply { active = true }
        val target = MarkdownTypingTarget(listOf(MarkdownTypingPart(MarkdownTypingSource("answer", "ab"), 2)),
            0, streaming = true, terminal = false)
        val owner = Any()
        publication.start(target)
        publication.reserve(target, 0, 1)
        publication.setPending(owner, true)
        var resumed = 0
        val waiter = launch(kotlinx.coroutines.Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            while (!publication.ready) publication.awaitWakeup()
            resumed++
        }
        try {
            assertEquals("A stale ready token is not an installation or paint acknowledgement", 0, resumed)
            publication.applied(target, "answer", 1)
            assertEquals("Installing a body does not clear its real paint debt", 0, resumed)
            publication.setPending(owner, false)
            assertEquals("The final draw reaches the waiting producer without a flow-forwarding turn", 1, resumed)
            assertTrue(publication.readySignal.value)
        } finally { waiter.cancelAndJoin() }
    }

    @Test fun unchangedPaintReceiptDoesNotWakeTheProducerDuringScroll() = runBlocking {
        val publication = MarkdownPaintPublication()
        val owner = Any()
        var resumed = false
        val waiter = launch(kotlinx.coroutines.Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            publication.awaitWakeup()
            resumed = true
        }
        try {
            repeat(120) { publication.setPending(owner, false) }
            assertFalse("Repositioning an already painted leaf must not wake the producer", resumed)
            publication.setPending(owner, true)
            publication.setPending(owner, false)
            assertTrue("The actual draw must wake the producer immediately", resumed)
        } finally { waiter.cancelAndJoin() }
    }

    @Test fun cancelledPaintWaiterDoesNotCloseTheNextProducerWakeup() = runBlocking {
        val publication = MarkdownPaintPublication()
        val owner = Any()
        publication.setPending(owner, true)
        var resumed = 0
        val old = launch(kotlinx.coroutines.Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            while (!publication.ready) publication.awaitWakeup()
            resumed++
        }
        old.cancelAndJoin()
        val current = launch(kotlinx.coroutines.Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            while (!publication.ready) publication.awaitWakeup()
            resumed++
        }
        try {
            publication.wake()
            assertEquals("A control notification cannot pay the remaining paint debt", 0, resumed)
            publication.setPending(owner, false)
            assertEquals("Only the live producer receives the final release", 1, resumed)
        } finally { current.cancelAndJoin() }
    }

    @Test fun frontierPublicationDoesNotRequestAnExtraFrameBeforeLeafInstallation() = runBlocking {
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(coroutineContext + clock)
        val runner = launch(clock, start = CoroutineStart.UNDISPATCHED) { recomposer.runRecomposeAndApplyChanges() }
        val composition = Composition(NoNodes(), recomposer)
        val sources = mutableStateOf(emptyList<MarkdownTypingSource>())
        val parsed = mutableStateOf(projectMarkdown(emptyList()))
        val first = Any()
        val second = Any()
        var reveal: MarkdownReveal? = null
        var advances = 0
        var time = 1_000_000_000L
        suspend fun frame() {
            Snapshot.sendApplyNotifications()
            repeat(12) { yield() }
            time += 16_000_000L
            if (clock.hasAwaiters) clock.sendFrame(time)
            repeat(12) { yield() }
        }
        try {
            composition.setContent {
                CompositionLocalProvider(LocalMarkdownReceiptClock provides { time }) {
                    reveal = rememberMarkdownReveal(sources.value, parsed.value, streaming = true, terminal = false,
                        awaitPaintAdmission = true, onVisibleAdvance = { advances++ })
                }
            }
            repeat(4) { frame() }
            reveal!!.publication.active = true
            sources.value = listOf(MarkdownTypingSource("answer", "abcdefgh"))
            parsed.value = projectMarkdown(listOf("abcdefgh"))
            repeat(4) { frame() }
            assertEquals(1, advances)
            assertEquals(1, reveal!!.limit("answer"))
            assertFalse("A published frontier must wait without requesting a no-op frame", clock.hasAwaiters)
            reveal!!.publication.setPending(first, true)
            reveal!!.publication.setPending(second, true)
            reveal!!.applied("answer", 1)
            reveal!!.publication.setPending(first, false)
            repeat(12) { yield() }
            assertFalse(clock.hasAwaiters)
            reveal!!.publication.setPending(second, false)
            repeat(12) { yield() }
            assertTrue("The final real draw immediately registers the next ordinary tick", clock.hasAwaiters)
            frame()
            assertEquals(2, advances)
            assertEquals(2, reveal!!.limit("answer"))
            reveal!!.applied("answer", 1)
            repeat(12) { yield() }
            assertFalse("An acknowledgement for the old frontier cannot unlock typing", clock.hasAwaiters)
        } finally { composition.dispose(); recomposer.close(); runner.cancelAndJoin() }
    }

    @Test fun paintReadySignalTracksEveryOwnerAndReleasesWithoutSnapshotApply() = runBlocking {
        val publication = MarkdownPaintPublication()
        val first = Any()
        val second = Any()
        val unknown = Any()
        assertTrue(publication.readySignal.value)
        publication.setPending(first, true)
        publication.setPending(first, true)
        publication.setPending(second, true)
        assertFalse(publication.readySignal.value)
        var released = 0
        val waiter = launch(start = CoroutineStart.UNDISPATCHED) {
            publication.readySignal.first { it }
            released++
        }
        try {
            publication.setPending(unknown, false)
            publication.setPending(first, false)
            publication.setPending(first, false)
            repeat(12) { yield() }
            assertFalse(publication.readySignal.value)
            assertEquals("One remaining paint owner must keep admission closed", 0, released)
            publication.setPending(second, false)
            assertTrue("The final real draw must update readiness in the same call", publication.readySignal.value)
            repeat(12) { yield() }
            assertEquals("Draw release cannot require a snapshot apply or another frame", 1, released)
            publication.setPending(second, false)
            assertTrue(publication.readySignal.value)
            publication.setPending(second, true)
            assertFalse(publication.readySignal.value)
            publication.setPending(second, false)
            assertTrue(publication.readySignal.value)
        } finally { waiter.cancelAndJoin() }
    }

    @Test fun realPaintReleaseRequestsTheNextFrameWithoutSnapshotApply() = runBlocking {
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(coroutineContext + clock)
        val runner = launch(clock, start = CoroutineStart.UNDISPATCHED) { recomposer.runRecomposeAndApplyChanges() }
        val composition = Composition(NoNodes(), recomposer)
        val sources = mutableStateOf(emptyList<MarkdownTypingSource>())
        val parsed = mutableStateOf(projectMarkdown(emptyList()))
        val owner = Any()
        var reveal: MarkdownReveal? = null
        var advances = 0
        var time = 1_000_000_000L
        suspend fun frame() {
            Snapshot.sendApplyNotifications()
            repeat(12) { yield() }
            time += 16_000_000L
            if (clock.hasAwaiters) clock.sendFrame(time)
            repeat(12) { yield() }
        }
        try {
            composition.setContent {
                CompositionLocalProvider(LocalMarkdownReceiptClock provides { time }) {
                    reveal = rememberMarkdownReveal(sources.value, parsed.value, streaming = true, terminal = false,
                        awaitPaintAdmission = true, onVisibleAdvance = { advances++ })
                }
            }
            repeat(4) { frame() }
            reveal!!.publication.setPending(owner, true)
            sources.value = listOf(MarkdownTypingSource("answer", "abcdefgh"))
            parsed.value = projectMarkdown(listOf("abcdefgh"))
            repeat(4) { frame() }
            assertFalse("Paint debt must suspend frame polling", clock.hasAwaiters)
            assertEquals(0, advances)
            reveal!!.publication.setPending(owner, false)
            // No snapshot apply or frame is sent between real draw release and this assertion.
            repeat(12) { yield() }
            assertTrue("Real draw release must register the next frame immediately", clock.hasAwaiters)
            assertEquals("A ready signal cannot itself reveal text", 0, advances)
            time += 16_000_000L
            clock.sendFrame(time)
            repeat(12) { yield() }
            assertEquals(1, advances)
            assertEquals(1, reveal!!.limit("answer"))
        } finally { composition.dispose(); recomposer.close(); runner.cancelAndJoin() }
    }

    @Test fun paintOnlyDebtPreservesActiveReceiptFraction() = runBlocking {
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(coroutineContext + clock)
        val runner = launch(clock, start = CoroutineStart.UNDISPATCHED) { recomposer.runRecomposeAndApplyChanges() }
        val composition = Composition(NoNodes(), recomposer)
        val sources = mutableStateOf(emptyList<MarkdownTypingSource>())
        val parsed = mutableStateOf(projectMarkdown(emptyList()))
        val owner = Any()
        var receiptTime = 1_000_000_000L
        var reveal: MarkdownReveal? = null
        var callbacks = 0
        suspend fun frame(time: Long) {
            Snapshot.sendApplyNotifications()
            repeat(12) { yield() }
            if (clock.hasAwaiters) clock.sendFrame(time)
            repeat(12) { yield() }
        }
        try {
            composition.setContent {
                CompositionLocalProvider(LocalMarkdownReceiptClock provides { receiptTime }) {
                    reveal = rememberMarkdownReveal(sources.value, parsed.value, streaming = true, terminal = false,
                        onVisibleAdvance = { callbacks++ }, awaitPaintAdmission = true)
                }
            }
            frame(1_000_000_000L)
            reveal!!.publication.setPending(owner, true)
            sources.value = listOf(MarkdownTypingSource("answer", "xx"))
            parsed.value = projectMarkdown(listOf("xx"))
            frame(1_016_000_000L)
            receiptTime = 1_200_000_000L
            sources.value = listOf(MarkdownTypingSource("answer", "xxxx"))
            parsed.value = projectMarkdown(listOf("xxxx"))
            frame(1_216_000_000L)
            frame(61_216_000_000L)
            assertEquals(0, reveal!!.limit("answer"))
            assertEquals(0, callbacks)
            reveal!!.publication.setPending(owner, false)
            frame(61_217_000_000L)
            assertEquals(1, reveal!!.limit("answer"))
            assertEquals(1, callbacks)
            frame(61_267_000_000L)
            assertEquals(2, reveal!!.limit("answer"))
            assertEquals(2, callbacks)
            frame(61_317_000_000L)
            assertEquals(2, reveal!!.limit("answer"))
            frame(61_367_000_000L)
            assertEquals(3, reveal!!.limit("answer"))
            assertEquals(3, callbacks)
        } finally { composition.dispose(); recomposer.close(); runner.cancelAndJoin() }
    }

    @Test fun paintDebtSuspendsFrameRequestsAndWakesForReleaseDisableAndAppend() = runBlocking {
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(coroutineContext + clock)
        val runner = launch(clock, start = CoroutineStart.UNDISPATCHED) { recomposer.runRecomposeAndApplyChanges() }
        val composition = Composition(NoNodes(), recomposer)
        val sources = mutableStateOf(emptyList<MarkdownTypingSource>())
        val parsed = mutableStateOf(projectMarkdown(emptyList()))
        val enabled = mutableStateOf(true)
        val admission = mutableStateOf(true)
        val mounted = mutableStateOf(true)
        val owner = Any()
        var reveal: MarkdownReveal? = null
        var time = 1_000_000_000L
        var callbacks = 0
        suspend fun flush() {
            Snapshot.sendApplyNotifications()
            repeat(12) { yield() }
        }
        suspend fun frame() {
            flush()
            time += 16_000_000L
            if (clock.hasAwaiters) clock.sendFrame(time)
            repeat(12) { yield() }
        }
        try {
            composition.setContent {
                if (mounted.value) CompositionLocalProvider(LocalMarkdownReceiptClock provides { time }) {
                    reveal = rememberMarkdownReveal(sources.value, parsed.value, streaming = true, terminal = false,
                        enabled = enabled.value, awaitPaintAdmission = admission.value, onVisibleAdvance = { callbacks++ })
                }
            }
            repeat(4) { frame() }
            reveal!!.publication.setPending(owner, true)
            sources.value = listOf(MarkdownTypingSource("answer", "abcdefgh"))
            parsed.value = projectMarkdown(listOf("abcdefgh"))
            repeat(4) { frame() }
            assertEquals(0, reveal!!.limit("answer"))
            assertEquals(0, callbacks)
            assertFalse("Paint-only debt must suspend instead of requesting more animation frames", clock.hasAwaiters)
            sources.value = listOf(MarkdownTypingSource("answer", "abcdefghijkl"))
            parsed.value = projectMarkdown(listOf("abcdefghijkl"))
            repeat(4) { frame() }
            assertEquals(0, reveal!!.limit("answer"))
            assertFalse("A replacement producer must preserve paint debt without spinning", clock.hasAwaiters)
            reveal!!.publication.setPending(owner, false)
            repeat(4) { frame() }
            val prefix = reveal!!.limit("answer")
            assertTrue("Releasing real paint debt must wake typing", prefix in 1 until 12)
            reveal!!.publication.setPending(owner, true)
            repeat(4) { frame() }
            val frozen = reveal!!.limit("answer")
            assertFalse(clock.hasAwaiters)
            enabled.value = false
            repeat(4) { frame() }
            reveal!!.publication.setPending(owner, false)
            repeat(4) { frame() }
            assertEquals("Releasing debt while disabled cannot advance", frozen, reveal!!.limit("answer"))
            reveal!!.publication.setPending(owner, true)
            enabled.value = true
            repeat(4) { frame() }
            assertFalse(clock.hasAwaiters)
            admission.value = false
            var previous = frozen
            repeat(160) {
                frame()
                val shown = reveal!!.limit("answer")
                assertTrue("Disabling admission must still advance by at most one character", shown in previous..minOf(previous + 1, 12))
                previous = shown
            }
            assertEquals(12, previous)
            admission.value = true
            sources.value = listOf(MarkdownTypingSource("answer", "abcdefghijklmnop"))
            parsed.value = projectMarkdown(listOf("abcdefghijklmnop"))
            repeat(4) { frame() }
            assertFalse(clock.hasAwaiters)
            val disposed = callbacks
            mounted.value = false
            repeat(4) { frame() }
            reveal!!.publication.setPending(owner, false)
            repeat(4) { frame() }
            assertEquals("Disposal must cancel the suspended producer", disposed, callbacks)
            assertFalse(clock.hasAwaiters)
        } finally { composition.dispose(); recomposer.close(); runner.cancelAndJoin() }
    }

    @Test fun protectedBodyDoesNotConsumeItsFirstChunkBeforeContainerPlacement() = runBlocking {
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(coroutineContext + clock)
        val runner = launch(clock, start = CoroutineStart.UNDISPATCHED) { recomposer.runRecomposeAndApplyChanges() }
        val composition = Composition(NoNodes(), recomposer)
        val clearance = StreamingTextClearance()
        val first = "一二三四五六七八九十一二三四五六七八九十一二三"
        val sources = mutableStateOf(emptyList<MarkdownTypingSource>())
        val parsed = mutableStateOf(projectMarkdown(emptyList()))
        var reveal: MarkdownReveal? = null
        var time = 1_000_000_000L
        var advances = 0
        suspend fun frame() {
            Snapshot.sendApplyNotifications()
            repeat(12) { yield() }
            time += 16_000_000L
            if (clock.hasAwaiters) clock.sendFrame(time)
            repeat(12) { yield() }
        }
        try {
            composition.setContent {
                CompositionLocalProvider(LocalStreamingTextClearance provides clearance) {
                    reveal = rememberMarkdownReveal(sources.value, parsed.value, streaming = true,
                        terminal = false, onVisibleAdvance = { advances++ }, live = true)
                }
            }
            repeat(530) { frame() }
            sources.value = listOf(MarkdownTypingSource("answer", first))
            parsed.value = projectMarkdown(listOf(first))
            repeat(30) { frame() }
            assertEquals("A protected container without placement must not spend the first chunk", 0, reveal!!.limit("answer"))
            assertEquals(0, advances)
            // Model completed container placement with protection relinquished, as during manual reading.
            clearance.update(null, null, 0, 0, 0, protect = false, clampToViewport = false)
            val lengths = mutableListOf<Int>()
            repeat(40) { frame(); lengths += reveal!!.limit("answer") }
            assertTrue("Placement must admit the received chunk: $lengths", lengths.any { it == first.length })
            assertTrue(lengths.zipWithNext().all { (before, after) -> after >= before })
            assertEquals(first.length, lengths.last())
            assertTrue(advances > 0)
        } finally { composition.dispose(); recomposer.close(); runner.cancelAndJoin() }
    }

    @Test fun bodyFirstPaintDebtSurvivesAppendAndDoesNotBlockAConcurrentLane() = runBlocking {
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(coroutineContext + clock)
        val runner = launch(clock, start = CoroutineStart.UNDISPATCHED) { recomposer.runRecomposeAndApplyChanges() }
        val composition = Composition(NoNodes(), recomposer)
        val sources = mutableStateOf(emptyList<MarkdownTypingSource>())
        val parsed = mutableStateOf(projectMarkdown(emptyList()))
        val terminal = mutableStateOf(false)
        val holdFirstPrefix = mutableStateOf(true)
        val owner = Any()
        var body: MarkdownReveal? = null
        var narration: MarkdownReveal? = null
        var bodyFeedback = 0
        var narrationFeedback = 0
        var time = 1_000_000_000L
        suspend fun frame() {
            Snapshot.sendApplyNotifications()
            repeat(12) { yield() }
            time += 16_000_000L
            if (clock.hasAwaiters) clock.sendFrame(time)
            repeat(12) { yield() }
        }
        try {
            composition.setContent {
                CompositionLocalProvider(LocalMarkdownReceiptClock provides { time }) {
                    body = rememberMarkdownReveal(sources.value, parsed.value, streaming = !terminal.value,
                        terminal = terminal.value, onVisibleAdvance = { bodyFeedback++ }, live = true,
                        paceTerminal = true, presentationLane = "body", awaitPaintAdmission = true)
                    narration = rememberMarkdownReveal(sources.value, parsed.value, streaming = !terminal.value,
                        terminal = terminal.value, onVisibleAdvance = { narrationFeedback++ }, live = true,
                        paceTerminal = true, presentationLane = "narration")
                    val prefix = body!!.limit("answer")
                    val hold = holdFirstPrefix.value
                    SideEffect { if (hold && prefix > 0) body!!.publication.setPending(owner, true) }
                }
            }
            repeat(4) { frame() }
            body!!.publication.setPending(owner, true)
            val first = "一二三四五六七八"
            val firstReceiptTime = time
            sources.value = listOf(MarkdownTypingSource("answer", first))
            parsed.value = projectMarkdown(listOf(first))
            repeat(120) { frame() }
            assertEquals("Pre-existing paint debt must keep the first body budget at zero", 0, body!!.limit("answer"))
            assertEquals(0, bodyFeedback)
            assertEquals("A concurrent lane must not inherit body paint debt", first.length, narration!!.limit("answer"))
            assertTrue(narrationFeedback > 0)
            body!!.publication.setPending(owner, false)
            repeat(20) { if (body!!.limit("answer") == 0) frame() }
            assertEquals("The first pending prefix must be published in its own frame", 1, body!!.limit("answer"))
            val feedback = bodyFeedback
            val appended = first + "九十十一十二"
            val appendReceiptInterval = time - firstReceiptTime
            sources.value = listOf(MarkdownTypingSource("answer", appended))
            parsed.value = projectMarkdown(listOf(appended))
            terminal.value = true
            repeat(120) { frame() }
            assertEquals("Append and terminal transition must retain the first paint debt", 1, body!!.limit("answer"))
            assertEquals(feedback, bodyFeedback)
            assertEquals(appended.length, narration!!.limit("answer"))
            holdFirstPrefix.value = false
            body!!.publication.setPending(owner, false)
            frame()
            assertTrue("Waiting must not buy a catchup chunk", body!!.limit("answer") in 1..2)
            val releaseFrames = kotlin.math.ceil((appended.length - 1).toDouble() * appendReceiptInterval /
                ((appended.length - first.length) * 16_000_000.0)).toInt()
            repeat(maxOf(120, releaseFrames)) {
                val before = body!!.limit("answer")
                val beforeFeedback = bodyFeedback
                if (before < appended.length) frame()
                val shown = body!!.limit("answer")
                assertTrue("Paint release must keep typing one character at a time", shown in before..minOf(before + 1, appended.length))
                assertEquals(shown - before, bodyFeedback - beforeFeedback)
                assertEquals(appended.length, narration!!.limit("answer"))
            }
            assertEquals(appended.length, body!!.limit("answer"))
        } finally { composition.dispose(); recomposer.close(); runner.cancelAndJoin() }
    }

    @Test fun bodyPaintDebtFreezesBudgetAndFeedbackWithoutResumeCatchup() = verifyPaintDebt(true)
    @Test fun otherLanesDoNotInheritBodyPaintAdmission() = verifyPaintDebt(null)
    @Test fun explicitPaintAdmissionDisableKeepsTheOriginalLane() = verifyPaintDebt(false)

    private fun verifyPaintDebt(awaitPaint: Boolean?) = runBlocking {
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(coroutineContext + clock)
        val runner = launch(clock, start = CoroutineStart.UNDISPATCHED) { recomposer.runRecomposeAndApplyChanges() }
        val composition = Composition(NoNodes(), recomposer)
        val sources = mutableStateOf(emptyList<MarkdownTypingSource>())
        val parsed = mutableStateOf(projectMarkdown(emptyList()))
        val text = "一二三四五六七八"
        val owner = Any()
        var reveal: MarkdownReveal? = null
        var time = 1_000_000_000L
        var advances = 0
        var synchronousPrefixFrames = 0
        suspend fun frame() {
            Snapshot.sendApplyNotifications()
            repeat(12) { yield() }
            time += 16_000_000L
            if (clock.hasAwaiters) {
                val beforeCallback = reveal?.limit("answer") ?: 0
                clock.sendFrame(time)
                if ((reveal?.limit("answer") ?: 0) > beforeCallback) synchronousPrefixFrames++
            }
            repeat(12) { yield() }
        }
        try {
            composition.setContent {
                CompositionLocalProvider(LocalMarkdownReceiptClock provides { time }) {
                    reveal = if (awaitPaint == null) rememberMarkdownReveal(sources.value, parsed.value, streaming = true,
                        terminal = false, onVisibleAdvance = { advances++ }, live = true)
                    else rememberMarkdownReveal(sources.value, parsed.value, streaming = true,
                        terminal = false, onVisibleAdvance = { advances++ }, live = true,
                        awaitPaintAdmission = awaitPaint)
                }
            }
            repeat(4) { frame() }
            sources.value = listOf(MarkdownTypingSource("answer", text))
            parsed.value = projectMarkdown(listOf(text))
            repeat(20) { if (reveal!!.limit("answer") == 0) frame() }
            val before = reveal!!.limit("answer")
            assertTrue("Must first admit a strict prefix", before in 1 until text.length)
            assertTrue("The reveal frame must publish before its frame callback returns", synchronousPrefixFrames > 0)
            val feedback = advances
            reveal!!.publication.setPending(owner, true)
            repeat(120) { frame() }
            if (awaitPaint == true) {
                assertEquals("An unpainted prefix must retain its reveal budget", before, reveal!!.limit("answer"))
                assertEquals("Paint debt must not consume new typing feedback", feedback, advances)
                reveal!!.publication.setPending(owner, false)
                frame()
                val first = reveal!!.limit("answer")
                assertTrue("Paint waiting must not buy a catchup chunk: before=$before first=$first",
                    first in before..minOf(before + 1, text.length - 1))
                repeat(60) { frame() }
                assertEquals(text.length, reveal!!.limit("answer"))
                assertTrue(advances > feedback)
            } else {
                assertEquals("Other lanes must retain their existing admission", text.length, reveal!!.limit("answer"))
                assertTrue(advances > feedback)
            }
        } finally { composition.dispose(); recomposer.close(); runner.cancelAndJoin() }
    }

    @Test fun terminalBodyDoesNotTypeOrEmitFeedbackBeforeAdmission() = verifyAdmission(terminal = true)
    @Test fun streamingBodyDoesNotTypeBehindAClosingWorkflow() = verifyAdmission(terminal = false)

    @Test fun newlyClassifiedTerminalBodyKeepsItsEmptyLiveBaseline() = verifyAdmission(terminal = true, initiallyNoBody = true)

    @Test fun legacyPendingBodyTypesWithoutAStreamingSnapshot() = verifyPendingAdmission(mixed = false)
    @Test fun mixedPendingBodyTypesWithoutAStreamingSnapshot() = verifyPendingAdmission(mixed = true)
    @Test fun frozenReconnectPendingBodyTypesWhenItsOwnerCompletes() = verifyPendingAdmission(mixed = true, frozen = true)
    @Test fun frozenPendingBodyRetainsItsBudgetWhileTheFinalProjectionIsLate() =
        verifyPendingAdmission(mixed = true, frozen = true, delayedProjection = true)

    private fun verifyPendingAdmission(mixed: Boolean, frozen: Boolean = false, delayedProjection: Boolean = false) = runBlocking {
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(coroutineContext + clock)
        val runner = launch(clock, start = CoroutineStart.UNDISPATCHED) { recomposer.runRecomposeAndApplyChanges() }
        val composition = Composition(NoNodes(), recomposer)
        val text = "字".repeat(500)
        val item = MessageContentUi.Text("answer", text)
        val step = WorkStepUi("tool", "lookup", "done", WorkStepState.OK)
        val owner = TimelineAnchor("c", "r", "a", 0)
        val content = listOf(MessageContentUi.Tool(step), item)
        val initial = ChatTurnUi.Assistant("a", status = RunStatus.RUNNING, finalContent = listOf(item),
            workProcess = WorkProcessUi(listOf(WorkSegmentUi(steps = listOf(step))), "进行中", running = true),
            content = if (mixed) content else emptyList(),
            reconnectSource = if (frozen) ReconnectSourceUi(owner, 0, content) else null)
        val turn = mutableStateOf(initial)
        val parsed = mutableStateOf(MarkdownProjection(emptyList(), emptyMap(), defaultMarkdownParser))
        val admitted = mutableStateOf(false)
        val event = ChatTimelineEntry.Reconnect("cut", owner, 1L, "running", 10L, "network", 0, "model", ReconnectPosition(501))
        var reveal: MarkdownReveal? = null
        var advances = 0
        var mountedKey: String? = null
        var time = 1_000_000_000L
        suspend fun frame() {
            Snapshot.sendApplyNotifications()
            repeat(12) { yield() }
            time += 16_000_000L
            if (clock.hasAwaiters) clock.sendFrame(time)
            repeat(12) { yield() }
        }
        try {
            composition.setContent {
                val part = if (frozen) reconnectParts(turn.value, listOf(event)).parts.first() else null
                val displayed = part?.turn ?: turn.value
                val ordered = part?.workflow ?: displayed.workflowContent()
                mountedKey = displayed.listKey
                val body = ordered.body.filterIsInstance<MessageContentUi.Text>().map { MarkdownTypingSource(it.itemId, it.text, it.markdownWindow) }
                val windows = body.map { it.window }.takeIf { it.any { window -> window != null } }.orEmpty()
                val exact = parsed.value.sources == body.map { it.text } && parsed.value.windows == windows
                reveal = rememberMarkdownReveal(body, parsed.value, streaming = displayed.isStreaming,
                    terminal = displayed.status != RunStatus.RUNNING && ordered.pending.isEmpty() && exact,
                    onVisibleAdvance = { advances++ }, blockedSources = if (admitted.value) emptySet() else setOf("answer"),
                    live = displayed.status == RunStatus.RUNNING || ordered.pending.isNotEmpty(), paceTerminal = true)
            }
            repeat(10) { frame() }
            val key = mountedKey
            assertEquals(0, reveal!!.limit("answer"))
            assertEquals(0, advances)
            turn.value = initial.copy(status = RunStatus.COMPLETED, workProcess = initial.workProcess!!.copy(running = false))
            if (delayedProjection) {
                repeat(20) { frame() }
                assertEquals(0, reveal!!.limit("answer"))
                assertFalse(reveal!!.settled)
                assertEquals(0, advances)
            }
            val finalBody = (if (frozen) reconnectParts(turn.value, listOf(event)).parts.first().workflow
                else turn.value.workflowContent()).body.filterIsInstance<MessageContentUi.Text>()
            parsed.value = projectMarkdown(finalBody.map { it.text }, windows = finalBody.map { it.markdownWindow })
            if (frozen) assertTrue("The fixture must retain production reconnect windows", parsed.value.windows.any { it != null })
            repeat(40) { frame() }
            assertEquals("Pending classification retains its reveal owner", key, mountedKey)
            assertEquals("Final body cannot type behind the workflow", 0, reveal!!.limit("answer"))
            assertEquals(0, advances)
            assertFalse(reveal!!.settled)
            admitted.value = true
            repeat(5) { frame() }
            assertTrue("Admission must reveal a typed prefix", reveal!!.limit("answer") in 1 until text.length)
            assertTrue(advances > 0)
            repeat(text.length + 25) { frame() }
            assertEquals(text.length, reveal!!.limit("answer"))
            val receivedFeedback = advances
            repeat(50) { frame() }
            assertEquals("Time cannot fabricate another received chunk", text.length, reveal!!.limit("answer"))
            assertEquals(receivedFeedback, advances)
            assertTrue(reveal!!.settled)
            admitted.value = false
            frame()
            val paused = reveal!!.limit("answer")
            val feedback = advances
            repeat(50) { frame() }
            assertEquals(paused, reveal!!.limit("answer"))
            assertEquals(feedback, advances)
            admitted.value = true
            repeat(5) { frame() }
            assertEquals(text.length, reveal!!.limit("answer"))
            assertTrue(reveal!!.settled)
        } finally { composition.dispose(); recomposer.close(); runner.cancelAndJoin() }
    }

    @Test fun terminalPrefixProjectionCannotSilentlyConsumeAnUnseenBodySuffix() = runBlocking {
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(coroutineContext + clock)
        val runner = launch(clock, start = CoroutineStart.UNDISPATCHED) { recomposer.runRecomposeAndApplyChanges() }
        val composition = Composition(NoNodes(), recomposer)
        val prefix = "prefix "
        val text = prefix + "字".repeat(500)
        fun projection(text: String) = MarkdownProjection(listOf(text), mapOf(text to MarkdownParser.parse(text)), defaultMarkdownParser)
        val sources = mutableStateOf(listOf(MarkdownTypingSource("answer", prefix)))
        val parsed = mutableStateOf(projectMarkdown(listOf(prefix)))
        val complete = mutableStateOf(false)
        var reveal: MarkdownReveal? = null
        var advances = 0
        var time = 1_000_000_000L
        suspend fun frame() {
            Snapshot.sendApplyNotifications()
            repeat(12) { yield() }
            time += 16_000_000L
            if (clock.hasAwaiters) clock.sendFrame(time)
            repeat(12) { yield() }
        }
        try {
            composition.setContent {
                reveal = rememberMarkdownReveal(sources.value, parsed.value, streaming = false, terminal = complete.value,
                    onVisibleAdvance = { advances++ }, live = !complete.value)
            }
            repeat(5) { frame() }
            assertEquals(prefix.length, reveal!!.limit("answer"))
            sources.value = listOf(MarkdownTypingSource("answer", text))
            complete.value = true
            repeat(20) { frame() }
            assertEquals(prefix.length, reveal!!.limit("answer"))
            assertFalse(reveal!!.settled)
            assertEquals(0, advances)
            parsed.value = projection(text)
            repeat(5) { frame() }
            assertTrue("The accepted projection must type its suffix", reveal!!.limit("answer") in prefix.length + 1 until text.length)
            assertTrue(advances > 0)
            repeat(text.length + 25) { frame() }
            assertEquals(text.length, reveal!!.limit("answer"))
            assertTrue(reveal!!.settled)
        } finally { composition.dispose(); recomposer.close(); runner.cancelAndJoin() }
    }

    private fun verifyAdmission(terminal: Boolean, initiallyNoBody: Boolean = false) = runBlocking {
        projectMarkdown(listOf(""))
        projectMarkdown(listOf(""), parser = streamingMarkdownParser)
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(coroutineContext + clock)
        val runner = launch(clock, start = CoroutineStart.UNDISPATCHED) { recomposer.runRecomposeAndApplyChanges() }
        val composition = Composition(NoNodes(), recomposer)
        val text = "字".repeat(500)
        val sources = mutableStateOf(if (initiallyNoBody) emptyList() else listOf(MarkdownTypingSource("answer", "")))
        val parser = defaultMarkdownParser
        fun projection(text: String) = MarkdownProjection(listOf(text), mapOf(text to MarkdownParser.parse(text)), parser)
        val parsed = mutableStateOf(if (initiallyNoBody) MarkdownProjection(emptyList(), emptyMap(), parser) else projection(""))
        val complete = mutableStateOf(false)
        val admitted = mutableStateOf(false)
        var reveal: MarkdownReveal? = null
        var advances = 0
        var time = 1_000_000_000L
        suspend fun frame() {
            Snapshot.sendApplyNotifications()
            repeat(12) { yield() }
            time += 16_000_000L
            if (clock.hasAwaiters) clock.sendFrame(time)
            repeat(12) { yield() }
        }
        try {
            composition.setContent {
                reveal = rememberMarkdownReveal(sources.value, parsed.value, streaming = !complete.value,
                    terminal = complete.value, onVisibleAdvance = { advances++ },
                    blockedSources = if (admitted.value) emptySet() else setOf("answer"))
            }
            repeat(3) { frame() }
            sources.value = listOf(MarkdownTypingSource("answer", text))
            parsed.value = projection(text)
            complete.value = terminal
            repeat(40) { frame() }
            assertEquals("Hidden body must retain a zero reveal budget", 0, reveal!!.limit("answer"))
            assertEquals("Hidden body must not emit visible feedback", 0, advances)
            assertFalse(reveal!!.settled)
            admitted.value = true
            repeat(5) { frame() }
            assertTrue("Admission must type a strict received prefix", reveal!!.limit("answer") in 1 until text.length)
            assertTrue(advances > 0)
            complete.value = true
            repeat(text.length + 25) { frame() }
            assertEquals(text.length, reveal!!.limit("answer"))
            assertTrue(reveal!!.settled)
        } finally { composition.dispose(); recomposer.close(); runner.cancelAndJoin() }
    }
    @Test fun cyclicGeometryHoldMatchesUninterruptedReleaseFrames() = verifyCyclicHold(paint = false)
    @Test fun cyclicPaintHoldMatchesUninterruptedReleaseFrames() = verifyCyclicHold(paint = true)

    private fun verifyCyclicHold(paint: Boolean) = runBlocking {
        suspend fun trace(waitFrames: Int): List<Int> {
            val clock = BroadcastFrameClock()
            val recomposer = Recomposer(coroutineContext + clock)
            val runner = launch(clock, start = CoroutineStart.UNDISPATCHED) { recomposer.runRecomposeAndApplyChanges() }
            val composition = Composition(NoNodes(), recomposer)
            val clearance = StreamingTextClearance()
            clearance.update(null, null, 0, 0, 0, protect = false, clampToViewport = false)
            val sources = mutableStateOf(emptyList<MarkdownTypingSource>())
            val parsed = mutableStateOf(projectMarkdown(emptyList()))
            val owner = Any()
            var reveal: MarkdownReveal? = null
            var advances = 0
            var time = 1_000_000_000L
            suspend fun frame() {
                Snapshot.sendApplyNotifications()
                repeat(12) { yield() }
                time += 16_000_000L
                if (clock.hasAwaiters) clock.sendFrame(time)
                repeat(12) { yield() }
            }
            fun hold(value: Boolean) {
                if (paint) reveal!!.publication.setPending(owner, value)
                else clearance.update(null, null, 0, 0, 1, protect = value, clampToViewport = false)
            }
            try {
                composition.setContent {
                    CompositionLocalProvider(LocalStreamingTextClearance provides clearance,
                        LocalMarkdownReceiptClock provides { time }) {
                        reveal = rememberMarkdownReveal(sources.value, parsed.value, streaming = true,
                            terminal = false, live = true, awaitPaintAdmission = paint,
                            onVisibleAdvance = { advances++ })
                    }
                }
                repeat(3) { frame() }
                val text = "字".repeat(20_000)
                sources.value = listOf(MarkdownTypingSource("answer", text))
                parsed.value = projectMarkdown(listOf(text))
                repeat(3) { frame() }
                assertTrue(reveal!!.limit("answer") in 1 until text.length)
                return buildList {
                    repeat(4) {
                        val before = reveal!!.limit("answer")
                        val feedback = advances
                        if (waitFrames > 0) {
                            hold(true)
                            repeat(waitFrames) { frame() }
                            assertEquals(before, reveal!!.limit("answer"))
                            assertEquals(feedback, advances)
                        }
                        hold(false)
                        frame()
                        val shown = reveal!!.limit("answer")
                        assertTrue(shown in before until text.length)
                        add(shown)
                    }
                }
            } finally { composition.dispose(); recomposer.close(); runner.cancelAndJoin() }
        }
        val uninterrupted = trace(0)
        assertEquals(uninterrupted, trace(1))
        assertEquals(uninterrupted, trace(60))
    }


    @Test fun delayedFirstInkDoesNotBorrowThePreviousLayoutAdmission() = runBlocking {
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(coroutineContext + clock)
        val runner = launch(clock, start = CoroutineStart.UNDISPATCHED) { recomposer.runRecomposeAndApplyChanges() }
        val composition = Composition(NoNodes(), recomposer)
        val first = "字".repeat(300)
        val next = first + "新字".repeat(20)
        val source = mutableStateOf(MarkdownTypingSource("answer", first))
        val projection = mutableStateOf(projectMarkdown(listOf(first)))
        var reveal: MarkdownReveal? = null
        var time = 1_000_000_000L
        suspend fun frame() {
            Snapshot.sendApplyNotifications()
            repeat(12) { yield() }
            time += 16_000_000L
            if (clock.hasAwaiters) clock.sendFrame(time)
            repeat(12) { yield() }
        }
        try {
            composition.setContent {
                CompositionLocalProvider(LocalMarkdownReceiptClock provides { time }) {
                    reveal = rememberMarkdownReveal(listOf(source.value), projection.value,
                        streaming = true, terminal = false, initialBaseline = emptyList(), streamSnapshot = true)
                }
            }
            repeat(12) { frame() }
            assertEquals(first.length, reveal!!.limit("answer"))
            val parsed = projectMarkdown(listOf(next))
            source.value = source.value.copy(text = next)
            projection.value = parsed
            repeat(12) { frame() }
            val ink = reveal!!.inkFor("answer", false)
            assertEquals(0.0, ink.position, 0.0)
            assertEquals(next.length, reveal!!.limit("answer"))
        } finally { composition.dispose(); recomposer.close(); runner.cancelAndJoin() }
    }

    @Test fun blockedInkFramesNeverBecomeCatchupTimeAfterPaint() = runBlocking {
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(coroutineContext + clock)
        val runner = launch(clock, start = CoroutineStart.UNDISPATCHED) { recomposer.runRecomposeAndApplyChanges() }
        val composition = Composition(NoNodes(), recomposer)
        val text = "字".repeat(1_000)
        val source = MarkdownTypingSource("answer", text)
        val projection = projectMarkdown(listOf(text))
        var ink: MarkdownInk? = null
        var time = 1_000_000_000L
        suspend fun frame() {
            Snapshot.sendApplyNotifications()
            repeat(12) { yield() }
            time += 16_000_000L
            if (clock.hasAwaiters) clock.sendFrame(time)
            repeat(12) { yield() }
        }
        try {
            composition.setContent {
                CompositionLocalProvider(LocalMarkdownReceiptClock provides { time }) {
                    val reveal = rememberMarkdownReveal(listOf(source), projection,
                        streaming = true, terminal = false, initialBaseline = emptyList(), streamSnapshot = true)
                    ink = rememberPartInk(reveal, "answer")
                }
            }
            repeat(8) { frame() }
            val cursor = checkNotNull(ink)
            assertEquals("No draw means no spent ink", 0.0, cursor.position, 0.0)
            for (blockedFrames in listOf(1, 2, 3, 60)) {
                cursor.paintPosition(0, text.length, false)
                val before = cursor.position
                frame()
                assertEquals("A paint admits only this frame's 240 graphemes/s budget", 3.84, cursor.position - before, .000000001)
                repeat(blockedFrames) { frame() }
                assertEquals("Frames without a new draw cannot spend ink", before + 3.84, cursor.position, .000000001)
            }
            cursor.paintPosition(0, text.length, false)
            val before = cursor.position
            frame()
            assertEquals("Even a long native paint gap cannot produce catchup", 3.84, cursor.position - before, .000000001)
        } finally { composition.dispose(); recomposer.close(); runner.cancelAndJoin() }
    }

    @Test fun offscreenNarrationReleasesTheNextToolWithoutAVisibleRow() = runBlocking {
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(coroutineContext + clock)
        val runner = launch(clock, start = CoroutineStart.UNDISPATCHED) { recomposer.runRecomposeAndApplyChanges() }
        val composition = Composition(NoNodes(), recomposer)
        val first = WorkStepUi("first", "lookup", "done", WorkStepState.OK)
        val last = WorkStepUi("last", "lookup", "done", WorkStepState.OK)
        val steps = listOf(MessageContentUi.Tool(first), MessageContentUi.Text("narration", "正在处理"), MessageContentUi.Tool(last))
        val workflow = AssistantWorkflowContent(
            WorkProcessUi(listOf(WorkSegmentUi(steps = listOf(first, last))), "进行中", running = true),
            steps, emptyList())
        val turn = ChatTurnUi.Assistant("offscreen", status = RunStatus.RUNNING, content = steps)
        val playback = ReplyPlayback(ReplyPresentationControl(turn.listKey, true), false)
        val scope = WorkflowVisualScope(false)
        val admission = scope.owner(turn.listKey, steps, running = true)
        val lastKey = steps.last().workflowKey(steps.lastIndex)
        try {
            assertFalse(admission.contains(lastKey))
            composition.setContent {
                CompositionLocalProvider(LocalContext provides RuntimeEnvironment.getApplication()) {
                    BackgroundReplyBody(turn.listKey, playback, scope, 0L, { true }, { turn }, { _, _ -> },
                        requestComplete = false, viewportDetached = { true }, livePart = { ReconnectPart(turn, emptyList(), workflow) })
                }
            }
            var frameTime = 1_000_000_000L
            withTimeout(5_000) {
                while (!admission.contains(lastKey)) {
                    Snapshot.sendApplyNotifications()
                    if (clock.hasAwaiters) { frameTime += 16_000_000L; clock.sendFrame(frameTime) }
                    delay(16)
                }
            }
            assertFalse(scope.awaitsToolPaint(last.renderKey))
            assertFalse(playback.control.hasTerminalDrawReceipt(turn))
        } finally { composition.dispose(); recomposer.close(); runner.cancelAndJoin() }
    }

    @Test fun completedTableCrossesTheComposerAndFinishesWithoutMoreInputOrScrolling() = runBlocking {
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(coroutineContext + clock)
        val runner = launch(clock, start = CoroutineStart.UNDISPATCHED) { recomposer.runRecomposeAndApplyChanges() }
        val composition = Composition(NoNodes(), recomposer)
        val text = "**结果**\n\n|项目|进度|\n|---|---|\n|正文|完成|\n\n" + "继续显示".repeat(90)
        val end = projectMarkdown(listOf(text)).displayTextAt(0).length
        val turn = ChatTurnUi.Assistant("still-table", finalText = text, status = RunStatus.COMPLETED)
        val control = ReplyPresentationControl(turn.listKey, true)
        val playback = ReplyPlayback(control, false)
        val lane = control.lane("body:${turn.listKey}", MarkdownParserIdentity(defaultMarkdownParser), 0L) { emptyList() }
        val ink = MarkdownInk(0, MarkdownTypingSource("final", text))
        lane.inks["final"] = ink
        ink.targetLength(end)
        ink.restorePrefix(64)
        val overflow = mutableStateOf(-26)
        val away = androidx.compose.runtime.derivedStateOf { overflow.value > 1 }
        var time = 1_000_000_000L
        suspend fun frame() {
            Snapshot.sendApplyNotifications()
            if (clock.hasAwaiters) { time += 16_000_000L; clock.sendFrame(time) }
            delay(2)
        }
        try {
            composition.setContent {
                CompositionLocalProvider(LocalContext provides RuntimeEnvironment.getApplication()) {
                    BackgroundReplyBody(turn.listKey, playback, control.workflowScope, 0L, { away.value },
                        { if (away.value) turn else null }, { _, _ -> }, requestComplete = true,
                        viewportDetached = { away.value })
                }
            }
            repeat(5) { frame() }
            assertFalse(ink.detached)
            assertEquals(64.0, ink.position, 0.0)
            // Layout growth alone hides the end. No new turn, touch or foreground draw.
            overflow.value = 145
            withTimeout(5_000) { while (!ink.detached || ink.position <= 64.0) frame() }
            assertTrue(ink.position < end)
            control.pause(true)
            withTimeout(5_000) { while (ink.detached) frame() }
            val paused = ink.position
            repeat(5) { frame() }
            assertEquals(paused, ink.position, 0.0)
            control.pause(false)
            withTimeout(5_000) { while (ink.position < end || ink.detached) frame() }
            assertSame(ink, lane.inks["final"])
            assertEquals(end.toDouble(), ink.layoutPosition, 0.0)
            assertFalse(control.needsComposerControls(turn))
            assertFalse(control.hasTerminalDrawReceipt(turn))
        } finally { composition.dispose(); recomposer.close(); runner.cancelAndJoin() }
    }

    @Test fun detachedTerminalCursorRechecksOneMissingProjectionWithoutAnotherGesture() = runBlocking {
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(coroutineContext + clock)
        val runner = launch(clock, start = CoroutineStart.UNDISPATCHED) { recomposer.runRecomposeAndApplyChanges() }
        val composition = Composition(NoNodes(), recomposer)
        val text = "文".repeat(1282)
        val turn = ChatTurnUi.Assistant("away-again", finalText = text, status = RunStatus.COMPLETED)
        val control = ReplyPresentationControl(turn.listKey, true)
        val playback = ReplyPlayback(control, false)
        val lane = control.lane("body:${turn.listKey}", MarkdownParserIdentity(defaultMarkdownParser), 0L) { emptyList() }
        val ink = MarkdownInk(0, MarkdownTypingSource("final", text))
        lane.inks["final"] = ink
        ink.targetLength(text.length)
        ink.restorePrefix(550)
        val publication = mutableStateOf(0)
        var misses = 0
        var missingReads = 0
        var time = 1_000_000_000L
        suspend fun frame() {
            Snapshot.sendApplyNotifications()
            if (clock.hasAwaiters) { time += 16_000_000L; clock.sendFrame(time) }
            delay(2)
        }
        suspend fun invalidateWithoutFrame(value: Int) {
            publication.value = value
            withTimeout(5_000) {
                while (ink.detached) { Snapshot.sendApplyNotifications(); delay(2) }
            }
        }
        try {
            composition.setContent {
                CompositionLocalProvider(LocalContext provides RuntimeEnvironment.getApplication()) {
                    BackgroundReplyBody(turn.listKey, playback, control.workflowScope, 0L, { true }, {
                        when (publication.value) {
                            1 -> if (misses++ == 0) null else turn
                            2 -> { missingReads++; null }
                            else -> turn
                        }
                    }, { _, _ -> }, requestComplete = true, viewportDetached = { true })
                }
            }
            withTimeout(5_000) { while (ink.position < 572) frame() }
            assertTrue(ink.detached)
            invalidateWithoutFrame(1)
            val stalled = ink.position
            // No touch, publication, pause toggle or foreground paint follows the lost read.
            withTimeout(5_000) { while (ink.position <= stalled) frame() }
            assertTrue(ink.detached)
            assertSame(ink, lane.inks["final"])
            invalidateWithoutFrame(2)
            val absent = ink.position
            repeat(6) { frame() }
            val reads = missingReads
            repeat(12) { frame() }
            assertEquals(reads, missingReads)
            assertEquals(absent, ink.position, 0.0)
            assertFalse(ink.detached)
            publication.value = 3
            withTimeout(5_000) { while (ink.position < text.length || ink.detached) frame() }
            assertEquals(text.length.toDouble(), ink.layoutPosition, 0.0)
            assertFalse(control.needsComposerControls(turn))
            assertFalse(control.hasTerminalDrawReceipt(turn))
        } finally { composition.dispose(); recomposer.close(); runner.cancelAndJoin() }
    }

    @Test fun visiblePreviousRowCannotRevokeTheClippedReplyOrRearmItsComposer() = runBlocking {
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(coroutineContext + clock)
        val runner = launch(clock, start = CoroutineStart.UNDISPATCHED) { recomposer.runRecomposeAndApplyChanges() }
        val composition = Composition(NoNodes(), recomposer)
        val turn = ChatTurnUi.Assistant("current-tail", finalText = "文".repeat(1719), status = RunStatus.COMPLETED)
        val control = ReplyPresentationControl(turn.listKey, true)
        val playback = ReplyPlayback(control, false)
        val lane = control.lane("body:${turn.listKey}", MarkdownParserIdentity(defaultMarkdownParser), 0L) { emptyList() }
        val ink = MarkdownInk(0, MarkdownTypingSource("final", turn.finalText))
        lane.inks["final"] = ink
        ink.targetLength(1719)
        ink.restorePrefix(1150)
        val currentClipped = mutableStateOf(true)
        val previousOffscreen = mutableStateOf(true)
        var time = 1_000_000_000L
        suspend fun frame() {
            Snapshot.sendApplyNotifications()
            if (clock.hasAwaiters) { time += 16_000_000L; clock.sendFrame(time) }
            delay(2)
        }
        try {
            composition.setContent {
                CompositionLocalProvider(LocalContext provides RuntimeEnvironment.getApplication()) {
                    // Reproduce the conflicting signals at handoff: the old predicate
                    // becomes false as the previous row enters, the actual tail is still clipped.
                    BackgroundReplyBody(turn.listKey, playback, control.workflowScope, 0L,
                        background = { previousOffscreen.value }, read = { if (currentClipped.value) turn else null },
                        onAdvance = { _, _ -> }, requestComplete = true, viewportDetached = { currentClipped.value })
                }
            }
            withTimeout(5_000) { while (ink.position < 1173) frame() }
            previousOffscreen.value = false
            val atCrossing = ink.position
            repeat(10) { frame() }
            assertTrue(ink.detached)
            assertTrue(ink.position > atCrossing)
            assertTrue(control.needsComposerControls(turn))
            withTimeout(5_000) { while (ink.position < 1719 || ink.detached) frame() }
            assertSame(ink, lane.inks["final"])
            assertFalse(control.needsComposerControls(turn))
            currentClipped.value = false
            repeat(5) { frame() }
            currentClipped.value = true
            repeat(5) { frame() }
            assertFalse(control.needsComposerControls(turn))
            assertFalse(control.hasTerminalDrawReceipt(turn))
        } finally { composition.dispose(); recomposer.close(); runner.cancelAndJoin() }
    }

    @Test fun backgroundAdvancesWithoutAWindowFrameAndPauseAndReturnRevokeIt() = runBlocking {
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(coroutineContext + clock)
        val runner = launch(clock, start = CoroutineStart.UNDISPATCHED) { recomposer.runRecomposeAndApplyChanges() }
        val composition = Composition(NoNodes(), recomposer)
        val current = mutableStateOf(ChatTurnUi.Assistant("background", status = RunStatus.RUNNING,
            finalText = "后台😀".repeat(100)))
        val control = ReplyPresentationControl("background", true)
        val playback = ReplyPlayback(control, false)
        val scope = WorkflowVisualScope(false)
        val background = mutableStateOf(true)
        var advances = 0
        var frameTime = 1_000_000_000L
        val lane = control.lane("body:background", MarkdownParserIdentity(defaultMarkdownParser), 0L) { emptyList() }
        try {
            composition.setContent {
                CompositionLocalProvider(LocalContext provides RuntimeEnvironment.getApplication()) {
                    BackgroundReplyBody("background", playback, scope, 0L, { background.value },
                        { current.value }, { _, reasoning -> assertFalse(reasoning); advances++ }, requestComplete = false)
                }
            }
            withTimeout(5_000) {
                while (lane.inks.isEmpty()) {
                    Snapshot.sendApplyNotifications()
                    if (clock.hasAwaiters) { frameTime += 16_000_000L; clock.sendFrame(frameTime) }
                    delay(1)
                }
            }
            val ink = lane.inks.getValue("final")
            withTimeout(5_000) { while (advances < 3) { Snapshot.sendApplyNotifications(); delay(16) } }
            assertTrue(ink.position > 0.0)
            assertTrue(ink.position < current.value.finalText.length)
            control.pause(true)
            Snapshot.sendApplyNotifications(); delay(32)
            val paused = ink.position
            val pulses = advances
            delay(64)
            assertEquals(paused, ink.position, 0.0)
            assertEquals(pulses, advances)
            assertFalse(ink.detached)
            control.pause(false)
            current.value = current.value.copy(finalText = current.value.finalText + "追加正文")
            Snapshot.sendApplyNotifications()
            withTimeout(5_000) { while (advances == pulses) { Snapshot.sendApplyNotifications(); delay(16) } }
            assertSame(ink, lane.inks.getValue("final"))
            background.value = false
            Snapshot.sendApplyNotifications(); delay(32)
            val returned = ink.position
            val returnedPulses = advances
            delay(64)
            assertEquals(returned, ink.position, 0.0)
            assertEquals(returnedPulses, advances)
            assertFalse(ink.detached)
            assertSame(ink, ink.resumeDetached(MarkdownTypingSource("final", current.value.finalText)))
        } finally { composition.dispose(); recomposer.close(); runner.cancelAndJoin() }
    }

}
