package app.daiyu.android.attachments

import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import app.daiyu.android.context.DatabaseTransactions
import app.daiyu.android.platform.PlatformSettingsAccess
import app.daiyu.android.storage.ChatGrantReferences
import app.daiyu.android.ui.screens.chat.conversation.ComposerReferences
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files

/** Standalone app_process test in an empty, dedicated directory; does not require installing an APK. */
object WorkspaceImportDeviceCheck {
    @JvmStatic fun main(args: Array<String>) {
        val root = File(args.single()).canonicalFile
        check(root.name.startsWith("dy-import-test-") && root.list()?.isEmpty() == true)
        val host = File(root, "workspace").apply { check(mkdir()) }
        val store = WorkspaceImports(root)
        val uri = Uri.parse("content://test/document/stream")
        val intent = Intent().setData(uri).setFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        check(PlatformSettingsAccess.readableUri(intent, false) == uri && PlatformSettingsAccess.acceptedUri(intent, false) == null)
        val pipe = ParcelFileDescriptor.createReliablePipe()
        val bytes = "一次性数据流".toByteArray()
        ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { it.write(bytes) }
        val item = ParcelFileDescriptor.AutoCloseInputStream(pipe[0]).use {
            store.save(host, "/workspace", "原 件.txt", it, -1, CancellationSignal()) { _, _, _ -> }
        }
        check(store.candidates().isEmpty() && item.file.readBytes().contentEquals(bytes))
        check(item.reference().contains("/workspace/导入文件/原 件.txt") && !item.reference().contains("content://"))
        val draft = ComposerReferences("正文\n${item.reference()}")
        val chip = draft.references.single()
        check(chip.label == item.file.name && chip.serialized == item.reference())
        check(draft.text == "正文" && draft.remove(chip) == "正文")
        check(ComposerReferences(draft.edit("继续")).references.single().serialized == item.reference())
        val literal = "已导入 · 原 件.txt"
        check(ComposerReferences(item.reference().replace(item.file.name, literal)).references.single().label == literal)
        val local = "文件引用（未读取）：/storage/emulated/0/Download/$literal\n附件信息（按需读取）：$literal（12 字节）"
        check(ComposerReferences(local).references.single().label == literal)
        println("PASS attachment labels, literal filenames, edit payload and removal")
        store.finish(item, true)
        fun save(name: String, length: Long = bytes.size.toLong(), cancel: Boolean = false): WorkspaceImports.Item {
            val signal = CancellationSignal()
            return store.save(host, "/workspace", name, bytes.inputStream(), length, signal) { _, _, _ -> if (cancel) signal.cancel() }
        }
        // Bypass the preflight existence check: emulate a name claimed just before publication.
        val staged = File(root, "race.part").apply { writeText("new") }
        val folder = checkNotNull(item.file.parentFile)
        val existing = File(folder, "保留😀.txt").apply { writeText("existing") }
        val dangling = File(folder, "missing-link")
        Files.createSymbolicLink(dangling.toPath(), File(root, "absent").toPath())
        ParcelFileDescriptor.open(folder, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
            check(!ImportPublication.publish(staged, fd.fd, existing.name))
            check(!ImportPublication.publish(staged, fd.fd, dangling.name))
            check(existing.readText() == "existing" && Files.isSymbolicLink(dangling.toPath()) && staged.isFile)
            check(runCatching { ImportPublication.publish(staged, fd.fd, "../outside") }.isFailure)
            check(staged.isFile && !File(host, "outside").exists())
            val target = File(folder, "新文件😀.txt")
            check(ImportPublication.publish(staged, fd.fd, target.name))
            check(!staged.exists() && target.readText() == "new")
        }
        println("PASS no-replace publish, UTF-8, raced file and dangling link, traversal rejected")
        val changed = save(item.file.name)
        check(changed.file.name == "原 件 (1).txt")
        store.finish(changed, true)
        val originalTime = changed.file.lastModified()
        changed.file.writeBytes(ByteArray(bytes.size)); check(changed.file.setLastModified(originalTime))
        val kept = save("保留.dat"); store.finish(kept, true); check(store.keep(kept.file.path))
        val aborted = save("拒绝.txt"); store.finish(aborted, false); check(!aborted.file.exists())
        check(runCatching { save("取消", cancel = true) }.exceptionOrNull() is android.os.OperationCanceledException)
        fun diagnostic(input: java.io.InputStream, expected: Long): AttachmentAttempt.Failure {
            val attempt = AttachmentAttempt()
            val error = runCatching {
                store.save(host, "/workspace", "secret-file.txt", input, expected, CancellationSignal(), attempt) { _, _, _ -> }
            }.exceptionOrNull() as Exception
            return attempt.failure(error).also { check(!it.toString().contains("secret")) }
        }
        val short = diagnostic(bytes.inputStream(), 999)
        check(short.step == AttachmentAttempt.Step.CHECK_LENGTH && short.length == AttachmentAttempt.Length.SHORT)
        val long = diagnostic(bytes.inputStream(), 1)
        check(long.step == AttachmentAttempt.Step.CHECK_LENGTH && long.length == AttachmentAttempt.Length.LONG)
        val broken = object : java.io.InputStream() {
            override fun read(): Int = throw java.io.IOException("secret-file.txt", android.system.ErrnoException("secret", android.system.OsConstants.EIO))
        }
        val read = diagnostic(broken, -1)
        check(read.step == AttachmentAttempt.Step.READ && read.cause == AttachmentAttempt.Cause.IO && read.errno == android.system.OsConstants.EIO)
        val low = diagnostic(bytes.inputStream(), Long.MAX_VALUE)
        check(low.step == AttachmentAttempt.Step.SPACE && low.cause == AttachmentAttempt.Cause.SPACE)
        println("PASS redacted import diagnostics: short/long, stream failure, errno, space")
        check(runCatching { save("空间不足", Long.MAX_VALUE) }.exceptionOrNull() is WorkspaceImports.SpaceLow)
        check(File(root, "chat-import-index").listFiles()!!.none { it.extension == "part" })
        println("PASS temporary read, pipe, collision, cancel, reject, truncation, reserve")
        val redirected = save("redirect"); store.finish(redirected, true)
        check(redirected.file.delete()); Files.createSymbolicLink(redirected.file.toPath(), kept.file.toPath())
        val reopened = WorkspaceImports(root)
        SQLiteDatabase.create(null).use { db ->
            db.execSQL("CREATE TABLE composer(id INTEGER PRIMARY KEY, draft TEXT)")
            db.execSQL("CREATE TABLE conversations(id TEXT PRIMARY KEY, draft TEXT)")
            db.execSQL("CREATE TABLE messages(id TEXT PRIMARY KEY, role TEXT, blocks TEXT)")
            fun collect() {
                val all = reopened.candidates()
                val keep = DatabaseTransactions { db }.run { ChatGrantReferences.retained(it, all.values.toSet()) }
                check(reopened.discard(all.filterValues { it !in keep }))
            }
            db.execSQL("INSERT INTO composer VALUES(1,?)", arrayOf(item.reference()))
            val body = JSONArray().put(JSONObject().put("type", "text").put("text", item.reference())).toString()
            for (owner in listOf("a", "b")) db.execSQL("INSERT INTO messages VALUES(?,'user',?)", arrayOf(owner, body))
            collect(); check(item.file.isFile && reopened.candidates().size == 1)
            db.delete("messages", "id='a'", null); collect(); check(item.file.isFile)
            db.delete("messages", null, null); collect(); check(item.file.isFile)
            db.delete("composer", null, null); collect(); check(!item.file.exists())
        }
        check(changed.file.isFile && kept.file.isFile && Files.isSymbolicLink(redirected.file.toPath()))
        val other = File(root, "second").apply { check(mkdir()) }
        Files.createSymbolicLink(File(other, "导入文件").toPath(), host.toPath())
        check(runCatching { store.save(other, "/workspace", "escape", bytes.inputStream(), -1, CancellationSignal()) { _, _, _ -> } }.isFailure)
        check(!File(host, "escape").exists())
        println("PASS forks, draft, last release, modified same-size, explicitly kept, symlink boundaries")
    }
}
