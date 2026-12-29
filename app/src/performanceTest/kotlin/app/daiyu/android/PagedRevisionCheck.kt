package app.daiyu.android

import app.daiyu.android.domain.*
import app.daiyu.android.domain.context.ContextRevision
import app.daiyu.android.storage.ColdHistoryList
import app.daiyu.android.storage.ColdText
import app.daiyu.android.storage.ColdTextScratch
import app.daiyu.android.storage.PackedSqlBytes
import java.nio.ByteBuffer
import java.security.MessageDigest

/** Independent legacy field stream. Exercise the actual packed leaves on ART, not a
 * hand-written fake compressor or a comparison of two calls to the new traversal. */
internal fun verifyPagedRevision() {
    val id = MessageId("paged")
    val owner = ConversationId("owner")
    val run = RunId("r")
    val role = Message.ASSISTANT_ROLE
    val head = listOf(id.value, owner.value, run.value, role, RunStatus.COMPLETED.name, "null", "")
    fun legacy(fields: List<String>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val size = ByteBuffer.allocate(4)
        for (value in fields) {
            val bytes = value.toByteArray(Charsets.UTF_8)
            digest.update(size.putInt(0, bytes.size).array())
            digest.update(bytes)
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    val encoder = PackedSqlBytes.Encoder()
    val scratch = ColdTextScratch()
    val body = "a".repeat(8191) + "😃" + "中".repeat(ColdText.CHUNK - 8194) + "😃" +
        "\u0000\u007f\u0080\u07ff\u0800".repeat(8192)
    val samples = listOf("A\u0000B".repeat(60_000), body, "z".repeat(8191) + "\ud800" + "x".repeat(8193),
        "b".repeat(ColdText.CHUNK) + "\udc00" + "b".repeat(ColdText.MIN))
    for (value in samples) {
        val row = Message(id, owner, run, role, listOf(MessageBlock.Text("t", value)), RunStatus.COMPLETED)
        val packed = ColdHistoryList.pack(row, encoder, scratch)
        check(packed.blocks is ColdHistoryList<*>)
        val fields = head + listOf("1", "text", "t", value, "0")
        check(ContextRevision.digest(listOf(packed)) == legacy(fields))
    }
    val args = "a".repeat(ColdText.MIN + 1)
    val output = "a/\"\\\n\u0000😃".repeat(22_000)
    val wire = "{\"type\":\"function_call_output\",\"call_id\":\"call\",\"output\":\"" +
        "a\\/\\\"\\\\\\n\\u0000😃".repeat(22_000) + "\"}"
    val blocks = listOf(MessageBlock.Text("t", body),
        MessageBlock.Tool(ToolInvocation(ToolCallId("call"), "tool", args), output),
        MessageBlock.Tool(ToolInvocation(ToolCallId("empty"), "tool", args), ""),
        MessageBlock.Tool(ToolInvocation(ToolCallId("none"), "tool", args), null))
    val protocol = listOf(wire, args, "short")
    val segment = MessageHistorySegment(id, role, blocks, protocol,
        reportedReasoning = listOf(ReportedReasoning("step", "x")))
    val row = Message(id, owner, run, role, blocks, RunStatus.COMPLETED, null, protocol, listOf(segment))
    val packed = ColdHistoryList.pack(row, encoder, scratch)
    check((packed.protocolItems as ColdHistoryList<*>).linkedReceipts() == 1)
    val inner = listOf("4", "text", "t", body, "tool", "call", "tool", args, "result", output,
        "tool", "empty", "tool", args, "result", "", "tool", "none", "tool", args, "null", "", "3") + protocol
    val fields = head + inner + listOf("history_segments-v1", "1", id.value, role) + inner +
        listOf("reported_reasoning-v1", "1", "step", "x")
    val cuts = ContextRevision.prefixDigests(setOf(1, 2)) { sequenceOf(packed, packed) }
    check(cuts[1] == legacy(fields) && cuts[2] == legacy(fields + fields))
    check(packed == row)
    // A well-formed page must not call the whole-string getter. A malformed page must.
    for ((index, value) in samples.withIndex()) {
        val leaf = object : ContextRevision.PagedText(value) {
            override fun invoke(): String { check(index >= 2); return value }
            override fun emitRevision(sink: ContextRevision.PageSink) {
                check(index < 2); for (c in value) sink.put(c)
            }
        }
        val slots = object : HistoryLeafList<String>(listOf(leaf)) {}
        val sample = row.copy(blocks = emptyList(), historySegments = emptyList(), protocolItems = slots)
        check(ContextRevision.digest(sequenceOf(sample)) == legacy(head + listOf("0", "1", value)))
    }
    android.util.Log.i("DaiyuHistoryCheck", "paged_revision=1 wire=1 fallback=1 prefix=1")
}
