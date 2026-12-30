package app.daiyu.android.ui.screens.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick as semanticsClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.model.ProviderProtocol
import app.daiyu.android.model.catalog.CatalogModelEdit
import app.daiyu.android.model.catalog.CatalogOutput
import app.daiyu.android.ui.app.LocalAppearanceDark
import app.daiyu.android.ui.app.resolveAppearanceActions
import app.daiyu.android.ui.components.DaiyuConfirmDialog
import app.daiyu.android.ui.components.OptionSelectionItem
import app.daiyu.android.ui.components.OptionSelectionSheet
import app.daiyu.android.ui.components.PreviewDialog
import app.daiyu.android.ui.components.WithoutPressRipple
import app.daiyu.android.ui.components.deletionButtonColors
import app.daiyu.android.ui.components.imeCursorBrush
import app.daiyu.android.ui.components.managedInput
import app.daiyu.android.ui.haptics.clickable
import app.daiyu.android.ui.icons.DaiyuIcon
import app.daiyu.android.ui.icons.DaiyuIcons
import app.daiyu.android.ui.screens.chat.conversation.ChatSelectionSheet
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun CatalogModelEditorDialog(initial: CatalogModelEdit, isNew: Boolean, enabled: Boolean,
    onSave: (CatalogModelEdit) -> Unit, onDismiss: () -> Unit,
    canSave: Boolean = true, canDelete: Boolean = false, onDelete: () -> Unit = {}, errorText: String? = null,
    saving: Boolean = false, confirmingDelete: Boolean = false, canDismiss: Boolean = enabled,
    showUpstreamFormat: Boolean = false,
    nativeSearchSupported: (String) -> Boolean = { false },
) {
    val interactive = enabled && !saving
    val dismissible = canDismiss && !saving
    var searchExpanded by remember(initial) { mutableStateOf(false) }
    var value by remember(initial) { mutableStateOf(initial) }
    val initialContext = remember(initial) { ModelContextWindowInput.fromTokens(initial.contextWindow) }
    var contextInput by remember(initial) { mutableStateOf(initialContext) }
    var discard by remember(initial) { mutableStateOf(false) }
    val changed = value != initial || contextInput != initialContext
    val requestClose: () -> Unit = {
        if (dismissible) {
            if (changed) discard = true else onDismiss()
        }
    }
    // Unmount only the sheet while confirming; keep the draft and avoid duplicate dialog actions.
    if (confirmingDelete) return
    if (discard) {
        DaiyuConfirmDialog("放弃本次编辑？", "未保存的模型修改将丢失。", "放弃", true,
            onConfirm = { if (dismissible) onDismiss() }, onDismiss = { discard = false })
        return
    }
    val id = if (isNew) value.id.trim() else initial.id
    val nativeSupported = nativeSearchSupported(id)
    val showNativeSearch = nativeSupported || value.searchTools && value.preferNativeSearch
    LaunchedEffect(showNativeSearch) { if (!showNativeSearch) searchExpanded = false }
    val editedValue = contextInput.tokenText()?.let {
        value.copy(id = id, displayName = value.displayName.trim().ifBlank { id }, contextWindow = it)
    }
    val invalidId = isNew && id.any { it.isWhitespace() }
    val formValid = editedValue != null && !invalidId && runCatching { editedValue.validate() }.isSuccess
    val saveEnabled = interactive && canSave && changed && formValid
    val dark = LocalAppearanceDark.current
    val accent = resolveAppearanceActions(dark)
    val colors = MiuixTheme.colorScheme.copy(primary = accent.primary, onPrimary = accent.onPrimary)
    val fieldFill = if (dark) colors.surfaceContainerHigh else Color(0xFFF6F6F9)
    MiuixTheme(colors = colors) {
        WithoutPressRipple {
            PreviewDialog(onDismiss = requestClose, bottomSheet = true, dismissEnabled = dismissible) {
                Column(Modifier.align(Alignment.BottomCenter).widthIn(max = 550.dp).fillMaxWidth()
                    .heightIn(max = maxHeight * .95f).testTag("catalog-model-dialog")
                    .clip(RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)).background(settingsCardColor())
                    .padding(top = 9.dp)) {
                    Spacer(Modifier.align(Alignment.CenterHorizontally).size(36.dp, 4.dp)
                        .background(if (dark) colors.surfaceVariant else Color(0xFFDCDAE2), CircleShape))
                    Box(Modifier.fillMaxWidth().heightIn(min = 57.dp).padding(horizontal = 9.dp)
                        .testTag("catalog-model-actions"), contentAlignment = Alignment.Center) {
                        CatalogEditorAction(DaiyuIcons.Close, "取消", "dialog-cancel", colors.onSurfaceVariantSummary,
                            dismissible, saving, Modifier.align(Alignment.CenterStart), requestClose)
                        Text(if (isNew) "添加模型" else "编辑模型", fontSize = 17.sp, fontWeight = FontWeight.SemiBold,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = if (isNew) 48.dp else 96.dp))
                        Row(Modifier.align(Alignment.CenterEnd)) {
                            if (!isNew) CatalogEditorAction(DaiyuIcons.Delete, "删除模型", "local-model-delete:${initial.id}",
                                if (dark) Color(0xFFFF99A3) else deletionButtonColors().color,
                                interactive && canDelete, saving, onClick = onDelete)
                            CatalogEditorAction(DaiyuIcons.Check, "保存", "dialog-confirm", colors.primary,
                                saveEnabled, saving) {
                                if (saveEnabled && editedValue != null) onSave(editedValue)
                            }
                        }
                    }
                    Column(Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState())
                        .testTag("catalog-model-editor").padding(start = 18.dp, end = 18.dp, top = 5.dp, bottom = 19.dp)) {
                        CatalogModelField("展示名称", value.displayName, interactive, fieldFill, "使用模型 ID",
                            onValueChange = { value = value.copy(displayName = it) })
                        Spacer(Modifier.height(11.dp))
                        CatalogModelField("Model ID", value.id, interactive, fieldFill, "填写模型 ID",
                            title = "模型 ID", readOnly = !isNew, keyboardType = KeyboardType.Ascii,
                            onValueChange = { if (isNew) value = value.copy(id = it) })
                        Spacer(Modifier.height(11.dp))
                        CatalogModelField("上下文窗口", contextInput.text, interactive, fieldFill, "自动", title = "上下文",
                            keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done,
                            suffix = {
                                ContextUnitButton(contextInput.unit, interactive) { contextInput = contextInput.switchUnit(it) }
                            }, onValueChange = { contextInput = contextInput.copy(text = it) })
                        when {
                            invalidId -> CatalogModelNote("请填写不含空格的模型 ID")
                            editedValue == null -> CatalogModelNote("上下文窗口换算后须为有效的正整数 tokens，或留空使用自动值。")
                            !formValid && id.isNotEmpty() -> CatalogModelNote("请检查模型 ID 和展示名称，均须为不超过 200 字符的单行文本。")
                            errorText != null -> CatalogModelNote(errorText)
                        }
                        Spacer(Modifier.height(13.dp))
                        Column(Modifier.fillMaxWidth().testTag("catalog-model-capabilities")
                            .clip(RoundedCornerShape(15.dp)).background(fieldFill)) {
                            SettingsSwitchRow("支持视觉", value.vision, interactive,
                                leading = { DaiyuIcon(DaiyuIcons.Image, null, size = 18.dp, tint = colors.primary) }) { value = value.copy(vision = it) }
                            HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = modelDividerColor())
                            SettingsSwitchRow("搜索工具", value.searchTools, interactive,
                                leading = { DaiyuIcon(DaiyuIcons.Search, null, size = 18.dp, tint = colors.primary) },
                                onRowClick = if (showNativeSearch) ({ searchExpanded = !searchExpanded }) else null,
                                accessory = if (!showNativeSearch) null else ({
                                    Box(Modifier.size(44.dp).testTag("catalog-model-search-expand")
                                        .clip(RoundedCornerShape(8.dp)).semantics {
                                            contentDescription = if (searchExpanded) "收起原生搜索选项" else "展开原生搜索选项"
                                            stateDescription = if (searchExpanded) "已展开" else "已收起"
                                        }.clickable(enabled = interactive, role = Role.Button) { searchExpanded = !searchExpanded },
                                        contentAlignment = Alignment.Center) {
                                        DaiyuIcon(DaiyuIcons.ChevronRight, null, size = 16.dp,
                                            modifier = Modifier.settingsDisclosureRotation(searchExpanded))
                                    }
                                })) { value = value.copy(searchTools = it) }
                            SettingsExpandableContent(showNativeSearch && searchExpanded) {
                                HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = modelDividerColor())
                                SettingsSwitchRow("原生搜索", value.preferNativeSearch,
                                    interactive && value.searchTools && searchExpanded,
                                    leading = { Spacer(Modifier.width(18.dp)) }) {
                                    if (nativeSupported || !it) value = value.copy(preferNativeSearch = it)
                                }
                            }
                        }
                        Spacer(Modifier.height(13.dp))
                        Column(Modifier.fillMaxWidth().testTag("catalog-model-generation")
                            .clip(RoundedCornerShape(15.dp)).background(fieldFill)) {
                            SettingsSwitchRow("图片生成", value.generationOutput == CatalogOutput.IMAGE, interactive,
                                leading = { DaiyuIcon(DaiyuIcons.Image, null, size = 18.dp, tint = colors.primary) }) {
                                value = value.copy(generationOutput = if (it) CatalogOutput.IMAGE else CatalogOutput.OTHER)
                            }
                            HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = modelDividerColor())
                            SettingsSwitchRow("视频生成", value.generationOutput == CatalogOutput.VIDEO, interactive,
                                leading = { DaiyuIcon(DaiyuIcons.Video, null, size = 18.dp, tint = colors.primary) }) {
                                value = value.copy(generationOutput = if (it) CatalogOutput.VIDEO else CatalogOutput.OTHER)
                            }
                        }
                        if (showUpstreamFormat) {
                            Text("ST API 专属设置", Modifier.padding(start = 4.dp, top = 16.dp, bottom = 7.dp),
                                fontSize = 13.sp, color = colors.onSurfaceVariantSummary)
                            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(15.dp)).background(fieldFill)) {
                                val formats = listOf(null, ProviderProtocol.RESPONSES, ProviderProtocol.MESSAGES,
                                    ProviderProtocol.CHAT_COMPLETIONS, ProviderProtocol.GEMINI)
                                val labels = listOf("自动识别", "Responses", "Messages", "Chat Completions", "Gemini")
                                val selected = formats.indexOf(value.upstreamProtocol)
                                ProviderChoiceRow("上游格式", labels[selected], "catalog-model-upstream-format", interactive,
                                    choices = labels, optionTags = formats.map { "catalog-model-format-${it?.wireName ?: "auto"}" },
                                    selectedIndex = selected, dismissOnSelection = true) {
                                    value = value.copy(upstreamProtocol = formats[it])
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun SettingsValueSheet(
    title: String, label: String, value: String, tag: String, unit: String,
    keyboardType: KeyboardType, enabled: Boolean, error: String, onDismiss: () -> Unit,
    onValueChange: (String) -> Unit, onSave: () -> Unit, beforeField: @Composable () -> Unit = {},
) {
    val dark = LocalAppearanceDark.current
    val accent = resolveAppearanceActions(dark)
    val colors = MiuixTheme.colorScheme.copy(primary = accent.primary, onPrimary = accent.onPrimary)
    MiuixTheme(colors = colors) {
        ChatSelectionSheet(title, onDismiss = onDismiss, showCloseButton = false, plainSurface = true,
            titleFontSize = 17.sp, titleStart = {
                CatalogEditorAction(DaiyuIcons.Close, "取消", "dialog-cancel", colors.onSurfaceVariantSummary,
                    enabled = true, saving = false, onClick = onDismiss)
            }, titleEnd = {
                CatalogEditorAction(DaiyuIcons.Check, "保存", "dialog-confirm", colors.primary,
                    enabled = enabled, saving = false, onClick = onSave)
            }) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 5.dp)) {
                beforeField()
                CatalogModelField(label, value, enabled, if (dark) colors.surfaceContainerHigh else Color(0xFFF6F6F9),
                    placeholder = "", tag = tag, keyboardType = keyboardType, imeAction = ImeAction.Done,
                    suffix = if (unit.isEmpty()) null else ({
                        Text(unit, Modifier.padding(end = 9.dp), fontSize = 14.sp, color = colors.onSurfaceVariantSummary)
                    }), onValueChange = onValueChange)
                if (error.isNotEmpty()) Text(error, Modifier.padding(top = 8.dp), color = colors.error, fontSize = 13.sp)
            }
        }
    }
}

