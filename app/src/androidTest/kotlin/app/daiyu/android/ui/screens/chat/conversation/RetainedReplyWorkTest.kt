package app.daiyu.android.ui.screens.chat.conversation

import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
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
            "paintGate", "paintInstall", "newBody", "newInput", "newReceipt", "newBinding", "newScope", "newFlags", "sameBody")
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
}
