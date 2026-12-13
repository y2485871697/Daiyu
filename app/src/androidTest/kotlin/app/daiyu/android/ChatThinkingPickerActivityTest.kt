package app.daiyu.android

import android.view.KeyEvent
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.PixelMap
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

    private fun openPicker(manualClock: Boolean = false) {
        val reasoning = node("chat-reasoning")
        awaitNodeTouchReady(reasoning)
        // Compose tests cancel infinite transitions that start with autoAdvance enabled.
        // Take control before the picker (and its sky) first enters composition.
        if (manualClock) ui.mainClock.autoAdvance = false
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

    private fun sliderPixels() = captureScreenNode(node("thinking-depth-slider"), advanceAnimationClock = false).toPixelMap()

    // Measure across several rows above the tick marks. A single moving star is not a thumb,
    // and the outer edge of the filled track now has a translucent halo rather than a flat RGB.
    private fun trackPositions(pixels: PixelMap): Pair<Int, Int> {
        val unit = pixels.height / 28f
        val rows = (0..4).map { ((7 + it) * unit).toInt() }
        val thumb = rows.map { y ->
            var run = 0
            var best = 0
            var center = 0
            for (x in 0 until pixels.width) {
                val color = pixels[x, y]
                run = if (color.red > .97f && color.green > .96f) run + 1 else 0
                if (run > best) { best = run; center = x - run / 2 }
            }
            assertTrue("Expected a continuous moon disk, got $best pixels", best > 7 * unit)
            center
        }.sorted()[2]
        val fill = rows.map { y ->
            val right = minOf(pixels.width - 1, thumb + (17 * unit).toInt())
            (right downTo thumb).first { x ->
                val color = pixels[x, y]
                color.green in 0.48f..0.845f && color.blue - color.green > .08f
            }
        }.sorted()[2]
        return thumb to fill
    }

    fun testIdleStarsMoveWithoutMovingThumbOrChangingTheSelection() {
        try {
            openPicker(manualClock = true)
            val slider = node("thinking-depth-slider")
            slider.performTouchInput { click(center) }
            ui.mainClock.advanceTimeBy(320)
            val first = sliderPixels()
            ui.mainClock.advanceTimeBy(960)
            val second = sliderPixels()
            assertEquals(first.width, second.width)
            assertEquals(first.height, second.height)
            val thumb = trackPositions(first).first
            // The moon’s white highlight is offset toward its upper left, not its geometric center.
            assertEquals(first.width / 2f, thumb.toFloat(), first.height * .12f)
            assertEquals(thumb, trackPositions(second).first)
            // Both sides of the moon should move, even with no pointer down.
            for (start in listOf(first.width / 10, first.width * 6 / 10)) {
                val changed = (first.height / 8 until first.height / 3).sumOf { y ->
                    (start until start + first.width * 3 / 10).count { x ->
                        kotlin.math.abs(first[x, y].green - second[x, y].green) > .02f
                    }
                }
                assertTrue("Missing idle starlight near x=$start", changed > 3)
            }
            node("chat-thinking-value").assertTextEquals(ReasoningEffort.MEDIUM.displayName)
            assertEquals(3f, slider.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current)
            assertEquals(ReasoningEffort.MEDIUM, fixture.controller.reasoningPreference.snapshot(null))
        } finally {
            ui.mainClock.autoAdvance = true
        }
    }

    fun testTapGlidesThumbAndFillWithoutDelayingTheSelection() {
        openPicker()
        val slider = node("thinking-depth-slider")
        fun positions() = trackPositions(sliderPixels())
        ui.mainClock.autoAdvance = false
        try {
            val (startThumb, startFill) = positions()
            slider.performTouchInput { click(centerRight) }
            ui.mainClock.advanceTimeBy(80)
            val (movingThumb, movingFill) = positions()
            node("chat-thinking-value").assertTextEquals(ReasoningEffort.MAX.displayName)
            assertEquals(ReasoningEffort.MAX, fixture.controller.reasoningPreference.snapshot(null))
            assertEquals(6f, slider.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current)

            ui.mainClock.advanceTimeBy(250)
            val (endThumb, endFill) = positions()
            assertTrue("Thumb must pass through an intermediate position", movingThumb in (startThumb + 1) until endThumb)
            assertTrue("Fill must pass through an intermediate position", movingFill in (startFill + 1) until endFill)
            assertEquals("Fill and thumb must move together", (endFill - endThumb).toFloat(), (movingFill - movingThumb).toFloat(), 2f)

            slider.performTouchInput { click(centerLeft) }
            ui.mainClock.advanceTimeBy(80)
            val (returningThumb, returningFill) = positions()
            assertTrue(returningThumb in (startThumb + 1) until endThumb)
            assertTrue(returningFill in (startFill + 1) until endFill)
            ui.mainClock.advanceTimeBy(250)
            val (finalThumb, finalFill) = positions()
            assertEquals(startThumb, finalThumb)
            assertEquals(startFill.toFloat(), finalFill.toFloat(), 2f)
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
