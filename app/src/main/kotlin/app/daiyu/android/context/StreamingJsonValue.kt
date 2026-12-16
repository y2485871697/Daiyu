package app.daiyu.android.context

import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import org.json.JSONArray
import org.json.JSONObject

internal fun readJsonValue(reader: JsonReader, depth: Int, maxElements: Int,
    restore: ((String) -> String)? = null): Any {
    require(depth <= 16) { "JSON 嵌套层数超限" }
    return when (reader.peek()) {
        JsonToken.BEGIN_OBJECT -> JSONObject().apply {
            reader.beginObject()
            while (reader.hasNext()) {
                val rawKey = reader.nextName()
                val key = restore?.invoke(rawKey) ?: rawKey
                require(length() < maxElements && !has(key)) { "JSON 字段重复或过多" }
                put(key, readJsonValue(reader, depth + 1, maxElements, restore))
            }
            reader.endObject()
        }
        JsonToken.BEGIN_ARRAY -> JSONArray().apply {
            reader.beginArray()
            while (reader.hasNext()) {
                require(length() < maxElements) { "JSON 元素过多" }
                put(readJsonValue(reader, depth + 1, maxElements, restore))
            }
            reader.endArray()
        }
        JsonToken.STRING -> reader.nextString().let { restore?.invoke(it) ?: it }
        JsonToken.NUMBER -> reader.nextString().let { it.toLongOrNull() ?: it.toDouble() }
        JsonToken.BOOLEAN -> reader.nextBoolean()
        JsonToken.NULL -> { reader.nextNull(); JSONObject.NULL }
        else -> error("JSON 值无效")
    }
}
