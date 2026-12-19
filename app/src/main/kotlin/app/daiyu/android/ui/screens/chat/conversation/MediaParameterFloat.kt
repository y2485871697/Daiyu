package app.daiyu.android.ui.screens.chat.conversation

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.draw.shadow
import kotlin.math.roundToInt
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.ChatController
import app.daiyu.android.ChatGptSpeedSelection
import app.daiyu.android.delegation.ReasoningEffort
import app.daiyu.android.model.generation.*
import app.daiyu.android.ui.app.resolveAppearanceActions
import app.daiyu.android.ui.components.subagent.SubAgentModelPickerDialog
import app.daiyu.android.ui.components.subagent.SubAgentModelPickerProjector
import app.daiyu.android.ui.components.subagent.SubAgentModelOptionUi
import app.daiyu.android.ui.components.subagent.SubAgentThinkingEffortPickerDialog
import app.daiyu.android.ui.components.usagePalette
import app.daiyu.android.ui.haptics.clickable
import app.daiyu.android.ui.haptics.combinedClickable
import app.daiyu.android.ui.icons.ChatPreviewIcons
import app.daiyu.android.ui.icons.DaiyuIcons
import kotlinx.coroutines.*
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.Text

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
    val wireHint get() = when {
        checking -> "正在核对请求格式，尚未发送生成请求…"
        blocked != null -> blocked!!
        confirmed != null -> confirmed?.wire?.label.orEmpty()
        MediaWirePlan.hosted(target) || MediaWirePlan.nativeImage(target) -> "确认时自动核对生成参数"
        ark && ArkParameters.direct(target) && target.video && target.hasImage -> "单图作首帧；双图跟随原图时作首尾帧，指定画幅时作参考图"
        else -> "默认按原厂格式发送，不用生成请求试错"
    }
    private val prefs by lazy { context.getSharedPreferences("chat-media-options-v1", Context.MODE_PRIVATE) }
    // Old caches could contain relay documentation without a source decision.
    private val key = "document-v3:${target.cacheKey}"
    val picker = MediaLookupPicker()
    val agent get() = picker.catalog?.selectedModel
    var effort by mutableStateOf(ReasoningEffort.DEFAULT)
        private set
    var caps by mutableStateOf<MediaCapabilities?>(null)
    var initialLoading by mutableStateOf(true)
        private set
    var querying by mutableStateOf(false)
    var expanded by mutableStateOf(false)
    var minimized by mutableStateOf(false)
    // Position is measured from the bottom-left of the usable message viewport.
    var displacement by mutableStateOf(Offset.Zero)
    var error by mutableStateOf<String?>(null)
    var prior by mutableStateOf<MediaOption?>(null)
    var confirmed by mutableStateOf<MediaSelection?>(null)
    var ratio by mutableStateOf<String?>(null)
    var resolution by mutableStateOf<String?>(null)
    var duration by mutableStateOf<Int?>(null)
    private var job: Job? = null
    val ready get() = !checking && confirmed?.wire != null && (!expanded || minimized) && !querying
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
            prior = previous?.takeIf { caps?.contains(it) == true }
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
        if (table) {
            expanded = false; error = null; clear(); querying = true
            job = scope.launch {
                try {
                    val result = withContext(Dispatchers.IO) {
                        if (ark) ArkParameters.load(target) else HappyWan.load(target, app.daiyu.android.GenerationPublicNetworkHttp())
                    }
                    ensureActive()
                    acceptDocument(result)
                } catch (cancel: CancellationException) { throw cancel }
                catch (failure: MediaLookupFailure) { error = failure.message }
                catch (_: Exception) { error = "未能读取生成参数表" }
                finally { querying = false }
            }
            return
        }
        val lookup = agent ?: return pick()
        val depth = effort
        val providerName = picker.catalog?.providerGroups?.singleOrNull { it.providerId == lookup.providerId }?.providerName ?: return pick()
        expanded = false; error = null; clear(); querying = true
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
            catch (failure: MediaLookupFailure) { error = failure.message }
            catch (_: Exception) { error = "未能核对参数，请检查查询模型后重试" }
            finally { querying = false }
        }
    }
    private fun acceptDocument(evidence: MediaLookupEvidence) {
        // Only a locally checked document for this exact target can update the parameter cache.
        require(scope.isActive && if (discover) (evidence.byCitation != evidence.document) && evidence.publisher != null
            else evidence.document && !evidence.byCitation)
        val data = requireNotNull(evidence.resolve(target, true))
        policy = evidence.policy
        publisher = evidence.publisher
        val last = prior?.takeIf { it in data }
        val entry = JSONObject().put("checked", System.currentTimeMillis()).put("policy", policy.encode()).put("caps", data.encode())
        // An example-only mapping is intentionally in-memory: never recover just its options.
        val cacheable = !discover && (publisher == null || table || MediaDocumentCatalog.entries.any {
            it.matches(target.model, target.video) && !(it == MediaDocumentCatalog.MINIMAX && target.video)
        })
        prefs.edit().putString(key, entry.toString().takeIf { cacheable }).putString("last:$key", last?.encode()?.toString()).apply()
        caps = data; prior = last; clear(); expanded = true; minimized = false
    }
    fun cancel() { job?.cancel() }
    fun clear() { if (!checking) { changed(); ratio = null; resolution = null; duration = null } }
    fun changed() { confirmed = null; blocked = null }
    fun confirm(option: MediaOption) {
        if (querying || checking || caps?.contains(option) != true) return
        // A fixed size has no independent ratio filter, including when reopening a prior choice.
        ratio = if (caps?.fixedSizeOnly == true) null else option.ratio
        resolution = option.resolution; duration = option.duration
        changed(); checking = true; error = null
        val shape = publisher
        val rules = policy
        job = scope.launch {
            try {
                val plan = withContext(Dispatchers.IO) { MediaWirePlan.resolve(target, option, connection, shape, policy = rules) }
                ensureActive()
                confirmed = MediaSelection(target, option, plan); prior = option; expanded = false
                prefs.edit().putString("last:$key", option.encode().toString()).apply()
            } catch (_: TimeoutCancellationException) { blocked = "核对接口超时，未发送生成请求。" }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: MediaConfigurationConflict) { blocked = MediaWirePlan.CONFLICT }
            catch (_: Exception) { blocked = MediaWirePlan.UNAVAILABLE }
            finally { checking = false }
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

@Composable
internal fun MediaParameterOverlay(s: MediaParameterState, enabled: Boolean, motion: MediaParameterMotion) {
    BoxWithConstraints(Modifier.fillMaxSize().padding(horizontal = 9.dp, vertical = 5.dp),
        contentAlignment = androidx.compose.ui.AbsoluteAlignment.BottomLeft) {
        val area = IntSize(constraints.maxWidth, constraints.maxHeight)
        var measured by remember(s) { mutableStateOf(IntSize.Zero) }
        val placement = Modifier.onSizeChanged { measured = it }.absoluteOffset {
            val position = mediaPanelPosition(s.displacement, area, measured)
            IntOffset(position.x.roundToInt(), position.y.roundToInt())
        }.then(motion.transform(s.minimized))
        // Only start dragging beyond touch slop. The consumed movement cancels the child's click.
        val drag = if (!enabled) Modifier else Modifier.pointerInput(s, area, s.minimized) {
            detectDragGestures { change, amount ->
                change.consume()
                val start = mediaPanelPosition(s.displacement, area, measured)
                s.displacement = mediaPanelPosition(start + amount, area, measured)
            }
        }
        if (s.minimized) {
            MediaFloatIcon(s, enabled, placement.then(drag).shadow(4.dp, RoundedCornerShape(16.dp)))
        } else {
            val maxWidth = if (s.expanded) 396.dp else 338.dp
            val shape = RoundedCornerShape(21.dp)
            val window = placement.widthIn(max = maxWidth)
                .heightIn(max = if (s.expanded) 340.dp else 118.dp).shadow(4.dp, shape)
            if (motion.phase == MediaPanelPhase.FOLD || motion.phase == MediaPanelPhase.DROP) {
                MediaFold(motion, window.clip(shape).background(usagePalette().background)) { compact ->
                    MediaParameterFloat(s, false, Modifier, Modifier, compact)
                }
            } else MediaParameterFloat(s, enabled, window, drag)
        }
    }
}

@Composable
private fun MediaFloatIcon(s: MediaParameterState, enabled: Boolean, modifier: Modifier = Modifier) {
    val action = resolveAppearanceActions(usagePalette().dark)
    val mini = s.minimized
    val description = if (mini) "恢复生成参数浮窗" else "收起为图标"
    val shape = RoundedCornerShape(if (mini) 16.dp else 13.dp)
    Box(modifier.size(if (mini) 46.dp else 36.dp).clip(shape).background(action.primary)
        .testTag(if (mini) "media-parameter-mini" else "media-parameter-collapse")
        .clickable(enabled, role = Role.Button, onClickLabel = description) { s.minimized = !mini },
        contentAlignment = Alignment.Center) {
        if (s.querying) CircularProgressIndicator(Modifier.size(19.dp), color = action.onPrimary, strokeWidth = 2.dp)
        else Icon(when {
            s.confirmed != null -> DaiyuIcons.Check
            s.caps != null -> DaiyuIcons.Settings
            else -> ChatPreviewIcons.Search
        }, description, Modifier.size(if (mini) 24.dp else 20.dp), tint = action.onPrimary)
    }
}

@Composable
private fun MediaParameterFloat(s: MediaParameterState, enabled: Boolean, modifier: Modifier, drag: Modifier, forceCompact: Boolean = false) {
    val colors = usagePalette()
    val action = resolveAppearanceActions(colors.dark)
    val focus = LocalFocusManager.current
    val shape = RoundedCornerShape(21.dp)
    val caps = s.caps
    val showing = caps != null && s.expanded && !forceCompact
    BackHandler(enabled && showing && s.picker.idle) { s.expanded = false }
    if (showing && enabled) LaunchedEffect(s) { focus.clearFocus() }
    Column(modifier.fillMaxWidth()
        .clip(shape).background(colors.background).background(Brush.linearGradient(colors.sheet))
        .border(1.dp, colors.line, shape).testTag("media-parameter-float")) {
        if (!showing || caps == null) {
            val busy = s.querying || s.checking
            val selected = s.confirmed?.option
            val label = when {
                s.checking -> "核对生成参数"
                s.blocked != null -> "未发送，点击查看参数"
                busy && s.table -> "正在读取生成参数"
                busy -> "${s.agent?.displayName.orEmpty()} 查询中"
                s.initialLoading -> "读取生成参数"
                s.error != null -> if (caps == null) "重新查找参数" else "使用已保存参数"
                caps?.viewOnly == true -> "查看参数范围"
                selected != null -> selected.summary
                caps != null -> "选择生成参数"
                else -> "查找${s.title}参数"
            }
            val subtitle = when {
                s.checking || s.blocked != null || selected != null -> s.wireHint
                busy && s.discover -> "联网查找原厂接口文档，核对参数"
                busy -> "查阅原厂目录和文档，提取参数"
                s.error != null -> s.error.orEmpty()
                caps?.viewOnly == true -> "未查到明确搭配，仅供查看"
                caps != null -> s.prior?.let { "上次：${it.summary}" } ?: "已记住支持范围"
                s.table -> "直接读取参数表，不调用模型"
                s.agent == null -> "请先选择查询模型"
                s.discover -> "联网检索型号，提取可能计费"
                else -> "提取参数可能计费"
            }
            Row(Modifier.fillMaxWidth().then(drag).padding(horizontal = 11.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                MediaFloatIcon(s, enabled)
                Column(Modifier.weight(1f).heightIn(min = 48.dp).clickable(enabled && s.canChoose) {
                    if (caps == null) s.lookup() else s.expanded = true
                }.padding(start = 10.dp, end = 4.dp), verticalArrangement = Arrangement.Center) {
                    Text(label, color = colors.text, fontWeight = FontWeight.Medium, fontSize = 14.sp, lineHeight = 20.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(subtitle, color = colors.toolbar, fontSize = 11.sp, lineHeight = 16.sp, maxLines = if (s.error == null) 1 else 3, overflow = TextOverflow.Ellipsis)
                }
                if (busy) {
                    Text("取消", color = colors.selectionContent, fontSize = 13.sp,
                        modifier = Modifier.clickable(enabled) { s.cancel() }.padding(10.dp))
                } else if (!s.table) {
                    Box(Modifier.width(1.dp).height(30.dp).background(colors.line))
                    Row(Modifier.widthIn(max = 122.dp).combinedClickable(enabled = enabled && s.canChoose,
                        onLongClick = if (s.agent == null) null else s.picker::openThinking,
                        onClick = s::pick).padding(start = 10.dp, top = 5.dp, bottom = 5.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f, fill = false)) {
                            Text("查询模型", color = colors.muted, fontSize = 11.sp, lineHeight = 16.sp)
                            Text(s.agent?.displayName ?: "选择模型", color = colors.selectionContent, fontSize = 13.sp, lineHeight = 18.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Icon(ChatPreviewIcons.Chevron, null, Modifier.size(16.dp), tint = colors.selectionContent)
                    }
                }
            }
        } else {
            Row(Modifier.fillMaxWidth().then(drag).padding(start = 10.dp, end = 7.dp, top = 6.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                MediaFloatIcon(s, enabled)
                Text("生成参数", Modifier.padding(start = 9.dp), fontWeight = FontWeight.SemiBold, color = colors.text, fontSize = 16.sp)
                Text(if (s.table) "重新读取" else "重新查找（可能计费）", Modifier.padding(start = 9.dp)
                    .clickable(enabled && s.canChoose) { s.lookup() }.padding(vertical = 5.dp), color = colors.selectionContent, fontSize = 11.sp)
                Spacer(Modifier.weight(1f))
                Text("清空", Modifier.clickable(enabled) { s.clear() }.padding(9.dp), color = colors.selectionContent, fontSize = 12.sp)
                Box(Modifier.size(38.dp).clickable(enabled) { s.expanded = false }, contentAlignment = Alignment.Center) {
                    Icon(ChatPreviewIcons.Chevron, "收起参数", Modifier.size(20.dp), tint = colors.toolbar)
                }
            }
            if (!caps.viewOnly) Text(s.wireHint, Modifier.padding(horizontal = 14.dp, vertical = 3.dp),
                color = if (s.blocked != null) colors.selectionContent else colors.toolbar, fontSize = 12.sp)
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(horizontal = 14.dp)) {
                val axes = caps.parameters
                caps.defaultHint?.let { hint ->
                    Text("文档默认值（未代选）：$hint", color = colors.toolbar, fontSize = 12.sp, modifier = Modifier.padding(bottom = 6.dp))
                }
                if (caps.viewOnly) Text("只查到单项参数，未查到明确搭配，不能确认。可重新查找。",
                    color = colors.selectionContent, fontSize = 13.sp, modifier = Modifier.padding(bottom = 6.dp))
                if (axes.ratios.isNotEmpty()) MediaOptions("画面比例", axes.ratios, s.ratio,
                    MediaOption.FOLLOW_IMAGE !in axes.ratios, enabled && !s.checking, { caps.available(it, s.resolution, s.duration) }
                ) { s.changed(); s.ratio = it }
                val sizeLabel = if (caps.fixedSizeOnly) s.choice?.let { "图片尺寸 · ${it.ratio}" } ?: "图片尺寸（宽 × 高）" else "分辨率"
                if (axes.resolutions.isNotEmpty()) MediaOptions(sizeLabel, axes.resolutions, s.resolution, false, enabled && !s.checking,
                    { caps.available(s.ratio, it, s.duration) }) { s.changed(); s.resolution = it }
                if (axes.durations.isNotEmpty()) MediaOptions("视频时长", axes.durations.sorted().map { "$it 秒" },
                    s.duration?.let { "$it 秒" }, false, enabled && !s.checking, { caps.available(s.ratio, s.resolution, it.substringBefore(' ').toInt()) }
                ) { s.changed(); s.duration = it?.substringBefore(' ')?.toIntOrNull() }
            }
            val choice = s.choice.takeUnless { s.checking }
            Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 4.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                s.prior?.let { last -> Text("沿用上次", Modifier.clickable(enabled && !s.checking) { s.confirm(last) }.padding(end = 14.dp, top = 10.dp, bottom = 10.dp), color = colors.selectionContent, fontSize = 13.sp) }
                Box(Modifier.weight(1f).height(42.dp).clip(RoundedCornerShape(14.dp)).background(if (choice != null) action.primary else colors.bubble)
                    .clickable(enabled && choice != null) { choice?.let { s.confirm(it) } }.testTag("media-parameter-confirm"), contentAlignment = Alignment.Center) {
                    Text(if (s.checking) "核对中…" else "确认参数", color = if (choice != null) action.onPrimary else colors.muted, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                }
            }
        }
    }
    if (enabled && s.picker.showModels) s.picker.catalog?.let { models ->
        SubAgentModelPickerDialog(models, true, s.picker::dismiss, s::select, "选择查询模型")
    }
    if (enabled && s.picker.thinking) s.agent?.let { model ->
        SubAgentThinkingEffortPickerDialog(show = true, mainChat = true, effort = s.effort,
            options = ReasoningEffort.textChoices(model.apiModelId), onDismiss = s.picker::dismiss,
            onEffortChange = { s.changeEffort(model, it) })
    }

}

@Composable
private fun MediaOptions(label: String, values: List<String>, current: String?, ratios: Boolean, enabled: Boolean,
    available: (String) -> Boolean, select: (String?) -> Unit) {
    val colors = usagePalette()
    val action = resolveAppearanceActions(colors.dark)
    Text(label, color = colors.text, fontSize = 13.sp, lineHeight = 20.sp, modifier = Modifier.padding(bottom = 5.dp))
    val scroll = values.size > (if (ratios) 5 else if (values.any { it.length >= 8 }) 2 else 4)
    Row(Modifier.fillMaxWidth().padding(bottom = 10.dp).then(if (scroll) Modifier.horizontalScroll(rememberScrollState()) else Modifier),
        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        values.forEach { value ->
            val active = current == value
            val allowed = available(value)
            val ink = when { active -> action.onPrimary; !allowed -> colors.muted.copy(alpha = .55f); else -> colors.toolbar }
            Column((if (scroll) Modifier.widthIn(min = if (ratios) 58.dp else 76.dp) else Modifier.weight(1f))
                .heightIn(min = if (ratios) 60.dp else 39.dp).clip(RoundedCornerShape(13.dp))
                .background(if (active) action.primary else if (allowed) colors.bubble else colors.card)
                .semantics { selected = active }.clickable(enabled && allowed) { select(value.takeUnless { active }) }
                .padding(horizontal = 5.dp, vertical = 5.dp), verticalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterVertically),
                horizontalAlignment = Alignment.CenterHorizontally) {
                if (ratios) {
                    val (w,h) = value.split(':').map(String::toFloat)
                    val scale = 23f / maxOf(w,h)
                    Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
                        Box(Modifier.size((w*scale).dp, (h*scale).dp).border(1.5.dp, ink, RoundedCornerShape(3.dp)))
                    }
                }
                Text(value, color = ink, fontSize = 12.sp, lineHeight = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}
