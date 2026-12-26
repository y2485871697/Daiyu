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
            // The virtual screen validates the old tree, then replaces it with a visual-only frame.
            // Its source is proof of the request binding, never another usable action ID.
            if (data.has("source_observation_id")) {
                val prior = args.opt("observation_id") as? String ?: return null
                if (args.opt("operation") != "screenshot" || data.opt("surface") != "virtual" ||
                    prior.isBlank() || prior.length > 64 || data.opt("source_observation_id") != prior ||
                    capture.isNullOrBlank() || capture == prior || data.has("observation_id") || data.has("nodes") ||
                    data.has("screen_read_mode") || data.has("node_failure_code") || data.has("node_tree_available") ||
                    data.opt("visual_actions_available") != true || (data.opt("package_name") as? String).isNullOrBlank()) return null
            } else if (observation != null) {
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
            data.remove("source_observation_id")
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

        private const val INLINE_KEY = "\"data_base64\":\""
        private const val SLAB = 16 * 1024

        // Only the canonical final string field can be viewed in place. Round-trip
        // the small envelope (including the marker) with the same platform JSON
        // implementation, so a nested key, duplicate or extra field cannot be hidden.
        private fun inlineTail(name: String, arguments: String, output: String): String? {
            if (name != "screen" || output.length !in 65536..MAX_RESULT_CHARS || !output.endsWith("\"}")) return null
            val key = output.indexOf(INLINE_KEY)
            if (key !in 1..4096) return null
            val start = key + INLINE_KEY.length
            val end = output.length - 2
            if (end - start <= SLAB || output.indexOf('"', start) != end) return null
            val skeleton = output.substring(0, start) + "x\"}"
            val data = checkedData(name, arguments, skeleton) ?: return null
            if (data.has("image_asset") || data.opt("data_base64") != "x" || data.toString() != skeleton) return null
            return verifyRange(data, output, start, end, escapedSlashes = true)
        }

        // No asset authority. On any unsupported spelling use the platform parser,
        // including for JSON Unicode escapes and legacy field ordering.
        internal fun verifiedInlineMetadata(name: String, arguments: String, output: String): String? =
            (try { inlineTail(name, arguments, output) } catch (_: Exception) { null })
                ?: materializedInlineMetadata(name, arguments, output)

        internal fun materializedInlineMetadata(name: String, arguments: String, output: String): String? = runCatching {
            val data = checkedData(name, arguments, output) ?: return@runCatching null
            if (data.has("image_asset")) return@runCatching null
            val text = data.opt("data_base64") as? String ?: return@runCatching null
            if (text.isEmpty() || text.length > MAX_BYTES * 4 / 3 + 4) return@runCatching null
            if (text.length <= SLAB) {
                val bytes = Base64.getDecoder().decode(text)
                if (!validHeader(bytes, bytes.size, data.getLong("width"), data.getLong("height"))) return@runCatching null
                stripPixels(data)
            } else verifyRange(data, text, 0, text.length, escapedSlashes = false)
        }.getOrNull()

        // Count decoded JSON characters, not wire positions. Only the very last
        // quartet may have padding or omit it, even at a slab boundary.
        private fun verifyRange(data: JSONObject, text: String, start: Int, end: Int, escapedSlashes: Boolean): String? {
            val decoder = Base64.getDecoder()
            val input = ByteArray(SLAB)
            val decoded = ByteArray(SLAB / 4 * 3)
            var total = 0
            var at = start
            var chars = 0
            while (at < end) {
                var size = 0
                while (at < end && size < SLAB) {
                    var c = text[at++]
                    if (escapedSlashes && c == '\\') {
                        if (at >= end || text[at++] != '/') return null
                        c = '/'
                    }
                    if (c.code > 127 || (c == '=' && at < end - 1)) return null
                    input[size++] = c.code.toByte()
                }
                chars += size
                if (chars > MAX_BYTES * 4 / 3 + 4) return null
                val count = decoder.decode(if (size == SLAB) input else input.copyOf(size), decoded)
                if (at < end && count != decoded.size) return null
                if (total == 0 && !validHeader(decoded, count, data.getLong("width"), data.getLong("height"))) return null
                total += count
                if (total > MAX_BYTES) return null
            }
            return stripPixels(data)
        }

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
