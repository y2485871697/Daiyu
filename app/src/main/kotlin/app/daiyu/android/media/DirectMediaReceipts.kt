package app.daiyu.android.media

import android.content.Context
import android.os.Looper
import android.util.Base64
import app.daiyu.android.domain.Message
import app.daiyu.android.domain.RunStatus
import app.daiyu.android.references.MessageQuote
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Positive acknowledgements only. Neither paths, media, nor a capability to reopen them is stored. */
internal object DirectMediaReceipts {
    private const val STORE = "direct-media-receipts-v1"
    private val lock = Any()
    private val changes = MutableStateFlow(0L)
    private val confirmed = ConcurrentHashMap<String, Long>()

    // Same logical user as ChatTurnMapper, including supplements inside an assistant history owner.
    fun messageKey(user: Message): String =
        MessageQuote.turnKey(user.conversationId.value, user.runId.value, user.id.value, 0)

    fun videoKey(messageKey: String, conversation: String, message: String, id: String): String =
        digest("video", messageKey, conversation, message, id)

    fun fileKey(messageKey: String, serialized: String): String = digest("file", messageKey, serialized)

    private fun digest(vararg parts: String): String {
        val input = parts.joinToString("") { "${it.length}:$it" }
        val bytes = MessageDigest.getInstance("SHA-256").digest(input.toByteArray())
        return Base64.encodeToString(bytes, Base64.NO_WRAP or Base64.URL_SAFE)
    }

    /** The model normally calls on its worker. Repeated or partial confirmations are additive. */
    fun record(context: Context, user: Message, videoIds: Set<String>, fileReferences: Set<String>) {
        if (user.role != Message.USER_ROLE || user.status == RunStatus.FAILED) return
        val owner = messageKey(user)
        val keys = buildSet {
            for (id in videoIds) if (id.isNotBlank()) add(videoKey(owner, user.conversationId.value, user.id.value, id))
            for (reference in fileReferences) if ('\n' in reference) add(fileKey(owner, reference))
        }
        if (keys.isEmpty()) return
        val app = context.applicationContext
        if (Looper.myLooper() == Looper.getMainLooper()) {
            CoroutineScope(Dispatchers.IO).launch { save(app, keys) }
        } else save(app, keys)
    }

    private fun save(context: Context, keys: Set<String>): Unit = synchronized(lock) {
        // A storage failure must not turn a successful model request into a failed request.
        val prefs = runCatching { context.getSharedPreferences(STORE, Context.MODE_PRIVATE) }.getOrNull()
        val fresh = keys.filterNot { key ->
            confirmed.containsKey(key) || runCatching { prefs?.contains(key) == true }.getOrDefault(false)
        }
        if (fresh.isNotEmpty()) {
            val next = changes.value + 1
            fresh.forEach { confirmed[it] = next }
            changes.value = next
            runCatching {
                val editor = prefs?.edit() ?: return@runCatching
                fresh.forEach { editor.putBoolean(it, true) }
                editor.commit()
            }
        }
    }

    // UI samples the revision at mount, before dispatching IO. A concurrent new receipt can
    // therefore animate even if it won the race with a cold history lookup. Zero means history.
    val revision: Long get() = changes.value
    fun cached(key: String): Long? = confirmed[key]

    suspend fun await(context: Context, key: String): Long {
        val known = withContext(Dispatchers.IO) {
            synchronized(lock) {
                confirmed[key] ?: runCatching {
                    if (context.getSharedPreferences(STORE, Context.MODE_PRIVATE).contains(key)) {
                        confirmed[key] = 0L
                        0L
                    } else null
                }.getOrNull()
            }
        }
        return known ?: changes.mapNotNull { confirmed[key] }.first()
    }
}
