package app.daiyu.android.attachments

import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.diagnostics.RuntimeDiagnostics.AttachmentEntryPhase as EntryPhase
import app.daiyu.android.diagnostics.RuntimeDiagnostics.AttachmentEntryRoute as EntryRoute
import app.daiyu.android.diagnostics.RuntimeDiagnostics.AttachmentEntryReason as EntryReason
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.widget.TextView
import app.daiyu.android.platform.PlatformSafGrants
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import app.daiyu.android.ChatApplication
import app.daiyu.android.MainActivity
import kotlinx.coroutines.*

/** Keep durable reads and completed copies pinned until the editor accepts or rejects them. */
internal object OpenedAttachmentInbox {
    data class Batch(val conversation: String?, val documents: List<OpenedFileStore.Document>)
    private var pending: Batch? = null
    @Synchronized fun offer(batch: Batch): Boolean = if (pending != null) false else { pending = batch; true }
    @Synchronized fun take(): Batch? = pending.also { pending = null }
    @Synchronized fun hasPending() = pending != null
}

internal object OpenedFileIntents {
    const val MAX_FILES = 16
    @Suppress("DEPRECATION")
    fun uris(intent: Intent): List<Uri> {
        require(intent.action in setOf(Intent.ACTION_VIEW, Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE))
        val values = linkedSetOf<Uri>()
        fun add(uri: Uri?) {
            if (uri == null) return
            require(uri.toString().length <= 2048 && uri.scheme == "content" && !uri.authority.isNullOrBlank() &&
                uri.userInfo == null && uri.fragment == null && !android.provider.DocumentsContract.isTreeUri(uri))
            require(uri.toString().none { it.isISOControl() })
            values += uri
            require(values.size <= MAX_FILES)
        }
        add(intent.data)
        if (intent.action == Intent.ACTION_SEND) add(intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
        if (intent.action == Intent.ACTION_SEND_MULTIPLE) {
            val streams = intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty()
            require(streams.size <= MAX_FILES)
            streams.forEach(::add)
        }
        intent.clipData?.let { clip ->
            require(clip.itemCount <= MAX_FILES)
            repeat(clip.itemCount) { add(clip.getItemAt(it).uri) }
        }
        require(values.isNotEmpty())
        return values.toList()
    }
}

/** Android Open-with/share entry. Resolve the selected file while its descriptor is still available. */
class OpenAttachmentActivity : ComponentActivity() {
    private val cancellation = CancellationSignal()
    private var receiving: Job? = null
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (state != null) {
            trace(EntryPhase.RECEIVER_RECREATED)
            finish(); return // Never replay a partially received external Intent.
        }
        trace(EntryPhase.RECEIVER_STARTED)
        app.daiyu.android.diagnostics.WindowFramePerformance.install(this,
            (application as ChatApplication).controller.diagnostics, "attachment-receive")
        setContentView(TextView(this).apply { text = "正在添加引用…"; gravity = android.view.Gravity.CENTER })
        val sources = try { OpenedFileIntents.uris(intent) } catch (_: Exception) {
            trace(EntryPhase.SOURCES_REJECTED)
            notice("文件打开失败；请选择有效文件后重试"); finish(); return
        }
        trace(EntryPhase.SOURCES_ACCEPTED, count = sources.size)
        val controller = (application as ChatApplication).controller
        val conversation = controller.preferences.getString("selected", null)
        val store = OpenedFileStore(applicationContext)
        val grants = PlatformSafGrants(applicationContext)
        val panel = ImportPanel(this, cancellation)
        receiving = lifecycleScope.launch {
            val documents = mutableListOf<OpenedFileStore.Document>()
            var handedOff = false
            var failed = 0
            try {
                sources.forEach { uri ->
                    while (true) {
                        cancellation.throwIfCanceled()
                        panel.loading()
                        try {
                            withContext(Dispatchers.IO) {
                                documents += store.import(uri, intent.type, cancellation, grants, intent.flags,
                                    workspace = { controller.freezeConversationWorkspaceOnWorker(
                                        conversation?.let { app.daiyu.android.domain.ConversationId(it) }) }, progress = panel::report)
                            }
                            break
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (cancelled: android.os.OperationCanceledException) { throw cancelled }
                        catch (failure: Exception) {
                            trace(EntryPhase.SOURCE_FAILED, when (failure) {
                                is SecurityException -> EntryReason.NO_READ_GRANT
                                is java.io.FileNotFoundException -> EntryReason.SOURCE_UNAVAILABLE
                                is IllegalArgumentException -> EntryReason.COPY_REJECTED
                                else -> EntryReason.COPY_FAILED
                            })
                            if (!panel.retry(failure, sources.size > 1)) { failed++; break }
                        }
                    }
                }
                cancellation.throwIfCanceled()
                ensureActive()
                trace(EntryPhase.COPY_FINISHED, count = documents.size)
                val reason = "请检查文件来源、授权和工作区可用空间"
                if (documents.isEmpty()) { notice("未添加附件：$reason"); return@launch }
                if (failed > 0) notice("${documents.size} 个文件已接收，$failed 个未添加：$reason")
                // Start first; the actual handoff is made before this main-thread callback returns.
                startActivity(Intent(this@OpenAttachmentActivity, MainActivity::class.java)
                    .setAction("app.daiyu.android.OPEN_ATTACHMENTS")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
                handedOff = OpenedAttachmentInbox.offer(OpenedAttachmentInbox.Batch(conversation, documents.toList()))
                trace(if (handedOff) EntryPhase.HANDOFF_QUEUED else EntryPhase.HANDOFF_REJECTED, count = documents.size)
                if (!handedOff) notice("上一批附件尚未处理；请稍后重新打开")
            } catch (cancelled: android.os.OperationCanceledException) {
                trace(EntryPhase.RECEIVER_CANCELLED)
                throw CancellationException("attachment_cancelled").apply { initCause(cancelled) }
            } catch (cancelled: CancellationException) { trace(EntryPhase.RECEIVER_CANCELLED); throw cancelled }
            catch (_: Exception) { trace(EntryPhase.RECEIVER_FAILED); notice("附件接收失败，请重新打开文件") }
            finally {
                panel.close()
                if (!handedOff) withContext(NonCancellable + Dispatchers.IO) { store.finish(documents, false, grants) }
                finish()
            }
        }
    }
    override fun onStop() { super.onStop(); cancellation.cancel(); receiving?.cancel() }
    private fun trace(phase: EntryPhase, reason: EntryReason? = null, count: Int? = null) =
        RuntimeDiagnostics.attachmentEntry(EntryRoute.EXTERNAL_OPEN, phase, reason, count)

    private fun notice(text: String) { Toast.makeText(this, text, Toast.LENGTH_LONG).show() }
}
