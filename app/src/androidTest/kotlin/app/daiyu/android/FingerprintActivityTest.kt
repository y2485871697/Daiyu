package app.daiyu.android

import android.graphics.Bitmap
import androidx.activity.compose.setContent
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.lifecycle.lifecycleScope
import androidx.test.espresso.Espresso
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.data.model.AppearanceThemeMode
import app.daiyu.android.model.catalog.*
import app.daiyu.android.ui.app.AgentAppTheme
import app.daiyu.android.ui.screens.settings.*
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

class FingerprintActivityTest : WiredActivityTestCase() {
    private fun capture(name: String) {
        ui.waitForIdle()
        val bitmap = instrumentation.uiAutomation.takeScreenshot()
        File(activity.filesDir, "fingerprint-$name.png").outputStream().use {
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
    }

    private fun modelFixture(): Pair<SettingsModelSource, SettingsModelChoice> {
        val catalog = fixture.settings.modelCatalogSnapshot()
        val other = CatalogModelParameters.newModel(RemoteModel("gpt-5.4"))
        assertEquals(CatalogCommitResult.COMMITTED, fixture.settings.modelCatalog.compareAndAppend(
            catalog.providerIdentity, catalog.revision, listOf(other)) { false })
        val source = SettingsModelSource(fixture.application, fixture.controller.providers)
        val item = source.choices(SettingsModelProtocols).single { it.selection.record.id == "gpt-5.4" }
        return source to item
    }

    fun testNativeSelectionKeepsSheetsOpen() {
        val (source, item) = modelFixture()
        mainThread {
            activity.setContent {
                AgentAppTheme(AppearanceSettings(themeMode = AppearanceThemeMode.LIGHT), true) {
                    DaiyuSettingsScreen(onBack = {}, onRoute = { error("expected local page") }, fingerprintSource = source)
                }
            }
        }
        reveal("settings-row:反代", "设置")
        capture("settings")
        reveal("settings-row:模型指纹检测", "设置").performClick()
        awaitUniqueTag("fingerprint-model")
        ui.waitUntil(40000) { ui.onAllNodesWithText("准备就绪").fetchSemanticsNodes().isNotEmpty() }
        fun labelStart(label: String) = ui.onNode(hasText(label) and
            hasAnyAncestor(hasTestTag("page:模型指纹检测")), useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot.left
        val optionStart = labelStart("思考深度")
        assertEquals("Empty model row aligned", optionStart, labelStart("选择模型"), 1f)
        node("fingerprint-model").performClick()
        val provider = "chat-model-provider:${item.provider.slotId}"
        awaitUniqueTag(provider)
        node(provider).performClick()
        val option = "chat-model-option:${item.provider.slotId}:gpt-5.4"
        awaitUniqueTag(option)
        node(option).performClick()
        awaitUniqueTag("chat-model-option:gpt-5.4")
        node("chat-model-option:gpt-5.4").assertIsSelected().performClick()
        node("chat-model-picker").assertIsDisplayed()
        capture("models")
        Espresso.pressBack()
        ui.onNodeWithText("并行采样").performClick().assertIsOn()
        assertEquals("Selected model row aligned", optionStart, labelStart(item.selection.record.displayName), 1f)
        // A centre tap on compact displays can hit the nested information button.
        val probe = ui.onNode(hasText("分词器探测") and isToggleable())
        probe.scrollToVisible().performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
        probe.assertIsOn()
        ui.waitForIdle()
        instrumentation.uiAutomation.waitForIdle(200, 5000)
        capture("home")
        probe.performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
        probe.assertIsOff()
        node("page:模型指纹检测").performScrollToIndex(0)
        ui.onNodeWithText("思考深度").performClick()
        awaitUniqueTag("thinking-depth-slider")
        node("thinking-depth-slider").performTouchInput { click(center.copy(x = width * .06f)) }
        node("thinking-depth-slider").performTouchInput { click(center) }
        ui.onNodeWithText("调整思考深度").assertIsDisplayed()
        node("subagent-thinking-value").assertTextEquals("中")
        capture("depth")
        Espresso.pressBack()
        ui.onNodeWithText("手动输入").performClick()
        ui.onNodeWithText("分析指纹").assertIsNotEnabled()
        capture("manual")
        reveal("fingerprint-answer-2", "模型指纹检测", "prompt-1").performTextReplacement(reference[1])
        dismissIme()
        ui.onNodeWithText("分析指纹").assertIsEnabled().performClick()
        ui.waitUntil(40000) { ui.onAllNodesWithText("检测结果").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("采纳 1 / 1 组").assertIsDisplayed()
        capture("result")
        assertEquals(0, fixture.opens.get())
    }

    fun testLibraryAndHistoryShowRealModelAndManualLabels() {
        val (source, item) = modelFixture()
        val panel = mutableStateOf(FingerprintPanel.LIBRARY)
        val engine = FingerprintEngine(activity, update = false)
        try {
            val state = runBlocking {
                withContext(Dispatchers.Main) {
                    val page = FingerprintUi(engine, source, activity.lifecycleScope)
                    page.initialize()
                    check(page.library.isNotEmpty())
                    // Rendering fixtures only: use one offline result and never start a provider call.
                    val entries = mapOf(2 to reference[2])
                    val result = engine.detect(entries, null)
                    for (choice in listOf(item, null)) {
                        val request = FingerprintRequest(choice, page.effort, false, false, listOf(2),
                            if (choice == null) entries else emptyMap())
                        page.history.add(FingerprintRecord(request, result))
                    }
                    page
                }
            }
            mainThread {
                activity.setContent {
                    AgentAppTheme(AppearanceSettings(themeMode = AppearanceThemeMode.LIGHT), true) {
                        key(panel.value) { FingerprintSheet(panel.value, state) {} }
                    }
                }
            }
            awaitDialogEnter(node("chat-selection-sheet"))
            ui.onNodeWithText(state.library.first(), useUnmergedTree = true).assertIsDisplayed()
            capture("library")
            mainThread { panel.value = FingerprintPanel.HISTORY }
            awaitDialogEnter(node("chat-selection-sheet"))
            ui.onNodeWithText(item.selection.record.displayName, useUnmergedTree = true).assertIsDisplayed()
            ui.onNodeWithText("手动输入", useUnmergedTree = true).assertIsDisplayed()
            capture("history")
            assertEquals(0, fixture.opens.get())
        } finally { mainThread { engine.close() } }
    }

    fun testBundledEngine() {
        runBlocking {
            withContext(Dispatchers.Main) {
                val engine = FingerprintEngine(activity, update = false)
                try {
                    assertTrue(engine.initialize().size > 1)
                    assertEquals(3, engine.challenges().distinct().size)
                    assertTrue(engine.detect(mapOf(1 to "2, 23"), null).ranking.isEmpty())
                    val partial = engine.detect(mapOf(2 to reference[2]), null)
                    assertEquals(1, partial.accepted)
                    assertTrue(partial.ranking.first().second.isNaN())
                    val full = engine.detect(reference.withIndex().associate { it.index to it.value }, null)
                    assertEquals(3, full.accepted)
                    assertTrue(full.ranking.isNotEmpty())
                    assertEquals("未返回输入用量", engine.probe("fixture") { null })
                } finally { engine.close() }
            }
        }
    }

    // Numeric reference answers only. Ikaleio/dubias, MIT, see assets/fingerprint/LICENSE.txt.
    private val reference = listOf(
        "47,203,12,289,156,84,231,19,312,105,248,73,167,326,41,198,82,264,137,355,29,214,91,172,303,118,256,68,185,339,34,227,142,301,77,210,163,49,274,120,8,195,337,61,235,89,152,316,26,178,98,270,145,313,55,222,176,104,281,38,244,129,352,67,189,131,298,51,269,206,86,320,16,273,139,99,347,44,217,170,304,72,328,123,57,242,191,365,79,151,224,102,288,62,241,168,113,294,35,247,154,318,21,309,96,259,140,181,76,333,27,201,134,324,54,266,111,194,353,88,264,175,60,237,122,290,69,251,159,309,37,212,197,83,327,50,229,142,268,108,295,46,222,136,351,65,278,119,292,30,244,173,101,331,42,258,127,205,87,315,23,310,148,276,64,186,335,33,219,161,298,78,250,138,314,53,225,109,274,72,344,18,262,94,322,124,199,365,39,267,151,297,85,235,170,117,289,22,204,177,63,328,40,255,143,300,69,216,134,279,98,352,45,271,158,307,11,232,186,103,337,56,245,128,293,74,182,115,355,20,266,141,310,81,258,166,321,28,201,193,75,348,52,238,165,304,36,223",
        "47,289,156,312,93,201,328,64,271,18,339,102,245,167,291,52,213,344,79,126,298,41,178,315,88,267,139,223,352,73,194,119,304,31,256,142,209,76,333,165,281,98,51,229,346,137,284,69,248,175,320,112,39,261,191,353,82,216,143,307,234,57,301,168,89,250,122,277,36,199,325,147,264,109,292,60,226,151,83,318,241,173,103,335,74,217,298,129,258,44,185,321,77,266,139,212,349,96,53,280,163,231,108,67,289,154,345,91,219,132,302,37,252,178,84,315,247,170,106,290,61,227,144,269,38,200,323,87,153,268,72,214,342,118,281,46,95,229,166,304,79,262,189,63,297,130,248,175,43,220,338,99,54,282,159,236,113,326,81,194,310,69,251,137,286,56,224,162,308,89,141,265,115,345,41,201,322,76,233,148,287,102,38,270,180,97,52,218,151,319,74,257,127,303,61,207,169,330,85,242,111,276,45,260,128,293,66,185,239,104,328,77,213,354,140,269,92,229,59,178,306,83,249,33,198,312",
        "47,203,89,312,156,28,341,95,267,134,19,298,73,188,251,12,167,334,44,209,121,286,55,172,9,315,238,66,148,291,103,227,76,1,194,35,257,118,352,82,201,142,268,21,87,333,176,64,245,114,38,296,159,220,7,274,50,137,308,92,180,25,261,130,43,355,211,68,169,97,16,239,110,275,58,191,77,347,13,232,99,140,270,51,184,61,305,128,222,41,162,39,287,105,198,27,256,72,144,318,84,3,217,145,278,32,247,119,337,173,208,46,263,85,101,6,330,186,53,265,124,214,67,94,237,147,22,281,74,310,132,18,289,157,36,242,90,175,29,251,108,193,63,350,116,344,44,200,125,269,86,20,245,170,62,104,296,153,234,41,11,177,300,135,219,75,30,248,122,354,91,165,215,68,55,139,283,112,189,23,336,70,252,140,8,224,182,60,195,33,276,151,311,98,17,264,129,79,206,38,163,293,115,272,51,180,24,109,349,142,52,221,88,314"
    )
}
