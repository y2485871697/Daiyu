package app.daiyu.android.ui.screens.chat.conversation

import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.daiyu.android.delivery.DeliveryActions
import app.daiyu.android.ui.screens.assistants.AssistantPreviewDialog
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text

private data class PdfPreviewPage(val index: Int, val count: Int, val image: Bitmap)

private fun openPdf(copy: File): PdfRenderer {
    val descriptor = ParcelFileDescriptor.open(copy, ParcelFileDescriptor.MODE_READ_ONLY)
    try {
        return PdfRenderer(descriptor)
    } catch (failure: Throwable) {
        runCatching { descriptor.close() }
        throw failure
    }
}

private fun PdfRenderer.renderPage(index: Int): PdfPreviewPage = openPage(index).use { page ->
    val ratio = 1600f / maxOf(page.width, page.height).coerceAtLeast(1)
    val image = Bitmap.createBitmap((page.width * ratio).toInt().coerceAtLeast(1),
        (page.height * ratio).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
    image.eraseColor(android.graphics.Color.WHITE)
    page.render(image, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
    PdfPreviewPage(index, pageCount, image)
}

/** Only the selected page is rendered; the verified, private copy lives until the sheet closes. */
@Composable
internal fun DeliveryPdfPreview(name: String, stage: suspend () -> File, onDismiss: () -> Unit,
    onExternalOpen: () -> Unit) {
    var index by remember { mutableIntStateOf(0) }
    var rendered by remember { mutableStateOf<PdfPreviewPage?>(null) }
    var failed by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    LaunchedEffect(retry) {
        var copy: File? = null
        try {
            // Record the staged copy before resuming on Main so a close during staging still cleans up.
            val document = withContext(Dispatchers.IO) { stage().also { copy = it } }
            snapshotFlow { index }.collect { requested ->
                rendered = withContext(Dispatchers.IO) { openPdf(document).use { it.renderPage(requested) } }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { copy?.let { DeliveryActions.discard(it) } }
        }
    }
    val page = rendered?.takeIf { !failed && it.index == index }
    val total = rendered?.count ?: 0
    fun turnPage(delta: Int) {
        val current = rendered ?: return
        val target = index + delta
        if (!failed && current.index == index && target in 0 until current.count) index = target
    }
    AssistantPreviewDialog(show = true, title = name, onDismiss = onDismiss, showCloseButton = false) {
        app.daiyu.android.diagnostics.ObserveDialogFrames("dialog")
        Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
            if (page != null) {
                Image(remember(page.image) { page.image.asImageBitmap() }, "PDF 第 ${page.index + 1} 页",
                    Modifier.fillMaxSize().testTag("delivery-pdf-page"), contentScale = ContentScale.Fit)
            } else if (failed) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("无法预览 PDF，请重试或用其他应用打开", textAlign = TextAlign.Center)
                    ConversationTextButton("重试", { failed = false; retry++ }, Modifier.heightIn(min = 44.dp))
                    ConversationTextButton("用其他应用打开", onExternalOpen, Modifier.heightIn(min = 44.dp))
                }
            } else {
                Text(if (total == 0) "正在核验 PDF…" else "正在加载第 ${index + 1} 页…")
            }
        }
        if (total > 0) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically) {
            if (total > 1) ConversationTextButton("上一页", { turnPage(-1) },
                Modifier.testTag("delivery-pdf-prev").heightIn(min = 44.dp), enabled = page != null && index > 0)
            Text("第 ${index + 1} 页 · 共 $total 页", Modifier.testTag("delivery-pdf-count"))
            if (total > 1) ConversationTextButton("下一页", { turnPage(1) },
                Modifier.testTag("delivery-pdf-next").heightIn(min = 44.dp), enabled = page != null && index < total - 1)
        }
    }
}
