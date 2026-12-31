package app.daiyu.android.model.generation

import app.daiyu.android.storage.ConversationModelBinding
import app.daiyu.android.storage.ModelSettings
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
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
    private var reservation: Reservation? = null
    private class Reservation(val binding: ConversationModelBinding, val account: String, val option: MediaOption)

    class Ticket(val id: String, val binding: ConversationModelBinding, val account: String,
        val option: MediaOption, val status: String, val acceptedAt: Long = System.currentTimeMillis()) {
        fun verify(settings: ModelSettings) {
            require(StVideoSpec.applies(settings) && account == accountKey(settings))
        }
        fun sameJob(other: Ticket) = id == other.id && account == other.account && binding == other.binding && option == other.option
        override fun toString() = "VideoTask(<private>)"
    }
    fun read(): Ticket? = synchronized(lock) {
        unsaved[file]?.let { return it }
        if (!file.exists()) return null
        require(file.length() in 1..8192)
        val data = JSONObject(file.readText())
        require(data.getString("owner") == key)
        val option = data.getJSONObject("choice")
        Ticket(StVideoApi.checkedId(data.opt("id")),
            ConversationModelBinding(data.getString("slot"), data.getString("modelKey")),
            data.getString("account"), MediaOption(option.getString("ratio"), option.getString("resolution"),
                option.getInt("duration")), data.getString("status").also { require(it in statuses) },
            data.optLong("acceptedAt", file.lastModified()).coerceIn(1, System.currentTimeMillis()))
    }

    /** Reserve this turn before even the first upload. Only the creator can submit. An interrupted or
     * ambiguous POST leaves a marker that cannot be interpreted as either a new turn or a task ID. */
    fun begin(binding: ConversationModelBinding, settings: ModelSettings, option: MediaOption): Ticket? = synchronized(lock) {
        require(StVideoSpec.applies(settings))
        read()?.let { prior ->
            prior.verify(settings)
            require(prior.binding == binding && prior.option == option)
            return prior
        }
        check(dir.isDirectory || dir.mkdirs() || dir.isDirectory)
        check(file.createNewFile())
        FileOutputStream(file).use { stream ->
            stream.write(JSONObject().put("owner", key).put("status", "submitting").toString().toByteArray())
            stream.fd.sync()
        }
        reservation = Reservation(binding, accountKey(settings), option)
        null
    }

    fun accepted(id: String): Ticket = synchronized(lock) {
        val r = checkNotNull(reservation)
        reservation = null
        Ticket(StVideoApi.checkedId(id), r.binding, r.account, r.option, "pending").also(::save)
    }

    fun memoryOnly() = synchronized(lock) { file in unsaved }

    private fun save(t: Ticket) {
        require(t.status in statuses)
        val encoded = JSONObject().put("owner", key).put("id", StVideoApi.checkedId(t.id))
            .put("slot", t.binding.providerSlotId).put("modelKey", t.binding.localModelIdentity)
            .put("account", t.account).put("acceptedAt", t.acceptedAt).put("choice", t.option.encode()).put("status", t.status).toString().toByteArray()
        require(encoded.size <= 8192)
        try {
            val tmp = File.createTempFile("receipt-", ".part", dir)
            try {
                FileOutputStream(tmp).use { it.write(encoded); it.fd.sync() }
                Files.move(tmp.toPath(), file.toPath(), ATOMIC_MOVE)
                unsaved.remove(file)
            } finally { tmp.delete() }
        } catch (_: IOException) {
            // Keep a bounded, process-only receipt if storage failed AFTER acceptance. Retry only
            // local persistence on the next follow, never the POST. The marker still fences restart.
            unsaved[file] = t
            if (unsaved.size > 16) unsaved.remove(unsaved.keys.first())
        }
    }

    /** No submission capability here. Unknown status, failed query or timeout leaves the same ticket. */
    fun follow(api: StVideoApi, ticket: Ticket, waitFirst: Boolean, pause: () -> Unit = api::pause,
        progress: (String) -> Unit = {}): String {
        api.verify(ticket)
        val original = synchronized(lock) {
            val current = checkNotNull(read())
            require(current.sameJob(ticket))
            if (file in unsaved) save(current)
            current
        }
        if (original.status != "pending") return original.status
        repeat(80) { index ->
            if (waitFirst || index > 0) pause()
            val state = api.query(ticket.id)
            if (!state.waiting) {
                synchronized(lock) {
                    val current = checkNotNull(read())
                    check(current.sameJob(ticket))
                    if (current.status == "pending") save(Ticket(current.id, current.binding, current.account, current.option, state.status, current.acceptedAt))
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
        private val unsaved = linkedMapOf<File, Ticket>()
        private val statuses = setOf("pending", "completed", "failed")
        private fun digest(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).toHexString()
        private fun accountKey(s: ModelSettings) = digest(listOf(s.endpoint.trimEnd('/'), s.model, s.apiKey,
            s.customHeaders.encode()).joinToString("\u0000"))
    }
}
