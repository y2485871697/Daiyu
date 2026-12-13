package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.daiyu.android.WiredActivityTestCase
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.diagnostics.ChatGeometryTrace
import app.daiyu.android.domain.RunStatus
import app.daiyu.android.ui.app.AgentAppTheme
import kotlin.math.roundToInt
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList

/** Replays background output in the same conversation, without changing production scroll policy. */
class ChatForegroundRecoveryDiagnosticTest : WiredActivityTestCase() {
    override val requiresWindowDraw: Boolean = true

    fun testReturningToMountedRunningReply() = captureReturn(remount = false)

    fun testReturningToRemountedRunningReply() = captureReturn(remount = true)

    private fun captureReturn(remount: Boolean) {
        val conversation = "foreground-recovery"
        val owner = object : LifecycleOwner {
            val registry = LifecycleRegistry(this)
            override val lifecycle: Lifecycle get() = registry
        }
        fun text(index: Int, count: Int) = MessageContentUi.Text("body-$index",
            (1..count).joinToString("\n\n") { "第 ${it} 段。后台收到的正文 **强调**，返回时不应重播已接收的文字。" })
        fun tools(section: Int, count: Int) = (1..count).map { index ->
            MessageContentUi.Tool(WorkStepUi("tool-$section-$index", "步骤 $index", "", WorkStepState.OK))
        }
        val before = tools(0, 4) + text(0, 3) + tools(1, 10) + text(1, 14)
        val background = tools(2, 12) + text(2, 6) + tools(3, 5)
        val source = mutableStateOf(ChatTurnUi.Assistant("running-tail", status = RunStatus.RUNNING,
            isStreaming = true, content = before))
        val hostGeneration = mutableIntStateOf(0)
        val history = listOf(ChatTurnUi.User("earlier-user", "前一条问题"),
            ChatTurnUi.Assistant("earlier-reply", status = RunStatus.COMPLETED,
                finalText = "之前的答复。\n\n".repeat(26)),
            ChatTurnUi.User("latest-user", "回前台时观察这个气泡"))
        val retention = ChatReplyPresentationRetention()
        val rows = CopyOnWriteArrayList<JSONObject>()
        val events = setOf("chat_list_draw", "resume_follow_end", "follow", "chat_tail_edge_handoff")
        ChatGeometryTrace.observe { if (it.optString("event") in events) rows += it }.use {
            mainThread {
                owner.registry.currentState = Lifecycle.State.RESUMED
                activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) {
                    AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                        CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                            key(hostGeneration.intValue) {
                                val running = source.value
                                val state = ChatScreenState(conversation, conversationKey = conversation,
                                    turns = history + running, composer = ComposerUi(phase = ComposerPhase.RUNNING,
                                        controlOwnerKey = running.listKey), scrollRequest = ChatScrollRequest(1))
                                DaiyuChatScreen(state, ChatScreenActions(readBackgroundReply = { requested ->
                                    source.value.takeIf { it.listKey == requested }
                                }), presentationRetention = retention)
                            }
                        }
                    }
                }
            }
            fun tailDraw(row: JSONObject) = row.optString("event") == "chat_list_draw" &&
                row.optBoolean("drawing") && row.optBoolean("presentation_active") &&
                row.optInt("total_layout_items") == 4 && row.optInt("tail_measured_px", 0) > 0 &&
                !row.isNull("list_top_px")
            fun advances(row: JSONObject) = row.getLong("seq")
            fun tailTop(row: JSONObject) = row.getDouble("list_top_px") + row.getInt("tail_offset_px")
            fun measured(row: JSONObject) = row.getInt("tail_measured_px")
            fun sameViewport(a: JSONObject, b: JSONObject) =
                a.optInt("list_height_px") == b.optInt("list_height_px") &&
                    a.optInt("viewport_start_px") == b.optInt("viewport_start_px") &&
                    a.optDouble("list_top_px") == b.optDouble("list_top_px")
            fun followMode(row: JSONObject) = when {
                row.optBoolean("alignment") -> "alignment"
                row.optBoolean("overflow") -> "document-overflow"
                else -> "paced"
            }
            ui.waitUntil(12_000) { rows.any { tailDraw(it) && it.optInt("tail_content_count") == before.size } }
            val returnedSize = before.size + background.size
            val (prior, returnSeq) = try {
                ui.mainClock.autoAdvance = false
                ui.mainClock.advanceTimeByFrame()
                awaitNativeWindowDraw(activity.window.decorView)
                val prior = ui.runOnUiThread {
                    val last = rows.last { tailDraw(it) && it.optInt("tail_content_count") == before.size }
                    owner.registry.currentState = Lifecycle.State.CREATED
                    last
                }
                mainThread { source.value = source.value.copy(content = before + background) }
                ui.mainClock.advanceTimeBy(480)
                ui.waitForIdle()
                val returnSeq = ui.runOnUiThread {
                    val boundary = advances(rows.last())
                    // No new model events or user input follow this lifecycle event.
                    if (remount) hostGeneration.intValue++
                    owner.registry.currentState = Lifecycle.State.RESUMED
                    boundary
                }
                repeat(45) {
                    ui.mainClock.advanceTimeByFrame()
                    awaitNativeWindowDraw(activity.window.decorView)
                }
                prior to returnSeq
            } finally {
                ui.mainClock.autoAdvance = true
            }
            val returned = rows.toList().filter { advances(it) > returnSeq }
            // Include a stale first draw if the source count hasn't caught up yet. The old
            // filter hid that frame and couldn't distinguish resume movement from later growth.
            val frames = returned.filter(::tailDraw)
            val first = frames.firstOrNull()
                ?: throw AssertionError("Missing a positioned return draw: ${returned.takeLast(6)}")
            assertTrue("Missing the background output after return: ${returned.takeLast(6)}",
                frames.any { it.optInt("tail_content_count") == returnedSize })
            val follows = returned.filter { it.optString("event") == "follow" && it.optDouble("consumed", 0.0) > 0 }
            val sameViewportFrames = frames.filter { sameViewport(prior, it) }
            val growth = sameViewportFrames.zipWithNext().filter { (a, b) -> measured(b) > measured(a) }
            val paced = follows.filter { followMode(it) == "paced" }
            val pacedUpward = sameViewportFrames.zipWithNext().mapNotNull { (a, b) ->
                if (measured(a) != measured(b) || growth.none { (_, grown) -> advances(grown) <= advances(a) } ||
                    paced.none { advances(it) > advances(a) && advances(it) < advances(b) }) null
                else (tailTop(a) - tailTop(b)).roundToInt().coerceAtLeast(0)
            }.sum()
            val reproduced = pacedUpward >= 8 && paced.any { it.optDouble("distance", 0.0) >= 24.0 }
            val mode = if (remount) "remount" else "retained"
            android.util.Log.i("DaiyuForegroundRecovery", "mode=$mode result=${if (reproduced) "reproduced" else "not_observed"} " +
                "before_px=${measured(prior)} first_px=${measured(first)} draws=${frames.size} " +
                "first_delta_y_px=${(tailTop(first) - tailTop(prior)).roundToInt()} same_viewport=${sameViewport(prior, first)} " +
                "growth_px=${growth.maxOfOrNull { (a, b) -> measured(b) - measured(a) }} paced_upward_px=$pacedUpward " +
                "follow_modes=${follows.groupingBy(::followMode).eachCount()} " +
                "restore_end=${returned.filter { it.optString("event") == "resume_follow_end" }.joinToString(",") { it.optString("reason") }}")
            (listOf(prior) + frames.take(16)).forEach { row ->
                android.util.Log.i("DaiyuForegroundRecovery", "mode=$mode draw seq=${advances(row)} " +
                    "phase=${if (row === prior) "before" else "returned"} " +
                    "first=${row.optInt("first_index")}:${row.optInt("first_offset_px")} " +
                    "tail=${row.getInt("tail_offset_px")}:${measured(row)} inner=${row.optDouble("tail_inner_scroll_px")} " +
                    "viewport=${row.optDouble("list_top_px")}:${row.optInt("list_height_px")} " +
                    "sources=${row.optInt("tail_content_count")} epoch=${row.optInt("resume_epoch")} " +
                    "pending=${row.optBoolean("resume_pending")} projected=${row.optBoolean("tail_projected")}")
            }
            returned.filter { it.optString("event") != "chat_list_draw" }.take(16).forEach { row ->
                val detail = when (row.optString("event")) {
                    "follow" -> "${followMode(row)} distance=${row.optDouble("distance")} consumed=${row.optDouble("consumed")}"
                    "resume_follow_end" -> "reason=${row.optString("reason")}"
                    else -> "row=${row.optInt("row_origin_before_px")}→${row.optInt("row_origin_after_px")} touch=${row.optInt("touch_epoch")}"
                }
                android.util.Log.i("DaiyuForegroundRecovery", "mode=$mode seq=${advances(row)} ${row.optString("event")} $detail")
            }
            assertEquals("Fixture should not open any provider request", 0, fixture.opens.get())
        }
    }
}
