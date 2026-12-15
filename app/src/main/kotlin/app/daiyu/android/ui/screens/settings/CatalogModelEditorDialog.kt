package app.daiyu.android.ui.screens.settings

import app.daiyu.android.ui.components.deletionButtonColors

import app.daiyu.android.ui.components.imeCursorBrush
import app.daiyu.android.ui.components.managedInput

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.HorizontalDivider
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.ui.icons.DaiyuIcon
import app.daiyu.android.ui.icons.DaiyuIcons
import app.daiyu.android.model.catalog.CatalogModelEdit
import app.daiyu.android.ui.components.MiuixDialogActions
import app.daiyu.android.ui.components.PreviewDialog
import app.daiyu.android.ui.components.WithoutPressRipple
import app.daiyu.android.ui.app.LocalAppearanceDark
import app.daiyu.android.ui.app.resolveAppearanceActions
import app.daiyu.android.ui.components.daiyuInputContainerColor
import app.daiyu.android.ui.components.usagePalette
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.basic.TextFieldDefaults
import top.yukonga.miuix.kmp.basic.Text
import app.daiyu.android.ui.haptics.clickable
import app.daiyu.android.ui.haptics.miuix.TextButton
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun CatalogModelEditorDialog(initial: CatalogModelEdit, isNew: Boolean, enabled: Boolean,
    onSave: (CatalogModelEdit) -> Unit, onDismiss: () -> Unit,
    canSave: Boolean = true, canDelete: Boolean = false, onDelete: () -> Unit = {}, errorText: String? = null,
    saving: Boolean = false,
    nativeSearchSupported: (String) -> Boolean = { false },
) {
    val interactive = enabled && !saving
    var searchExpanded by remember(initial) { mutableStateOf(false) }
    var value by remember(initial) { mutableStateOf(initial) }
    var contextInput by remember(initial) { mutableStateOf(ModelContextWindowInput.fromTokens(initial.contextWindow)) }
    val nativeSupported = nativeSearchSupported(value.id)
    val showNativeSearch = nativeSupported || value.searchTools && value.preferNativeSearch
    LaunchedEffect(showNativeSearch) { if (!showNativeSearch) searchExpanded = false }
    val editedValue = contextInput.tokenText()?.let { value.copy(contextWindow = it) }
    val formValid = editedValue != null && runCatching { editedValue.validate() }.isSuccess
    val accent = resolveAppearanceActions(LocalAppearanceDark.current)
    val colors = MiuixTheme.colorScheme.copy(primary = accent.primary, onPrimary = accent.onPrimary)
    MiuixTheme(colors = colors) {
        WithoutPressRipple {
            PreviewDialog(onDismiss = { if (interactive) onDismiss() }, bottomSheet = true) {
                Column(Modifier.align(Alignment.BottomCenter).padding(12.dp).widthIn(max = 560.dp).fillMaxWidth()
                    .heightIn(max = (maxHeight - 24.dp).coerceAtLeast(0.dp))
                    .testTag("catalog-model-dialog")
                    .clip(RoundedCornerShape(32.dp)).background(colors.surface)
                    .padding(horizontal = 24.dp, vertical = 20.dp)) {
                    Text(if (isNew) "添加模型" else "编辑模型", fontSize = 18.sp, fontWeight = FontWeight.Medium,
                        modifier = Modifier.align(Alignment.CenterHorizontally).padding(bottom = 16.dp))
                    Column(Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState())
                        .testTag("catalog-model-editor")) {
                        CatalogModelField("展示名称", value.displayName, interactive,
                            onValueChange = { value = value.copy(displayName = it) })
                        Spacer(Modifier.height(12.dp))
                        CatalogModelField("Model ID", value.id, interactive && isNew, keyboardType = KeyboardType.Ascii,
                            onValueChange = { value = value.copy(id = it) })
                        Spacer(Modifier.height(12.dp))
                        CatalogModelField("上下文窗口", contextInput.text, interactive,
                            keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done,
                            suffix = {
                                ContextUnitButton(contextInput.unit, interactive) {
                                    contextInput = contextInput.switchUnit()
                                }
                            },
                            onValueChange = { contextInput = contextInput.copy(text = it) })
                        Spacer(Modifier.height(12.dp))
                        Column(Modifier.fillMaxWidth().testTag("catalog-model-capabilities")
                            .clip(RoundedCornerShape(16.dp)).background(colors.surfaceContainerHigh)) {
                            SettingsSwitchRow("支持视觉", value.vision, interactive) { value = value.copy(vision = it) }
                            HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = usagePalette().line)
                            SettingsSwitchRow("搜索工具", value.searchTools, interactive,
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
                                HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = usagePalette().line)
                                SettingsSwitchRow("原生搜索", value.preferNativeSearch,
                                    interactive && value.searchTools && searchExpanded) {
                                    if (nativeSupported || !it) value = value.copy(preferNativeSearch = it)
                                }
                            }
                        }
                        if (!isNew) {
                            Spacer(Modifier.height(12.dp))
                            TextButton("删除模型", enabled = interactive && canDelete,
                                modifier = Modifier.fillMaxWidth().testTag("local-model-delete:${initial.id}"),
                                colors = deletionButtonColors(),
                                onClick = onDelete)
                        }
                        if (editedValue == null)
                            CatalogModelNote("上下文窗口换算后须为有效的正整数 tokens，或留空使用自动值。")
                        errorText?.let { CatalogModelNote(it) }
                    }
                    MiuixDialogActions("保存", onCancel = onDismiss, onConfirm = {
                        if (interactive && canSave && formValid) onSave(editedValue)
                    },
                        modifier = Modifier.padding(top = 16.dp).testTag("catalog-model-actions"),
                        confirmEnabled = interactive && canSave && formValid, cancelEnabled = interactive,
                        preserveEnabledColors = saving)
                }
            }
        }
    }
}

