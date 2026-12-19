package app.daiyu.android.context

import app.daiyu.android.domain.*
import app.daiyu.android.model.TerminalToolResultProjection
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class TokenTailBudgetTest {
    private fun message(id: String, text: String, role: String = "assistant", opaque: Boolean = false) =
        Message(MessageId(id), ConversationId("c"), RunId("r"), role,
            listOf(MessageBlock.Text(id, text)), RunStatus.COMPLETED,
            protocolItems = if (opaque) listOf(JSONObject().put("type", "reasoning")
                .put("encrypted_content", "opaque-$id").toString()) else emptyList())

    @Test fun completedHistoryHasNoMinimumTailEvenWithHugeAndOpaqueMessages() {
        val history = listOf(message("old", "old", opaque = true), message("user", "continue", "user"),
            message("large", "source".repeat(10000)), message("latest", "latest complete", opaque = true))
        val before = history.toList()
        for (window in listOf(1000L, 272000L, 1000000L)) {
            assertEquals(history.size, DaiyuCompaction.cut(history, window))
            assertEquals(history.size, DaiyuCompaction.cut(history, window, idle = true))
        }
        assertEquals(before, history)
    }

    @Test fun keepUnansweredRequestAndSupplementTogetherButNeverRecompressOnlyTheSummary() {
        val system = message("sys", "system", "system")
        val previous = message("summary-one", "", "user").copy(blocks = listOf(
            MessageBlock.Text("summary", SummaryCheckpoint.frame("prior", resume = true))))
        val open = listOf(message("current", "continue", "user"), message("extra", "important", "user"))
        val finished = message("answer", "source".repeat(10000), opaque = true)
        val prefix = listOf(system, previous)
        assertEquals(0, DaiyuCompaction.cut(prefix + open, 1000))
        assertEquals(0, DaiyuCompaction.cut(prefix, 1000))
        val all = prefix + finished + open
        assertEquals(open, all.drop(DaiyuCompaction.cut(all, 1000)))
        assertEquals(open, all.drop(DaiyuCompaction.cut(all, 1000, idle = true)))
    }

    @Test fun unfinishedToolAndItsLastCompleteProtocolSegmentAreNeverSplit() {
        val pending = message("pending", "").copy(blocks = listOf(
            MessageBlock.Tool(ToolInvocation(ToolCallId("waiting"), "terminal_exec", "{}"), null)))
        val history = listOf(message("old", "old", opaque = true), message("user", "continue", "user"),
            message("complete", "source".repeat(10000), opaque = true), pending)
        val cut = DaiyuCompaction.cut(history, 1000)
        assertEquals(3, cut)
        assertTrue(TokenTailCompression.isSafeCut(history, cut))
        assertFalse(TokenTailCompression.isSafeCut(history, history.size))
        assertNull((history.last().blocks.single() as MessageBlock.Tool).result)
    }

    @Test fun pendingToolAndLaterSupplementRemainCompleteWithoutRetainingUnrelatedCompletedCall() {
        val completeTool = MessageBlock.Tool(ToolInvocation(ToolCallId("done"), "read", "{}"), "result")
        val responses = listOf(
            JSONObject().put("type", "reasoning").put("encrypted_content", "opaque-signature").toString(),
            JSONObject().put("type", "function_call").put("call_id", "done").put("name", "read").put("arguments", "{}").toString(),
            JSONObject().put("type", "function_call_output").put("call_id", "done").put("output", "result").toString())
        val messages = listOf(
            JSONObject().put("role", "assistant").put("content", org.json.JSONArray()
                .put(JSONObject().put("type", "thinking").put("thinking", "reason").put("signature", "signed-reason"))
                .put(JSONObject().put("type", "tool_use").put("id", "done").put("name", "read").put("input", JSONObject()))).toString(),
            JSONObject().put("role", "user").put("content", org.json.JSONArray().put(JSONObject()
                .put("type", "tool_result").put("tool_use_id", "done").put("content", "result"))).toString())
        for (protocol in listOf(responses, messages)) {
            val complete = message("complete", "").copy(blocks = listOf(completeTool), protocolItems = protocol)
            val pending = message("pending", "").copy(blocks = listOf(
                MessageBlock.Tool(ToolInvocation(ToolCallId("waiting"), "terminal_exec", "{}"), null)))
            val supplement = message("supplement", "keep the entire supplement".repeat(3000), "user")
            val expected = listOf(complete, pending, supplement)
            for (prefix in listOf(emptyList(), listOf(message("old", "old", opaque = true), message("user", "continue", "user")))) {
                val history = prefix + expected
                for (idle in listOf(false, true)) {
                    val cut = DaiyuCompaction.cut(history, 1000, idle = idle)
                    assertEquals(prefix.size + 1, cut)
                    assertEquals(listOf(pending, supplement), history.drop(cut))
                    assertEquals(protocol, history[cut - 1].protocolItems)
                }
            }
        }
    }

    @Test fun terminalEstimatorUsesTheSameLosslessWireProjectionWithoutChangingReceipt() {
        val text = "源码\n".repeat(2000)
        val raw = JSONObject().put("stdout", text).put("stdout_base64",
            Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_8))).toString()
        val tool = MessageBlock.Tool(ToolInvocation(ToolCallId("call"), "terminal_exec", "{}"), raw)
        val original = message("terminal", "").copy(blocks = listOf(tool))
        val projected = original.copy(blocks = listOf(tool.copy(result = TerminalToolResultProjection.output("terminal_exec", raw))))
        assertEquals(TokenTailCompression.messageTokens(projected), TokenTailCompression.messageTokens(original))
        assertEquals(raw, (original.blocks.single() as MessageBlock.Tool).result)
    }

    @Test fun onlySystemInstructionsAreOutsideTheCompletedRegion() {
        val systems = listOf(message("system-one", "header one", "system"), message("system-two", "header two", "system"))
        assertEquals(0, DaiyuCompaction.cut(systems + message("latest", "latest", "user"), 1000))
        val history = systems + message("old", "old", "user") + message("latest", "latest", "assistant")
        assertEquals(history.size, DaiyuCompaction.cut(history, 1000))
        assertEquals(0, DaiyuCompaction.cut(history, null))
    }
}
