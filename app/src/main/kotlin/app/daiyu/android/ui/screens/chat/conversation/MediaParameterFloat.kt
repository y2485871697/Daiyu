package app.daiyu.android.ui.screens.chat.conversation

import android.content.Context
import androidx.compose.runtime.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntSize
import app.daiyu.android.ChatGptSpeedSelection
import app.daiyu.android.model.generation.*
import kotlinx.coroutines.*
import org.json.JSONObject

@Stable
internal class MediaParameterState(val target: MediaTarget,
    private val scope: CoroutineScope, context: Context,
    private val connection: app.daiyu.android.storage.ModelSettings) {
    private val stVideo = target.video && StVideoSpec.applies(connection) && StVideoSpec.hasManualOptions(target.model)
    private var registry: RegistryFields? = null
    var checking by mutableStateOf(false)
        private set
    var blocked by mutableStateOf<String?>(null)
        private set
    private val app = context.applicationContext
    private val prefs by lazy { context.getSharedPreferences("chat-media-options-v1", Context.MODE_PRIVATE) }
    private val key = "registry-v1:${target.cacheKey}"
    var caps by mutableStateOf<MediaCapabilities?>(null)
        private set
    var initialLoading by mutableStateOf(true)
        private set
    var querying by mutableStateOf(false)
        private set
    var lift by mutableStateOf<MediaLift?>(null)
    var reference by mutableStateOf<MediaReference?>(null)
    var expanded by mutableStateOf(false)
    var minimized by mutableStateOf(false)
    // Position is measured from the bottom-left of the usable message viewport.
    var displacement by mutableStateOf<Offset?>(null)
    var iconDisplacement by mutableStateOf<Offset?>(null)
    // Keep ownership until the last frame; do not insert the inline row under a fading window.
    var closing by mutableStateOf(false)
        private set
    fun fold() {
        if (expanded) closing = true
    }
    fun finishFold() { lift = null; closing = false; expanded = false; minimized = false }
    var refreshed by mutableStateOf(false)
        private set
    private var feedback: Job? = null
    var error by mutableStateOf<String?>(null)
        private set
    private var prior: MediaOption? = null
    var confirmed by mutableStateOf<MediaSelection?>(null)
        private set
    var ratio by mutableStateOf<String?>(null)
        private set
    var resolution by mutableStateOf<String?>(null)
        private set
    var duration by mutableStateOf<Int?>(null)
        private set
    private var job: Job? = null
    private var validation: Job? = null
    val ready get() = !initialLoading && !checking && !querying && confirmed?.wire != null
    val choice get() = caps?.choice(ratio, resolution, duration)
    val title get() = if (target.video) "视频" else "图片"

    val canChoose get() = !checking && !initialLoading && !querying

    suspend fun load() {
        try {
            val saved = withContext(Dispatchers.IO) {
                runCatching { prefs.getString("last:$key", null)?.let { JSONObject(it) } }.getOrNull()
            }
            if (stVideo) {
                acceptVideo(saved)
                return
            }
            val local = MediaRegistryStore.cached(app)
            if (local != null) {
                runCatching { acceptIndex(local, saved) }
                initialLoading = false
            }
            val current = MediaRegistryStore.load(app)
            currentCoroutineContext().ensureActive()
            if (current !== local || registry == null) acceptIndex(current, saved)
        } catch (cancel: CancellationException) { throw cancel }
        catch (failure: MediaLookupFailure) { error = failure.message }
        catch (_: Exception) { error = "读取生成参数失败，请重新同步" }
        finally { initialLoading = false }
    }

    fun lookup() {
        if (!canChoose) return
        feedback?.cancel()
        refreshed = false
        error = null
        querying = true
        job = scope.launch {
            try {
                if (stVideo) acceptVideo(null) else {
                    val index = MediaRegistryStore.load(app, force = true)
                    ensureActive()
                    acceptIndex(index, null)
                }
                refreshed = true
                feedback = scope.launch { delay(950); refreshed = false }
            } catch (cancel: CancellationException) { throw cancel }
            catch (failure: MediaLookupFailure) { error = failure.message }
            catch (_: Exception) { error = "同步失败，请稍后重试" }
            finally { querying = false }
        }
    }

    private fun unavailable(failure: MediaLookupFailure) {
        error = failure.message
        choose(null, null, null)
        registry = null
        caps = null
    }

    private fun acceptVideo(saved: JSONObject?) {
        val data = StVideoSpec.capabilities(target)
        val option = choice ?: saved?.let {
            data.choice(it.opt("ratio") as? String, it.opt("resolution") as? String, it.opt("duration") as? Int)
        }
        caps = data
        error = null
        if (option != null) choose(option.ratio, option.resolution, option.duration)
        else choose()
    }

    private fun acceptIndex(index: MediaRegistryIndex, saved: JSONObject?) {
        val fields = try {
            index.find(target).fields ?: throw MediaLookupFailure("该模式没有可确认的画幅、尺寸或时长选项")
        } catch (failure: MediaLookupFailure) {
            unavailable(failure)
            throw failure
        }
        val data = MediaCapabilities.fromRegistry(fields)
        // Restore values only by selecting them again from the newly validated inventory.
        val previous = if (registry != null) choice else saved?.let {
            fields.choice(it.opt("ratio") as? String, it.opt("resolution") as? String, it.opt("duration") as? Int)
        }
        val keepPartial = registry != null && data.available(ratio, resolution, duration)
        registry = fields
        caps = data
        error = null
        val option = previous?.takeIf { it in data }
        if (option == null && keepPartial) choose() else choose(option?.ratio?.ifEmpty { null },
            option?.resolution?.ifEmpty { null }, option?.duration)
    }
    fun cancel() { if (querying) job?.cancel() }

    /** Local wire preflight only. Invalidate the old permit synchronously, including during a slider drag. */
    fun choose(ratio: String? = this.ratio, resolution: String? = this.resolution, duration: Int? = this.duration) {
        validation?.cancel()
        confirmed = null
        blocked = null
        checking = false
        this.ratio = ratio
        this.resolution = resolution
        this.duration = duration
        val option = choice ?: return
        val fields = registry
        if (fields == null && !stVideo) return
        checking = true
        validation = scope.launch {
            try {
                val plan = withContext(Dispatchers.Default) {
                    MediaWirePlan.resolve(target, option, connection, null,
                        fields?.let { MediaRegistryWire(it, MediaServiceFields.lookup(connection)) })
                }
                ensureActive()
                confirmed = MediaSelection(target, option, plan)
                if (prior != option) {
                    prior = option
                    prefs.edit().putString("last:$key", option.encode().toString()).apply()
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: MediaConfigurationConflict) { if (isActive) blocked = MediaWirePlan.CONFLICT }
            catch (_: Exception) { if (isActive) blocked = MediaWirePlan.UNAVAILABLE }
            finally { if (isActive) checking = false }
        }
    }
}

@Composable
internal fun rememberMediaParameters(model: ChatGptSpeedSelection?,
    owner: String?, visit: Long, hasImage: Boolean, active: Boolean): MediaParameterState? {
    val selected = model ?: return null
    val settings = selected.editing.settings
    val slot = selected.editor.slotId
    val target = remember(slot, settings, hasImage) { MediaTarget.from(slot, settings, hasImage) } ?: return null
    return key(target, settings, owner, visit) {
        val app = LocalContext.current.applicationContext
        val scope = rememberCoroutineScope()
        val state = remember { MediaParameterState(target, scope, app, settings) }
        LaunchedEffect(state, active) { if (active) state.load() }
        state
    }
}

/** Drag in screen coordinates. Shrinking the viewport clamps placement, not the remembered location. */
internal fun mediaPanelPosition(shift: Offset, area: IntSize, panel: IntSize): Offset = Offset(
    shift.x.coerceIn(0f, (area.width - panel.width).coerceAtLeast(0).toFloat()),
    shift.y.coerceIn((panel.height - area.height).coerceAtMost(0).toFloat(), 0f))
