package app.daiyu.android.ui.screens.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import app.daiyu.android.delegation.ReasoningEffort
import app.daiyu.android.ui.components.MiuixScaffold
import app.daiyu.android.ui.components.subagent.SubAgentThinkingEffortPickerDialog
import app.daiyu.android.ui.components.usagePalette
import app.daiyu.android.ui.haptics.clickable
import app.daiyu.android.ui.icons.DaiyuIcon
import app.daiyu.android.ui.icons.DaiyuIcons
import app.daiyu.android.ui.layout.horizontalCutoutPadding
import app.daiyu.android.ui.navigation.PageBackHandler
import kotlinx.coroutines.*
import java.time.LocalTime
import java.time.format.DateTimeFormatter

internal enum class FingerprintPanel { MODEL, EFFORT, COUNT, TOKENIZER, LIBRARY, HISTORY, CLEAR }

internal class FingerprintRequest(
    val choice: SettingsModelChoice?,
    val effort: ReasoningEffort,
    val parallel: Boolean,
    val probe: Boolean,
    val groups: List<Int>,
    val entries: Map<Int, String>,
) {
    val label = choice?.selection?.record?.displayName ?: "手动输入"
}

internal class FingerprintRecord(val request: FingerprintRequest, val result: FingerprintResult) {
    val time: String = LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm"))
}

internal enum class FingerprintLane { WAITING, SAMPLING, RECEIVED }

internal class FingerprintProgress(val request: FingerprintRequest) {
    val lanes = mutableStateMapOf<Int, FingerprintLane>()
    var probing by mutableStateOf(false)
    var comparing by mutableStateOf(false)
    var stopping by mutableStateOf(false)
    val fraction: Float get() {
        val received = lanes.values.count { it == FingerprintLane.RECEIVED }
        val extra = if (request.probe) 1 else 0
        return (received + if (comparing) extra else 0).toFloat() / (request.groups.size + extra + 1)
    }
}

/** One screen visit owns its prompts, model ticket, in-flight children and in-memory reports. */
internal class FingerprintUi(
    private val engine: FingerprintEngine,
    private val source: SettingsModelSource,
    private val scope: CoroutineScope,
) {
    var library by mutableStateOf(emptyList<String>())
        private set
    var prompts by mutableStateOf(emptyList<String>())
        private set
    var loadFailed by mutableStateOf(false)
        private set
    var panel by mutableStateOf<FingerprintPanel?>(null)
    var manual by mutableStateOf(false)
    var choice by mutableStateOf<SettingsModelChoice?>(null)
        private set
    var efforts by mutableStateOf(fingerprintEfforts(null))
        private set
    var effort by mutableStateOf(ReasoningEffort.HIGH)
    var count by mutableIntStateOf(3)
    var parallel by mutableStateOf(false)
    var probe by mutableStateOf(false)
    val answers = mutableStateListOf("", "", "")
    val history = mutableStateListOf<FingerprintRecord>()
    var report by mutableStateOf<FingerprintRecord?>(null)
        private set
    var progress by mutableStateOf<FingerprintProgress?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    private var job: Job? = null

    suspend fun initialize() {
        try {
            val names = engine.initialize()
            val questions = engine.challenges()
            check(names.isNotEmpty() && questions.size == 3 && questions.none { it.isBlank() })
            library = names
            prompts = questions
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            loadFailed = true
        }
    }

    fun select(model: SettingsModelChoice) {
        choice = model
        efforts = fingerprintEfforts(model)
        if (effort !in efforts) effort = efforts.firstOrNull() ?: ReasoningEffort.OFF
        error = null
    }

    fun switchMode(value: Boolean) {
        manual = value
        error = null
    }

    fun open(record: FingerprintRecord) {
        val request = record.request
        switchMode(request.choice == null)
        if (request.choice != null) {
            select(request.choice)
            effort = request.effort
            count = request.groups.size
            parallel = request.parallel
            probe = request.probe
        } else {
            answers.indices.forEach { answers[it] = request.entries[it].orEmpty() }
        }
        report = record
    }

    fun back(leave: () -> Unit) {
        when {
            panel != null -> panel = null
            progress != null -> stop()
            report != null -> report = null
            else -> leave()
        }
    }

    fun stop() {
        progress?.stopping = true
        job?.cancel()
    }

    // Invoked only by the start/repeat button. Capture all parameters before the first suspension.
    fun start() {
        if (progress != null || prompts.isEmpty() || panel != null) return
        val model = if (manual) null else (choice ?: return)
        val entries = if (manual) answers.withIndex().filter { it.value.isNotBlank() }
            .associate { it.index to it.value } else emptyMap()
        val groups = if (manual) entries.keys.toList() else (0 until count).toList()
        if (groups.isEmpty()) return
        val request = FingerprintRequest(model, effort, parallel, !manual && probe, groups, entries)
        val run = FingerprintProgress(request)
        progress = run
        report = null
        error = null
        job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val responses = if (model == null) {
                    groups.forEach { run.lanes[it] = FingerprintLane.RECEIVED }
                    entries
                } else sample(run, model)
                ensureActive()
                val tokenizer = if (model != null && request.probe) {
                    run.probing = true
                    try {
                        engine.probe(model.selection.record.id) { prompt ->
                            currentCoroutineContext().ensureActive()
                            sampleFingerprint(source, model, request.effort, prompt, true).inputTokens
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        ensureActive()
                        // An optional usage probe must not discard completed number samples.
                        "分词器探测失败"
                    }
                } else null
                ensureActive()
                run.comparing = true
                val result = engine.detect(responses, tokenizer)
                ensureActive()
                check(result.accepted > 0 && result.ranking.isNotEmpty())
                val record = FingerprintRecord(request, result)
                history.add(0, record)
                if (history.size > 20) history.removeAt(history.lastIndex)
                report = record
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                ensureActive()
                error = when {
                    run.comparing -> "未能识别指纹，请检查模型回答"
                    run.probing -> "分词器探测失败"
                    else -> "采样失败，请检查所选模型"
                }
            } finally {
                progress = null
            }
        }
    }

    private suspend fun sample(run: FingerprintProgress, model: SettingsModelChoice): Map<Int, String> = coroutineScope {
        val request = run.request
        suspend fun one(index: Int): Pair<Int, String> {
            currentCoroutineContext().ensureActive()
            run.lanes[index] = FingerprintLane.SAMPLING
            val reply = sampleFingerprint(source, model, request.effort, prompts[index], false)
            currentCoroutineContext().ensureActive()
            check(reply.text.isNotBlank() && reply.text.length <= 36_000)
            run.lanes[index] = FingerprintLane.RECEIVED
            return index to reply.text
        }
        val samples = if (request.parallel) request.groups.map { async { one(it) } }.awaitAll()
            else request.groups.map { one(it) }
        samples.toMap()
    }
}

