package app.daiyu.android.ui.screens.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.proxy.ProxyModelGroup
import app.daiyu.android.proxy.ProxyModelRoute
import app.daiyu.android.ui.icons.DaiyuIcon
import app.daiyu.android.ui.icons.DaiyuIcons
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun ProxyModelRow(group: ProxyModelGroup, expanded: Boolean, busy: Boolean,
    toggle: () -> Unit, change: (ProxyModelRoute, Boolean) -> Unit) {
    val routes = group.routes
    val total = routes.size
    @Composable fun routeSwitch(route: ProxyModelRoute) {
        val provider = route.provider
        SettingsSwitchRow(if (total == 1) group.id else provider.name, route.opened,
            tag = "proxy-model:${provider.id}:${route.rawId}", busy = busy,
            summary = if (total == 1) provider.name else null,
            leading = { ProxyIcon(if (total == 1) ProxyArt.model else ProxyArt.channel, provider.tone()) }) {
            change(route, it)
        }
    }
    if (total == 1) return routeSwitch(routes.single())
    val muted = MiuixTheme.colorScheme.onSurfaceVariantSummary
    Column {
        Row(Modifier.fillMaxWidth().testTag("proxy-group:${group.id}").semantics {
            stateDescription = "已开放 ${group.openCount} 个渠道，共 $total 个，" + if (expanded) "已展开" else "已收起"
        }.spaceTap(action = toggle).heightIn(min = 64.dp).padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically) {
            ProxyIcon(ProxyArt.model, ProxyTone.Violet)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(group.id, style = MiuixTheme.textStyles.body1.copy(fontSize = 16.sp, fontWeight = FontWeight.Medium))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(routes.take(2).joinToString(" · ") { it.provider.name }, Modifier.weight(1f, fill = false),
                        color = muted, fontSize = 13.sp, lineHeight = 19.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (total > 2) Text("+${total - 2}", Modifier.padding(start = 5.dp), color = muted, fontSize = 13.sp)
                }
            }
            Text("${group.openCount}/$total", Modifier.padding(start = 8.dp, end = 4.dp), color = muted, fontSize = 13.sp)
            Box(Modifier.settingsDisclosureRotation(expanded, 180f)) {
                DaiyuIcon(DaiyuIcons.ChevronDown, null, tint = muted, size = 16.dp)
            }
        }
        SettingsExpandableContent(expanded, Modifier.padding(start = 32.dp, end = 12.dp, bottom = 8.dp)) {
            Column(Modifier.background(muted.copy(alpha = .07f), RoundedCornerShape(17.dp))) {
                routes.forEach { routeSwitch(it) }
            }
        }
    }
}
