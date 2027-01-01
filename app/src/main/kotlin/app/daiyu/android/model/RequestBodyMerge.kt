package app.daiyu.android.model

import org.json.JSONArray
import org.json.JSONObject

/** 用户值优先，对象递归合并，数组整组替换；输入保持不变，结果使用独立的 JSON 容器。 */
object RequestBodyMerge {
    
    @JvmStatic
    fun merge(providerBody: JSONObject, userBody: JSONObject): JSONObject =
        mergeIntoDetached(copyObject(providerBody), userBody)

    /** Exclusively owned wire tree only. Do not pass transcript rows, shared
     * templates or any other borrowed containers. The overlay is never mutated. */
    internal fun mergeIntoDetached(result: JSONObject, userBody: JSONObject): JSONObject {
        val keys = userBody.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val userValue = userBody.get(key)
            val existing = result.opt(key)
            if (existing is JSONObject && userValue is JSONObject) {
                mergeIntoDetached(existing, userValue)
            } else {
                result.put(key, copyValue(userValue))
            }
        }
        return result
    }

    /** 按列表顺序合并 [userBodies]，后值覆盖前值，对象递归合并。
     * 逐项应用以保留同名字段的中间类型变化；结果使用独立容器，空列表也返回副本。
     */
    @JvmStatic
    fun merge(providerBody: JSONObject, userBodies: List<JSONObject>): JSONObject {
        val result = copyObject(providerBody)
        for (userBody in userBodies) {
            mergeIntoDetached(result, userBody)
        }
        return result
    }

    // Match the old serialize/reparse boundary (notably Android's -0 and
    // integral doubles) without materializing the document or copying its strings.
    internal fun wireCopy(source: JSONObject): JSONObject = copyObject(source, true)

    internal fun copyObject(source: JSONObject): JSONObject = copyObject(source, false)
    private fun copyObject(source: JSONObject, wire: Boolean): JSONObject {
        val copy = JSONObject()
        val keys = source.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            copy.put(key, copyValue(source.get(key), wire))
        }
        return copy
    }

    internal fun copyArray(source: JSONArray): JSONArray = copyArray(source, false)
    private fun copyArray(source: JSONArray, wire: Boolean): JSONArray {
        val copy = JSONArray()
        for (index in 0 until source.length()) {
            copy.put(copyValue(source.get(index), wire))
        }
        return copy
    }

    private fun copyValue(value: Any?, wire: Boolean = false): Any {
        return when (value) {
            is JSONObject -> copyObject(value, wire)
            is JSONArray -> copyArray(value, wire)
            is Number -> if (wire && value !is Int && value !is Long)
                checkNotNull(org.json.JSONTokener(JSONObject.numberToString(value)).nextValue()) else value
            // JSONObject.NULL is intentional JSON null, not a Kotlin null.
            null -> JSONObject.NULL
            else -> value
        }
    }
}
