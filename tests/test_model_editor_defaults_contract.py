"""Local model editor and default-capability wiring; rendering is tested on Android."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
MAIN = ROOT / "app/src/main/kotlin/app/daiyu/android"


class ModelEditorDefaultsContractTest(unittest.TestCase):
    def test_editor_has_vision_and_two_level_search_without_reset_action(self):
        source = (MAIN / "ui/screens/settings/CatalogModelEditorDialog.kt").read_text()
        for removed in ("恢复自动", "catalog-model-auto", "capabilitySummary", "手动：", "自动：不支持或未知",
                        "该值用于会话裁剪和上下文预算。留空时使用远端或官方目录值。"):
            self.assertNotIn(removed, source)
        switches = source.split('testTag("catalog-model-capabilities")', 1)[1].split("if (!isNew)", 1)[0]
        self.assertNotIn("summary =", switches)
        self.assertNotIn("支持推理", switches)
        self.assertNotIn("copy(reasoning =", switches)
        self.assertEqual(5, switches.count("SettingsSwitchRow("))
        self.assertIn('SettingsSwitchRow("图片生成", value.generationOutput == CatalogOutput.IMAGE, interactive,', switches)
        self.assertIn('SettingsSwitchRow("视频生成", value.generationOutput == CatalogOutput.VIDEO, interactive,', switches)
        self.assertIn('SettingsSwitchRow("支持视觉", value.vision, interactive,', switches)
        self.assertIn('SettingsSwitchRow("搜索工具", value.searchTools, interactive,', switches)
        self.assertIn('accessory = if (!showNativeSearch) null else', switches)
        self.assertIn('testTag("catalog-model-search-expand")', switches)
        self.assertIn('SettingsExpandableContent(showNativeSearch && searchExpanded)', switches)
        self.assertIn('SettingsSwitchRow("原生搜索", value.preferNativeSearch,', switches)
        self.assertIn('interactive && value.searchTools && searchExpanded', switches)
        self.assertIn('value.copy(searchTools = it)', switches)
        self.assertIn('value.copy(preferNativeSearch = it)', switches)
        self.assertIn('if (nativeSupported || !it)', switches)
        self.assertIn('nativeSupported || value.searchTools && value.preferNativeSearch', source)
        edit = (MAIN / "model/catalog/CatalogModelEdit.kt").read_text()
        self.assertIn('val searchTools: Boolean = true', edit)
        self.assertIn('val preferNativeSearch: Boolean = true', edit)
        row = (MAIN / "ui/screens/settings/SettingsUiComponents.kt").read_text().split("internal fun SettingsRow(", 1)[1]
        self.assertIn("verticalAlignment = Alignment.CenterVertically", row.split("internal fun SettingsSwitchRow", 1)[0])

    def test_v3_header_is_fixed_above_the_form_and_has_no_footer_buttons(self):
        source = (MAIN / "ui/screens/settings/CatalogModelEditorDialog.kt").read_text()
        header, body = source.split('testTag("catalog-model-editor")', 1)
        self.assertIn('testTag("catalog-model-actions")', header)
        self.assertIn('DaiyuIcons.Close, "取消", "dialog-cancel"', header)
        self.assertIn('Modifier.align(Alignment.CenterStart)', header)
        self.assertIn('Row(Modifier.align(Alignment.CenterEnd))', header)
        self.assertIn('if (!isNew) CatalogEditorAction(DaiyuIcons.Delete, "删除模型"', header)
        self.assertLess(header.index('DaiyuIcons.Delete'), header.index('DaiyuIcons.Check, "保存", "dialog-confirm"'))
        self.assertNotIn('MiuixDialogActions(', source)
        self.assertNotIn('TextButton("删除模型"', body)
        self.assertIn('verticalScroll(rememberScrollState())', header)
        self.assertIn('if (dark) colors.surfaceContainerHigh else Color(0xFFF6F6F9)', header)
        self.assertIn('.background(settingsCardColor())', header)

    def test_inline_fields_lock_existing_id_and_convert_units_without_rounding(self):
        source = (MAIN / "ui/screens/settings/CatalogModelEditorDialog.kt").read_text()
        for token in ('"使用模型 ID"', '"填写模型 ID"', '"自动"', 'title = "模型 ID", readOnly = !isNew',
                      'if (isNew) value.id.trim() else initial.id', 'displayName = value.displayName.trim().ifBlank { id }',
                      'readOnly = readOnly', 'Icons.Outlined.Lock', 'Text(title,', 'CatalogFieldDivider()',
                      'contextInput.tokenText()', 'contextInput.switchUnit(it)', 'ModelContextWindowUnit.entries',
                      'editedValue.validate()', 'DaiyuIcons.Image', 'DaiyuIcons.Search'):
            self.assertIn(token, source)
        units = (MAIN / "ui/screens/settings/ModelContextWindowInput.kt").read_text()
        self.assertIn('K(3), M(6), Tokens(0)', units)
        self.assertIn('number.movePointRight(unit.decimalPlaces).intValueExact()', units)
        self.assertIn('tokens?.let { format(it, next) } ?: text', units)

    def test_new_edits_start_enabled_and_old_edits_resolve_saved_defaults(self):
        source = (MAIN / "model/catalog/CatalogModelEdit.kt").read_text()
        self.assertIn("val reasoning: Boolean = true", source)
        self.assertIn("val vision: Boolean = true", source)
        self.assertIn("record.settings.reasoningSupported", source)
        self.assertIn("record.settings.visionSupported", source)

    def test_runtime_projection_uses_same_defaults_and_preserves_explicit_false(self):
        source = (MAIN / "model/catalog/CatalogModelParameters.kt").read_text()
        for capability in ("reasoning", "vision"):
            self.assertIn(f"val {capability}Supported: Boolean get() = {capability}Override ?: true", source)
            self.assertIn(f"{capability}Override = {capability}Override", source)
        self.assertIn('optionalBoolean("reasoning_override")', source)
        self.assertIn('optionalBoolean("vision_override")', source)
        main_run = (MAIN / "storage/ModelSettings.kt").read_text().split("internal fun loadForRun(", 1)[1].split("internal fun checkCatalogConfiguration", 1)[0]
        self.assertIn("reasoningOverride = selected?.settings?.reasoningOverride", main_run)
        self.assertIn("visionOverride = selected?.settings?.visionOverride", main_run)
        self.assertIn("defaultVisionSupported = true", source)
        self.assertIn("defaultVisionSupported = true", main_run)
        snapshot = (MAIN / "model/ProviderSnapshot.kt").read_text()
        self.assertIn("imageInputSupported = settings.visionOverride ?: settings.defaultVisionSupported ?: imageInputSupported", snapshot)

    def test_append_only_import_uses_shared_model_defaults_not_name_heuristics(self):
        source = (MAIN / "model/catalog/CatalogModelParameters.kt").read_text()
        self.assertIn("fun newModel(remote: RemoteModel, source: CatalogModelSource = CatalogModelSource.REMOTE)", source)
        self.assertIn("ProviderRequestOptions(openAiWebSearchEnabled = true)", source)
        store = (MAIN / "model/catalog/SavedModelCatalogStore.kt").read_text()
        self.assertIn("filterNot { remoteModelKey(it.id) in existingIds }", store)
        self.assertIn("createModel(remote)", store)


if __name__ == "__main__":
    unittest.main()
