package app.daiyu.android.ui.screens.settings

import androidx.compose.foundation.background
import app.daiyu.android.ui.haptics.clickable
import androidx.compose.foundation.layout.*
import app.daiyu.android.ui.haptics.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.ui.haptics.miuix.TextButton
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.TextButtonColors
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.daiyu.android.model.ProviderProtocol
import app.daiyu.android.ui.app.LocalAppearanceDark
import app.daiyu.android.ui.app.resolveAppearanceActions
import app.daiyu.android.ui.components.subagent.conversationAgentColors
import app.daiyu.android.ui.components.daiyuInputContainerColor
import app.daiyu.android.ui.components.OptionSelectionSheet
import app.daiyu.android.ui.components.OptionSelectionItem
import app.daiyu.android.ui.icons.DaiyuIcon
import app.daiyu.android.ui.icons.DaiyuIcons
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun providerTabColors(selected: Boolean): TextButtonColors {
    if (selected) {
        // Usage statistics does not run inside ProviderSettingsTheme. Resolve the same action palette explicitly.
        val primary = resolveAppearanceActions(LocalAppearanceDark.current)
        return ButtonDefaults.textButtonColorsPrimary(color = primary.primary, textColor = primary.onPrimary)
    }
    val secondary = conversationAgentColors()
    return ButtonDefaults.textButtonColors(color = secondary.soft, textColor = secondary.onSoft)
}

@Composable
internal fun ProviderSettingsTabs(modelTab: Boolean, enabled: Boolean, count: Int? = null, onSelect: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp).selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        listOf("配置", "模型").forEachIndexed { index, title ->
            val selected = modelTab == (index == 1)
            val buttonColors = providerTabColors(selected)
            val shape = RoundedCornerShape(14.dp)
            Box(Modifier.weight(1f).heightIn(min = 48.dp).clip(shape)
                .background(if (enabled) buttonColors.color else buttonColors.disabledColor)
                .testTag("settings-radio:$title")
                .selectable(selected = selected, enabled = enabled, role = Role.Tab,
                    onClick = { onSelect(index == 1) }).padding(horizontal = 12.dp, vertical = 12.dp),
                contentAlignment = Alignment.Center) {
                Text(if (index == 0) "连接配置" else "模型管理" + (count?.let { "  $it" } ?: ""),
                    style = MiuixTheme.textStyles.body1.copy(fontSize = 14.sp),
                    color = if (enabled) buttonColors.textColor else buttonColors.disabledTextColor)
            }
        }
    }
}

@Composable
internal fun ProviderProtocolFields(draft: ModelSettingsDraftUi, enabled: Boolean,
    onChange: (ModelSettingsDraftUi) -> Unit) {
    if (draft.protocol == ProviderProtocol.MESSAGES || draft.savedProtocol == ProviderProtocol.MESSAGES) return
    val protocols = listOf(ProviderProtocol.CHAT_COMPLETIONS, ProviderProtocol.RESPONSES, ProviderProtocol.GEMINI)
    val modes = listOf("Chat Completions API", "Responses API", "Gemini API")
    val tags = listOf("settings-radio:OpenAI Chat Completions", "settings-radio:OpenAI Responses", "settings-radio:Gemini")
    val index = protocols.indexOf(draft.protocol)
    ProviderChoiceRow("上游格式", modes.getOrNull(index) ?: "请选择", "provider-endpoint-select", enabled, modes,
        tags, index, fieldStyle = true) { choice -> onChange(draft.selectProtocol(protocols[choice])) }

}

internal val RetainedProviderChoice = SemanticsPropertyKey<() -> Unit>("RetainedProviderChoice")

