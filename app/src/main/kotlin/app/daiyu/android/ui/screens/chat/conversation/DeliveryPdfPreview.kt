package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.ui.media.HoldPreviewPixels
import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text

private data class PdfPreviewDocument(val copy: File, val count: Int)

private fun openPdf(copy: File): PdfRenderer {
    val descriptor = ParcelFileDescriptor.open(copy, ParcelFileDescriptor.MODE_READ_ONLY)
    try {
        return PdfRenderer(descriptor)
    } catch (failure: Throwable) {
        runCatching { descriptor.close() }
        throw failure
    }
}

private fun PdfRenderer.renderPage(index: Int): Bitmap = openPage(index).use { page ->
    val ratio = 1600f / maxOf(page.width, page.height).coerceAtLeast(1)
    val image = Bitmap.createBitmap((page.width * ratio).toInt().coerceAtLeast(1),
        (page.height * ratio).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
    image.eraseColor(android.graphics.Color.WHITE)
    page.render(image, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
    image
}

/** Stage one verified copy for the lifetime of the sheet. Render only pages near the viewport. */
@Composable
internal fun DeliveryPdfPreview(name: String, stage: suspend () -> File, onDismiss: () -> Unit) {
    var document by remember { mutableStateOf<PdfPreviewDocument?>(null) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        var copy: File? = null
        try {
            // Record the staged copy before resuming on Main so a close during staging still cleans up.
            document = withContext(Dispatchers.IO) {
                val staged = stage().also { copy = it }
                val count = openPdf(staged).use { it.pageCount }
                check(count > 0)
                PdfPreviewDocument(staged, count)
            }
            awaitCancellation()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { copy?.let { DeliveryActions.discard(it) } }
        }
    }
    AssistantPreviewDialog(show = true, title = name, onDismiss = onDismiss, showCloseButton = false) {
        app.daiyu.android.diagnostics.ObserveDialogFrames("dialog")
        val loaded = document
        if (loaded == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(if (failed) "无法预览 PDF，请从文件菜单用其他应用打开" else "正在核验 PDF…",
                    textAlign = TextAlign.Center)
            }
        } else {
            PdfPreviewPager(loaded, Modifier.weight(1f))
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PdfPreviewPager(document: PdfPreviewDocument, modifier: Modifier) {
    val pager = rememberPagerState(pageCount = { document.count })
    HorizontalPager(
        state = pager,
        modifier = modifier.fillMaxWidth().testTag("delivery-pdf-pager"),
        userScrollEnabled = document.count > 1,
        beyondViewportPageCount = 1,
    ) { index ->
        PdfPreviewPage(document, index)
    }
    Text("第 ${pager.settledPage + 1} 页 · 共 ${document.count} 页",
        Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 4.dp).testTag("delivery-pdf-count"),
        textAlign = TextAlign.Center)
}

@Composable
private fun PdfPreviewPage(document: PdfPreviewDocument, index: Int) {
    var image by remember(document, index) { mutableStateOf<Bitmap?>(null) }
    HoldPreviewPixels(image)
    var failed by remember(document, index) { mutableStateOf(false) }
    LaunchedEffect(document, index) {
        try {
            image = withContext(Dispatchers.IO) { openPdf(document.copy).use { it.renderPage(index) } }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
        }
    }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        val bitmap = image
        if (bitmap != null) {
            Image(remember(bitmap) { bitmap.asImageBitmap() }, "PDF 第 ${index + 1} 页",
                Modifier.fillMaxSize().testTag("delivery-pdf-page:${index + 1}"), contentScale = ContentScale.Fit)
        } else {
            Text(if (failed) "无法预览第 ${index + 1} 页" else "正在加载第 ${index + 1} 页…")
        }
    }
}
