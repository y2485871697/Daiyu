package app.daiyu.android.ui.screens.chat.conversation

import android.content.Context
import androidx.compose.runtime.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntSize
import app.daiyu.android.ChatController
import app.daiyu.android.ChatGptSpeedSelection
import app.daiyu.android.delegation.ReasoningEffort
import app.daiyu.android.model.generation.*
import app.daiyu.android.ui.components.subagent.SubAgentModelOptionUi
import app.daiyu.android.ui.components.subagent.SubAgentModelPickerProjector
import kotlinx.coroutines.*
import org.json.JSONObject

/** Request selection is visit-local. Only the supported combinations and previous choice survive. */
@Stable
internal class MediaParameterState(val target: MediaTarget, private val controller: ChatController,
    private val scope: CoroutineScope, context: Context,
    private val connection: app.daiyu.android.storage.ModelSettings) {
    private var policy = MediaDocumentPolicy()
    private var publisher: PublisherShape? = null
    var checking by mutableStateOf(false)
        private set
    var blocked by mutableStateOf<String?>(null)
        private set
    val ark = ArkParameters.matches(target)
    val table = ark || HappyWan.matches(target)
    val discover = MediaDiscovery.needed(target)
    private val prefs by lazy { context.getSharedPreferences("chat-media-options-v1", Context.MODE_PRIVATE) }
    // Old caches could contain relay documentation without a source decision.
    private val key = "document-v3:${target.cacheKey}"
    val picker = MediaLookupPicker()
    val agent get() = picker.catalog?.selectedModel
    var effort by mutableStateOf(ReasoningEffort.DEFAULT)
        private set
    var caps by mutableStateOf<MediaCapabilities?>(null)
        private set
    var initialLoading by mutableStateOf(true)
        private set
    var querying by mutableStateOf(false)
        private set
    var expanded by mutableStateOf(false)
    var minimized by mutableStateOf(false)
    // Position is measured from the bottom-left of the usable message viewport.
    var displacement by mutableStateOf<Offset?>(null)
    var iconDisplacement by mutableStateOf<Offset?>(null)
    fun fold() { expanded = false; minimized = false }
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

    suspend fun load() {
        try {
            val (cached, previous) = withContext(Dispatchers.IO) {
                val saved = if (discover) null else runCatching { prefs.getString(key, null)?.let {
                    val entry = JSONObject(it)
                    require(System.currentTimeMillis() - entry.getLong("checked") in 0L until 86_400_000L)
                    MediaCapabilities.parse(entry.getString("caps"), target) to MediaDocumentPolicy.decode(entry.getJSONObject("policy"))
                } }.getOrNull()
                saved to runCatching { prefs.getString("last:$key", null)?.let {
                    val row = JSONObject(it)
                    MediaOption.read(row, target.video, target.hasImage && row.opt("ratio") == MediaOption.FOLLOW_IMAGE)
                } }.getOrNull()
            }
            caps = cached?.first
            policy = cached?.second ?: MediaDocumentPolicy()
            // Never restore a send permit, even when the last option still exists.
            if (cached != null) restore(cached.first, previous) else prior = previous
            if (!table) refreshPicker()
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { error = "读取模型失败，请重新选择" }
        finally { initialLoading = false }
    }

    private fun savedEffort(model: SubAgentModelOptionUi?): ReasoningEffort =
        model?.let { ReasoningEffort.fromWireValue(prefs.getString(it.lookupEffortKey, null)) } ?: ReasoningEffort.DEFAULT

    private suspend fun refreshPicker(open: Boolean = false) {
        picker.refresh(open) {
            withContext(Dispatchers.IO) {
                val providers = controller.savedSubAgentProviders().map { p -> p.copy(models = p.models.filter {
                    !it.supportsImageGeneration && !it.supportsVideoGeneration && !it.supportsSpeechSynthesis
                }) }
                SubAgentModelPickerProjector.project(providers, prefs.getString("provider", null), prefs.getString("model", null))
            }
        }
        effort = savedEffort(agent)
    }
    val canChoose get() = !checking && !initialLoading && !querying && picker.idle
    fun pick() {
        if (!canChoose) return
        scope.launch {
            try { refreshPicker(open = true) }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { error = "读取查询模型失败" }
        }
    }
    fun select(provider: String, id: String) {
        val selected = picker.select(provider, id) ?: return
        effort = savedEffort(selected)
        prefs.edit().putString("provider", provider).putString("model", id).apply()
    }
    fun changeEffort(model: SubAgentModelOptionUi, next: ReasoningEffort) {
        if (!picker.thinking || model != agent || next !in ReasoningEffort.textChoices(model.apiModelId)) return
        effort = next
        prefs.edit().putString(model.lookupEffortKey, next.wireValue).apply()
    }
    fun lookup() {
        if (!canChoose) return
        feedback?.cancel()
        refreshed = false
        if (table) {
            error = null; querying = true
            job = scope.launch {
                try {
                    val result = withContext(Dispatchers.IO) {
                        if (ark) ArkParameters.load(target) else HappyWan.load(target, app.daiyu.android.GenerationPublicNetworkHttp())
                    }
                    ensureActive()
                    acceptDocument(result)
                } catch (cancel: CancellationException) { throw cancel }
                catch (failure: MediaLookupFailure) { error = lookupError(failure) }
                catch (_: Exception) { error = "未能读取生成参数表" }
                finally { querying = false }
            }
            return
        }
        val lookup = agent ?: return pick()
        val depth = effort
        val providerName = picker.catalog?.providerGroups?.singleOrNull { it.providerId == lookup.providerId }?.providerName ?: return pick()
        error = null; querying = true
        job = scope.launch {
            try {
                val evidence = withContext(Dispatchers.IO) {
                    val settings = controller.readSavedChildProviderModel(lookup.providerId, lookup.id)
                    check(settings.model == lookup.apiModelId)
                    MediaCapabilityLookup.query(settings.copy(usageIdentity = app.daiyu.android.model.UsageModelIdentity(
                        lookup.providerId, providerName)), target.model, target.host, target.video, target.hasImage, target.protocol, depth, target.cacheKey)
                }
                ensureActive()
                acceptDocument(evidence)
            } catch (cancel: CancellationException) { throw cancel }
            catch (failure: MediaLookupFailure) { error = lookupError(failure) }
            catch (_: Exception) { error = "未能核对参数，请检查查询模型后重试" }
            finally { querying = false }
        }
    }
    private fun lookupError(failure: MediaLookupFailure): String {
        val message = failure.message ?: return "未查到可用参数"
        return if ("来源" in message || "http" in message || "链接" in message) "参数未通过核对，请重搜" else message
    }
    private fun acceptDocument(evidence: MediaLookupEvidence) {
        // Only a locally checked document for this exact target can update the parameter cache.
        require(scope.isActive && if (discover) (evidence.byCitation != evidence.document) && evidence.publisher != null
            else evidence.document && !evidence.byCitation)
        val data = requireNotNull(evidence.resolve(target, true))
        policy = evidence.policy
        publisher = evidence.publisher
        // Retain a selection only if the new table still describes that exact combination.
        val last = (if (caps == null) prior else choice)?.takeIf { it in data }
        val entry = JSONObject().put("checked", System.currentTimeMillis()).put("policy", policy.encode()).put("caps", data.encode())
        // An example-only mapping is intentionally in-memory: never recover just its options.
        val cacheable = !discover && (publisher == null || table || MediaDocumentCatalog.entries.any {
            it.matches(target.model, target.video) && !(it == MediaDocumentCatalog.MINIMAX && target.video)
        })
        prefs.edit().putString(key, entry.toString().takeIf { cacheable }).putString("last:$key", last?.encode()?.toString()).apply()
        caps = data
        restore(data, last)
        refreshed = true
        feedback = scope.launch { delay(950); refreshed = false }
    }
    fun cancel() { if (querying) job?.cancel() }

    private fun restore(data: MediaCapabilities, previous: MediaOption?) {
        val option = previous?.takeIf { it in data }
        prior = option
        choose(option?.ratio.takeUnless { data.fixedSizeOnly }, option?.resolution, option?.duration)
    }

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
        val shape = publisher
        val rules = policy
        checking = true
        validation = scope.launch {
            try {
                val plan = withContext(Dispatchers.Default) { MediaWirePlan.resolve(target, option, connection, shape, policy = rules) }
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
internal fun rememberMediaParameters(controller: ChatController, model: ChatGptSpeedSelection?,
    owner: String?, visit: Long, hasImage: Boolean): MediaParameterState? {
    val target = remember(model, hasImage) { model?.let { MediaTarget.from(it.editor.slotId, it.editing.settings, hasImage) } } ?: return null
    return key(target, owner, visit) {
        val app = LocalContext.current.applicationContext
        val scope = rememberCoroutineScope()
        val state = remember { MediaParameterState(target, controller, scope, app, requireNotNull(model).editing.settings) }
        LaunchedEffect(state) { state.load() }
        state
    }
}

/** Drag in screen coordinates. Shrinking the viewport clamps placement, not the remembered location. */
internal fun mediaPanelPosition(shift: Offset, area: IntSize, panel: IntSize): Offset = Offset(
    shift.x.coerceIn(0f, (area.width - panel.width).coerceAtLeast(0).toFloat()),
    shift.y.coerceIn((panel.height - area.height).coerceAtMost(0).toFloat(), 0f))