@Composable
private fun CatalogModelField(label: String, value: String, enabled: Boolean,
    keyboardType: KeyboardType = KeyboardType.Text, imeAction: ImeAction = ImeAction.Next,
    suffix: @Composable (() -> Unit)? = null,
    onValueChange: (String) -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val modifier = Modifier.managedInput().fillMaxWidth().testTag("settings-field:$label")
        .semantics { contentDescription = label }
    val keyboardOptions = KeyboardOptions(keyboardType = keyboardType, imeAction = imeAction)
    if (suffix == null) {
        val fieldColors = TextFieldDefaults.textFieldColors(backgroundColor = daiyuInputContainerColor())
        TextField(value = value, onValueChange = onValueChange, label = label, singleLine = true,
            enabled = enabled, useLabelAsPlaceholder = true, keyboardOptions = keyboardOptions,
            colors = fieldColors, modifier = modifier, cursorBrush = imeCursorBrush(fieldColors.borderColor))
        return
    }
    val shape = RoundedCornerShape(14.dp)
    var focused by remember { mutableStateOf(false) }
    BasicTextField(
        value = value, onValueChange = onValueChange, singleLine = true, enabled = enabled,
        textStyle = MiuixTheme.textStyles.body1.copy(fontSize = 16.sp,
            color = if (enabled) colors.onSurface else colors.onSurfaceVariantSummary),
        keyboardOptions = keyboardOptions,
        modifier = modifier.onFocusChanged { focused = it.isFocused }
            .clip(shape).background(daiyuInputContainerColor())
            .then(if (focused) Modifier.border(1.5.dp, colors.primary, shape) else Modifier),
        cursorBrush = imeCursorBrush(colors.primary),
        decorationBox = { editor ->
            // The editable viewport takes the remaining width; the unit never overlays text or the cursor.
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f).padding(horizontal = 13.dp, vertical = 10.dp),
                    contentAlignment = Alignment.CenterStart) {
                    if (value.isEmpty()) Text(label, style = MiuixTheme.textStyles.body1, color = colors.onSurfaceVariantSummary)
                    editor()
                }
                suffix()
            }
        },
    )
}

@Composable
private fun ContextUnitButton(unit: ModelContextWindowUnit, enabled: Boolean, onClick: () -> Unit) {
    val palette = usagePalette()
    val tint = if (enabled) palette.selectionContent else palette.muted
    Spacer(Modifier.width(1.dp).height(20.dp).background(palette.line))
    Row(Modifier.widthIn(min = 60.dp).heightIn(min = 48.dp).testTag("catalog-model-context-unit")
        .semantics {
            contentDescription = "切换上下文窗口单位"
            stateDescription = unit.name
        }.clickable(enabled = enabled, role = Role.Button, onClick = onClick).padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally)) {
        Text(unit.name, fontSize = 15.sp, fontWeight = FontWeight.Medium, color = tint)
        DaiyuIcon(DaiyuIcons.ChevronDown, null, tint = tint, size = 15.dp)
    }
}

@Composable
private fun CatalogModelNote(text: String) {
    Text(text, style = MiuixTheme.textStyles.footnote2, color = MiuixTheme.colorScheme.error,
        modifier = Modifier.padding(top = 8.dp))
}
