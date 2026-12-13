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
        val events = setOf("chat_list_draw", "resume_follow_end", "follow", "restore", "workflow_reopen_snapshot")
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
            fun tailDraw(row: JSONObject, sources: Int) = row.optString("event") == "chat_list_draw" &&
                row.optBoolean("drawing") && row.optBoolean("presentation_active") &&
                row.optInt("total_layout_items") == 4 && row.optInt("tail_content_count") == sources &&
                row.optInt("tail_measured_px", 0) > 0
            ui.waitUntil(12_000) { rows.any { tailDraw(it, before.size) } }
            val prior = rows.last { tailDraw(it, before.size) }
            mainThread { owner.registry.currentState = Lifecycle.State.CREATED }
            mainThread { source.value = source.value.copy(content = before + background) }
            ui.mainClock.advanceTimeBy(480)
            ui.waitForIdle()
            val returnSeq = rows.last().getLong("seq")
            val returnedSize = before.size + background.size
            ui.mainClock.autoAdvance = false
            try {
                // Arm the observer before the lifecycle event. No new model events or user input follow it.
                ui.runOnUiThread {
                    if (remount) hostGeneration.intValue++
                    owner.registry.currentState = Lifecycle.State.RESUMED
                }
                repeat(45) {
                    ui.mainClock.advanceTimeByFrame()
                    awaitNativeWindowDraw(activity.window.decorView)
                }
            } finally {
                ui.mainClock.autoAdvance = true
            }
            val returned = rows.toList().filter { it.getLong("seq") > returnSeq }
            val frames = returned.filter { tailDraw(it, returnedSize) }.distinctBy {
                listOf(it.optInt("first_index"), it.optInt("first_offset_px"), it.getInt("tail_offset_px"),
                    it.getInt("tail_measured_px"), it.optInt("list_height_px"))
            }
            assertTrue("Missing a positioned draw for the same running reply after return: ${returned.takeLast(6)}", frames.isNotEmpty())
            val growth = frames.zipWithNext().firstOrNull { (a, b) ->
                a.optInt("list_height_px") == b.optInt("list_height_px") &&
                    b.getInt("tail_measured_px") > a.getInt("tail_measured_px")
            }
            val follow = growth?.let { (_, grown) -> returned.firstOrNull {
                it.getLong("seq") > grown.getLong("seq") && it.optString("event") == "follow" &&
                    !it.optBoolean("alignment") && it.optDouble("distance", 0.0) >= 24.0 &&
                    it.optDouble("consumed", 0.0) > 0.0
            } }
            val grown = growth?.second
            val upward = grown?.let { g -> frames.filter { it.getLong("seq") >= g.getLong("seq") &&
                it.getInt("tail_measured_px") == g.getInt("tail_measured_px") &&
                it.optInt("list_height_px") == g.optInt("list_height_px") }
                .maxOf { g.getInt("tail_offset_px") - it.getInt("tail_offset_px") } } ?: 0
            val reproduced = follow != null && upward >= 8
            val mode = if (remount) "remount" else "retained"
            android.util.Log.i("DaiyuForegroundRecovery", "mode=$mode result=${if (reproduced) "reproduced" else "not_observed"} " +
                "before_px=${prior.getInt("tail_measured_px")} draws=${frames.size} " +
                "growth_px=${growth?.let { (a, b) -> b.getInt("tail_measured_px") - a.getInt("tail_measured_px") }} " +
                "follow_px=${follow?.optDouble("distance")} upward_px=$upward " +
                "restore_end=${returned.filter { it.optString("event") == "resume_follow_end" }.joinToString(",") { it.optString("reason") }}")
            frames.take(16).forEach { row ->
                android.util.Log.i("DaiyuForegroundRecovery", "mode=$mode draw seq=${row.getLong("seq")} " +
                    "first=${row.optInt("first_index")}:${row.optInt("first_offset_px")} " +
                    "tail=${row.getInt("tail_offset_px")}:${row.getInt("tail_measured_px")} " +
                    "viewport=${row.optInt("list_height_px")} pending=${row.optBoolean("resume_pending")}")
            }
            assertEquals("Fixture should not open any provider request", 0, fixture.opens.get())
        }
    }
}
