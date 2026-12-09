package app.daiyu.android.backup

import app.daiyu.android.storage.MessageVideoBlockCodec
import app.daiyu.android.context.PrivateBlobs
import app.daiyu.android.domain.*
import app.daiyu.android.media.video.MessageVideoOwner
import app.daiyu.android.media.video.MessageVideoReference
import app.daiyu.android.storage.MessageHistoryCodec
import app.daiyu.android.storage.MessageTimeCodec
import app.daiyu.android.storage.MessageImageReferenceCodec
import app.daiyu.android.storage.MessageVideoInputCodec
import app.daiyu.android.storage.inlineVideoInputs
import org.json.JSONArray
import org.json.JSONObject

/** Closed versioned manifest. Physical sidecar order and every per-owner reference order matter.
 * Owners are resolved by the existing strict codec against the actual physical row/history,
 * never against a manifest-supplied replacement message. No metadata grants upload access.
 */
internal object BackupVideoManifest {
    const val MAX_SIDECARS = 50_000
    const val MAX_REFERENCES = 50_000
    const val MAX_MANIFEST_BYTES = 4 * 1024 * 1024

    data class Validated(val sidecars: List<BackupVideoSidecar>, val references: List<MessageVideoReference>)

    fun decode(manifest: JSONObject?, rows: JSONArray): Validated {
        val owners = linkedMapOf<MessageVideoOwner, List<MessageVideoReference>>()
        var count = 0
        fun add(inputs: List<app.daiyu.android.model.videos.MessageVideoInput>) = inputs.forEach { input ->
            val old = owners.put(input.owner, input.references)
            require(old == null || old == input.references) { "历史视频原件或顺序冲突" }
            if (old == null) {
                count += input.references.size
                require(count <= MAX_REFERENCES)
            }
        }
        repeat(rows.length()) { index ->
            val row = rows.getJSONObject(index)
            val blocks = row.getJSONArray("blocks")
            val segments = row.optJSONArray("history_segments")
            if ((0 until blocks.length()).any { blocks.getJSONObject(it).getString("type") == "video" } ||
                segments?.toString()?.contains("\"type\":\"video\"") == true) {
                add(message(row).inlineVideoInputs())
            }
        }
        if (manifest == null) return Validated(emptyList(), owners.values.flatten())
        require(manifest.toString().toByteArray(Charsets.UTF_8).size <= MAX_MANIFEST_BYTES)
        fields(manifest, setOf("version", "sidecars"))
        require(integer(manifest, "version") == 1L)
        val sidecars = manifest.getJSONArray("sidecars")
        require(sidecars.length() <= MAX_SIDECARS)
        val physical = (0 until rows.length()).associate { index -> rows.getJSONObject(index).getString("id") to index }
        require(physical.size == rows.length())
        var previousIndex = -1
        val result = (0 until sidecars.length()).map { index ->
            val row = sidecars.getJSONObject(index)
            fields(row, setOf("message_id", "payload"))
            val id = text(row, "message_id")
            val physicalIndex = requireNotNull(physical[id]) { "视频清单缺物理消息" }
            require(physicalIndex > previousIndex) { "重复或乱序视频物理消息" }
            previousIndex = physicalIndex
            val encoded = text(row, "payload")
            val message = message(rows.getJSONObject(physicalIndex))
            val inputs = MessageVideoInputCodec.decode(message, encoded)
            require(inputs.isNotEmpty()) { "空视频 sidecar" }
            // Canonical codec preserves input and reference order, rejects unknown/duplicate keys.
            require(MessageVideoInputCodec.encode(message, inputs) == encoded)
            add(inputs)
            BackupVideoSidecar(id, encoded)
        }
        return Validated(result, owners.values.flatten())
    }

    fun validate(manifest: JSONObject?, rows: JSONArray, bytes: Map<String, ByteArray>): Validated =
        decode(manifest, rows).also { parsed ->
            parsed.references.forEach { reference ->
                verify(reference, requireNotNull(bytes[reference.sha256]) { "备份缺少原视频" })
            }
        }

    fun verify(reference: MessageVideoReference, bytes: ByteArray) {
        require(reference.bytes == bytes.size.toLong() && reference.sha256 == PrivateBlobs.digest(bytes)) {
            "原视频大小或摘要不匹配"
        }
    }

    /** Text preflight is authoritative for the text protocol; do not impose archive-size limits
     * on ordinary text. This projection is only used to bind the strict sidecar codec. */
    private fun message(row: JSONObject): Message {
        val blocks = row.getJSONArray("blocks")
        val decoded = (0 until blocks.length()).map { index ->
            val block = blocks.getJSONObject(index)
            when (block.getString("type")) {
                "text" -> MessageBlock.Text(block.getString("item"), block.getString("text"))
                "video" -> MessageVideoBlockCodec.decodeBlock(block)
                "image" -> MessageImageReferenceCodec.decodeBlock(block)
                "tool" -> MessageBlock.Tool(ToolInvocation(ToolCallId(block.getString("id")),
                    block.getString("name"), block.getString("arguments")),
                    if (block.isNull("result")) null else block.getString("result"))
                else -> error("未知消息块")
            }
        }
        val protocol = row.getJSONArray("protocol")
        return Message(MessageId(row.getString("id")), ConversationId(row.getString("conversation_id")),
            RunId(row.getString("run_id")), row.getString("role"), decoded,
            RunStatus.valueOf(row.getString("status")), if (row.isNull("error")) null else row.getString("error"),
            (0 until protocol.length()).map { protocol.getString(it) },
            historySegments = if (row.has("history_segments")) MessageHistoryCodec.decode(row.getJSONArray("history_segments")) else emptyList(),
            createdAt = MessageTimeCodec.read(row))
    }

    private fun fields(value: JSONObject, keys: Set<String>) = require(value.keys().asSequence().toSet() == keys)
    private fun text(value: JSONObject, key: String): String = value.get(key) as? String ?: error("视频字段须为文本")
    private fun integer(value: JSONObject, key: String): Long {
        val number = value.get(key)
        require(number is Int || number is Long)
        return (number as Number).toLong()
    }
}
