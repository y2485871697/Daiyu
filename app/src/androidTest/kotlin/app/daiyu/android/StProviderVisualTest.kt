package app.daiyu.android

import androidx.activity.compose.setContent
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.data.model.AppearanceThemeMode
import app.daiyu.android.model.catalog.CatalogModelEdit
import app.daiyu.android.stapi.StAccountInfo
import app.daiyu.android.ui.app.AgentAppTheme
import app.daiyu.android.ui.screens.chat.conversation.ChatModelPicker
import app.daiyu.android.ui.screens.chat.conversation.ChatModelPickerState
import app.daiyu.android.ui.screens.chat.conversation.ChatModelProviderUi
import app.daiyu.android.ui.screens.settings.CatalogModelEditorDialog
import app.daiyu.android.ui.screens.settings.ModelCatalogEntryUi
import app.daiyu.android.ui.screens.settings.StAccountSheet
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow

/** Render only deterministic fixture data; do not connect or read real account information. */
class StProviderVisualTest : WiredActivityTestCase() {
    override val requiresWindowDraw = true
    private val sample = StAccountInfo("pro", "1.25×", "官方直连", "¥2.50", "不限额")

    private fun capture(name: String, tag: String = "chat-selection-sheet") {
        awaitUniqueTag(tag)
        val image = captureScreenNode(node(tag)).asAndroidBitmap()
        val dir = File(checkNotNull(activity.getExternalFilesDir(null)), "visual-diagnostics")
        check(dir.isDirectory || dir.mkdirs())
        File(dir, "st-$name.png").outputStream().use {
            check(image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
        }
    }

    fun testTemplateRoundTripRetainsDirectoryAndFilter() {
        openProviderManagement()
        awaitVisualIdle()
        val original = node("provider-management").fetchSemanticsNode().id
        node("provider-library-add").performClick()
        awaitUniqueTag("provider-template-search")
        awaitVisualIdle()
        node("provider-template-search").performTextReplacement("123336")
        awaitUniqueTag("template:st")
        node("template:st").performClick()
        awaitUniqueTag("st-api-key")
        capture("connect-empty")
        node("st-connect").assertIsNotEnabled()
        node("st-api-key").performTextReplacement("PREVIEW-FORMAT")
        awaitVisualIdle()
        node("st-connect").assertIsEnabled()
        capture("connect")
        node("st-key-clear").performClick()
        awaitVisualIdle()
        node("st-connect").assertIsNotEnabled()
        node("provider-library").assertDoesNotExist()
        assertEquals(original, node("provider-management").fetchSemanticsNode().id)
        node("st-back-to-templates").performClick()
        awaitUniqueTag("provider-library")
        awaitVisualIdle()
        node("provider-template-search").assertTextContains("123336")
        node("template:st").assertExists()
        node("st-api-key").assertDoesNotExist()
        assertEquals(original, node("provider-management").fetchSemanticsNode().id)
        node("template:st").performClick()
        awaitUniqueTag("st-api-key")
        awaitVisualIdle()
        androidx.test.espresso.Espresso.pressBack()
        awaitUniqueTag("provider-library")
        awaitVisualIdle()
        node("st-api-key").assertDoesNotExist()
        assertEquals(original, node("provider-management").fetchSemanticsNode().id)
    }

    fun testIllustrationsAndNoRefreshButton() {
        mainThread {
            activity.setContent {
                AgentAppTheme(AppearanceSettings(themeMode = AppearanceThemeMode.LIGHT), true) {
                    StAccountSheet(sample, sample.group, "api.123336.xyz", true, {}, {})
                }
            }
        }
        awaitUniqueTag("st-scene-0")
        awaitVisualIdle()
        for (i in 0..5) node("st-scene-$i").assertIsDisplayed()
        node("st-scene-0").performClick()
        capture("account")
        node("st-scene-0").assertIsSelected()
        node("st-scene-5").performClick()
        awaitVisualIdle()
        node("st-scene-5").assertIsSelected()
        ui.onNodeWithContentDescription("刷新余额").assertDoesNotExist()
    }

    fun testEditorKeepsUpstreamInItsOwnSection() {
        mainThread {
            activity.setContent {
                AgentAppTheme(AppearanceSettings(themeMode = AppearanceThemeMode.LIGHT), true) {
                    CatalogModelEditorDialog(CatalogModelEdit("gpt-6.2-astra", "GPT-6.2 Astra", "1000000"),
                        isNew = false, enabled = true, onSave = {}, onDismiss = {}, showUpstreamFormat = true)
                }
            }
        }
        awaitUniqueTag("catalog-model-upstream-format")
        node("catalog-model-upstream-format").scrollToVisible()
        capture("editor", "catalog-model-dialog")
        ui.onNodeWithText("ST API 专属设置").assertIsDisplayed()
    }

    fun testPickerKeepsGroupSeparateFromProviderName() {
        val models = listOf(ModelCatalogEntryUi("gpt-6.2-astra"), ModelCatalogEntryUi("gpt-6.2-sol"))
        val provider = ChatModelProviderUi("st-visual", "ST API", models, stAccount = MutableStateFlow(sample))
        mainThread {
            activity.setContent {
                AgentAppTheme(AppearanceSettings(themeMode = AppearanceThemeMode.LIGHT), true) {
                    ChatModelPicker(ChatModelPickerState(models.first().id, models, providerId = provider.id,
                        providers = listOf(provider, ChatModelProviderUi("other", "OpenAI", models))), {}, {})
                }
            }
        }
        awaitUniqueTag("chat-selection-sheet")
        capture("picker")
        ui.onNodeWithTag("chat-model-provider-name:st-visual", useUnmergedTree = true).assertTextEquals("ST API")
        ui.onNodeWithTag("st-group:st-visual", useUnmergedTree = true).assertTextEquals("pro · 1.25×")
        ui.onNodeWithTag("st-group:other", useUnmergedTree = true).assertDoesNotExist()
    }
}
