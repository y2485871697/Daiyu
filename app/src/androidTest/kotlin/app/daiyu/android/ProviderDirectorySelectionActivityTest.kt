package app.daiyu.android

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.ui.app.AgentAppTheme
import app.daiyu.android.ui.screens.settings.ProviderDirectoryPage
import app.daiyu.android.ui.screens.settings.ProviderSettingsTheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import app.daiyu.android.storage.ProviderRegistry
import app.daiyu.android.storage.ProviderRegistrySnapshot

class ProviderDirectorySelectionActivityTest : WiredActivityTestCase() {
    private fun addRows(): ProviderRegistrySnapshot {
        val repo = fixture.controller.providers
        val first = repo.register(repo.snapshot().revision, "Selection First")
        return repo.register(first.revision, "Selection Second")
    }
    private fun row(slot: String) = reveal("provider-open-$slot", "模型提供商")
    private fun select(slot: String) { row(slot).performTouchInput { longClick() } }

    fun testChevronOpensDetailsToTheLeftOfTheIndependentSwitch() {
        val before = fixture.controller.providers.snapshot()
        openProviderManagement()
        val item = row(ProviderRegistry.PRIMARY).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val arrow = ui.onNodeWithTag("provider-chevron-primary", useUnmergedTree = true)
            .assertIsDisplayed().assertWidthIsEqualTo(16.dp)
        val chevron = arrow.fetchSemanticsNode().boundsInRoot
        val toggle = node("provider-toggle-primary").assertIsDisplayed().assertIsOn()
            .assertWidthIsEqualTo(48.dp).assertHeightIsEqualTo(48.dp).fetchSemanticsNode().boundsInRoot
        val density = toggle.width / 48f
        assertEquals(toggle.center.y, chevron.center.y, 1f)
        assertEquals(12f * density, item.right - toggle.right, 1f)
        assertEquals(2f * density, toggle.left - chevron.right, 1f)
        arrow.performTouchInput { click() }
        awaitModelEditor()
        assertEquals(before, fixture.controller.providers.snapshot())
    }

    fun testTappingRightSwitchOnlyEnablesThatProvider() {
        val before = addRows()
        val slot = before.providers[1].slotId
        val repo = fixture.controller.providers
        openProviderManagement()
        row(slot).assertIsDisplayed()
        node("provider-toggle-$slot").assertIsOff().performTouchInput { click() }
        awaitControl("enable from directory switch") { repo.snapshot().providers.single { it.slotId == slot }.enabled }
        ui.waitUntil(5_000) {
            ui.onAllNodes(hasTestTag("provider-toggle-$slot") and isOn()).fetchSemanticsNodes().size == 1
        }
        row(slot).assertIsDisplayed()
        node("provider-manage").assertIsDisplayed()
        assertEquals(before.providers.map { if (it.slotId == slot) it.copy(enabled = true) else it }, repo.snapshot().providers)
        assertEquals(before.activeSlotId, repo.snapshot().activeSlotId)
        assertEquals(before.revision + 1, repo.snapshot().revision)
    }

