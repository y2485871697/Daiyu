package app.daiyu.android.model.catalog

import org.json.JSONArray
import org.json.JSONObject

/** A bounded hint about output ONLY. Never serialize a provider's raw model card or
 * infer generation from accepted inputs, provider name, display label or description. */
enum class CatalogOutput {
    IMAGE, VIDEO, OTHER;

    companion object {
        internal fun read(item: JSONObject): CatalogOutput? {
            val sources = listOfNotNull(item, item.optJSONObject("architecture"))
            val fields = sources.flatMap { node -> listOf("output_modalities", "outputModalities")
                .filter(node::has).map { node.opt(it) } }
            if (fields.isEmpty()) return null
            return fields.map { value ->
                val outputs = value as? JSONArray ?: return OTHER
                if (outputs.length() != 1) return OTHER
                when ((outputs.opt(0) as? String)?.trim()?.lowercase()) {
                    "image" -> IMAGE
                    "video" -> VIDEO
                    else -> OTHER
                }
            }.distinct().singleOrNull() ?: OTHER
        }
    }
}
