package app.daiyu.android

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import app.daiyu.android.ui.screens.settings.settingsPageBackground
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.ui.haptics.clickable
import app.daiyu.android.ui.icons.DaiyuIcons
import app.daiyu.android.ui.screens.assistants.assistantPreviewPalette
import app.daiyu.android.ui.screens.settings.LocalSettingsPageStyle
import top.yukonga.miuix.kmp.basic.Text

/** One gutter belongs to the page, never to individual lazy items. */
@Composable
internal fun VoicePersonalScaffold(
    title: String,
    onBack: () -> Unit,
    enabled: Boolean,
    onAdd: (() -> Unit)? = null,
    onSettings: (() -> Unit)? = null,
    emptyMessage: String? = null,
    onMimoAdd: (() -> Unit)? = null,
    content: LazyListScope.() -> Unit,
) {
    val c = assistantPreviewPalette()
    val branded = onSettings != null || onMimoAdd != null
    app.daiyu.android.diagnostics.ObserveFrameContext("screen", title)
    CompositionLocalProvider(LocalSettingsPageStyle provides true) {
        BoxWithConstraints(Modifier.fillMaxSize().testTag(if (onMimoAdd != null) "voice-settings" else "voice-account")
            .background(if (c.dark) Color(0xFF17151E) else settingsPageBackground())
            .safeDrawingPadding(), contentAlignment = Alignment.TopCenter) {
            val small = maxWidth < 356.dp
            val gutter = if (small) 12.dp else 16.dp
            Column(Modifier.padding(horizontal = gutter).widthIn(max = if (branded) 550.dp else 536.dp).fillMaxSize()) {
                Row(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 13.dp).heightIn(min = 44.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(42.dp).clip(CircleShape).clickable(role = Role.Button, onClick = onBack),
                        contentAlignment = Alignment.Center) { Icon(DaiyuIcons.Back, "返回", Modifier.size(23.dp), tint = c.text) }
                    if (branded) {
                        Box(Modifier.size(if (small) 30.dp else 35.dp).clip(RoundedCornerShape(12.dp)).background(c.primary),
                            contentAlignment = Alignment.Center) { StudioBars(2, c.onPrimary, Modifier.size(23.dp), 5) }
                        Spacer(Modifier.width(if (small) 6.dp else 10.dp))
                    }
                    Text(title, modifier = Modifier.weight(1f), color = c.text, fontSize = if (branded && !small) 21.sp else 19.sp,
                        fontWeight = FontWeight.Bold, textAlign = if (branded) TextAlign.Start else TextAlign.Center,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    when {
                        onSettings != null -> Box(Modifier.size(42.dp).testTag("voice-account-menu").clip(CircleShape)
                            .background(studioSurface()).clickable(enabled = enabled, role = Role.Button, onClick = onSettings),
                            contentAlignment = Alignment.Center) { Icon(DaiyuIcons.Settings, "声音设置", Modifier.size(23.dp), tint = c.text) }
                        onMimoAdd != null -> StudioButton("添加声音", Modifier.testTag("voice-mimo-add"), enabled,
                            icon = DaiyuIcons.Add, compact = true, onClick = onMimoAdd)
                        else -> Spacer(Modifier.width(42.dp))
                    }
                }
                LazyColumn(Modifier.fillMaxSize().testTag(if (onMimoAdd != null) "page:语音设置" else "page:$title"),
                    contentPadding = PaddingValues(bottom = 26.dp), content = content)
            }
            if (emptyMessage != null) Text(emptyMessage, modifier = Modifier.align(Alignment.Center)
                .padding(24.dp).testTag("voice-account-empty-message"), color = c.toolbar, textAlign = TextAlign.Center)
            if (onAdd != null) Box(Modifier.align(Alignment.BottomEnd).padding(24.dp).testTag("voice-account-add")
                .size(56.dp).clip(RoundedCornerShape(18.dp)).background(c.primary)
                .clickable(enabled = enabled, role = Role.Button, onClick = onAdd), contentAlignment = Alignment.Center) {
                Icon(DaiyuIcons.Add, "添加声音", Modifier.size(24.dp), tint = c.onPrimary)
            }
        }
    }
}

@Composable
internal fun VoicePersonalEmptyPage(isCurrent: () -> Boolean, onConfigure: () -> Unit, onBack: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    val draft = remember { StudioDraft() }
    VoicePersonalScaffold("豆包语音", onBack, enabled = isCurrent(), onSettings = { if (isCurrent()) menu = true }) {
        item { StudioCard(draft, false, null, "制作或导入后即可试听", false, false, false, {}, {}) }
        item { StudioPanel(Modifier.padding(top = 15.dp).testTag("voice-account-empty")) {
            StudioItem("还没有声音", "先配置账户，再添加自己的声音。", DaiyuIcons.Key)
            Box(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp).testTag("voice-account-add")) {
                StudioButton("配置账户", Modifier.fillMaxWidth().testTag("voice-account-configure"), isCurrent()) {
                    if (isCurrent()) onConfigure()
                }
            }
        } }
    }
    if (menu) VoiceAccountSettingsSheet(
        onSelect = { if (isCurrent() && it == "ACCOUNT") { menu = false; onConfigure() } },
        onDismiss = { menu = false }, isEnabled = { it == "ACCOUNT" && isCurrent() })
}
