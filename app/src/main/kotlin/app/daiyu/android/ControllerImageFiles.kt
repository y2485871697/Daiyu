package app.daiyu.android

import android.os.CancellationSignal
import app.daiyu.android.attachments.WorkspaceImports
import app.daiyu.android.domain.Message
import app.daiyu.android.domain.MessageBlock
import app.daiyu.android.domain.MessageHistory
import app.daiyu.android.domain.MessageImages
import app.daiyu.android.media.MessageImageOwner
import app.daiyu.android.media.MessageImageReference
import java.io.File

/** Only the current request may publish its own originals. The projection is never persisted. */
internal class ControllerImageFiles(filesDir: File, private val images: ControllerMessageImages) {
    private val imports = WorkspaceImports(filesDir)
    private val copies = object : LinkedHashMap<Pair<File, MessageImageReference>, WorkspaceImports.Item>(16, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<File, MessageImageReference>, WorkspaceImports.Item>) = size > 512
    }

    fun project(raw: List<Message>, projected: List<Message>, host: File, guest: String,
        cancelled: () -> Boolean): List<Message> {
        val user = MessageHistory.expand(raw).lastOrNull { it.role == Message.USER_ROLE } ?: return projected
        val blocks = user.blocks.filterIsInstance<MessageBlock.Image>()
        if (blocks.isEmpty()) return projected
        val rows = MessageHistory.expand(projected)
        val target = rows.singleOrNull { it.id == user.id && it.conversationId == user.conversationId &&
            it.role == Message.USER_ROLE } ?: return projected
        MessageImages.validate(user)
        val owner = MessageImageOwner(user.conversationId.value, user.id.value)
        val refs = blocks.map { it.reference }.map { r ->
            MessageImageReference(owner, r.id, r.mime, r.bytes, r.sha256, r.width, r.height)
        }
        val resolver = images.resolver(user.conversationId)
        val text = try {
            val originals = resolver.freeze(owner, refs, true, cancelled)
            check(originals.size == refs.size)
            refs.mapIndexed { i, ref ->
                check(!cancelled())
                val key = host to ref
                val previous = synchronized(copies) { copies[key] }
                val item = previous?.takeIf { prior ->
                    runCatching { imports.openSelected(host, prior.file.path, ref.sha256).use { }.let { true } }.getOrDefault(false)
                } ?: run {
                    val ext = if (ref.mime == "image/jpeg") "jpg" else ref.mime.substringAfter('/')
                    val saved = originals[i].openSource().use { input ->
                        imports.save(host, guest, "图片-${i + 1}-${ref.id}.$ext", input, ref.bytes.toLong(), CancellationSignal()) { _, _, _ -> check(!cancelled()) }
                    }
                    val valid = saved.digest == ref.sha256 && !cancelled()
                    imports.finish(saved, valid)
                    check(valid)
                    synchronized(copies) { copies[key] = saved }
                    saved
                }
                "图${i + 1}（${ref.width}×${ref.height}）：${item.reference()}"
            }.joinToString("\n")
        } catch (failure: Exception) {
            if (cancelled() || failure is java.util.concurrent.CancellationException) throw failure
            "本条消息共 ${refs.size} 张图片，原图未能完整导入工作区。请告知用户，不要用缩略图或缺图制作文件。"
        }
        check(!cancelled())
        return rows.map { if (it === target) it.copy(blocks = it.blocks + MessageBlock.Text("local-image-files", text)) else it }
    }
}
