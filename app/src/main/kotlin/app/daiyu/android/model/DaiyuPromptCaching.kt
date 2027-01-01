package app.daiyu.android.model

import org.json.JSONArray
import org.json.JSONObject

internal object DaiyuPromptCaching {
    data class WireMarkers(val total: Int, val fiveMinutes: Int, val oneHour: Int, val invalid: Int)

    internal fun wireMarkers(request: JSONObject): WireMarkers {
        var total = 0
        var fiveMinutes = 0
        var oneHour = 0
        var invalid = 0
        fun marker(block: JSONObject?) {
            if (block?.has("cache_control") != true) return
            total++
            val control = block.optJSONObject("cache_control")
            if (control == null || control.optString("type") != "ephemeral") invalid++
            else when (control.optString("ttl", "5m")) {
                "5m" -> fiveMinutes++
                "1h" -> oneHour++
                else -> invalid++
            }
        }
        fun blocks(array: JSONArray?) {
            if (array != null) for (index in 0 until array.length()) marker(array.optJSONObject(index))
        }
        marker(request)
        blocks(request.optJSONArray("tools"))
        blocks(request.optJSONArray("system"))
        request.optJSONArray("messages")?.let { messages ->
            for (index in 0 until messages.length()) blocks(messages.optJSONObject(index)?.optJSONArray("content"))
        }
        return WireMarkers(total, fiveMinutes, oneHour, invalid)
    }

    fun apply(request: JSONObject, retention: DaiyuPromptCacheRetention): JSONObject {
        val result = RequestBodyMerge.wireCopy(request)
        result.remove(DaiyuPromptCacheRetention.STORAGE_KEY)
        if (retention == DaiyuPromptCacheRetention.NONE || result.has("cache_control")) return result

        fun blocks(owner: JSONObject, key: String): JSONArray? = when (val content = owner.opt(key)) {
            is JSONArray -> content
            is String -> if (content.isBlank()) null else JSONArray().put(
                JSONObject().put("type", "text").put("text", content)).also { owner.put(key, it) }
            else -> null
        }
        fun cacheable(array: JSONArray?, index: Int): JSONObject? = array?.optJSONObject(index)?.takeIf {
            it.optString("type") in setOf("text", "image", "document", "tool_result")
        }
        fun lastCacheable(array: JSONArray?): JSONObject? =
            array?.let { (it.length() - 1 downTo 0).firstNotNullOfOrNull { index -> cacheable(it, index) } }

        val tools = result.optJSONArray("tools")
        val system = blocks(result, "system")
        val messages = result.optJSONArray("messages")
        val users = buildList {
            if (messages != null) for (index in 0 until messages.length()) {
                val message = messages.getJSONObject(index)
                if (message.optString("role") == "user") {
                    val content = blocks(message, "content")
                    if (content != null && (0 until content.length()).none {
                        content.optJSONObject(it)?.optString("type") == "tool_result"
                    }) add(content)
                }
            }
        }
        val candidates = listOfNotNull(
            tools?.optJSONObject(tools.length() - 1),
            lastCacheable(system),
            users.getOrNull(users.size - 2)?.let(::lastCacheable),
        ).distinct()
        val orderedBlocks = buildList {
            fun read(array: JSONArray?) {
                if (array != null) for (index in 0 until array.length()) array.optJSONObject(index)?.let { add(it) }
            }
            read(tools)
            read(system)
            if (messages != null) for (index in 0 until messages.length()) {
                read(messages.optJSONObject(index)?.optJSONArray("content"))
            }
        }
        if (orderedBlocks.isEmpty()) return result
        var count = orderedBlocks.count { it.has("cache_control") }
        for (block in candidates) {
            if (count >= 3) break
            if (!block.has("cache_control")) {
                val position = orderedBlocks.indexOf(block)
                val conflicts = if (retention == DaiyuPromptCacheRetention.ONE_HOUR) {
                    orderedBlocks.take(position).any {
                        it.has("cache_control") && it.optJSONObject("cache_control")?.optString("ttl", "5m") != "1h"
                    }
                } else {
                    orderedBlocks.drop(position + 1).any {
                        it.optJSONObject("cache_control")?.optString("ttl") == "1h"
                    }
                }
                if (conflicts) continue
                block.put("cache_control", JSONObject().put("type", "ephemeral").put("ttl", retention.wireValue))
                count++
            }
        }
        val shortBeforeLong = retention == DaiyuPromptCacheRetention.ONE_HOUR && orderedBlocks.any {
            it.has("cache_control") && it.optJSONObject("cache_control")?.optString("ttl", "5m") != "1h"
        }
        if (count < 4 && !shortBeforeLong) {
            result.put("cache_control", JSONObject().put("type", "ephemeral").put("ttl", retention.wireValue))
        }
        return result
    }
}
