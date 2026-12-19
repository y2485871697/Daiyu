package app.daiyu.android.model

import app.daiyu.android.domain.*
import org.json.JSONObject
import org.junit.Test

class ChatStreamPlaceholderTest {
    private fun frame(delta: String, reason: String) =
        """data: {"id":"same","choices":[{"index":0,"delta":$delta,"finish_reason":$reason}]}""" + "\n\n"
    private val done = "data: [DONE]\n\n"
    private val partial = frame("""{"role":"assistant","refusal":"","content":"","function_call":null,"tool_calls":[]}""", "\"\"") +
        frame("""{"refusal":"","content":"OK","tool_calls":[]}""", "\"\"")
    private val end = frame("""{"role":"assistant","content":"","refusal":"","function_call":{"name":"","arguments":""},"tool_calls":[]}""", "\"stop\"")
    private fun read(body: String, events: MutableList<ModelEvent>): JSONObject =
        NativeCompletionStream.read(ProviderProtocol.CHAT_COMPLETIONS, body.reader().buffered(), { false }, events::add)

    @Test fun emptyFieldsDoNotEndTheStream() {
        val events = mutableListOf<ModelEvent>()
        val row = read(partial + end + done, events)
        check(row.getString("content") == "OK")
        check(events.filterIsInstance<ModelEvent.TextFinal>().single().text == "OK")
        check(events.none { it is ModelEvent.ToolReady })
    }

    @Test fun realRefusalLegacyCallAndInterruptedStreamsStillFail() {
        val invalid = listOf(
            partial + done, partial + end, partial + frame("{}", "\"length\"") + done,
            partial + frame("{}", "\"other\"") + done, partial + frame("{}", "42") + done,
            partial + frame("""{"refusal":"denied"}""", "\"stop\"") + done,
            partial + frame("""{"function_call":{"name":"act","arguments":""}}""", "\"stop\"") + done,
            partial + frame("""{"function_call":{"name":"","arguments":"{}"}}""", "\"stop\"") + done,
            partial + frame("""{"function_call":{"name":"","arguments":"","extra":1}}""", "\"stop\"") + done
        )
        for (stream in invalid) {
            val events = mutableListOf<ModelEvent>()
            try { read(stream, events); error("Invalid stream accepted") }
            catch (failure: ModelRequestException) {
                check(failure.failure == ModelFailure.INCOMPLETE || failure.failure == ModelFailure.PROTOCOL)
            }
            check(events.none { it is ModelEvent.TextFinal || it is ModelEvent.ToolReady })
        }
    }

    @Test fun toolsNeedTheirOwnFinishAndDone() {
        val tool = frame("""{"refusal":"","tool_calls":[{"index":0,"id":"call","type":"function","function":{"name":"lookup","arguments":"{}"}}]}""", "\"\"")
        val events = mutableListOf<ModelEvent>()
        read(tool + frame("{}", "\"tool_calls\"") + done, events)
        check(events.filterIsInstance<ModelEvent.ToolReady>().single().invocation.id.value == "call")
        for (stream in listOf(tool + done, tool + end + done, tool + frame("{}", "\"tool_calls\""))) {
            events.clear()
            try { read(stream, events); error("Unconfirmed tool accepted") } catch (_: ModelRequestException) {}
            check(events.none { it is ModelEvent.ToolReady })
        }
    }

    companion object {
        // Standalone ART entry for running the signed test APK without replacing the active app.
        @JvmStatic fun main(args: Array<String>) {
            ChatStreamPlaceholderTest().apply {
                emptyFieldsDoNotEndTheStream()
                realRefusalLegacyCallAndInterruptedStreamsStillFail()
                toolsNeedTheirOwnFinishAndDone()
            }
            println("ChatStreamPlaceholderTest PASS (3/3)")
        }
    }
}
