package app.daiyu.android.ui.screens.chat.conversation

import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicText
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import app.daiyu.android.WiredActivityTestCase
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.diagnostics.ChatGeometryTrace
import app.daiyu.android.domain.ConversationId
import app.daiyu.android.domain.RunStatus
import app.daiyu.android.ui.app.AgentAppTheme
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import org.json.JSONObject

class OuterReplyDragTest : WiredActivityTestCase() {
    fun testGutterDragAfterInnerTravelPreservesPaintedOrigin() {
        val rows = listOf(ChatTurnUi.User("ask", "上一条消息：查看检查结果"),
            ChatTurnUi.Assistant("live", status = RunStatus.RUNNING))
        val draws = CopyOnWriteArrayList<JSONObject>()
        val lease = ChatGeometryTrace.observe {
            if (it.optString("event") == "chat_list_draw" && it.optBoolean("drawing") &&
                it.optInt("total_layout_items") == 2 && !it.isNull("tail_offset_px")) draws.add(it)
        }
        try {
            mainThread { activity.setContent {
                AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    Box(Modifier.size(320.dp, 420.dp).background(Color.White)) {
                        ChatPageHost(ConversationId("outer-drag")) { _, ready ->
                            ChatMessageList(rows, ChatScreenActions(), scrollRequest = ChatScrollRequest(1L,
                                allowPendingProjection = true, bottomAlignRecentWindow = true),
                                composerBottomInset = 42.dp, onPresentationReady = ready, turnExtras = {
                                    repeat(22) { n ->
                                        Box(Modifier.fillMaxWidth().height(39.dp).background(
                                            if (n % 2 == 0) Color(0xffeeeafa) else Color.White).padding(6.dp)) {
                                            BasicText("检查项 ${n + 1}       工作流程与表格结果")
                                        }
                                    }
                                })
                        }
                    }
                }
            } }
            ui.waitUntil(10_000) { draws.any { it.optBoolean("tail_bounded") && it.optDouble("tail_inner_scroll_px") > 0 } }
            ui.waitForIdle()
            val list = ui.onNodeWithTag("chat-messages", useUnmergedTree = true)
            val h = list.fetchSemanticsNode().boundsInRoot.height
            val dir = File(activity.getExternalFilesDir(null), "visual-diagnostics/outer-drag").apply { mkdirs() }
            fun save(name: String) {
                val image = list.captureToImage().asAndroidBitmap()
                File(dir, "$name.png").outputStream().use { image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
            }
            fun drag(gutter: Boolean) {
                list.performTouchInput {
                    down(Offset(if (gutter) 1f else center.x, h * .22f))
                    repeat(7) { moveBy(Offset(0f, h * .065f), delayMillis = 24L) }
                    advanceEventTime(200L); up()
                }
                ui.waitForIdle()
            }
            fun origin(j: JSONObject) = j.getDouble("tail_offset_px") + j.getDouble("tail_viewport_offset_px") -
                j.getDouble("tail_inner_scroll_px")
            drag(false)
            val before = draws.last()
            save("before")
            assertTrue(before.toString(), before.getBoolean("tail_bounded") &&
                before.getDouble("tail_viewport_offset_px") - before.getDouble("tail_inner_scroll_px") > h * .25)
            val start = draws.size
            drag(true)
            save("after")
            val frames = draws.drop(start)
            File(dir, "positions.txt").writeText(draws.joinToString("\n") { it.toString() })
            assertTrue("outer takeover missing: ${frames.lastOrNull()}", frames.any { !it.getBoolean("tail_bounded") })
            val travel = origin(frames.last()) - origin(before)
            assertTrue("travel=$travel height=$h", travel in h * .25..h * .50)
            for (frame in frames) assertTrue(frame.toString(), origin(frame) - origin(before) in -2.0..(h * .50))
        } finally { lease.close() }
    }
}
