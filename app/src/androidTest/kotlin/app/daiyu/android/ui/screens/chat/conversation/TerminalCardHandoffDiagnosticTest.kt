package app.daiyu.android.ui.screens.chat.conversation

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import app.daiyu.android.WiredActivityTestCase
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.diagnostics.ChatGeometryTrace
import app.daiyu.android.domain.ConversationId
import app.daiyu.android.domain.Message
import app.daiyu.android.domain.MessageBlock
import app.daiyu.android.domain.MessageId
import app.daiyu.android.domain.RunId
import app.daiyu.android.domain.RunStatus
import app.daiyu.android.domain.ToolCallId
import app.daiyu.android.domain.ToolInvocation
import app.daiyu.android.domain.runtime.ExecutionPhase
import app.daiyu.android.domain.runtime.ExecutionState
import app.daiyu.android.domain.runtime.TerminalExecutionTarget
import app.daiyu.android.ui.RetainedToolOutcomes
import app.daiyu.android.ui.app.AgentAppTheme
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList

/** Offline diagnosis of the reported flash. No command is executed; only publish the three states. */
class TerminalCardHandoffDiagnosticTest : WiredActivityTestCase() {
    override val requiresWindowDraw: Boolean = true

    fun testDispatchClearedBeforeResultCanReproduceTheMissingCard() {
        val call = ToolInvocation(ToolCallId("tail"), "terminal_exec", "{}")
        val result = """{"ok":true,"backend":"linux:debian","uid":0,"guest_uid":0,"root":true,"exit_code":0,"state":"exited"}"""
        val prefix = (1..3).map { index ->
            MessageBlock.Tool(call.copy(id = ToolCallId("previous-$index")), result)
        }
        val unresolved = Message(MessageId("assistant"), ConversationId("conversation"), RunId("run"),
            Message.ASSISTANT_ROLE, prefix + MessageBlock.Tool(call, null), RunStatus.RUNNING)
        val completed = unresolved.copy(blocks = prefix + MessageBlock.Tool(call, result))
        val active = ExecutionState(phase = ExecutionPhase.TOOL_EXECUTING, activeToolCalls = setOf(call.id),
            terminalTargets = mapOf(call to TerminalExecutionTarget("linux:debian", uid = 0, guestUid = 0, root = true)))
        val cleared = active.copy(activeToolCalls = emptySet())
        fun project(message: Message, execution: ExecutionState): ChatTurnUi.Assistant {
            val turns = ChatTurnMapper.map(listOf(message), toolReceipt = { owner, block ->
                if (block.result != null) ToolReceiptUi(WorkStepState.OK)
                else RetainedToolOutcomes.pendingProjection(owner, block, execution)
            })
            return ChatTurnMapper.withStreamingOwner(turns, message, phase = execution.phase,
                terminalTargets = execution.terminalTargets).single() as ChatTurnUi.Assistant
        }
        val displayed = mutableStateOf(project(unresolved, active))
        val rows = CopyOnWriteArrayList<JSONObject>()
        ChatGeometryTrace.observe({ if (it.optString("event") == "workflow_terminal_tail") rows.add(it) }).use {
            mainThread {
                activity.setContent { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    CompositionLocalProvider(LocalWorkflowVisualScope provides remember { WorkflowVisualScope(baseline = true) }) {
                        Column(Modifier.safeDrawingPadding()) {
                            AssistantTurn(displayed.value, ChatScreenActions(), showIdentity = false, showActions = false)
                        }
                    }
                } }
            }
            val tail = ui.onNodeWithTag("tool-step:tail", useUnmergedTree = true)
            tail.assertIsDisplayed()
            assertEquals(4, rows.last().getInt("visible_terminal_count"))

            // Keep the exact message, invocation and resolved execution target. Only remove the
            // live dispatch marker, as the receipt-batch path does before applying tool results.
            mainThread { displayed.value = project(unresolved, cleared) }
            ui.waitForIdle()
            tail.assertDoesNotExist()
            ui.onNodeWithTag("tool-step:previous-3", useUnmergedTree = true).assertIsDisplayed()
            val gap = rows.last()
            assertEquals(4, gap.getInt("source_terminal_count"))
            assertEquals(3, gap.getInt("visible_terminal_count"))
            assertTrue(gap.getBoolean("has_target"))
            assertTrue(gap.getBoolean("awaiting_dispatch"))

            mainThread { displayed.value = project(completed, cleared) }
            tail.assertIsDisplayed()
            val final = rows.last()
            assertEquals("OK", final.getString("state"))
            val snapshots = rows.toList()
            assertEquals(listOf(4, 3, 4), snapshots.map { it.getInt("visible_terminal_count") })
            assertEquals(1, snapshots.map { it.getLong("row") }.distinct().size)
            assertEquals(1, snapshots.map { it.getLong("terminal") }.distinct().size)
            android.util.Log.i("DaiyuTerminalHandoff", "source=4/4/4 visible=4/3/4 same_terminal=true gap_has_target=true gap_awaiting_dispatch=true")
        }
    }
}
