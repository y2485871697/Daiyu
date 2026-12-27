package app.daiyu.android.ui.screens.chat.conversation

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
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

/** Production UI regression for the receipt handoff. No command is executed. */
class TerminalCardHandoffDiagnosticTest : WiredActivityTestCase() {
    override val requiresWindowDraw: Boolean = true

    fun testHistoryReadAndCommandHoldTheirPositionsUntilBatchReceipts() {
        val read = ToolInvocation(ToolCallId("history"), "read_compacted_history", "{}")
        val command = ToolInvocation(ToolCallId("command"), "terminal_exec", "{}")
        val next = read.copy(id = ToolCallId("queued"))
        val live = Message(MessageId("assistant"), ConversationId("conversation"), RunId("run"),
            Message.ASSISTANT_ROLE, listOf(read, command, next).map { MessageBlock.Tool(it) }, RunStatus.RUNNING)
        val result = """{"ok":true,"backend":"linux:debian","uid":0,"guest_uid":0,"root":true,"exit_code":0,"state":"exited"}"""
        val returned = live.copy(blocks = listOf(MessageBlock.Tool(read, "{}"), MessageBlock.Tool(command, result),
            MessageBlock.Tool(next)))
        val active = ExecutionState(phase = ExecutionPhase.TOOL_EXECUTING, activeToolCalls = setOf(read.id, command.id),
            terminalTargets = mapOf(command to TerminalExecutionTarget("linux:debian", uid = 0, guestUid = 0, root = true)))
        val cleared = active.copy(activeToolCalls = emptySet())
        fun project(message: Message, execution: ExecutionState, previous: ChatTurnUi.Assistant? = null): ChatTurnUi.Assistant {
            val mapped = ChatTurnMapper.map(listOf(message), toolReceipt = { owner, block ->
                if (block.result != null) ToolReceiptUi(WorkStepState.OK)
                else RetainedToolOutcomes.pendingProjection(owner, block, execution)
            })
            return ChatTurnMapper.withStreamingOwner(mapped, message, phase = execution.phase,
                terminalTargets = execution.terminalTargets, previousTurns = listOfNotNull(previous)).single() as ChatTurnUi.Assistant
        }
        val displayed = mutableStateOf(project(live, active))
        mainThread {
            activity.setContent { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                CompositionLocalProvider(LocalWorkflowVisualScope provides remember { WorkflowVisualScope(baseline = true) }) {
                    Column(Modifier.safeDrawingPadding().testTag("handoff-workflow")) {
                        AssistantTurn(displayed.value, ChatScreenActions(), showIdentity = false, showActions = false)
                    }
                }
            } }
        }
        val directory = java.io.File(activity.getExternalFilesDir(null), "visual-diagnostics/tool-handoff").apply { mkdirs() }
        fun frame(name: String, status: String): List<androidx.compose.ui.geometry.Rect> {
            val bitmap = captureScreenNode(ui.onNodeWithTag("handoff-workflow", useUnmergedTree = true))
            java.io.File(directory, "$name.png").outputStream().use {
                check(bitmap.asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
            }
            val progress = if (status == "执行中") "已完成0步 · 执行中" else "已完成2步 · 待派发"
            ui.onNodeWithText(progress, useUnmergedTree = true).assertIsDisplayed()
            ui.onNodeWithTag("tool-step:queued", useUnmergedTree = true).assertDoesNotExist()
            return listOf("history", "command").map { id ->
                val header = ui.onNodeWithTag("tool-step-header:$id", useUnmergedTree = true)
                header.assertIsDisplayed().assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "$status · 已折叠"))
                header.fetchSemanticsNode().boundsInRoot
            }
        }
        val initial = frame("01-running", "执行中")
        assertTrue(initial.first().bottom <= initial.last().top)
        mainThread { displayed.value = project(live, cleared, displayed.value) }
        assertEquals(initial, frame("02-gap", "执行中"))
        mainThread { displayed.value = project(live, cleared, displayed.value) }
        assertEquals(initial, frame("03-gap-again", "执行中"))
        mainThread { displayed.value = project(returned, cleared, displayed.value) }
        assertEquals(initial, frame("04-returned", "成功"))
    }

    fun testAdmittedTerminalCardSurvivesDispatchClearedBeforeResult() {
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
        fun project(message: Message, execution: ExecutionState, previous: ChatTurnUi.Assistant? = null): ChatTurnUi.Assistant {
            val turns = ChatTurnMapper.map(listOf(message), toolReceipt = { owner, block ->
                if (block.result != null) ToolReceiptUi(WorkStepState.OK)
                else RetainedToolOutcomes.pendingProjection(owner, block, execution)
            })
            return ChatTurnMapper.withStreamingOwner(turns, message, phase = execution.phase,
                terminalTargets = execution.terminalTargets, previousTurns = listOfNotNull(previous)).single() as ChatTurnUi.Assistant
        }
        // A resolved target alone cannot admit this card or borrow admission from another run.
        val unrelated = project(unresolved.copy(runId = RunId("other-run")), active)
        val displayed = mutableStateOf(project(unresolved, cleared, unrelated))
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
            val header = ui.onNodeWithTag("tool-step-header:tail", useUnmergedTree = true)
            fun assertHeader(label: String) {
                header.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "$label · 已折叠"))
            }
            tail.assertDoesNotExist()
            assertEquals(3, rows.last().getInt("visible_terminal_count"))
            assertTrue(rows.last().getBoolean("awaiting_dispatch"))

            mainThread { displayed.value = project(unresolved, active, displayed.value) }
            tail.assertIsDisplayed()
            assertHeader("执行中")
            assertEquals(4, rows.last().getInt("visible_terminal_count"))

            // Clear the dispatch marker before publishing the result, as the receipt batch does.
            mainThread { displayed.value = project(unresolved, cleared, displayed.value) }
            tail.assertIsDisplayed()
            ui.onNodeWithTag("tool-step:previous-3", useUnmergedTree = true).assertIsDisplayed()
            assertHeader("执行中")
            val gap = rows.last()
            assertEquals(4, gap.getInt("source_terminal_count"))
            assertEquals(4, gap.getInt("visible_terminal_count"))
            assertTrue(gap.getBoolean("has_target"))
            assertEquals("PENDING", gap.getString("state"))
            assertEquals("RUNNING", gap.getString("activity"))

            // A second rebuild with no result must not forget the admitted slot.
            mainThread { displayed.value = project(unresolved, cleared, displayed.value) }
            tail.assertIsDisplayed()
            assertHeader("执行中")
            mainThread { displayed.value = project(completed, cleared, displayed.value) }
            tail.assertIsDisplayed()
            assertHeader("成功")
            val final = rows.last()
            assertEquals("OK", final.getString("state"))
            val snapshots = rows.toList()
            // The identical running tail produces no extra trace during handoff.
            assertEquals(listOf(3, 4, 4), snapshots.map { it.getInt("visible_terminal_count") })
            assertEquals(1, snapshots.map { it.getLong("row") }.distinct().size)
            assertEquals(1, snapshots.map { it.getLong("terminal") }.distinct().size)
            android.util.Log.i("DaiyuTerminalHandoff", "source=4/4/4 visible=4/4/4 same_terminal=true gap_state=PENDING gap_activity=RUNNING")
        }
    }
}
