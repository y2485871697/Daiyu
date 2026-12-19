package app.daiyu.android

import app.daiyu.android.model.catalog.CatalogOutput
import android.graphics.Bitmap
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.data.model.AppearanceThemeMode
import app.daiyu.android.model.generation.MediaTarget
import app.daiyu.android.storage.EditingSettings
import app.daiyu.android.storage.ModelSettings
import app.daiyu.android.storage.ProviderEditorSlot
import app.daiyu.android.ui.app.AgentAppTheme
import app.daiyu.android.ui.screens.chat.attachments.*
import app.daiyu.android.ui.screens.chat.conversation.*
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** Opt-in isolated device check. No configured provider, no real conversation or send action. */
class MediaRecognitionSceneTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private fun node(tag: String) = ui.onNodeWithTag(tag, useUnmergedTree = true)

    @Test fun selectedPublicModel() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("publicRead") == "yes")
        val app = ui.activity.application as ChatApplication
        check(app.packageName == "app.daiyu.android.synthetic")
        val id = requireNotNull(args.getString("publicModel"))
        require(id.matches(Regex("[a-zA-Z0-9][a-zA-Z0-9._-]{1,95}")))
        val run = requireNotNull(args.getString("sceneId"))
        require(run.matches(Regex("[a-z0-9-]{8,50}")))
        val out = File(checkNotNull(app.getExternalFilesDir("media-scenes")),run)
        check(out.mkdir())
        val output = CatalogOutput.valueOf(requireNotNull(args.getString("generationOutput")))
        val settings = ModelSettings("https://relay.example.org/v1",id,"",false, generationOutput=output)
        val selection = ChatGptSpeedSelection(ProviderEditorSlot(run,1L),EditingSettings(settings,false))
        check(settings.catalogOutput == null)
        val log = File(out,"progress.txt")
        log.writeText("local=${MediaTarget.from(run,settings,false)?.video} manual=$output\n")
        val ref = AtomicReference<MediaParameterState?>()
        ui.runOnUiThread { ui.activity.setContent {
            AgentAppTheme(AppearanceSettings(themeMode = AppearanceThemeMode.LIGHT),applyInterfaceScale = false) {
                val state = rememberMediaParameters(app.controller,selection,run,1L,false,active=true)
                SideEffect { ref.set(state) }
                Box(Modifier.fillMaxSize().safeDrawingPadding().testTag("selection-scene")) {
                    val layer = mediaParameterLayer(run,state,{false},true)
                    ChatConversationLayers(header=null,messages={ _,_,source -> Box(Modifier.fillMaxSize().then(source.capture)) },
                        floatingContent=layer?.takeIf { it.panel.expanded }?.floating,composer={ backdrop ->
                            ChatComposer(ComposerUi(modelLabel=id), ChatScreenActions(onOpenWorkspace={}),backdrop=backdrop,
                                mediaParameters=state,mediaLayer=layer)
                        })
                }
            }
        } }
        fun save(name: String) {
            ui.waitForIdle()
            val picture = node("selection-scene").captureToImage().asAndroidBitmap()
            File(out,"$name.png").outputStream().use { check(picture.compress(Bitmap.CompressFormat.PNG,100,it)) }
        }
        ui.waitUntil(30_000L) { ref.get()?.initialLoading == false }
        val state = requireNotNull(ref.get())
        check(state.target.model == id && !state.ready)
        log.appendText("kind=${state.title} table=${state.table} ready=${state.ready}\n")
        save("inline")
        node("media-parameter-summary").assertIsDisplayed().performClick()
        node("media-parameter-float").assertIsDisplayed()
        save("expanded")
        // Never allow a model-backed lookup, even on a previously used test device.
        check(state.table && state.agent == null && state.canChoose)
        node("media-query-action").assertIsDisplayed().performClick()
        ui.waitUntil(75_000L) { state.error != null || state.caps != null && !state.querying }
        save("options")
        check(state.error == null) { state.error.orEmpty() }
        val caps = requireNotNull(state.caps)
        val axes = caps.parameters
        log.appendText("$axes ready=${state.ready}\n")
        check(!state.ready && !caps.viewOnly)
        val res = axes.resolutions.first { caps.available(null,it,null) }
        val ratio = axes.ratios.firstOrNull { caps.available(it,res,null) }
        val duration = axes.durations.firstOrNull { caps.available(ratio,res,it) }
        node("media-resolution:$res").assertIsDisplayed().performClick()
        if (state.target.video) {
            node("media-time-slider").assertExists()
            check(!state.ready)
            ui.runOnIdle { state.choose(ratio,res,requireNotNull(duration)) }
        }
        ui.waitUntil(10_000L) { state.ready || state.blocked != null }
        check(state.ready && state.confirmed?.option == caps.choice(ratio,res,duration))
        save("chosen")
        ui.runOnIdle { state.choose(resolution=null); check(!state.ready) }
        log.appendText("SCENE_OK selected=true clearedReady=${state.ready}\n")
    }
}
