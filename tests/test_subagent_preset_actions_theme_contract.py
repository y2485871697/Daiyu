"""Preset actions use an inset attachment-style sheet without a decorative group header."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
SHEET = ROOT / "app/src/main/kotlin/app/daiyu/android/ui/components/SubAgentPresetActionsSheet.kt"
SETTINGS = ROOT / "app/src/main/kotlin/app/daiyu/android/ui/SubAgentSettingsScreen.kt"


class SubAgentPresetActionsThemeContractTest(unittest.TestCase):
    def test_sheet_has_no_group_title_icon_or_header_divider(self):
        source = SHEET.read_text()
        for removed in ('Text(preset.name', 'subagent-preset-badge', 'subagent-preset-glyph',
                        'Icons.Rounded.AccountTree', 'HorizontalDivider(', 'assistantPreviewPalette'):
            self.assertNotIn(removed, source)

    def test_sheet_uses_an_inset_glass_surface_and_preserves_material_dismissal(self):
        source = SHEET.read_text()
        for token in ('ModalBottomSheet(', 'onDismissRequest = onDismiss', 'remember(preset.id, density)',
                      'WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom',
                      '.padding(start = 10.dp, end = 10.dp, bottom = 10.dp)', 'RoundedCornerShape(25.dp)',
                      '.background(Brush.linearGradient(colors.sheet))', 'containerColor = Color.Transparent',
                      'scrimColor = Color.Black.copy(alpha = .6f)', '.size(29.dp, 3.dp)',
                      'contentDescription = "${preset.config.mode.presetLabel}操作面板"'):
            self.assertIn(token, source)

    def test_rename_and_delete_keep_their_callbacks_and_delete_stays_red(self):
        actions = SHEET.read_text()
        self.assertIn('"重命名组", Icons.Rounded.Edit, colors.text, chevron, onRename', actions)
        self.assertIn('"删除组", Icons.Rounded.DeleteOutline, MaterialTheme.colorScheme.error, chevron, onDelete', actions)
        self.assertIn('.heightIn(min = 56.dp)', actions)
        self.assertIn('.clickable(role = Role.Button', actions)
        self.assertIn('onClick = onClick', actions)
        self.assertIn('Icon(DaiyuIcons.ChevronRight, null', actions)

    def test_editor_omits_the_explanation_item_but_keeps_real_status_and_retry(self):
        source = SETTINGS.read_text()
        self.assertNotIn('配置属于此预设组；会话应用时复制，后续修改互不影响。', source)
        self.assertIn('val groupLabel = group.config.mode.presetLabel', source)
        self.assertIn('val memberLabel = if (group.config.mode == CollaborationKind.PEER) "成员" else "子代理"', source)
        self.assertIn('val notice = when (state)', source)
        self.assertIn('else -> if (!editable) "当前${groupLabel}暂不可修改。" else null', source)
        self.assertIn('if (notice != null) item {', source)
        self.assertIn('${memberLabel}配置读取或保存失败：${state.reason}', source)
        self.assertIn('正在读取${groupLabel}配置…', source)
        self.assertIn('editor.retry()', source)

    def test_group_card_pixels_follow_verified_system_education_dismissal(self):
        source = (ROOT / "app/src/androidTest/kotlin/app/daiyu/android/SubAgentPresetActionsSheetTest.kt").read_text()
        body = source.split("fun testGroupCardIconUsesTheSamePrimaryAsDoneAndKeepsItsClick()", 1)[1]
        order = ['SubAgentPresetCard(SubAgentPreset("card-fixture"',
                 'Box(Modifier.matchParentSize().safeDrawingPadding())',
                 'Box(Modifier.align(Alignment.BottomStart).size(32.dp).testTag("group-card-education-blank").pointerInput(Unit)',
                 'while (true) awaitPointerEvent().changes.forEach { it.consume() }',
                 'ui.waitForIdle()',
                 'if (android.os.Build.VERSION.SDK_INT >= 36)',
                 'dismissDesktopEducationTooltip(instrumentation, ui, ui.onNodeWithTag("group-card-education-blank"))',
                 'captureScreenNode(icon)',
                 'assertTrue("Group card uses the same primary as Done", hasPrimaryPixel)',
                 'performClick()', 'assertEquals(1, clicks)']
        cursor = 0
        for token in order:
            cursor = body.index(token, cursor) + len(token)
        self.assertEqual(1, body.count("dismissDesktopEducationTooltip("))
        self.assertIn("< .01f", body)
        for forbidden in ("Thread.sleep", "KEYCODE_BACK", "catch (", "executeShellCommand"):
            self.assertNotIn(forbidden, body)


if __name__ == "__main__":
    unittest.main()
