package app.daiyu.android.context

import app.daiyu.android.domain.*
import org.junit.Assert.*
import org.junit.Test

class TokenTailEstimateTest {
    private val row = Message(MessageId("u"), ConversationId("c"), RunId("r"), Message.USER_ROLE,
        listOf(MessageBlock.Text("body", "中文😀")), RunStatus.COMPLETED)

    @Test fun reductionRequiresStrictlyFewerUtf8BytesIncludingTheReplayFrame() {
        val input = CompressionInput(listOf(row), "revision")
        val framed = SummaryCheckpoint.frame("中😀")
        val summary = row.copy(blocks = listOf(MessageBlock.Text("summary", framed)))
        val size = framed.toByteArray(Charsets.UTF_8).size.toLong()
        assertEquals(10L, DaiyuCompaction.payloadBytes(input.originals))
        assertThrows(IllegalArgumentException::class.java) { input.requireReduction(size, summary) }
        assertThrows(IllegalArgumentException::class.java) { input.requireReduction(size - 1, summary) }
        input.requireReduction(size + 1, summary)
    }

    @Test fun replayGuardIncludesSystemToolsAndProtocolButReductionDoesNotDoubleCountMirrors() {
        val tool = ToolDefinition("read", "查看", "{}")
        val item = """{"type":"message"}"""
        val history = listOf(row.copy(protocolItems = listOf(item)))
        assertEquals(10L, DaiyuCompaction.payloadBytes(history))
        assertEquals(("system中文😀read查看{}" + item).toByteArray().size.toLong(),
            DaiyuCompaction.replayBytes(history, listOf(tool), "system"))
    }

    @Test fun payloadCountsToolAndMediaBytesWithoutReadingAssets() {
        val image = MessageImageReference(MessageImageOwner("c", "u"), "00000000-0000-0000-0000-000000000001",
            "image/png", 385198, "0".repeat(64), 1216, 2640)
        val call = MessageBlock.Tool(ToolInvocation(ToolCallId("c1"), "f", "{}"), "完成")
        assertEquals(385198L + 11, DaiyuCompaction.payloadBytes(listOf(
            row.copy(blocks = listOf(MessageBlock.Image(image))),
            row.copy(role = Message.ASSISTANT_ROLE, blocks = listOf(call)))))
    }
}
