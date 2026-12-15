package app.daiyu.android.ui.screens.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.ui.components.subagent.conversationAgentColors
import app.daiyu.android.ui.app.LocalAppearanceDark
import app.daiyu.android.ui.components.settingsOptionCardSurface
import app.daiyu.android.ui.components.usageCardSurface
import app.daiyu.android.ui.components.usagePalette
import app.daiyu.android.ui.icons.DaiyuIcon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun ProviderCardHeader(title: String, icon: ImageVector, action: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        ProviderOptionIcon(icon)
        Text(title, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
        action()
    }
}

@Composable
internal fun ProviderInlineLabel(title: String) {
    Text(title, modifier = Modifier.widthIn(min = 70.dp, max = 96.dp).padding(end = 8.dp),
        color = MiuixTheme.colorScheme.onSurface, fontSize = 13.sp, fontWeight = FontWeight.Medium)
    Spacer(Modifier.size(1.dp, 18.dp).background(usagePalette().line))
    Spacer(Modifier.width(11.dp))
}

@Composable
internal fun ProviderOptionIcon(icon: ImageVector) {
    val palette = conversationAgentColors()
    Box(Modifier.size(36.dp).clip(RoundedCornerShape(12.dp)).background(palette.soft),
        contentAlignment = Alignment.Center) {
        DaiyuIcon(icon, null, tint = palette.onSoft, size = 20.dp)
    }
}

/** Contiguous rows keep separate lazy keys, including when the preceding editor expands. */
@Composable
internal fun ProviderGroupItem(
    first: Boolean, last: Boolean, modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    val base = Modifier.padding(horizontal = 16.dp).fillMaxWidth()
    val surface = if (LocalAppearanceDark.current) base.usageCardSurface(first, last)
        else base.settingsOptionCardSurface(first, last)
    Column(surface.then(modifier)) {
        content()
        if (!last) HorizontalDivider(Modifier.padding(horizontal = 16.dp), thickness = Dp.Hairline, color = usagePalette().line)
    }
}

@Composable
internal fun ProviderFieldLabel(title: String) {
    Text(title, fontSize = 13.sp, fontWeight = FontWeight.Medium,
        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        modifier = Modifier.padding(start = 18.dp, top = 10.dp))
}
