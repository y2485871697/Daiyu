package app.daiyu.android.storage

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import app.daiyu.android.domain.ConversationId
import app.daiyu.android.domain.runtime.ContextMeterCheckpoint
import app.daiyu.android.domain.runtime.RunCheckpoint
import app.daiyu.android.domain.runtime.UsageRequestSource
import app.daiyu.android.ui.model.CloudContextUsageUi
import app.daiyu.android.ui.model.ContextUsageModel
import app.daiyu.android.ui.model.acceptedContextInput
import org.json.JSONObject

/** 云端实际输入量沿用原展示口径；内部 Harness meter 不参与界面用量。 */
internal object CloudContextUsageStore {
    fun installSchema(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS context_ui_state(conversation_id TEXT PRIMARY KEY REFERENCES conversations(id) ON DELETE CASCADE,payload TEXT NOT NULL)")
    }
    private data class Receipt(val model: ContextUsageModel, val epoch: Long, val input: Long, val requestOwner: String, val requestId: String)
    private data class MeterReceipt(val model: ContextUsageModel, val value: app.daiyu.android.domain.runtime.ContextMeterCheckpoint)
    private data class State(val epoch: Long = 0, val run: String = "", val compactions: Int = 0,
        val blockedMainCount: Int = 0, val receipt: Receipt? = null, val meter: MeterReceipt? = null)

    fun read(db: SQLiteDatabase, conversation: ConversationId, model: ContextUsageModel): CloudContextUsageUi {
        val state = load(db, conversation)
        val receipt = state.receipt?.takeIf { it.epoch == state.epoch && model.accepts(it.model) }
        return CloudContextUsageUi(receipt?.input, model.windowTokens)
    }

    data class Start(val meter: ContextMeterCheckpoint? = null, val windowShrank: Boolean = false)

    fun start(db: SQLiteDatabase, conversation: ConversationId, model: ContextUsageModel?): Start {
        if (model == null) return Start()
        val state = load(db, conversation)
        return selectStart(model, state.receipt?.model?.windowTokens, state.meter?.model, state.meter?.value)
    }

    // A boundary checkpoint may already carry the smaller window. The last accepted receipt
    // still identifies the previous window until a new actual, compaction or edit replaces it.
    internal fun selectStart(model: ContextUsageModel, receiptWindow: Long?, meterModel: ContextUsageModel?,
        meter: ContextMeterCheckpoint?): Start {
        val target = model.windowTokens
        if (target != null && target > 0 && maxOf(receiptWindow ?: 0L, meterModel?.windowTokens ?: 0L) > target)
            return Start(windowShrank = true)
        return Start(meter?.takeIf { meterModel != null && model.accepts(meterModel) })
    }

    fun meter(db: SQLiteDatabase, conversation: ConversationId, model: ContextUsageModel?): ContextMeterCheckpoint? =
        start(db, conversation, model).meter

    /** Invoked only inside the same accepted checkpoint transaction. */
    fun record(db: SQLiteDatabase, checkpoint: RunCheckpoint, model: ContextUsageModel): Boolean {
        check(db.inTransaction())
        val conversation = checkpoint.message.conversationId
        val previous = load(db, conversation)
        val run = checkpoint.message.runId.value
        var next = if (previous.run == run) previous else previous.copy(run = run, compactions = 0, blockedMainCount = 0)
        val main = checkpoint.usage.filter { it.source == UsageRequestSource.MAIN }
        val admitted = checkpoint.usageRequests.ifEmpty { main.map { it.request } }
        val compactions = checkpoint.context?.compactions ?: 0
        if (compactions > next.compactions) {
            next = next.copy(epoch = Math.addExact(next.epoch, 1), compactions = compactions,
                blockedMainCount = admitted.size, receipt = null, meter = null)
        }
        if (admitted.size > next.blockedMainCount) {
            val request = admitted.last()
            val observation = main.lastOrNull { it.request.owner == request.owner && it.request.requestId == request.requestId }
            val input = observation?.snapshot?.let { acceptedContextInput(it, model.windowTokens) }
            if (input != null) next = next.copy(receipt = Receipt(model, next.epoch, input, request.owner, request.requestId))
        }
        next = next.copy(meter = checkpoint.context?.meter?.let { MeterReceipt(model, it) })
        if (next == previous) return false
        save(db, conversation, next)
        return true
    }

