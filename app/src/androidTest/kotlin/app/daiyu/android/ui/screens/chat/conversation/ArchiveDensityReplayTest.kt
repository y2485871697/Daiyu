package app.daiyu.android.ui.screens.chat.conversation

import android.graphics.Bitmap
import android.util.Log
import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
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

    private fun publication(): IndexedChatHistory {
        val turns = List(23) { row ->
            val content = buildList<MessageContentUi> {
                repeat(3) { section ->
                    val n = row * 3 + section
                    repeat(5) { step ->
                        add(MessageContentUi.Tool(WorkStepUi("step-$n-$step", "查询", "完成", WorkStepState.OK)))
                    }
                    val prose = List(6) { "第 $n 组 · 段落 $it，检查位置和顺序。" }.joinToString("\n\n")
                    val grid = if (n % 4 == 0 && n < 64) "\n\n| 编号 | 项目 |\n| --- | --- |\n" +
                        List(6) { "| $it | 表格 $n |" }.joinToString("\n") else ""
                    add(MessageContentUi.Text("text-$n", prose + grid))
                }
            }
            ChatTurnUi.Assistant("turn-$row", content = content, status = RunStatus.COMPLETED)
        }
        val index = ChatHistoryIndex(ConversationId("archive"), listOf(
            ChatHistoryIndex.Row(1L, "answer", "run", "assistant", 0, emptyList(), "bundle")))
        return IndexedChatHistory.prepare(index, 1, {}, load = {
            IndexedChatHistory.Content(turns, emptyList(), emptyMap(), emptyList(), 1000L)
        }, prepareMarkdown = { PreparedHistoryMarkdown(it.turns) {} }, detail = { _, _ -> error("unexpected detail") })
    }

    fun testDenseRowReentryAndReversal() {
        val history = publication()
        val pages = ArchiveRenderPages()
        val dir = File(activity.getExternalFilesDir(null), "visual-diagnostics/dense-archive")
        check(dir.mkdirs() || dir.isDirectory)
        var viewport: LayoutCoordinates? = null
        var segments by mutableStateOf(ReplySegments(deferFirstArchivePlacement = false) { viewport })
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
                assertEquals(69, sectionCount("direct"))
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
            sample("cold", 0, true) { segments = ReplySegments { viewport } }
            sample("reenter-bottom", 2, true)
            sample("jump", 0)
            sample("reenter-middle", 1, true)
            sample("reverse", 2)
            sample("reenter-start", 0, true)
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
            sample("share-cold", 0, true) { segments = ReplySegments(shareFoldedHeaders = true) { viewport } }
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
