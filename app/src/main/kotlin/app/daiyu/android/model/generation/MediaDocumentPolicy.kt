package app.daiyu.android.model.generation

import org.json.JSONObject

/** Values derived by the local table parser. No addresses, request paths or model-generated keys. */
internal data class MediaDocumentPolicy(val maxReferences: Int? = null, val ratioCodes: Map<String, String> = emptyMap()) {
    init {
        require(maxReferences == null || maxReferences in 1..1024)
        require(ratioCodes.size <= 120 && ratioCodes.all { (key, value) ->
            key.matches(Regex("[0-9.]+[pK]/[0-9]+:[0-9]+")) && value.matches(Regex("[A-Z]{2,12}"))
        })
    }
    fun encode(): JSONObject = JSONObject().put("codes", JSONObject(ratioCodes)).apply {
        maxReferences?.let { put("max", it) }
    }
    companion object {
        fun decode(obj: JSONObject): MediaDocumentPolicy {
            val codes = obj.getJSONObject("codes")
            return MediaDocumentPolicy(if (obj.has("max")) obj.getInt("max") else null,
                codes.keys().asSequence().associateWith { codes.getString(it) })
        }
    }
}
