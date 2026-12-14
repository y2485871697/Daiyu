package app.daiyu.android.backup

import app.daiyu.android.delivery.*
import app.daiyu.android.domain.MessageBlock
import app.daiyu.android.domain.RunStatus
import app.daiyu.android.storage.MessageHistoryCodec
import app.daiyu.android.ui.RetainedToolOutcomes
import org.json.JSONArray
import org.json.JSONObject

/** The text backup's message rows are the only source of delivery paths, sizes and fingerprints. */
internal object BackupDeliveryManifest {
    const val MAX_ROWS = 50_000
    private const val MAX_MESSAGES = 100_000
    private val FIELDS = setOf("message_id", "tool_position", "path", "fingerprint_root", "sha256")

    data class Call(val owner: DeliveryReceiptOwner, val evidence: RetainedToolOutcomes.Result, val files: List<DeliveryFile>)
    data class Source(val source: RetainedToolOutcomes.Source, val calls: List<Call>)
    data class Entry(val owner: DeliveryReceiptOwner, val file: DeliveryFile, val root: String, val sha256: String) {
        // Descriptions do not participate in the receipt fingerprint.
        val verificationKey get() = listOf(sha256, root, file.request.path, file.fingerprint, file.bytes.toString())
    }
    class Validated private constructor(val entries: List<Entry>, val hashes: Set<String>) {
        val verifications = entries.distinctBy { it.verificationKey }.also { unique ->
            require(unique.sumOf { it.file.bytes } <= BackupDeliveryFiles.MAX_PACKAGE_BYTES) { "delivery_backup_verification_budget" }
        }

        fun forOwners(ids: Set<String>): Validated {
            val selected = entries.filter { it.owner.conversation in ids }
            return Validated(selected, selected.mapTo(linkedSetOf()) { it.sha256 })
        }

        companion object {
            internal fun checked(section: JSONArray?, messages: JSONArray, blobSizes: Map<String, Long>): Validated {
                if (section == null || section.length() == 0) return Validated(emptyList(), emptySet())
                require(section.length() <= MAX_ROWS)
                val requested = (0 until section.length()).map { i -> section.getJSONObject(i) }.groupBy { row ->
                    require(row.keys().asSequence().toSet() == FIELDS)
                    row.get("message_id") as String
                }
                val seen = hashSetOf<Pair<DeliveryReceiptOwner, String>>()
                val sizes = linkedMapOf<String, Long>()
                val entries = buildList {
                    for (msg in sources(messages, requested.keys)) {
                        val calls = msg.calls.associateBy { it.evidence.position }
                        for (row in requested.getValue(msg.source.message)) {
                            val position = row.get("tool_position")
                            require(position is Int)
                            val call = requireNotNull(calls[position]) { "delivery_backup_missing_receipt" }
                            val path = row.get("path") as String
                            val file = requireNotNull(call.files.singleOrNull { it.request.path == path })
                            require(file.bytes <= BackupDeliveryFiles.MAX_FILE_BYTES && seen.add(call.owner to path))
                            val root = row.get("fingerprint_root") as String
                            val hash = row.get("sha256") as String
                            require(validRoot(root) && deliverySha256Syntax(hash) && blobSizes[hash] == file.bytes)
                            require(sizes.putIfAbsent(hash, file.bytes).let { it == null || it == file.bytes })
                            add(Entry(call.owner, file, root, hash))
                        }
                    }
                }
                require(entries.size == section.length() && sizes.values.sum() <= BackupDeliveryFiles.MAX_PACKAGE_BYTES)
                return Validated(entries, sizes.keys.toSet())
            }
        }
    }

    fun decode(section: JSONArray?, messages: JSONArray, blobSizes: Map<String, Long>) =
        Validated.checked(section, messages, blobSizes)

    /** Position is across all assistant tool blocks, exactly as in CheckpointDisplayEvidence. */
    fun sources(messages: JSONArray, only: Set<String>? = null): Sequence<Source> = sequence {
        require(messages.length() <= 100000)
        val ids = hashSetOf<String>()
        repeat(messages.length()) { i ->
            val row = messages.getJSONObject(i)
            val id = row.get("id") as String
            if (only != null && id !in only) return@repeat
            require(ids.add(id))
            if (row.opt("role") != "assistant" || row.opt("status") != RunStatus.COMPLETED.name) return@repeat
            val conversation = row.get("conversation_id") as String
            val run = row.get("run_id") as String
            val tools = buildList {
                fun addTools(blocks: JSONArray) {
                    repeat(blocks.length()) { k ->
                        val block = blocks.getJSONObject(k)
                        if (block.opt("type") == "tool") add(MessageHistoryCodec.decodeBlock(block) as MessageBlock.Tool)
                    }
                }
                val segments = row.optJSONArray("history_segments")
                if (segments == null || segments.length() == 0) addTools(row.getJSONArray("blocks"))
                else repeat(segments.length()) { j ->
                    val segment = segments.getJSONObject(j)
                    if (segment.opt("role") == "assistant") addTools(segment.getJSONArray("blocks"))
                }
            }
            val calls = tools.mapIndexedNotNull { position, block ->
                val key = deliveryReceiptKey(block) ?: return@mapIndexedNotNull null
                val files = DeliveryFiles.decode(checkNotNull(block.result))
                if (files.isEmpty()) null else Call(DeliveryReceiptOwner(conversation, run, id, position, key),
                    RetainedToolOutcomes.Result(block.invocation, block.result, position), files)
            }
            yield(Source(RetainedToolOutcomes.Source(conversation, run, id, RunStatus.COMPLETED, tools), calls))
        }
    }

    fun validRoot(root: String): Boolean = root.isNotEmpty() &&
        Charsets.UTF_8.newEncoder().canEncode(root) && root.toByteArray(Charsets.UTF_8).size <= 4096 &&
        root.split('/').all { part -> part.isNotBlank() && part != "." && part != ".." &&
            '\\' !in part && '\u0000' !in part && part.toByteArray(Charsets.UTF_8).size <= 255 }

    fun encode(call: Call, file: DeliveryFile, root: String, hash: String) = JSONObject()
        .put("message_id", call.owner.message).put("tool_position", call.owner.position)
        .put("path", file.request.path).put("fingerprint_root", root).put("sha256", hash)
}
