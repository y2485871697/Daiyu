package app.daiyu.android.ui.screens.settings

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.model.ProviderProtocol
import app.daiyu.android.ui.components.OptionSelectionItem
import app.daiyu.android.ui.components.OptionSelectionSheet
import app.daiyu.android.ui.components.usagePalette
import app.daiyu.android.ui.haptics.clickable
import app.daiyu.android.ui.haptics.combinedClickable
import app.daiyu.android.ui.icons.DaiyuIcons
import app.daiyu.android.ui.icons.ModelBrandIcon
import app.daiyu.android.ui.icons.modelNameOpticalAlignment
import app.daiyu.android.ui.navigation.PageBackHandler
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** Choice tickets live only until the editor confirms the new list. Never store a provider credential here. */
internal data class PriorityEntry(
    val key: String, val provider: String, val name: String,
    val endpoint: ProviderProtocol?, val choice: SettingsModelChoice? = null,
)

internal val priorityProtocols = listOf(ProviderProtocol.CHAT_COMPLETIONS, ProviderProtocol.RESPONSES)
private fun ProviderProtocol.label() = if (this == ProviderProtocol.RESPONSES) "Responses API" else "Chat Completions API"

internal fun SettingsModelChoice.priorityEntry(): PriorityEntry {
    val record = selection.record
    val host = runCatching { java.net.URI(endpoint).host.orEmpty().trimEnd('.').lowercase() }.getOrDefault("")
    val codex = record.settings.requestOptions.codex || host == "chatgpt.com" || host.endsWith(".chatgpt.com")
    val api = (record.settings.upstreamProtocol ?: protocol).takeIf { !codex && it in priorityProtocols }
    return PriorityEntry(key, providerName, record.displayName.ifBlank { record.id }, api, this)
}

