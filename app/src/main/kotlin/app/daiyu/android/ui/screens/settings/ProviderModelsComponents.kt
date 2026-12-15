package app.daiyu.android.ui.screens.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.ui.haptics.clickable
import app.daiyu.android.ui.icons.DaiyuIcon
import app.daiyu.android.ui.icons.DaiyuIcons
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun ProviderModelManagementCard(loading: Boolean = false,
    onFetch: (() -> Unit)? = null, onAdd: (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp).height(IntrinsicSize.Min),
        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        ModelManagementAction(if (loading) "正在拉取" else "从远端拉取", DaiyuIcons.Import,
            "model-catalog-fetch", true, Modifier.weight(1f).fillMaxHeight(), onFetch)
        ModelManagementAction("手动添加", DaiyuIcons.Add,
            "local-model-add", false, Modifier.weight(1f).fillMaxHeight(), onAdd)
    }
}

@Composable
internal fun ModelManagementAction(title: String, icon: ImageVector, tag: String, primary: Boolean,
    modifier: Modifier, onClick: (() -> Unit)?) {
    val colors = providerTabColors(primary)
    val tint = if (onClick == null) colors.disabledTextColor else colors.textColor
    val action = if (onClick == null) Modifier.semantics { disabled() }
        else Modifier.clickable(role = Role.Button, onClick = onClick)
    Row(modifier.heightIn(min = 48.dp).clip(RoundedCornerShape(15.dp))
        .background(if (onClick == null) colors.disabledColor else colors.color)
        .testTag(tag).then(action).padding(horizontal = 8.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically) {
        DaiyuIcon(icon, null, size = 20.dp, tint = tint)
        Text(title, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = tint, textAlign = TextAlign.Center)
    }
}

@Composable
internal fun ProviderModelEmptyState(message: String, filtering: Boolean = false) {
    SettingsCard {
        Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 30.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            ProviderOptionIcon(if (filtering) DaiyuIcons.Search else DaiyuIcons.Model)
            Text(message, textAlign = TextAlign.Center, style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
        }
    }
}

@Composable
internal fun ProviderEmptyModelsPage(title: String, onBack: () -> Unit,
    tabs: LazyListScope.() -> Unit, notice: String,
    listState: LazyListState = rememberLazyListState(),
    queryState: MutableState<String> = remember { mutableStateOf("") },
) {
    var query by queryState
    SettingsScaffoldPage(title, onBack, listState = listState) {
        tabs()
        item("model-management") { ProviderModelManagementCard() }
        item("model-search") {
            SettingsSectionTitle("模型列表（共 0 个）")
            SettingsSearch(query, { query = it }, "搜索模型", "local-model-search")
        }
        item("model-empty") {
            SettingsCard {
                Box(Modifier.align(Alignment.CenterHorizontally).padding(top = 20.dp)) {
                    ProviderOptionIcon(DaiyuIcons.Provider)
                }
                SettingsNote(notice)
            }
        }
    }
}
