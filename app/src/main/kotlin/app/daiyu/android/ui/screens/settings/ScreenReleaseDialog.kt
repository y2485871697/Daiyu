package app.daiyu.android.ui.screens.settings

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.progressSemantics
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.R
import app.daiyu.android.ui.app.DaiyuPalette
import app.daiyu.android.ui.app.LocalAppearanceDark
import app.daiyu.android.ui.components.PreviewDialog
import app.daiyu.android.ui.haptics.clickable
import app.daiyu.android.ui.icons.DaiyuIcon
import app.daiyu.android.update.*
import java.util.Locale
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

private fun megabytes(n: Long) = String.format(Locale.ROOT, "%.1f", n / 1048576.0)
private val ReleaseDownload.percent get() = "${bytes * 100 / requireNotNull(release.apk).size}%"

@Composable
private fun ScreenBar(task: ReleaseDownload, modifier: Modifier) {
    val fraction by animateFloatAsState(task.progress, tween(180), label = "screen-download")
    val accent = DaiyuPalette.switchTrack
    Box(modifier.clip(CircleShape).background(MiuixTheme.colorScheme.secondary).progressSemantics(task.progress)) {
        Box(Modifier.fillMaxHeight().fillMaxWidth(fraction).clip(CircleShape)
            .background(Brush.horizontalGradient(listOf(accent, Color(0xffb5a3cc)))))
    }
}

@Composable
internal fun ScreenReleaseStatus(checking: Boolean, task: ReleaseDownload?) {
    val label = if (checking) "检查中…" else when (task?.stage) {
        DownloadStage.RUNNING -> task.percent
        DownloadStage.PAUSED -> "已暂停 ${task.percent}"
        DownloadStage.VERIFYING -> "校验中…"
        DownloadStage.READY -> "下载完成"
        DownloadStage.ERROR -> "下载失败"
        null -> return
    }
    Column(horizontalAlignment = Alignment.End) {
        Text(label, fontSize = 13.sp, color = MiuixTheme.colorScheme.onSurfaceSecondary)
        if (!checking && task != null && task.stage in setOf(DownloadStage.RUNNING, DownloadStage.PAUSED))
            ScreenBar(task, Modifier.padding(top = 4.dp).width(70.dp).height(4.dp))
    }
}

@Composable
private fun ScreenProgress(task: ReleaseDownload, size: Long) {
    val muted = MiuixTheme.colorScheme.onSurfaceSecondary
    val speed = task.bytesPerSecond
    val paused = task.stage == DownloadStage.PAUSED
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text("${megabytes(task.bytes)} / ${megabytes(size)} MB", color = muted, fontSize = 14.sp)
        Text(task.percent, fontWeight = FontWeight.SemiBold, color = MiuixTheme.colorScheme.onSurface, fontSize = 17.sp)
    }
    ScreenBar(task, Modifier.padding(vertical = 10.dp).fillMaxWidth().height(9.dp))
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        val rate = when {
            paused -> "已暂停"
            speed <= 0 -> if (task.bytes == 0L) "正在连接…" else "计算速度中…"
            speed < 1048576 -> "${(speed / 1024).coerceAtLeast(1)} KB/s"
            else -> "${megabytes(speed)} MB/s"
        }
        Text(rate, color = muted, fontSize = 13.sp)
        if (paused) Text("进度已保留", color = muted, fontSize = 13.sp)
        else if (speed > 0) {
            val seconds = ((size - task.bytes + speed - 1) / speed).coerceAtLeast(1)
            Text(if (seconds < 60) "约剩 $seconds 秒" else "约剩 ${(seconds + 59) / 60} 分钟", color = muted, fontSize = 13.sp)
        }
    }
}

