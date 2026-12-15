"""检查模型能力标签强调色的源码配置。"""
from pathlib import Path
import unittest
import re

ROOT = Path(__file__).resolve().parents[1]
SETTINGS = ROOT / "app/src/main/kotlin/app/daiyu/android/ui/screens/settings"


class ModelCapabilityAccentContractTest(unittest.TestCase):
    def setUp(self):
        self.source = (SETTINGS / "LocalCatalogModelsScreen.kt").read_text()
        self.tags = re.search(r"labels\.forEach \{ label ->(.*?)\n\s*}", self.source, re.S).group(1)

    def test_every_capability_tag_uses_the_primary_fill_and_matching_text(self):
        self.assertIn("color = MiuixTheme.colorScheme.onPrimary", self.tags)
        self.assertIn(".background(MiuixTheme.colorScheme.primary)", self.tags)
        for old_or_fixed_color in ("surfaceVariant", "onSurface", "Color(", ".copy(alpha"):
            self.assertNotIn(old_or_fixed_color, self.tags)

    def test_all_labels_keep_their_conditions_and_compact_noninteractive_layout(self):
        for fragment in ('modelContextWindowLabel(context)', '"支持视觉".takeIf { form?.vision == true }',
                         '(if (form?.preferNativeSearch == true && actions.nativeSearchSupported(model.id)) "原生搜索" else "搜索工具").takeIf { form?.searchTools == true }',
                         'if (selected && !actions.providerLayout) DaiyuIcon(DaiyuIcons.Check, "当前模型", tint = DaiyuPalette.selectionAccent)',
                         "horizontalArrangement = Arrangement.spacedBy(6.dp)",
                         "verticalArrangement = Arrangement.spacedBy(4.dp)"):
            self.assertIn(fragment, self.source)
        for fragment in ("style = MiuixTheme.textStyles.body2", "RoundedCornerShape(6.dp)",
                         ".padding(horizontal = 7.dp, vertical = 2.dp)"):
            self.assertIn(fragment, self.tags)
        self.assertNotIn(".clickable", self.tags)
        self.assertIn('if (selected) CurrentBadge()', self.source)
        self.assertIn('modelContextWindowLabel(context).removeSuffix(" 上下文")', self.source)
        labels = self.source.split("val labels = listOfNotNull(", 1)[1].split("labels.forEach", 1)[0]
        for removed in ('"推理"', '"当前"', '"视觉"', '"搜索"', 'form?.reasoning', 'selected'):
            self.assertNotIn(removed, labels)

    def test_context_badge_uses_the_formatter_without_changing_the_stored_window(self):
        self.assertIn('val context = form?.contextWindow?.toIntOrNull()', self.source)
        labels = self.source.split("val labels = listOfNotNull(", 1)[1].split("labels.forEach", 1)[0]
        self.assertIn("modelContextWindowLabel(context)", labels)
        self.assertNotIn("context / 1000", labels)
        helper = (SETTINGS / "ModelContextWindowLabel.kt").read_text()
        self.assertIn('tokens == null -> "上下文未知"', helper)
        self.assertIn("tokens >= 1_000_000", helper)

    def test_tag_tokens_match_connection_button_and_local_provider_accent(self):
        helper = (SETTINGS / "ProviderSettingsComponents.kt").read_text().split(
            "internal fun ProviderActionButton(", 1)[1]
        self.assertIn("color = MiuixTheme.colorScheme.primary", helper)
        self.assertIn("textColor = MiuixTheme.colorScheme.onPrimary", helper)
        theme = (SETTINGS / "ProviderSettingsTheme.kt").read_text()
        self.assertIn("val accent = resolveAppearanceActions(LocalAppearanceDark.current)", theme)
        self.assertIn("primary = accent.primary, onPrimary = accent.onPrimary", theme)


if __name__ == "__main__":
    unittest.main()
