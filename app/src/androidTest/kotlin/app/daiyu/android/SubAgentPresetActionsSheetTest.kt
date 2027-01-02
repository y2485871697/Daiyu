package app.daiyu.android

import android.view.KeyEvent
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.test.*
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.data.model.AppearanceThemeMode
import app.daiyu.android.delegation.CollaborationKind
import app.daiyu.android.delegation.ConversationSubAgentConfig
import app.daiyu.android.delegation.SubAgentPreset
import app.daiyu.android.delegation.SubAgentProfile
import app.daiyu.android.ui.app.AgentAppTheme
import app.daiyu.android.ui.components.SubAgentPresetActionsSheet
import app.daiyu.android.ui.components.SubAgentPresetCard
import app.daiyu.android.ui.components.subagent.ConversationAgentTypography
import app.daiyu.android.ui.components.subagent.LocalConversationAgentStyle
import app.daiyu.android.ui.screens.assistants.assistantPreviewPalette

class SubAgentPresetActionsSheetTest : WiredActivityTestCase() {
    private var open by mutableStateOf(false)
    private var dismisses = 0
    private var renames = 0
    private var deletes = 0
    private var motionWindow = IntSize.Zero
    private var largeScreen = false
    private val tag = "subagent-preset-actions-sheet"
    private var expectedGlyph = Color.Unspecified

    private fun installClosed(appearance: AppearanceSettings = AppearanceSettings(),
        mode: CollaborationKind = CollaborationKind.DELEGATE) {
        mainThread {
            open = false
            dismisses = 0
            renames = 0
            deletes = 0
            activity.setContent {
                AgentAppTheme(appearance, applyInterfaceScale = false) {
                    val window = LocalWindowInfo.current.containerSize
                    val density = LocalDensity.current.density
                    SideEffect {
                        motionWindow = window
                        largeScreen = window.width / density >= 840f && window.height / density >= 480f
                    }
                    if (open) SubAgentPresetActionsSheet(
                        SubAgentPreset("motion-fixture", "Motion fixture", ConversationSubAgentConfig(emptyList(), mode = mode)),
                        onDismiss = { dismisses++; open = false },
                        onRename = { renames++; open = false },
                        onDelete = { deletes++; open = false },
                    )
                }
            }
        }
        // Establish a closed, non-editing window before freezing the animation clock.
        val root = focusedWindowRoot()
        dismissIme(root)
        awaitStableWindowFrame(root) {
            val insets = androidx.core.view.ViewCompat.getRootWindowInsets(root)
            val ime = androidx.core.view.WindowInsetsCompat.Type.ime()
            if (insets != null && !insets.isVisible(ime) && insets.getInsets(ime).bottom == 0 &&
                motionWindow.width > 0 && motionWindow.height > 0) root.height to motionWindow else null
        }
    }

    private data class Geometry(val bounds: Rect, val windowHeight: Float, val windowWidth: Float)

    private fun geometry(): Geometry {
        val target = node(tag).fetchSemanticsNode()
        return ui.runOnIdle {
            val coordinates = target.layoutInfo.coordinates
            var root = coordinates
            while (root.parentLayoutCoordinates != null) root = checkNotNull(root.parentLayoutCoordinates)
            Geometry(root.localBoundingBoxOf(coordinates, clipBounds = false), root.size.height.toFloat(), root.size.width.toFloat())
        }
    }

    private fun frame() {
        ui.mainClock.advanceTimeByFrame()
        ui.waitForIdle()
        instrumentation.waitForIdleSync()
    }

    private fun showSettled(mode: CollaborationKind = CollaborationKind.DELEGATE) {
        installClosed(mode = mode)
        ui.runOnIdle { open = true }
        ui.waitForIdle()
        node(tag).assertIsDisplayed()
        awaitNodeWindowFocus(node(tag))
    }

    fun testEachOpeningUsesOneEntryMotionThenRemainsSettled() {
        installClosed()
        ui.mainClock.autoAdvance = false
        try {
            repeat(2) {
                ui.runOnIdle { open = true }
                frame()
                val first = geometry()
                if (!largeScreen) {
                    assertTrue("Entry must start below the window: $first", first.bounds.top >= first.windowHeight - 1f)
                }
                ui.mainClock.advanceTimeBy(160)
                ui.waitForIdle()
                val entering = geometry()
                if (largeScreen) assertTrue("Entry must scale up", entering.bounds.width > first.bounds.width)
                else assertTrue("Entry must make progress", entering.bounds.top < first.bounds.top)
                ui.mainClock.advanceTimeBy(1000)
                ui.waitForIdle()
                val settled = geometry()
                assertTrue("Sheet must finish inside its window", settled.bounds.top >= 0f && settled.bounds.bottom <= settled.windowHeight + 1f)
                if (largeScreen) {
                    assertEquals(settled.bounds.width * .8f, first.bounds.width, 1f)
                    assertEquals(settled.bounds.height * .8f, first.bounds.height, 1f)
                    assertEquals(settled.bounds.center.x, first.bounds.center.x, 1f)
                    assertEquals(settled.bounds.center.y, first.bounds.center.y, 1f)
                } else {
                    assertEquals("Exactly one entry translation must be removed: first=$first entering=$entering settled=$settled host=$motionWindow", motionWindow.height.toFloat(),
                        first.bounds.top - settled.bounds.top, 1f)
                }
                repeat(8) {
                    frame()
                    val tail = geometry().bounds
                    assertEquals(settled.bounds.top, tail.top, 1f)
                    assertEquals(settled.bounds.bottom, tail.bottom, 1f)
                }
                ui.runOnIdle { open = false }
                frame()
                node(tag).assertDoesNotExist()
            }
            assertEquals(listOf(0, 0, 0), listOf(dismisses, renames, deletes))
        } finally { ui.mainClock.autoAdvance = true }
    }