@Composable
private fun CatalogEditorAction(icon: ImageVector, label: String, tag: String, tint: Color,
    enabled: Boolean, saving: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(modifier.size(48.dp).clip(CircleShape).testTag(tag).semantics {
        contentDescription = label
        semanticsClick { if (enabled) onClick(); enabled }
    }.clickable(enabled = enabled, role = Role.Button, onClick = onClick), contentAlignment = Alignment.Center) {
        DaiyuIcon(icon, null, size = if (icon == DaiyuIcons.Close) 25.dp else 22.dp,
            tint = if (enabled || saving) tint else MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = .5f))
    }
}

@Composable
private fun CatalogModelField(label: String, value: String, enabled: Boolean, fill: Color, placeholder: String,
    title: String = label, readOnly: Boolean = false, tag: String = "settings-field:$label",
    keyboardType: KeyboardType = KeyboardType.Text, imeAction: ImeAction = ImeAction.Next,
    suffix: @Composable (() -> Unit)? = null, onValueChange: (String) -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val muted = colors.onSurfaceVariantSummary
    val shape = RoundedCornerShape(14.dp)
    var focused by remember { mutableStateOf(false) }
    BasicTextField(value = value, onValueChange = onValueChange, singleLine = true, enabled = enabled,
        readOnly = readOnly, textStyle = MiuixTheme.textStyles.body1.copy(fontSize = 14.sp,
            color = if (enabled && !readOnly) colors.onSurface else muted),
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType, imeAction = imeAction),
        modifier = Modifier.managedInput().fillMaxWidth().testTag(tag)
            .semantics { contentDescription = label }.onFocusChanged { focused = it.isFocused }
            .clip(shape).background(fill)
            .then(if (focused && !readOnly) Modifier.border(1.3.dp, colors.primary.copy(alpha = .6f), shape) else Modifier),
        cursorBrush = imeCursorBrush(colors.primary),
        decorationBox = { editor ->
            Row(Modifier.fillMaxWidth().heightIn(min = 51.dp).padding(start = 14.dp, end = if (suffix == null) 13.dp else 6.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(title, fontSize = 13.5.sp, fontWeight = FontWeight.Medium, modifier = Modifier.width(75.dp))
                CatalogFieldDivider()
                Box(Modifier.weight(1f).padding(start = 13.dp, end = 6.dp, top = 10.dp, bottom = 10.dp),
                    contentAlignment = Alignment.CenterStart) {
                    if (value.isEmpty()) Text(placeholder, fontSize = 14.sp, color = muted,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    editor()
                }
                if (readOnly) DaiyuIcon(Icons.Outlined.Lock, "模型 ID 不可修改", tint = muted, size = 18.dp)
                suffix?.invoke()
            }
        })
}

@Composable
private fun CatalogFieldDivider() {
    Spacer(Modifier.size(1.dp, 18.dp).background(MiuixTheme.colorScheme.onSurface.copy(alpha = .13f)))
}

@Composable
private fun ContextUnitButton(unit: ModelContextWindowUnit, enabled: Boolean, onSelect: (ModelContextWindowUnit) -> Unit) {
    var selecting by remember { mutableStateOf(false) }
    val colors = MiuixTheme.colorScheme
    val tint = if (enabled) colors.primary else colors.onSurfaceVariantSummary
    CatalogFieldDivider()
    Row(Modifier.widthIn(min = 55.dp).heightIn(min = 48.dp).testTag("catalog-model-context-unit")
        .semantics { contentDescription = "切换上下文窗口单位"; stateDescription = unit.label }
        .clickable(enabled = enabled, role = Role.Button) { selecting = true },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally)) {
        Text(unit.label, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = tint)
        DaiyuIcon(DaiyuIcons.ChevronDown, null, tint = tint, size = 15.dp)
    }
    if (selecting && enabled) OptionSelectionSheet("上下文单位", onDismiss = { selecting = false }) {
        ModelContextWindowUnit.entries.forEach { option ->
            OptionSelectionItem(option.label, option == unit) {
                selecting = false
                onSelect(option)
            }
        }
    }
}

@Composable
private fun CatalogModelNote(text: String) {
    Text(text, style = MiuixTheme.textStyles.footnote2, color = MiuixTheme.colorScheme.error,
        modifier = Modifier.padding(top = 8.dp))
}
