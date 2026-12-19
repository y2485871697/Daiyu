package app.daiyu.android

import android.graphics.Bitmap
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.data.model.AppearanceThemeMode
import app.daiyu.android.media.ImageAttachment
import app.daiyu.android.media.ImageAttachmentOwner
import app.daiyu.android.model.generation.*
import app.daiyu.android.storage.ModelSettings
import app.daiyu.android.ui.app.AgentAppTheme
import app.daiyu.android.ui.components.subagent.SubAgentModelGroupUi
import app.daiyu.android.ui.components.subagent.SubAgentModelOptionUi
import app.daiyu.android.ui.components.subagent.SubAgentModelPickerUiState
import app.daiyu.android.ui.screens.chat.attachments.*
import app.daiyu.android.ui.screens.chat.conversation.*
import java.io.File
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test

/** Isolated Release only. Capture our own Compose subtree, never the display or the app's chat data. */
@OptIn(ExperimentalTestApi::class)
class MediaParameterRenderTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>(effectContext = object : androidx.compose.ui.MotionDurationScale {
        override val scaleFactor = 1f
    })
    private fun node(tag: String) = ui.onNodeWithTag(tag, useUnmergedTree = true)
    private val ratios = listOf("9:16", "16:9", "4:3", "3:4", "1:1", "13:8")

    // A presentation fixture only. No test hook or fake model ships in main, and no send permit is created.
    @Suppress("UNCHECKED_CAST")
    private fun MediaParameterState.seed(name: String, value: Any) {
        val field = javaClass.getDeclaredField("$name\$delegate").apply { isAccessible = true }
        (field.get(this) as MutableState<Any?>).value = value
    }

    @Test fun parameterScenes() = renderScenes(motionOnly = false)
    @Test fun shadowFrames() = renderScenes(motionOnly = true)

    private fun renderScenes(motionOnly: Boolean) {
        val context = ui.activity.application as ChatApplication
        check(context.packageName == "app.daiyu.android.synthetic")
        val run = requireNotNull(InstrumentationRegistry.getArguments().getString("sceneId"))
        require(run.matches(Regex("[a-z0-9-]{8,50}")))
        val out = File(checkNotNull(context.getExternalFilesDir("media-scenes")), if (motionOnly) "$run-shadows" else run)
        check(out.mkdir())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val lookup = SubAgentModelOptionUi("reader", "local", "Northwind Reader Extended 2026 Pro", false, false)
        var previews = 0
        fun scene(video: Boolean, follow: Boolean = false): MediaParameterState {
            val model = if (video) "Vela Motion Studio" else "Vela Still Studio"
            val target = MediaTarget(model, "example.org", "responses", video, follow, "$run-$video-$follow")
            val state = MediaParameterState(target, context.controller, scope, context,
                ModelSettings("https://example.org", model, "", false))
            val options = JSONArray()
            val aspects = if (follow) listOf(MediaOption.FOLLOW_IMAGE) else ratios
            for (ratio in aspects) for (size in listOf("480p", "720p", "1080p")) {
                for (duration in if (video) listOf(3, 5, 8, 13) else listOf(null)) {
                    options.put(MediaOption(ratio, size, duration).encode())
                }
            }
            val doc = JSONObject().put("source", "https://example.org/visual").put("options", options)
            state.seed("caps", MediaCapabilities.parse(doc.toString(), target))
            state.seed("initialLoading", false)
            state.seed("ratio", aspects.first())
            state.seed("resolution", "720p")
            if (video) state.seed("duration", 8)
            val group = SubAgentModelGroupUi(lookup.providerId, "Local", listOf(lookup))
            runBlocking { state.picker.refresh(open = false) { SubAgentModelPickerUiState(listOf(group), lookup) } }
            if (follow) {
                val owner = ImageAttachmentOwner(run, "draft")
                val key = ImageAttachmentItemKey(ImageAttachmentDraft(owner, 1L), run, "fixture")
                val image = ImageAttachment(owner, "fixture", "image/png", 128, "0".repeat(64), 80, 60)
                val pixels = IntArray(4800) { i -> if (i / 80 < 36 - i % 80 / 4) 0xfffbb284.toInt() else 0xff326e72.toInt() }
                val photo = Bitmap.createBitmap(pixels, 80, 60, Bitmap.Config.ARGB_8888).asImageBitmap()
                state.reference = MediaReference(ImageAttachmentItem.Ready(key, image), { _, _ -> photo }) { previews++ }
            }
            check(!state.ready)
            return state
        }
        fun save(name: String) {
            ui.waitForIdle()
            val bitmap = node("scene").captureToImage().asAndroidBitmap()
            File(out, "$name.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        }
        try {
            var current by mutableStateOf(ui.runOnUiThread { scene(true) })
            var width by mutableStateOf(360)
            var scale by mutableStateOf(1f)
            var dark by mutableStateOf(false)
            var workspace = 0
            ui.runOnUiThread { ui.activity.setContent {
                AgentAppTheme(AppearanceSettings(themeMode = if (dark) AppearanceThemeMode.DARK else AppearanceThemeMode.LIGHT),
                    applyInterfaceScale = false) {
                    CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, scale)) {
                        Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.BottomCenter) {
                            Box(Modifier.width(width.dp).heightIn(max = 640.dp).testTag("scene")
                                .background(Color(if (dark) 0xff101218 else 0xfffaf9fc))) {
                                val state = current
                                val layer = mediaParameterLayer(state.target.cacheKey, state, { false }, true)
                                ChatConversationLayers(header = null, messages = { _, _, source -> Box(Modifier.fillMaxSize().then(source.capture)) },
                                    floatingContent = layer?.takeIf { it.panel.expanded }?.floating, composer = { backdrop ->
                                        ChatComposer(ComposerUi(modelLabel = state.target.model),
                                            ChatScreenActions(onOpenWorkspace = { workspace++ }), backdrop = backdrop,
                                            mediaParameters = state, mediaLayer = layer)
                                    })
                            }
                        }
                    }
                }
            } }
            val bar = "media-parameter-summary"
            val panel = "media-parameter-float"
            ui.waitForIdle()
            node(bar).assertIsDisplayed()
            node("media-query-action").assertIsDisplayed()
            node("media-query-name").assertDoesNotExist()
            if (motionOnly) {
                // The margins belong to the scene, not the card. Capture them too, since an
                // alpha-clipped shadow is invisible in screenshots of just the window node.
                val clock = ui.mainClock
                fun frames(tag: String, prefix: String, vararg times: Int) {
                    val button = node(tag).assertIsDisplayed()
                    clock.autoAdvance = false
                    try {
                        button.performClick()
                        val start = clock.currentTime
                        for (ms in times) {
                            clock.advanceTimeBy(start + ms - clock.currentTime)
                            save("$prefix-${clock.currentTime - start}")
                        }
                    } finally { clock.autoAdvance = true }
                    ui.waitForIdle()
                }
                save("base")
                frames(bar, "open", 80, 144, 208, 288, 384)
                node(panel).assertIsDisplayed()
                frames("media-parameter-fold", "close", 48, 96, 144, 192, 256)
                node(bar).assertIsDisplayed()
                node(panel).assertDoesNotExist()
                node(bar).performClick()
                frames("media-parameter-collapse", "mini", 80, 144, 240, 368)
                frames("media-parameter-mini", "restore", 80, 160, 288, 496)
                node(panel).assertIsDisplayed()
                ui.runOnIdle { dark = true }
                frames("media-parameter-fold", "dark", 80, 144, 256)
                node(bar).assertIsDisplayed()
                ui.runOnIdle { check(!current.expanded && !current.closing && !current.ready && workspace == 0) }
                return
            }
            node("media-parameter-bar").assertHeightIsEqualTo(40.dp)
            save("01-inline")
            node(bar).performClick()
            node(panel).assertIsDisplayed()
            node("media-time-slider").assertIsDisplayed()
            node("media-query-name").assertIsDisplayed()
            save("02-video")
            node("media-ratios-all").performClick()
            node("media-ratio:13:8").assertIsDisplayed()
            save("03-all")
            node("media-parameter-fold").performClick()
            ui.runOnIdle { width = 320 }
            save("04-inline-narrow")
            val start = node(bar).fetchSemanticsNode().boundsInRoot.center - node("scene").fetchSemanticsNode().boundsInRoot.topLeft
            val pixelsPerDp = ui.density.density
            node("scene").performTouchInput { down(start); moveTo(start - Offset(0f, 64f * pixelsPerDp), 80) }
            node(panel).assertIsDisplayed()
            val before = node(panel).fetchSemanticsNode().boundsInRoot.bottom
            node("scene").performTouchInput { moveTo(start - Offset(0f, 115f * pixelsPerDp), 64) }
            save("05-dragging")
            val during = node(panel).fetchSemanticsNode().boundsInRoot.bottom
            node("scene").performTouchInput { up() }
            val after = node(panel).fetchSemanticsNode().boundsInRoot.bottom
            check(before - during > 20 * pixelsPerDp && kotlin.math.abs(after - during) < 2 * pixelsPerDp) { "drag: $before $during $after" }
            check(workspace == 0)
            node("media-parameter-handle").performClick()
            val row = ratios.take(5).map { node("media-ratio:$it").assertIsDisplayed().fetchSemanticsNode().boundsInRoot }
            check(row.all { it.top == row.first().top } && row.zipWithNext().all { (left, right) -> left.right <= right.left })
            save("05-narrow-rest")
            ui.runOnIdle { dark = true; scale = 1.45f }
            save("06-large-dark")
            node("media-query-action").assertIsDisplayed()
            node("media-parameter-fold").performClick()
            ui.runOnIdle { current = scene(false); scale = 1f; width = 360; dark = false }
            node(bar).performClick()
            node(panel).assertIsDisplayed()
            node("media-time-slider").assertDoesNotExist()
            save("07-image")
            ui.runOnIdle { current = scene(true, true) }
            node(bar).performClick()
            ui.waitUntil(5000) { ui.onAllNodesWithTag("media-reference-photo", true).fetchSemanticsNodes().isNotEmpty() }
            save("08-reference")
            node("media-reference-photo").performTouchInput { click() }
            ui.runOnIdle { check(previews == 1 && !current.ready) }
            node("media-parameter-collapse").performClick()
            node("media-parameter-mini").assertIsDisplayed().performClick()
            node(panel).assertIsDisplayed()
            node("media-parameter-fold").performClick()
            node(bar).performTouchInput { down(center); moveBy(Offset(0f, -72f * pixelsPerDp)); cancel() }
            node(bar).assertIsDisplayed()
            ui.runOnIdle { check(workspace == 0 && current.lift == null && !current.expanded) }
            File(out, "measures.txt").writeText("density=$pixelsPerDp, dragBefore=$before, dragDuring=$during, released=$after, ratioRects=$row")
        } finally { scope.cancel() }
    }
}
