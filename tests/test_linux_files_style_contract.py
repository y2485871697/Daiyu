"""Source-only contracts; Compose rendering and interaction run in androidTest."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
SETTINGS = ROOT / 'app/src/main/kotlin/app/daiyu/android/ui/screens/settings'
COMPONENTS = ROOT / 'app/src/main/kotlin/app/daiyu/android/ui/components'


def read(name):
    return (SETTINGS / name).read_text()


class LinuxFilesStyleContract(unittest.TestCase):
    def test_only_integrated_workspace_overrides_the_existing_top_title(self):
        workspace = read('WorkspaceSettingsScreen.kt')
        self.assertIn('title = if (integratedLinux && location == LinuxFileLocation.WORKSPACE) "工作区" else pageTitle', workspace)
        linux = read('LinuxSettingsScreen.kt')
        self.assertIn('pageTitle = if (filesOnly) "工作区" else "Linux 工具环境"', linux)
        self.assertIn('SettingsScaffoldPage("Linux 工具环境", leave, compactTitle = true', linux)

    def test_bottom_navigation_limits_selection_to_icon_background(self):
        nav = read('LinuxSettingsNavigation.kt').split('internal fun LinuxFileLocationTabs')[0]
        self.assertIn('import app.daiyu.android.ui.haptics.selectable', nav)
        self.assertIn('selectableGroup()', nav)
        self.assertIn('role = Role.Tab', nav)
        self.assertIn('linux-tab:${tab.name.lowercase()}', nav)
        self.assertIn('linux-tab-indicator:${tab.name.lowercase()}', nav)
        self.assertIn('fontSize = 13.sp', nav)
        self.assertIn('size = 24.dp', nav)
        self.assertIn('size(width = 64.dp, height = 32.dp)', nav)
        self.assertIn('heightIn(min = 72.dp)', nav)
        self.assertIn('horizontalCutoutPadding()', nav)
        column, icon = nav.split('Box(Modifier.size(width = 64.dp', 1)
        self.assertNotIn('background(colors.primary', column)
        self.assertNotIn('.background(', column.split('Column(Modifier.weight(1f)', 1)[1])
        self.assertIn('background(if (active) colors.primary else colors.primaryContainer)', icon)
        self.assertNotIn('height = 3.dp', nav)

    def test_navigation_colors_use_theme_pairs_instead_of_sampled_reference_colors(self):
        nav = read('LinuxSettingsNavigation.kt')
        bottom = nav.split('internal fun LinuxFileLocationTabs', 1)[0]
        files = read('SettingsSegmentedTabs.kt')
        self.assertIn('val tint = if (active) colors.onPrimary else colors.onPrimaryContainer', bottom)
        self.assertIn('color = if (active) colors.primary else colors.onPrimaryContainer', bottom)
        self.assertIn('tint = tint', bottom)
        for source in [bottom, files]:
            self.assertIn('background(if (active) colors.primary else colors.primaryContainer)', source)
            self.assertNotIn('primary.copy(alpha = .12f)', source)
            self.assertNotIn('Color(0x', source)
            self.assertNotIn('assistantPreviewPalette', source)
            self.assertNotIn('conversationAgentColors', source)
        self.assertIn('val tint = (if (active) colors.onPrimary else colors.onPrimaryContainer)', files)
        self.assertIn('.copy(alpha = if (enabled) 1f else .45f)', files)
        self.assertIn('color = tint', files)
        self.assertIn('BorderStroke(1.dp, colors.outline)', files)
        self.assertIn('.background(colors.outline)', files)

    def test_navigation_inset_and_callback_owners_stay_with_parent(self):
        page = read('LinuxSettingsScreen.kt')
        nav = read('LinuxSettingsNavigation.kt')
        self.assertEqual(page.count('.navigationBarsPadding()'), 1)
        self.assertNotIn('navigationBarsPadding()', nav)
        self.assertLess(page.index('.navigationBarsPadding()'), page.index('Box(Modifier.weight(1f))'))
        self.assertIn('tabScope === renderedTabScope && tab != it', page)
        self.assertIn('tabScope = Any(); installRequest = null; awaitingInstallPreparation = false; confirmPending = false; tab = it', page)

    def test_file_source_segmented_control_preserves_disabled_and_tab_semantics(self):
        nav = read('LinuxSettingsNavigation.kt').split('internal fun LinuxFileLocationTabs', 1)[1].split('internal fun linuxBrowsableRootfs')[0]
        shared = read('SettingsSegmentedTabs.kt')
        for token in ['SettingsSegmentedTabs(', 'selectedIndex = selected.ordinal',
                      'enabled = enabled', 'linux-files:${LinuxFileLocation.entries[it].name.lowercase()}',
                      'onSelect = { onSelect(LinuxFileLocation.entries[it]) }']:
            self.assertIn(token, nav)
        for token in ['BorderStroke(1.dp', 'RoundedCornerShape(28.dp)', 'enabled = enabled',
                      'role = Role.Tab', 'maxLines = 2, textAlign = TextAlign.Center',
                      'selectableGroup()', 'horizontalArrangement = Arrangement.Center',
                      'heightIn(min = 48.dp)', 'Text(label,']:
            self.assertIn(token, shared)
        for source in [nav, shared]:
            self.assertNotIn('DaiyuIcons.Check', source)
            self.assertNotIn('linux-files-indicator:', source)
            self.assertNotIn('height = 3.dp', source)
        self.assertNotIn('DaiyuIcon(', shared)
        self.assertNotIn('Spacer(', shared)

    def test_topbar_uses_existing_real_actions_not_a_callback_registration_side_channel(self):
        panel = read('PrivateWorkspacePanel.kt')
        actions = panel.split('return LinuxFilePanel(actions = {', 1)[1].split('}, content = {', 1)[0]
        self.assertIn('onClick = importFile', actions)
        self.assertIn('val importEnabled = controlsEnabled && listing != null', actions)
        self.assertIn('onClick = importFile, enabled = importEnabled', actions)
        self.assertIn('val semanticImport = hapticClick(importEnabled, importFile)', actions)
        self.assertIn('if (importEnabled) onClick { semanticImport(); true } else disabled()', actions)
        self.assertIn('if (controlsEnabled) onClick { semanticRefresh(); true } else disabled()', actions)
        self.assertIn('workspace-private-refresh', actions)
        self.assertIn('DaiyuIcons.Export, "上传文件"', actions)
        self.assertNotIn('SettingsCard', actions)
        self.assertNotIn('SettingsNote', actions)
        parent = read('WorkspaceSettingsScreen.kt')
        toolbar = parent.split('SettingsScaffoldPage(', 1)[1].split('    }) {', 1)[0]
        for token in ['compactTitle = true', 'privatePanel?.actions?.invoke()',
                      'rootfsPanel?.actions?.invoke()', 'workspace-refresh', 'linux-open-terminal']:
            self.assertIn(token, toolbar)
        self.assertLess(toolbar.index('privatePanel?.actions'), toolbar.index('linux-open-terminal'))
        self.assertNotIn('LinuxFilePanelHeader', parent)

    def test_file_cards_and_path_are_separate_from_toolbar_and_each_other(self):
        panel = read('PrivateWorkspacePanel.kt')
        self.assertIn('if (compact) LinuxFileEntryCard(located = entry.isLocatedFile(initialFile)) { entryContent() }', panel)
        self.assertIn('else SettingsCard { entryContent() }', panel)
        self.assertNotIn('SettingsCard { directoryContent() }', panel)
        rootfs = read('LinuxRootfsPanel.kt')
        self.assertIn('LinuxFileEntryCard(located = entry.isLocatedFile(initialFile)) {', rootfs)
        self.assertIn('summary = entry.relative', rootfs)
        self.assertIn('PrivateWorkspacePaths.editableRootfs(context.filesDir, checkNotNull(root))', rootfs)
        self.assertNotIn('importFile(', rootfs)
        self.assertNotIn('.delete(', rootfs)
        components = read('LinuxFileComponents.kt')
        self.assertIn('parentTag: String, onParent: (() -> Unit)?', components)
        self.assertIn('enabled = onParent != null', components)
        self.assertIn('RoundedCornerShape(16.dp)', components)

    def test_integrated_pages_have_no_static_descriptions_or_duplicate_panel_titles(self):
        components = read('LinuxFileComponents.kt')
        for name in ['LinuxFileDescription', 'LinuxFilePanelHeader', 'LinuxFileAction']:
            self.assertNotIn(name, components)
        private = read('PrivateWorkspacePanel.kt')
        standalone = private.split('if (!compact) {', 1)[1].split('        notice?.let', 1)[0]
        description = '应用专属目录，与只读共享和 Linux 挂载分开。导入按可用存储空间处理，无固定单文件大小门槛；删除文件夹会同时删除其中的内容。'
        self.assertIn(description, standalone)
        self.assertEqual(private.count(description), 1)
        self.assertNotIn('导入单文件上限', private)
        self.assertNotIn('256 MiB', private)
        shared = read('WorkspaceSettingsScreen.kt')
        self.assertIn('if (!integratedLinux) SettingsNote("选择要共享的目录或文件，访问只读。Linux 目录挂载在 Linux 工具环境中单独配置。")', shared)
        self.assertIn('summary = if (integratedLinux) null else', shared)
        rootfs = read('LinuxRootfsPanel.kt')
        self.assertNotIn('Rootfs 仅供只读浏览', rootfs)
        self.assertNotIn('LinuxFilePanelHeader', rootfs)
        basic = read('LinuxSettingsScreen.kt')
        self.assertIn('choices = listOf("Alpine", "Debian")', basic)
        self.assertIn('choices: List<String>', basic)
        self.assertNotIn('choice.second', basic)
        for text in ['轻量的 musl 环境', '软件兼容性更好的 glibc 环境',
                     '无需 Root，使用独立的私有 Linux 环境', '使用 Root 与独立挂载空间，保留已有环境']:
            self.assertNotIn(text, basic)

    def test_file_scope_reads_are_silent_without_removing_operation_feedback(self):
        private = read('PrivateWorkspacePanel.kt')
        self.assertNotIn('else if (busy || request != null) SettingsNote("正在处理私有文件")', private)
        self.assertIn('else if (busy) SettingsNote("正在处理私有文件")', private)
        self.assertIn('SettingsNote(if (total == null) "正在传输：$copied" else "正在传输：$copied / $total")', private)
        rootfs = read('LinuxRootfsPanel.kt')
        self.assertNotIn('正在读取 Rootfs', rootfs)
        self.assertIn('if (busy) SettingsNote("正在处理 Rootfs 文件")', rootfs)
        shared = read('WorkspaceSettingsScreen.kt')
        self.assertNotIn('if (busy || !loaded) SettingsNote("正在读取共享状态")', shared)
        self.assertNotIn('正在读取目录', shared)
        self.assertIn('if (busy) SettingsNote("正在读取共享状态")', shared)
        self.assertIn('else if (loaded && request == null && grants.isEmpty())', shared)

    def test_workspace_panels_publish_full_sorted_snapshots_as_lazy_rows(self):
        for name in ('LinuxRootfsPanel.kt', 'PrivateWorkspacePanel.kt'):
            source = read(name)
            with self.subTest(panel=name):
                self.assertIn('files.listAll(directory', source)
                self.assertIn('files.parentAll(directory', source)
                self.assertIn('items(shown.entries, key =', source)
                self.assertNotIn('shown.entries.forEach', source)
                self.assertNotIn('仅显示前 100 项', source)
        screen = read('WorkspaceSettingsScreen.kt')
        self.assertIn('privatePanel?.content?.invoke(this)', screen)
        self.assertIn('rootfsPanel?.content?.invoke(this)', screen)
        self.assertIn('onDirectoryChanged = { listState.requestScrollToItem(0) }', screen)

    def test_file_operation_banner_does_not_show_success(self):
        for name in ('LinuxRootfsPanel.kt', 'PrivateWorkspacePanel.kt'):
            source = read(name)
            with self.subTest(panel=name):
                for message in ('条目已删除', '条目已重命名', '文件夹已创建', '文件已导入私有工作区', '文件已导出'):
                    self.assertNotIn(message, source)
                self.assertIn('删除未完成；部分内容可能已移除，请刷新检查', source)
                self.assertIn('重命名失败；名称可能已存在或条目已变更', source)
                self.assertIn('if (current()) load(clearNotice = false)', source)

    def test_empty_errors_confirmations_and_access_fences_remain(self):
        for name, texts in {
            'PrivateWorkspacePanel.kt': ['此私有目录为空',
                '私有目录未读取，请重试',
                'else -> "文件传输失败；请刷新检查结果，不会自动重试"',
                '已取消导入；未发布不完整文件',
                '已取消导出；目标可能包含部分内容',
                '存储空间不足，文件未完成传输；导入临时文件已清理',
                '文件访问授权已失效，请重新选择文件',
                '删除未完成；部分内容可能已移除，请刷新检查',
                'current() && !busy && !sharedBusy() && pending == null && request == null && directory != null',
                'lifecycle.withResumed', 'permitted(at)'],
            'LinuxRootfsPanel.kt': ['Rootfs 未读取，请刷新或检查环境状态', '此目录为空',
                '当前环境暂无可浏览的 Rootfs', '!visit.get() || !parentVisit.get() || token.get()'],
            'WorkspaceSettingsScreen.kt': ['还没有共享目录或文件',
                '撤销后，本应用将无法再读取该目录或文件。不会删除原文件。',
                'fileScope === renderedScope', 'epoch.get() != pickerCallbackEpoch'],
        }.items():
            for text in texts:
                with self.subTest(name=name, text=text):
                    self.assertIn(text, read(name))

        dialogs = (COMPONENTS / 'WorkspaceEntryDialogs.kt').read_text()
        delete = dialogs.split('"delete" -> DaiyuDeleteConfirmDialog(', 1)[1].split('"actions" ->', 1)[0]
        self.assertIn('confirmEnabled = enabled()', delete)
        self.assertIn('if (enabled()) { stage = "submitted"; onDelete() }', delete)
        self.assertNotIn('无法撤销。', delete)
        shared = (COMPONENTS / 'DaiyuDeleteConfirmDialog.kt').read_text()
        self.assertNotIn('DaiyuIcons.Close', shared)
        self.assertIn('DeleteConfirmButton(confirmText, onConfirm, Color.White, red,', shared)

    def test_settings_share_compact_topbar_without_changing_non_settings_defaults(self):
        adaptive = (COMPONENTS / 'AdaptiveTopAppBar.kt').read_text()
        scaffold = (COMPONENTS / 'MiuixScaffoldPage.kt').read_text()
        for source in [adaptive, scaffold]:
            self.assertIn('compactTitle: Boolean = false', source)
        self.assertIn('if (compactTitle || rememberIsWideScreen())', adaptive)
        self.assertIn('compactTitle = compactTitle', scaffold)
        self.assertIn('compactTitle: Boolean = true', read('SettingsScaffold.kt'))
        self.assertIn('compactTitle = compactTitle', read('SettingsScaffold.kt'))
        self.assertIn('leave, compactTitle = true, actions', read('LinuxSettingsScreen.kt'))

    def test_compact_and_standalone_file_action_regressions_share_original_guards(self):
        test = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/PrivateWorkspacePanelTest.kt').read_text()
        for token in ['compact = false', 'compact = true',
                      'rememberPrivateWorkspacePanel(access, gate, compact = compact)',
                      'actions = { panel.actions() }', 'node("workspace-private-actions:sub/keep.txt").assertDoesNotExist()',
                      'performTouchInput { longClick() }', 'assertTrue(sub.isDirectory)',
                      'realPauseResume(activity, atPause = { retained() })']:
            self.assertIn(token, test)

    def test_device_test_source_keeps_selection_disabled_and_large_font_both_themes(self):
        test = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/settings/LinuxSettingsNavigationTest.kt').read_text()
        for token in ['testBottomNavigationHasTwoTabTargetsAndOneStableSelectionIndicator',
                      'testFileLocationTabsPreserveSelectionAndDisabledState',
                      'fontScale = 1.3f', 'width(320.dp)', 'for (dark in listOf(false, true))',
                      'assertHeightIsAtLeast(48.dp)', 'Role.Tab', 'assertIsNotEnabled()',
                      'testNavigationUsesThemeColorPairsBeforeAndAfterSelectionInBothThemes',
                      'captureToImage().toPixelMap()', 'colors.primaryContainer', 'colors.onPrimaryContainer',
                      'val showKey = Any()', 'var tab by remember(showKey)', 'var location by remember(showKey)']:
            self.assertIn(token, test)


if __name__ == '__main__':
    unittest.main()
