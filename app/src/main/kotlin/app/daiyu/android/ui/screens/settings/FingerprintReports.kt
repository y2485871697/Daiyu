package app.daiyu.android.ui.screens.settings

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.ui.components.DaiyuConfirmDialog
import app.daiyu.android.ui.components.rememberBottomSheetAction
import app.daiyu.android.ui.components.settingsOptionCardSurface
import app.daiyu.android.ui.components.usagePalette
import app.daiyu.android.ui.haptics.clickable
import app.daiyu.android.ui.icons.DaiyuIcon
import app.daiyu.android.ui.icons.DaiyuIcons
import app.daiyu.android.ui.icons.ModelBrandIcon
import app.daiyu.android.ui.icons.modelNameOpticalAlignment
import app.daiyu.android.ui.screens.chat.conversation.ChatSelectionSheet
import java.util.Locale
import kotlin.math.roundToInt
import top.yukonga.miuix.kmp.basic.Text

@Composable
private fun Track(fraction: Float, tint: Color, modifier: Modifier = Modifier) {
    val fill by animateFloatAsState(fraction.coerceIn(0f, 1f), tween(280), label = "fingerprint-progress")
    Box(modifier.fillMaxWidth().height(7.dp).background(usagePalette().bubble, CircleShape)) {
        Spacer(Modifier.fillMaxHeight().fillMaxWidth(fill).background(tint, CircleShape))
    }
}

