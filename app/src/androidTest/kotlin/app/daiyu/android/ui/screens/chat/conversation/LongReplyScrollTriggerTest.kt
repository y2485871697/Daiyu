package app.daiyu.android.ui.screens.chat.conversation

import android.util.Log
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import app.daiyu.android.MarkdownBlock
import app.daiyu.android.MarkdownParser
import app.daiyu.android.WiredActivityTestCase
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.diagnostics.ScrollTextTiming
import app.daiyu.android.domain.RunStatus
import app.daiyu.android.ui.app.AgentAppTheme
import java.util.concurrent.atomic.AtomicReference

/** Attribution witness, not a frame-rate threshold on a shared emulator. All input is synthetic. */
class LongReplyScrollTriggerTest : WiredActivityTestCase() {
    override val requiresWindowDraw get() = true

    fun testLongReplyAppendDuringDetachedDrag() {
        val seed = (0 until 88).joinToString("\n\n") { "Stable **paragraph $it**: sample text in the longer reply." } +
            "\n\nEnd of seed"
        val source = mutableStateOf(seed)
        val parsedSource = AtomicReference("")
        val parser: (String) -> List<MarkdownBlock> = { value ->
            MarkdownParser.parse(value).also { parsedSource.set(value) }
        }
        val live = ChatTurnUi.Assistant("long-reply-witness", status = RunStatus.RUNNING, isStreaming = true)
        val playback = ReplyPlayback(ReplyPresentationControl(live.listKey, true), false)
        val history = (0 until 6).map { ChatTurnUi.Assistant("witness-history-$it", status = RunStatus.COMPLETED,
            finalText = "Earlier message $it") }
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                CompositionLocalProvider(LocalMarkdownParser provides parser) {
                    Box(Modifier.size(320.dp, 360.dp)) {
                        ChatMessageList(history + live.copy(finalText = source.value), ChatScreenActions(),
                            scrollRequest = ChatScrollRequest(1), replyPlayback = playback)
                    }
                }
            }
        } }
        val list = ui.onNodeWithTag("chat-messages")
        val rowTag = hasTestTag("chat-turn:${live.id}")
        val tail = ui.onNode(rowTag, useUnmergedTree = true)
        ui.waitUntil(15_000) { tail.isDisplayed() && ui.onNodeWithText("End of seed", useUnmergedTree = true).isDisplayed() }
        val priorTiming = ScrollTextTiming.active
        ui.mainClock.autoAdvance = false
        try {
            fun frames(count: Int) = repeat(count) { ui.mainClock.advanceTimeByFrame(); ui.waitForIdle() }
            fun append(marker: String) {
                val next = source.value + " $marker" + " sample".repeat(24)
                ui.runOnUiThread { source.value = next }
                ui.waitUntil(12_000) {
                    frames(1)
                    parsedSource.get() == next
                }
                frames(12)
                ui.waitUntil(8_000) {
                    frames(1)
                    ui.onAllNodes(hasText(marker, substring = true) and hasAnyAncestor(rowTag), useUnmergedTree = true)
                        .fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
                }
            }
            fun probe(phase: String, work: () -> Unit) {
                val timing = ScrollTextTiming()
                ui.runOnUiThread { ScrollTextTiming.active = timing }
                val start = System.nanoTime()
                try { work() } finally {
                    val capture = timing.sample(start, System.nanoTime())
                    Log.i("LongReplyScrollTrigger", "phase=$phase " +
                        "prepare_candidate_nextLine_measure_wordWrap_partial=${capture.totals.joinToString(",")} " +
                        "maxMeasure=${capture.longestMeasure} captureStillActive=${ScrollTextTiming.active === timing}")
                }
            }
            probe("append_only") { append("alpha-mark") }
            val anchor = ui.onNode(hasText("paragraph 85", substring = true), useUnmergedTree = true)
            val beforeDrag = anchor.fetchSemanticsNode().positionInRoot.y
            list.performTouchInput { down(Offset(width * .5f, height * .2f)) }
            probe("drag_only") {
                list.performTouchInput { moveTo(Offset(width * .5f, height * .43f), delayMillis = 32) }
                frames(4)
            }
            val afterDrag = anchor.fetchSemanticsNode().positionInRoot.y
            assertTrue("Pointer drag must move the long reply away from the bottom", afterDrag > beforeDrag + 1f)
            probe("drag_and_append") {
                list.performTouchInput { moveTo(Offset(width * .5f, height * .62f), delayMillis = 32) }
                append("beta-mark")
                list.performTouchInput {
                    moveTo(Offset(width * .5f, height * .78f), delayMillis = 32)
                    up()
                }
                frames(6)
            }
            assertTrue("Appends cannot pull the detached reader back to the reply end",
                anchor.fetchSemanticsNode().positionInRoot.y > beforeDrag + 1f)
            assertEquals(0, fixture.opens.get())
        } finally {
            ui.runOnUiThread { ScrollTextTiming.active = priorTiming }
            ui.mainClock.autoAdvance = true
        }
    }
}
