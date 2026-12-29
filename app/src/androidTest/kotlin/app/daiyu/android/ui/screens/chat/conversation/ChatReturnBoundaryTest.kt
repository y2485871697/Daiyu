package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.daiyu.android.WiredActivityTestCase
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.diagnostics.ChatGeometryTrace
import app.daiyu.android.diagnostics.FramePerformanceLog
import app.daiyu.android.domain.ReportedReasoning
import app.daiyu.android.domain.RunStatus
import app.daiyu.android.ui.app.AgentAppTheme
import app.daiyu.android.ui.navigation.PageRetainedContent
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import org.json.JSONObject

class ChatReturnBoundaryTest : WiredActivityTestCase() {
    override val requiresWindowDraw: Boolean = true

    fun testReturnedTallFailureYieldsAtTheMeasuredEnd() {
        val conversation = "return-boundary"
        val key = "return-reply"
        val returns = ChatActivityReturns()
        val control = ReplyPresentationControl(key, initiallyLive = true)
        val retention = ChatReplyPresentationRetention().apply { retain(conversation, key, control) }
        val history = List(32) { ChatTurnUi.User("history-$it", "核对记录 ${it + 1}") }
        // Same input shape as the incident: no body parts, nine workflow segments,
        // fifteen completed tools. The folded row is shorter than the available viewport.
        var step = 0
        val segments = List(9) { index ->
            WorkSegmentUi(reasoning = ReportedReasoning("thought-$index", "第 ${index + 1} 组核对完成。"),
                steps = List(if (index < 6) 2 else 1) {
                    step++
                    WorkStepUi("record-$step", "读取记录 $step", "", WorkStepState.OK)
                })
        }
        val received = ChatTurnUi.Assistant(key, status = RunStatus.RUNNING,
            workProcess = WorkProcessUi(segments, "核对中", running = true))
        val initial = received.copy(workProcess = WorkProcessUi(segments.take(1), "核对中", running = true))
        val failed = received.copy(status = RunStatus.FAILED, error = "连接中断",
            workProcess = WorkProcessUi(segments, "已结束", running = false))
        var page by mutableStateOf(ChatScreenState("核对进度", conversationKey = conversation,
            turns = history + initial, contentRevision = 1L, scrollRequest = ChatScrollRequest(1),
            composer = ComposerUi(phase = ComposerPhase.RUNNING, controlOwnerKey = key)))
        val owner = object : LifecycleOwner {
            val registry = LifecycleRegistry(this)
            override val lifecycle: Lifecycle get() = registry
        }
        val folder = File(activity.getExternalFilesDir(null), "visual-diagnostics/return-boundary")
        check(folder.isDirectory || folder.mkdirs())
        val rows = CopyOnWriteArrayList<JSONObject>()
        val watched = setOf("workflow_reopen_snapshot", "workflow_reopen_section", "workflow_node_animation_start",
            "reply_activity_return", "resume_follow_end", "disclosure_toggle", "disclosure_finish",
            "list_anchor_correction", "chat_tail_follow_draw")
        val lease = ChatGeometryTrace.observe { if (it.optString("event") in watched) rows += it }
        fun events(name: String) = rows.filter { it.optString("event") == name }
        fun frames(count: Int) = repeat(count) {
            ui.mainClock.advanceTimeByFrame()
            awaitNativeWindowDraw(activity.window.decorView)
        }
        fun capture(name: String) {
            val image = ui.onNodeWithTag("chat-messages", useUnmergedTree = true).captureToImage()
            File(folder, "$name.png").outputStream().use {
                check(image.asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
            }
        }
        fun awaitStep(n: Int) {
            repeat(100) {
                frames(1)
                if (ui.onNodeWithTag("tool-step:record-$n").isDisplayed()) return
            }
            throw ComposeTimeoutException("Missing step $n: ${rows.takeLast(4)}")
        }
        ui.mainClock.autoAdvance = false
        try {
            mainThread {
                owner.registry.currentState = Lifecycle.State.RESUMED
                activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) {
                    AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                        CompositionLocalProvider(LocalLifecycleOwner provides owner, LocalDensity provides Density(1f)) {
                            PageRetainedContent(true, true) { _ ->
                                val bound = page
                                Box(Modifier.size(360.dp, 680.dp)) {
                                    ChatPageHost(owner = conversation) { _, ready ->
                                        DaiyuChatScreen(bound, ChatScreenActions(), onPresentationReady = ready,
                                            presentationRetention = retention, activityReturns = returns)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            awaitStep(2)
            frames(6)
            rows.clear()
            mainThread {
                owner.registry.currentState = Lifecycle.State.CREATED
                returns.stop(page)
                page = page.copy(turns = history + received, contentRevision = 2L)
                returns.resumed(page)
                owner.registry.currentState = Lifecycle.State.RESUMED
            }
            awaitStep(15)
            frames(8)
            capture("01-return")
            assertEquals(15, events("workflow_reopen_section").sumOf { it.getInt("completed_tools") })
            assertTrue(events("workflow_node_animation_start").toString(), events("workflow_node_animation_start").isEmpty())
            mainThread { page = page.copy(turns = history + failed, contentRevision = 3L, composer = ComposerUi()) }
            frames(65)
            capture("02-folded")
            val captured = events("disclosure_toggle").single { it.optString("phase") == "begin" &&
                it.optBoolean("automatic") && !it.optBoolean("opening") }
            assertTrue(captured.toString(), captured.getDouble("container_top_px") < 0.0)
            val edge = events("disclosure_finish").filter { it.optString("phase") == "tail_edge" }
            assertEquals("Expected a single edge release: ${rows.takeLast(3)}", 1, edge.size)
            assertEquals(captured.getLong("owner"), edge.single().getLong("owner"))
            assertTrue(edge.single().getDouble("requested_scroll_px") > 0.5)
            assertEquals(0.0, edge.single().getDouble("consumed_scroll_px"), 0.0)
            // Wake the measured page with additional publications, but no touch or new scroll request.
            repeat(4) {
                mainThread { page = page.copy(contentRevision = page.contentRevision + 1L) }
                frames(4)
            }
            capture("03-still")
            val after = rows.filter { it.getLong("seq") > edge.single().getLong("seq") }
            assertFalse("Unreachable title is still scrolling", after.any { it.optString("event") == "list_anchor_correction" })
            val last = after.last { it.optString("event") == "chat_tail_follow_draw" }
            assertTrue(last.toString(), last.optString("status") == "FAILED" && last.optBoolean("follow") &&
                last.optBoolean("can_follow") && !last.optBoolean("disclosure_owns_anchor") &&
                last.optBoolean("visible") && !last.optBoolean("outer_can_scroll"))
        } finally {
            lease.close()
            ui.mainClock.autoAdvance = true
            File(folder, "boundary.jsonl").bufferedWriter().use { out -> rows.forEach { out.appendLine(it.toString()) } }
        }
    }

    fun testReturnEvidenceSurvivesFrameRotationAndResetsOnClear() {
        val dir = java.nio.file.Files.createTempDirectory(activity.cacheDir.toPath(), "return-log").toFile()
        val log = FramePerformanceLog(dir, 2048L)
        fun row(name: String) = JSONObject().put("kind", "chat_geometry").put("event", name)
        fun ink(n: Int) = row("reply_text_draw").put("draw_source", 101L).put("visible_chars", n)
        try {
            log.setEnabled(true)
            val epoch = checkNotNull(log.captureEpoch())
            log.appendRows(epoch, listOf(row("reply_activity_return"), row("workflow_reopen_snapshot"),
                row("workflow_reopen_section"), ink(14), ink(15), ink(15), ink(0),
                row("workflow_node_animation_start").put("repeat", true),
                row("disclosure_finish").put("phase", "tail_edge")) + List(160) { row("reply_running_body") })
            val exported = log.export()
            val events = exported.getJSONArray("reply_return")
            assertEquals(events.toString(), 7, events.length())
            assertEquals("reply_activity_return", events.getJSONObject(0).getString("event"))
            assertEquals(14, events.getJSONObject(3).getInt("visible_chars"))
            assertEquals(0, events.getJSONObject(4).getInt("visible_chars"))
            assertTrue(events.getJSONObject(5).getBoolean("repeat"))
            assertEquals("tail_edge", events.getJSONObject(6).getString("phase"))
            log.clear()
            log.append(epoch, row("workflow_reopen_snapshot"))
            log.append(checkNotNull(log.captureEpoch()), ink(1))
            assertEquals(0, log.export().getJSONArray("reply_return").length())
        } finally {
            log.setEnabled(false)
            dir.deleteRecursively()
        }
    }
}