@Composable
internal fun ProviderChoiceRow(title: String, value: String, tag: String, enabled: Boolean,
    choices: List<String>, optionTags: List<String>, selectedIndex: Int, summary: String? = null,
    busy: Boolean = false, dismissOnSelection: Boolean = false, fieldStyle: Boolean = false,
    onSelect: (Int) -> Unit) {
    var expanded by remember(tag) { mutableStateOf(false) }
    var menuVisit by remember(tag) { mutableStateOf(0L) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val colors = MiuixTheme.colorScheme
    val currentEnabled by rememberUpdatedState(enabled && !busy)
    DisposableEffect(lifecycle, tag, enabled) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) expanded = false
        }
        lifecycle.addObserver(observer)
        onDispose { expanded = false; lifecycle.removeObserver(observer) }
    }
    Box(Modifier.fillMaxWidth()) {
        val trigger = Modifier.testTag(tag).fillMaxWidth()
        val open: () -> Unit = { menuVisit++; expanded = true }
        if (fieldStyle) {
            Column(Modifier.padding(horizontal = 16.dp).padding(top = 14.dp).then(trigger)
                .clickable(enabled = enabled && !busy, role = Role.Button, onClick = open)) {
                ProviderFieldLabel(title, inset = false)
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .background(daiyuInputContainerColor(), RoundedCornerShape(14.dp)).padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(value, style = MiuixTheme.textStyles.body1, modifier = Modifier.weight(1f),
                        color = if (enabled) colors.onSurface else colors.onSurfaceVariantSummary)
                    DaiyuIcon(DaiyuIcons.ChevronDown, null, size = 18.dp, tint = colors.onSurfaceVariantSummary)
                }
            }
        } else {
            Row(trigger.heightIn(min = 64.dp)
                .clickable(enabled = enabled && !busy, onClick = open).padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.weight(1f)) {
                    Text(title, style = MiuixTheme.textStyles.body1)
                    summary?.let { Text(it, style = MiuixTheme.textStyles.body2, color = colors.onSurfaceVariantSummary) }
                }
                Text(value, style = MiuixTheme.textStyles.body2, color = colors.onSurfaceVariantSummary,
                    modifier = Modifier.widthIn(max = 164.dp), maxLines = 2, overflow = TextOverflow.Ellipsis)
                Column {
                    DaiyuIcon(DaiyuIcons.ChevronDown, null, Modifier.size(12.dp).rotate(180f))
                    DaiyuIcon(DaiyuIcons.ChevronDown, null, Modifier.size(12.dp))
                }
            }
        }
        if (expanded && enabled) OptionSelectionSheet(title, onDismiss = { expanded = false },
            modifier = Modifier.testTag("$tag-menu")) {
            val visit = menuVisit
            choices.forEachIndexed { index, choice ->
                val select: () -> Unit = {
                    if (visit == menuVisit && expanded && currentEnabled && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                        if (dismissOnSelection) expanded = false
                        onSelect(index)
                    }
                }
                OptionSelectionItem(choice, selected = index == selectedIndex, enabled = enabled && !busy,
                    modifier = Modifier.testTag(optionTags[index]).semantics { this[RetainedProviderChoice] = select },
                    onClick = select)
            }
        }
    }
}

@Composable
internal fun ProviderFormError(text: String) {
    Text(
        text = text,
        style = MiuixTheme.textStyles.body2,
        color = MiuixTheme.colorScheme.error,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 28.dp, vertical = 12.dp)
            .testTag("model-save-error"),
    )
}

@Composable
internal fun ProviderActionButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    colors: TextButtonColors = ButtonDefaults.textButtonColorsPrimary(
        color = MiuixTheme.colorScheme.primary,
        textColor = MiuixTheme.colorScheme.onPrimary,
    ),
) {
    val actionMinHeight: Dp = maxOf(
        48.dp,
        with(LocalDensity.current) { 22.sp.toDp() } + 24.dp,
    )
    TextButton(
        text = text,
        onClick = onClick,
        enabled = enabled,
        colors = colors,
        minHeight = actionMinHeight,
        insideMargin = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        textStyle = MiuixTheme.textStyles.body1.copy(fontSize = 16.sp, lineHeight = 22.sp),
        modifier = modifier.fillMaxWidth().heightIn(min = actionMinHeight),
    )
}
