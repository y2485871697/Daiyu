package app.daiyu.android.appearance

import android.content.Context
import android.content.ContextWrapper
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.daiyu.android.ComposeActivityTestCase
import app.daiyu.android.MainActivity
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.data.model.AppearanceThemeMode
import app.daiyu.android.domain.appearance.IconAppearance
import app.daiyu.android.domain.appearance.IconComponentSnapshot
import app.daiyu.android.domain.appearance.IconComponentState
import app.daiyu.android.domain.appearance.IconNotificationPort
import app.daiyu.android.domain.appearance.IconThemeMode
import app.daiyu.android.domain.appearance.LauncherComponentPort
import app.daiyu.android.domain.appearance.DaiyuIconCatalog
import app.daiyu.android.ui.app.AgentAppTheme
import app.daiyu.android.ui.screens.settings.AppearanceSettingsScreen
import app.daiyu.android.ui.screens.settings.IconAppearanceEditor
import java.util.UUID

/** Real inline editor and coordinator, isolated preferences and fake launcher writes. */
@Suppress("DEPRECATION")
class IconAppearanceScreenTest : ComposeActivityTestCase() {
    private lateinit var activity: MainActivity
    private lateinit var context: Context
    private lateinit var prefix: String
    private val page = "外观与主题"
    private val components = object : LauncherComponentPort {
        val states = mutableMapOf<String, IconComponentState>()
        var writes = 0
        var fail = false
        override fun validate(componentName: String) = Unit
        override fun snapshot(componentName: String): IconComponentSnapshot {
            val state = states[componentName] ?: IconComponentState.DEFAULT
            return IconComponentSnapshot(state, state == IconComponentState.ENABLED ||
                state == IconComponentState.DEFAULT &&
                componentName == DaiyuIconCatalog.defaultEntry.componentName(context.packageName))
        }
        override fun setState(componentName: String, state: IconComponentState) {
            check(!fail) { "injected launcher failure" }
            states[componentName] = state
            writes++
        }
    }

