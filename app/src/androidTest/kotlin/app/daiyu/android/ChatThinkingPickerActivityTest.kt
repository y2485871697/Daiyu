package app.daiyu.android

import android.view.KeyEvent
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import app.daiyu.android.delegation.ReasoningEffort
import app.daiyu.android.model.catalog.CatalogLocalEditResult
import app.daiyu.android.model.catalog.selectionFor
import app.daiyu.android.storage.ModelSettings

class ChatThinkingPickerActivityTest : WiredActivityTestCase(object : MotionDurationScale {
    override val scaleFactor = 1f
}) {
    override val requiresWindowDraw = true

    override fun createFixture(): RunControlFixture {
        val model = "gpt-6.1-sol"
        return RunControlFixture(instrumentation.targetContext,
            initialSettings = ModelSettings("https://example.invalid", model, "synthetic-key", false)).also {
            val selection = checkNotNull(it.settings.modelCatalogSnapshot().selectionFor(model))
            val record = selection.record
            val edited = record.copy(settings = record.settings.copy(reasoningOverride = false))
            assertEquals(CatalogLocalEditResult.APPLIED, it.settings.modelCatalog.replaceSelection(selection, edited) { false })
        }
    }

    private fun openPicker() {
        val reasoning = node("chat-reasoning")
        awaitNodeTouchReady(reasoning)
        reasoning.performClick()
        awaitUniqueTag("chat-thinking-title")
        awaitDialogEnter(node("chat-thinking-title"))
        awaitNodeWindowFocus(node("chat-thinking-title"))
        ui.onNodeWithText("调整思考深度").assertIsDisplayed()
        ui.onNodeWithText("默认", useUnmergedTree = true).assertDoesNotExist()
        for (text in listOf("下一次主请求生效", "Responses", "max_tokens", "隐藏内部推理")) {
            ui.onNodeWithText(text, substring = true, useUnmergedTree = true).assertDoesNotExist()
        }
    }

    private fun closePicker() {
        awaitNodeWindowFocus(node("chat-thinking-title"))
        dismissIme()
        awaitDialogImeFrame(node("chat-thinking-title"), visible = false)
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        ui.waitUntil(5_000) {
            ui.mainClock.advanceTimeByFrame()
            ui.onAllNodesWithTag("chat-thinking-title", useUnmergedTree = true)
                .fetchSemanticsNodes(atLeastOneRootRequired = false).isEmpty()
        }
        awaitNodeWindowFocus(node("chat-reasoning"))
        node("chat-thinking-title").assertDoesNotExist()
        ui.onNodeWithText("调整思考深度").assertDoesNotExist()
    }

    fun testLegacyDefaultOpensWithOffSelectedAndCancelDoesNotWrite() {
        setDraft("keep thinking draft")
        // Text replacement focuses the composer and can start a native IME relayout.
        // This test exercises legacy preference cancellation, not clicking during that transition.
        dismissIme()
        awaitImeFrame(node("chat-draft"), visible = false)
        assertDraft("keep thinking draft")
        val preferences = fixture.application.getSharedPreferences("conversation-ui", 0)
        assertTrue(preferences.edit().putString("reasoning:draft", "default").commit())
        val before = preferences.all.toMap()
        openPicker()
        node("chat-thinking-value").assertTextEquals("关闭")
        val range = node("thinking-depth-slider").fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo]
        assertEquals(0f, range.current)
        assertEquals(0f..6f, range.range)
        node("thinking-depth-slider").assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription))
        closePicker()
        assertEquals(before, fixture.application.getSharedPreferences("conversation-ui", 0).all.toMap())
        assertEquals(ReasoningEffort.OFF, fixture.controller.reasoningPreference.snapshot(null))
        assertDraft("keep thinking draft")
        assertEquals(0, fixture.opens.get())
    }

    fun testTouchSelectionPersistsBeforeReleaseAndKeepsPickerOpen() {
        openPicker()
        val slider = node("thinking-depth-slider")
        slider.performTouchInput { down(center) }
        try {
            node("chat-thinking-value").assertTextEquals("中")
            assertEquals(ReasoningEffort.MEDIUM, fixture.controller.reasoningPreference.snapshot(null))
        } finally {
            slider.performTouchInput { up() }
        }
        ui.onNodeWithText("调整思考深度").assertIsDisplayed()
        closePicker()
        assertEquals(0, fixture.opens.get())
    }

    fun testTapGlidesThumbAndFillWithoutDelayingTheSelection() {
        openPicker()
        val slider = node("thinking-depth-slider")
        fun trackPositions(): Pair<Int, Int> {
            val pixels = slider.captureToImage().toPixelMap()
            // Sample above the stop dots, where the thumb and the rounded fill edge are both visible.
            val y = pixels.height / 3
            val thumb = (0 until pixels.width).last { x ->
                val color = pixels[x, y]
                color.red > .97f && color.green > .96f
            }
            val fill = (0 until pixels.width).last { x ->
                val color = pixels[x, y]
                color == Color(0xffa38db9) || color == Color(0xffb2a0c9)
            }
            return thumb to fill
        }
        val (startThumb, startFill) = trackPositions()
        ui.mainClock.autoAdvance = false
        try {
            slider.performTouchInput { click(centerRight) }
            ui.mainClock.advanceTimeBy(80)
            val (movingThumb, movingFill) = trackPositions()
            node("chat-thinking-value").assertTextEquals(ReasoningEffort.MAX.displayName)
            assertEquals(ReasoningEffort.MAX, fixture.controller.reasoningPreference.snapshot(null))
            assertEquals(6f, slider.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current)

            ui.mainClock.advanceTimeBy(250)
            val (endThumb, endFill) = trackPositions()
            assertTrue("Thumb must pass through an intermediate position", movingThumb in (startThumb + 1) until endThumb)
            assertTrue("Fill must pass through an intermediate position", movingFill in (startFill + 1) until endFill)
            assertEquals("Fill and thumb must move together", (endFill - endThumb).toFloat(), (movingFill - movingThumb).toFloat(), 2f)

            slider.performTouchInput { click(centerLeft) }
            ui.mainClock.advanceTimeBy(80)
            val (returningThumb, returningFill) = trackPositions()
            assertTrue(returningThumb in (startThumb + 1) until endThumb)
            assertTrue(returningFill in (startFill + 1) until endFill)
            ui.mainClock.advanceTimeBy(250)
            assertEquals(startThumb to startFill, trackPositions())
        } finally {
            ui.mainClock.autoAdvance = true
        }
    }

    fun testSevenExplicitStopsPersistWithoutClosingOrSending() {
        setDraft("seven stops draft")
        dismissIme()
        awaitImeFrame(node("chat-draft"), visible = false)
        openPicker()
        val choices = listOf(ReasoningEffort.OFF, ReasoningEffort.MINIMAL, ReasoningEffort.LOW,
            ReasoningEffort.MEDIUM, ReasoningEffort.HIGH, ReasoningEffort.XHIGH, ReasoningEffort.MAX)
        choices.forEachIndexed { index, effort ->
            node("thinking-depth-slider").performSemanticsAction(SemanticsActions.SetProgress) {
                assertEquals(index != 0, it(index.toFloat()))
            }
            node("chat-thinking-value").assertTextEquals(effort.displayName)
            val range = node("thinking-depth-slider").fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo]
            assertEquals(0f..6f, range.range)
            assertEquals(5, range.steps)
            assertEquals(effort, fixture.controller.reasoningPreference.snapshot(null))
        }
        closePicker()
        openPicker()
        node("chat-thinking-value").assertTextEquals("极高")
        closePicker()
        assertDraft("seven stops draft")
        assertEquals(0, fixture.opens.get())
    }
    fun testMissingPreferenceIsOffAndNewChatInheritsCurrentWithoutChangingOtherConversations() {
        val preferences = fixture.application.getSharedPreferences("conversation-ui", 0)
        preferences.edit().remove("reasoning:draft").commit()
        val before = preferences.all.toMap()
        openPicker()
        node("chat-thinking-value").assertTextEquals("关闭")
        closePicker()
        assertEquals(before, preferences.all.toMap())
        val source = fixture.database.create("default")
        fixture.controller.reasoningPreference.set(source.id.value, ReasoningEffort.HIGH)
        mainThread { activity.select(source) }
        awaitControl("source selected") { !fixture.controller.dataBusy }
        mainThread { activity.select(null) }
        awaitControl("new draft selected") { !fixture.controller.dataBusy }
        openPicker()
        node("chat-thinking-value").assertTextEquals("高")
        closePicker()
        fixture.controller.reasoningPreference.set(null, ReasoningEffort.LOW)
        mainThread { activity.select(source) }
        awaitControl("source restored") { !fixture.controller.dataBusy }
        openPicker()
        node("chat-thinking-value").assertTextEquals("高")
        closePicker()
        assertEquals(0, fixture.opens.get())
    }

    fun testRunningSliderKeepsConfirmedLabelThumbAndPreferenceThenUnlocks() {
        val conversation = fixture.database.create("default")
        fixture.controller.reasoningPreference.set(conversation.id.value, ReasoningEffort.LOW)
        mainThread { activity.select(conversation) }
        val session = fixture.session(held = true, holdSeconds = 30)
        checkNotNull(fixture.controller.send(conversation, "held reasoning"))
        assertTrue(session.entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
        openPicker()
        val before = fixture.application.getSharedPreferences("conversation-ui", 0).all.toMap()
        node("thinking-depth-slider").performTouchInput { click(centerRight) }
        node("thinking-depth-slider").performSemanticsAction(SemanticsActions.SetProgress) { it(4f) }
        node("chat-thinking-value").assertTextEquals("低")
        assertEquals(2f, node("thinking-depth-slider").fetchSemanticsNode()
            .config[SemanticsProperties.ProgressBarRangeInfo].current)
        assertEquals(before, fixture.application.getSharedPreferences("conversation-ui", 0).all.toMap())
        assertEquals(ReasoningEffort.LOW, fixture.controller.reasoningPreference.snapshot(conversation.id.value))
        assertEquals(1L, session.cancelled.count)
        session.release.countDown()
        awaitControl("task fully ended") { !fixture.controller.taskConfigurationBusy() }
        node("thinking-depth-slider").performSemanticsAction(SemanticsActions.SetProgress) { it(4f) }
        node("chat-thinking-value").assertTextEquals("高")
        assertEquals(ReasoningEffort.HIGH, fixture.controller.reasoningPreference.snapshot(conversation.id.value))
        closePicker()
    }

}
