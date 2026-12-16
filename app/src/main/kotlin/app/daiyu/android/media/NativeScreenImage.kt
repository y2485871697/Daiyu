package app.daiyu.android.media

import org.json.JSONObject
import java.nio.ByteBuffer
import java.util.Base64

/** Only native screen receipts are images; arbitrary tool JSON, paths and URLs are not. */
internal class NativeScreenImage private constructor(
    val bytes: ByteArray,
    val width: Int,
    val height: Int,
    val metadata: String,
) {
    fun inputLabel(callId: String): String =
        "screen工具图像（call_id=$callId），坐标使用原始${width}×${height}像素。"

    companion object {
        const val VIRTUAL_CYCLE = "VIRTUAL_SCREEN_CYCLE_DETECTED"
        const val MAX_BYTES = 8 * 1024 * 1024
        const val MAX_RESULT_CHARS = MAX_BYTES * 4 / 3 + 4096
        private val signature = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)
        private val missingRoots = setOf("APPLICATION_WINDOW_NOT_ACTIVE_NOT_EXECUTED",
            "APPLICATION_WINDOW_ROOT_UNAVAILABLE_NOT_EXECUTED", "NO_ACTIVE_EXTERNAL_WINDOW")

        fun isVisualFallback(output: String?): Boolean = output != null && output.length <= MAX_RESULT_CHARS &&
            runCatching { isVisualFallback(JSONObject(output)) }.getOrDefault(false)

        private fun isVisualFallback(data: JSONObject): Boolean =
            data.opt("screen_read_mode") == "visual_fallback" && data.opt("node_tree_available") == false &&
                (data.opt("node_failure_code") in missingRoots ||
                    (data.opt("node_failure_code") == VIRTUAL_CYCLE && data.opt("surface") == "virtual" &&
                        (data.opt("package_name") as? String)?.isNotBlank() == true)) &&
                data.opt("visual_actions_available") == true &&
                data.opt("mime_type") == "image/png" && !data.has("nodes") && !data.has("observation_id") &&
                (data.opt("capture_id") as? String)?.isNotBlank() == true &&
                ((data.opt("data_base64") as? String)?.isNotEmpty() == true || data.optJSONObject("image_asset") != null)

        // Local to a single parse. Do not rebuild a second JSONObject for inline pixels.
        private fun checkedData(name: String, arguments: String, output: String): JSONObject? {
            if (name != "screen" || output.length > MAX_RESULT_CHARS) return null
            val args = JSONObject(arguments)
            val data = JSONObject(output)
            when (args.opt("operation")) {
                "screenshot" -> Unit
                "observe" -> if (!isVisualFallback(data)) return null
                else -> return null
            }
            if (data.opt("mime_type") != "image/png") return null
            val observation = data.opt("observation_id") as? String
            val capture = data.opt("capture_id") as? String
            if (observation != null) {
                if (observation.isBlank() || data.has("capture_id")) return null
                if (args.has("observation_id") && args.opt("observation_id") != observation) return null
            } else if (data.has("observation_id") || capture.isNullOrBlank() || args.has("observation_id")) return null
            val width = data.opt("width").let { if (it is Int || it is Long) (it as Number).toLong() else return null }
            val height = data.opt("height").let { if (it is Int || it is Long) (it as Number).toLong() else return null }
            if (width !in 1..8192 || height !in 1..8192 || width * height > 32_000_000L) return null
            if (!data.has("image_asset") && !data.has("data_base64")) return null
            return data
        }

        private fun stripPixels(data: JSONObject): String {
            data.remove("data_base64")
            data.remove("image_asset")
            return data.toString()
        }

        fun metadata(name: String, arguments: String, output: String): String? = runCatching {
            checkedData(name, arguments, output)?.let(::stripPixels)
        }.getOrNull()

        private fun validHeader(bytes: ByteArray, size: Int, width: Long, height: Long): Boolean {
            if (size !in 33..MAX_BYTES || !bytes.copyOfRange(0, 8).contentEquals(signature)) return false
            val header = ByteBuffer.wrap(bytes)
            return header.getInt(8) == 13 && header.getInt(12) == 0x49484452 &&
                header.getInt(16).toLong() == width && header.getInt(20).toLong() == height
        }

        // No asset authority. Historical proof uses metadata only; validate every quartet
        // with the same platform decoder, but never allocate the whole decoded image.
        // Only the last group can have padding or omit it, even at a slab boundary.
        internal fun verifiedInlineMetadata(name: String, arguments: String, output: String): String? = runCatching {
            val data = checkedData(name, arguments, output) ?: return@runCatching null
            if (data.has("image_asset")) return@runCatching null
            val text = data.opt("data_base64") as? String ?: return@runCatching null
            if (text.isEmpty() || text.length > MAX_BYTES * 4 / 3 + 4) return@runCatching null
            val decoder = Base64.getDecoder()
            val slab = 16 * 1024
            val width = data.getLong("width")
            val height = data.getLong("height")
            if (text.length <= slab) {
                val bytes = decoder.decode(text)
                if (!validHeader(bytes, bytes.size, width, height)) return@runCatching null
            } else {
                val input = ByteArray(slab)
                val decoded = ByteArray(slab / 4 * 3)
                var total = 0
                var offset = 0
                while (offset < text.length) {
                    val size = minOf(text.length - offset, slab)
                    val last = offset + size == text.length
                    for (i in 0 until size) {
                        val c = text[offset + i]
                        if (c.code > 127 || (!last && c == '=')) return@runCatching null
                        input[i] = c.code.toByte()
                    }
                    val count = decoder.decode(if (size == slab) input else input.copyOf(size), decoded)
                    if (!last && count != decoded.size) return@runCatching null
                    if (offset == 0 && !validHeader(decoded, count, width, height)) return@runCatching null
                    total += count
                    if (total > MAX_BYTES) return@runCatching null
                    offset += size
                }
            }
            stripPixels(data)
        }.getOrNull()

        fun parse(name: String, arguments: String, output: String, readAsset: ((String) -> ByteArray?)? = null): NativeScreenImage? = runCatching {
                val data = checkedData(name, arguments, output) ?: return@runCatching null
                val asset = data.has("image_asset")
                if (asset && data.has("data_base64")) return@runCatching null
                val inlineData = data.opt("data_base64") as? String
                val metadata = stripPixels(data)
                val width = data.getLong("width")
                val height = data.getLong("height")
                val bytes = if (asset) {
                    readAsset?.invoke(output) ?: return@runCatching null
                } else {
                    val encoded = inlineData ?: return@runCatching null
                    if (encoded.isEmpty() || encoded.length > MAX_BYTES * 4 / 3 + 4) return@runCatching null
                    Base64.getDecoder().decode(encoded)
                }
                if (!validHeader(bytes, bytes.size, width, height)) return@runCatching null
                NativeScreenImage(bytes, width.toInt(), height.toInt(), metadata)
        }.getOrNull()
    }
}