    private fun assertClosed(dismiss: Int, rename: Int, delete: Int) {
        ui.mainClock.advanceTimeBy(1000)
        ui.waitForIdle()
        node(tag).assertDoesNotExist()
        ui.runOnIdle {
            assertFalse(open)
            assertEquals(listOf(dismiss, rename, delete), listOf(dismisses, renames, deletes))
        }
        ui.mainClock.advanceTimeBy(1000)
        ui.waitForIdle()
        assertEquals(listOf(dismiss, rename, delete), listOf(dismisses, renames, deletes))
    }

    fun testBackgroundDismissesExactlyOnce() {
        showSettled()
        val bounds = geometry().bounds
        assertTrue(bounds.top > 8f)
        ui.onNode(isRoot() and hasAnyDescendant(hasTestTag(tag)), useUnmergedTree = true)
            .performTouchInput { click(Offset(center.x, bounds.top / 2f)) }
        assertClosed(1, 0, 0)
    }

    fun testBackDismissesExactlyOnce() {
        showSettled()
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        assertClosed(1, 0, 0)
    }

    fun testDragDownStillDismissesExactlyOnce() {
        showSettled()
        val bounds = geometry().bounds
        ui.onNode(isRoot() and hasAnyDescendant(hasTestTag(tag)), useUnmergedTree = true)
            .performTouchInput {
                swipe(Offset(bounds.center.x, bounds.top + 8f), Offset(bounds.center.x, height.toFloat() - 4f), 120L)
            }
        assertClosed(1, 0, 0)
    }

    fun testRenameDispatchesOnlyRenameOnce() {
        showSettled()
        ui.onNodeWithText("重命名组").assertIsDisplayed().performTouchInput { click() }
        assertClosed(0, 1, 0)
    }

    fun testDeleteDispatchesOnlyDeleteOnce() {
        showSettled()
        ui.onNodeWithText("删除组").assertIsDisplayed().performTouchInput { click() }
        assertClosed(0, 0, 1)
    }
    private fun assertHeaderAbsent() {
        ui.onNodeWithText("Motion fixture").assertDoesNotExist()
        node("subagent-preset-badge").assertDoesNotExist()
        ui.onNodeWithTag("subagent-preset-glyph", useUnmergedTree = true).assertDoesNotExist()
    }

    fun testPeerGroupUsesTheSameHeaderlessManagementSheet() {
        showSettled(CollaborationKind.PEER)
        assertHeaderAbsent()
        ui.onNodeWithContentDescription("协作组操作面板").assertIsDisplayed()
        ui.onNodeWithContentDescription("子代理组操作面板").assertDoesNotExist()
        ui.onNodeWithText("删除组").assertHasClickAction()
        ui.onNodeWithText("重命名组").assertHasClickAction().performClick()
        assertClosed(0, 1, 0)
    }

    fun testFloatingSheetIsInsetAndKeepsBothActionsWithoutAHeader() {
        showSettled()
        assertHeaderAbsent()
        val (bounds, windowHeight, windowWidth) = geometry()
        val inset = with(ui.density) { 10.dp.toPx() } - 1f
        assertTrue("Sheet must have floating side gaps: $bounds", bounds.left >= inset && windowWidth - bounds.right >= inset)
        assertTrue("Sheet must have a floating bottom gap: $bounds", windowHeight - bounds.bottom >= inset)
        listOf("重命名组", "删除组").forEach { label ->
            ui.onNodeWithText(label).assertIsDisplayed().assertHasClickAction().assertHeightIsAtLeast(56.dp)
        }
        assertEquals(listOf(0, 0, 0), listOf(dismisses, renames, deletes))
    }

    fun testHeaderStaysAbsentInLightDarkAndPureBlackThemes() {
        for (dark in listOf(false, true)) for (pureBlack in listOf(false, true)) {
            installClosed(AppearanceSettings(
                themeMode = if (dark) AppearanceThemeMode.DARK else AppearanceThemeMode.LIGHT,
                pureBlackEnabled = pureBlack,
            ))
            ui.runOnIdle { open = true }
            ui.waitForIdle()
            node(tag).assertIsDisplayed()
            awaitNodeWindowFocus(node(tag))
            assertHeaderAbsent()
            listOf("重命名组", "删除组").forEach { label ->
                ui.onNodeWithText(label).assertIsDisplayed().assertHasClickAction()
            }
            assertEquals(listOf(0, 0, 0), listOf(dismisses, renames, deletes))
            ui.runOnIdle { open = false }
            ui.waitForIdle()
            node(tag).assertDoesNotExist()
        }
    }