    fun testManageAndLongPressCollapseCardAndRestoreSearchAndFilter() {
        val before = addRows()
        openProviderManagement()
        node("provider-search").performTextReplacement("Selection")
        dismissIme()
        val disabled = "已停用 ${before.providers.count { !it.enabled }}"
        ui.onNodeWithText(disabled).performClick()
        awaitVisualIdle()
        val first = "provider-open-${before.providers[1].slotId}"
        val positions = listOf("provider-current-card", "provider-search", "provider-filters", first)
            .associateWith { node(it).assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top }
        fun assertUnmoved() {
            awaitVisualIdle()
            positions.forEach { (tag, top) ->
                assertEquals(tag, top, node(tag).assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top, 1f)
            }
            node("provider-search").assertEditableText("Selection")
            ui.onNodeWithText(disabled).assertIsSelected()
        }
        fun assertManaging() {
            awaitVisualIdle()
            node("provider-current-card").assertDoesNotExist()
            node("provider-search").assertEditableText("Selection")
            ui.onNodeWithText(disabled).assertIsSelected()
            node("provider-manage").assertDoesNotExist()
            node("provider-enable-selected").assertIsDisplayed()
            node("provider-disable-selected").assertIsNotEnabled()
        }
        node("provider-manage").performClick()
        assertManaging()
        node("provider-enable-selected").assertIsNotEnabled()
        node(first).assertIsOff()
        node("provider-cancel-selection").assertTextEquals("取消").performClick()
        assertUnmoved()
        node(first).performTouchInput { longClick() }
        assertManaging()
        node("provider-enable-selected").assertIsEnabled()
        node(first).assertIsOn()
        node("provider-count-title").assertTextEquals("已选择 1 项")
        node("provider-cancel-selection").performClick()
        assertUnmoved()
        assertEquals(before, fixture.controller.providers.snapshot())
    }

