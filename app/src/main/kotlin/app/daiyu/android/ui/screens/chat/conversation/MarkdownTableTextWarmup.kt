package app.daiyu.android.ui.screens.chat.conversation

import android.os.Build
import android.os.Trace
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.MultiParagraphIntrinsics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.resolveDefaults
import androidx.compose.ui.text.style.TextAlign
import app.daiyu.android.MarkdownBlock
import app.daiyu.android.MarkdownInline
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal fun markdownTableCellStyle(style: TextStyle, alignment: MarkdownBlock.Alignment, header: Boolean): TextStyle =
    style.copy(textAlign = when (alignment) {
        MarkdownBlock.Alignment.LEFT -> TextAlign.Left
        MarkdownBlock.Alignment.CENTER -> TextAlign.Center
        MarkdownBlock.Alignment.RIGHT -> TextAlign.Right
    }, fontWeight = if (header) FontWeight.Bold else FontWeight.Normal)

internal data class MarkdownTableWarmCell(val text: String, val alignment: MarkdownBlock.Alignment, val header: Boolean)

/** Keep both the composition scan and the submitted burst bounded on long replies. */
internal fun markdownTableWarmCells(blocks: List<MarkdownBlock>): Set<MarkdownTableWarmCell> = buildSet {
    var examined = 0
    var characters = 0
    for (index in 0 until minOf(blocks.size, 64)) {
        val block = blocks[index]
        if (block !is MarkdownBlock.Table || !block.headerVisible || block.widthHeader != null ||
            block.header.size > 32 || block.rows.size < 3) continue
        for (rowIndex in 0..block.rows.size) {
            val row = if (rowIndex == 0) block.header else block.rows[rowIndex - 1]
            for ((column, cell) in row.withIndex()) {
                if (++examined > 256) return@buildSet
                val text = (cell.singleOrNull() as? MarkdownInline.Text)?.text ?: continue
                if (text.length !in 4..256) continue
                if (characters + text.length > 4096) continue
                if (add(MarkdownTableWarmCell(text, block.alignment[column], rowIndex == 0))) {
                    characters += text.length
                    if (size >= 128 || characters > 4092) return@buildSet
                }
            }
        }
    }
}

private val tableTextWarmup by lazy {
    ThreadPoolExecutor(1, 1, 5L, TimeUnit.SECONDS, ArrayBlockingQueue(2),
        { task -> Thread(task, "MarkdownTableText").apply { priority = Thread.NORM_PRIORITY - 1 } },
        ThreadPoolExecutor.DiscardOldestPolicy()).apply { allowCoreThreadTimeOut(true) }
}
internal val LocalTableTextWarmup = staticCompositionLocalOf {
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && Runtime.getRuntime().availableProcessors() >= 4
}

/**
 * Start before composing/measuring the restored body, not from each cell's BasicText.
 * Like Compose's Android background text measurement, this warms the platform shaping
 * cache using intrinsic widths. It does not supply widths, layouts or draw receipts to UI.
 */
@Composable
internal fun WarmRestoredMarkdownTableText(blocks: List<MarkdownBlock>, style: TextStyle) {
    if (!LocalTableTextWarmup.current) return
    val cells = remember(blocks) { markdownTableWarmCells(blocks) }
    if (cells.isEmpty()) return
    val density = LocalDensity.current
    val direction = LocalLayoutDirection.current
    val resolver = LocalFontFamilyResolver.current
    // Submit before the restored body's measure pass, only for a committed composition.
    // Never wait for a worker. Drop stale queued batches when their page leaves.
    DisposableEffect(cells, style, density, direction, resolver) {
        val batch = Runnable {
            Trace.beginSection("MarkdownTableTextWarmup")
            try {
                Snapshot.withMutableSnapshot {
                    val styles = mutableMapOf<Pair<MarkdownBlock.Alignment, Boolean>, TextStyle>()
                    for (cell in cells) {
                        val cellStyle = styles.getOrPut(cell.alignment to cell.header) {
                            resolveDefaults(markdownTableCellStyle(style, cell.alignment, cell.header), direction)
                        }
                        MultiParagraphIntrinsics(AnnotatedString(cell.text), cellStyle, emptyList(), density,
                            resolver).maxIntrinsicWidth
                    }
                }
            } catch (_: Exception) {
                // Optional warmup: native layout below remains authoritative on a miss.
            } finally {
                Trace.endSection()
            }
        }
        tableTextWarmup.execute(batch)
        onDispose { tableTextWarmup.remove(batch) }
    }
}
