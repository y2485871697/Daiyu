package app.daiyu.android.ui.screens.settings

import app.daiyu.android.ui.components.deletionButtonColors
import androidx.compose.runtime.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Tune
import app.daiyu.android.ui.screens.chat.conversation.ChatSelectionSheet
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.ui.app.LocalAppearanceDark
import app.daiyu.android.ui.app.daiyuSwitchColors
import app.daiyu.android.ui.components.imeCursorBrush
import app.daiyu.android.ui.components.managedInput
import app.daiyu.android.ui.haptics.miuix.IconButton
import app.daiyu.android.ui.icons.DaiyuIcon
import app.daiyu.android.ui.icons.DaiyuIcons
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun providerSwitchColors(): androidx.compose.material3.SwitchColors {
    val dark = LocalAppearanceDark.current
    val active = if (dark) Color(0xffa18bb5) else Color(0xff847393)
    val inactive = if (dark) Color(0xff504a59) else Color(0xffdedbe4)
    return daiyuSwitchColors().copy(checkedTrackColor = active, checkedThumbColor = Color.White,
        checkedBorderColor = Color.Transparent, uncheckedTrackColor = inactive, uncheckedThumbColor = Color.White,
        uncheckedBorderColor = Color.Transparent, disabledCheckedTrackColor = active.copy(alpha = .65f),
        disabledCheckedThumbColor = Color.White, disabledCheckedBorderColor = Color.Transparent,
        disabledUncheckedTrackColor = inactive, disabledUncheckedThumbColor = Color.White,
        disabledUncheckedBorderColor = Color.Transparent)
}

@Composable
internal fun CurrentBadge(modifier: Modifier = Modifier) {
    val colors = MiuixTheme.colorScheme
    Text("当前", modifier.background(colors.primaryContainer, RoundedCornerShape(7.dp))
        .padding(horizontal = 6.dp, vertical = 2.dp), fontSize = 11.sp, lineHeight = 16.sp,
        fontWeight = FontWeight.Medium, color = colors.onPrimaryContainer)
}

@Composable
internal fun ProviderSearch(query: String, onQuery: (String) -> Unit, placeholder: String, tag: String,
    inset: Dp = 16.dp, inSheet: Boolean = false, sort: (() -> Unit)? = null, sorted: Boolean = false) {
    val c = MiuixTheme.colorScheme
    val size = if (inSheet) 13.sp else 14.sp
    Row(Modifier.padding(horizontal = inset).fillMaxWidth()
        .background(if (inSheet) c.surfaceContainerHighest else c.surface, RoundedCornerShape(15.dp))
        .heightIn(min = if (inSheet) 43.dp else 47.dp).padding(start = 14.dp, end = 3.dp),
        verticalAlignment = Alignment.CenterVertically) {
        DaiyuIcon(DaiyuIcons.Search, null, tint = c.onSurfaceVariantSummary, size = 19.dp)
        BasicTextField(value = query, onValueChange = onQuery, singleLine = true,
            textStyle = MiuixTheme.textStyles.body1.copy(color = c.onSurface, fontSize = size),
            cursorBrush = imeCursorBrush(c.primary),
            modifier = Modifier.managedInput().weight(1f).padding(horizontal = 9.dp, vertical = 11.dp)
                .testTag(tag).semantics { contentDescription = placeholder },
            decorationBox = { input -> Box {
                if (query.isEmpty()) Text(placeholder, color = c.onSurfaceVariantSummary,
                    style = MiuixTheme.textStyles.body1.copy(fontSize = size))
                input()
            } })
        if (query.isNotEmpty()) IconButton(onClick = { onQuery("") }, modifier = Modifier.size(42.dp).testTag("$tag-clear")) {
            DaiyuIcon(DaiyuIcons.Close, "清除搜索", tint = c.onSurfaceVariantSummary, size = 17.dp)
        }
        if (sort != null) {
            Spacer(Modifier.size(1.dp, 18.dp).background(c.onSurface.copy(alpha = .10f)))
            IconButton(onClick = sort, modifier = Modifier.testTag("provider-sort").semantics { contentDescription = "排序方式" }) {
                DaiyuIcon(Icons.Rounded.Tune, null, size = 20.dp, tint = if (sorted) c.primary else c.onSurfaceVariantSummary)
            }
        }
    }
}

@Composable
internal fun ProviderValue(text: String) {
    val color = MiuixTheme.colorScheme.onSurfaceVariantSummary
    Text(text, fontSize = 13.sp, color = color, modifier = Modifier.padding(end = 5.dp))
    DaiyuIcon(DaiyuIcons.ChevronRight, null, size = 17.dp, tint = color)
}

@Composable
internal fun ProviderMoreActions(enabled: Boolean, deleteEnabled: Boolean, edit: () -> Unit, delete: () -> Unit) {
    var show by remember { mutableStateOf(false) }
    IconButton(onClick = { show = true }, enabled = enabled, modifier = Modifier.testTag("provider-more")) {
        DaiyuIcon(DaiyuIcons.More, "更多操作")
    }
    if (show) ChatSelectionSheet("更多操作", { show = false }, showCloseButton = false) {
        SettingsRow("编辑连接配置", { show = false; edit() }, leading = { ProviderOptionIcon(DaiyuIcons.Edit) })
        ProviderActionButton(text = "删除提供商", enabled = deleteEnabled, onClick = { show = false; delete() },
            colors = deletionButtonColors(),
            modifier = Modifier.testTag("provider-delete").padding(horizontal = 12.dp, vertical = 4.dp))
    }
}
