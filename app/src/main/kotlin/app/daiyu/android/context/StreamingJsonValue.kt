package app.daiyu.android.context

import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import org.json.JSONArray
import org.json.JSONObject

internal fun readJsonValue(reader: JsonReader, depth: Int, maxElements: Int,
    restore: ((String) -> String)? = null, preserveInt: Boolean = false): Any {
    require(depth <= 16) { "JSON 嵌套层数超限" }
    return when (reader.peek()) {
        JsonToken.BEGIN_OBJECT -> JSONObject().apply {
            reader.beginObject()
            while (reader.hasNext()) {
                val rawKey = reader.nextName()
                val key = restore?.invoke(rawKey) ?: rawKey
                require(length() < maxElements && !has(key)) { "JSON 字段重复或过多" }
                put(key, readJsonValue(reader, depth + 1, maxElements, restore, preserveInt))
            }
            reader.endObject()
        }
        JsonToken.BEGIN_ARRAY -> JSONArray().apply {
            reader.beginArray()
            while (reader.hasNext()) {
                require(length() < maxElements) { "JSON 元素过多" }
                put(readJsonValue(reader, depth + 1, maxElements, restore, preserveInt))
            }
            reader.endArray()
        }
        JsonToken.STRING -> reader.nextString().let { restore?.invoke(it) ?: it }
        JsonToken.NUMBER -> reader.nextString().let { token ->
            // Storage envelopes distinguish Int indexes from Long and floating-point values.
            // Do not coerce a decimal spelling (even 1.0) to a valid reference.
            val integer = token.toLongOrNull()
            when {
                integer == null -> token.toDouble()
                preserveInt && integer in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong() -> integer.toInt()
                else -> integer
            }
        }
        JsonToken.BOOLEAN -> reader.nextBoolean()
        JsonToken.NULL -> { reader.nextNull(); JSONObject.NULL }
        else -> error("JSON 值无效")
    }
}