    fun testGroupCardIconUsesTheSamePrimaryAsDoneAndKeepsItsClick() {
        for (dark in listOf(false, true)) {
            var clicks = 0
            mainThread {
                activity.setContent {
                    AgentAppTheme(AppearanceSettings(themeMode = if (dark) AppearanceThemeMode.DARK else AppearanceThemeMode.LIGHT), applyInterfaceScale = false) {
                        val primary = assistantPreviewPalette().primary
                        SideEffect { expectedGlyph = primary }
                        Box(Modifier.fillMaxSize()) {
                            SubAgentPresetCard(SubAgentPreset("card-fixture", "Fixture", ConversationSubAgentConfig(emptyList())),
                                enabled = true, actionLabel = "打开组", settingsStyle = true, onClick = { clicks++ })
                            Box(Modifier.matchParentSize().safeDrawingPadding()) {
                                Box(Modifier.align(Alignment.BottomStart).size(32.dp).testTag("group-card-education-blank").pointerInput(Unit) {
                                    awaitPointerEventScope {
                                        while (true) awaitPointerEvent().changes.forEach { it.consume() }
                                    }
                                })
                            }
                        }
                    }
                }
            }
            ui.waitForIdle()
            // A preceding physical-width fixture can leave SystemUI's desktop education over the card.
            if (android.os.Build.VERSION.SDK_INT >= 36) {
                dismissDesktopEducationTooltip(instrumentation, ui, ui.onNodeWithTag("group-card-education-blank"))
            }
            ui.onNodeWithText("0 个子代理", useUnmergedTree = true).assertIsDisplayed()
            ui.onNodeWithText("当前使用", useUnmergedTree = true).assertDoesNotExist()
            val icon = ui.onNodeWithTag("subagent-preset-card-glyph", useUnmergedTree = true).assertIsDisplayed()
            val pixels = captureScreenNode(icon).toPixelMap()
            val hasPrimaryPixel = (0 until pixels.width).any { x -> (0 until pixels.height).any { y ->
                val color = pixels[x, y]
                kotlin.math.abs(expectedGlyph.red - color.red) < .01f &&
                    kotlin.math.abs(expectedGlyph.green - color.green) < .01f &&
                    kotlin.math.abs(expectedGlyph.blue - color.blue) < .01f
            } }
            assertTrue("Group card uses the same primary as Done", hasPrimaryPixel)
            ui.onNodeWithContentDescription("打开组").assertHasClickAction().performClick()
            ui.runOnIdle { assertEquals(1, clicks) }
        }
    }

    fun testDirectoryAndPickerCardsSummarizeNamesWithoutSwitchesAndMarkOnlyTheSelection() {
        val delegate = SubAgentPreset("delegate", "委派模板", ConversationSubAgentConfig(listOf(
            SubAgentProfile("a", "小林"), SubAgentProfile("b", "小周", role = "review"),
        )))
        val peers = SubAgentPreset("peer", "协作模板", ConversationSubAgentConfig(listOf(
            SubAgentProfile("c", "小蓝", role = "peer"), SubAgentProfile("d", "小绿", role = "peer"),
        ), mode = CollaborationKind.PEER))
        var picked = 0
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                    SubAgentPresetCard(delegate, enabled = true, actionLabel = "编辑委派模板",
                        onClick = {}, settingsStyle = true)
                    CompositionLocalProvider(LocalConversationAgentStyle provides true) {
                        ConversationAgentTypography {
                            SubAgentPresetCard(peers, enabled = true, actionLabel = "选择协作模板",
                                onClick = { picked++ }, selected = true)
                        }
                    }
                }
            }
        } }
        ui.onNodeWithText("2 个子代理 · 小林、小周", useUnmergedTree = true).assertIsDisplayed()
        ui.onNodeWithText("2 位成员 · 小蓝、小绿", useUnmergedTree = true).assertIsDisplayed()
        ui.onNodeWithText("当前使用", useUnmergedTree = true).assertIsDisplayed()
        ui.onAllNodes(isToggleable()).assertCountEquals(0)
        for (label in listOf("自动委派", "自动组队", "已开启", "已关闭")) {
            ui.onNodeWithText(label, substring = true, useUnmergedTree = true).assertDoesNotExist()
        }
        ui.onNodeWithContentDescription("编辑委派模板").assertIsNotSelected().assertHasClickAction()
        ui.onNodeWithContentDescription("选择协作模板").assertIsSelected().assert(hasText("当前使用")).performClick()
        ui.runOnIdle { assertEquals(1, picked) }
    }
}
