package app.daiyu.android.attachments

import android.app.Activity
import android.app.AlertDialog
import android.net.Uri
import android.os.CancellationSignal
import android.provider.DocumentsContract
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import app.daiyu.android.ui.haptics.TouchHaptics
import app.daiyu.android.ui.haptics.setHapticClickListener
import app.daiyu.android.ui.haptics.setHapticNegativeButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

/** Non-modal progress; a provider is never re-opened automatically after a failure. */
internal class ImportPanel(private val activity: Activity, private val signal: CancellationSignal) {
    private val status = TextView(activity).apply { maxLines = 3; setTextColor(0xff202832.toInt()) }
    private var pending: ((Boolean) -> Unit)? = null
    private val retry = Button(activity).apply {
        text = "重试"; visibility = View.GONE
        setHapticClickListener { pending?.invoke(true) }
    }
    private val cancel = Button(activity).apply {
        text = "取消"
        // A pending decision declines just this file. During a read, stop the import.
        setHapticClickListener { pending?.invoke(false) ?: stop() }
    }
    private val row = LinearLayout(activity).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(24, 12, 16, 12); setBackgroundColor(0xffedf2f7.toInt())
        addView(status, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        addView(retry); addView(cancel)
    }
    private var closed = false
    private var dialog: AlertDialog? = null
    private fun show(message: String) {
        if (closed || signal.isCanceled || activity.isFinishing || activity.isDestroyed) return
        status.text = message
        if (row.parent == null) {
            val params = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP).apply { topMargin = (68 * activity.resources.displayMetrics.density).toInt() }
            activity.findViewById<ViewGroup>(android.R.id.content).addView(row, params)
        }
    }
    fun loading() { show("正在读取附件…") }
    fun report(name: String, bytes: Long, total: Long) {
        activity.runOnUiThread {
            val amount = if (total > 0) "${(100.0 * bytes / total).toInt()}%" else android.text.format.Formatter.formatFileSize(activity, bytes)
            if (pending == null) show("导入工作区 · $amount\n$name")
        }
    }
    suspend fun retry(error: Exception, skip: Boolean = false): Boolean {
        signal.throwIfCanceled()
        return suspendCancellableCoroutine { continuation ->
            show(when (error) {
                is WorkspaceImports.SpaceLow -> "工作区空间不足，请释放空间"
                is SecurityException -> "文件授权不可用，请重新选择或分享"
                else -> "附件读取失败，请检查来源或重新分享"
            })
            pending = { again ->
                pending = null
                retry.visibility = View.GONE; cancel.text = "取消"
                if (continuation.isActive) continuation.resume(again)
            }
            retry.visibility = View.VISIBLE
            cancel.text = if (skip) "跳过" else "取消"
        }
    }
    fun stop() { signal.cancel(); close() }
    fun close() {
        closed = true
        pending?.invoke(false); dialog?.cancel(); dialog = null
        (row.parent as? ViewGroup)?.removeView(row)
    }

    /** Read one level at a time. Only a file chosen from this tree is opened, never a recursive download. */
    suspend fun choose(tree: Uri): Uri? {
        val stack = mutableListOf(DocumentsContract.getTreeDocumentId(tree))
        var offset = 0
        while (true) {
            signal.throwIfCanceled()
            show("正在列出目录…")
            val children = withContext(Dispatchers.IO) {
                val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, stack.last())
                val columns = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE)
                checkNotNull(activity.contentResolver.query(uri, columns, null, null, null, signal)).use { cursor ->
                    val list = mutableListOf<Child>()
                    cursor.moveToPosition(offset - 1)
                    while (list.size <= PAGE && cursor.moveToNext()) {
                        signal.throwIfCanceled()
                        val id = checkNotNull(cursor.getString(0))
                        val label = cursor.getString(1).orEmpty().filterNot { it.isISOControl() }.take(160).ifBlank { "未命名" }
                        list += Child(id, label, cursor.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR)
                    }
                    if (list.isEmpty() && cursor.extras.getBoolean(DocumentsContract.EXTRA_LOADING)) error("loading")
                    list
                }
            }
            signal.throwIfCanceled()
            val options = children.take(PAGE).map { if (it.folder) "目录 · ${it.name}" else it.name }.toMutableList()
            val more = if (children.size > PAGE) options.size.also { options.add("下一页") } else -1
            val back = if (offset > 0) options.size.also { options.add("上一页") } else -1
            val up = if (stack.size > 1) options.size.also { options.add("返回上级目录") } else -1
            val choice = suspendCancellableCoroutine<Int> { c ->
                dialog = importChoiceDialog(activity, children.isEmpty(), options) { index ->
                    if (c.isActive) c.resume(index)
                }.show()
            }
            dialog = null
            when (choice) {
                -1 -> return null
                more -> offset += PAGE
                back -> offset -= PAGE
                up -> { stack.removeAt(stack.lastIndex); offset = 0 }
                else -> {
                    val entry = children[choice]
                    require(entry.id !in stack)
                    if (!entry.folder) return DocumentsContract.buildDocumentUriUsingTree(tree, entry.id)
                    stack.add(entry.id); offset = 0
                }
            }
        }
    }
    private data class Child(val id: String, val name: String, val folder: Boolean)
    companion object { private const val PAGE = 100 }
}

internal fun importChoiceDialog(activity: Activity, empty: Boolean, options: List<String>,
    choose: (Int) -> Unit): AlertDialog.Builder = AlertDialog.Builder(activity)
    .setTitle(if (empty) "目录为空" else "选择要导入的文件")
    .setItems(options.toTypedArray()) { dialog, index ->
        TouchHaptics.action((dialog as? AlertDialog)?.listView) { choose(index) }
    }
    .setHapticNegativeButton("取消") { _, _ -> choose(-1) }
    .setOnCancelListener { choose(-1) }
