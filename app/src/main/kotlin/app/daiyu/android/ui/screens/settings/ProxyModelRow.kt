package app.daiyu.android.ui.screens.settings

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.proxy.ProxyModelGroup
import app.daiyu.android.proxy.ProxyModelRoute
import app.daiyu.android.ui.icons.DaiyuIcon
import app.daiyu.android.ui.icons.DaiyuIcons
import app.daiyu.android.ui.screens.chat.conversation.ChatSelectionSheet
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun ProxyModelRow(group: ProxyModelGroup, busy: Boolean, showChannels: () -> Unit, power: (Boolean) -> Unit) {
    val routes = group.routes
    val total = routes.size
    val muted = MiuixTheme.colorScheme.onSurfaceVariantSummary
    Row(Modifier.fillMaxWidth().padding(end = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).testTag("proxy-group:${group.id}").spaceTap(action = showChannels)
            .heightIn(min = 64.dp).padding(start = 16.dp, end = 3.dp, top = 14.dp, bottom = 14.dp),
            verticalAlignment = Alignment.CenterVertically) {
            ProxyIcon(ProxyArt.model, routes.singleOrNull()?.provider?.tone() ?: ProxyTone.Violet)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(group.id, style = MiuixTheme.textStyles.body1.copy(fontSize = 16.sp, fontWeight = FontWeight.Medium))
                if (total == 1) Text(routes.single().provider.name, color = muted, fontSize = 13.sp, lineHeight = 19.sp)
                else BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val style = MiuixTheme.textStyles.body2.copy(fontSize = 13.sp, lineHeight = 19.sp)
                    val measurer = rememberTextMeasurer()
                    val pair = routes.take(2).joinToString(" · ") { it.provider.name }
                    val full = if (total > 2) "$pair  +${total - 2}" else pair
                    val shown = if (measurer.measure(full, style, softWrap = false).size.width <= constraints.maxWidth) 2 else 1
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(if (shown == 2) pair else routes.first().provider.name, Modifier.weight(1f, fill = false),
                            color = muted, style = style, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (total > shown) Text("  +${total - shown}", color = muted, style = style, maxLines = 1)
                    }
                }
            }
            Spacer(Modifier.width(5.dp))
            DaiyuIcon(DaiyuIcons.ChevronRight, "管理模型渠道", tint = muted, size = 17.dp)
        }
        Box(Modifier.size(48.dp).testTag("proxy-power:${group.id}").semantics {
            contentDescription = "启用 ${group.id}"
        }.toggleable(value = group.opened, role = Role.Switch, enabled = !busy, onValueChange = power),
            contentAlignment = Alignment.Center) {
            SettingsSwitch(group.opened, null, colors = settingsRowSwitchColors())
        }
    }
}

@Composable
internal fun ProxyModelChannelsSheet(group: ProxyModelGroup, busy: Boolean, dismiss: () -> Unit,
    change: (ProxyModelRoute, Boolean) -> Unit) {
    ChatSelectionSheet(if (group.paused) "${group.id} · 已暂停" else group.id, onDismiss = dismiss,
        showCloseButton = false, titleFontSize = 17.sp, plainSurface = true) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
            group.routes.forEach { route ->
                val provider = route.provider
                SettingsSwitchRow(provider.name, route.opened, busy = busy,
                    tag = "proxy-model:${provider.id}:${route.rawId}",
                    leading = { ProxyIcon(ProxyArt.channel, provider.tone()) }) { change(route, it) }
            }
        }
    }
}
