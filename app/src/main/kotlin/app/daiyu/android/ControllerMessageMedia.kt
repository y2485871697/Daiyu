package app.daiyu.android

import app.daiyu.android.storage.inlineVideoInputs
import app.daiyu.android.context.DatabaseTransactions
import app.daiyu.android.domain.ConversationId
import app.daiyu.android.domain.Message
import app.daiyu.android.media.video.MessageVideoOwner
import app.daiyu.android.media.video.MessageVideoReference
import app.daiyu.android.media.video.VideoAssetStore
import app.daiyu.android.storage.ConversationDatabase
import app.daiyu.android.ui.screens.chat.conversation.MessageVideoUi
import java.io.FileInputStream

/** The physical row is captured on IO, never recovered from a projected turn/list key. */
internal data class MessageMediaVideoBinding(
    val physicalMessageId: String,
    val runId: String,
    val video: MessageVideoUi,
)

internal class ControllerMessageMediaSnapshot internal constructor(
    val conversation: ConversationId,
    bindings: List<MessageMediaVideoBinding>,
    images: Set<app.daiyu.android.ui.screens.chat.conversation.MessageImageUi> = emptySet(),
) {
    // MessageHistory.expandWithSources keeps the history owner, not the standalone
    // supplement. Apply the same rule after joining the indexed prefix and live tail.
    // Only an exact same-run pair is a mirror; other conflicts still fail singleOrNull.
    // Reuse the grouping for gallery lookups. Never let a last-wins map turn an
    // ambiguous video reference into permission to open an original.
    private val byVideo = HashMap<MessageVideoUi, MessageMediaVideoBinding>()
    private val bindings = bindings.groupBy { it.video }.flatMap { (video, matches) ->
        val owner = video.expectedOwner
        if (matches.size == 2 && matches[0].runId == matches[1].runId &&
            owner.conversationId == conversation.value && owner == video.reference.owner) {
            val history = matches.singleOrNull { it.physicalMessageId != owner.messageId }
            if (history != null) {
                byVideo[video] = history
                return@flatMap listOf(history)
            }
        }
        matches.singleOrNull()?.let { byVideo[video] = it }
        matches
    }
    private val images = images.toSet()
    fun displayImages(): List<app.daiyu.android.ui.screens.chat.conversation.MessageImageUi> = images.toList()
    fun displayVideos(): List<MessageVideoUi> = bindings.map { it.video }
    fun containsImage(image: app.daiyu.android.ui.screens.chat.conversation.MessageImageUi): Boolean = image in images
    fun videos(message: Message): List<MessageVideoUi> = bindings.filter {
        it.runId == message.runId.value && it.video.expectedOwner ==
            MessageVideoOwner(message.conversationId.value, message.id.value)
    }.map { it.video }
    fun withBindings(additions: List<MessageMediaVideoBinding>) =
        if (additions.isEmpty() && byVideo.size == bindings.size) this
        else ControllerMessageMediaSnapshot(conversation, (bindings + additions).distinct(), images)
    fun binding(video: MessageVideoUi): MessageMediaVideoBinding? =
        byVideo[video]
}

/** No writes, import, provider grant, generation identity or private path escapes this adapter. */
internal class ControllerMessageMedia(
    private val database: ConversationDatabase,
    private val assets: VideoAssetStore,
) {
    fun capture(conversation: ConversationId, owners: Set<String>? = null, cancelled: () -> Boolean): ControllerMessageMediaSnapshot =
        DatabaseTransactions { database.readableDatabase }.displaySnapshot { db ->
            val ids = owners ?: db.rawQuery("SELECT id FROM messages WHERE conversation_id=? ORDER BY seq",
                arrayOf(conversation.value)).use { cursor ->
                buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
            }
            val images = mutableSetOf<app.daiyu.android.ui.screens.chat.conversation.MessageImageUi>()
            val bindings = ids.flatMap { id ->
                check(!cancelled()) { "media_projection_cancelled" }
                val row = database.galleryMessage(db, conversation, id) ?: return@flatMap emptyList()
                app.daiyu.android.domain.MessageHistory.expand(listOf(row)).forEach { source ->
                    val owner = app.daiyu.android.domain.MessageImageOwner(source.conversationId.value, source.id.value)
                    source.blocks.filterIsInstance<app.daiyu.android.domain.MessageBlock.Image>().forEach { block ->
                        // Index the persisted binding only. A reference is not proof of readable pixels:
                        // the thumbnail/viewer resolver still rechecks row ownership and verifies the original.
                        if (owner == block.reference.owner) {
                            images += app.daiyu.android.ui.screens.chat.conversation.MessageImageUi(owner, block.reference)
                        }
                    }
                }
                row.inlineVideoInputs().flatMap { input ->
                    input.references.map { reference ->
                        MessageMediaVideoBinding(id, row.runId.value, MessageVideoUi(input.owner, reference))
                    }
                }
            }
            ControllerMessageMediaSnapshot(conversation, bindings, images)
        }

    fun openOriginal(conversation: ConversationId, video: MessageVideoUi,
        cancelled: () -> Boolean): FileInputStream {
        val binding = DatabaseTransactions { database.readableDatabase }.run { db ->
            require(video.expectedOwner.conversationId == conversation.value && video.reference.owner == video.expectedOwner)
            val ids = db.rawQuery("SELECT id FROM messages WHERE conversation_id=? " +
                "AND (instr(blocks, '\"type\":\"video\"') > 0 OR instr(history_segments, '\"type\":\"video\"') > 0)", arrayOf(conversation.value)).use { cursor ->
                buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
            }
            ids.mapNotNull { id ->
                check(!cancelled()) { "media_projection_cancelled" }
                val row = database.storedMessage(db, conversation, id)
                val input = row.inlineVideoInputs().singleOrNull { it.owner == video.expectedOwner }
                if (input?.references?.contains(video.reference) == true)
                    MessageMediaVideoBinding(id, row.runId.value, video) else null
            }.first()
        }
        return openOriginal(conversation, binding, cancelled)
    }

    /** Recheck the current message reference at EVERY open, including a later save. The returned
     * stream is the exact read-only fd hashed/rewound by VideoAssetStore, not a thumbnail/reopen.
     */
    fun openOriginal(conversation: ConversationId, binding: MessageMediaVideoBinding,
        cancelled: () -> Boolean): FileInputStream {
        var opened: FileInputStream? = null
        try {
            return DatabaseTransactions { database.readableDatabase }.run { db ->
            val video = binding.video
            require(video.expectedOwner.conversationId == conversation.value && video.reference.owner == video.expectedOwner)
            val row = database.storedMessage(db, conversation, binding.physicalMessageId)
            check(row.runId.value == binding.runId)
            val inputs = row.inlineVideoInputs()
            check(inputs.singleOrNull { it.owner == video.expectedOwner }?.references?.contains(video.reference) == true) {
                "media_original_owner_changed"
            }
            assets.openOriginal(video.expectedOwner, video.reference, cancelled).also { opened = it }
            }
        } catch (failure: Throwable) {
            try { opened?.close() } catch (close: Exception) { failure.addSuppressed(close) }
            throw failure
        }
    }
}
