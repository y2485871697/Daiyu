package app.daiyu.android.media

import app.daiyu.android.domain.MessageImageOwner as ReplyOwner
import app.daiyu.android.model.ResponsesImageOutput
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.UUID

/** App-private originals. Neither the model nor markdown can specify a file or its owner. */
internal class ReplyImageCache(cache: File, private val inspector: ImageInspector = AndroidImageInspector()) {
    private val root = initializeMediaRoot(File(cache, "responses-images-v1"))

    companion object {
        private val key = Regex("reply-image:[0-9a-f-]{36}:[0-9a-f]{64}")
        fun matches(id: String, text: String) = text == ResponsesImageOutput.LABEL && key.matches(id)
    }

    private fun folder(conversation: String, create: Boolean = false) =
        mediaDirectory(root, imageDigest(conversation.toByteArray()), create)

    private fun file(owner: ReplyOwner, id: String, create: Boolean = false): File {
        require(key.matches(id))
        val name = imageDigest("${owner.messageId.length}:${owner.messageId}:$id".toByteArray())
        return File(folder(owner.conversationId, create), name).also(::checkMediaPath)
    }

    fun store(owner: ReplyOwner, bytes: ByteArray, current: () -> Boolean): String {
        require(bytes.size in 1..ResponsesImageOutput.MAX_BYTES)
        val info = inspector.inspect(bytes)
        require(info.mime in setOf("image/png", "image/jpeg", "image/webp"))
        val id = "reply-image:${UUID.randomUUID()}:${imageDigest(bytes)}"
        if (!current()) throw InterruptedException()
        val target = file(owner, id, create = true)
        val temp = File.createTempFile("writing-", ".tmp", target.parentFile)
        try {
            temp.writeBytes(bytes)
            if (!current()) throw InterruptedException()
            Files.move(temp.toPath(), target.toPath(), ATOMIC_MOVE)
            if (!current()) { target.delete(); throw InterruptedException() }
        } finally { temp.delete() }
        return id
    }

    fun read(owner: ReplyOwner, id: String): ByteArray {
        val path = file(owner, id).toPath()
        require(Files.isRegularFile(path, NOFOLLOW_LINKS))
        val size = Files.size(path)
        require(size in 1L..ResponsesImageOutput.MAX_BYTES.toLong())
        val bytes = ByteArray(size.toInt())
        java.io.DataInputStream(Files.newInputStream(path, NOFOLLOW_LINKS)).use {
            it.readFully(bytes); require(it.read() == -1)
        }
        require(imageDigest(bytes) == id.substringAfterLast(':'))
        return bytes
    }

    fun deleteConversation(conversation: String) {
        val directory = folder(conversation)
        directory.listFiles()?.forEach { file ->
            require(Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS))
            Files.deleteIfExists(file.toPath())
        }
        Files.deleteIfExists(directory.toPath())
    }
}