    fun testAllEmptyTabsCenterMessageBetweenFiltersAndSafeBottom() {
        var inset = 0
        val registry = ProviderRegistrySnapshot(1L, emptyList(), null)
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                ProviderSettingsTheme {
                    inset = WindowInsets.navigationBars.getBottom(LocalDensity.current)
                    ProviderDirectoryPage(registry, emptyMap(), "", {}, true, null, {}, {}, {}, {}, {})
                }
            }
        } }
        awaitUniqueTag("provider-empty-message")
        for (tab in listOf("全部 0", "已启用 0", "已停用 0")) {
            ui.onNodeWithText(tab).performClick()
            awaitVisualIdle()
            ui.onNodeWithText(tab).assertIsSelected()
            val page = node("page:模型提供商").fetchSemanticsNode().boundsInRoot
            val filters = node("provider-filters").fetchSemanticsNode().boundsInRoot
            val message = node("provider-empty-message").assertTextEquals("还没有提供商")
                .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertEquals(tab, filters.center.x, message.center.x, 1f)
            assertEquals(tab, (filters.bottom + page.bottom - inset) / 2f, message.center.y, 2f)
            ui.onNodeWithText("查看全部").assertDoesNotExist()
            node("provider-library-add").assertIsEnabled()
        }
    }

    fun testLongPressSelectsInlineAndCancelBackAndPauseNeverWrite() {
        val before = addRows()
        val settings = fixture.settings.load()
        openProviderManagement()
        select(ProviderRegistry.PRIMARY)
        node("provider-open-primary").assertIsOn()
        ui.onNodeWithTag("provider-chevron-primary", useUnmergedTree = true).assertDoesNotExist()
        node("provider-toggle-primary").assertDoesNotExist()
        node("provider-selection-actions").assertIsDisplayed()
        val page = node("page:模型提供商").fetchSemanticsNode().boundsInRoot
        val actions = node("provider-selection-actions").fetchSemanticsNode().boundsInRoot
        assertTrue("selection retains a visible list", page.height > actions.height)
        assertTrue("toolbar reserves its own space", page.bottom <= actions.top + 1f)
        val delete = node("provider-delete-selected").fetchSemanticsNode().boundsInRoot
        val pause = node("provider-disable-selected").assertIsEnabled().fetchSemanticsNode().boundsInRoot
        val enable = node("provider-enable-selected").assertIsNotEnabled().fetchSemanticsNode().boundsInRoot
        assertTrue(enable.right <= pause.left && pause.right <= delete.left)
        assertEquals(delete.width, pause.width, 1f)
        assertEquals(delete.width, enable.width, 1f)
        ui.onNodeWithText("配置与模型").assertDoesNotExist()
        node("dialog-confirm").assertDoesNotExist()
        row(before.providers[1].slotId).performClick()
        node("provider-open-${before.providers[1].slotId}").assertIsOn()
        node("page:模型提供商").assertExists()
        node("provider-cancel-selection").performClick()
        node("provider-selection-actions").assertDoesNotExist()
        select(ProviderRegistry.PRIMARY)
        mainThread { activity.onBackPressedDispatcher.onBackPressed() }
        node("provider-selection-actions").assertDoesNotExist()
        node("page:模型提供商").assertExists()
        select(ProviderRegistry.PRIMARY)
        realPauseResume(activity)
        node("provider-selection-actions").assertIsDisplayed()
        row(ProviderRegistry.PRIMARY).assertIsOn()
        ui.waitUntil(5_000) {
            ui.mainClock.advanceTimeByFrame()
            ui.onAllNodes(hasTestTag("provider-cancel-selection") and isEnabled()).fetchSemanticsNodes().size == 1
        }
        node("provider-cancel-selection").performClick()
        assertEquals(before, fixture.controller.providers.snapshot())
        assertEquals(settings, fixture.settings.load())
        assertEquals(0, fixture.opens.get())
        row(ProviderRegistry.PRIMARY).performClick()
        awaitUniqueTag("page:主模型服务商")
    }

    fun testFloatingSelectionCanScrollLastProviderAboveButtons() {
        val repo = fixture.controller.providers
        var before = repo.snapshot()
        repeat(20) { before = repo.register(before.revision, "Floating provider $it") }
        val last = before.providers.last()
        openProviderManagement(); select(ProviderRegistry.PRIMARY)
        node("page:模型提供商").performScrollToKey(last.slotId)
        awaitVisualIdle()
        val card = node("provider-open-${last.slotId}").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val actions = node("provider-selection-actions").fetchSemanticsNode().boundsInRoot
        assertTrue("last provider clears the floating buttons", card.bottom <= actions.top + 1f)
        node("provider-open-${last.slotId}").performTouchInput { click() }
        node("provider-open-${last.slotId}").assertIsOn()
        node("provider-cancel-selection").performClick()
        assertEquals(before, repo.snapshot())
    }

    fun testSelectedProviderAndConfirmationShareOriginalRedWithoutDeletingOnCancel() {
        val before = addRows()
        openProviderManagement()
        select(ProviderRegistry.PRIMARY)
        fun assertOriginalRed(tag: String, expected: Color = Color(0xFF92454F)) {
            val pixels = captureScreenNode(node(tag).assertIsEnabled()).toPixelMap()
            var red = 0
            var white = 0
            for (y in 0 until pixels.height) for (x in 0 until pixels.width) {
                val pixel = pixels[x, y]
                if (kotlin.math.abs(pixel.red - expected.red) < .025f && kotlin.math.abs(pixel.green - expected.green) < .025f &&
                    kotlin.math.abs(pixel.blue - expected.blue) < .025f) red++
                if (pixel.red > .97f && pixel.green > .97f && pixel.blue > .97f) white++
            }
            if (tag == "provider-delete-selected") {
                assertTrue("red icon and label on white", red > 8 && white > pixels.width * pixels.height * .5f)
            } else {
                assertTrue("opaque original-red fill: $tag", red > pixels.width * pixels.height * .35f)
                assertTrue("white label: $tag", white > 8)
            }
        }
        assertOriginalRed("provider-delete-selected")
        node("provider-delete-selected").performClick()
        awaitUniqueTag("dialog-confirm")
        assertOriginalRed("dialog-confirm", Color(0xFFBB5358))
        node("dialog-cancel").performClick()
        assertEquals(before, fixture.controller.providers.snapshot())
        assertEquals(0, fixture.opens.get())
    }

    private fun measuredTextLayout(result: TextLayoutResult, size: IntSize = result.size): TextLayoutResult {
        val input = result.layoutInput
        return TextMeasurer(input.fontFamilyResolver, input.density, input.layoutDirection, cacheSize = 0).measure(
            text = input.text, style = input.style, overflow = input.overflow, softWrap = input.softWrap,
            maxLines = input.maxLines, placeholders = input.placeholders,
            constraints = Constraints.fixed(size.width, size.height))
    }

    private fun assertCountAndSelectAllTypography() {
        val title = node("provider-count-title").assertIsDisplayed()
        val selectAll = node("provider-select-all").assertIsDisplayed()
        val titleLayouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        val actionLayouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        title.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { it(titleLayouts) }
        selectAll.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { it(actionLayouts) }
        val titleLayout = titleLayouts.single()
        val actionLayout = actionLayouts.single()
        assertTrue(titleLayout.layoutInput.style.fontSize.value > actionLayout.layoutInput.style.fontSize.value)
        fun assertFits(target: SemanticsNodeInteraction, raw: TextLayoutResult) {
            val node = target.fetchSemanticsNode()
            assertEquals(node.config[SemanticsProperties.Text].single(), raw.layoutInput.text)
            assertTrue(node.size.width >= raw.size.width && node.size.height >= raw.size.height)
            val measured = measuredTextLayout(raw)
            assertFalse("${raw.layoutInput.text.text}: box=${raw.size} paragraph=${raw.multiParagraph.width}x${raw.multiParagraph.height}",
                measured.hasVisualOverflow)
            assertTrue(measuredTextLayout(raw, IntSize(1, raw.size.height)).hasVisualOverflow)
        }
        assertFits(title, titleLayout)
        assertFits(selectAll, actionLayout)
        val center = title.fetchSemanticsNode().boundsInRoot
        val right = selectAll.fetchSemanticsNode().boundsInRoot
        val left = node("provider-cancel-selection").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(left.right <= center.left && center.right <= right.left)
        assertEquals(center.center.y, right.center.y, 1f)
        assertEquals(center.center.y, left.center.y, 1f)
    }

    fun testSelectionHeaderFitsAndStaysCenteredInBothStates() {
        val before = addRows()
        openProviderManagement()
        select(ProviderRegistry.PRIMARY)
        node("provider-select-all").assertTextEquals("全选")
        assertCountAndSelectAllTypography()
        node("provider-select-all").performClick()
        node("provider-select-all").assertTextEquals("全不选")
        assertCountAndSelectAllTypography()
        node("provider-select-all").performClick()
        node("provider-delete-selected").assertIsNotEnabled()
        assertEquals(before, fixture.controller.providers.snapshot())
        node("provider-cancel-selection").performClick()
        assertEquals(0, fixture.opens.get())
    }

    fun testFilteredSelectAllAndEmptySelectionDoNotSelectHiddenProviders() {
        val before = addRows()
        openProviderManagement()
        select(ProviderRegistry.PRIMARY)
        reveal("provider-search", "模型提供商").performTextReplacement("Selection First")
        dismissIme()
        node("provider-select-all").assertIsDisplayed().performClick()
        row(before.providers[1].slotId).assertIsOn()
        reveal("provider-search", "模型提供商").performTextReplacement("")
        row(ProviderRegistry.PRIMARY).assertIsOn()
        row(before.providers[2].slotId).assertIsOff()
        row(ProviderRegistry.PRIMARY).performClick()
        row(before.providers[1].slotId).performClick()
        node("provider-selection-actions").assertIsDisplayed()
        node("provider-delete-selected").assertIsNotEnabled()
        node("provider-cancel-selection").performClick()
        assertEquals(before, fixture.controller.providers.snapshot())
        assertEquals(0, fixture.opens.get())
    }

    fun testFilteredInvertPreservesHiddenSelectedProviderAndCanSelectNone() {
        val before = addRows()
        openProviderManagement(); select(ProviderRegistry.PRIMARY)
        reveal("provider-search", "模型提供商").performTextReplacement("Selection First")
        dismissIme()
        node("provider-invert-selection").assertIsDisplayed().performClick()
        row(before.providers[1].slotId).assertIsOn()
        node("provider-invert-selection").assertIsDisplayed().performClick()
        row(before.providers[1].slotId).assertIsOff()
        reveal("provider-search", "模型提供商").performTextClearance()
        row(ProviderRegistry.PRIMARY).assertIsOn(); row(before.providers[2].slotId).assertIsOff()
        row(ProviderRegistry.PRIMARY).performClick()
        node("provider-delete-selected").assertIsNotEnabled(); node("provider-selection-actions").assertIsDisplayed()
        reveal("provider-search", "模型提供商").performTextReplacement("not-a-provider")
        dismissIme()
        node("provider-invert-selection").assertIsDisplayed().assertIsNotEnabled()
        node("provider-empty-message").assertTextEquals("没有匹配的提供商").assertIsDisplayed()
        ui.onNodeWithText("查看全部").assertDoesNotExist()
        assertEquals(before, fixture.controller.providers.snapshot()); assertEquals(0, fixture.opens.get())
    }

    fun testBatchEnableThenDisableOnlySelectedInOneRevisionEach() {
        val before = addRows()
        val repo = fixture.controller.providers
        openProviderManagement()
        fun pickAdded() {
            select(before.providers[1].slotId)
            row(before.providers[2].slotId).performClick()
            node("provider-count-title").assertTextEquals("已选择 2 项")
        }
        pickAdded()
        node("provider-enable-selected").assertIsEnabled().performClick()
        awaitControl("batch enable") { repo.snapshot().providers.drop(1).all { it.enabled } }
        assertEquals(before.revision + 1, repo.snapshot().revision)
        awaitUniqueTag("provider-manage")
        awaitVisualIdle()
        pickAdded()
        node("provider-disable-selected").assertIsEnabled().performClick()
        awaitControl("batch disable") { repo.snapshot().providers == before.providers }
        assertEquals(before.revision + 2, repo.snapshot().revision)
        assertEquals(before.activeSlotId, repo.snapshot().activeSlotId)
    }

    fun testConfirmedBatchDeletionUsesOneRevisionAndDoesNotSwitchCurrentProvider() {
        val repo = fixture.controller.providers
        val settings = fixture.settings.load()
        val first = repo.register(repo.snapshot().revision, "Selection First")
        val before = repo.registerConfigured(first.revision, "Selection Second", settings.copy(model = "survivor"),
            protocolChangeAuthorized = false, enabled = true, admit = {})
        val survivor = before.providers.last().slotId
        val original = repo.editing(repo.editor(survivor)).settings
        assertEquals("survivor", original.model)
        openProviderManagement()
        select(ProviderRegistry.PRIMARY)
        row(before.providers[1].slotId).performClick()
        node("provider-delete-selected").performClick()
        awaitUniqueTag("dialog-confirm")
        node("dialog-cancel").performClick()
        assertEquals(before, fixture.controller.providers.snapshot())
        assertEquals(settings, fixture.settings.load())
        node("provider-delete-selected").performClick()
        awaitUniqueTag("dialog-confirm")
        awaitNodeWindowFocus(node("dialog-confirm"))
        awaitVisualIdle()
        node("dialog-confirm").performClick()
        awaitControl("selected providers removed") { fixture.controller.providers.snapshot().providers.size == 1 }
        val after = fixture.controller.providers.snapshot()
        assertEquals(before.revision + 1, after.revision)
        assertEquals(before.providers.drop(2), after.providers)
        assertNull(after.activeSlotId)
        node("provider-selection-actions").assertDoesNotExist()
        node("page:模型提供商").assertExists()
        // No active task retains the deleted provider. Its store is cleared asynchronously.
        awaitControl("deleted provider configuration cleared") { repo.pendingRetirements().isEmpty() }
        val cleared = fixture.settings.loadForEditing().settings
        assertTrue(cleared.apiKey.isEmpty() && cleared.model.isEmpty() && cleared.endpoint.isEmpty())
        assertEquals(original, repo.editing(repo.editor(survivor)).settings)
        assertEquals(0, fixture.opens.get())
    }
}
