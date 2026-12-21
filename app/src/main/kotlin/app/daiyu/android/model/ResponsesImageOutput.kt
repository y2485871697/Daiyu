package app.daiyu.android.model

import app.daiyu.android.domain.ModelEvent
import app.daiyu.android.domain.ModelFailure
import app.daiyu.android.domain.ModelRequestException
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject

/** Hosted image calls are terminal media, never local tools, text deltas or replayable history. */
internal class ResponsesImageOutput(val hosted: Boolean, private val publish: ((ByteArray) -> String)?) {
    constructor(publish: ((ByteArray) -> String)?) : this(true, publish)

    companion object {
        const val TYPE = "image_generation_call"
        const val FRAME_LIMIT = 16 * 1024 * 1024 + 65536
        const val MAX_BYTES = 12 * 1024 * 1024
        const val LABEL = "生成的图片"
        private val gptImage = Regex("gpt[-_]image(?:[-_.:].+)?", RegexOption.IGNORE_CASE)

        // Match the actual GPT Image relay family, not any model that happens to mention images.
        fun applies(model: String) = gptImage.matches(model.substringAfterLast('/'))

        fun configure(request: JSONObject) {
            request.put("tools", JSONArray().put(JSONObject().put("type", "image_generation")))
            listOf("tool_choice", "parallel_tool_calls", "max_tool_calls").forEach(request::remove)
        }
    }

    private var done: JSONObject? = null
    private var conflicting = false
    private fun invalid(): Nothing = throw ModelRequestException(ModelFailure.PROTOCOL)

    fun remember(item: JSONObject) {
        if (done != null && (done?.opt("id") != item.opt("id") || done?.opt("result") != item.opt("result"))) {
            if (hosted) invalid()
            conflicting = true
            return
        }
        done = item
    }

    // Some relays return the completed item only in output_item.done. Never publish before
    // response.completed, and never persist the same result twice when both frames contain it.
    fun finish(output: JSONArray, cancelled: () -> Boolean, emit: (ModelEvent) -> Unit) {
        val id = try {
            store(output, cancelled)
        } catch (failure: Exception) {
            // A bad optional image must not discard a valid text response. Keep cancellation,
            // delivery failures and the existing hosted-image contract strict.
            if (hosted || cancelled() || failure is InterruptedException ||
                failure is java.util.concurrent.CancellationException ||
                (0 until output.length()).none { output.optJSONObject(it)?.opt("type") == "message" }) throw failure
            null
        }
        if (id != null) emit(ModelEvent.TextFinal(id, LABEL))
    }

    private fun store(output: JSONArray, cancelled: () -> Boolean): String? {
        if (conflicting) invalid()
        val final = (0 until output.length()).map { output.getJSONObject(it) }.filter { it.opt("type") == TYPE }
        if (final.size > 1) invalid()
        val item = final.singleOrNull() ?: done?.takeIf { output.length() == 0 } ?: return null
        if (done != null && (done?.opt("id") != item.opt("id") || done?.opt("result") != item.opt("result"))) invalid()
        done = null
        if (item.opt("status") != "completed") invalid()
        val raw = item.opt("result") as? String ?: invalid()
        if (raw.isEmpty() || raw.length > MAX_BYTES / 3 * 4) invalid()
        if (cancelled()) throw InterruptedException()
        val bytes = try { Base64.getDecoder().decode(raw) } catch (_: IllegalArgumentException) { invalid() }
        if (bytes.isEmpty() || bytes.size > MAX_BYTES) invalid()
        val id = publish?.invoke(bytes) ?: invalid()
        if (cancelled()) throw InterruptedException()
        return id
    }
}
