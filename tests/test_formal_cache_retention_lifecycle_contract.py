"""Current cache-choice lifecycle coverage must not remount the removed JSON editor."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]


class CacheRetentionLifecycleTests(unittest.TestCase):
    def test_live_form_and_picker_replace_the_dead_body_dialog(self):
        fixture = (ROOT / "app/src/androidTest/kotlin/app/daiyu/android/RequestBodyFieldsActivityTest.kt").read_text()
        for removed in ("RequestBodyFieldsEditor", "RetainedRequestBodyFieldApply", 'node("model-body-field'):
            self.assertNotIn(removed, fixture)
        for required in ('ModelSettingsScreen(draft,', 'node("chat-model").performClick()',
                         'awaitNodeWindowFocus(field)', 'assertSame(dialogRoot, focusedWindowRoot())',
                         'assertEditableText("IME fixture")', 'assertDraft("Picker IME unsent draft")'):
            self.assertIn(required, fixture)
        self.assertEqual(fixture.count("    fun test"), 3)

    def test_stale_cache_choice_is_checked_paused_resumed_and_after_reopen(self):
        fixture = (ROOT / "app/src/androidTest/kotlin/app/daiyu/android/RequestBodyFieldsActivityTest.kt").read_text()
        method = fixture.split("fun testPausedCacheChoice", 1)[1]
        for required in ('realPauseResume(activity, atPause = { apply(); assertEquals(initial, draft) })',
                         'node("provider-cache-retention-menu").assertDoesNotExist()',
                         'node("provider-cache-retention:1h").assertIsSelected()',
                         'initial.copy(promptCacheRetention = DaiyuPromptCacheRetention.FIVE_MINUTES)',
                         'assertEquals(draft, saved); assertEquals(1, saveCount)',
                         'assertEquals(database, fixture.database.exportBackup())',
                         'assertEquals(0, fixture.opens.get())'):
            self.assertIn(required, method)
        self.assertEqual(method.count('mainThread { apply() }'), 2)

    def test_each_choice_menu_opening_has_independent_authority(self):
        source = (ROOT / "app/src/main/kotlin/app/daiyu/android/ui/screens/settings/ProviderSettingsComponents.kt").read_text()
        self.assertIn('menuVisit++; expanded = true', source)
        self.assertIn('val visit = menuVisit', source)
        self.assertIn('visit == menuVisit && expanded && currentEnabled', source)
        self.assertIn('lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)', source)


if __name__ == "__main__":
    unittest.main()