@Composable
internal fun FingerprintScreen(source: SettingsModelSource, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    var reload by remember { mutableIntStateOf(0) }
    val engine = remember(context, source, reload) { FingerprintEngine(context) }
    val ui = remember(engine) { FingerprintUi(engine, source, scope) }
    DisposableEffect(engine) {
        onDispose {
            ui.stop()
            engine.close()
        }
    }
    LaunchedEffect(ui) { ui.initialize() }
    val progress = ui.progress
    val report = ui.report
    val colors = usagePalette()
    val background = settingsPageBackground()
    val back = { ui.back(onBack) }
    PageBackHandler(previewEnabled = progress == null && report == null && ui.panel == null, onBack = back)
    val formScroll = rememberLazyListState()
    MiuixScaffold(title = "模型指纹检测", onBack = back, modifier = modifier, compactTitle = true,
        containerColor = background, actions = {
            Box(Modifier.size(48.dp).clip(CircleShape).clickable(enabled = progress == null, role = Role.Button) {
                focus.clearFocus()
                ui.panel = FingerprintPanel.HISTORY
            }, contentAlignment = Alignment.Center) {
                DaiyuIcon(DaiyuIcons.Timestamp, "检测记录", tint = if (progress == null) colors.text else colors.muted)
            }
        }) { padding, behavior, inset ->
        Column(Modifier.fillMaxSize().horizontalCutoutPadding().padding(horizontal = inset)
            .padding(top = padding.calculateTopPadding()).background(Brush.verticalGradient(listOf(
                background, colors.selectionContainer.copy(alpha = .48f), background, background)))
            .navigationBarsPadding().imePadding()) {
            val list = Modifier.weight(1f).fillMaxWidth().testTag("page:模型指纹检测")
                .nestedScroll(behavior.nestedScrollConnection)
            when {
                progress != null -> LazyColumn(list) { item { FingerprintRunning(progress) } }
                report != null -> key(report) { LazyColumn(list) { fingerprintResult(report) } }
                else -> LazyColumn(list, state = formScroll) { fingerprintForm(ui) }
            }
            FingerprintActions(ui, onStart = { focus.clearFocus(); ui.start() },
                onAdjust = back, onReload = { reload++ })
        }
    }
    val dismiss = { ui.panel = null }
    when (val panel = ui.panel) {
        null -> Unit
        FingerprintPanel.MODEL -> SettingsModelPicker(title = "选择检测模型", source = source,
            selectedKey = ui.choice?.key, onSelect = ui::select, onDismiss = dismiss)
        FingerprintPanel.EFFORT -> SubAgentThinkingEffortPickerDialog(show = true, effort = ui.effort,
            options = ui.efforts, onDismiss = dismiss, onEffortChange = { ui.effort = it })
        else -> FingerprintSheet(panel, ui, dismiss)
    }
}
