package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.domain.MessageBlock
import app.daiyu.android.domain.ToolCallId
import app.daiyu.android.domain.ToolInvocation
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TerminalToolTextTest {
    private fun tool(name: String, result: String?, args: String = "{}") =
        MessageBlock.Tool(ToolInvocation(ToolCallId("tool"), name, args), result)

    @Test fun previewAndCopyShareDecodedOutputForAllRegisteredTerminalVariants() {
        val raw = "\u001b[31m中文\u001b[m\r\n\tindented\r\n"
        val plain = "中文\n\tindented\n"
        val shapes = listOf(
            "terminal_exec" to JSONObject().put("stdout", raw).put("stdout_base64", "mirror"),
            "terminal_read" to JSONObject().put("stdout", raw).put("has_more", true),
            "terminal_job_start" to JSONObject().put("log", raw),
            "terminal_job_read" to JSONObject().put("data", JSONObject().put("logs", raw)),
            "terminal_pty_step" to JSONObject().put("stdout", raw),
            "terminal_pty_read" to JSONObject().put("stdout", raw),
            "shizuku_execute" to JSONObject().put("output", raw),
        )
        for ((name, json) in shapes) {
            val receipt = json.put("ok", true).toString()
            val block = tool(name, receipt)
            val card = ToolCardPresentations.presentForChat(name, block.invocation.arguments, block.result)
            val document = toolBodyLayout(card.category, card.details).documents.single()
            assertEquals(name, "终端输出", document.title)
            assertEquals(name, "中文\n\tindented", toolOutputPreview(document.text, tail = true).text)
            assertEquals(name, plain, copyableTerminalToolText(block))
            assertEquals(name, receipt, block.result)
        }
    }

    @Test fun terminalFormattingIsRemovedWithoutInterpretingLiteralEscapesOrDroppingText() {
        val input = "\u001b]0;title\u0007\u001b]8;;https://example.test\u001b\\link\u001b]8;;\u001b\\\r\n" +
            "\u001b(B\u009b?25h\u001b[2K\u001bPpayload\u001b\\\u001bOAprogress\rnext\r\n" +
            "literal [31m \\u001b[31m \\r\\n"
        val expected = "link\nprogress\nnext\nliteral [31m \\u001b[31m \\r\\n"
        assertEquals(expected, plainToolTerminalText(input))
        assertEquals(expected, copyableTerminalToolText(tool("terminal_exec", input)))
    }

    @Test fun terminalCopyUsesFullRecordedTextAndRedactsAfterRemovingAnsi() {
        val raw = "\u001b[31mfirst\u001b[m\r\n" + "middle\r\n".repeat(21_000) + "last\r\n"
        val receipt = JSONObject().put("ok", false).put("stdout", raw)
            .put("stderr", "to\u001b[31mken=private-value\u001b[m\r\n")
            .put("output", "ignored mirror").toString()
        val wanted = "first\n" + "middle\n".repeat(21_000) + "last\n\ntoken=[已隐藏]\n"
        assertEquals(wanted, copyableTerminalToolText(tool("terminal_exec", receipt)))
    }

    @Test fun terminalCopyDoesNotExposePrivateMalformedOrNonTextReceipts() {
        assertEquals("terminal_exec: 未完成", copyableTerminalToolText(tool("terminal_exec", null)))
        assertEquals("", copyableTerminalToolText(tool("terminal_exec", """{"ok":true,"stdout":""}""")))
        assertEquals("结果未获展示授权", copyableTerminalToolText(tool("terminal_read",
            """{"data":{"privacy_redacted":true,"stdout":"private"}}""")))
        assertEquals("终端回执无法解析，未展示原始数据", copyableTerminalToolText(tool("terminal_read", "{broken json")))
        assertEquals("已收到运行回执，未返回输出", copyableTerminalToolText(tool("terminal_read",
            """{"ok":true,"stdout_base64":"AQID"}""")))
        assertEquals("本次调用未完成", copyableTerminalToolText(tool("terminal_exec",
            """{"ok":false,"error":"not_authorized","stdout":""}""")))
        assertNull(copyableTerminalToolText(tool("read_text_file", """{"stdout":"ordinary field"}""")))
    }
}
