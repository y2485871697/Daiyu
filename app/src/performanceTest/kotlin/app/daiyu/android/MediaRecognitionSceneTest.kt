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
import app.daiyu.android.model.generation.*
import kotlinx.coroutines.runBlocking
import kotlin.random.Random
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.key
import app.daiyu.android.model.ProviderProtocol
import app.daiyu.android.storage.ConversationModelBinding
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
        val run = requireNotNull(args.getString("sceneId"))
        require(run.matches(Regex("[a-z0-9-]{8,50}")))
        val out = File(checkNotNull(app.getExternalFilesDir("media-scenes")),run)
        check(out.mkdir())
        val log = File(out,"progress.txt")
        check(!File(app.noBackupFilesDir, "fal_registry.bin").exists())
        val index = runBlocking { MediaRegistryStore.load(app) }
        val disk = runBlocking { RegistryCache().cached(app.noBackupFilesDir) }
        check(index.counts == disk?.counts)
        log.writeText("coldSync=${index.counts} disk=true\n")
        val modes = listOf("text-to-image","image-to-image","text-to-video","image-to-video")
        val mode = mutableStateOf(0)
        val random = Random(run.hashCode())
        val samples = modes.mapIndexed { i, name ->
            val ids = index.selectableIds(name).filter { it.matches(Regex("[a-zA-Z0-9][a-zA-Z0-9./_-]{1,130}")) }
            val video = name.endsWith("video")
            val hasImage = name.startsWith("image")
            log.appendText("$name selectable=${ids.size}\n")
            // Optional live regression for the reported relay spelling. Keep random coverage below.
            val reported = "minimax/h3/$name"
            if (video && reported in ids) {
                val relay = ModelSettings("https://relay.example.org/v1","Minmax-H3-0.8元/每次","",false,
                    generationOutput=CatalogOutput.VIDEO)
                val target = requireNotNull(MediaTarget.from(run,relay,hasImage))
                val hit = index.find(target)
                check(hit.id == reported && hit.fields != null && target.model == relay.model)
                log.appendText("$name priceExample=${hit.id} originalIdKept=true\n")
            }
            val candidates = ids.map { id ->
                val s = ModelSettings("https://relay.example.org/v1",id,"",false,
                    protocol=if (i%2 == 0) ProviderProtocol.RESPONSES else ProviderProtocol.CHAT_COMPLETIONS,
                    generationOutput=if (video) CatalogOutput.VIDEO else CatalogOutput.IMAGE)
                val t = requireNotNull(MediaTarget.from(run,s,hasImage))
                val fields = requireNotNull(index.find(t).fields)
                val a = fields.axes
                val choice = requireNotNull(fields.choice(a.ratios.firstOrNull(),a.resolutions.firstOrNull(),a.durations.firstOrNull()))
                MediaWirePlan.resolve(t, choice, s, null, MediaRegistryWire(fields,null)).newSend(s)
                s to a
            }
            val sample = if (i == 0) candidates.filter { (_,a) -> "竖版 9:16" in a.resolutions && a.resolutions.size <= 8 }
                .random(random).first
            else candidates.filter { (_,a) -> a.ratios.isNotEmpty() && a.resolutions.isNotEmpty() && a.resolutions.size <= 5 }
                .ifEmpty { candidates }.random(random).first
            val decorated = sample.copy(model="【官方】${sample.model}-0.8元/每次")
            val decoratedTarget = requireNotNull(MediaTarget.from(run,decorated,hasImage))
            check(index.find(decoratedTarget).id == sample.model)
            check(decoratedTarget.model == decorated.model)
            log.appendText("$name decoratedLookup=true originalIdKept=true\n")
            decorated
        }
        val st = ModelSettings("https://api.123336.xyz/v1", "happywan", "", false, generationOutput = CatalogOutput.VIDEO)
        val station = listOf(st, st.copy(model = "kling-4.5-preview"), st.copy(model = "seedance-2.5"),
            st.copy(model = StVideoApi.H3),
            st.copy(requestOptions = st.requestOptions.copy(customBody = """{"model":"other"}""")))
        val liveScene = mutableStateOf(false)
        val turn = "fixture-$run"
        StVideoTask(app.noBackupFilesDir, turn).apply {
            check(begin(ConversationModelBinding("fixture", "fixture-model"), st, MediaOption("16:9", "480p", 5)) == null)
            accepted("task_fixture")
        }
        val ref = AtomicReference<MediaParameterState?>()
        ui.runOnUiThread { ui.activity.setContent {
            val i = mode.value
            val settings = samples.getOrNull(i) ?: station[i - modes.size]
            val id = settings.model
            val selection = ChatGptSpeedSelection(ProviderEditorSlot(run,1L),EditingSettings(settings,false))
            key(i) {
            AgentAppTheme(AppearanceSettings(themeMode = AppearanceThemeMode.LIGHT),applyInterfaceScale = false) {
                val state = rememberMediaParameters(selection,run,1L,modes.getOrNull(i)?.startsWith("image") == true || i == 5,active=true)
                SideEffect { ref.set(state) }
                Box(Modifier.fillMaxSize().safeDrawingPadding().testTag("selection-scene")) {
                    val layer = mediaParameterLayer(run,state,{false},true)
                    ChatConversationLayers(header=null,messages={ _,_,source -> Box(Modifier.fillMaxSize().then(source.capture)) {
                        if (i == 4) StVideoTaskCard(turn, liveScene.value)
                    } },
                        floatingContent=layer?.takeIf { it.panel.expanded }?.floating,composer={ backdrop ->
                            ChatComposer(ComposerUi(modelLabel=id), ChatScreenActions(onOpenWorkspace={}),backdrop=backdrop,
                                mediaParameters=state,mediaLayer=layer)
                        })
                }
            }
            }
        } }
        fun save(name: String) {
            ui.waitForIdle()
            val picture = node("selection-scene").captureToImage().asAndroidBitmap()
            File(out,"$name.png").outputStream().use { check(picture.compress(Bitmap.CompressFormat.PNG,100,it)) }
        }
        modes.forEachIndexed { i,name ->
            ui.runOnIdle { mode.value = i }
            ui.waitUntil(30_000L) { ref.get()?.let { it.target.model == samples[i].model && !it.initialLoading } == true }
            val state = requireNotNull(ref.get())
            check(!state.ready && state.canChoose && state.error == null) { state.error.orEmpty() }
            log.appendText("$name id=${state.target.model}\n")
            save("$name-inline")
            node("media-parameter-summary").assertIsDisplayed().performClick()
            node("media-parameter-float").assertIsDisplayed()
            if (i == 0) {
                node("media-query-action").assertIsEnabled().performClick()
                ui.waitUntil(75_000L) { !state.querying }
                check(state.error == null) { state.error.orEmpty() }
                log.appendText("manualSync=true\n")
            }
            val caps = requireNotNull(state.caps)
            val axes = caps.parameters
            val ratio = axes.ratios.firstOrNull()
            val res = if (i == 0) "竖版 9:16" else axes.resolutions.firstOrNull()
            val duration = axes.durations.firstOrNull()
            ratio?.let { node("media-ratio:$it").assertIsDisplayed().performClick() }
            res?.let { node("media-resolution:$it").assertIsDisplayed().performClick() }
            if (state.target.video) {
                node("media-time-slider").assertExists()
                check(!state.ready)
                ui.onNodeWithContentDescription("延长时长").performClick()
            }
            ui.waitUntil(10_000L) { state.ready || state.blocked != null }
            check(state.ready && state.confirmed?.option == caps.choice(ratio,res,duration)) { state.blocked.orEmpty() }
            if (i == 0) {
                val selected = requireNotNull(state.confirmed)
                val hint = requireNotNull(selected.wire).label
                check("864×1536" in hint)
                ui.onNodeWithText(hint, useUnmergedTree = true).assertIsDisplayed()
                check(selected.option.resultWarning(2880,2880,null)?.contains("9:16") == true)
                check(selected.option.resultWarning(1080,1920,0) == null)
                log.appendText("portrait=9:16 canvas=864x1536 squareWarning=true proportionalWarning=false\n")
            }
            save("$name-chosen")
            log.appendText("$name chosen=${state.confirmed?.option?.summary}\n")
            ui.runOnIdle { state.choose(null,null,null); check(!state.ready) }
        }
        ui.runOnIdle { mode.value = 4 }
        ui.waitUntil(20_000L) { ref.get()?.let { it.target.model == st.model && !it.initialLoading } == true &&
            ui.onAllNodesWithTag("generated-video-card", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("继续查询原任务", useUnmergedTree = true).assertIsDisplayed()
        save("st-resume")
        try {
            for (percent in listOf(0, 36)) {
                ui.runOnIdle {
                    val now = System.currentTimeMillis()
                    val progress = StProgress(StVideoApi.State("in_progress", percent).label, now - 308000, now - 12000)
                    StChatVideo.live.value = StChatVideo.live.value + (turn to progress)
                    liveScene.value = true
                }
                ui.onNodeWithText(if (percent == 0) "正在生成" else "正在生成 · 36%", useUnmergedTree = true).assertIsDisplayed()
                ui.onNodeWithText("已等待", substring = true, useUnmergedTree = true).assertIsDisplayed()
                ui.onNodeWithText("0%", substring = true, useUnmergedTree = true).assertDoesNotExist()
                save("st-progress-$percent")
            }
            log.appendText("PROGRESS_OK hidden_zero=true actual=36 generation_posts=0\n")
        } finally {
            ui.runOnIdle { liveScene.value = false; StChatVideo.live.value = StChatVideo.live.value - turn }
        }
        node("media-parameter-summary").performClick()
        node("media-ratio:16:9").performClick()
        node("media-resolution:480p").performClick()
        ui.onNodeWithContentDescription("延长时长").performClick()
        ui.waitUntil(10_000L) { ref.get()?.ready == true }
        check(ref.get()?.confirmed?.option == MediaOption("16:9", "480p", 2))
        save("st-parameters")
        log.appendText("ST_VIDEO_OK model=happywan receipt=pending generation_posts=0\n")
        val otherChoices = listOf(MediaOption(MediaOption.FOLLOW_IMAGE, "480p", 3),
            MediaOption("9:16", "720p", 4), MediaOption("9:16", "模板固定", 20))
        otherChoices.forEachIndexed { offset, choice ->
            val entry = station[offset + 1]
            ui.runOnIdle { mode.value = 5 + offset }
            ui.waitUntil(20_000L) { ref.get()?.let { it.target.model == entry.model && !it.initialLoading } == true }
            val state = requireNotNull(ref.get())
            node("media-parameter-summary").assertIsDisplayed().performClick()
            node("media-ratio:${choice.ratio}").assertIsDisplayed().performClick()
            node("media-resolution:${choice.resolution}").assertIsDisplayed().performClick()
            ui.onNodeWithContentDescription("延长时长").performClick()
            ui.waitUntil(10_000L) { state.ready || state.blocked != null }
            check(state.ready && state.confirmed?.option == choice)
            save("st-" + listOf("kling", "seedance", "h3")[offset])
            log.appendText("ST_VIDEO_OK model=${entry.model} chosen=${choice.summary} generation_posts=0\n")
        }
        // An overridden model must leave the ST video guard visible, never become ordinary chat.
        ui.runOnIdle { mode.value = modes.size + station.lastIndex }
        ui.waitUntil(20_000L) { ref.get()?.let { it.target.model == st.model && !it.initialLoading } == true }
        val conflict = requireNotNull(ref.get())
        node("media-parameter-summary").assertIsDisplayed().performClick()
        node("media-ratio:16:9").performClick()
        node("media-resolution:480p").performClick()
        ui.onNodeWithContentDescription("延长时长").performClick()
        ui.waitUntil(10_000L) { conflict.ready || conflict.blocked != null }
        check(!conflict.ready && conflict.confirmed == null && conflict.blocked == MediaWirePlan.CONFLICT)
        ui.onNodeWithText(MediaWirePlan.CONFLICT, useUnmergedTree = true).assertIsDisplayed()
        save("st-conflict")
        log.appendText("ST_CONFLICT_OK override=blocked generation_posts=0\n")
        log.appendText("SCENE_OK modes=4 generation_posts=0\n")
    }
}
