package app.daiyu.android

import android.view.KeyEvent
import androidx.compose.ui.test.*
import androidx.test.platform.app.InstrumentationRegistry
import app.daiyu.android.runningmode.AndroidRunningModeStore
import app.daiyu.android.runningmode.RunningMode
import app.daiyu.android.runningmode.RunningModePersistence
import app.daiyu.android.runningmode.RunningModeStore

/** On clean installations exercise the actual chat window before other tests need it. */
class FirstChatModeTest : ComposeActivityTestCase() {
    override fun cleanupAfterLegacy() = finishExistingMainActivities()

    fun testExplicitChoiceOnChatAndPersistence() {
        val store = AndroidRunningModeStore.get(instrumentation.targetContext)
        if (InstrumentationRegistry.getArguments().getString("freshMode") == "true") {
            assertFalse("Expected a clean install", store.hasSelection.value)
        }
        startMain()
        if (!store.hasSelection.value) {
            awaitUniqueTag("first-mode")
            node("first-mode:confirm").assertIsNotEnabled()
            node("first-mode:normal").assertIsNotSelected()
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            awaitVisualIdle()
            node("first-mode").assertExists()
            node("first-mode:root").performClick().assertIsSelected()
            assertFalse(store.hasSelection.value)
            finishExistingMainActivities()
            startMain()
            awaitUniqueTag("first-mode")
            node("first-mode:confirm").assertIsNotEnabled()
            node("first-mode:normal").performClick().assertIsSelected()
            assertFalse(store.hasSelection.value)
            node("first-mode:confirm").assertIsEnabled().performClick()
            ui.waitUntil(8_000) { store.hasSelection.value }
            awaitVisualIdle()
            node("first-mode").assertDoesNotExist()
            assertEquals(RunningMode.NORMAL, store.mode.value)
            awaitUniqueTag("first-guide")
            node("guide-title").assertTextEquals("长按思考按钮，切换速度")
            node("guide-skip").performClick()
            awaitVisualIdle()
            node("first-guide").assertDoesNotExist()
            finishExistingMainActivities()
            startMain()
        }
        node("first-mode").assertDoesNotExist()
        node("first-guide").assertDoesNotExist()
        ui.onNodeWithContentDescription("打开侧边栏").assertExists()
    }

    fun testOnlySuccessfulExplicitWritesCompleteSelection() {
        var disk: String? = "INVALID"
        var writable = false
        val persistence = object : RunningModePersistence {
            override fun read() = disk
            override fun write(value: String) { check(writable); disk = value }
        }
        val store = RunningModeStore(persistence)
        assertFalse(store.hasSelection.value)
        assertFalse(store.save(RunningMode.NORMAL))
        assertFalse(store.hasSelection.value)
        writable = true
        store.invalidate(RunningMode.NORMAL)
        assertFalse(RunningModeStore(persistence).hasSelection.value)
        for (mode in RunningMode.entries) {
            assertTrue(store.save(mode))
            val restored = RunningModeStore(persistence)
            assertTrue(restored.hasSelection.value)
            assertEquals(mode, restored.mode.value)
        }
    }
}
