package app.daiyu.android.ui.screens.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.ui.app.LocalAppearanceDark
import app.daiyu.android.ui.haptics.clickable
import app.daiyu.android.ui.icons.DaiyuIcon
import app.daiyu.android.ui.icons.DaiyuIcons
import app.daiyu.android.ui.layout.horizontalCutoutPadding
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun ProviderModelManagementCard(loading: Boolean = false,
    onFetch: (() -> Unit)? = null, onAdd: (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp)
        .clip(RoundedCornerShape(22.dp)).background(settingsCardColor()).padding(vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically) {
        ModelManagementAction(if (loading) "正在拉取" else "从远端拉取", DaiyuIcons.Import,
            "model-catalog-fetch", true, Modifier.weight(1f), onFetch)
        Spacer(Modifier.size(1.dp, 23.dp).background(modelDividerColor()))
        ModelManagementAction("手动添加", DaiyuIcons.Add, "local-model-add", false, Modifier.weight(1f), onAdd)
    }
}

@Composable
internal fun modelDividerColor(): Color = if (LocalAppearanceDark.current)
    MiuixTheme.colorScheme.onSurface.copy(alpha = .1f) else Color(0xFFEEEDF2)

@Composable
internal fun ModelManagementAction(title: String, icon: ImageVector, tag: String, primary: Boolean,
    modifier: Modifier, onClick: (() -> Unit)?) {
    val action = if (onClick == null) Modifier.semantics { disabled() }
        else Modifier.clickable(role = Role.Button, onClick = onClick)
    Row(modifier.heightIn(min = 55.dp).clip(RoundedCornerShape(14.dp)).background(settingsCardColor())
        .testTag(tag).then(action).alpha(if (onClick == null) .45f else 1f).padding(horizontal = 5.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically) {
        CatalogModelSymbol(icon, teal = !primary, round = true)
        Text(title, fontSize = 14.sp, fontWeight = FontWeight.Medium, textAlign = TextAlign.Center)
    }
}

@Composable
internal fun CatalogModelSymbol(icon: ImageVector, teal: Boolean, round: Boolean = false) {
    val dark = LocalAppearanceDark.current
    val tint = when {
        dark -> if (teal) Color(0xFF95C6DA) else Color(0xFFC4AFDF)
        teal -> Color(0xFF588497)
        else -> Color(0xFF816998)
    }
    val fill = when {
        dark -> tint.copy(alpha = .13f)
        teal -> Color(0xFFECF5F7)
        else -> Color(0xFFF3F0F9)
    }
    Box(Modifier.size(33.dp).background(fill, if (round) CircleShape else RoundedCornerShape(11.dp)),
        contentAlignment = Alignment.Center) {
        if (round) DaiyuIcon(icon, null, size = 20.dp, tint = tint)
        else DaiyuIcon(icon, null, size = 18.dp, tint = tint)
    }
}

@Composable
internal fun CatalogModelGroupItem(provider: Boolean, first: Boolean, last: Boolean, checked: Boolean,
    modifier: Modifier, content: @Composable ColumnScope.() -> Unit) {
    if (!provider) {
        ProviderGroupItem(first, last, modifier, content)
        return
    }
    val top = if (first) 22.dp else 0.dp
    val bottom = if (last) 22.dp else 0.dp
    val fill = when {
        !checked -> settingsCardColor()
        LocalAppearanceDark.current -> MiuixTheme.colorScheme.primaryContainer
        else -> Color(0xFFF1EDF8)
    }
    Column(Modifier.padding(horizontal = 16.dp).fillMaxWidth()
        .clip(RoundedCornerShape(top, top, bottom, bottom)).background(fill).then(modifier)) {
        Box(Modifier.heightIn(min = 60.dp), contentAlignment = Alignment.CenterStart) {
            Column(content = content)
        }
        if (!last) HorizontalDivider(Modifier.padding(start = 59.dp, end = 15.dp), color = modelDividerColor())
    }
}

@Composable
internal fun CatalogSelectionBar(count: Int, enabled: Boolean, canSelect: Boolean, allSelected: Boolean,
    onCancel: () -> Unit, onSelectAll: () -> Unit) {
    Row(Modifier.fillMaxWidth().background(settingsPageBackground()).statusBarsPadding()
        .horizontalCutoutPadding().heightIn(min = 62.dp).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.width(60.dp).height(48.dp).testTag("local-model-cancel-selection")
            .semantics { this[RetainedListSelectionAction] = onCancel; contentDescription = "取消选择" }
            .clickable(enabled = enabled, role = Role.Button, onClick = onCancel), contentAlignment = Alignment.Center) {
            DaiyuIcon(DaiyuIcons.Close, null, tint = MiuixTheme.colorScheme.onSurfaceVariantSummary)
        }
        Text("已选择 $count 项", modifier = Modifier.weight(1f).testTag("local-model-count-title"),
            fontSize = 18.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(if (allSelected) "全不选" else "全选", fontSize = 15.sp, textAlign = TextAlign.Center,
            color = if (canSelect) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurfaceVariantSummary,
            modifier = Modifier.width(60.dp).testTag("local-model-select-all")
                .clickable(enabled = canSelect, role = Role.Button, onClick = onSelectAll).padding(vertical = 13.dp))
    }
}

@Composable
internal fun RowScope.CatalogSelectionAction(label: String, icon: ImageVector, tag: String, color: Color,
    enabled: Boolean, onClick: () -> Unit) {
    Row(Modifier.weight(1f).heightIn(min = 48.dp).testTag(tag)
        .semantics { this[RetainedListSelectionAction] = onClick }
        .clickable(enabled = enabled, role = Role.Button, onClick = onClick).alpha(if (enabled) 1f else .38f),
        horizontalArrangement = Arrangement.spacedBy(7.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically) {
        DaiyuIcon(icon, null, size = 19.dp, tint = color)
        Text(label, color = color, fontSize = 14.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
internal fun ProviderModelEmptyState(message: String, filtering: Boolean = false, onClear: (() -> Unit)? = null) {
    SettingsCard {
        Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 30.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ProviderOptionIcon(if (filtering) DaiyuIcons.Search else DaiyuIcons.Model)
            Text(message, textAlign = TextAlign.Center, style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
            if (onClear != null) Text("清除搜索", color = MiuixTheme.colorScheme.primary,
                modifier = Modifier.clickable(role = Role.Button, onClick = onClear).padding(12.dp))
        }
    }
}

@Composable
internal fun ProviderEmptyModelsPage(title: String, onBack: () -> Unit,
    tabs: LazyListScope.() -> Unit, notice: String, onConfigure: () -> Unit = {},
    listState: LazyListState = rememberLazyListState(),
    queryState: MutableState<String> = remember { mutableStateOf("") },
) {
    SettingsScaffoldPage(title, onBack, listState = listState) {
        tabs()
        item("model-empty") {
            SettingsCard {
                Box(Modifier.align(Alignment.CenterHorizontally).padding(top = 20.dp)) {
                    ProviderOptionIcon(DaiyuIcons.Provider)
                }
                SettingsNote("先完成连接配置")
                SettingsNote(notice)
                ProviderActionButton("返回配置", onConfigure, Modifier.padding(16.dp))
            }
        }
    }
}
