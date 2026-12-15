"""Colour responsibility wiring; visual and gesture checks remain Android tests."""
from pathlib import Path
import unittest
ROOT = Path(__file__).resolve().parents[1]
SRC = ROOT / 'app/src/main/kotlin/app/daiyu/android'
def source(path): return (SRC / path).read_text()

class AppearanceRolesContractTest(unittest.TestCase):


    def test_default_bubbles_are_user_only_and_edit_cancel_uses_secondary_role(self):
        chat = source('ui/screens/chat/conversation/ChatMessageList.kt')
        self.assertIn('color = conversationColors().bubbleText', chat)
        assistant = chat.split('internal fun AssistantTurn(', 1)[1].split('internal fun UserMessageText', 1)[0]
        self.assertNotIn('.background(', assistant)
        self.assertNotIn('bubble', assistant.lower())
        self.assertIn('val bubbleText: Color = text', source('ui/screens/chat/conversation/ConversationAppearance.kt'))
        editing = source('ui/screens/chat/conversation/ComposerMessageEdit.kt')
        self.assertIn('resolveAppearanceActions(LocalAppearanceDark.current)', editing)
        self.assertIn('background(colors.secondaryContainer)', editing)
        self.assertIn('color = colors.onSecondary', editing)
        self.assertNotIn('InlineMessageEdit(actions)', chat)


    def test_selected_row_tools_and_filter_have_distinct_roles(self):
        palette = source('ui/components/ConversationPanePreview.kt')
        pane = source('ui/components/ConversationSidePaneScaffold.kt')
        for role in ('selectionContainer', 'selectionBorder', 'selectionContent', 'utilityContainer'):
            self.assertIn(role, palette); self.assertIn(role, pane)
        self.assertNotIn('conversationPanePreviewPalette().bubble', pane)
        self.assertIn('val danger = Color(0xFFBC6575)', palette)
        self.assertIn('val selectionContainer = if (dark) Color(0x2AC0ACD7) else Color(0xFFEBE4F5)', palette)
        self.assertIn('val selectionContent = if (dark) text else Color(0xFF573C73)', palette)
        self.assertIn('val folder = if (dark) Color(0xFF786A89) else Color(0xFFE8DFF5)', palette)
        self.assertIn('val folderText = if (dark) Color(0xFFF5EFFA) else Color(0xFF603F80)', palette)
        chip = pane.split('private fun DrawerChip(', 1)[1].split('\n}', 1)[0]
        self.assertIn('selected -> colors.folder\n', chip)
        self.assertIn('selected -> colors.folderText', chip)
        self.assertIn('else -> colors.folderIdle\n', chip)
        self.assertIn('val selectionBackground = colors.selectionContainer', source('ui/screens/chat/conversation/ChatMenus.kt'))
        self.assertIn('val selectedBackground = colors.selectionContainer', source('ui/screens/chat/conversation/ChatModelPicker.kt'))

    def test_sending_is_primary_and_never_reads_secondary_accent(self):
        actions = source('ui/screens/chat/conversation/ChatAppearance.kt').split('internal fun chatActionColors()', 1)[1].split('internal data class ChatChromeColors', 1)[0]
        self.assertNotIn('secondaryAccentColor', actions)
        self.assertIn('val filled = LocalAppearanceDark.current', actions)
        self.assertIn('appendContainer = buttons.primary', actions)

    def test_settings_subagent_confirms_use_danger_containers_without_changing_menus(self):
        settings = source('ui/SubAgentSettingsScreen.kt')
        self.assertEqual(2, settings.count('app.daiyu.android.ui.components.DaiyuDeleteConfirmDialog('))
        shared = source('ui/components/DaiyuDeleteConfirmDialog.kt')
        self.assertIn('val red = Color(if (dark) 0xFFCB6B70 else 0xFFBB5358)', shared)
        self.assertIn('DeleteConfirmButton(confirmText, onConfirm, Color.White, red,', shared)
        self.assertIn('repository.removePreset(preset.id)', settings)
        self.assertIn('editor.remove(profile.id)', settings)

    def test_fixed_delete_role_is_opt_in_and_menu_rows_keep_original_style(self):
        buttons = source('ui/screens/assistants/AssistantPreviewComponents.kt')
        self.assertIn('val deletion = deletionAppearance && !actionRow', buttons)
        self.assertIn('deletion -> colors.dangerContainer', buttons)
        self.assertIn('deletion -> colors.onDangerContainer', buttons)
        dialogs = source('ui/components/MiuixDialogActions.kt')
        self.assertIn('color = destructiveColors().container', dialogs)
        self.assertIn('textColor = destructiveColors().content', dialogs)
        self.assertIn('else if (destructive)', dialogs)
        revoke = source('ui/screens/settings/WorkspaceSettingsScreen.kt')
        self.assertNotIn('deletionAppearance', revoke)
        picker = source('ui/screens/assistants/AssistantPickerDialogs.kt')
        menu = picker.split('internal fun AssistantActionsDialog',1)[1].split('internal fun AssistantDeleteDialog',1)[0]
        self.assertNotIn('deletionAppearance', menu)

    def test_subagent_delete_is_explicit_and_disabled_guards_remain(self):
        dialog = source('ui/components/SubAgentProfileConfigDialog.kt')
        for fragment in ('deletion = editing', 'primaryColor = destructiveColors().container',
                         'onPrimaryColor = destructiveColors().content',
                         'if (deletion) deletionButtonColors()', 'session.canDelete(latestEditor, latestEnabled)',
                         'session.canDelete(latestEditor, latestEnabled, ticket)'):
            self.assertIn(fragment, dialog)

    def test_direct_delete_controls_use_semantic_pair_or_foreground_only(self):
        for path in ('ui/screens/settings/RequestBodyFieldsEditor.kt',
                     'ui/screens/settings/GenerationSettingsScreen.kt'):
            self.assertIn('deletionButtonColors()', source(path), path)
        self.assertIn('else destructiveColors().container', source('ui/screens/settings/ProviderDirectoryPage.kt'))
        inline = source('ui/screens/settings/ProviderInlineEditors.kt')
        self.assertIn('containerColor = destructiveColors().container', inline)
        self.assertIn('contentColor = destructiveColors().content', inline)
        self.assertIn('tint = LocalContentColor.current', inline)
        for path in ('ui/screens/settings/LocalCatalogModelsScreen.kt', 'ui/screens/settings/McpSettingsScreen.kt'):
            self.assertIn('deletionAppearance = true', source(path))
        for path in ('ui/components/WorkspaceEntryDialogs.kt', 'ui/screens/chat/ManageChatsScreen.kt'):
            self.assertIn('DaiyuDeleteConfirmDialog(', source(path))
        private = source('ui/screens/settings/PrivateWorkspacePanel.kt')
        self.assertIn('WorkspaceEntryDialogs(action.entry.name, action.entry.directory, enabled = { actionCurrent(action) },', private)
        self.assertIn('onRename = { modify(action, it) }, onDelete = { modify(action, null) },', private)

    def test_message_delete_keeps_original_neutral_toolbar_color(self):
        bar = source('ui/screens/chat/conversation/MessageActionBar.kt')
        self.assertIn('val actionsEnabled = interactionEnabled && messageActionsEnabled && actions.messageActionsEnabled', bar)
        self.assertIn('val actionTint = colors.muted.copy(alpha = if (actionsEnabled) 1f else .38f)', bar)
        delete = bar.split('TooltipBox(text = "删除", enabled = actionsEnabled && acceptsInput)', 1)[1].split('if (timestamp.isNotBlank())', 1)[0]
        self.assertIn('ConversationIconButton(onClick = { actions.onDeleteTurn(id) }, enabled = actionsEnabled && acceptsInput,', delete)
        self.assertIn('modifier = Modifier.traceDeleteDown(', delete)
        self.assertIn('Icon(DaiyuIcons.Delete, "删除", Modifier.size(13.dp), tint = actionTint)', delete)
        self.assertNotIn('colorScheme.error', delete)

    def test_explicit_theme_mode_and_tertiary_are_bridged_without_recoloring_browser(self):
        for path in ('ui/components/ConversationPanePreview.kt', 'ui/components/UsagePresentation.kt',
                     'ui/components/subagent/ConversationAgentStyle.kt', 'ui/screens/assistants/AssistantPreviewComponents.kt',
                     'ui/screens/chat/conversation/ConversationAppearance.kt', 'ui/screens/settings/LinuxSettingsTheme.kt'):
            self.assertIn('LocalAppearanceDark.current', source(path))
        theme = source('ui/app/AgentAppTheme.kt')
        self.assertIn('LocalAppearanceDark provides isDark', theme)
        self.assertEqual(2, theme.count('onTertiaryContainer = materialDefaults.onTertiaryContainer'))
        self.assertIn('Color(0xFF528AD2)', source('browser/ported/ui/theme/Theme.kt'))

if __name__ == '__main__': unittest.main()
