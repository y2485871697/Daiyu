package app.daiyu.android.model.generation

import app.daiyu.android.storage.ConversationModelBinding
import app.daiyu.android.storage.ModelSettings
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.security.MessageDigest
import org.json.JSONObject

/** Private receipt, keyed by the persisted assistant turn. No prompt, API key, URL or source media.
 * A receipt can authorize GETs only, with a fresh read of the same saved connection and account. */
internal class StVideoTask(root: File, turn: String) {
    private val key = digest(turn)
    private val dir = File(root, "chat-video-tasks-v1")
    private val file = File(dir, key)
    class Ticket(val id: String, val binding: ConversationModelBinding, val account: String,
        val option: MediaOption, val status: String) {
        fun verify(settings: ModelSettings) {
            require(StVideoSpec.applies(settings) && account == accountKey(settings))
        }
        override fun toString() = "VideoTask(<private>)"
    }
    fun read(): Ticket? {
        if (!file.exists()) return null
        require(file.length() in 1..8192)
        val data = JSONObject(file.readText())
        require(data.getString("owner") == key)
        val option = data.getJSONObject("choice")
        return Ticket(StVideoApi.checkedId(data.opt("id")),
            ConversationModelBinding(data.getString("slot"), data.getString("modelKey")),
            data.getString("account"), MediaOption(option.getString("ratio"), option.getString("resolution"),
                option.getInt("duration")), data.getString("status").also { require(it in statuses) })
    }
    private fun save(t: Ticket, status: String) {
        require(status in statuses)
        val encoded = JSONObject().put("owner", key).put("id", StVideoApi.checkedId(t.id))
            .put("slot", t.binding.providerSlotId).put("modelKey", t.binding.localModelIdentity)
            .put("account", t.account).put("choice", t.option.encode()).put("status", status).toString().toByteArray()
        require(encoded.size <= 8192)
        check(dir.isDirectory || dir.mkdirs() || dir.isDirectory)
        val tmp = File.createTempFile("receipt-", ".part", dir)
        try {
            FileOutputStream(tmp).use { it.write(encoded); it.fd.sync() }
            Files.move(tmp.toPath(), file.toPath(), ATOMIC_MOVE)
        } finally { tmp.delete() }
    }
    fun accepted(id: String, binding: ConversationModelBinding, settings: ModelSettings, option: MediaOption): Ticket = synchronized(lock) {
        check(!file.exists())
        Ticket(id, binding, accountKey(settings), option, "pending").also { save(it, it.status) }
    }
    /** No submission capability here. Unknown status, failed query or timeout leaves the same ticket. */
    fun follow(api: StVideoApi, ticket: Ticket, waitFirst: Boolean, pause: () -> Unit = api::pause,
        progress: (String) -> Unit = {}): String {
        val original = checkNotNull(read())
        require(original.id == ticket.id && original.account == ticket.account)
        if (original.status != "pending") return original.status
        repeat(80) { index ->
            if (waitFirst || index > 0) pause()
            val state = api.query(ticket.id)
            if (!state.waiting) {
                synchronized(lock) {
                    val current = checkNotNull(read())
                    check(current.id == ticket.id && current.account == ticket.account)
                    if (current.status == "pending") save(current, state.status)
                    else check(current.status == state.status)
                }
                return state.status
            }
            progress(state.label)
        }
        return "pending"
    }
    companion object {
        private val lock = Any()
        private val statuses = setOf("pending", "completed", "failed")
        private fun digest(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).toHexString()
        private fun accountKey(s: ModelSettings) = digest(listOf(s.endpoint.trimEnd('/'), s.model, s.apiKey,
            s.customHeaders.encode()).joinToString("\u0000"))
    }
}
