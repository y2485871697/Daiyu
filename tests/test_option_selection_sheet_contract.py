"""Source wiring guards; visual and touch behavior is covered by Android tests."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
SRC = ROOT / 'app/src/main/kotlin/app/daiyu/android'


def source(path):
    return (SRC / path).read_text()


class OptionSelectionSheetContractTest(unittest.TestCase):
    def test_small_choices_reuse_the_reference_sheet_without_fixed_height(self):
        text = source('ui/components/OptionSelectionSheet.kt')
        self.assertIn('ChatSelectionSheet(title = title, onDismiss = onDismiss, subtitle = subtitle, showCloseButton = false, titleFontSize = 20.sp)', text)
        self.assertIn('.verticalScroll(rememberScrollState()).selectableGroup()', text)
        self.assertNotIn('height =', text)
        self.assertNotIn('fillMaxHeight', text)
        shell = source('ui/screens/chat/conversation/ChatSelectionSheet.kt')
        self.assertIn('PreviewDialog(onDismiss, bottomSheet = true, dismissEnabled = dismissEnabled, automaticPopup = automaticPopup)', shell)
        self.assertIn('RoundedCornerShape(25.dp)', shell)
        self.assertIn('.size(29.dp, 3.dp)', shell)
        self.assertIn('weight(1f, fill = height != null)', shell)

    def test_rows_match_model_highlight_checkmark_and_accessible_selection(self):
        text = source('ui/components/OptionSelectionSheet.kt')
        for fragment in ('colors.selectionContainer', 'colors.selectionContent', 'RoundedCornerShape(12.dp)',
                         'Role.RadioButton', 'selected = selected, enabled = enabled',
                         'heightIn(min = if (cardStyle) 48.dp else 56.dp)', 'Modifier.size(22.dp).clip(CircleShape)',
                         'fontSize = if (cardStyle) 14.sp else 16.sp',
                         'lineHeight = if (cardStyle) 20.sp else 24.sp',
                         'val indicatorColor = if (cardStyle) selectedContent else colors.accent',
                         'else colors.onPrimary', 'summary?.let',
                         'Icon(DaiyuIcons.Check, "已选择", Modifier.size(14.dp)',
                         'import app.daiyu.android.ui.haptics.selectable'):
            self.assertIn(fragment, text)
        self.assertNotIn('maxLines = 1', text)
        self.assertNotIn('.height(32.dp)', text)

    def test_provider_preserves_tags_lifecycle_and_exact_callback(self):
        components = source('ui/screens/settings/ProviderSettingsComponents.kt')
        text = components.split('fun ProviderChoiceRow(', 1)[1].split('\n}', 1)[0]
        self.assertIn('if (expanded && enabled) OptionSelectionSheet(title', text)
        self.assertIn('Modifier.testTag("$tag-menu")', text)
        self.assertIn('OptionSelectionItem(choice, selected = index == selectedIndex', text)
        self.assertIn('Modifier.testTag(optionTags[index])', text)
        self.assertIn('Lifecycle.Event.ON_PAUSE) expanded = false', text)
        self.assertIn('dismissOnSelection: Boolean = false', text)
        self.assertIn('val currentEnabled by rememberUpdatedState(enabled && !busy)', text)
        self.assertIn('{ menuVisit++; expanded = true }', text)
        self.assertRegex(text, r'val visit = menuVisit\s*choices\.forEachIndexed \{ index, choice ->\s*'
                               r'val select: \(\) -> Unit = \{\s*'
                               r'if \(visit == menuVisit && expanded && currentEnabled && '
                               r'lifecycle\.currentState\.isAtLeast\(Lifecycle\.State\.RESUMED\)\) \{\s*'
                               r'if \(dismissOnSelection\) expanded = false\s*onSelect\(index\)\s*\}\s*\}')
        self.assertEqual(text.count('onSelect(index)'), 1)
        self.assertIn('this[RetainedProviderChoice] = select },\n                    onClick = select)', text)
        self.assertIn('remember(tag) { mutableStateOf(false) }', text)
        self.assertIn('DisposableEffect(lifecycle, tag, enabled)', text)
        self.assertNotIn('DropdownMenu(', components)

    def test_all_five_provider_choice_callers_keep_their_business(self):
        settings = SRC / 'ui/screens/settings'
        sources = {p.name: p.read_text() for p in settings.glob('*.kt')}
        calls = {name: text for name, text in sources.items() if 'ProviderChoiceRow(' in text}
        # Four settings choices keep the sheet open; balance presets use inline segments.
        self.assertEqual({name: text.count('ProviderChoiceRow("') for name, text in calls.items()}, {
            'ProviderSettingsComponents.kt': 1, 'ModelSettingsScreen.kt': 1,
            'CompressionSettingsForm.kt': 1, 'DaiyuPromptCacheFields.kt': 1, 'AppearanceSettingsScreen.kt': 2,
            'CatalogModelEditorDialog.kt': 1,
        })
        for name, text in calls.items():
            if name == 'CatalogModelEditorDialog.kt':
                self.assertIn('if (showUpstreamFormat)', text)
                self.assertIn('value = value.copy(upstreamProtocol = formats[it])', text)
                self.assertIn('selectedIndex = selected, dismissOnSelection = true', text)
            elif name != 'AppearanceSettingsScreen.kt':
                self.assertNotIn('dismissOnSelection = true', text, name)
        self.assertIn('draft.selectProtocol(protocols[choice])', calls['ProviderSettingsComponents.kt'])
        balance = sources['ProviderBalanceFields.kt']
        self.assertIn('ProviderSegments(names, presets.map { "provider-balance-preset:$it" }, presets.indexOf(options.preset)', balance)
        self.assertIn('change(BalanceOption.applyPreset(presets[it], options))', balance)
        self.assertIn('visit.get() && latestEnabled && latestDraft === draft && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)', balance)
        self.assertIn('latestChange(draft.copy(balanceOption = value))', balance)
        segments = sources['ProviderSettingsComponents.kt'].split('fun ProviderSegments(', 1)[1].split('\n}', 1)[0]
        self.assertIn('testTag(tags[index]).selectable(selected = selected, enabled = enabled, role = Role.Tab', segments)
        self.assertIn('onClick = { if (!selected) onSelect(index) }', segments)
        self.assertEqual(segments.count('onSelect(index)'), 1)
        self.assertIn('changeDraft(draft.copy(responsesPath = if (index == 0) "/v1/responses" else "/responses"))',
                      calls['ModelSettingsScreen.kt'])
        self.assertIn('selectedIndex = selected, busy = saving', calls['CompressionSettingsForm.kt'])
        self.assertIn('onSave(draft.copy(summaryProtocol = protocols[index]))', calls['CompressionSettingsForm.kt'])
        self.assertIn('draft.copy(promptCacheRetention = values[index])', calls['DaiyuPromptCacheFields.kt'])
        appearance = calls['AppearanceSettingsScreen.kt']
        blur, navigation = appearance.split('ProviderChoiceRow("顶栏模糊样式"', 1)[1].split(
            'ProviderChoiceRow("消息导航按钮位置"', 1)
        self.assertIn('selectedIndex = state.topBarBlurStyle.ordinal) { index ->', blur)
        self.assertIn('val style = AppearanceTopBarBlurStyle.entries[index]', blur)
        self.assertIn('if (style != state.topBarBlurStyle) onChange(state.copy(topBarBlurStyle = style))', blur)
        self.assertIn('selectedIndex = state.messageNavigationSide.ordinal, dismissOnSelection = true) { index ->', navigation)
        self.assertIn('val side = AppearanceMessageNavigationSide.entries[index]', navigation)
        self.assertIn('if (side != state.messageNavigationSide) onChange(state.copy(messageNavigationSide = side))', navigation)

    def test_linux_keeps_scope_owner_and_option_identity(self):
        text = source('ui/screens/settings/LinuxSettingsScreen.kt')
        block = text.split('private fun LinuxChoiceRow(', 1)[1].split('private fun LinuxInstallAction(', 1)[0]
        for fragment in ('key(popupScope)', 'if (expanded && enabled) OptionSelectionSheet(title',
                         'if (enabled && expanded && ownerCurrent())', 'onSelect(index)',
                         'linux-choice:$tag:$index', 'selected = index == selectedIndex', 'semanticSelectChoice'):
            self.assertIn(fragment, block)
        self.assertNotIn('DropdownMenu(', block)

    def test_subagent_value_choices_are_separate_from_anchored_actions(self):
        row = source('ui/components/SubAgentProfileRow.kt')
        self.assertIn('if (usable && rolePicker) OptionSelectionSheet("职责"', row)
        self.assertIn('if (usable && tierPicker) OptionSelectionSheet("任务分工"', row)
        self.assertNotIn('SubAgentDropdownMenu(', row)
        tier = source('ui/components/SubAgentTaskTierButton.kt')
        self.assertIn('if (enabled && expanded) OptionSelectionSheet("任务分工"', tier)
        self.assertIn('DropdownMenu(expanded = expanded', tier)
        actions = source('ui/SubAgentSettingsScreen.kt')
        self.assertIn('if (editable) SubAgentDropdownMenu(expanded', actions)
        self.assertIn('SubAgentProfileRow(profile, providers, enabled = editable, settings = true', actions)
        settings = row.split('if (settings) {', 1)[1].split('} else if (LocalConversationAgentStyle.current)', 1)[0]
        self.assertIn('SubAgentSettingRow("模型"', settings)
        self.assertIn('if (currentUsable) { modelPicker = true }', settings)
        self.assertNotIn('DropdownMenuItem(text = { Text("配置")', actions)
        for label in ('重命名', '删除'):
            self.assertIn(f'Text("{label}"', actions)

    def test_resolution_selection_keeps_restrictions_and_binding_guards(self):
        text = source('ui/components/SubAgentProfileRow.kt')
        block = text.split('if (usable && resolutionPicker && config != null)', 1)[1].split('if (usable && modelPicker)', 1)[0]
        for fragment in ('OptionSelectionSheet("默认分辨率"', 'selected = profile.imageResolution == tier',
                         'enabled = usable && allowed', 'setOf("low", "high")',
                         'latest.providerId == profile.providerId && latest.modelId == profile.modelId && latest.role == "image_generation"'):
            self.assertIn(fragment, block)
        self.assertNotIn('AlertDialog(', block)

    def test_draft_choices_share_rows_and_only_edit_the_existing_draft(self):
        window = source('ui/components/subagent/ConversationAgentChoice.kt')
        self.assertIn('OptionSelectionSheet(title, onDismiss) { content() }', window)
        self.assertIn('OptionSelectionItem(label, selected, onClick = onClick)', window)
        self.assertNotIn('WindowDialog', window)
        form = source('ui/components/SubAgentProfileConfigDialog.kt').split('if (usable) choices?.let', 1)[1].split('private fun SubAgentDraftDialogActions', 1)[0]
        self.assertIn('session.edit { profile -> when (field)', form)
        self.assertNotIn('}; choices = null', form)
        self.assertNotIn('commitProfileDraft', form)
        self.assertNotIn('.verticalScroll(', form)

    def test_existing_models_actions_and_confirmations_are_not_migrated(self):
        model = source('ui/screens/chat/conversation/ChatModelPicker.kt')
        self.assertIn('ChatSelectionSheet(height = if (selection?.onAdd != null) 560.dp else 500.dp', model)
        skills = source('ui/screens/settings/SkillManagementScreen.kt')
        self.assertIn('DaiyuDropdownMenu(expanded', skills)
        linux = source('ui/screens/settings/LinuxSettingsScreen.kt')
        self.assertIn('DaiyuConfirmDialog(', linux)
        menu = source('ui/screens/chat/conversation/ChatMenuLayer.kt')
        self.assertIn('androidx.compose.material3.DropdownMenu(', menu)


if __name__ == '__main__':
    unittest.main()
