package app.daiyu.android.domain

/** Persisted message identity, not a draft identity, URI, path or permission grant. */
data class MessageImageOwner(val conversationId: String, val messageId: String) {
    init {
        require(conversationId.isNotBlank() && conversationId.length <= 200)
        require(messageId.isNotBlank() && messageId.length <= 200)
    }
}

/** 消息原图的固定引用，与 media.MessageImageReference 共用 v1 字段和硬上限，资产库可采用更低限制。
 * 这里只存元数据，原件、清单、所有者和摘要由资产解析器核验。
 */
data class MessageImageReference(
    val owner: MessageImageOwner,
    val id: String,
    val mime: String,
    val bytes: Int,
    val sha256: String,
    val width: Int,
    val height: Int,
) {
    init {
        require(ID.matches(id))
        require(mime in SUPPORTED_MIMES)
        require(bytes in 1..MAX_IMAGE_BYTES)
        require(SHA256.matches(sha256))
        require(width > 0 && height > 0 && width.toLong() * height <= MAX_PIXELS)
    }

    companion object {
        const val MAX_IMAGE_BYTES = 20 * 1024 * 1024
        const val MAX_PIXELS = 40_000_000L
        const val MAX_IMAGES = 8
        const val MAX_MESSAGE_BYTES = 64L * 1024 * 1024
        private val ID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        private val SHA256 = Regex("[0-9a-f]{64}")
        private val SUPPORTED_MIMES = setOf("image/jpeg", "image/png", "image/webp")
    }
}

/** Ownership checks must use the persisted row/segment identity, never the active chat. */
object MessageImages {
    fun validate(message: Message) {
        checkImages(message.blocks) { MessageImageOwner(message.conversationId.value, message.id.value) }
        message.historySegments.forEach { segment ->
            checkImages(segment.blocks) { MessageImageOwner(message.conversationId.value, segment.messageId.value) }
        }
    }

    /** A standalone segment has a message identity but not yet its enclosing conversation. */
    fun validateSegment(segment: MessageHistorySegment) {
        checkImages(segment.blocks) { MessageImageOwner(it.owner.conversationId, segment.messageId.value) }
    }

    fun validateBlocks(blocks: List<MessageBlock>, owner: MessageImageOwner) {
        checkImages(blocks) { owner }
    }

    private fun checkImages(blocks: List<MessageBlock>, expected: (MessageImageReference) -> MessageImageOwner) {
        if (blocks.isEmpty()) return
        var owner: MessageImageOwner? = null
        var seen: HashSet<String>? = null
        var total = 0L
        blocks.visitStructure({}, { _, _ -> }) { block ->
            if (block is MessageBlock.Image) {
                val ref = block.reference
                if (owner == null) owner = expected(ref)
                require(ref.owner == owner) { "Image reference belongs to another message" }
                val ids = seen ?: HashSet<String>().also { seen = it }
                require(ids.size < MessageImageReference.MAX_IMAGES)
                require(ids.add(ref.id)) { "Duplicate message image" }
                total += ref.bytes
                require(total <= MessageImageReference.MAX_MESSAGE_BYTES)
            }
        }
    }
}
