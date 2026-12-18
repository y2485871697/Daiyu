package app.daiyu.android

import app.daiyu.android.domain.*
import app.daiyu.android.domain.runtime.ExecutionPhase
import app.daiyu.android.domain.runtime.RunCheckpoint
import app.daiyu.android.domain.runtime.RunContextCheckpoint
import app.daiyu.android.storage.CheckpointJsonWriter
import app.daiyu.android.storage.RunCheckpointCodec
import app.daiyu.android.storage.RuntimeCheckpointReuse
import org.json.JSONObject

/** Run outside the timed intervals, on the same Android JSON and compression implementation. */
internal object ProjectedHistoryCheck {
    fun verify() {
        val cache = RuntimeCheckpointReuse().apply { enablePacking() }
        val writer = CheckpointJsonWriter(checkpointBuffers = cache)
        val reference = CheckpointJsonWriter(retainUtf8Fragments = false)
        val id = ConversationId("projection-test")
        val owner = Message(MessageId("current"), id, RunId("live"), Message.ASSISTANT_ROLE,
            emptyList(), RunStatus.RUNNING)
        val body = "界😃/\\\"\nABCDE".repeat(1200)
        val history = MutableList(32) { i ->
            Message(MessageId("m$i"), id, RunId("r$i"), Message.USER_ROLE,
                mutableListOf<MessageBlock>(MessageBlock.Text("t$i", "$i/$body")), RunStatus.COMPLETED)
        }
        val blocks = mutableListOf<MessageBlock>(MessageBlock.Text("first", "ABC"))
        history[0] = history[0].copy(blocks = blocks)
        val protocol = mutableListOf<String>()
        history[1] = history[1].copy(protocolItems = protocol)
        val pooled = "P".repeat(70000)
        val tail = owner.copy(status = RunStatus.COMPLETED, blocks = listOf(
            MessageBlock.Text("p1", pooled), MessageBlock.Text("p2", pooled)))
        var revision = 0L
        fun step(hit: Boolean, suffix: List<Message> = emptyList(), process: String = "lease") {
            val cp = RunCheckpoint(owner, history + suffix, ExecutionPhase.STREAMING, owner = "writer",
                revision = ++revision, context = RunContextCheckpoint())
            val plan = checkNotNull(cache.projectedHistory(cp, process))
            check(plan.reused == hit) { "projection_candidate_$revision" }
            val expected = RunCheckpointCodec.encodeUtf8(cp, reference)
            val raw = RunCheckpointCodec.encodeUtf8(cp, writer, projection = plan)
            check(raw.contentEquals(expected)) { "projection_bytes_$revision" }
            cache.committed(cp, process, raw, prefix = checkNotNull(plan.result))
            check(cache.expectedPayload(owner.id.value).contentEquals(expected)) { "projection_proof_$revision" }
        }
        step(false)
        step(true, listOf(tail)) // pooled tail must keep its original array index
        step(true)
        blocks[0] = MessageBlock.Text("first", "ACB")
        step(false)
        step(true)
        history[2] = history[2].copy(createdAt = 1234L)
        step(false)
        step(false, process = "other")
        step(true, process = "other")
        protocol.add("{}")
        val changed = RunCheckpoint(owner, history, ExecutionPhase.STREAMING, owner = "writer",
            revision = revision + 1, context = RunContextCheckpoint())
        check(!checkNotNull(cache.projectedHistory(changed, "other")).reused)
        protocol.clear()
        check(cache.projectedHistory(changed.copy(context = null), "other") == null)
        cache.clear()
        check(!checkNotNull(cache.projectedHistory(changed, "other")).reused)
        writer.clear(); reference.clear()
        android.util.Log.i("DaiyuDbReplay", JSONObject().put("stage", "projection_verified").put("count", 11).toString())
    }
}
