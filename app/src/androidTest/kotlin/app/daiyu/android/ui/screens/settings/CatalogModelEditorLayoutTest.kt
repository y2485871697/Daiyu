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
import androidx.compose.ui.test.*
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
    private var visible by mutableStateOf(false)
    private var enabled by mutableStateOf(true)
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
                            nativeSearchSupported = { nativeSupported }, isNew = isNew, enabled = enabled, canDelete = canDelete, saving = saving, errorText = errorText,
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
    }
    private fun revealEditor(tag: String): SemanticsNodeInteraction {
        node("catalog-model-editor").scrollToDescendant(hasTestTag(tag))
        return node(tag).assertIsDisplayed()
    }
    private fun assertFill(tag: String, expected: Color) {
        val pixels = (if (android.os.Build.VERSION.SDK_INT < 28) captureScreenNode(node(tag))
            else node(tag).captureToImage()).toPixelMap()
        for (x in listOf(pixels.width / 6, pixels.width * 5 / 6)) {
            val actual = pixels[x, pixels.height / 2]
            assertEquals("$tag red", expected.red, actual.red, .025f)
            assertEquals("$tag green", expected.green, actual.green, .025f)
            assertEquals("$tag blue", expected.blue, actual.blue, .025f)
        }
    }
    private fun capture(name: String) {
        val directory = File(checkNotNull(activity.getExternalFilesDir(null)), "settings-ui")
        check(directory.isDirectory || directory.mkdirs())
        File(directory, "$name.png").outputStream().use {
            check(captureScreenNode(node("catalog-model-dialog")).asAndroidBitmap()
                .compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
        }
    }

    fun testModelFieldTitlesArePlaceholdersAndDoNotFloatAfterTyping() {
        show(isNew = true, canDelete = false, initial = CatalogModelEdit("", "", ""))
        open()
        for ((label, value) in listOf("展示名称" to "新模型", "Model ID" to "placeholder-model", "上下文窗口" to "8.192")) {
            val field = revealEditor("settings-field:$label").assertContentDescriptionEquals(label)
            ui.onNodeWithText(label, useUnmergedTree = true).assertIsDisplayed()
            field.performClick()
            awaitVisualIdle()
            ui.onNodeWithText(label, useUnmergedTree = true).assertIsDisplayed()
            field.performTextReplacement(value)
            awaitVisualIdle()
            field.assertEditableText(value).assertContentDescriptionEquals(label)
            ui.onAllNodesWithText(label, useUnmergedTree = true).assertCountEquals(0)
            field.performTextReplacement("")
            awaitVisualIdle()
            ui.onNodeWithText(label, useUnmergedTree = true).assertIsDisplayed()
        }
        assertEquals(0, saves)
        assertEquals(0, fixture.opens.get())
    }

    fun testContextUnitToggleRescalesAndSavesExactTokensAcrossReopen() {
        for (dark in listOf(false, true)) {
            show(dark = dark, initial = CatalogModelEdit("layout-model", "布局模型", "131072"))
            open()
            revealEditor("settings-field:上下文窗口").assertEditableText("131.072")
            ui.onNodeWithText("该值用于会话裁剪和上下文预算。留空时使用远端或官方目录值。", useUnmergedTree = true).assertDoesNotExist()
            val unit = revealEditor("catalog-model-context-unit")
            unit.assertTextEquals("K").performClick().assertTextEquals("M")
            revealEditor("settings-field:上下文窗口").assertEditableText("0.131072")
            unit.performClick().assertTextEquals("K")
            val firstSave = saves + 1
            node("dialog-confirm").performClick()
            ui.waitUntil(5_000) { saves == firstSave }
            assertEquals("131072", checkNotNull(saved).contextWindow)
            node("dialog-cancel").performClick()
            show(dark = dark, initial = checkNotNull(saved))
            open()
            revealEditor("settings-field:上下文窗口").assertEditableText("131.072")
            ui.onNodeWithText("该值用于会话裁剪和上下文预算。留空时使用远端或官方目录值。", useUnmergedTree = true).assertDoesNotExist()
            revealEditor("catalog-model-context-unit").performClick()
            revealEditor("settings-field:上下文窗口").performTextReplacement("1.5")
            val secondSave = saves + 1
            node("dialog-confirm").performClick()
            ui.waitUntil(5_000) { saves == secondSave }
            assertEquals("1500000", checkNotNull(saved).contextWindow)
            node("dialog-cancel").performClick()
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
        revealEditor("catalog-model-context-unit").performClick().assertTextEquals("M")
        field.assertEditableText("")
        node("dialog-confirm").assertIsEnabled()
        for (invalid in listOf("2147.483648", "0.0000001", "-1")) {
            field.performTextReplacement(invalid)
            node("dialog-confirm").assertIsNotEnabled()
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
        assertEquals(2, saves)
        assertEquals(0, fixture.opens.get())
    }

    fun testThreeButtonsAndFieldsShareContentEdgesWithFixedFooter() {
        for (dark in listOf(false, true)) for (scale in listOf(1f, .8f)) {
            show(dark, scale, fontScale = 1.3f)
            open()
            awaitNodeWindowFocus(node("catalog-model-editor"))
            dismissIme()
            awaitVisualIdle()
            val footer = node("catalog-model-actions").fetchSemanticsNode().boundsInRoot
            val cancel = node("dialog-cancel").fetchSemanticsNode().boundsInRoot
            val save = node("dialog-confirm").fetchSemanticsNode().boundsInRoot
            assertEquals(cancel.width, save.width, 1f)
            assertEquals(cancel.top, save.top, 1f)
            assertEquals(cancel.bottom, save.bottom, 1f)
            assertTrue(save.left > cancel.right)
            for (tag in listOf("settings-field:展示名称", "settings-field:Model ID",
                "settings-field:上下文窗口", "catalog-model-capabilities",
                "local-model-delete:layout-model")) {
                val bounds = revealEditor(tag).fetchSemanticsNode().boundsInRoot
                assertEquals("$tag left", footer.left, bounds.left, 1f)
                assertEquals("$tag right", footer.right, bounds.right, 1f)
                assertTrue("$tag above footer", bounds.bottom <= footer.top + 1f)
                assertEquals(footer, node("catalog-model-actions").fetchSemanticsNode().boundsInRoot)
            }
            revealEditor("catalog-model-capabilities")
            val idField = node("settings-field:Model ID").getUnclippedBoundsInRoot()
            val contextField = node("settings-field:上下文窗口").getUnclippedBoundsInRoot()
            val capabilities = node("catalog-model-capabilities").getUnclippedBoundsInRoot()
            val fieldGap = contextField.top - idField.bottom
            val capabilityGap = capabilities.top - contextField.bottom
            assertTrue("context field must be separated from capabilities", capabilityGap.value > 0f)
            assertEquals("context-to-capabilities gap matches other fields",
                fieldGap.value, capabilityGap.value, 1f)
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
            awaitNodeWindowFocus(editor)
            dismissIme()
            awaitDialogEnter(editor)
            awaitDialogImeFrame(editor, visible = false)
            assertFill("dialog-confirm", primary)
            assertFill("dialog-cancel", palette.secondaryVariant)
            revealEditor("local-model-delete:layout-model")
            assertFill("local-model-delete:layout-model", Color(0xFF92454F))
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
            for ((title, on) in listOf("支持视觉" to true, "搜索工具" to false)) {
                val rowControl = revealEditor("settings-switch:$title")
                val control = capabilitySwitch("settings-switch:$title")
                if (on) control.assertIsOn() else control.assertIsOff()
                val row = rowControl.fetchSemanticsNode().boundsInRoot
                val label = ui.onNode(hasText(title) and hasAnyAncestor(hasTestTag("catalog-model-capabilities")),
                    useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
                assertEquals("$title vertical center", row.center.y, label.center.y, 1f)
                assertTrue("$title fits row", label.left >= row.left && label.right <= row.right)
            }
            capabilitySwitch("settings-switch:搜索工具").assertIsOff().performClick()
            capabilitySwitch("settings-switch:搜索工具").assertIsOn()
            revealEditor("settings-switch:支持视觉").performClick().assertIsOff()
            node("dialog-confirm").performClick()
            val configured = checkNotNull(saved)
            assertEquals(reasoning, configured.reasoning)
            assertFalse(configured.vision)
            assertTrue(configured.searchTools)
            node("dialog-cancel").performClick()
            show(dark = dark, fontScale = fontScale, initial = configured)
            open()
            node("settings-switch:支持推理").assertDoesNotExist()
            revealEditor("settings-switch:支持视觉").assertIsOff()
            capabilitySwitch("settings-switch:搜索工具").assertIsOn()
            node("dialog-cancel").performClick()
        }
        assertEquals(0, fixture.opens.get())
    }

    fun testSearchDisclosureIsSupportedOnlyAndIndependentFromMaster() {
        show(nativeSupported = true)
        open()
        revealEditor("settings-switch:搜索工具:toggle").assertIsOff()
        revealEditor("catalog-model-search-expand").performClick()
        revealEditor("settings-switch:原生搜索").assertExists()
        revealEditor("settings-switch:搜索工具").performTouchInput {
            click(androidx.compose.ui.geometry.Offset(width * .25f, centerY))
        }
        node("settings-switch:原生搜索").assertDoesNotExist()
        revealEditor("settings-switch:搜索工具").performClick()
        revealEditor("settings-switch:搜索工具:toggle").assertIsOff()
        revealEditor("settings-switch:原生搜索").assertIsOn().assertIsNotEnabled()
        revealEditor("settings-switch:搜索工具:toggle").performClick().assertIsOn()
        revealEditor("settings-switch:原生搜索").assertIsEnabled().performClick().assertIsOff()
        revealEditor("settings-switch:搜索工具:toggle").performClick().assertIsOff()
        revealEditor("settings-switch:原生搜索").assertIsOff().assertIsNotEnabled()
        node("dialog-confirm").performClick()
        val configured = checkNotNull(saved)
        assertFalse(configured.searchTools)
        assertFalse(configured.preferNativeSearch)
        node("dialog-cancel").performClick()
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
        node("dialog-confirm").performClick()
        val configured = checkNotNull(saved)
        assertTrue(configured.searchTools)
        assertFalse(configured.preferNativeSearch)
        node("dialog-cancel").performClick()
        show(nativeSupported = false, initial = configured)
        open()
        node("catalog-model-search-expand").assertDoesNotExist()
        assertEquals(0, fixture.opens.get())
    }

    fun testPendingSaveKeepsActionColorsAndBlocksInputUntilRetryOrClose() {
        for (dark in listOf(false, true)) {
            show(dark = dark, holdSave = true)
            open()
            awaitDialogEnter(node("catalog-model-editor"))
            val tags = listOf("dialog-cancel", "dialog-confirm")
            fun pixels(tag: String) = (if (android.os.Build.VERSION.SDK_INT < 28) captureScreenNode(node(tag))
                else node(tag).captureToImage()).toPixelMap()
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
                node(tag).performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick) { action ->
                    assertFalse(action())
                }
            }
            node("settings-field:展示名称").assertIsNotEnabled().assertEditableText("布局模型")
            assertEquals(beforeSaves + 1, saves)
            assertEquals(beforeDismissals, dismissals)
            node("catalog-model-dialog").assertExists()
            mainThread { saving = false; errorText = "模型未保存，请重试" }
            ui.onNodeWithText("模型未保存，请重试").assertExists()
            node("settings-field:展示名称").assertIsEnabled().assertEditableText("布局模型")
            node("dialog-confirm").assertIsEnabled().performClick()
            assertEquals(beforeSaves + 2, saves)
            mainThread { visible = false; saving = false }
            node("catalog-model-dialog").assertDoesNotExist()
        }
    }

    fun testFullWidthDeleteAndFooterRetainValidationAndDisabledGuards() {
        show(canDelete = false)
        open()
        node("settings-field:Model ID").assertIsNotEnabled()
        revealEditor("settings-field:上下文窗口").performTextReplacement("invalid")
        node("dialog-confirm").assertIsNotEnabled()
        node("catalog-model-auto").assertDoesNotExist()
        revealEditor("settings-field:上下文窗口").performTextReplacement("")
        revealEditor("settings-field:上下文窗口").assertEditableText("")
        assertNull(saved)
        node("dialog-confirm").performClick()
        assertEquals(1, saves)
        assertEquals(CatalogModelEdit("layout-model", "布局模型"), saved)
        revealEditor("local-model-delete:layout-model").assertIsNotEnabled()
        revealEditor("settings-field:上下文窗口").performTextReplacement("16.384")
        mainThread { enabled = false }
        for (tag in listOf("local-model-delete:layout-model", "settings-switch:支持视觉", "settings-switch:搜索工具"))
            revealEditor(tag).assertIsNotEnabled().performTouchInput { click(center) }
        revealEditor("settings-switch:支持视觉").assertIsOn()
        revealEditor("settings-switch:搜索工具").assertIsOff()
        for (tag in listOf("dialog-confirm", "dialog-cancel"))
            node(tag).assertIsNotEnabled().performTouchInput { click(center) }
        assertEquals(1, saves)
        assertEquals(0, deletions)
        assertEquals(0, dismissals)
        revealEditor("settings-field:上下文窗口").assertEditableText("16.384")
        mainThread { enabled = true }
        node("dialog-cancel").performClick()
        show(canDelete = true)
        open()
        revealEditor("local-model-delete:layout-model").performTouchInput { click(Offset(width - 12f, center.y)) }
        assertEquals(1, deletions)
        node("dialog-cancel").performClick()
        show(isNew = true)
        open()
        node("settings-field:Model ID").assertIsEnabled()
        node("catalog-model-auto").assertDoesNotExist()
        node("local-model-delete:layout-model").assertDoesNotExist()
        node("dialog-cancel").performClick()
        assertEquals(0, fixture.opens.get())
    }
}
