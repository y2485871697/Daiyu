package app.daiyu.android.ui.screens.settings

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.appearance.IconSurfaceSample
import app.daiyu.android.appearance.iconSurfaceSnapshot
import app.daiyu.android.ui.haptics.clickable
import app.daiyu.android.ui.screens.assistants.assistantPreviewPalette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable internal fun IconSurfaceReport() {
    val context = LocalContext.current.applicationContext
    val colors = assistantPreviewPalette()
    var request by remember { mutableIntStateOf(0) }
    var samples by remember { mutableStateOf<List<IconSurfaceSample>?>(null) }
    LaunchedEffect(request, context) {
        samples = withContext(Dispatchers.IO) { runCatching { iconSurfaceSnapshot(context) }.getOrDefault(emptyList()) }
    }
    Column(Modifier.fillMaxWidth().background(settingsCardColor(), RoundedCornerShape(18.dp)).padding(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("系统图标核对", Modifier.weight(1f), color = colors.text, fontSize = 15.sp)
            Text("重新读取", Modifier.clickable { samples = null; request++ }.padding(10.dp), color = colors.accent, fontSize = 13.sp)
        }
        Text("只比较已保存的方案和系统返回的图像，不是桌面或分享面板截图。", fontSize = 12.sp, color = colors.toolbar)
        if (samples.isNullOrEmpty()) Text(if (samples == null) "读取中…" else "未能读取图标", color = colors.toolbar)
        samples.orEmpty().chunked(3).forEach { line ->
            Row(Modifier.fillMaxWidth()) {
                line.forEach { sample ->
                    Column(Modifier.weight(1f).padding(top = 14.dp).testTag("surface:${sample.label}"),
                        horizontalAlignment = Alignment.CenterHorizontally) {
                        sample.bitmap?.let { Image(it.asImageBitmap(), sample.label, Modifier.size(50.dp)) }
                        Text(sample.label, color = colors.text, fontSize = 12.sp)
                        Text(sample.result, color = colors.toolbar, fontSize = 11.sp)
                    }
                }
            }
        }
    }
}
