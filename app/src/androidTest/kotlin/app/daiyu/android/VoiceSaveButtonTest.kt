package app.daiyu.android

import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.data.model.AppearanceThemeMode
import app.daiyu.android.ui.app.AgentAppTheme
import app.daiyu.android.ui.screens.assistants.assistantPreviewPalette
import kotlin.math.abs

/** Use the actual account editor with a local save sink, never the cloud project service. */
class VoiceSaveButtonTest : WiredActivityTestCase() {
    override val requiresWindowDraw = true
    private val key = mutableStateOf("synthetic-original")
    private val access = DoubaoAccessDraft("synthetic-original")
    private val busy = mutableStateOf(false)
    private val saves = mutableListOf<Triple<String, String, String>>()
    private var accent = Color.Unspecified

    private fun mount(dark: Boolean = false) {
        val appearance = AppearanceSettings(
            themeMode = if (dark) AppearanceThemeMode.DARK else AppearanceThemeMode.LIGHT)
        mainThread { activity.setContent {
            AgentAppTheme(appearance, applyInterfaceScale = false) {
                accent = if (dark) assistantPreviewPalette().accent else Color(0xFF71578D)
                DoubaoAccountForm(key.value, access,
                    enabled = !busy.value, current = { !busy.value }, busy = busy.value,
                    onBack = { error("Unexpected navigation") }, onEdit = { key.value = it },
                    onSave = { saves.add(Triple(key.value, access.ak, access.sk)) }, notices = {})
            }
        } }
        awaitUniqueTag("voice-account-save")
    }

    fun testToolbarCheckKeepsGeometryAndUsesThemeAccentOnlyForChanges() {
        for (dark in listOf(false, true)) {
            mainThread { key.value = "synthetic-original" }
            mount(dark)
            val save = node("voice-account-save").assertContentDescriptionEquals("保存")
                .assertWidthIsEqualTo(46.dp).assertHeightIsEqualTo(46.dp).assertIsNotEnabled()
            val bounds = save.fetchSemanticsNode().boundsInRoot
            fun hasAccent(): Boolean {
                val pixels = save.captureToImage().toPixelMap()
                for (y in 0 until pixels.height) for (x in 0 until pixels.width) {
                    val p = pixels[x, y]
                    if (abs(p.red - accent.red) < .03f && abs(p.green - accent.green) < .03f &&
                        abs(p.blue - accent.blue) < .03f) return true
                }
                return false
            }
            assertFalse(hasAccent())
            mainThread { key.value = "synthetic-replacement" }
            assertEquals(bounds, save.assertIsEnabled().fetchSemanticsNode().boundsInRoot)
            assertTrue(hasAccent())
        }
    }

    fun testCompactAndFormShareReplacementPairAndBusySaveRejectsRepeatTouches() {
        mount()
        val save = node("voice-account-save")
        save.assertIsNotEnabled().performTouchInput { click() }
        node("voice-account-compact").performClick()
        val pair = ui.onNode(hasText("AK / SK") and hasClickAction())
        pair.assertTextContains("未配置").assertTextContains("配置").performClick()
        for (label in listOf("AK", "SK")) {
            node("settings-field:$label").assertTextContains("")
                .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
        }
        reveal("settings-field:AK", "声音复刻账户").performTextReplacement("synthetic-ak")
        awaitImeFrame(node("settings-field:AK"), visible = true)
        reveal("voice-account-form", "声音复刻账户").performClick().assertIsSelected()
        reveal("settings-field:SK", "声音复刻账户").performTextReplacement("synthetic-sk")
        awaitImeFrame(node("settings-field:SK"), visible = true)
        reveal("voice-account-compact", "声音复刻账户").performClick().assertIsSelected()
        pair.assertTextContains("已修改")
        node("settings-field:AK").assertDoesNotExist()
        node("settings-field:SK").assertDoesNotExist()
        assertTrue(saves.isEmpty())
        save.assertIsEnabled().performClick()
        mainThread { busy.value = true }
        save.assertIsNotEnabled().performTouchInput { click() }
        ui.onNodeWithContentDescription("保存中").assertIsDisplayed()
        node("voice-account-form").assertIsNotEnabled()
        mainThread { busy.value = false }
        save.assertIsEnabled().assertContentDescriptionEquals("保存")
        assertEquals(listOf(Triple("synthetic-original", "synthetic-ak", "synthetic-sk")), saves)
        assertEquals(0, fixture.opens.get())
    }

    fun testSavedPairIsNotAReplacementAndCannotBeTransferredOrErasedByBlankInput() {
        val draft = DoubaoAccessDraft("original", "saved-ak", "saved-sk")
        assertFalse(draft.changed("original"))
        assertFalse(draft.valid("other"))
        draft.edit("original", secret = "new-sk")
        assertTrue(draft.valid("original"))
        assertTrue(draft.changed("original"))
        assertEquals("saved-ak", draft.ak)
        draft.edit("original", "", "")
        assertFalse(draft.valid("original"))
        draft.switchKey("other")
        assertTrue(draft.empty && draft.valid("other"))
        draft.switchKey("original")
        assertEquals("saved-ak", draft.ak)
        assertEquals("saved-sk", draft.sk)
        assertFalse(draft.changed("original"))
    }

    fun testReplacementRequiresConfirmationAndMissingKeyReopensSpeechEditor() {
        access.edit(key.value, "synthetic-ak", "synthetic-sk")
        mount()
        fun replace(label: String, value: String, title: String, confirm: Boolean) {
            reveal("settings-field:$label", "声音复刻账户").performTextReplacement(value)
            awaitUniqueTag("dialog-confirm")
            ui.onNodeWithText(title).assertIsDisplayed()
            node(if (confirm) "dialog-confirm" else "dialog-cancel").performClick()
            awaitNodeWindowFocus(node("voice-account-save"))
        }
        val changeId = "更改 AK 并清空待保存的 SK？"
        replace("AK", "synthetic-new", changeId, false)
        assertEquals("synthetic-ak", access.ak)
        assertEquals("synthetic-sk", access.sk)
        replace("AK", "synthetic-new", changeId, true)
        assertEquals("synthetic-new", access.ak)
        assertEquals("", access.sk)
        replace("声音复刻 API Key", "", "更改 API Key 并清空待保存的 AK、SK？", true)
        assertTrue(access.empty)
        assertEquals("", key.value)
        node("voice-account-compact").scrollToVisible().performClick().assertIsSelected()
        node("settings-field:声音复刻 API Key").assertDoesNotExist()
        ui.onNode(hasText("API Key") and hasClickAction()).assertTextContains("待填写")
        node("voice-account-save").assertIsEnabled().performClick()
        assertTrue("Save must validate the cleared key, not the original key", saves.isEmpty())
        awaitUniqueTag("settings-field:声音复刻 API Key")
        val speech = hasAnyAncestor(hasTestTag("voice-account-speech-card"))
        ui.onNodeWithText("请填写 API Key。").assertExists().assert(speech)
        node("settings-field:声音复刻 API Key").assert(speech).assertIsFocused()
        node("settings-field:AK").assertDoesNotExist()
        node("settings-field:SK").assertDoesNotExist()
        assertTrue(saves.isEmpty())
        assertEquals(0, fixture.opens.get())
    }
}
