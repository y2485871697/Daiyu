package app.daiyu.android

import androidx.compose.ui.test.*

class RootExitConfirmationActivityTest : WiredActivityTestCase() {
    override val requiresWindowDraw = true

    private fun hasExitPrompt(): Boolean = MainActivity::class.java.getDeclaredField("rootExitToast")
        .apply { isAccessible = true }.get(activity) != null

    private fun pressBack() {
        mainThread { activity.onBackPressedDispatcher.onBackPressed() }
        ui.waitForIdle()
    }

    fun testRootFirstBackPromptsAndSecondBackFinishesWithoutSendingDraft() {
        setDraft("退出保护保留的草稿")
        dismissIme()
        pressBack()
        mainThread {
            assertFalse(activity.isFinishing)
            assertTrue(hasExitPrompt())
            activity.onBackPressedDispatcher.onBackPressed()
            assertTrue(activity.isFinishing)
        }
        assertEquals("退出保护保留的草稿", fixture.database.draft())
        assertEquals(0, fixture.opens.get())
    }

    fun testSettingsReturnDoesNotCountAsFirstExitPress() {
        openSettings()
        pressBack()
        ui.waitUntil(5_000) {
            ui.mainClock.advanceTimeByFrame()
            var returned = false
            instrumentation.runOnMainSync {
                returned = invokeHost(activity, "getRetainedPage") == "chat" &&
                    invokeHost(activity, "getSidebarVisible") == false &&
                    invokeHost(activity, "getChatReturnRefresh") == null
            }
            returned && ui.onAllNodesWithTag("chat-draft").fetchSemanticsNodes().size == 1 &&
                node("chat-draft").isDisplayed() &&
                ui.onAllNodesWithTag("page-back-target").fetchSemanticsNodes().isEmpty() &&
                ui.onAllNodesWithTag("page-back-departure").fetchSemanticsNodes().isEmpty()
        }
        awaitVisualIdle()
        node("chat-draft").assertIsDisplayed()
        mainThread { assertFalse(activity.isFinishing); assertFalse(hasExitPrompt()) }
        pressBack()
        mainThread { assertFalse(activity.isFinishing); assertTrue(hasExitPrompt()) }
        assertEquals(0, fixture.opens.get())
    }

    fun testSidebarClosesBeforeRootExitConfirmation() {
        dismissIme()
        ui.onNodeWithContentDescription("打开侧边栏").performClick()
        mainThread { assertEquals(true, invokeHost(activity, "getSidebarVisible")) }
        pressBack()
        ui.waitUntil(5_000) {
            var closed = false
            instrumentation.runOnMainSync { closed = invokeHost(activity, "getSidebarVisible") == false }
            closed
        }
        dismissIme()
        mainThread { assertFalse(activity.isFinishing); assertFalse(hasExitPrompt()) }
        pressBack()
        mainThread { assertFalse(activity.isFinishing); assertTrue(hasExitPrompt()) }
        assertEquals(0, fixture.opens.get())
    }

    fun testKeyboardBackOnlyHidesImeBeforeExitConfirmation() {
        setDraft("键盘返回不退出")
        node("chat-draft").performClick()
        awaitImeFrame(node("chat-draft"), visible = true)
        pressBack()
        awaitImeFrame(node("chat-draft"), visible = false)
        mainThread { assertFalse(activity.isFinishing); assertFalse(hasExitPrompt()) }
        pressBack()
        mainThread { assertFalse(activity.isFinishing); assertTrue(hasExitPrompt()) }
        assertDraft("键盘返回不退出")
        assertEquals(0, fixture.opens.get())
    }
}
