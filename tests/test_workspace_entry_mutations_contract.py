from pathlib import Path
import unittest
ROOT = Path(__file__).resolve().parents[1]
A = ROOT / 'app/src/main/kotlin/app/daiyu/android'
def source(path): return (A / path).read_text()
class WorkspaceEntryMutationsContract(unittest.TestCase):
    def test_three_paths_share_dialog_and_real_mutation_wiring(self):
        for path in ['ui/screens/settings/PrivateWorkspacePanel.kt', 'ui/screens/settings/LinuxRootfsPanel.kt', 'MainActivity.kt']:
            self.assertIn('WorkspaceEntryDialogs(', source(path))
        for path in ['ui/screens/settings/PrivateWorkspacePanel.kt', 'ui/screens/settings/LinuxRootfsPanel.kt']:
            self.assertIn('.rename(', source(path))
            self.assertIn('.deleteTree(', source(path))
        self.assertIn('controller.modifyWorkspaceEntryOnWorker(', source('MainActivity.kt'))
        self.assertIn('conversationWorkspaces.modifyEntry(', source('ChatController.kt'))
    def test_action_rows_match_voice_reference_and_preserve_dismissal(self):
        ui = source('ui/components/WorkspaceEntryDialogs.kt')
        for token in ['ChatSelectionSheet(', 'Modifier.size(24.dp)', 'Modifier.weight(1f)', 'DaiyuIcons.ChevronRight',
                      'Modifier.size(18.dp)', 'heightIn(min = 56.dp)', 'onDismiss = onDismiss', 'showCloseButton = false', 'DaiyuDeleteConfirmDialog(']:
            self.assertIn(token, ui)
        self.assertNotIn('java.io', ui)
    def test_cards_keep_long_press_without_more_button(self):
        ui = source('ui/screens/settings/PrivateWorkspacePanel.kt')
        self.assertNotIn('workspace-private-actions:', ui)
        self.assertNotIn('DaiyuIcons.More', ui)
        self.assertNotIn('Modifier.rotate', ui)
        rows = ui.split('items(shown.entries, key =', 1)[1]
        for token in ['.combinedClickable(', 'onLongClickLabel = "文件操作"', 'entryCurrent()', 'WorkspaceAction(entry, renderedEpoch)']:
            self.assertIn(token, rows)
    def test_all_entry_menus_hide_cancel_but_keep_confirm_cancellation(self):
        ui = source('ui/components/WorkspaceEntryDialogs.kt')
        menu = ui.split('"actions" -> ChatSelectionSheet(', 1)[1]
        self.assertNotIn('"cancel"', menu)
        self.assertNotIn('DaiyuIcons.Close', menu)
        self.assertIn('onDismiss = onDismiss', menu)
        self.assertIn('add(DeliveryMenuOption("rename", "重命名", DaiyuIcons.Edit, DaiyuFeatureColor.BLUE', menu)
        self.assertIn('add(DeliveryMenuOption("delete", "删除", DaiyuIcons.Delete', menu)
        self.assertIn('add(DeliveryMenuOption("export", "导出文件", DaiyuIcons.Import, DaiyuFeatureColor.TEAL', menu)
        rename = ui.split('"rename" ->', 1)[1].split('"delete" ->', 1)[0]
        self.assertIn('WorkspaceNameDialog(', rename)
        self.assertIn('"取消"', source('ui/components/WorkspaceNameDialog.kt'))
        self.assertIn('"delete" -> DaiyuDeleteConfirmDialog(', ui)
        self.assertIn('"workspace-cancel"', source('ui/components/ConversationWorkspaceSheet.kt'))
    def test_file_options_use_shared_policy_and_pinned_copy(self):
        panel = source('ui/screens/settings/PrivateWorkspacePanel.kt')
        menu = source('ui/components/WorkspaceEntryDialogs.kt')
        self.assertIn('if (!directory) {', menu)
        self.assertIn('addAll(fileOptions)', menu)
        self.assertIn('else if (colors.dark) option.tint.dark else option.tint.light', menu)
        self.assertIn('fileMenuOptions(action) { if (actionCurrent(action)) selected = it }', panel)
        self.assertIn('fileOptions = if (action.entry.directory || action.entry.symbolicLink) emptyList()', panel)
        for token in ('FilePreview(action', 'DeliveryHtmlBrowser(it', 'action.entry.relative)',
                      'DeliveryActions.launchCopy(context', 'files.copySelected(action.entry', 'MAX_BROWSER_HTML_BYTES'):
            self.assertIn(token, panel)
        self.assertNotIn('DeliveryAction.SAVE', panel)
        self.assertNotIn('DeliveryAction.LOCATE', panel)
        copy = source('workspace/PrivateWorkspaceFiles.kt').split('internal fun copySelected(', 1)[1].split('fun readPage', 1)[0]
        for token in ('pinned(entry, cancelled)', 'readVerified(descriptor', 'stat.st_nlink == 1L', 'identity(after) == before'):
            self.assertIn(token, copy)

    def test_rename_uses_creation_field_and_hint_without_search_or_close(self):
        ui = source('ui/components/WorkspaceEntryDialogs.kt')
        rename = ui.split('"rename" ->', 1)[1].split('"delete" ->', 1)[0]
        self.assertIn('WorkspaceNameDialog(', rename)
        self.assertIn('name, "文件夹名称", "保存"', rename)
        self.assertIn('enabled = enabled', rename)
        self.assertNotIn('AssistantSearchField(', rename)
        self.assertNotIn('AssistantPreviewField(', rename)
        field = source('ui/components/WorkspaceNameDialog.kt')
        for token in ['ChatSelectionSheet(', 'showCloseButton = false', 'TextField(', 'label = hint',
                      'useLabelAsPlaceholder = true', 'singleLine = true', 'managedInput()',
                      'testTag("prompt-input")', 'testTag("dialog-cancel")', 'testTag("dialog-confirm")']:
            self.assertIn(token, field)
        self.assertNotIn('WindowDialog(', field)
        search = source('ui/screens/assistants/AssistantSearchField.kt')
        self.assertIn('Icon(AssistantPreviewIcons.Search,', search)
        self.assertNotIn('showSearchIcon', search)
    def test_rootfs_protection_is_below_ui_and_applies_to_destination(self):
        files = source('workspace/PrivateWorkspaceFiles.kt')
        self.assertEqual(files.count('check(canModify(entry))'), 2)
        self.assertIn('WorkspaceEntryPolicy.mutable(targetRelative, paths.rootfsMutations)', files)
        self.assertIn('paths.rootfsMutations', files)
        self.assertIn('OsConstants.O_NOFOLLOW', files)
        self.assertIn('java.nio.file.Files.move(source, target)', files)
        self.assertNotIn('REPLACE_EXISTING', files)
    def test_picker_keeps_fixed_workspace_root_and_snapshot_entries(self):
        access = source('workspace/ConversationWorkspaceAccess.kt')
        self.assertIn('PrivateWorkspacePaths(context.filesDir)', access)
        self.assertIn('files.directoryAt(relative)', access)
        self.assertIn('entry.relative.substringBeforeLast', access)
        ui = source('ui/components/ConversationWorkspaceSheet.kt')
        self.assertIn('items(directory.entries', ui)
        self.assertIn('onLongClick = onLongClick', ui)
        self.assertIn('if (entry.directory) onNavigate', ui)
    def test_rootfs_mutation_blocks_parent_controls_and_uses_epoch(self):
        rootfs = source('ui/screens/settings/LinuxRootfsPanel.kt')
        for token in ['parentVisit.get()', 'epoch.get() != at', 'onOccupied(true)', 'onOccupied(false)', 'sharedBusy()']:
            self.assertIn(token, rootfs)
        host = source('ui/screens/settings/WorkspaceSettingsScreen.kt')
        self.assertIn('rootfs.environmentId == expectedRootfs.environmentId &&', host)
        self.assertIn('rootfs.generation == expectedRootfs.generation && rootfs.rootfs == expectedRootfs.rootfs', host)
        panel = host.split('val rootfsPanel =', 1)[1].split('\n    } else null', 1)[0]
        self.assertIn('rememberLinuxRootfsPanel(rootfs?.rootfs?.takeIf { rootfsMatches }, parentVisit = visit', panel)
        self.assertIn('ownerCurrent = { ownerCurrent() && fileScope === renderedScope }', panel)
        self.assertIn('sharedBusy = { busy || pendingTree != null }, onOccupied = { privateOccupied = it; onFileOccupied(it) }', panel)
        self.assertIn('LinuxFileLocationTabs(location, !busy && !privateOccupied && pendingTree == null)', host)
        self.assertIn('if (current() && !busy && !privateOccupied && pendingTree == null) onOpenTerminal()', host)
    def test_file_mutation_does_not_save_workspace_bindings(self):
        method = source('MainActivity.kt').split('private fun modifyConversationWorkspaceEntry(',1)[1].split('private fun editConversationWorkspace(',1)[0]
        self.assertIn('workspaceCurrent(changing)', method)
        self.assertIn('workspaceVisit !== changing', method)
        self.assertNotIn('persistConversationWorkspaces(', method)
        self.assertNotIn('saveWorkspaceOnWorker(', method)
        self.assertNotIn('choosing = false', method)

    def test_delete_confirmation_has_only_title_and_actions_with_original_guards(self):
        ui = source('ui/components/WorkspaceEntryDialogs.kt')
        delete = ui.split('"delete" -> DaiyuDeleteConfirmDialog(', 1)[1].split('"actions" ->', 1)[0]
        for token in ['title = if (directory) "删除这个文件夹？" else "删除这个文件？"',
                      'confirmEnabled = enabled()',
                      'onDismiss = { if (enabled()) onDismiss() }',
                      'if (enabled()) { stage = "submitted"; onDelete() }']:
            self.assertIn(token, delete)
        for token in ['将删除', '无法撤销', 'Text(', 'DaiyuIcons.Close', 'DaiyuConfirmDialog(']:
            self.assertNotIn(token, delete)
        self.assertEqual(1, delete.count('if (enabled()) onDismiss()'))