@Composable
internal fun FingerprintRunning(run: FingerprintProgress) {
    val colors = usagePalette()
    val request = run.request
    val phase = when {
        run.stopping -> "正在停止"
        run.comparing -> "提取指纹并比对指纹库"
        run.probing -> "探测分词器"
        request.groups.size == 1 -> "采集模型回答"
        request.parallel -> "并行采样"
        else -> "依次采样"
    }
    FingerprintHero("正在检测", busy = true)
    Column(Modifier.padding(horizontal = 16.dp).fillMaxWidth().settingsOptionCardSurface().padding(19.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(request.label, Modifier.weight(1f).padding(end = 12.dp), color = colors.text, fontSize = 17.sp,
                fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("${(run.fraction * 100).roundToInt()}%", color = colors.onSecondaryContainer, fontSize = 16.sp)
        }
        Track(run.fraction, colors.accent, Modifier.padding(top = 17.dp, bottom = 9.dp))
        request.groups.forEach { index ->
            val lane = run.lanes[index] ?: FingerprintLane.WAITING
            val received = lane == FingerprintLane.RECEIVED
            val tint = if (received) Color(if (colors.dark) 0xff87cdbc else 0xff3e8177) else colors.toolbar
            Row(Modifier.fillMaxWidth().heightIn(min = 51.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(15.dp)) {
                Text("第 ${index + 1} 组", color = tint, fontSize = 15.sp)
                if (lane == FingerprintLane.SAMPLING) {
                    LinearProgressIndicator(modifier = Modifier.weight(1f).height(6.dp), color = colors.accent,
                        trackColor = colors.bubble)
                } else Track(if (received) 1f else 0f, tint, Modifier.weight(1f))
                val label = when (lane) {
                    FingerprintLane.WAITING -> "等待中"
                    FingerprintLane.SAMPLING -> "采样中"
                    FingerprintLane.RECEIVED -> "已读取"
                }
                Text(label, color = tint, fontSize = 14.sp)
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 13.dp).semantics { liveRegion = LiveRegionMode.Polite },
            horizontalArrangement = Arrangement.spacedBy(9.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(17.dp), color = colors.accent, strokeWidth = 2.dp)
            Text(phase, fontSize = 15.sp, color = colors.onSecondaryContainer)
        }
    }
}

internal fun LazyListScope.fingerprintResult(report: FingerprintRecord) {
    val ranking = report.result.ranking
    val best = ranking.first().first
    // A partial sample or an exact replay may have a rank but no calibrated probability.
    val scored = ranking.all { it.second.isFinite() }
    val section = when {
        scored -> "指纹相似度"
        report.result.accepted < 3 -> "指纹排名 · 有效样本不足 3 组"
        else -> "指纹排名 · 暂无概率"
    }
    val request = report.request
    item {
        val colors = usagePalette()
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            Row(Modifier.padding(vertical = 17.dp, horizontal = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("检测结果", Modifier.weight(1f), color = colors.text, fontWeight = FontWeight.SemiBold, fontSize = 20.sp)
                FingerprintChip(if (request.choice == null) "手动输入" else "自动采样")
            }
            Column(Modifier.fillMaxWidth().settingsOptionCardSurface().padding(19.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("最接近的模型", Modifier.weight(1f), fontSize = 15.sp, color = colors.toolbar)
                    Text("采纳 ${report.result.accepted} / ${request.groups.size} 组", fontSize = 14.sp, color = colors.toolbar)
                }
                Row(Modifier.padding(top = 13.dp, bottom = 18.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    ModelBrandIcon(best, Modifier.size(27.dp), tint = colors.accent)
                    Text(best, Modifier.modelNameOpticalAlignment(), color = colors.text,
                        fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                }
                FingerprintMosaic(best, rows = 5, modifier = Modifier.fillMaxWidth())
                request.choice?.let { ResultValue("检测模型", it.label) }
                report.result.tokenizer?.takeIf { it.isNotBlank() }?.let { ResultValue("分词器", it) }
            }
            Text(section, Modifier.padding(start = 6.dp, top = 21.dp, bottom = 10.dp),
                color = colors.toolbar, fontSize = 15.sp, fontWeight = FontWeight.Medium)
        }
    }
    items(ranking.size) { index ->
        val colors = usagePalette()
        val (name, score) = ranking[index]
        val tint = colors.accent.copy(alpha = when (index) { 0 -> 1f; 1 -> .72f; else -> .52f })
        val value = when {
            !scored -> "第 ${index + 1} 名"
            score > 0 && score < .001 -> "<0.1%"
            else -> String.format(Locale.ROOT, "%.1f%%", score * 100)
        }
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)
            .settingsOptionCardSurface(first = index == 0, last = index == ranking.lastIndex)
            .padding(horizontal = 19.dp).padding(top = 18.dp, bottom = if (index == ranking.lastIndex) 21.dp else 1.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(name, Modifier.weight(1f).padding(end = 8.dp), fontSize = 15.sp, color = colors.text)
                Text(value, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = colors.onSecondaryContainer)
            }
            if (scored) Track(score.toFloat(), tint, Modifier.padding(top = 10.dp))
        }
    }
}

@Composable
private fun ResultValue(label: String, value: String) {
    val colors = usagePalette()
    Row(Modifier.fillMaxWidth().padding(top = 13.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        Text(label, color = colors.toolbar, fontSize = 14.sp)
        Text(value, Modifier.weight(1f), color = colors.text, fontSize = 14.sp, textAlign = TextAlign.End)
    }
}

@Composable
internal fun FingerprintSheet(panel: FingerprintPanel, ui: FingerprintUi, dismiss: () -> Unit) {
    val colors = usagePalette()
    when (panel) {
        FingerprintPanel.COUNT, FingerprintPanel.TOKENIZER -> {
            val count = panel == FingerprintPanel.COUNT
            ChatSelectionSheet(if (count) "采样次数" else "分词器探测", dismiss, showCloseButton = false) {
                Text(if (count) "每次采样会让模型生成一组数字。多采几组，可以减少单次回答的随机波动。"
                    else "开启后会额外发送探测请求，通过比较同一段文字的输入词元数量来识别分词器。",
                    Modifier.padding(horizontal = 5.dp, vertical = 7.dp), color = colors.text,
                    fontSize = 16.sp, lineHeight = 26.sp)
            }
        }
        FingerprintPanel.LIBRARY -> ChatSelectionSheet("模型指纹库", dismiss, showCloseButton = false) {
            LazyColumn(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                items(ui.library.size) { index ->
                    val name = ui.library[index]
                    Column(Modifier.fillMaxWidth().border(1.dp, colors.line, RoundedCornerShape(17.dp)).padding(15.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            ModelBrandIcon(name, Modifier.size(23.dp), tint = colors.accent)
                            Text(name, Modifier.modelNameOpticalAlignment(), color = colors.text,
                                fontSize = 16.sp, fontWeight = FontWeight.Medium)
                        }
                        FingerprintMosaic(name, rows = 3, modifier = Modifier.fillMaxWidth().padding(top = 14.dp))
                    }
                }
            }
        }
        FingerprintPanel.HISTORY -> HistorySheet(ui, dismiss)
        FingerprintPanel.CLEAR -> DaiyuConfirmDialog(title = "清空检测记录？", message = "", confirmText = "清空",
            destructive = true, preview = true, showCloseButton = false,
            onConfirm = { ui.history.clear(); dismiss() }, onDismiss = { ui.panel = FingerprintPanel.HISTORY })
        else -> Unit
    }
}

@Composable
private fun HistorySheet(ui: FingerprintUi, dismiss: () -> Unit) {
    val colors = usagePalette()
    ChatSelectionSheet("检测记录", dismiss, showCloseButton = false, footer = {
        if (ui.history.isNotEmpty()) {
            val finish = rememberBottomSheetAction()
            Box(Modifier.fillMaxWidth().padding(top = 9.dp).clip(RoundedCornerShape(14.dp))
                .clickable(role = Role.Button) { finish { ui.panel = FingerprintPanel.CLEAR } }.heightIn(min = 48.dp),
                contentAlignment = Alignment.Center) {
                Text("清空记录", fontSize = 16.sp, color = Color(if (colors.dark) 0xffefa4b7 else 0xffa54e68))
            }
        }
    }) {
        val finish = rememberBottomSheetAction()
        if (ui.history.isEmpty()) {
            Column(Modifier.fillMaxWidth().padding(vertical = 24.dp), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                DaiyuIcon(DaiyuIcons.Timestamp, null, tint = colors.accent, size = 38.dp)
                Text("暂无检测记录", color = colors.toolbar, fontSize = 16.sp)
            }
        } else LazyColumn(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(9.dp)) {
            items(ui.history.size) { index ->
                val record = ui.history[index]
                val request = record.request
                val shape = RoundedCornerShape(17.dp)
                Row(Modifier.fillMaxWidth().clip(shape).border(1.dp, colors.line, shape)
                    .clickable(role = Role.Button) { finish { dismiss(); ui.open(record) } }.padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(11.dp)) {
                    if (request.choice == null) DaiyuIcon(DaiyuIcons.Edit, null, tint = colors.accent)
                    else ModelBrandIcon(request.choice.selection.record.id, Modifier.size(24.dp), tint = colors.accent)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(request.label,
                            if (request.choice == null) Modifier else Modifier.modelNameOpticalAlignment(),
                            fontSize = 16.sp, fontWeight = FontWeight.Medium, color = colors.text,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("${record.time}  ·  ${request.groups.size} 组采样", color = colors.toolbar, fontSize = 14.sp)
                    }
                    DaiyuIcon(DaiyuIcons.ChevronRight, null, tint = colors.toolbar, size = 18.dp)
                }
            }
        }
    }
}
