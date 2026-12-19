package app.daiyu.android.model.catalog

import org.json.JSONArray
import org.json.JSONObject

/** A model card's declared inputs, not generation capabilities or protocol defaults.
 * Absence of a usable declaration is null, distinct from an explicit text/image-only list. */
data class CatalogMediaInputs(val audio: Boolean?, val video: Boolean?) {
    companion object {
        private val inputKeys = listOf("input_modalities", "inputModalities", "supported_input_modalities",
            "supportedInputModalities", "input_capabilities", "inputCapabilities")
        private val audioKeys = listOf("audio_input", "audioInput", "input_audio", "inputAudio",
            "supports_audio_input", "supportsAudioInput", "supports_input_audio", "supportsInputAudio",
            "audio_input_supported", "audioInputSupported")
        private val videoKeys = listOf("video_input", "videoInput", "input_video", "inputVideo",
            "supports_video_input", "supportsVideoInput", "supports_input_video", "supportsInputVideo",
            "video_input_supported", "videoInputSupported")

        private fun flag(value: Any?): Boolean? = when (value) {
            is Boolean -> value
            is JSONObject -> value.opt("supported") as? Boolean
            else -> null
        }

        internal fun read(item: JSONObject): CatalogMediaInputs? {
            // A complete list declares both flags. Individual booleans only speak for their
            // own input; explicit negatives win over conflicting claims for that input.
            var audio: Boolean? = null
            var video: Boolean? = null
            fun declare(a: Boolean?, v: Boolean?) {
                if (a != null && audio != false) audio = a
                if (v != null && video != false) video = v
            }
            fun readInputs(value: Any?) {
                when (value) {
                    is JSONArray -> {
                        var a = false
                        var v = false
                        for (index in 0 until value.length()) {
                            val token = value.opt(index) as? String ?: return
                            when (token.trim().lowercase()) {
                                "" -> return
                                "audio", "input_audio", "audio_input" -> a = true
                                "video", "input_video", "video_input" -> v = true
                            }
                        }
                        declare(a, v)
                    }
                    is JSONObject -> declare(flag(value.opt("audio")), flag(value.opt("video")))
                }
            }
            val capabilities = item.optJSONObject("capabilities")
            for (node in listOfNotNull(item, item.optJSONObject("architecture"), capabilities)) {
                for (key in inputKeys) readInputs(node.opt(key))
                readInputs(node.optJSONObject("modalities")?.opt("input"))
                for (key in audioKeys) declare(flag(node.opt(key)), null)
                for (key in videoKeys) declare(null, flag(node.opt(key)))
            }
            if (capabilities != null) {
                readInputs(capabilities.opt("input"))
                declare(flag(capabilities.optJSONObject("audio")?.opt("input")),
                    flag(capabilities.optJSONObject("video")?.opt("input")))
            }
            // In an unscoped capability list bare "audio" or "video" could mean output.
            item.optJSONArray("capabilities")?.let { values ->
                for (index in 0 until values.length()) {
                    val token = (values.opt(index) as? String)?.trim() ?: continue
                    when (token) {
                        in audioKeys -> declare(true, null)
                        in videoKeys -> declare(null, true)
                    }
                }
            }
            return if (audio == null && video == null) null else CatalogMediaInputs(audio, video)
        }
    }
}
