package app.daiyu.android.context

import app.daiyu.android.diagnostics.RuntimeDiagnostics.ArchiveStep
import app.daiyu.android.diagnostics.RuntimeDiagnostics.ArchiveTrace
import org.json.JSONArray
import org.json.JSONObject

/** Bound the serialized tool receipt, not just the number of messages. This does not mutate archives
 * or change local/UI reads. A single long message is exposed losslessly via a second UTF-16 cursor. */
internal object ModelArchivePage {
    const val MAX_RECEIPT_BYTES = 128 * 1024
    // Bound escaped JSON (up to six bytes per UTF-16 unit) and leave room for the envelope.
    private const val FRAGMENT_UNITS = (MAX_RECEIPT_BYTES - 4096) / 6

    fun directory(entries: List<ArchiveDirectoryEntry>, offset: Int, limit: Int): JSONObject {
        val receipt = IndexReceipt("archives")
        for ((i, entry) in entries.withIndex()) {
            if (i == limit || !receipt.append(JSONObject().put("archive_id", entry.id)
                    .put("created_at_ms", entry.created).put("active", entry.active))) {
                return receipt.finish(offset + i)
            }
        }
        return receipt.finish(null)
    }

    fun index(id: String, offset: Int, limit: Int, page: ArchivePage, filter: ArchiveFilter): JSONObject {
        val receipt = IndexReceipt("index", id, page.total)
        var hits = 0
        for ((i, row) in page.messages.withIndex()) {
            val position = offset + i
            val entry = filter.entry(row, position) ?: continue
            if (!receipt.append(entry)) return receipt.finish(position)
            if (++hits == limit) return receipt.finish((position + 1).takeIf { it < page.total })
        }
        // Sparse searches may have no hits in this window. Advance by scanned rows, not hits.
        return receipt.finish(page.nextOffset)
    }

    private class IndexReceipt(key: String, id: String? = null, total: Int? = null) {
        private val entries = JSONArray()
        private val result = JSONObject().put("ok", true).put(key, entries).apply {
            if (id != null) put("archive_id", id)
            if (total != null) put("total", total)
        }
        private var bytes = Utf8Payload.byteCount(result.toString(), MAX_RECEIPT_BYTES.toLong()) + 64

        fun append(entry: JSONObject): Boolean {
            val size = Utf8Payload.byteCount(entry.toString(), MAX_RECEIPT_BYTES.toLong()) + 1
            if (bytes + size > MAX_RECEIPT_BYTES) {
                check(entries.length() > 0)
                return false
            }
            bytes += size
            entries.put(entry)
            return true
        }

        fun finish(next: Int?): JSONObject {
            result.put("next_offset", next ?: JSONObject.NULL)
            Utf8Payload.byteCount(result.toString(), MAX_RECEIPT_BYTES.toLong())
            return result
        }
    }

    fun encode(id: String, offset: Int, fragmentOffset: Int, page: ArchivePage,
        trace: ArchiveTrace? = null): JSONObject {
        val messages = JSONArray()
        val sidecars = JSONObject()
        val result = JSONObject().put("ok", true).put("archive_id", id).put("total", page.total)
            .put("messages", messages).put("video_sidecars", sidecars)
        fun finish(next: Int?, nextFragment: Int? = null): JSONObject {
            result.put("next_offset", next ?: JSONObject.NULL)
            if (result.has("message_fragment")) result.put("next_fragment_offset", nextFragment ?: JSONObject.NULL)
            Utf8Payload.byteCount(result.toString(), MAX_RECEIPT_BYTES.toLong())
            return result
        }
        trace?.step = ArchiveStep.FRAGMENT_CURSOR
        require(fragmentOffset == 0 || page.messages.isNotEmpty())
        trace?.step = ArchiveStep.ENCODE
        var bytes = Utf8Payload.byteCount(result.toString(), MAX_RECEIPT_BYTES.toLong()) + 128
        for (row in page.messages) {
            val encoded = ArchiveCodec.checkpointArray(listOf(row)).getJSONObject(0)
            val json = encoded.toString()
            val sidecar = page.videoSidecars[row.id.value]
            val entryBytes = sidecar?.let {
                Utf8Payload.byteCount(JSONObject(mapOf(row.id.value to it)).toString(), Long.MAX_VALUE)
            } ?: 0
            val rowBytes = Utf8Payload.byteCount(json, Long.MAX_VALUE) + entryBytes + 2
            if (fragmentOffset > 0 || bytes + rowBytes > MAX_RECEIPT_BYTES) {
                if (messages.length() > 0) return finish(offset + messages.length())
                trace?.step = ArchiveStep.FRAGMENT_CURSOR
                require(fragmentOffset < json.length && !splitsPair(json, fragmentOffset))
                trace?.step = ArchiveStep.ENCODE
                var end = minOf(json.length, fragmentOffset + FRAGMENT_UNITS)
                if (splitsPair(json, end)) end--
                val more = end < json.length
                if (sidecar != null) sidecars.put(row.id.value, sidecar)
                result.put("message_fragment", JSONObject().put("message_id", row.id.value)
                    .put("fragment_offset", fragmentOffset).put("text", json.substring(fragmentOffset, end)))
                return finish(if (more) offset else (offset + 1).takeIf { it < page.total }, end.takeIf { more })
            }
            messages.put(encoded)
            if (sidecar != null) sidecars.put(row.id.value, sidecar)
            bytes += rowBytes
        }
        return finish(page.nextOffset)
    }

    private fun splitsPair(text: String, offset: Int): Boolean = offset in 1 until text.length &&
        Character.isHighSurrogate(text[offset - 1]) && Character.isLowSurrogate(text[offset])
}
