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
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.text.format.Formatter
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

/** Android Open-with/share entry. Only transient sources require a copy. */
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
        val label = TextView(this).apply { text = "正在添加附件…"; gravity = android.view.Gravity.CENTER }
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000; isIndeterminate = true
        }
        val stop = Button(this).apply {
            text = "取消"
            setOnClickListener {
                isEnabled = false
                label.text = "正在取消…"
                receiving?.cancel()
                cancellation.cancel()
            }
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER
            val pad = (24 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
            addView(label); addView(bar, LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            addView(stop)
        })
        val sources = try { OpenedFileIntents.uris(intent) } catch (_: Exception) {
            trace(EntryPhase.SOURCES_REJECTED)
            notice("文件打开失败；请选择有效文件后重试"); finish(); return
        }
        trace(EntryPhase.SOURCES_ACCEPTED, count = sources.size)
        val conversation = (application as ChatApplication).controller.preferences.getString("selected", null)
        val store = OpenedFileStore(applicationContext)
        val grants = PlatformSafGrants(applicationContext)
        receiving = lifecycleScope.launch {
            val documents = mutableListOf<OpenedFileStore.Document>()
            var handedOff = false
            var failed = 0
            var lowSpace = false
            try {
                withContext(Dispatchers.IO) {
                    sources.forEachIndexed { index, uri ->
                        cancellation.throwIfCanceled()
                        try {
                            var lastUpdate = 0L
                            documents += store.import(uri, intent.type, Long.MAX_VALUE, cancellation, grants, intent.flags) { bytes, total ->
                                val now = android.os.SystemClock.elapsedRealtime()
                                if (bytes == 0L || now - lastUpdate >= 160L) {
                                    lastUpdate = now
                                    label.post {
                                        if (!isFinishing && !isDestroyed && !cancellation.isCanceled) {
                                            bar.isIndeterminate = total <= 0
                                            val amount = Formatter.formatShortFileSize(this@OpenAttachmentActivity, bytes)
                                            val expected = if (total > 0) {
                                                bar.progress = (bytes.toDouble() / total * bar.max).toInt().coerceIn(0, bar.max)
                                                " / " + Formatter.formatShortFileSize(this@OpenAttachmentActivity, total)
                                            } else ""
                                            label.text = "正在复制 ${index + 1}/${sources.size} · $amount$expected"
                                        }
                                    }
                                }
                            }
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (cancelled: android.os.OperationCanceledException) { throw cancelled }
                        catch (failure: Exception) {
                            failed++
                            if (failure is InsufficientAttachmentSpace || (failure is java.io.IOException &&
                                failure.message?.contains("ENOSPC") == true)) lowSpace = true
                            trace(EntryPhase.SOURCE_FAILED, when (failure) {
                                is SecurityException -> EntryReason.NO_READ_GRANT
                                is java.io.FileNotFoundException -> EntryReason.SOURCE_UNAVAILABLE
                                is IllegalArgumentException -> EntryReason.COPY_REJECTED
                                else -> EntryReason.COPY_FAILED
                            })
                        }
                    }
                }
                ensureActive()
                trace(EntryPhase.COPY_FINISHED, count = documents.size)
                val reason = if (lowSpace) "存储空间不足，请清理后重试" else "文件不可读或读取权限已失效"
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
