package app.daiyu.android

import android.graphics.Bitmap
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import app.daiyu.android.appearance.IconAppearanceCoordinator
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.domain.appearance.IconNotificationPort
import app.daiyu.android.ui.app.AgentAppTheme
import app.daiyu.android.ui.navigation.PageBackGestureHost
import app.daiyu.android.ui.screens.settings.AppearanceSettingsScreen
import app.daiyu.android.ui.screens.settings.IconAppearanceEditor
import java.io.File
import org.junit.Rule
import org.junit.Test

/** No chat composition, no icon changes. Verify the actual list survives a nested visit. */
class AppearanceVisitRenderTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun returnToSameList() {
        val context = ui.activity.application
        check(context.packageName == "app.daiyu.android.synthetic")
        val run = requireNotNull(InstrumentationRegistry.getArguments().getString("sceneId"))
        require(run.matches(Regex("nav-[a-f0-9]{8}")))
        val out = File(checkNotNull(context.getExternalFilesDir("nav-scenes")), run)
        check(out.mkdir())
        val settings = AppearanceSettings()
        val icons = IconAppearanceCoordinator(context, IconNotificationPort { error("no writes") })
        ui.runOnUiThread { ui.activity.setContent {
            AgentAppTheme(settings, applyInterfaceScale = false) {
                Box(Modifier.fillMaxSize().testTag("fixture")) {
                    PageBackGestureHost("appearance", true, true, false,
                        dispatchBack = { ui.activity.onBackPressedDispatcher.onBackPressed() }) {
                        AppearanceSettingsScreen(settings, {}, {}, iconContent = { expanded, close ->
                            IconAppearanceEditor(icons, expanded, close)
                        })
                    }
                }
            }
        } }
        fun node(tag: String) = ui.onNodeWithTag(tag, useUnmergedTree = true)
        fun save(name: String) {
            ui.waitForIdle()
            val bitmap = node("fixture").captureToImage().asAndroidBitmap()
            File(out, "$name.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        }
        val parent = "page:外观与主题"
        val id = node(parent).assertIsDisplayed().fetchSemanticsNode().id
        save("before")
        ui.onNodeWithText("图标").performScrollTo().performClick()
        node("icon-appearance-editor").assertIsDisplayed()
        save("icons")
        node("icon-back").performClick()
        node("icon-appearance-editor").assertDoesNotExist()
        check(node(parent).assertIsDisplayed().fetchSemanticsNode().id == id)
        save("returned")
    }
}