@Composable
internal fun ModelPriorityPage(
    title: String, automaticLabel: String, automatic: Boolean, customLabel: String, custom: Boolean,
    entries: List<PriorityEntry>, source: SettingsModelSource, enabled: Boolean, notice: String?,
    onBack: () -> Unit, onAutomatic: (Boolean) -> Unit, onCustom: (Boolean) -> Unit,
    onApply: (List<PriorityEntry>) -> Unit, modifier: Modifier = Modifier,
    protocols: Set<ProviderProtocol> = SettingsModelProtocols, saving: Boolean = false,
    onModelLongClick: ((PriorityEntry) -> Unit)? = null,
) {
    val list = rememberLazyListState()
    val drag = remember(entries) { PriorityGesture() }
    var editing by remember(entries, custom) { mutableStateOf<List<PriorityEntry>?>(null) }
    var picker by remember(entries, custom) { mutableStateOf<Int?>(null) }
    var apiIndex by remember(entries, custom) { mutableStateOf<Int?>(null) }
    val rows = editing ?: entries
    val canAct = enabled && !saving
    val compression = title == "上下文压缩"
    val leave = { if (editing != null) editing = null else onBack() }
    val gestures = drag.viewport(list, rows.size, canAct && custom && editing == null && picker == null && apiIndex == null) { from, to ->
        onApply(entries.priorityMove(from, to))
    }
    Box(modifier.fillMaxSize().then(gestures)) {
        SettingsScaffoldPage(title = title, onBack = leave, listState = list) {
            notice?.let { item("notice") { SettingsNote(it, error = true) } }
            item("priority-switches") {
                SettingsCard(Modifier.padding(top = 12.dp)) {
                    val locked = saving || editing != null || drag.active
                    SettingsSwitchRow(automaticLabel, automatic, enabled || saving, busy = locked,
                        tag = if (compression) "settings-switch:自动压缩" else "title-model-automatic", onCheckedChange = onAutomatic)
                    InsetDivider()
                    SettingsSwitchRow(customLabel, custom, enabled || saving, busy = locked,
                        tag = if (compression) "settings-switch:使用独立摘要配置" else "title-model-enabled",
                        summary = "关闭时沿用对话模型。") { use ->
                        if (use && entries.isEmpty()) picker = -1 else onCustom(use)
                    }
                }
            }
            if (custom) item("priority-list") {
                val colors = usagePalette()
                val available = canAct && !drag.active
                Column {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp).heightIn(min = 48.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text("模型优先级", Modifier.weight(1f).padding(start = 10.dp), color = colors.toolbar, fontSize = 14.sp)
                        if (editing == null) {
                            ActionLabel("编辑", available && rows.isNotEmpty()) { editing = entries }
                        } else {
                            ActionLabel("取消", available) { editing = null }
                            ActionLabel("完成", available) {
                                if (rows != entries) onApply(rows)
                                editing = null
                            }
                        }
                    }
                    SettingsCard {
                        rows.forEachIndexed { index, entry -> key(entry.key) {
                            PriorityRow(entry, index, rows.size, editing != null, canAct, drag.row(index),
                                change = { picker = index }, protocol = { apiIndex = index },
                                longClick = onModelLongClick?.takeIf { editing == null }?.let { open ->
                                    { if (canAct && !drag.active && picker == null && apiIndex == null) open(entry) }
                                },
                                edit = { if (!drag.active) editing = entries },
                                remove = { editing = rows.filterIndexed { i, _ -> i != index } },
                                move = { editing = rows.priorityMove(index, index + it) })
                        } }
                        if (editing == null) {
                            if (rows.isNotEmpty()) InsetDivider()
                            Row(Modifier.fillMaxWidth().testTag("priority-add").clickable(enabled = available, role = Role.Button) { picker = -1 }
                                .heightIn(min = 56.dp), horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                                verticalAlignment = Alignment.CenterVertically) {
                                Icon(DaiyuIcons.Add, null, Modifier.size(19.dp), tint = colors.selectionContent)
                                Text("添加模型", fontSize = 15.sp, color = colors.selectionContent, fontWeight = FontWeight.Medium)
                            }
                        } else if (rows.isEmpty()) {
                            Text("未添加模型", Modifier.align(Alignment.CenterHorizontally).padding(24.dp), fontSize = 14.sp, color = colors.toolbar)
                        }
                    }
                }
            }
        }
    }
    PageBackHandler(enabled = editing != null, onBack = { editing = null })
    picker?.let { index ->
        val selected = entries.getOrNull(index)?.key
        val excluded = entries.mapNotNull { it.key.takeUnless { key -> key == selected } }.toSet()
        PriorityModelPicker(if (selected == null) "添加模型" else "选择模型", source, selected, excluded,
            multiple = selected == null, protocols = protocols, onApply = { choices ->
                picker = null
                if (canAct && choices.isNotEmpty()) {
                    val added = choices.distinctBy { it.key }.filterNot { it.key in excluded }.map { it.priorityEntry() }
                    if (selected == null && added.isNotEmpty()) onApply(entries + added)
                    else if (selected != null && added.size == 1) {
                        val replacement = added.single()
                        onApply(entries.toMutableList().apply {
                            this[index] = if (replacement.key == selected && replacement.endpoint != null)
                                replacement.copy(endpoint = entries[index].endpoint ?: replacement.endpoint) else replacement
                        })
                    }
                }
            }, onDismiss = { picker = null })
    }
    apiIndex?.let { index ->
        val entry = entries.getOrNull(index) ?: return@let
        OptionSelectionSheet("请求接口", onDismiss = { apiIndex = null }, modifier = Modifier.testTag("priority-protocol-menu")) {
            priorityProtocols.forEach { protocol ->
                OptionSelectionItem(protocol.label(), selected = protocol == entry.endpoint, enabled = canAct,
                    modifier = Modifier.testTag("priority-endpoint:${protocol.wireName}")) {
                    apiIndex = null
                    if (protocol != entry.endpoint && canAct) onApply(entries.toMutableList().apply { this[index] = entry.copy(endpoint = protocol) })
                }
            }
        }
    }
}

@Composable
private fun InsetDivider(start: Int = 16) {
    Spacer(Modifier.fillMaxWidth().padding(start = start.dp, end = 16.dp).height(1.dp).background(usagePalette().line.copy(alpha = .55f)))
}