    /** History edits and a successfully published summary revoke the previous actual input. */
    fun invalidate(db: SQLiteDatabase, conversation: ConversationId) {
        check(db.inTransaction())
        val old = load(db, conversation)
        save(db, conversation, old.copy(epoch = Math.addExact(old.epoch, 1), receipt = null, meter = null))
    }

    private fun load(db: SQLiteDatabase, conversation: ConversationId): State {
        val raw = db.rawQuery("SELECT payload FROM context_ui_state WHERE conversation_id=?", arrayOf(conversation.value))
            .use { if (it.moveToFirst()) it.getString(0) else null } ?: return State()
        return try {
            val json = JSONObject(raw)
            require(json.getInt("version") in 1..2 && json.getString("source") in setOf("cloud_actual", "harness_meter") &&
                json.getString("conversation") == conversation.value)
            val epoch = json.getLong("epoch").also { require(it >= 0) }
            val receipt = if (json.isNull("receipt")) null else json.getJSONObject("receipt").let { r ->
                val model = ContextUsageModel(r.getString("provider"), r.getString("model"),
                    r.getLong("configuration"), if (r.isNull("window")) null else r.getLong("window"), r.getLong("registry"),
                    if (!r.has("identity") || r.isNull("identity")) null else r.getString("identity").also {
                        require(it.matches(Regex("[0-9a-f]{64}")))
                    })
                require(model.provider.isNotBlank() && model.model.isNotBlank() && model.configuration >= 0 &&
                    (model.windowTokens == null || model.windowTokens > 0))
                Receipt(model, r.getLong("epoch"), r.getLong("input"), r.getString("requestOwner"), r.getString("requestId")).also {
                    require(it.epoch == epoch && it.input >= 0 && it.requestOwner.isNotBlank() && it.requestId.isNotBlank())
                }
            }
            val meter = try { if (!json.has("meter") || json.isNull("meter")) null else json.getJSONObject("meter").let { item ->
                val model = ContextUsageModel(item.getString("provider"), item.getString("model"),
                    item.getLong("configuration"), if (item.isNull("window")) null else item.getLong("window"),
                    item.getLong("registry"), if (item.isNull("identity")) null else item.getString("identity"))
                MeterReceipt(model, RunCheckpointCodec.decodeMeter(item.getJSONObject("value")))
            } } catch (_: org.json.JSONException) { null }
            catch (_: IllegalArgumentException) { null }
            State(epoch, json.getString("run"), json.getInt("compactions").also { require(it >= 0) },
                json.getInt("blockedMainCount").also { require(it >= 0) }, receipt, meter)
        } catch (_: org.json.JSONException) { State() }
        catch (_: IllegalArgumentException) { State() }
    }

    private fun save(db: SQLiteDatabase, conversation: ConversationId, state: State) {
        val receipt = state.receipt?.let { r -> JSONObject().put("provider", r.model.provider)
            .put("model", r.model.model).put("configuration", r.model.configuration)
            .put("window", r.model.windowTokens ?: JSONObject.NULL).put("registry", r.model.registryRevision)
            .put("identity", r.model.receiptIdentity ?: JSONObject.NULL)
            .put("epoch", r.epoch).put("input", r.input).put("requestOwner", r.requestOwner).put("requestId", r.requestId) }
        val meter = state.meter?.let { m -> JSONObject().put("provider", m.model.provider).put("model", m.model.model)
            .put("configuration", m.model.configuration).put("window", m.model.windowTokens ?: JSONObject.NULL)
            .put("registry", m.model.registryRevision).put("identity", m.model.receiptIdentity ?: JSONObject.NULL)
            .put("value", RunCheckpointCodec.encodeMeter(m.value)) }
        val json = JSONObject().put("version", 2).put("source", "cloud_actual")
            .put("conversation", conversation.value).put("epoch", state.epoch).put("run", state.run)
            .put("compactions", state.compactions).put("blockedMainCount", state.blockedMainCount)
            .put("receipt", receipt ?: JSONObject.NULL).put("meter", meter ?: JSONObject.NULL)
        db.insertWithOnConflict("context_ui_state", null, ContentValues().apply {
            put("conversation_id", conversation.value); put("payload", json.toString())
        }, SQLiteDatabase.CONFLICT_REPLACE).also { check(it != -1L) }
    }
}
