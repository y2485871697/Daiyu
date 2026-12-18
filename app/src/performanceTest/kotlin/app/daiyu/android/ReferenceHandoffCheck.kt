package app.daiyu.android

import app.daiyu.android.context.SharedReceiptProtocol
import app.daiyu.android.domain.*
import app.daiyu.android.media.ScreenHistoryProjection
import app.daiyu.android.references.MessageQuote
import app.daiyu.android.references.MessageReferenceReader
import org.json.JSONObject

/** Outside the timed window. Exercise the actual reference gate and single-use handoff. */
internal object ReferenceHandoffCheck {
    fun verify() {
        val owner = ConversationId("ref-proof")
        val run = RunId("origin")
        val id = MessageId("tool")
        val output = "m".repeat(270000) + "界"
        val call = ToolInvocation(ToolCallId("receipt"), "screen", "{}")
        val blocks = listOf(MessageBlock.Tool(call, output))
        val wire = listOf("{}", JSONObject().put("output", output).toString())
        val source = SharedReceiptProtocol.compact(Message(id, owner, run, Message.ASSISTANT_ROLE,
            blocks, RunStatus.COMPLETED, protocolItems = wire,
            historySegments = listOf(MessageHistorySegment(id, Message.ASSISTANT_ROLE, blocks, wire))))
        check(source.protocolItems is SharedReceiptProtocol)
        val user = Message(MessageId("accepted"), owner, run, Message.USER_ROLE,
            listOf(MessageBlock.Text("body", "plain")), RunStatus.COMPLETED)
        val quote = MessageQuote("助手", "", extras = "t").located(MessageQuote.turnKey(owner.value, run.value, id.value, 0), 1)
        val citing = user.copy(blocks = listOf(MessageBlock.Text("body", quote.serialize())))
        val requested = mapOf("q" to (quote to citing))
        val plain = listOf(source, user)
        MessageReferenceReader.forRun(owner, plain) { error("unexpected_originals") }.use { reader ->
            val index = reader.baseline
            check(index.map { it.id } == plain.map { it.id } && index.last() == user)
            check((index.first().blocks.single() as MessageBlock.Tool).result == null && index.first().protocolItems.isEmpty())
            check(reader.bind(requested).isEmpty())
        }
        fun confirm(reader: MessageReferenceReader) = reader.use {
            check(it.bind(requested).getValue("q").content("tool", 0).let { text -> JSONObject(text).getString("result") } == output)
        }
        confirm(MessageReferenceReader.forRun(owner, listOf(source, citing)) { error("unexpected_originals") })
        val combined = user.copy(id = MessageId("combined"), role = Message.ASSISTANT_ROLE, blocks = emptyList(),
            historySegments = listOf(MessageHistorySegment(citing.id, citing.role, citing.blocks)))
        confirm(MessageReferenceReader.forRun(owner, listOf(source, combined)) { error("unexpected_originals") })
        confirm(MessageReferenceReader.forRun(owner, listOf(source)) { listOf(source, citing) })
        val pending = ScreenHistoryProjection.Pending(plain)
        check(pending.take() == ScreenHistoryProjection.messages(plain))
        check(runCatching { pending.take() }.exceptionOrNull() is IllegalStateException)
        check((source.blocks.single() as MessageBlock.Tool).result === output && source.protocolItems == wire)
        android.util.Log.i("DaiyuDbReplay", JSONObject().put("stage", "reference_handoff_verified").put("count", 6).toString())
    }
}
