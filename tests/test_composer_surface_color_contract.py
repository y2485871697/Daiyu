"""检查输入区表面颜色的源码配置。"""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
CHAT = ROOT / 'app/src/main/kotlin/app/daiyu/android/ui/screens/chat/conversation'
ANDROID_TEST = ROOT / 'app/src/androidTest/kotlin/app/daiyu/android'


class ComposerSurfaceColorContractTest(unittest.TestCase):
    def test_light_card_adds_only_a_trace_of_color_to_the_original_white_glass(self):
        surface = (CHAT / 'ChatComposerSurface.kt').read_text()
        self.assertIn('(if (dark) Color(0xFF1F1C29) else Color(0xFFF1EFF5)).copy(alpha = if (dark) .36f else .32f)', surface)
        self.assertIn('val fill = if (backdrop == null) tint.compositeOver(background) else tint', surface)
        self.assertIn('.then(blur).background(fill)', surface)
        self.assertIn('background.luminance() < 0.3f', surface)
        self.assertIn('RoundedCornerShape(22.dp)', surface)
        self.assertIn('blurRadius = 24f', surface)
        self.assertIn('saturation = 1.35f', surface)
        self.assertIn('if (backdrop == null) Modifier else Modifier.textureBlur', surface)
        old = [round(channel * .32 + 255 * .68) for channel in (250, 247, 255)]
        new = [round(channel * .32 + 255 * .68) for channel in (241, 239, 245)]
        self.assertEqual([251, 250, 252], new)
        self.assertTrue(all(0 < before - after <= 3 for before, after in zip(old, new)))
        self.assertTrue(all(255 - channel <= 5 for channel in new))
        self.assertLessEqual(max(new) - min(new), 2)

    def test_title_and_composer_use_one_glass_surface(self):
        composer = (CHAT / 'ChatComposerSurface.kt').read_text()
        title = (CHAT / 'ChatTopBar.kt').read_text().split('internal fun ChatTitleSurface', 1)[1].split('\n@Composable', 1)[0]
        self.assertIn('ChatGlassSurface(backdrop, modifier)', composer)
        self.assertIn('ChatGlassSurface(', title)
        self.assertNotIn('TopBarBackdrop(', title)
        self.assertNotIn('.border(', title)

    def test_idle_empty_is_neutral_and_all_active_actions_share_append_colors(self):
        appearance = (CHAT / 'ChatAppearance.kt').read_text()
        self.assertIn('sendContainer = if (filled) Color(0xFF33313A) else Color(0xFFE8E7EE)', appearance)
        self.assertIn('sendContent = if (filled) Color(0xFFDDD9E4) else buttons.accent', appearance)
        self.assertIn('appendContainer = buttons.primary', appearance)
        self.assertIn('appendContent = buttons.onPrimary', appearance)
        composer = (CHAT / 'ChatComposer.kt').read_text()
        self.assertIn('if (submitting || textAction || state.phase != ComposerPhase.IDLE) appearance.appendContainer else appearance.sendContainer', composer)
        self.assertIn('if (submitting || textAction || state.phase != ComposerPhase.IDLE) appearance.appendContent else appearance.sendContent', composer)
        self.assertIn('onLongClick = if (pendingSendControl || mediaSubmitting || regenerating) null else if (preparingSend) actions.onCancelSend else if (textAction) ({}) else if (state.phase != ComposerPhase.IDLE)', composer)
        self.assertIn('iconSize = if (submitting || !textAction && state.phase != ComposerPhase.IDLE) 14.dp else 16.dp', composer)


    def test_disabled_empty_send_uses_neutral_background_in_both_themes(self):
        composer = (CHAT / 'ChatComposer.kt').read_text()
        self.assertIn('else if (emptyIdleSend) appearance.sendContainer', composer)
        self.assertIn('!hasText && !submitting && state.phase == ComposerPhase.IDLE', composer)
        self.assertIn('.copy(alpha = if (primaryVisualEnabled) 1f else .4f)', composer)
        self.assertIn('val primaryClickable = pageActive && (primaryEnabled || compressionBlocked || cleanupBlocked)', composer)
        self.assertIn('enabled = primaryClickable, containerSize = 28.dp', composer)
        self.assertIn('containerColor = if (needsParameters || compressionBlocked || cleanupBlocked) MiuixTheme.colorScheme.onSurface.copy(alpha = .12f)', composer)
        self.assertIn('tint = if (needsParameters || compressionBlocked || cleanupBlocked) MiuixTheme.colorScheme.onSurface', composer)
        self.assertIn('state.textActionEnabled()', composer)
        icon = (CHAT / 'ChatTopBar.kt').read_text()
        self.assertIn('enabled = enabled, role = Role.Button', icon)
        self.assertIn('visualEnabled: Boolean = enabled', icon)
        self.assertIn('tint = if (visualEnabled) tint else tint.copy(alpha = 0.38f)', icon)

    def test_android_regressions_cover_pixels_and_disabled_clicks(self):
        glass = (ANDROID_TEST / 'ChatGlassBackdropActivityTest.kt').read_text()
        chrome = (ANDROID_TEST / 'ChatChromeActivityTest.kt').read_text()
        interaction = (ANDROID_TEST / 'ChatThemeInteractionActivityTest.kt').read_text()
        self.assertIn('fun testComposerKeepsItsSolidTintWhenBlurIsOffInBothThemes()', glass)
        self.assertIn('fun testComposerBlursTheMessagesBehindItInBothThemes()', glass)
        self.assertIn('fun testTitleUsesTheComposerGlassInBothThemes()', glass)
        self.assertIn('fun testEmptySendKeepsItsCircularBackgroundWithoutBecomingClickable()', chrome)
        self.assertIn('send.assertIsNotEnabled()', chrome)
        self.assertIn('if (canSend) listOf(draft) else emptyList<String>()', chrome)
        self.assertIn('Color(0xFFE8E7EE), colors.sendContainer', interaction)
        self.assertIn('assertEquals(buttons.primary, colors.appendContainer)', interaction)
        for source in (glass, chrome):
            self.assertIn('compositeOver', source)
            self.assertIn('captureToImage()', source)


if __name__ == '__main__':
    unittest.main()
