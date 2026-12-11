"""The appearance pickers use the same value row and glass sheet as compression protocol."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
UI = ROOT / 'app/src/main/kotlin/app/daiyu/android/ui'
SETTINGS = UI / 'screens/settings'
SCREEN = (SETTINGS / 'AppearanceSettingsScreen.kt').read_text()
CHOICE = (SETTINGS / 'ProviderSettingsComponents.kt').read_text().split('fun ProviderChoiceRow(', 1)[1].split('fun ProviderFormError', 1)[0]
SHEET = (UI / 'components/OptionSelectionSheet.kt').read_text()
BLUR = SCREEN.split('if (blurSupported && state.blurEnabled)', 1)[1].split('item(key = "appearance_gestures")', 1)[0]


class AppearanceBlurSheetContractTest(unittest.TestCase):
    def test_blur_value_is_inline_before_the_selection_arrows(self):
        self.assertIn('ProviderChoiceRow("顶栏模糊样式", blurStyles[state.topBarBlurStyle.ordinal]', BLUR)
        self.assertIn('listOf("高斯模糊", "渐进模糊")', SCREEN)
        self.assertLess(CHOICE.index('Text(value,'), CHOICE.index('DaiyuIcon(DaiyuIcons.ChevronDown'))
        self.assertIn('val blurSupported = isRuntimeShaderSupported()', SCREEN)

    def test_uses_the_shared_scrollable_glass_sheet_and_selection_mark(self):
        self.assertIn('OptionSelectionSheet(title, onDismiss = { expanded = false }', CHOICE)
        self.assertIn('showCloseButton = false', SHEET)
        self.assertIn('.verticalScroll(rememberScrollState()).selectableGroup()', SHEET)
        self.assertIn('OptionSelectionItem(choice, selected = index == selectedIndex', CHOICE)
        for part in ('colors.selectionContainer', 'colors.selectionContent', 'DaiyuIcons.Check', 'Role.RadioButton'):
            self.assertIn(part, SHEET)
        self.assertIn('selectedIndex = state.topBarBlurStyle.ordinal', BLUR)
        self.assertIn('onChange(state.copy(topBarBlurStyle = style))', BLUR)

    def test_navigation_disclosure_does_not_toggle_feature(self):
        nav = SCREEN.split('item(key = "appearance_gestures")', 1)[1]
        self.assertIn('onRowClick = { messageNavigationExpanded = !messageNavigationExpanded }', nav)
        self.assertIn('.settingsDisclosureRotation(messageNavigationExpanded)', nav)
        self.assertIn('onChange(state.copy(messageNavigationEnabled = it))', nav)
        detail = nav.split('SettingsExpandableContent(messageNavigationExpanded)', 1)[1]
        self.assertIn('ProviderChoiceRow("消息导航按钮位置", navigationSides[state.messageNavigationSide.ordinal]', detail)
        self.assertIn('onChange(state.copy(messageNavigationSide = side))', detail)


if __name__ == '__main__':
    unittest.main()
