package app.daiyu.android

import android.view.KeyEvent
import app.daiyu.android.assistants.AssistantRunContext
import app.daiyu.android.assistants.LiveAssistant
import app.daiyu.android.assistants.StaleAssistantProfileException

import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.key
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.dp
import app.daiyu.android.assistants.AssistantProfile
import app.daiyu.android.assistants.FileAssistantAssets
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.data.model.AppearanceThemeMode
import app.daiyu.android.ui.app.AgentAppTheme
import app.daiyu.android.ui.screens.assistants.AssistantPickerDialog
import java.util.concurrent.atomic.AtomicReference

class AssistantPickerVisualTest : WiredActivityTestCase() {
    private val density = AtomicReference<Density>()
    private var selected by mutableStateOf<String?>(null)
    private var dismissed by mutableStateOf(false)
    private var edited: String? = null
    private var deleted: String? = null
    private var fixtureDescription = ""

    private fun show(scale: Float = 1f, dark: Boolean = false) {
        fixtureDescription = "dark=$dark scale=$scale"
        val fixtureKey = Any()
        val assets = FileAssistantAssets(instrumentation.targetContext)
        val profiles = listOf(
            AssistantProfile("visual-a", "Visual A", "First description", createdAt = 1L),
            AssistantProfile("visual-b", "Visual B", "Second description", createdAt = 2L),
        )
        mainThread {
            selected = null
            dismissed = false
            edited = null
            deleted = null
            activity.setContent {
                val platform = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(platform.density, .9f)) {
                    AgentAppTheme(AppearanceSettings(interfaceScale = scale,
                        themeMode = if (dark) AppearanceThemeMode.DARK else AppearanceThemeMode.LIGHT),
                        applyInterfaceScale = true) {
                        density.set(LocalDensity.current)
                        key(fixtureKey) {
                            AssistantPickerDialog(!dismissed, profiles, selected ?: "visual-a", { selected = it }, { edited = it }, { dismissed = true },
                                onCopy = {}, onDelete = { deleted = it }, onCreate = {}, assets = assets)
                        }
                    }
                }
            }
        }
        ui.waitForIdle()
        dismissIme()
        awaitDialogEnter(ui.onNodeWithTag("assistant-sheet", useUnmergedTree = true))
    }

    private fun text(id: Int, vararg args: Any) = instrumentation.targetContext.getString(id, *args)
    private fun dp(px: Float) = px / density.get().density
    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    private fun actionGeometry(): List<Rect> {
        awaitVisualIdle()
        awaitDialogEnter(ui.onNodeWithTag("assistant-action-edit", useUnmergedTree = true))
        val rows = listOf("assistant-action-copy", "assistant-action-edit", "assistant-action-delete")
            .map { ui.onNodeWithTag(it, useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode() }
        val root = rows.first().root
        val view = (root as ViewRootForTest).view
        var lastGeometry: Pair<List<Rect>, List<Rect>>? = null
        var lastViewport = ""
        return try {
            awaitStableWindowFrame(view) {
                rows.forEach { assertSame(root, it.root) }
                val insets = androidx.core.view.ViewCompat.getRootWindowInsets(view)
                val ime = androidx.core.view.WindowInsetsCompat.Type.ime()
                val window = (view.parent as? androidx.compose.ui.window.DialogWindowProvider)?.window
                lastViewport = "dialog=${view.width}x${view.height} root=${view.rootView.width}x${view.rootView.height} " +
                    "host=${activity.window.decorView.width}x${activity.window.decorView.height} " +
                    "attributes=${window?.attributes?.width}x${window?.attributes?.height} insets=$insets"
                assertEquals(android.view.ViewGroup.LayoutParams.MATCH_PARENT, window?.attributes?.height)
                if (insets == null || insets.isVisible(ime) || insets.getInsets(ime).bottom != 0)
                    return@awaitStableWindowFrame null
                if (rows.any { !it.layoutInfo.isPlaced || !it.layoutInfo.coordinates.isAttached })
                    return@awaitStableWindowFrame null
                val unclipped = rows.map { node ->
                    Rect(node.positionInRoot, Size(node.size.width.toFloat(), node.size.height.toFloat()))
                }
                rows.map { it.boundsInRoot }.takeIf { bounds ->
                    lastGeometry = bounds to unclipped
                    bounds.none { it.isEmpty } && bounds == unclipped
                }
            }
        } catch (failure: AssertionError) {
            android.util.Log.e("DaiyuAssistantViewport", lastViewport)
            throw AssertionError("Assistant action rectangles (clipped, unclipped)=$lastGeometry density=${density.get()}; $lastViewport", failure)
        }
    }
    private fun layout(text: String): TextLayoutResult {
        try {
            val results = mutableListOf<TextLayoutResult>()
            ui.onNodeWithText(text, useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(results)) }
            return results.single()
        } catch (failure: AssertionError) {
            recordLayoutFailure(text, failure)
            throw failure
        }
    }

    private fun recordLayoutFailure(text: String, failure: AssertionError) {
        runCatching {
            val directory = java.io.File(activity.getExternalFilesDir(null),
                "visual-diagnostics/assistant-actions").apply { mkdirs() }
            val tree = ui.onAllNodes(isRoot(), useUnmergedTree = true).printToString(maxDepth = 24)
            java.io.File(directory, "state.txt").writeText(
                "$fixtureDescription target=$text density=${density.get()} " +
                    "selected=$selected edited=$edited deleted=$deleted dismissed=$dismissed " +
                    "clock=${ui.mainClock.currentTime} autoAdvance=${ui.mainClock.autoAdvance}\n" +
                    "${failure.message}\n" + tree.take(65_536))
            instrumentation.uiAutomation.takeScreenshot()?.let { screen ->
                try {
                    java.io.File(directory, "screen.png").outputStream().use {
                        screen.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
                    }
                } finally { screen.recycle() }
            }
        }.exceptionOrNull()?.let(failure::addSuppressed)
    }

    private fun assertType(text: String, size: TextUnit, lineHeight: TextUnit) {
        val input = layout(text).layoutInput
        assertEquals(size, input.style.fontSize)
        assertEquals(lineHeight, input.style.lineHeight)
        assertEquals(.9f, input.density.fontScale, .001f)
    }

    private data class TypeFrame(
        val fontSize: TextUnit,
        val lineHeight: TextUnit,
        val fontScale: Float,
        val fontWeight: FontWeight?,
        val color: Color,
        val height: Int,
        val bounds: Rect,
        val firstBaseline: Float,
    )
    private data class PickerFrame(
        val bounds: List<Rect>,
        val types: Map<String, TypeFrame>,
        val density: Float,
    )
    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    private fun pickerFrame(): PickerFrame {
        val geometry = listOf("assistant-sheet", "assistant-search", "assistant-list", "assistant-item-visual-a",
            "assistant-item-visual-b", "assistant-avatar-visual-a", "assistant-new", "assistant-done", "assistant-list-meta")
            .map { ui.onNodeWithTag(it, useUnmergedTree = true).fetchSemanticsNode() }
        val texts = listOf(text(R.string.assistant_picker_title), text(R.string.assistant_search),
            text(R.string.assistant_count, 2), text(R.string.assistant_list_hint), "Visual A", "First description", text(R.string.assistant_current),
            text(R.string.assistant_new), text(R.string.assistant_done))
            .associateWith { ui.onNodeWithText(it, useUnmergedTree = true).fetchSemanticsNode() }
        val root = geometry.first().root
        val view = (root as ViewRootForTest).view
        val nodes = geometry + texts.values
        return awaitStableWindowFrame(view) {
            nodes.forEach { assertSame(root, it.root) }
            if (nodes.any { !it.layoutInfo.isPlaced || !it.layoutInfo.coordinates.isAttached })
                return@awaitStableWindowFrame null
            val bounds = geometry.map { it.boundsInRoot }
            if (bounds.any { it.isEmpty }) return@awaitStableWindowFrame null
            val types = texts.mapValues { (_, node) ->
                val results = mutableListOf<TextLayoutResult>()
                assertTrue(checkNotNull(node.config[SemanticsActions.GetTextLayoutResult].action)(results))
                val result = results.single()
                val input = result.layoutInput
                TypeFrame(input.style.fontSize, input.style.lineHeight, input.density.fontScale,
                    input.style.fontWeight, input.style.color, result.size.height, node.boundsInRoot, result.firstBaseline)
            }
            PickerFrame(bounds, types, density.get().density)
        }
    }

    fun testPickerKeepsReadableSpacingAndOnlyAppliesFontScaleOnce() {
        for (dark in listOf(false, true)) for (scale in listOf(1f, .8f)) {
            show(scale, dark)
            val frame = pickerFrame()
            val (sheet, search, list, first, second) = frame.bounds
            val avatar = frame.bounds[5]
            val newButton = frame.bounds[6]
            val done = frame.bounds[7]
            val meta = frame.bounds[8]
            val count = frame.types.getValue(text(R.string.assistant_count, 2))
            val hint = frame.types.getValue(text(R.string.assistant_list_hint))
            fun dp(px: Float) = px / frame.density
            fun assertType(text: String, size: TextUnit, lineHeight: TextUnit) {
                val sample = frame.types.getValue(text)
                assertEquals(size, sample.fontSize)
                assertEquals(lineHeight, sample.lineHeight)
                assertEquals(.9f, sample.fontScale, .001f)
            }
            assertTrue(dp(sheet.height) in 300f..520.5f)
            assertEquals(16f, dp(search.left - sheet.left), .6f)
            assertEquals(16f, dp(sheet.right - search.right), .6f)
            val titleHeight = frame.types.getValue(text(R.string.assistant_picker_title)).height
            val headerInsets = with(Density(frame.density)) {
                1.dp.roundToPx() + 10.dp.roundToPx() + 3.dp.roundToPx() +
                    8.dp.roundToPx() + 12.dp.roundToPx()
            }
            assertEquals((headerInsets + titleHeight).toFloat(), search.top - sheet.top, .51f)
            assertEquals(44f, dp(search.height), dp(1f) + .01f)
            assertEquals(search.bottom, meta.top, .51f)
            assertEquals(meta.bottom, list.top, .51f)
            assertEquals(4f, dp(count.bounds.left - meta.left), .6f)
            assertEquals(4f, dp(meta.right - hint.bounds.right), .6f)
            assertEquals(8f, dp(minOf(count.bounds.top, hint.bounds.top) - meta.top), .6f)
            assertEquals(8f, dp(meta.bottom - maxOf(count.bounds.bottom, hint.bounds.bottom)), .6f)
            assertEquals(count.bounds.top + count.firstBaseline, hint.bounds.top + hint.firstBaseline, .51f)
            assertEquals(2f, dp(first.top - list.top), .6f)
            assertEquals(2f, dp(first.left - list.left), .6f)
            assertEquals(76f, dp(first.height), .6f)
            assertEquals(5f, dp(second.top - first.bottom), .6f)
            assertEquals(40f, dp(avatar.width), .6f)
            assertEquals(40f, dp(avatar.height), .6f)
            assertEquals(11f, dp(avatar.left - first.left), .6f)
            assertEquals(first.center.y, avatar.center.y, .51f)
            assertEquals(44f, dp(newButton.height), .6f)
            assertEquals(44f, dp(done.height), .6f)
            assertEquals(dp(newButton.width), dp(done.width), .6f)
            assertEquals(8f, dp(done.left - newButton.right), .6f)
            assertEquals(17f, dp(sheet.bottom - done.bottom), .6f)
            assertEquals(dp(search.left), dp(newButton.left), .6f)
            assertType(text(R.string.assistant_picker_title), 18.sp, 26.sp)
            assertEquals(FontWeight(650), frame.types.getValue(text(R.string.assistant_picker_title)).fontWeight)
            assertType(text(R.string.assistant_search), 14.sp, 20.sp)
            assertType(text(R.string.assistant_count, 2), 11.sp, 16.sp)
            assertType(text(R.string.assistant_list_hint), 11.sp, 16.sp)
            assertType("Visual A", 15.sp, 21.sp)
            assertEquals(FontWeight(550), frame.types.getValue("Visual A").fontWeight)
            assertType("First description", 12.sp, 18.sp)
            assertType(text(R.string.assistant_current), 11.sp, 16.sp)
            assertType(text(R.string.assistant_new), 14.sp, 20.sp)
            assertType(text(R.string.assistant_done), 14.sp, 20.sp)
            assertEquals(if (dark) Color(0xFFE0DCE8) else Color(0xFF36333F), frame.types.getValue("Visual A").color)
            assertEquals(if (dark) Color(0xFF9C92A8) else Color(0xFF968B9F), frame.types.getValue("First description").color)
            assertEquals(if (dark) Color(0xFF261F30) else Color.White, frame.types.getValue(text(R.string.assistant_done)).color)
        }
    }

    fun testActionsKeepPreviewGeometryAndEditUsesOriginalId() {
        for (dark in listOf(false, true)) for (scale in listOf(1f, .8f)) {
            show(scale, dark)
            val firstCard = ui.onNodeWithTag("assistant-item-visual-a", useUnmergedTree = true)
            awaitDialogTouchReady(firstCard)
            firstCard.performTouchInput { longClick() }
            awaitUniqueTag("assistant-action-edit") { "$fixtureDescription first long press focused=${activity.hasWindowFocus()}" }
            val (copy, edit, delete) = actionGeometry()
            ui.onNodeWithContentDescription("关闭").assertDoesNotExist()
            ui.waitUntil(5_000) { ui.onAllNodesWithContentDescription("返回").fetchSemanticsNodes().size == 1 }
            ui.onNodeWithContentDescription("返回").assertHasClickAction()
            ui.onNodeWithText(text(R.string.assistant_back_to_list)).assertHasClickAction()
            for (row in listOf(copy, edit, delete)) assertEquals(48f, dp(row.height), .6f)
            assertEquals(6f, dp(edit.top - copy.bottom), .6f)
            assertEquals(6f, dp(delete.top - edit.bottom), .6f)
            assertEquals(copy.left, edit.left, .6f)
            assertEquals(copy.right, delete.right, .6f)
            assertType(text(R.string.assistant_actions_title), 18.sp, 26.sp)
            assertType("Visual A", 15.sp, 22.sp)
            assertType("First description", 12.sp, 18.sp)
            assertType(text(R.string.ui_edit_assistant), 14.sp, 20.sp)
            assertEquals(if (dark) Color(0xFFDF9CA9) else Color(0xFFAE687A),
                layout(text(R.string.ui_delete_assistant)).layoutInput.style.color)
            ui.onNodeWithText(text(R.string.assistant_back_to_list)).performClick()
            val returnedCard = ui.onNodeWithTag("assistant-item-visual-a", useUnmergedTree = true)
            returnedCard.assertIsDisplayed()
            assertNull(selected)
            awaitDialogTouchReady(returnedCard)
            returnedCard.performTouchInput { longClick() }
            awaitUniqueTag("assistant-action-edit")
            awaitDialogTouchReady(ui.onNodeWithTag("assistant-action-edit"))
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            awaitDialogEnter(returnedCard)
            assertNull(selected)
            assertNull(edited)
            assertNull(deleted)
            assertFalse(dismissed)
            awaitDialogTouchReady(returnedCard)
            returnedCard.performTouchInput { longClick() }
            awaitUniqueTag("assistant-action-edit")
            actionGeometry()
            ui.onNodeWithTag("assistant-action-edit").performClick()
            awaitVisualIdle()
            ui.waitUntil(5_000) { ui.runOnIdle { edited != null } }
            assertEquals("visual-a", edited)
        }
    }

    fun testDeleteSheetOmitsPromptAndCloseButKeepsCancelBackAndConfirm() {
        show()
        fun openDelete() {
            ui.onNodeWithTag("assistant-item-visual-a").performTouchInput { longClick() }
            awaitUniqueTag("assistant-action-delete")
            awaitDialogTouchReady(ui.onNodeWithTag("assistant-action-delete"))
            ui.onNodeWithTag("assistant-action-delete").performClick()
            awaitUniqueTag("delete-confirm-dialog")
            awaitNodeWindowFocus(ui.onNodeWithText(text(R.string.assistant_delete_title)))
        }
        openDelete()
        ui.onNodeWithText(text(R.string.assistant_delete_body, "Visual A")).assertDoesNotExist()
        ui.onNodeWithContentDescription("关闭").assertDoesNotExist()
        ui.onNode(hasText("Visual A") and hasAnyAncestor(hasTestTag("delete-confirm-dialog"))).assertDoesNotExist()
        ui.onNode(hasText("First description") and hasAnyAncestor(hasTestTag("delete-confirm-dialog"))).assertDoesNotExist()
        ui.onNodeWithContentDescription("返回").assertDoesNotExist()
        ui.onNodeWithText(text(R.string.action_delete)).assertIsEnabled().assertHasClickAction()
        ui.onNodeWithText(text(R.string.action_cancel)).performClick()
        awaitDialogEnter(ui.onNodeWithTag("assistant-item-visual-a"))
        assertNull(deleted)
        openDelete()
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        awaitDialogEnter(ui.onNodeWithTag("assistant-item-visual-a"))
        assertNull(deleted)
        openDelete()
        ui.onNodeWithText(text(R.string.action_delete)).performClick()
        ui.waitUntil(5_000) { ui.runOnIdle { deleted != null } }
        assertEquals("visual-a", deleted)
        assertFalse(dismissed)
    }

    fun testSearchStillFiltersRealProfilesAndSelectionUsesOriginalId() {
        show()
        val input = ui.onNodeWithTag("assistant-search-input")
        input.performSemanticsAction(SemanticsActions.SetText) { it(AnnotatedString("missing")) }
        ui.onNodeWithText(text(R.string.assistant_empty)).assertIsDisplayed()
        assertType(text(R.string.assistant_empty), 13.sp, 20.sp)
        ui.onNodeWithText(text(R.string.assistant_count, 0)).assertIsDisplayed()
        input.performSemanticsAction(SemanticsActions.SetText) { it(AnnotatedString("Visual B")) }
        ui.onNodeWithTag("assistant-item-visual-a").assertDoesNotExist()
        ui.onNodeWithText(text(R.string.assistant_count, 1)).assertIsDisplayed()
        ui.onNodeWithTag("assistant-item-visual-b").performClick()
        ui.waitUntil(5_000) { ui.runOnIdle { selected != null } }
        assertEquals("visual-b", selected)
        assertFalse(dismissed)
        ui.mainClock.advanceTimeBy(3_000)
        ui.onNodeWithTag("assistant-item-visual-b").assertIsDisplayed()
        ui.onNode(hasText(text(R.string.assistant_current)) and hasAnyAncestor(hasTestTag("assistant-item-visual-b")),
            useUnmergedTree = true).assertIsDisplayed()
        input.performSemanticsAction(SemanticsActions.SetText) { it(AnnotatedString("")) }
        ui.onNodeWithTag("assistant-item-visual-a").performClick()
        ui.waitUntil(5_000) { ui.runOnIdle { selected == "visual-a" } }
        assertFalse(dismissed)
        ui.onNode(hasText(text(R.string.assistant_current)) and hasAnyAncestor(hasTestTag("assistant-item-visual-a")),
            useUnmergedTree = true).assertIsDisplayed()
        ui.onNodeWithTag("assistant-done").performClick()
        ui.waitUntil(5_000) { ui.runOnIdle { dismissed } }
    }

    private fun captureAssistantScreen(name: String) {
        ui.waitForIdle()
        val directory = java.io.File(activity.getExternalFilesDir(null), "visual-diagnostics/assistant-live").apply { mkdirs() }
        val screen = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            java.io.File(directory, "$name.png").outputStream().use {
                check(screen.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally { screen.recycle() }
    }

    fun testLongPressAndSaveWhileReplyIsRunning() {
        val chat = fixture.database.create(fixture.controller.assistantStore.selectedId.value)
        mainThread { activity.select(chat) }
        awaitUniqueTag("chat-draft")
        val session = fixture.session(holdSeconds = 120)
        try {
            setDraft("请稍候")
            ui.waitUntil(5000) { ui.onAllNodes(hasTestTag("chat-send") and isEnabled()).fetchSemanticsNodes().size == 1 }
            node("chat-send").performClick()
            awaitTextSendResult(activity)
            assertTrue(session.entered.await(10, java.util.concurrent.TimeUnit.SECONDS))
            val owner = checkNotNull(fixture.controller.active)
            val id = checkNotNull(fixture.database.assistantId(owner.conversationId))
            assertEquals(chat.id, owner.conversationId)
            dismissIme()
            captureAssistantScreen("running")
            // Resolve the current toolbar after send; its composition may have been replaced.
            node("chat-assistant").assertIsDisplayed().assertIsEnabled()
                .performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
            awaitUniqueTag("assistant-list")
            awaitDialogTouchReady(node("assistant-list"))
            captureAssistantScreen("picker")
            val item = node("assistant-item-$id")
            awaitNodeTouchReady(item)
            item.performTouchInput { longClick() }
            awaitUniqueTag("assistant-action-edit")
            val action = node("assistant-action-edit")
            awaitDialogTouchReady(action)
            captureAssistantScreen("actions")
            action.performClick()
            awaitUniqueTag("assistant-editor")
            awaitDialogEnter(node("assistant-editor"))
            captureAssistantScreen("profile")
            node("assistant-edit-name").scrollToVisible().performSemanticsAction(SemanticsActions.SetText) {
                it(AnnotatedString("工作助手"))
            }
            dismissIme()
            node("assistant-skills").scrollToVisible()
            captureAssistantScreen("editor")
            node("assistant-edit-save").assertIsEnabled().performClick()
            awaitUniqueTag("assistant-action-edit")
            assertEquals("工作助手", fixture.controller.assistantStore.read(id)?.name)
            assertEquals(owner.runId, fixture.controller.active?.runId)
            assertEquals(id, fixture.database.assistantId(owner.conversationId))
        } finally { session.release.countDown() }
    }

    fun testSharedMemoryAndIndependentInheritedSkillsAtRequestBoundaries() {
        val store = fixture.controller.assistantStore
        val assets = fixture.controller.assistantAssets
        val id = store.selectedId.value
        val source = fixture.database.create(id)
        val a = store.forConversation(source.id)
        val before = checkNotNull(a.read(id))
        val configured = a.compareAndSet(before, before.copy(enabledSkillIds = listOf("user:notes")))
        val target = fixture.database.create(id, modelSource = source.id)
        val b = store.forConversation(target.id)
        assertEquals(configured, b.read(id))
        val first = LiveAssistant(AssistantRunContext.capture(a, id, assets), a, assets)
        val second = LiveAssistant(AssistantRunContext.capture(b, id, assets), b, assets)
        first.prepare(); second.prepare()
        b.compareAndSet(configured, configured.copy(enabledSkillIds = emptyList()))
        try { b.compareAndSet(configured, configured); fail("Stale editor accepted") }
        catch (_: StaleAssistantProfileException) { }
        a.compareAndSet(configured, configured.copy(prompt = "shared prompt"))
        assets.saveMemory(id, "shared memory", assets.memory(id).revision)
        assertFalse(first.current.systemPrompt.contains("shared memory"))
        assertEquals(configured.enabledSkillIds, second.current.enabledSkillIds)
        first.prepare(); second.prepare()
        assertEquals(configured.enabledSkillIds, first.current.enabledSkillIds)
        assertTrue(second.current.enabledSkillIds.isEmpty())
        for (live in listOf(first, second)) {
            assertTrue(live.current.systemPrompt.contains("shared prompt"))
            assertTrue(live.current.systemPrompt.contains("shared memory"))
        }
        val updated = checkNotNull(a.read(id))
        a.compareAndSet(updated, updated.copy(memoryEnabled = false))
        second.prepare()
        assertNull(second.current.memoryReadPort)
        assertFalse(second.current.systemPrompt.contains("shared memory"))
    }
}
