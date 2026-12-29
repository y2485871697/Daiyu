package app.daiyu.android.model

import org.json.JSONObject

/** Compares image blocks in memory immediately before serialization. Only counts leave this check. */
internal class FileImageWireEvidence private constructor(
    private val protocol: ProviderProtocol,
    private val expected: Map<String, String>,
) {
    val size: Int get() = expected.size

    fun missingFrom(request: JSONObject): Int {
        val rows = request.optJSONArray(if (protocol == ProviderProtocol.RESPONSES) "input" else "messages")
            ?: return size
        val textType = if (protocol == ProviderProtocol.RESPONSES) "input_text" else "text"
        val seen = HashSet<String>()
        val verified = HashSet<String>()
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: continue
            if (row.opt("role") != "user") continue
            val parts = row.optJSONArray("content") ?: continue
            for (j in 0 until parts.length()) {
                val text = parts.optJSONObject(j) ?: continue
                if (text.opt("type") != textType) continue
                val label = text.opt("text") as? String ?: continue
                val image = expected[label] ?: continue
                if (!seen.add(label)) verified.remove(label)
                else if (parts.optJSONObject(j + 1)?.let { payload(protocol, it) } == image) verified.add(label)
            }
        }
        return size - verified.size
    }

    companion object {
        fun capture(protocol: ProviderProtocol, frames: List<Pair<String, JSONObject>>): FileImageWireEvidence =
            FileImageWireEvidence(protocol, frames.associate { (label, part) ->
                // The projection emits exactly one well-formed image block per label.
                label to payload(protocol, part).orEmpty()
            })

        private fun payload(protocol: ProviderProtocol, part: JSONObject): String? = when (protocol) {
            ProviderProtocol.RESPONSES -> if (part.opt("type") == "input_image") part.opt("image_url") as? String else null
            ProviderProtocol.CHAT_COMPLETIONS -> if (part.opt("type") == "image_url")
                part.optJSONObject("image_url")?.opt("url") as? String else null
            ProviderProtocol.MESSAGES -> if (part.opt("type") != "image") null else part.optJSONObject("source")?.let {
                if (it.opt("type") == "base64" && it.opt("media_type") == "image/png") it.opt("data") as? String else null
            }
            else -> null
        }?.takeIf { it.isNotEmpty() }
    }
}
