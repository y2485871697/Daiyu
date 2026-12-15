package app.daiyu.android.ui.screens.settings

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.daiyu.android.WiredActivityTestCase
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.data.model.AppearanceThemeMode
import app.daiyu.android.model.catalog.CatalogModelEdit
import app.daiyu.android.ui.app.AgentAppTheme
import app.daiyu.android.ui.app.DaiyuPalette
import app.daiyu.android.ui.components.subagent.ConversationAgentButton
import app.daiyu.android.ui.screens.assistants.assistantPreviewPalette
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import java.io.File

class CatalogModelEditorLayoutTest : WiredActivityTestCase() {
    override val requiresWindowDraw = true
    private var visible by mutableStateOf(false)
    private var enabled by mutableStateOf(true)
    private var canSave by mutableStateOf(true)
    private var saving by mutableStateOf(false)
    private var errorText by mutableStateOf<String?>(null)
    private var saved: CatalogModelEdit? = null
    private var saves = 0
    private var dismissals = 0
    private var deletions = 0

    private fun show(dark: Boolean = false, scale: Float = 1f, fontScale: Float = 1f,
        nativeSupported: Boolean = false, canDelete: Boolean = true, isNew: Boolean = false, holdSave: Boolean = false,
        initial: CatalogModelEdit = CatalogModelEdit("layout-model", "布局模型", "8192")) {
        mainThread {
            visible = false
            enabled = true
            canSave = true
            saving = false
            errorText = null
            activity.setContent {
                val platform = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(platform.density, fontScale)) {
                    AgentAppTheme(AppearanceSettings(interfaceScale = scale,
                        themeMode = if (dark) AppearanceThemeMode.DARK else AppearanceThemeMode.LIGHT), true) {
                        val accent = assistantPreviewPalette()
                        Column(Modifier.safeDrawingPadding()) {
                            ConversationAgentButton("", primary = true, primaryColor = accent.primary,
                                onPrimaryColor = accent.onPrimary,
                                modifier = Modifier.size(160.dp, 44.dp).testTag("collaboration-accent-reference"), onClick = {})
                            TextButton("", onClick = {}, colors = ButtonDefaults.textButtonColorsPrimary(),
                                modifier = Modifier.size(160.dp, 44.dp).testTag("global-accent-reference"))
                        }
                        if (visible) CatalogModelEditorDialog(
                            initial,
                            nativeSearchSupported = { nativeSupported }, isNew = isNew, enabled = enabled,
                            canSave = canSave, canDelete = canDelete, saving = saving, errorText = errorText,
                            onSave = { saved = it; saves++; if (holdSave) saving = true }, onDelete = { deletions++ },
                            onDismiss = { dismissals++; visible = false })
                    }
                }
            }
        }
    }

    private fun open() {
        mainThread { visible = true }
        awaitUniqueTag("catalog-model-editor")
        awaitNodeWindowFocus(node("catalog-model-editor"))
        awaitDialogEnter(node("catalog-model-editor"))
    }

    // The host unmounts a committed draft. Cancel on a changed draft asks to discard it.
    private fun closeAfterSave() {
        mainThread { visible = false; saving = false }
        node("catalog-model-dialog").assertDoesNotExist()
    }

    private fun revealEditor(tag: String): SemanticsNodeInteraction {
        node("catalog-model-editor").scrollToDescendant(hasTestTag(tag))
        return node(tag).assertIsDisplayed()
    }

    private fun pixels(tag: String) = (if (android.os.Build.VERSION.SDK_INT < 28) captureScreenNode(node(tag))
        else node(tag).captureToImage()).toPixelMap()

    private fun assertFill(tag: String, expected: Color) {
        val pixels = pixels(tag)
        for (x in listOf(pixels.width / 6, pixels.width * 5 / 6)) {
            val actual = pixels[x, pixels.height / 2]
            assertEquals("$tag red", expected.red, actual.red, .025f)
            assertEquals("$tag green", expected.green, actual.green, .025f)
            assertEquals("$tag blue", expected.blue, actual.blue, .025f)
        }
    }

    private fun assertIconTint(tag: String, expected: Color) {
        val pixels = pixels(tag)
        // Sample the glyph, not the unfilled 48 dp touch target or its antialiased outline.
        var matches = 0
        for (y in pixels.height / 4 until pixels.height * 3 / 4) {
            for (x in pixels.width / 4 until pixels.width * 3 / 4) {
                val actual = pixels[x, y]
                if (kotlin.math.abs(actual.red - expected.red) < .025f &&
                    kotlin.math.abs(actual.green - expected.green) < .025f &&
                    kotlin.math.abs(actual.blue - expected.blue) < .025f) matches++
            }
        }
        assertTrue("$tag glyph does not use $expected ($matches pixels)", matches >= 4)
        assertTrue("$tag should not have a solid button fill", matches < pixels.width * pixels.height / 8)
    }

    private fun capture(name: String) {
        val directory = File(checkNotNull(activity.getExternalFilesDir(null)), "settings-ui")
        check(directory.isDirectory || directory.mkdirs())
        File(directory, "$name.png").outputStream().use {
            check(captureScreenNode(node("catalog-model-dialog")).asAndroidBitmap()
                .compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
        }
    }

    fun testInlineFieldTitlesStayVisibleAndOnlyEmptyFieldsShowPlaceholders() {
        show(isNew = true, canDelete = false, initial = CatalogModelEdit("", "", ""))
        open()
        ui.onNodeWithText("添加模型").assertIsDisplayed()
        node("dialog-confirm").assertIsNotEnabled()
        for ((label, title, placeholder, value) in listOf(
            listOf("展示名称", "展示名称", "使用模型 ID", "新模型"),
            listOf("Model ID", "模型 ID", "填写模型 ID", "placeholder-model"),
            listOf("上下文窗口", "上下文", "自动", "8.192"),
        )) {
            val field = revealEditor("settings-field:$label").assertContentDescriptionEquals(label)
            val caption = ui.onNodeWithText(title, useUnmergedTree = true)
            val hint = ui.onNodeWithText(placeholder, useUnmergedTree = true)
            val titleBounds = caption.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue(titleBounds.right < hint.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.left)
            field.performClick()
            awaitVisualIdle()
            revealEditor("settings-field:$label").assertIsFocused()
            hint.assertIsDisplayed()
            field.performTextReplacement(value)
            awaitVisualIdle()
            field.assertEditableText(value).assertContentDescriptionEquals(label)
            hint.assertDoesNotExist()
            val row = revealEditor("settings-field:$label").fetchSemanticsNode()
            val typedTitle = caption.assertIsDisplayed().fetchSemanticsNode()
            assertEquals(titleBounds.left, typedTitle.boundsInRoot.left, 1f)
            assertEquals(row.positionInRoot.y + row.size.height / 2f,
                typedTitle.positionInRoot.y + typedTitle.size.height / 2f, 1f)
            field.performTextReplacement("")
            awaitVisualIdle()
            hint.assertIsDisplayed()
            dismissIme()
        }
        assertEquals(0, saves)
        assertEquals(0, fixture.opens.get())
    }

    private fun selectUnit(from: String, to: String) {
        val unit = revealEditor("catalog-model-context-unit")
        unit.assertContentDescriptionEquals("切换上下文窗口单位").assertTextEquals(from).performClick()
        awaitUniqueTag("chat-selection-sheet")
        awaitDialogTouchReady(node("chat-selection-sheet"))
        ui.onNodeWithText("上下文单位").assertIsDisplayed()
        fun option(label: String) = ui.onNode(hasText(label) and hasAnyAncestor(hasTestTag("chat-selection-sheet")))
        for (label in listOf("K", "M", "个")) {
            if (label == from) option(label).assertIsSelected() else option(label).assertIsNotSelected()
        }
        option(to).scrollToVisible().assertIsDisplayed().performClick()
        node("chat-selection-sheet").assertDoesNotExist()
        awaitNodeWindowFocus(unit)
        unit.assertTextEquals(to)
    }

    fun testContextUnitSelectionRescalesAndSavesExactTokensAcrossReopen() {
        for (dark in listOf(false, true)) {
            show(dark = dark, initial = CatalogModelEdit("layout-model", "布局模型", "131072"))
            open()
            revealEditor("settings-field:上下文窗口").assertEditableText("131.072")
            ui.onNodeWithText("该值用于会话裁剪和上下文预算。留空时使用远端或官方目录值。", useUnmergedTree = true).assertDoesNotExist()
            node("dialog-confirm").assertIsNotEnabled()
            selectUnit("K", "M")
            revealEditor("settings-field:上下文窗口").assertEditableText("0.131072")
            selectUnit("M", "K")
            revealEditor("settings-field:上下文窗口").assertEditableText("131.072")
            node("dialog-confirm").assertIsNotEnabled()
            selectUnit("K", "个")
            revealEditor("settings-field:上下文窗口").assertEditableText("131072")
            val firstSave = saves + 1
            node("dialog-confirm").assertIsEnabled().performClick()
            ui.waitUntil(5_000) { saves == firstSave }
            assertEquals("131072", checkNotNull(saved).contextWindow)
            closeAfterSave()
            show(dark = dark, initial = checkNotNull(saved))
            open()
            revealEditor("settings-field:上下文窗口").assertEditableText("131.072")
            ui.onNodeWithText("该值用于会话裁剪和上下文预算。留空时使用远端或官方目录值。", useUnmergedTree = true).assertDoesNotExist()
            selectUnit("K", "M")
            revealEditor("settings-field:上下文窗口").performTextReplacement("1.5")
            val secondSave = saves + 1
            node("dialog-confirm").assertIsEnabled().performClick()
            ui.waitUntil(5_000) { saves == secondSave }
            assertEquals("1500000", checkNotNull(saved).contextWindow)
            closeAfterSave()
            show(dark = dark, initial = checkNotNull(saved))
            open()
            revealEditor("settings-field:上下文窗口").assertEditableText("1.5")
            revealEditor("catalog-model-context-unit").assertTextEquals("M")
            node("dialog-cancel").performClick()
        }
        assertEquals(0, fixture.opens.get())
    }

    fun testContextUnitRetainsAutomaticAndRejectsOverflowOrFractionalTokens() {
        show(isNew = true, initial = CatalogModelEdit("new-model", "新模型"))
        open()
        val field = revealEditor("settings-field:上下文窗口")
        selectUnit("K", "M")
        field.assertEditableText("")
        node("dialog-confirm").assertIsEnabled()
        for (invalid in listOf("2147.483648", "0.0000001", "-1")) {
            field.performTextReplacement(invalid)
            node("dialog-confirm").assertIsNotEnabled()
            ui.onNodeWithText("上下文窗口换算后须为有效的正整数 tokens，或留空使用自动值。").assertExists()
        }
        field.performTextReplacement("2147.483647")
        node("dialog-confirm").performClick()
        assertEquals(Int.MAX_VALUE.toString(), checkNotNull(saved).contextWindow)
        field.performTextReplacement("")
        node("dialog-confirm").performClick()
        assertEquals("", checkNotNull(saved).contextWindow)
        mainThread { enabled = false }
        revealEditor("catalog-model-context-unit").assertIsNotEnabled().performTouchInput { click(center) }
        revealEditor("catalog-model-context-unit").assertTextEquals("M")
        node("chat-selection-sheet").assertDoesNotExist()
        assertEquals(2, saves)
        assertEquals(0, fixture.opens.get())
    }

    fun testFixedHeaderActionsAndInsetScrollableFormInBothThemesAndScales() {
        for (dark in listOf(false, true)) for (scale in listOf(1f, .8f)) {
            show(dark, scale, fontScale = 1.3f)
            open()
            dismissIme()
            awaitImeFrame(node("catalog-model-editor"), visible = false)
            val sheet = node("catalog-model-dialog").fetchSemanticsNode()
            val density = sheet.layoutInfo.density
            val header = node("catalog-model-actions").fetchSemanticsNode().boundsInRoot
            val body = node("catalog-model-editor").assert(hasScrollAction()).fetchSemanticsNode().boundsInRoot
            assertTrue(header.bottom <= body.top + 1f)
            assertEquals(sheet.boundsInRoot.bottom, body.bottom, 1f)
            val title = ui.onNodeWithText("编辑模型").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertEquals(header.center.x, title.center.x, 1f)
            assertEquals(header.center.y, title.center.y, 1f)
            fun action(tag: String, label: String) = node(tag).assertIsDisplayed().assertHasClickAction()
                .assertContentDescriptionEquals(label).assert(hasAnyAncestor(hasTestTag("catalog-model-actions")))
                .fetchSemanticsNode().boundsInRoot
            val cancel = action("dialog-cancel", "取消")
            val delete = action("local-model-delete:layout-model", "删除模型")
            val save = action("dialog-confirm", "保存")
            for (bounds in listOf(cancel, delete, save)) {
                assertEquals(with(density) { 48.dp.toPx() }, bounds.width, 1f)
                assertEquals(with(density) { 48.dp.toPx() }, bounds.height, 1f)
                assertEquals(header.center.y, bounds.center.y, 1f)
            }
            val actionInset = with(density) { 9.dp.toPx() }
            assertEquals(sheet.boundsInRoot.left + actionInset, cancel.left, 1f)
            assertEquals(sheet.boundsInRoot.right - actionInset, save.right, 1f)
            assertTrue(cancel.right <= title.left && title.right <= delete.left + 1f)
            assertEquals(delete.right, save.left, 1f)
            val fieldInset = with(density) { 18.dp.toPx() }
            for (tag in listOf("settings-field:展示名称", "settings-field:Model ID",
                "settings-field:上下文窗口", "catalog-model-capabilities")) {
                val bounds = revealEditor(tag).fetchSemanticsNode().boundsInRoot
                assertEquals("$tag left", sheet.boundsInRoot.left + fieldInset, bounds.left, 1f)
                assertEquals("$tag right", sheet.boundsInRoot.right - fieldInset, bounds.right, 1f)
                assertTrue("$tag below header", bounds.top >= header.bottom - 1f)
                assertEquals(header, node("catalog-model-actions").fetchSemanticsNode().boundsInRoot)
            }
            fun gap(above: String, below: String): Float {
                val first = node(above).fetchSemanticsNode()
                val second = node(below).fetchSemanticsNode()
                return second.positionInRoot.y - first.positionInRoot.y - first.size.height
            }
            with(density) {
                assertEquals(11.dp.toPx(), gap("settings-field:展示名称", "settings-field:Model ID"), 1f)
                assertEquals(11.dp.toPx(), gap("settings-field:Model ID", "settings-field:上下文窗口"), 1f)
                assertEquals(13.dp.toPx(), gap("settings-field:上下文窗口", "catalog-model-capabilities"), 1f)
            }
            capture("catalog-model-${if (dark) "dark" else "light"}-$scale")
            node("dialog-cancel").performClick()
        }
    }

    fun testAccentMatchesCollaborationWithoutChangingGlobalTheme() {
        for (dark in listOf(false, true)) {
            show(dark)
            val primary = if (dark) Color(0xFFB6A4C7) else Color(0xFF8E7C9E)
            val palette = if (dark) DaiyuPalette.dark else DaiyuPalette.light
            assertFill("collaboration-accent-reference", primary)
            assertFill("global-accent-reference", palette.primary)
            open()
            val editor = node("catalog-model-editor")
            dismissIme()
            awaitDialogImeFrame(editor, visible = false)
            node("dialog-confirm").assertIsNotEnabled()
            revealEditor("settings-switch:支持视觉").performClick().assertIsOff()
            node("dialog-confirm").assertIsEnabled()
            assertIconTint("dialog-confirm", primary)
            assertIconTint("dialog-cancel", palette.onSurfaceVariantSummary)
            assertIconTint("local-model-delete:layout-model", if (dark) Color(0xFFFF99A3) else Color(0xFF92454F))
            revealEditor("settings-switch:支持视觉").performClick().assertIsOn()
            node("dialog-confirm").assertIsNotEnabled()
            node("dialog-cancel").performClick()
            assertFill("global-accent-reference", palette.primary)
        }
    }

    private fun capabilitySwitch(tag: String): SemanticsNodeInteraction {
        val target = if (ui.onAllNodesWithTag("$tag:toggle").fetchSemanticsNodes().isNotEmpty()) "$tag:toggle" else tag
        return revealEditor(target)
    }

    fun testTwoCapabilityRowsSaveAndPreserveHiddenReasoningAcrossReopen() {
        for (dark in listOf(false, true)) for (fontScale in listOf(1f, 1.3f)) for (reasoning in listOf(false, true)) {
            show(dark = dark, fontScale = fontScale,
                initial = CatalogModelEdit("layout-model", "布局模型", "8192", reasoning = reasoning))
            open()
            node("catalog-model-auto").assertDoesNotExist()
            ui.onNodeWithText("恢复自动").assertDoesNotExist()
            for (summary in listOf("自动：不支持或未知", "手动：支持", "手动：不支持"))
                ui.onNodeWithText(summary).assertDoesNotExist()
            node("settings-switch:支持推理").assertDoesNotExist()
            ui.onNodeWithText("支持推理").assertDoesNotExist()
            for (title in listOf("支持视觉", "搜索工具")) {
                val rowControl = revealEditor("settings-switch:$title")
                val control = capabilitySwitch("settings-switch:$title")
                control.assertIsOn()
                val row = rowControl.fetchSemanticsNode().boundsInRoot
                val label = ui.onNode(hasText(title) and hasAnyAncestor(hasTestTag("catalog-model-capabilities")),
                    useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
                assertEquals("$title vertical center", row.center.y, label.center.y, 1f)
                assertTrue("$title fits row", label.left >= row.left && label.right <= row.right)
            }
            capabilitySwitch("settings-switch:搜索工具").performClick()
            capabilitySwitch("settings-switch:搜索工具").assertIsOff()
            revealEditor("settings-switch:支持视觉").performClick().assertIsOff()
            val nextSave = saves + 1
            node("dialog-confirm").assertIsEnabled().performClick()
            ui.waitUntil(5_000) { saves == nextSave }
            val configured = checkNotNull(saved)
            assertEquals(reasoning, configured.reasoning)
            assertFalse(configured.vision)
            assertFalse(configured.searchTools)
            closeAfterSave()
            show(dark = dark, fontScale = fontScale, initial = configured)
            open()
            node("settings-switch:支持推理").assertDoesNotExist()
            revealEditor("settings-switch:支持视觉").assertIsOff()
            capabilitySwitch("settings-switch:搜索工具").assertIsOff()
            node("dialog-cancel").performClick()
        }
        assertEquals(0, fixture.opens.get())
    }

    fun testSearchDisclosureIsSupportedOnlyAndIndependentFromMaster() {
        show(nativeSupported = true)
        open()
        revealEditor("settings-switch:搜索工具:toggle").assertIsOn()
        revealEditor("catalog-model-search-expand").performClick()
        revealEditor("settings-switch:原生搜索").assertIsOn().assertIsEnabled()
        revealEditor("settings-switch:搜索工具").performTouchInput {
            click(androidx.compose.ui.geometry.Offset(width * .25f, centerY))
        }
        node("settings-switch:原生搜索").assertDoesNotExist()
        revealEditor("settings-switch:搜索工具").performClick()
        revealEditor("settings-switch:搜索工具:toggle").assertIsOn().performClick().assertIsOff()
        revealEditor("settings-switch:原生搜索").assertIsOn().assertIsNotEnabled()
        revealEditor("settings-switch:搜索工具:toggle").performClick().assertIsOn()
        revealEditor("settings-switch:原生搜索").assertIsEnabled().performClick().assertIsOff()
        revealEditor("settings-switch:搜索工具:toggle").performClick().assertIsOff()
        revealEditor("settings-switch:原生搜索").assertIsOff().assertIsNotEnabled()
        node("dialog-confirm").assertIsEnabled().performClick()
        ui.waitUntil(5_000) { saves == 1 }
        val configured = checkNotNull(saved)
        assertFalse(configured.searchTools)
        assertFalse(configured.preferNativeSearch)
        closeAfterSave()
        show(nativeSupported = true, initial = configured)
        open()
        revealEditor("catalog-model-search-expand").performClick()
        revealEditor("settings-switch:原生搜索").assertIsOff().assertIsNotEnabled()
        node("dialog-cancel").performClick()
        show(nativeSupported = false, initial = configured)
        open()
        revealEditor("settings-switch:搜索工具").assertIsOff()
        node("catalog-model-search-expand").assertDoesNotExist()
        node("settings-switch:原生搜索").assertDoesNotExist()
        assertEquals(0, fixture.opens.get())
    }

    fun testUnsupportedProtocolOnlyRetainsTheEntryToTurnAnExistingNativePreferenceOff() {
        show(nativeSupported = false, initial = CatalogModelEdit("layout-model", "布局模型", "8192",
            searchTools = true, preferNativeSearch = true))
        open()
        revealEditor("settings-switch:搜索工具:toggle").assertIsOn()
        revealEditor("settings-switch:搜索工具").performClick()
        revealEditor("settings-switch:原生搜索").assertIsOn().assertIsEnabled().performClick()
        node("settings-switch:原生搜索").assertDoesNotExist()
        node("catalog-model-search-expand").assertDoesNotExist()
        capabilitySwitch("settings-switch:搜索工具").assertIsOn()
        node("dialog-confirm").assertIsEnabled().performClick()
        ui.waitUntil(5_000) { saves == 1 }
        val configured = checkNotNull(saved)
        assertTrue(configured.searchTools)
        assertFalse(configured.preferNativeSearch)
        closeAfterSave()
        show(nativeSupported = false, initial = configured)
        open()
        node("catalog-model-search-expand").assertDoesNotExist()
        assertEquals(0, fixture.opens.get())
    }

    fun testPendingSaveKeepsActionColorsAndBlocksInputUntilRetryOrClose() {
        for (dark in listOf(false, true)) {
            show(dark = dark, holdSave = true)
            open()
            node("dialog-confirm").assertIsNotEnabled()
            revealEditor("settings-switch:支持视觉").performClick().assertIsOff()
            val tags = listOf("dialog-cancel", "local-model-delete:layout-model", "dialog-confirm")
            for (tag in tags) node(tag).assertIsEnabled()
            val before = tags.associateWith(::pixels)
            val beforeSaves = saves
            val beforeDismissals = dismissals
            node("dialog-confirm").performClick()
            ui.waitForIdle()
            assertEquals(beforeSaves + 1, saves)
            for (tag in tags) {
                node(tag).assertIsNotEnabled()
                val actual = pixels(tag)
                val expected = before.getValue(tag)
                assertEquals(expected.width, actual.width)
                assertEquals(expected.height, actual.height)
                for (y in 0 until actual.height) for (x in 0 until actual.width) {
                    val a = actual[x, y]; val e = expected[x, y]
                    assertEquals("$tag red at $x,$y", e.red, a.red, .025f)
                    assertEquals("$tag green at $x,$y", e.green, a.green, .025f)
                    assertEquals("$tag blue at $x,$y", e.blue, a.blue, .025f)
                }
                node(tag).performTouchInput { click(center) }
                node(tag).performSemanticsAction(SemanticsActions.OnClick) { action ->
                    assertFalse(action())
                }
            }
            node("settings-field:展示名称").assertIsNotEnabled().assertEditableText("布局模型")
            assertEquals(beforeSaves + 1, saves)
            assertEquals(beforeDismissals, dismissals)
            assertEquals(0, deletions)
            node("settings-switch:支持视觉").assertIsNotEnabled().assertIsOff()
            node("catalog-model-dialog").assertExists()
            mainThread { saving = false; errorText = "模型未保存，请重试" }
            ui.onNodeWithText("模型未保存，请重试").assertExists()
            node("settings-field:展示名称").assertIsEnabled().assertEditableText("布局模型")
            node("dialog-confirm").assertIsEnabled().performClick()
            assertEquals(beforeSaves + 2, saves)
            assertFalse(checkNotNull(saved).vision)
            closeAfterSave()
        }
    }

    private fun requestDiscard() {
        node("dialog-cancel").assertContentDescriptionEquals("取消").performClick()
        ui.waitUntil(5_000) { ui.onAllNodesWithText("放弃本次编辑？").fetchSemanticsNodes().size == 1 }
        ui.onNodeWithText("放弃本次编辑？").assertIsDisplayed()
        node("catalog-model-dialog").assertDoesNotExist()
        awaitNodeTouchReady(node("dialog-confirm").assertTextEquals("放弃"))
    }

    fun testHeaderDeleteAndSaveRetainValidationAndDisabledGuards() {
        show(canDelete = false)
        open()
        val id = revealEditor("settings-field:Model ID").assertIsEnabled().assertEditableText("layout-model")
        ui.onNodeWithContentDescription("模型 ID 不可修改", useUnmergedTree = true).assertIsDisplayed()
        if (hasSetTextAction().matches(id.fetchSemanticsNode())) {
            id.performSemanticsAction(SemanticsActions.SetText) { assertFalse(it(AnnotatedString("changed"))) }
        }
        id.assertEditableText("layout-model")
        node("dialog-confirm").assertIsNotEnabled()
        revealEditor("settings-field:上下文窗口").performTextReplacement("invalid")
        node("dialog-confirm").assertIsNotEnabled()
        node("catalog-model-auto").assertDoesNotExist()
        revealEditor("settings-field:上下文窗口").performTextReplacement("")
        revealEditor("settings-field:上下文窗口").assertEditableText("")
        node("dialog-confirm").assertIsEnabled()
        mainThread { canSave = false }
        node("dialog-confirm").assertIsNotEnabled().performTouchInput { click(center) }
        node("dialog-cancel").assertIsEnabled()
        assertNull(saved)
        mainThread { canSave = true }
        node("dialog-confirm").assertIsEnabled().performClick()
        assertEquals(1, saves)
        assertEquals(CatalogModelEdit("layout-model", "布局模型"), saved)
        node("local-model-delete:layout-model").assertIsNotEnabled().performTouchInput { click(center) }
        assertEquals(0, deletions)
        revealEditor("settings-field:上下文窗口").performTextReplacement("16.384")
        mainThread { enabled = false }
        for (tag in listOf("settings-switch:支持视觉", "settings-switch:搜索工具"))
            revealEditor(tag).assertIsNotEnabled().performTouchInput { click(center) }
        revealEditor("settings-switch:支持视觉").assertIsOn()
        capabilitySwitch("settings-switch:搜索工具").assertIsOn()
        for (tag in listOf("dialog-confirm", "dialog-cancel", "local-model-delete:layout-model"))
            node(tag).assertIsNotEnabled().performTouchInput { click(center) }
        assertEquals(1, saves)
        assertEquals(0, deletions)
        assertEquals(0, dismissals)
        revealEditor("settings-field:上下文窗口").assertEditableText("16.384")
        mainThread { enabled = true }
        requestDiscard()
        node("dialog-cancel").performClick()
        awaitUniqueTag("catalog-model-editor")
        awaitDialogEnter(node("catalog-model-editor"))
        revealEditor("settings-field:上下文窗口").assertEditableText("16.384")
        assertEquals(0, dismissals)
        requestDiscard()
        node("dialog-confirm").performClick()
        ui.waitUntil(5_000) { dismissals == 1 }
        assertEquals(1, saves)
        show(canDelete = true)
        open()
        val delete = node("local-model-delete:layout-model")
        awaitNodeTouchReady(delete)
        delete.performTouchInput { click(Offset(width - 12f, center.y)) }
        ui.waitUntil(5_000) { deletions == 1 }
        assertEquals(1, saves)
        assertEquals(1, dismissals)
        node("dialog-cancel").performClick()
        show(isNew = true)
        open()
        node("settings-field:Model ID").assertIsEnabled().assert(hasSetTextAction())
        ui.onNodeWithContentDescription("模型 ID 不可修改", useUnmergedTree = true).assertDoesNotExist()
        node("catalog-model-auto").assertDoesNotExist()
        node("local-model-delete:layout-model").assertDoesNotExist()
        node("dialog-cancel").performClick()
        assertEquals(0, fixture.opens.get())
    }
}
