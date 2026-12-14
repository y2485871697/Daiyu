package app.daiyu.android.ui.screens.settings

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.progressSemantics
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.daiyu.android.R
import app.daiyu.android.ui.app.DaiyuPalette
import app.daiyu.android.ui.app.LocalAppearanceDark
import app.daiyu.android.ui.components.PreviewDialog
import app.daiyu.android.ui.haptics.clickable
import app.daiyu.android.ui.icons.DaiyuIcon
import app.daiyu.android.ui.icons.DaiyuIcons
import app.daiyu.android.update.*
import java.util.Locale
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

private fun mb(n: Long) = String.format(Locale.ROOT, "%.1f", n / 1048576.0)
internal fun Context.updatePrefs() = getSharedPreferences("release-reminders", Context.MODE_PRIVATE)

@Composable
internal fun ReleaseDialog(release: ReleaseCheckResult.Available, current: () -> Boolean, dismiss: () -> Unit) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val download by ReleaseDownloads.state.collectAsState()
    val task = download?.takeIf { it.release == release }
    val stage = task?.stage
    val colors = MiuixTheme.colorScheme
    val dark = LocalAppearanceDark.current
    val accent = DaiyuPalette.switchTrack
    val tint = if (dark) Color(0xffdcd2fc) else Color(0xff695878)
    var expanded by remember(release) { mutableStateOf(false) }
    val lines = remember(release.notes) {
        release.notes.take(16000).lineSequence().map { it.trim().trimStart('#', '-', '*', '•', ' ').trimEnd('*') }
            .filter { it.isNotBlank() }.take(100).toList().ifEmpty { listOf("本次发布未提供更新日志。") }
    }
    fun notice(message: String) = Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    fun active() = current() && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
        ReleaseDownloads.state.value?.stage == stage && (stage == null || ReleaseDownloads.state.value?.release == release)
    fun openPage() {
        if (!active()) return
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(release.page)).addCategory(Intent.CATEGORY_BROWSABLE))
            dismiss()
        } catch (_: Exception) { notice("无法打开发布页") }
    }
    val title = when (stage) {
        null -> if (release.comparison == null) "版本信息" else "发现新版本"
        DownloadStage.RUNNING -> "正在下载"
        DownloadStage.PAUSED -> "下载已暂停"
        DownloadStage.VERIFYING -> "正在校验安装包"
        DownloadStage.ERROR -> "下载失败"
        DownloadStage.READY -> "下载完成"
    }
    val secondary = when (stage) {
        null -> if (release.comparison == null) "稍后" else "跳过此版本"
        DownloadStage.RUNNING -> "后台下载"
        DownloadStage.PAUSED, DownloadStage.ERROR -> "取消下载"
        DownloadStage.READY -> "稍后安装"
        DownloadStage.VERIFYING -> "收起"
    }
    val primary = when (stage) {
        null -> if (release.apk == null) "查看更新" else "立即下载"
        DownloadStage.RUNNING -> "暂停下载"
        DownloadStage.PAUSED -> "继续下载"
        DownloadStage.ERROR -> "重新下载"
        DownloadStage.READY -> "立即安装"
        DownloadStage.VERIFYING -> "校验中…"
    }
    PreviewDialog(dismiss, scrimColor = Color.Black.copy(alpha = if (dark) .52f else .31f)) {
        val compact = maxHeight < 510.dp
        val logHeight = maxHeight * .34f
        Column(Modifier.align(Alignment.Center).padding(horizontal = 16.dp, vertical = 12.dp)
            .widthIn(max = 368.dp).fillMaxWidth().clip(RoundedCornerShape(30.dp)).background(colors.surface)
            .pointerInput(Unit) { detectTapGestures(onTap = {}) }, horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.fillMaxWidth().background(Brush.verticalGradient(listOf(
                if (dark) Color(0xff382e4c) else Color(0xffede6fa), colors.surface)))) {
                Column(Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    if (!compact) ReleaseSky(dark, stage)
                    Text(if (release.comparison == null) "当前版本标识无法比较" else title,
                        Modifier.padding(horizontal = 45.dp).testTag("release-result"), color = colors.onSurface,
                        fontSize = 22.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center, lineHeight = 30.sp)
                    Text("代鱼 ${release.tag}" + (release.apk?.let { "   ·   ${mb(it.size)} MB" } ?: ""),
                        Modifier.padding(horizontal = 20.dp, vertical = 4.dp), fontSize = 14.sp, color = colors.onSurfaceSecondary,
                        maxLines = 2, textAlign = TextAlign.Center)
                }
                Box(Modifier.align(Alignment.TopEnd).padding(5.dp).size(44.dp).clip(CircleShape)
                    .testTag("release-dismiss").clickable(role = Role.Button, onClick = dismiss), contentAlignment = Alignment.Center) {
                    DaiyuIcon(DaiyuIcons.Close, "关闭", tint = colors.onSurfaceSecondary, size = 18.dp)
                }
            }
            Column(Modifier.weight(1f, fill = false).fillMaxWidth().padding(horizontal = 22.dp)) {
                Row(Modifier.fillMaxWidth().heightIn(min = 42.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("更新日志", Modifier.weight(1f), color = colors.onSurface, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                    if (lines.size > 3) Text(if (expanded) "收起 ︿" else "展开全部 ﹀", Modifier.testTag("release-expand")
                        .clickable(role = Role.Button) { expanded = !expanded }.padding(vertical = 10.dp), color = tint, fontSize = 13.sp)
                }
                key(expanded) {
                    Column(Modifier.heightIn(max = logHeight).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (line in if (expanded) lines else lines.take(3)) {
                            Row {
                                Text("•", Modifier.width(16.dp), color = accent, fontSize = 15.sp, lineHeight = 22.sp)
                                Text(line, color = colors.onSurfaceSecondary, fontSize = 14.sp, lineHeight = 22.sp)
                            }
                        }
                        if (release.apk == null && release.comparison != null) Text("未找到唯一的主应用安装包，请前往发布页查看。",
                            color = colors.onSurfaceSecondary, fontSize = 13.sp)
                    }
                }
            }
            Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = if (compact) 10.dp else 20.dp)) {
                if (task != null && stage != DownloadStage.ERROR) {
                    val fraction by animateFloatAsState(task.progress, tween(180), label = "release-progress")
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("${mb(task.bytes)} / ${mb(requireNotNull(release.apk).size)} MB", fontSize = 13.sp, color = colors.onSurfaceSecondary)
                        Text("${(task.progress * 100).toInt()}%", color = tint, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    }
                    Box(Modifier.padding(top = 8.dp, bottom = 12.dp).fillMaxWidth().height(8.dp).clip(CircleShape)
                        .background(if (dark) Color(0xff393347) else Color(0xffece7f5)).testTag("release-progress").progressSemantics(task.progress)) {
                        Box(Modifier.fillMaxWidth(fraction).fillMaxHeight().clip(CircleShape).background(accent))
                    }
                }
                if (task?.error != null) Text(task.error, Modifier.padding(bottom = 10.dp), color = colors.error, fontSize = 13.sp)
                if (stage == DownloadStage.READY || stage == DownloadStage.ERROR || (expanded && stage == null)) {
                    Text(if (stage == DownloadStage.READY) "删除安装包" else "查看发布页", Modifier.align(Alignment.CenterHorizontally)
                        .clickable(role = Role.Button) {
                            if (active()) {
                                if (stage == DownloadStage.READY) { ReleaseDownloads.clear(); dismiss() } else openPage()
                            }
                        }.padding(8.dp), color = tint, fontSize = 13.sp)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    ReleaseButton(secondary, Modifier.weight(1f).testTag("release-secondary"),
                        if (dark) Color(0xff2b283a) else Color(0xfff4f0fb), tint) {
                        if (active()) {
                            when (stage) {
                                null -> if (release.comparison != null) {
                                    context.updatePrefs().edit().putString("skipped", release.tag).apply()
                                    notice("已跳过 ${release.tag}，仍可手动检查更新")
                                }
                                DownloadStage.PAUSED, DownloadStage.ERROR -> ReleaseDownloads.clear()
                                DownloadStage.RUNNING -> notice("可在「APP 信息与更新」中查看进度")
                                else -> Unit
                            }
                            dismiss()
                        }
                    }
                    ReleaseButton(primary, Modifier.weight(1.06f).testTag("release-open"), accent, Color.White,
                        enabled = stage != DownloadStage.VERIFYING) {
                        if (active()) when (stage) {
                            DownloadStage.RUNNING -> ReleaseDownloads.pause()
                            DownloadStage.READY -> if (!ReleaseDownloads.install(context, release)) notice("无法打开安装包，请检查安装权限或重新下载")
                            DownloadStage.VERIFYING -> Unit
                            else -> if (release.apk == null) openPage() else ReleaseDownloads.start(context, release)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ReleaseButton(label: String, modifier: Modifier, background: Color, foreground: Color,
    enabled: Boolean = true, click: () -> Unit) {
    Box(modifier.clip(RoundedCornerShape(18.dp)).background(background).clickable(enabled = enabled, role = Role.Button, onClick = click)
        .heightIn(min = 48.dp).padding(5.dp), contentAlignment = Alignment.Center) {
        Text(label, color = foreground, fontSize = 15.sp, fontWeight = FontWeight.Medium, textAlign = TextAlign.Center)
    }
}

@Composable
private fun ReleaseSky(dark: Boolean, stage: DownloadStage?) {
    Box(Modifier.fillMaxWidth().height(100.dp), contentAlignment = Alignment.Center) {
        Canvas(Modifier.matchParentSize()) {
            val star = if (dark) Color(0xffe7d7ff) else Color(0xffae99cc)
            val w = size.width
            val h = size.height
            drawCircle(Color.White.copy(alpha = if (dark) .05f else .3f), h * .70f)
            drawCircle(Color.White.copy(alpha = .27f), h * .49f, style = Stroke(1.dp.toPx()))
            val path = Path().apply {
                moveTo(0f, h * .79f); cubicTo(w * .22f, h * .27f, w * .56f, h * 1.35f, w * .77f, h * .34f)
            }
            drawPath(path, star.copy(alpha = .63f), style = Stroke(1.4.dp.toPx(),
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(2.dp.toPx(), 5.dp.toPx()))))
            for ((x,y) in listOf(.28f to .26f, .17f to .48f, .68f to .68f, .85f to .61f)) {
                val p = Offset(x*w, y*h)
                val r = if (x == .28f) 6.dp.toPx() else 4.dp.toPx()
                drawLine(star, p - Offset(r,0f), p + Offset(r,0f), 1.6.dp.toPx())
                drawLine(star, p - Offset(0f,r), p + Offset(0f,r), 1.6.dp.toPx())
            }
            val plane = Path().apply {
                moveTo(w*.72f, h*.26f); lineTo(w*.81f,h*.12f); lineTo(w*.79f,h*.41f); lineTo(w*.77f,h*.30f); close()
            }
            drawPath(plane, star)
            drawLine(Color(0xff88769e), Offset(w*.77f,h*.30f),Offset(w*.81f,h*.12f), 1.dp.toPx())
            if (dark) {
                drawCircle(Color(0xfff0ddbf), 9.dp.toPx(), Offset(w*.15f,h*.18f))
                drawCircle(Color(0xff372d4a), 8.dp.toPx(), Offset(w*.16f,h*.15f))
            }
        }
        Box(Modifier.size(74.dp)) {
            Image(painterResource(R.drawable.ic_daiyu_cat_mark), null,
                Modifier.fillMaxSize().clip(RoundedCornerShape(23.dp)).background(Brush.linearGradient(listOf(Color(0xffae9ec3),Color(0xff716082)))))
            Box(Modifier.align(Alignment.BottomEnd).offset(5.dp, 3.dp).size(28.dp).background(if (dark) Color(0xffded3f4) else Color.White, CircleShape),
                contentAlignment = Alignment.Center) {
                Text(when (stage) { DownloadStage.READY -> "✓"; DownloadStage.RUNNING -> "↓"; DownloadStage.PAUSED -> "Ⅱ"; else -> "↑" },
                    color = Color(0xff705e85), fontWeight = FontWeight.Bold, fontSize = 17.sp)
            }
        }
    }
}
