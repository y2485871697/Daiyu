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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.model.ProviderProtocol
import app.daiyu.android.ui.components.subagent.conversationAgentColors
import app.daiyu.android.ui.app.LocalAppearanceDark
import app.daiyu.android.ui.components.settingsOptionCardSurface
import app.daiyu.android.ui.components.usageCardSurface
import app.daiyu.android.ui.components.usagePalette
import app.daiyu.android.ui.haptics.toggleable
import app.daiyu.android.ui.icons.DaiyuIcon
import androidx.compose.runtime.remember
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun ProviderDetailIdentity(
    name: String, endpoint: String, protocol: ProviderProtocol, speechOnly: Boolean, oauth: Boolean,
    checked: Boolean, enabled: Boolean, onCheckedChange: (Boolean) -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val type = if (speechOnly) "语音合成" else when (protocol) {
        ProviderProtocol.MESSAGES -> "Anthropic Messages"
        ProviderProtocol.GEMINI -> "Gemini"
        ProviderProtocol.RESPONSES -> "OpenAI Responses"
        ProviderProtocol.CHAT_COMPLETIONS -> "Chat Completions"
        ProviderProtocol.UNKNOWN -> "未选择协议"
    }
    val auth = if (oauth) "OAuth" else "API Key"
    val displayName = name.ifBlank { "未命名提供商" }
    SettingsCard {
        Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            val brand = remember(displayName, endpoint) { providerBrand(displayName, endpoint) }
            ProviderMark(brand, 50.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(displayName, fontSize = 18.sp, fontWeight = FontWeight.SemiBold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("$type · $auth", fontSize = 13.sp, color = colors.onSurfaceVariantSummary)
            }
            SettingsSwitch(checked, onCheckedChange, enabled = enabled, colors = settingsRowSwitchColors(),
                modifier = Modifier.testTag("settings-switch:启用").semantics { contentDescription = "启用提供商：$displayName" })
        }
    }
}

@Composable
internal fun ProviderFieldLabel(title: String, inset: Boolean = true) {
    Text(title, fontSize = 13.sp, fontWeight = FontWeight.Medium,
        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        modifier = if (inset) Modifier.padding(start = 18.dp, top = 10.dp)
            else Modifier.padding(start = 2.dp, bottom = 6.dp))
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