@Composable
internal fun ScreenReleaseDialog(release: ReleaseCheckResult.Available, installed: String?, task: ReleaseDownload?,
    active: () -> Boolean, dismiss: () -> Unit, notice: (String) -> Unit) {
    val context = LocalContext.current
    val colors = MiuixTheme.colorScheme
    val dark = LocalAppearanceDark.current
    val accent = DaiyuPalette.switchTrack
    val size = requireNotNull(release.apk).size
    val stage = task?.stage
    fun valid(): Boolean {
        val now = ScreenDownloads.state.value
        return active() && now?.stage == stage && (now == null || now.release == release)
    }
    val (title, left, right) = when (stage) {
        null -> Triple(if (installed == null) "下载代鱼虚拟屏？" else "发现虚拟屏新版本", "取消", "下载")
        DownloadStage.RUNNING -> Triple("正在下载", "取消下载", "暂停")
        DownloadStage.PAUSED -> Triple("下载已暂停", "取消下载", "继续下载")
        DownloadStage.ERROR -> Triple("下载失败", "取消", "重试")
        DownloadStage.VERIFYING -> Triple("正在校验安装包", "取消", "收起")
        DownloadStage.READY -> Triple("下载完成", "关闭", "安装")
    }
    PreviewDialog(dismiss, scrimColor = Color(0xff2e253e).copy(alpha = if (dark) .52f else .24f)) {
        val compact = maxHeight < 480.dp
        Column(Modifier.align(Alignment.Center).padding(horizontal = 18.dp, vertical = 12.dp)
            .widthIn(max = 350.dp).fillMaxWidth().clip(RoundedCornerShape(30.dp))
            .background(Brush.verticalGradient(listOf(if (dark) Color(0xff403450) else Color(0xfff2eefc), colors.surface, colors.surface)))
            .pointerInput(Unit) { detectTapGestures(onTap = {}) }.verticalScroll(rememberScrollState())
            .padding(bottom = 24.dp).testTag("screen-release-dialog"), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.fillMaxWidth().height(if (compact) 56.dp else 140.dp), contentAlignment = Alignment.Center) {
                if (!compact) Image(painterResource(R.drawable.screen_download), null, Modifier.size(238.dp, 140.dp))
                val icon = when (stage) {
                    DownloadStage.READY -> Icons.Rounded.Check
                    DownloadStage.ERROR -> Icons.Rounded.PriorityHigh
                    DownloadStage.PAUSED -> Icons.Rounded.Pause
                    else -> Icons.Rounded.FileDownload
                }
                Box(Modifier.then(if (compact) Modifier else Modifier.offset(31.dp, 22.dp)).size(42.dp)
                    .background(colors.surface, CircleShape).padding(3.dp)
                    .background(if (stage == DownloadStage.READY) Color(0xff248e78) else accent, CircleShape),
                    contentAlignment = Alignment.Center) { DaiyuIcon(icon, null, tint = Color.White) }
                if (task != null) Box(Modifier.align(Alignment.TopEnd).padding(6.dp).size(48.dp).clip(CircleShape)
                    .clickable(role = Role.Button, onClick = dismiss), contentAlignment = Alignment.Center) {
                    DaiyuIcon(Icons.Rounded.KeyboardArrowDown, "收起", tint = colors.onSurfaceSecondary)
                }
            }
            Column(Modifier.fillMaxWidth().padding(horizontal = 23.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(title, color = colors.onSurface, fontWeight = FontWeight.SemiBold, fontSize = 21.sp, textAlign = TextAlign.Center)
                Spacer(Modifier.height(12.dp))
                if (task != null && (stage == DownloadStage.RUNNING || stage == DownloadStage.PAUSED)) {
                    ScreenProgress(task, size)
                } else {
                    val detail = when (stage) {
                        DownloadStage.ERROR -> task?.error ?: "请检查网络后重试"
                        DownloadStage.VERIFYING -> "正在检查文件完整性与签名…"
                        DownloadStage.READY -> "请在系统安装界面完成安装。"
                        else -> if (installed == null) "在后台执行任务，不占用当前屏幕。" else "当前版本 v$installed"
                    }
                    Text(detail, color = colors.onSurfaceSecondary, fontSize = 14.sp, textAlign = TextAlign.Center, lineHeight = 21.sp)
                    Text("${release.tag}   ·   ${megabytes(size)} MB", Modifier.padding(top = 14.dp),
                        fontSize = 13.sp, color = colors.onSurfaceSecondary, textAlign = TextAlign.Center)
                }
                Row(Modifier.padding(top = 24.dp).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    ScreenButton(left, Modifier.weight(1f).testTag("screen-release-cancel"), false) {
                        if (valid()) {
                            if (task != null) ScreenDownloads.clear()
                            dismiss()
                        }
                    }
                    ScreenButton(right, Modifier.weight(1f).testTag("screen-release-primary"), true) {
                        if (valid()) when (stage) {
                            DownloadStage.VERIFYING -> dismiss()
                            DownloadStage.RUNNING -> ScreenDownloads.pause()
                            DownloadStage.READY -> if (ScreenDownloads.install(context, release)) dismiss() else {
                                notice("无法打开安装包，请检查安装权限或重新下载")
                                dismiss()
                            }
                            else -> ScreenDownloads.start(context, release)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ScreenButton(label: String, modifier: Modifier, primary: Boolean, onClick: () -> Unit) {
    val colors = MiuixTheme.colorScheme
    Box(modifier.clip(CircleShape).background(if (primary) DaiyuPalette.switchTrack else colors.surfaceContainerHigh)
        .clickable(role = Role.Button, onClick = onClick).heightIn(min = 48.dp).padding(6.dp), contentAlignment = Alignment.Center) {
        Text(label, color = if (primary) Color.White else colors.onSurfaceSecondary, fontWeight = FontWeight.Medium,
            fontSize = 16.sp, textAlign = TextAlign.Center)
    }
}
