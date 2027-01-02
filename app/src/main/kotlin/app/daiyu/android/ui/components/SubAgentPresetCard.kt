package app.daiyu.android.ui.components

import androidx.compose.foundation.BorderStroke
import app.daiyu.android.ui.haptics.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.*
import app.daiyu.android.ui.haptics.material.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.delegation.CollaborationKind
import app.daiyu.android.delegation.ConversationSubAgentPreferences
import app.daiyu.android.delegation.SubAgentPreset
import app.daiyu.android.ui.components.subagent.ConversationAgentButton
import app.daiyu.android.ui.components.subagent.LocalConversationAgentStyle
import app.daiyu.android.ui.components.subagent.conversationAgentColors
import app.daiyu.android.ui.screens.assistants.assistantPreviewPalette
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collect

internal class SubAgentPresetDirectory(private val repository: ConversationSubAgentPreferences) {
    var entries by mutableStateOf<List<SubAgentPreset>>(emptyList())
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var loading by mutableStateOf(true)
        private set
    private var retryVersion by mutableIntStateOf(0)
    private fun fail(failure: Exception) {
        if (failure is CancellationException) throw failure
        error = failure.message ?: failure.javaClass.simpleName; loading = false
    }
    @Composable fun observe() {
        val version = retryVersion
        LaunchedEffect(this, version) {
            if (error != null) return@LaunchedEffect
            try {
                entries = repository.presets(); loading = false
                repository.presetsFlow().collect { if (error == null) entries = it }
            } catch (failure: Exception) { fail(failure) }
        }
    }
    fun change(action: () -> Unit): Boolean {
        if (loading || error != null) return false
        return try { action(); entries = repository.presets(); true } catch (failure: Exception) { fail(failure); false }
    }
    fun retry() {
        try {
            check(repository.recoverDurability()) { "代理组恢复失败；请重试" }
            error = null; loading = true; retryVersion++
        } catch (failure: Exception) { fail(failure) }
    }
}
@Composable
internal fun rememberSubAgentPresetDirectory(repository: ConversationSubAgentPreferences): SubAgentPresetDirectory =
    remember(repository) { SubAgentPresetDirectory(repository) }.also { it.observe() }
@Composable
internal fun SubAgentPresetDirectoryStatus(directory: SubAgentPresetDirectory) {
    when {
        directory.error != null -> {
            Text("代理组读取或保存失败：${directory.error}", color = MaterialTheme.colorScheme.error)
            val retry = { directory.retry() }
            if (LocalConversationAgentStyle.current) {
                ConversationAgentButton("重试读取代理组", onClick = retry)
            } else TextButton(onClick = retry) { Text("重试读取代理组") }
        }
        directory.loading -> Text("正在读取代理组…")
    }
}

private fun SubAgentPreset.memberSummary(): String {
    val profiles = config.profiles
    val count = if (config.mode == CollaborationKind.PEER) "${profiles.size} 位成员" else "${profiles.size} 个子代理"
    return if (profiles.isEmpty()) count else "$count · ${profiles.joinToString("、") { it.name }}"
}

@Composable
private fun PresetSummary(summary: String, selected: Boolean, tint: Color) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(summary, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.bodySmall,
            color = tint, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (selected) Text("当前使用", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.primary, maxLines = 1)
    }
}

@Composable
internal fun SubAgentPresetCard(preset: SubAgentPreset, enabled: Boolean, actionLabel: String,
    onClick: () -> Unit, selected: Boolean = false, settingsStyle: Boolean = false, trailing: @Composable (() -> Unit)? = null) {
    val summary = remember(preset.config) { preset.memberSummary() }
    val open = Modifier.semantics { contentDescription = actionLabel; this.selected = selected }
        .clickable(enabled = enabled, role = Role.Button, interactionSource = remember { MutableInteractionSource() },
            indication = null, onClick = onClick)
    if (LocalConversationAgentStyle.current) {
        val colors = conversationAgentColors()
        Surface(shape = RoundedCornerShape(13.dp), color = if (selected) colors.soft else Color.Transparent,
            border = BorderStroke(1.dp, if (selected) colors.accent.copy(alpha = .34f) else colors.line),
            modifier = Modifier.fillMaxWidth()) {
            Row(Modifier.fillMaxWidth().heightIn(min = 66.dp).then(open).padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(preset.name, fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium,
                        color = colors.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    PresetSummary(summary, selected, colors.accent)
                }
                Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, Modifier.size(17.dp), tint = colors.accent)
                trailing?.invoke()
            }
        }
        return
    }
    Surface(shape = RoundedCornerShape(if (settingsStyle) 22.dp else 16.dp),
        color = when {
            selected -> MaterialTheme.colorScheme.primaryContainer
            settingsStyle -> Color.Transparent
            else -> MaterialTheme.colorScheme.surfaceContainer
        },
        contentColor = MaterialTheme.colorScheme.onSurface, modifier = Modifier.fillMaxWidth()) {
        Row(modifier = if (settingsStyle && !selected) Modifier.settingsOptionCardSurface()
            else Modifier, verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).heightIn(min = 96.dp).then(open)
                .padding(start = 20.dp, end = 8.dp, top = 16.dp, bottom = 16.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Icon(preset.config.mode.presetIcon, null, Modifier.testTag("subagent-preset-card-glyph"), tint = assistantPreviewPalette().primary)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(preset.name, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    PresetSummary(summary, selected, MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, Modifier.size(20.dp))
            }
            trailing?.invoke()
        }
    }
}