    override fun setUp() {
        super.setUp()
        prefix = "icon-screen-test-${UUID.randomUUID()}-"
        val base = instrumentation.targetContext
        context = object : ContextWrapper(base) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int) = base.getSharedPreferences(prefix + name, mode)
        }
        activity = startMain()
    }

    override fun tearDown() {
        try {
            mainThread { activity.finish() }
            val base = instrumentation.targetContext
            base.deleteSharedPreferences(prefix + "task17_icon_appearance")
            base.deleteSharedPreferences(prefix + "launcher_icon")
        } finally { super.tearDown() }
    }

    private fun coordinator() = IconAppearanceCoordinator(context, IconNotificationPort {}, components)

    private fun show(coordinator: IconAppearanceCoordinator, dark: Boolean = false, scale: Float = 1f, fontScale: Float = 1f) {
        mainThread {
            activity.setContent {
                AgentAppTheme(AppearanceSettings(themeMode = if (dark) AppearanceThemeMode.DARK else AppearanceThemeMode.LIGHT,
                    interfaceScale = scale), applyInterfaceScale = true) {
                    val density = LocalDensity.current
                    CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale)) {
                        key(coordinator) {
                            Box(Modifier.requiredWidth(320.dp).fillMaxHeight().testTag("icon-test-host")) {
                                AppearanceSettingsScreen(AppearanceSettings(), onChange = {},  onBack = {},
                                    iconContent = { expanded, close -> IconAppearanceEditor(coordinator, expanded, close) })
                            }
                        }
                    }
                }
            }
        }
        ui.waitForIdle()
        node("icon-appearance-editor").assertDoesNotExist()
        reveal("settings-row:图标", page).performClick()
        node("icon-appearance-editor").assertExists()
        node("page:应用图标").assertExists()
    }

    private fun swatch(id: String, index: Int) = node("icon-swatch:$id:$index").scrollToVisible()
    private fun custom() {
        node("icon-custom").scrollToVisible().performClick()
        awaitUniqueTag("icon-detail-sheet")
        node("page:应用图标").assertExists()
        node("page:自定义细节").assertDoesNotExist()
    }
    private fun detail(tag: String) = node(tag).scrollToVisible().performClick()
    private fun finish(tag: String) {
        node(tag).performClick()
        awaitVisualIdle()
    }
    private fun pick(phase: String, index: Int) {
        detail("phase-$phase")
        for (part in listOf("base", "ink")) {
            detail("pick-$part")
            awaitUniqueTag("color-preset:$index")
            detail("color-preset:$index")
            finish("color-apply")
        }
    }
    private fun back() = node("icon-back").performClick()
    private fun save() = node("icon-appearance-confirm").performClick()

    fun testOriginalPaletteAndBothPreviewsSaveOnlyAfterConfirmationAndReopenPersistentChoice() {
        val first = coordinator()
        mainThread { first.store.save(IconAppearance(themeMode = IconThemeMode.DARK)) }
        show(first)
        assertEquals(0, components.writes)
        node("icon-appearance-confirm").assertIsNotEnabled()
        custom()
        pick("light", 2)
        pick("dark", 3)
        finish("detail-done")
        swatch("style", 1).performClick()
        ui.waitForIdle()
        node("icon-preview:light").scrollToVisible().assertIsDisplayed()
        node("icon-preview:dark").scrollToVisible().assertIsDisplayed()
        assertEquals(IconAppearance(themeMode = IconThemeMode.DARK), first.store.load())
        assertEquals(0, components.writes)
        save()
        val saved = first.store.load()
        assertEquals(IconThemeMode.DARK, saved.themeMode)
        assertEquals(2, saved.lightPalette)
        assertEquals(3, saved.darkPalette)
        assertEquals(1, saved.style)
        assertEquals(saved.selectedIcon(false), first.store.current())
        assertTrue(components.writes > 0)
        node("icon-appearance-confirm").assertIsNotEnabled()
        val writes = components.writes
        val reopened = coordinator()
        show(reopened)
        swatch("style", 1).assertIsSelected()
        custom()
        ui.onNodeWithText("#148776").assertExists()
        detail("phase-dark")
        ui.onNodeWithText("#FFC273").assertExists()
        finish("detail-cancel")
        assertEquals(saved, reopened.store.load()); assertEquals(writes, components.writes)
    }

    fun testCollapseKeepsDraftWithoutSavingAndLeavingInvalidatesOldConfirmation() {
        val first = coordinator()
        show(first)
        swatch("style", 2).performClick()
        back()
        node("icon-appearance-editor").assertDoesNotExist()
        reveal("settings-row:图标", page).performClick()
        swatch("style", 2).assertIsSelected()
        val click = checkNotNull(node("icon-appearance-confirm").fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        mainThread { activity.setContent { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
            top.yukonga.miuix.kmp.basic.Text("已离开外观设置")
        } } }
        ui.waitForIdle()
        mainThread { click() }
        assertEquals(0, components.writes)
        assertEquals(IconAppearance(), first.store.load())
        show(first)
        swatch("style", 0).assertIsSelected()
        node("icon-appearance-confirm").assertIsNotEnabled()
        swatch("style", 1).performClick()
        node("icon-appearance-confirm").assertIsEnabled()
        mainThread { click() }
        assertEquals(0, components.writes)
        assertEquals(IconAppearance(), first.store.load())
        swatch("style", 1).assertIsSelected()
        node("icon-appearance-confirm").assertIsEnabled()
        save()
        assertEquals(1, first.store.load().style)
        assertTrue(components.writes > 0)
    }

    fun testPausedEditorRejectsRetainedConfirmationAndResumedEditorCanSave() {
        val coordinator = coordinator()
        show(coordinator)
        swatch("style", 2).performClick()
        val click = checkNotNull(node("icon-appearance-confirm").fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        realPauseResume(activity, atPause = { click(); Unit })
        assertEquals(0, components.writes)
        assertEquals(IconAppearance(), coordinator.store.load())
        save()
        assertEquals(2, coordinator.store.load().style)
        assertTrue(components.writes > 0)
    }

    fun testMalformedPreferencesCanBeRepairedOnlyByExplicitConfirmation() {
        context.getSharedPreferences("task17_icon_appearance", Context.MODE_PRIVATE)
            .edit().putString("icon_cat_color", "not-an-int").commit()
        val coordinator = coordinator()
        show(coordinator)
        assertEquals(0, components.writes)
        node("icon-appearance-error").assertExists()
        save()
        assertEquals(IconAppearance(), coordinator.store.load())
        assertEquals(DaiyuIconCatalog.defaultEntry, coordinator.store.current())
        assertTrue(components.writes > 0)
        node("icon-appearance-error").assertDoesNotExist()
    }

    fun testLauncherFailureKeepsChosenColorsAndAllowsExplicitRetry() {
        val coordinator = coordinator()
        show(coordinator)
        swatch("style", 1).performClick()
        mainThread { components.fail = true }
        save()
        node("icon-appearance-error").assertExists()
        node("icon-appearance-confirm").assertIsEnabled()
        swatch("style", 1).assertIsSelected()
        assertEquals(1, coordinator.store.load().style)
        mainThread { components.fail = false }
        save()
        node("icon-appearance-error").assertDoesNotExist()
        node("icon-appearance-confirm").assertIsNotEnabled()
        assertEquals(coordinator.store.load().selectedIcon(false), coordinator.store.current())
    }

    fun testDetailAndColorTransactionsSaveOnlyAfterOuterConfirmation() {
        val current = coordinator()
        show(current)
        custom()
        detail("pick-ink")
        node("color-hex").performTextReplacement("00")
        node("color-apply").assertIsNotEnabled()
        finish("color-cancel")
        ui.onNodeWithText("#795BDB").assertExists()
        detail("icon-dots")
        node("icon-dots").assertIsOff()
        detail("detail-reset")
        node("icon-dots").assertIsOn()
        detail("icon-dots")
        finish("detail-cancel")
        node("icon-appearance-confirm").assertIsNotEnabled()
        custom()
        detail("pick-ink")
        node("color-hex").performTextReplacement("#5948AD")
        finish("color-apply")
        node("icon-size").scrollToVisible().performSemanticsAction(SemanticsActions.SetProgress) { it(108f) }
        node("icon-angle").scrollToVisible().performSemanticsAction(SemanticsActions.SetProgress) { it(16f) }
        detail("icon-dots")
        finish("detail-done")
        assertEquals(IconAppearance(), current.store.load())
        assertEquals(0, components.writes)
        save()
        val applied = coordinator().store.load()
        assertEquals(0xff5948ad.toInt(), applied.colors(false).second)
        assertEquals(108, applied.design.scale)
        assertEquals(16, applied.design.angle)
        assertFalse(applied.design.dots)
        assertEquals(IconAppearance().colors(true), applied.colors(true))
        show(coordinator())
        custom()
        ui.onNodeWithText("#5948AD").assertExists()
        finish("detail-cancel")
    }

    fun testPaletteFitsNarrowWidthInBothThemesAndScalesWithLargeText() {
        for (dark in listOf(false, true)) for (scale in listOf(1f, .8f)) {
            show(coordinator(), dark = dark, scale = scale, fontScale = 1.3f)
            val host = node("icon-test-host").fetchSemanticsNode().boundsInRoot
            for (id in listOf("pair", "style")) {
                swatch(id, 0)
                val bounds = (0 until (if (id == "pair") 6 else 3)).map { node("icon-swatch:$id:$it").fetchSemanticsNode().boundsInRoot }
                bounds.forEach { assertTrue(it.width > 0 && it.left >= host.left - 1 && it.right <= host.right + 1) }
                bounds.zipWithNext().forEach { (left, right) -> assertTrue(left.right <= right.left + 1) }
            }
            custom()
            for (phase in listOf("phase-light", "phase-dark")) {
                detail(phase)
                detail("pick-base")
                val dialog = node("icon-color-dialog").fetchSemanticsNode().boundsInRoot
                val swatches = (0..5).map { node("color-preset:$it").scrollToVisible().fetchSemanticsNode().boundsInRoot }
                swatches.forEach { assertTrue(it.width > 0 && it.left >= dialog.left - 1 && it.right <= dialog.right + 1) }
                swatches.zipWithNext().forEach { (a, b) -> assertTrue(a.right <= b.left + 1) }
                finish("color-cancel")
            }
            node("detail-reset").scrollToVisible().assertIsDisplayed().assertHasClickAction()
            node("icon-system").assertDoesNotExist()
            ui.onNodeWithText("系统图标", substring = true).assertDoesNotExist()
            finish("detail-cancel")
            node("icon-appearance-confirm").assertIsDisplayed().assertIsNotEnabled()
        }
        assertEquals(0, components.writes)
    }
}