@Composable
private fun ActionLabel(text: String, enabled: Boolean, action: () -> Unit) {
    Box(Modifier.heightIn(min = 44.dp).clip(RoundedCornerShape(12.dp)).clickable(enabled = enabled, role = Role.Button, onClick = action)
        .padding(horizontal = 10.dp), contentAlignment = Alignment.Center) {
        Text(text, fontSize = 14.sp, color = usagePalette().selectionContent, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun PriorityRow(entry: PriorityEntry, index: Int, count: Int, editing: Boolean, enabled: Boolean, modifier: Modifier,
    change: () -> Unit, protocol: () -> Unit, longClick: (() -> Unit)?, edit: () -> Unit, remove: () -> Unit, move: (Int) -> Unit) {
    val colors = usagePalette()
    val shape = RoundedCornerShape(7.dp)
    val cardAction = if (longClick == null) Modifier else Modifier.combinedClickable(enabled = enabled,
        onClickLabel = "更换模型", onClick = change, onLongClickLabel = "调整思考深度", onLongClick = longClick)
    Box(modifier.fillMaxWidth().background(settingsCardColor()).testTag("priority-row:$index").then(cardAction)) {
        if (index > 0) InsetDivider(if (editing) 48 else 54)
        Row(Modifier.fillMaxWidth().heightIn(min = 81.dp).padding(end = 3.dp), verticalAlignment = Alignment.CenterVertically) {
            if (editing) {
                val error = MiuixTheme.colorScheme.error
                val onError = androidx.compose.ui.graphics.Color.White
                Box(Modifier.size(48.dp).semantics { contentDescription = "移除 ${entry.name}" }.clickable(enabled = enabled, role = Role.Button, onClick = remove),
                    contentAlignment = Alignment.Center) {
                    Canvas(Modifier.size(20.dp)) {
                        drawCircle(error)
                        drawLine(onError, Offset(size.width * .25f, center.y), Offset(size.width * .75f, center.y), 2.dp.toPx(), StrokeCap.Round)
                    }
                }
            } else {
                ModelBrandIcon(entry.name, Modifier.padding(start = 15.dp, end = 13.dp).size(26.dp), tint = colors.accent, providerName = entry.provider)
            }
            Column(Modifier.weight(1f).then(if (!editing && longClick == null) Modifier.clickable(enabled = enabled, onClickLabel = "更换模型", onClick = change) else Modifier)
                .padding(vertical = 12.dp).modelNameOpticalAlignment()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(entry.name, Modifier.weight(1f, fill = false), fontSize = 16.sp, lineHeight = 23.sp, color = colors.text,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
                    if (index == 0) Text("首选", Modifier.padding(start = 7.dp).background(colors.selectionContainer, shape)
                        .padding(horizontal = 6.dp, vertical = 2.dp), color = colors.selectionContent, fontSize = 11.sp, lineHeight = 15.sp)
                }
                Row(Modifier.padding(top = 3.dp).heightIn(min = 25.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(entry.provider, Modifier.weight(1f, fill = false), fontSize = 13.sp, lineHeight = 19.sp, maxLines = 1,
                        overflow = TextOverflow.Ellipsis, color = colors.toolbar)
                    entry.endpoint?.let { api ->
                        Row(Modifier.padding(start = 7.dp).clip(shape).background(colors.bubble)
                            .testTag("priority-protocol:$index").combinedClickable(enabled = enabled && !editing, role = Role.Button,
                                onClick = protocol, onLongClick = longClick, onLongClickLabel = longClick?.let { "调整思考深度" })
                            .padding(horizontal = 7.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(api.label(), fontSize = 12.sp, lineHeight = 17.sp, color = colors.toolbar, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (!editing) Icon(DaiyuIcons.ChevronDown, null, Modifier.padding(start = 3.dp).size(13.dp), tint = colors.toolbar)
                        }
                    }
                }
            }
            if (editing) {
                DirectionButton(true, enabled && index > 0) { move(-1) }
                DirectionButton(false, enabled && index < count - 1) { move(1) }
            } else Box(Modifier.width(44.dp).height(54.dp).testTag("priority-grip:$index").semantics { contentDescription = "调整 ${entry.name} 的优先级" }
                .clickable(enabled = enabled, role = Role.Button, onClick = edit), contentAlignment = Alignment.Center) {
                Canvas(Modifier.size(22.dp)) {
                    for (x in listOf(-3, 3)) for (y in listOf(-7, 0, 7)) drawCircle(colors.muted, 1.55.dp.toPx(), center + Offset(x.dp.toPx(), y.dp.toPx()))
                }
            }
        }
    }
}

@Composable
private fun DirectionButton(up: Boolean, enabled: Boolean, click: () -> Unit) {
    val color = usagePalette().selectionContent.copy(alpha = if (enabled) 1f else .25f)
    Box(Modifier.width(40.dp).height(46.dp).semantics { contentDescription = if (up) "上移" else "下移" }
        .clickable(enabled = enabled, role = Role.Button, onClick = click), contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(22.dp)) {
            val dir = if (up) -1 else 1
            val tip = center + Offset(0f, (dir * 7).dp.toPx())
            drawLine(color, tip, center - (tip - center), 1.8.dp.toPx(), StrokeCap.Round)
            for (x in listOf(-6, 6)) drawLine(color, tip, center + Offset(x.dp.toPx(), 0f), 1.8.dp.toPx(), StrokeCap.Round)
        }
    }
}
