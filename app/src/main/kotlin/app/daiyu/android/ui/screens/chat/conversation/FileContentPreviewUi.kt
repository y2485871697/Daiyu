package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.delivery.FileContentPreview
import app.daiyu.android.delivery.PreviewSheet
import top.yukonga.miuix.kmp.basic.Text

@Composable
internal fun FileContentPreviewBody(document: FileContentPreview) {
    val colors = conversationColors()
    var index by remember(document) { mutableIntStateOf(0) }
    if (document.sheets.size > 1) {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(bottom = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            document.sheets.forEachIndexed { i, sheet ->
                Text(sheet.name.ifBlank { "工作表 ${i + 1}" }, Modifier.clip(RoundedCornerShape(12.dp))
                    .background(colors.accent.copy(alpha = if (index == i) .14f else .04f))
                    .conversationClickable { index = i }.padding(horizontal = 12.dp, vertical = 8.dp),
                    fontSize = 13.sp, color = if (index == i) colors.accent else colors.muted, maxLines = 1)
            }
        }
    }
    val sheet = document.sheets.getOrNull(index)
    val count = remember(sheet) { sheet?.rows?.maxOfOrNull { it.size } ?: 0 }
    val label = when {
        sheet == null -> document.label
        document.sheets.size == 1 && sheet.name.isNotBlank() -> "${document.label} · ${sheet.name}"
        else -> document.label
    }
    val dimensions = if (sheet == null) "" else " · ${sheet.rows.size} 行 × $count 列"
    val clipped = if (document.partial || sheet?.partial == true) " · 仅显示部分内容" else ""
    Text(label + dimensions + clipped, Modifier.padding(bottom = 8.dp), color = colors.muted,
        fontSize = 12.sp, lineHeight = 17.sp)
    when {
        sheet != null && count > 0 -> key(index) { PreviewGrid(sheet, count) }
        document.sections.isEmpty() -> Text("没有可预览的内容", color = colors.muted)
        else -> LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            items(document.sections) { part ->
                Column(Modifier.fillMaxWidth()) {
                    if (part.title.isNotEmpty()) Text(part.title, color = colors.accent,
                        fontSize = 12.sp, fontWeight = FontWeight.Medium)
                    SelectionContainer { Text(part.text.ifBlank { "没有可预览的文字" },
                        fontSize = 15.sp, lineHeight = 23.sp, color = colors.text) }
                }
            }
        }
    }
}

/** One horizontal scroll for the header and all rows. Compose only the visible slice of wide sheets. */
@Composable
private fun PreviewGrid(sheet: PreviewSheet, count: Int) {
    val colors = conversationColors()
    val scroll = rememberScrollState()
    var selected by remember(sheet) { mutableStateOf<Pair<Int, Int>?>(null) }
    val widths = remember(sheet) {
        List(count) { col ->
            val units = sheet.rows.take(32).maxOf { row ->
                row.getOrNull(col).orEmpty().take(24).sumOf { if (it.code < 128) 1L else 2L }.toInt()
            }
            (units * 8 + 24).coerceIn(88, 196).dp
        }
    }
    Column(Modifier.fillMaxSize()) {
        selected?.let { (row, col) ->
            Row(Modifier.fillMaxWidth().padding(bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                SelectionContainer(Modifier.weight(1f).heightIn(max = 100.dp).verticalScroll(key(row, col) { rememberScrollState() })) {
                    Text(sheet.rows[row].getOrNull(col).orEmpty().ifEmpty { "（空）" }, color = colors.text, fontSize = 14.sp)
                }
                ConversationTextButton("收起", onClick = { selected = null })
            }
        }
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f).clip(RoundedCornerShape(12.dp))) {
            val density = LocalDensity.current
            val offsets = remember(widths, density) { widths.runningFold(0) { sum, w -> sum + with(density) { w.roundToPx() } } }
            val viewport = constraints.maxWidth
            val visible by remember(offsets, viewport, scroll) {
                derivedStateOf {
                    val left = scroll.value
                    val first = offsets.indexOfLast { it <= left }.coerceIn(0, count - 1)
                    val last = offsets.indexOfLast { it <= left + viewport }.coerceIn(first, count - 1)
                    first..last
                }
            }
            val total = with(density) { offsets.last().toDp() }
            @Composable fun GridRow(row: Int) {
                val tint = if (row == 0) colors.accent else colors.text
                Row(Modifier.width(total).heightIn(min = if (row == 0) 58.dp else 40.dp).background(tint.copy(alpha = when {
                    row == 0 -> .13f
                    row % 2 == 0 -> .045f
                    else -> .015f
                })), verticalAlignment = Alignment.CenterVertically) {
                    Spacer(Modifier.width(with(density) { offsets[visible.first].toDp() }))
                    for (col in visible) {
                        val coord = row to col
                        Text(sheet.rows[row].getOrNull(col).orEmpty(),
                            Modifier.width(widths[col]).background(colors.accent.copy(alpha = if (selected == coord) .14f else 0f))
                                .conversationClickable { selected = if (selected == coord) null else coord }
                                .padding(horizontal = 10.dp, vertical = 10.dp),
                            color = tint, fontWeight = if (row == 0) FontWeight.SemiBold else FontWeight.Normal,
                            fontSize = 13.sp, lineHeight = 18.sp, maxLines = if (row == 0) 2 else 1,
                            overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            Column(Modifier.fillMaxSize().horizontalScroll(scroll)) {
                GridRow(0)
                LazyColumn(Modifier.width(total).weight(1f)) {
                    items(sheet.rows.size - 1) { GridRow(it + 1) }
                }
            }
        }
    }
}
