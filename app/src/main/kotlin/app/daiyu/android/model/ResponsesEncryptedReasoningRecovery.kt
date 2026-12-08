package app.daiyu.android.model

import app.daiyu.android.domain.ModelFailure
import app.daiyu.android.domain.ModelRequestException
import app.daiyu.android.domain.RequestRejection
import org.json.JSONArray
import org.json.JSONObject

/** Only explicit, inline Responses reasoning items are disposable. Keep all other rows in order. */
internal object ResponsesEncryptedReasoningRecovery {
    fun rejected(request: JSONObject, failure: ModelRequestException): Set<String> {
        val diagnostic = failure.diagnostic ?: return emptySet()
        if (failure.failure != ModelFailure.REQUEST || diagnostic.httpStatus != 400 ||
            diagnostic.rejection != RequestRejection.ENCRYPTED_REASONING_REJECTED || request.opt("store") != false ||
            request.has("previous_response_id") || request.has("conversation")) return emptySet()
        val input = request.optJSONArray("input") ?: return emptySet()
        if ((0 until input.length()).any { input.optJSONObject(it)?.opt("type") == "item_reference" }) return emptySet()
        val index = diagnostic.rejectedReasoningInputIndex
        // Without an index the error does not identify a row reliably (it may truncate the blob).
        // Omit the inline encrypted reasoning as a group rather than guess which blob was rejected.
        val candidates = if (index == null) (0 until input.length()) else index..index
        val rejected = candidates.mapNotNull { ciphertext(input.optJSONObject(it)) }.toSet()
        if (rejected.isEmpty() || (0 until input.length()).none { retained(input, it, rejected) }) return emptySet()
        return rejected
    }

    fun omit(request: JSONObject, excluded: Set<String>): JSONObject {
        if (excluded.isEmpty()) return request
        val input = request.getJSONArray("input")
        val rows = JSONArray()
        for (i in 0 until input.length()) {
            if (retained(input, i, excluded)) rows.put(input.get(i))
        }
        // Make a shallow body copy; do not mutate the session input or re-encode large media here.
        return JSONObject().also { result ->
            request.keys().forEach { key -> result.put(key, if (key == "input") rows else request.get(key)) }
        }
    }

    private fun retained(input: JSONArray, index: Int, excluded: Set<String>): Boolean =
        ciphertext(input.optJSONObject(index))?.let(excluded::contains) != true

    private fun ciphertext(item: JSONObject?): String? = if (item?.opt("type") == "reasoning")
        (item.opt("encrypted_content") as? String)?.takeIf(String::isNotBlank) else null
}
