package app.daiyu.android

import android.content.Context
import androidx.compose.ui.test.*
import app.daiyu.android.runningmode.AndroidRunningModeStore

class UpgradeGestureGuideTest : ComposeActivityTestCase() {
    override fun cleanupAfterLegacy() = finishExistingMainActivities()

    fun testSavedModeGetsGuideOnceWithoutReselection() {
        val context = instrumentation.targetContext
        val store = AndroidRunningModeStore.get(context)
        // The clean-install smoke preflight has already made an explicit choice.
        assertTrue(store.hasSelection.value)
        val original = store.mode.value
        finishExistingMainActivities()
        val prefs = context.getSharedPreferences(ChatOnboarding.PREFERENCES, Context.MODE_PRIVATE)
        // Simulate the old version: keep the actual mode file, remove only the tour receipt.
        assertTrue(prefs.edit().remove(ChatOnboarding.GUIDE_SHOWN).commit())
        try {
            startMain()
            awaitUniqueTag("first-guide")
            node("first-mode").assertDoesNotExist()
            ui.waitUntil(8_000) { !ChatOnboarding(context).needsGuide }
            node("guide-skip").performClick()
            awaitVisualIdle()
            node("first-guide").assertDoesNotExist()
            finishExistingMainActivities()
            startMain()
            node("first-mode").assertDoesNotExist()
            node("first-guide").assertDoesNotExist()
            ui.onNodeWithContentDescription("打开侧边栏").assertExists()
            assertTrue(store.hasSelection.value)
            assertEquals(original, store.mode.value)
        } finally {
            ChatOnboarding(context).guideShown()
        }
    }

    fun testLegacyDefaultAndInterruptedFreshSetup() {
        val context = instrumentation.targetContext
        val name = "test-legacy-chat-onboarding"
        val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        prefs.edit().clear().apply()
        try {
            assertFalse(ChatOnboarding.isUpgrade(0L, 100L))
            assertFalse(ChatOnboarding.isUpgrade(100L, 100L))
            val upgraded = ChatOnboarding(prefs) { ChatOnboarding.isUpgrade(100L, 200L) }
            assertFalse(upgraded.needsMode(false))
            assertTrue(upgraded.needsGuide)
            upgraded.guideShown()
            val next = ChatOnboarding(prefs) { false }
            assertFalse(next.needsMode(false))
            assertFalse(next.needsGuide)

            prefs.edit().clear().apply()
            assertTrue(ChatOnboarding(prefs) { false }.needsMode(false))
            assertTrue(upgraded.needsMode(false))
            assertFalse(upgraded.needsMode(true))
            assertTrue(upgraded.needsGuide)
        } finally {
            context.deleteSharedPreferences(name)
        }
    }
}
