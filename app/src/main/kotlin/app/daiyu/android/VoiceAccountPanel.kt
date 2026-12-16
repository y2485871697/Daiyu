package app.daiyu.android

import app.daiyu.android.voice.providers.DoubaoVoiceIdentity

import app.daiyu.android.ui.navigation.PageBackStack
import android.net.Uri
import android.os.Looper
import android.provider.OpenableColumns
import android.widget.Toast
import app.daiyu.android.ui.navigation.PageBackHandler as BackHandler
import app.daiyu.android.ui.components.DaiyuConfirmDialog
import app.daiyu.android.ui.components.VoiceConsentDialog
import app.daiyu.android.ui.screens.settings.*
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.daiyu.android.voice.account.*
import app.daiyu.android.voice.providers.DoubaoPersonalVoice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text
import app.daiyu.android.ui.haptics.clickable
import app.daiyu.android.ui.haptics.miuix.IconButton
import app.daiyu.android.ui.icons.ChatPreviewIcons
import app.daiyu.android.ui.icons.DaiyuIcon
import app.daiyu.android.ui.icons.DaiyuIcons
import app.daiyu.android.ui.screens.assistants.assistantPreviewPalette
import app.daiyu.android.ui.screens.chat.conversation.ChatSelectionSheet
import androidx.compose.ui.unit.sp
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** Keeps a swallowed lease-stop failure fail-closed for the lifetime of this mounted port. */
internal class AccountLeafPreviewGuard(port: VoiceAccountPreviewPort) {
    private var stopFailed = false
    val stopUnconfirmed get() = stopFailed
    val preview = PersonalVoicePreview(VoiceAccountPreviewPort { request, listener ->
        check(Looper.myLooper() == Looper.getMainLooper())
        check(!stopFailed) { "试听停止未确认，请退出账户页面后重试" }
        val lease = port.play(request, listener)
        VoiceAccountPreviewPort.Lease {
            try { lease.stop() }
            catch (failure: Throwable) { stopFailed = true; throw failure }
        }
    })

    suspend fun execute(
        current: () -> Boolean,
        stopPreviewStrictly: () -> Boolean = { false },
        block: suspend () -> Unit,
    ) {
        withContext(Dispatchers.Main.immediate) {
            check(current())
            // stop() is synchronous, including preparation. Do not wait for another play event.
            // PersonalVoicePreview absorbs stop exceptions; the wrapped lease latches them here.
            preview.stop()
            check(!stopFailed) { "无法确认试听是否已停止，请稍后再试" }
            // The host must also prove strict output shutdown, including failures it swallowed itself.
            try { check(stopPreviewStrictly()) { "无法确认试听是否已停止，请稍后再试" } }
            catch (failure: Throwable) { stopFailed = true; throw failure }
            check(current())
            block()
        }
    }
}

private data class AccountConfirmation(
    val label: String?, val failureNotice: String?, val visit: Long, val voiceConsent: Boolean,
    val action: suspend ((String) -> Unit) -> Unit,
)

/**
 * Independently mounted leaf. frozenConfiguration MUST be a saved runtime snapshot (not a draft).
 * Selection is only a callback; the parent decides whether/how to save a new configuration.
 * No network on render/load/select/picker return. Cloud catalog queries follow explicit taps; training requires confirmation;
 * demo playback only follows an explicit preview action.
 */
@Composable
internal fun VoiceAccountPanel(
    frozenConfiguration: VoiceConfiguration,
    resources: VoiceAccountResources,
    previewPort: VoiceAccountPreviewPort,
    isCurrent: (VoiceConfiguration) -> Boolean,
    onSelect: (VoiceConfiguration, DoubaoPersonalVoice) -> Unit,
    onBack: () -> Unit,
    // Synchronous main-thread host proof; false/throw must include any prior strict-stop failure.
    stopPreviewStrictly: () -> Boolean = { false },
    onAccountKeyChange: (suspend (String) -> Unit)? = null,
    onPreviewRequest: () -> Unit = {},
    onPageChanged: () -> Unit = {},
    // Foreground/route admission can lapse while the system picker covers this screen.
    configurationCurrent: () -> Boolean = { isCurrent(frozenConfiguration) },
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val lifecycleState by lifecycle.currentStateFlow.collectAsState()
    val latestCurrent by rememberUpdatedState(isCurrent)
    val latestConfigurationCurrent by rememberUpdatedState(configurationCurrent)
    val latestStrictStop by rememberUpdatedState(stopPreviewStrictly)
    val latestPageChanged by rememberUpdatedState(onPageChanged)
    val speech = remember(frozenConfiguration.revision) { runCatching { frozenConfiguration.speech() }.getOrNull() }
    val account = remember(speech) { speech?.let { runCatching { VoiceAccountIdentity.from(it) }.getOrNull() } }
    val allVoices by resources.voices.state.collectAsState()
    val voices = allVoices.filter { it.account == account?.fingerprint }
    val visibleVoices = voices.filter { it.showInMyVoices }
    val uriHandler = androidx.compose.ui.platform.LocalUriHandler.current
    val previewGuard = remember(previewPort) { AccountLeafPreviewGuard(previewPort) }
    val preview = previewGuard.preview
    val previewState by preview.state.collectAsState()
    var loaded by remember(resources, frozenConfiguration.revision) { mutableStateOf(false) }
    var feedback by remember(frozenConfiguration.revision) { mutableStateOf(AccountPageFeedback()) }
    val notice = feedback.text
    fun clearPageFeedback() { preview.stop(); feedback = feedback.nextVisit(); latestPageChanged() }
    var busy by remember { mutableStateOf(false) }
    var operation by remember { mutableStateOf<Job?>(null) }
    var confirmation by remember(frozenConfiguration.revision) { mutableStateOf<AccountConfirmation?>(null) }
    // Only committed credentials are used by quota, creation and import operations.
    var ak by remember(resources, frozenConfiguration.revision) { mutableStateOf("") }
    var sk by remember(resources, frozenConfiguration.revision) { mutableStateOf("") }
    var project by remember(resources, frozenConfiguration.revision) { mutableStateOf("default") }
    var quota by remember(resources, frozenConfiguration.revision) { mutableStateOf<List<PersonalVoices.Voice>?>(null) }
    var detailSlot by remember(resources, frozenConfiguration.revision) { mutableStateOf<PersonalVoices.Voice?>(null) }
    var projectPicker by remember(resources, frozenConfiguration.revision) { mutableStateOf(false) }
    var accessLoaded by remember(resources, frozenConfiguration.revision) { mutableStateOf(false) }
    var accessUnreadable by remember(resources, frozenConfiguration.revision) { mutableStateOf(false) }
    val hasAccess = ak.isNotBlank() && sk.isNotBlank()
    var name by remember(frozenConfiguration.revision) { mutableStateOf("") }
    var renameVoice by remember(frozenConfiguration.revision) { mutableStateOf<PersonalVoices.Voice?>(null) }
    var existingId by remember(frozenConfiguration.revision) { mutableStateOf("") }
    var slotId by remember(frozenConfiguration.revision) { mutableStateOf("") }
    var manualSlotId by remember(frozenConfiguration.revision) { mutableStateOf("") }
    var postpaid by remember(frozenConfiguration.revision) { mutableStateOf(false) }
    var sampleUri by remember(frozenConfiguration.revision) { mutableStateOf<Uri?>(null) }
    var sampleName by remember(frozenConfiguration.revision) { mutableStateOf("") }
    val samplePicker = remember(resources) { AccountSamplePicker<Uri>() }
    var pickerPending by remember { mutableStateOf(false) }
    var pickerResult by remember { mutableIntStateOf(0) }
    var slotPicker by remember(frozenConfiguration.revision) { mutableStateOf(false) }
    var importSlotPicker by remember(frozenConfiguration.revision) { mutableStateOf(false) }
    var creationCandidates by remember(frozenConfiguration.revision) { mutableStateOf<List<PersonalVoices.Voice>?>(null) }
    var importCandidates by remember(frozenConfiguration.revision) { mutableStateOf(emptyList<PersonalVoices.Voice>()) }
    var projects by remember(frozenConfiguration.revision) { mutableStateOf(emptyList<VoiceProjectCatalog.Project>()) }
    fun current() = latestCurrent(frozenConfiguration) && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
    val enabled = loaded && !busy && account != null && current() && lifecycleState.isAtLeast(Lifecycle.State.RESUMED)
    fun execute(failureNotice: String? = null, showCompletion: Boolean = true, block: suspend ((String) -> Unit) -> Unit) {
        if (!current() || busy) return
        feedback = feedback.nextVisit()
        val origin = feedback.visit
        fun operationCurrent() = current() && feedback.visit == origin
        confirmation = null; busy = true
        operation = scope.launch {
            val operationContext = currentCoroutineContext()
            fun report(message: String) { if (operationContext.isActive && current()) feedback = feedback.report(origin, message) }
            try {
                previewGuard.execute(::operationCurrent, { latestStrictStop() }) { block(::report) }
                currentCoroutineContext().ensureActive()
                if (showCompletion && operationCurrent() && feedback.text.isBlank()) report("操作完成")
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                if (currentCoroutineContext().isActive && operationCurrent()) report(if (previewGuard.stopUnconfirmed)
                    "无法确认试听是否已停止，请稍后再试。请退出账户页面并核对语音输出状态。"
                else voiceAccountFailure(failure, failureNotice))
            } finally { busy = false }
        }
    }
    fun ask(label: String?, failureNotice: String? = null, voiceConsent: Boolean = false,
            action: suspend ((String) -> Unit) -> Unit) {
        if (enabled) confirmation = AccountConfirmation(label, failureNotice, feedback.visit, voiceConsent, action)
    }
    DisposableEffect(lifecycle, frozenConfiguration.revision, preview) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) {
                projectPicker = false
                slotPicker = false; importSlotPicker = false; renameVoice = null; confirmation = null; operation?.cancel(); preview.stop()
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer); operation?.cancel(); preview.stop()
            samplePicker.invalidate()
        }
    }
    LaunchedEffect(resources, frozenConfiguration.revision) {
        val origin = feedback.visit
        preview.stop(); confirmation = null; sampleUri = null
        try {
            withContext(Dispatchers.IO) { resources.voices.load() }
            loaded = true
            val credentials = account?.let { withContext(Dispatchers.IO) { resources.preferences.load(it.fingerprint) } }
            if (credentials != null) { ak = credentials.keyId; sk = credentials.secret; project = credentials.project }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) {
            accessUnreadable = true
            feedback = feedback.report(origin, "本机账户资料或控制面凭据不可读；请重新填写 AK 和 SK 后保存。")
        }
        accessLoaded = true
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        samplePicker.deliver(uri); pickerResult++
    }
    LaunchedEffect(pickerResult, lifecycleState, frozenConfiguration.revision) {
        val uri = samplePicker.take(frozenConfiguration.revision,
            lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED), latestCurrent(frozenConfiguration))
        pickerPending = samplePicker.pending
        if (uri != null) { sampleUri = uri; sampleName = "已选择录音"; confirmation = null }
    }
    LaunchedEffect(sampleUri, lifecycleState, frozenConfiguration.revision) {
        val uri = sampleUri ?: return@LaunchedEffect
        if (!current()) return@LaunchedEffect
        val label = withContext(Dispatchers.IO) {
            runCatching {
                context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0)?.take(160) else null
                }
            }.getOrNull().orEmpty().ifBlank { "已选择录音" }
        }
        if (current() && sampleUri == uri) sampleName = label
    }
    var page by remember { mutableStateOf("LIST") }
    var parentPage by remember { mutableStateOf("LIST") }
    var accountParent by remember { mutableStateOf("LIST") }
    var step by remember { mutableIntStateOf(0) }
    var menu by remember { mutableStateOf(false) }
    var addMenu by remember { mutableStateOf(false) }
    var manualId by remember { mutableStateOf(false) }
    var advancedCreation by remember { mutableStateOf(false) }
    var agreed by remember { mutableStateOf(false) }
    var checkingId by remember(frozenConfiguration.revision) { mutableStateOf<String?>(null) }
    var voiceMenu by remember { mutableStateOf<PersonalVoices.Voice?>(null) }
    var accountKey by remember(resources, frozenConfiguration.revision) { mutableStateOf(frozenConfiguration.key) }
    // A visit may start before the encrypted read finishes. Editing is disabled until accessLoaded.
    val accessDraft = remember(resources, frozenConfiguration.revision, accessLoaded, page == "ACCOUNT") {
        if (page == "ACCOUNT" && accessLoaded && hasAccess && !accessUnreadable)
            DoubaoAccessDraft(frozenConfiguration.key, ak, sk)
        else DoubaoAccessDraft(frozenConfiguration.key)
    }
    val creationSlots = personalVoiceSlots(creationCandidates ?: voices, creating = true, postpaid = false)
        .filter { it.id.matches(Regex("S_[A-Za-z0-9_-]+")) }
    val creationSlotId = manualSlotId.trim().ifBlank { slotId }
    val importSlots = importCandidates.filter { it.canImport }.sortedBy { it.name }
        .filter { DoubaoVoiceIdentity.isPersonal(it.id) }
    val studio = remember(frozenConfiguration.revision) { StudioDraft() }
    val picked = visibleVoices.firstOrNull { it.id == studio.selectedId }
        ?: visibleVoices.firstOrNull { it.tts && it.demo.isNotBlank() } ?: visibleVoices.firstOrNull()
    val studioRows = visibleVoices.filter { studio.matches(it.name) }
    fun playDemo(voice: PersonalVoices.Voice) {
        if (!enabled || !current() || busy) return
        if (previewState.matches(voice.account, voice.id)) { preview.stop(); return }
        if (!voice.tts || voice.demo.isBlank()) return
        studio.selectedId = voice.id
        onPreviewRequest()
        execute(showCompletion = false) {
            check(current() && page == "LIST" && resources.voices.find(voice.id, speech!!) == voice)
            preview.toggle(speech!!, voice, studio.rate, studio.waveform)
        }
    }
    fun playText(voice: PersonalVoices.Voice) {
        val text = studio.text.trim()
        val speed = studio.rate
        if (!enabled || !voice.accepted || !voice.tts || text.isBlank() || !current()) return
        execute(showCompletion = false) {
            check(current() && page == "LIST" && resources.voices.find(voice.id, speech!!) == voice)
            onPreviewRequest()
            preview.playConfirmed(speech!!, voice, text, speed, studio.waveform)
        }
    }
    fun navigate(target: String) {
        if (!current() || busy) return
        clearPageFeedback()
        slotPicker = false; importSlotPicker = false; renameVoice = null; confirmation = null; menu = false; addMenu = false
        if (target == "SYNC") { parentPage = page; quota = null }
        if (target == "ACCOUNT") {
            accountParent = page
            accountKey = frozenConfiguration.key
        }
        projectPicker = false
        page = target
    }
    fun closeAccount() {
        accountKey = frozenConfiguration.key
        page = accountParent
    }
    fun saveAccount() {
        if (!current() || busy || !accessLoaded || page != "ACCOUNT" || !accessDraft.valid(accountKey)) return
        val key = accountKey.trim()
        val changingKey = key != frozenConfiguration.key
        if (changingKey && onAccountKeyChange == null) return
        if (!changingKey && accessUnreadable && accessDraft.empty) {
            feedback = feedback.report(feedback.visit, "同步凭据不可读，请重新填写 AK 和 SK 后保存。")
            return
        }
        val target = if (changingKey) frozenConfiguration.copy(key = key) else frozenConfiguration
        val preferred = if (!changingKey && accessDraft.ak.trim() == ak) project else "default"
        execute(if (accessDraft.empty) "账户未保存，请检查密钥后重试。" else DOUBAO_ACCESS_FAILURE) { report ->
            val origin = feedback.visit
            fun editing() = current() && feedback.visit == origin && page == "ACCOUNT"
            if (changingKey && VoiceAccountIdentity.from(target.speech()).key != key) {
                report("自定义请求头覆盖了 API Key，未更改账户。")
                return@execute
            }
            val saved = resources.saveDoubaoAccess(target, accessDraft, preferred, ::editing)
            currentCoroutineContext().ensureActive()
            check(editing())
            if (changingKey) {
                // The host replaces the entire page. Never publish the new pair to this revision.
                try { checkNotNull(onAccountKeyChange).invoke(key) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (problem: Exception) {
                    if (saved == null) throw problem
                    if (feedback.visit == origin && page == "ACCOUNT") feedback = feedback.report(origin,
                        "AK 和 SK 已加密保存，但 API Key 保存未确认，请返回核对。")
                }
            } else {
                if (saved != null) {
                    quota = null
                    ak = saved.keyId; sk = saved.secret; project = saved.project
                    accessUnreadable = false; projects = emptyList(); projectPicker = false
                }
                clearPageFeedback(); closeAccount()
                feedback = feedback.report(feedback.visit, "账户信息已加密保存在本机")
            }
        }
    }
    fun chooseProject() {
        if (!enabled || !current() || busy || page != "SYNC" || ak.isBlank() || sk.isBlank()) return
        val a = ak; val s = sk
        execute("项目获取失败或没有可访问的项目，请核对 AK／SK 与项目权限后重试。", showCompletion = false) {
            val origin = feedback.visit
            projects = emptyList(); projectPicker = false
            val fetched = resources.projects.list(a, s)
            currentCoroutineContext().ensureActive()
            check(current() && page == "SYNC" && ak == a && sk == s && feedback.visit == origin)
            check(fetched.any { it.allowed })
            projects = fetched; projectPicker = true
        }
    }
    fun selectProject(selected: VoiceProjectCatalog.Project) {
        if (!enabled || !current() || busy || page != "SYNC" || !projectPicker ||
            projects.none { it === selected && it.allowed }) return
        projectPicker = false; confirmation = null; feedback = feedback.clear()
        if (project == selected.name) return
        val a = ak; val s = sk
        execute("项目保存未确认，请检查本机存储后重新选择。", showCompletion = false) {
            val origin = feedback.visit
            withContext(Dispatchers.IO) {
                currentCoroutineContext().ensureActive()
                val fingerprint = account!!.fingerprint
                val stored = resources.preferences.load(fingerprint)
                check(stored != null && stored.keyId == a && stored.secret == s)
                currentCoroutineContext().ensureActive()
                resources.preferences.save(fingerprint, a, s, selected.name)
            }
            currentCoroutineContext().ensureActive()
            check(current() && page == "SYNC" && ak == a && sk == s && feedback.visit == origin)
            quota = null
            project = selected.name
        }
    }
    fun beginFlow(target: String) {
        if (!current() || busy) return
        name = ""; existingId = ""; slotId = ""; manualSlotId = ""; postpaid = false; sampleUri = null
        creationCandidates = null
        manualId = false; advancedCreation = false; agreed = false; step = 0
        samplePicker.invalidate(); pickerPending = false
        navigate(target)
    }
    fun back() {
        if (busy) { operation?.cancel(); feedback = feedback.report(feedback.visit, "正在停止等待，请稍候。"); return }
        clearPageFeedback()
        samplePicker.invalidate()
        slotPicker = false; importSlotPicker = false; renameVoice = null; confirmation = null; menu = false; addMenu = false; voiceMenu = null
        when {
            page == "ACCOUNT" -> closeAccount()
            page == "SYNC" -> { projectPicker = false; page = parentPage }
            page == "CREATE" && step > 0 -> { step--; agreed = false }
            page != "LIST" -> page = "LIST"
            else -> { operation?.cancel(); onBack() }
        }
    }
    PageBackStack(when (page) {
        "LIST" -> null
        "CREATE" -> "CREATE:$step"
        else -> page
    }, when {
        page == "ACCOUNT" -> accountParent.takeUnless { it == "LIST" }
        page == "SYNC" -> when (parentPage) {
            "LIST" -> null
            "CREATE" -> "CREATE:$step"
            else -> parentPage
        }
        page == "CREATE" && step > 0 -> "CREATE:${step - 1}"
        else -> null
    }) {
        BackHandler { back() }
        if (page == "ACCOUNT") {
            DoubaoAccountForm(accountKey, accessDraft,
                enabled = accessLoaded && !busy && lifecycleState == Lifecycle.State.RESUMED && current(),
                current = { current() && !busy && page == "ACCOUNT" }, keyEditable = onAccountKeyChange != null,
                busy = busy, onBack = ::back,
                onEdit = { accountKey = it; confirmation = null; feedback = feedback.clear() },
                onSave = ::saveAccount) {
                if (accessUnreadable) SettingsNote("本机账户资料或控制面凭据不可读；请重新填写 AK 和 SK 后保存。", error = true)
                if (lifecycleState == Lifecycle.State.RESUMED && !latestConfigurationCurrent()) SettingsNote("配置已变化，请退出后重新打开。", error = true)
                if (notice.isNotBlank()) SettingsNote(notice)
                previewState.error?.let { SettingsNote(it, error = true) }
            }
            return@PageBackStack
        }
        val title = when (page) {
            "SYNC" -> "同步音色名额"
            "IMPORT" -> "导入已有声音"; "CREATE" -> "用录音制作声音"; else -> "豆包语音"
        }
        key(page, if (page == "CREATE") step else 0) {
        VoicePersonalScaffold(title, ::back, enabled = !busy && current(),
            onSettings = if (page == "LIST") ({ if (current()) menu = true }) else null) {
            if (page == "LIST") {
                item {
                    val playing = picked != null && previewState.matches(picked.account, picked.id)
                    val custom = picked != null && picked.tts && picked.accepted
                    StudioCard(studio, false, picked?.name, picked?.let { "豆包 · ${voiceStatus(it)}" } ?: "豆包 · 声音复刻",
                        enabled && picked != null && picked.tts && (custom || picked.demo.isNotBlank()), playing,
                        playing && !previewState.loading, onPlay = {
                            if (picked != null) { if (custom) playText(picked) else playDemo(picked) }
                        }, onStop = { preview.stop() }, editable = custom)
                }
                item {
                    Row(Modifier.fillMaxWidth().padding(top = 14.dp)
                        .clip(RoundedCornerShape(22.dp)).background(studioSurface()),
                        verticalAlignment = Alignment.CenterVertically) {
                        DoubaoVoiceEntry("制作声音", DaiyuIcons.Voice, Modifier.weight(1f).testTag("voice-account-add"),
                            enabled) { beginFlow("CREATE") }
                        Spacer(Modifier.size(1.dp, 26.dp).background(assistantPreviewPalette().line))
                        DoubaoVoiceEntry("导入声音", DaiyuIcons.Import, Modifier.weight(1f).testTag("voice-account-import"),
                            enabled) { beginFlow("IMPORT") }
                    }
                }
                item { StudioLibraryHeader(studio, visibleVoices.size) }
                if (studioRows.isEmpty()) item {
                    StudioPanel(Modifier.testTag("voice-account-empty-message")) {
                        StudioHint(if (visibleVoices.isEmpty()) "还没有声音。可以用录音制作，或导入已有音色。" else "没有匹配的声音。")
                    }
                }
                items(studioRows.size, key = { studioRows[it].id }) { index ->
                    val voice = studioRows[index]
                    val playing = previewState.matches(voice.account, voice.id)
                    StudioVoiceRow(voice.id, voice.name,
                        if (checkingId == voice.id) "正在查询制作状态…" else voiceStatus(voice),
                        picked == voice, playing, playing && !previewState.loading, enabled,
                        voice.tts && voice.demo.isNotBlank(), index == 0, index == studioRows.lastIndex,
                        onSelect = {
                            if (current() && !busy && picked != voice) {
                                preview.stop(); studio.selectedId = voice.id
                            }
                        }, onPlay = { playDemo(voice) }, onMore = { if (current() && !busy) voiceMenu = voice })
                    if (voice.tts && !voice.accepted) SettingsRow("确认音色，允许正式合成", summary = "可能产生音色费用",
                        showChevron = true, onClick = if (!enabled) null else ({
                            ask("我有权使用此声音，并同意正式合成可能产生音色费用", voiceConsent = true) {
                                withContext(Dispatchers.IO) { resources.voices.accept(voice) }
                            }
                        }))
                }
            }
            if (page == "CREATE") item { StudioSteps(step) }
            if (page == "SYNC") {
                val slots = quota
                item { StudioPanel(Modifier.testTag("voice-sync-project-card")) {
                    StudioItem("当前项目", summary = if (hasAccess) project else "未配置", icon = DaiyuIcons.Folder,
                        onClick = if (enabled && hasAccess) ({ chooseProject() }) else null)
                    if (slots != null) StudioQuotaStats(slots)
                    else StudioHint(when {
                        !accessLoaded -> "正在读取本机账户资料…"
                        accessUnreadable -> "本机同步凭据不可读，请重新填写 AK 和 SK 后保存。"
                        !hasAccess -> "请先在声音复刻账户中配置 API Key、AK 和 SK。"
                        else -> "读取后将显示此项目的音色名额。"
                    }, Modifier.padding(horizontal = 12.dp))
                } }
                item { Box(Modifier.testTag("voice-sync-read-card")) {
                    if (!hasAccess) StudioButton("前往配置账户", Modifier.fillMaxWidth(), accessLoaded && !busy && current()) { navigate("ACCOUNT") }
                    else StudioAction(if (busy) "正在读取…" else "读取我的名额", onClick = if (!enabled || !hasAccess || project.isBlank()) null else ({
                        val a = ak; val s = sk; val p = project
                        execute("名额读取失败，请手动重试；若持续失败，请检查网络或本机存储。", showCompletion = false) { report ->
                            check(current() && page == "SYNC" && ak == a && sk == s && project == p)
                            val origin = feedback.visit
                            quota = null
                            val count = resources.voices.importPurchased(speech!!, a, s, p) { result ->
                                if (current() && page == "SYNC" && feedback.visit == origin && ak == a && sk == s && project == p) quota = result
                            }
                            if (count == 0) report("本项目未找到名额；请核对项目与语音 API Key。")
                        }
                    }))
                } }
                item {
                    Row(Modifier.fillMaxWidth().padding(vertical = 7.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        Text(if (slots != null) "已同步 · $project" else "API Key 须与项目匹配", modifier = Modifier.weight(1f).padding(start = 6.dp),
                            color = app.daiyu.android.ui.screens.assistants.assistantPreviewPalette().toolbar, fontSize = 12.sp)
                        StudioLink("声音复刻账户") { if (!busy && current()) navigate("ACCOUNT") }
                    }
                }
                item { StudioPanel(Modifier.testTag("voice-sync-console-card")) {
                    StudioItem("打开火山访问密钥管理", icon = DaiyuIcons.Key, onClick = {
                        if (!busy && current()) uriHandler.openUri("https://console.volcengine.com/iam/keymanage/")
                    })
                } }
                if (slots != null && slots.isNotEmpty()) {
                    item { StudioCaption("音色名额", project) }
                    items(slots.size) { i ->
                        val slot = slots[i]
                        StudioQuotaRow(slot, i, slots.size) { if (!busy && current()) detailSlot = slot }
                    }
                    item { StudioHint("点击名额查看详情。导入已有声音不会消耗制作次数。") }
                }
            }
            if (page == "IMPORT") item {
                StudioImportMode(manualId, enabled) { manual ->
                    manualId = manual; existingId = ""; confirmation = null; feedback = feedback.clear()
                }
                if (!manualId) StudioPanel {
                    StudioItem("选取我的名额", summary = importSlots.withIndex().firstOrNull { it.value.id == existingId }
                        ?.let { personalVoiceSlotTitle(it.value, it.index) + " · " + it.value.id } ?: existingId.ifBlank { "从复刻账户中选择" },
                        icon = DaiyuIcons.Id, onClick = if (!enabled) null else ({
                            if (current() && !busy) {
                                importCandidates = emptyList(); importSlotPicker = true
                                if (ak.isNotBlank() && sk.isNotBlank() && project.isNotBlank()) {
                                    val a = ak; val s = sk; val p = project
                                    execute("已复刻名额查询失败，请检查账户与项目后重试。") { report ->
                                        val origin = feedback.visit
                                        val fetched = resources.voices.listImportable(speech!!, a, s, p)
                                        currentCoroutineContext().ensureActive()
                                        check(current() && page == "IMPORT" && importSlotPicker && feedback.visit == origin &&
                                            ak == a && sk == s && project == p)
                                        importCandidates = fetched
                                        report(if (fetched.isEmpty()) "云端暂无可导入的已复刻声音。" else "请选择已复刻的声音。")
                                    }
                                }
                            }
                        }))
                } else {
                    StudioPanel {
                        AccountField("已有音色 ID", existingId, busy) { existingId = it; confirmation = null }
                        StudioHint("从豆包控制台复制已复刻成功的音色 ID。API Key 与音色须属于同一项目。")
                    }
                    StudioPanel { StudioItem("打开豆包控制台", icon = DaiyuIcons.Globe, onClick = {
                        if (current()) uriHandler.openUri("https://console.volcengine.com/speech/app")
                    }) }
                }
                StudioPanel { AccountField("备注名称（可空）", name, busy) { name = it.take(80); confirmation = null } }
                StudioAction("导入声音", onClick = if (!enabled || !DoubaoVoiceIdentity.isPersonal(existingId.trim())) null else ({
                        val id = existingId; val n = name
                        execute {
                            val origin = feedback.visit
                            resources.voices.importExisting(speech!!, id, n)
                            currentCoroutineContext().ensureActive()
                            check(current() && feedback.visit == origin)
                            studio.clearSearch(); studio.selectedId = id.trim()
                            clearPageFeedback(); page = "LIST"
                            feedback = feedback.report(feedback.visit, "声音已导入；没有重新制作。")
                        }
                }))
                StudioHint("导入后会出现在「我的声音」里，不会改变朗读设置。")
            }
            if (page == "CREATE" && step == 0) {
                item { StudioPanel(Modifier.testTag("voice-create-name-card")) {
                    AccountField("声音名称", name, busy) { name = it.take(80); confirmation = null }
                } }
                if (!postpaid) item { StudioCaption("音色名额") }
                if (!postpaid && manualSlotId.isBlank()) item { StudioPanel(Modifier.testTag("voice-create-sync-card")) {
                    StudioItem("选择音色名额", summary = creationSlots
                        .withIndex().firstOrNull { it.value.id == slotId }
                        ?.let { personalVoiceSlotTitle(it.value, it.index) + " · " + it.value.id } ?: slotId.ifBlank { "从复刻账户中选取" },
                        icon = DaiyuIcons.Id, onClick = if (!enabled) null else ({
                            if (current() && !busy) {
                                if (ak.isNotBlank() && sk.isNotBlank() && project.isNotBlank()) {
                                    creationCandidates = emptyList(); slotPicker = true
                                    val a = ak; val s = sk; val p = project
                                    execute("音色名额查询失败，请重新打开后重试。", showCompletion = false) { report ->
                                        val origin = feedback.visit
                                        val fetched = resources.voices.listTrainingSlots(speech!!, a, s, p)
                                        currentCoroutineContext().ensureActive()
                                        check(current() && page == "CREATE" && step == 0 && slotPicker &&
                                            feedback.visit == origin && !postpaid && manualSlotId.isBlank() &&
                                            ak == a && sk == s && project == p)
                                        creationCandidates = fetched
                                        if (fetched.isEmpty()) report("云端暂无可用音色名额。")
                                    }
                                } else {
                                    creationCandidates = null
                                    if (resources.voices.state.value.any { it.account == account?.fingerprint &&
                                        it.id.matches(Regex("S_[A-Za-z0-9_-]+")) }) slotPicker = true
                                    else navigate("SYNC")
                                }
                            }
                        }))
                } }
                if (manualSlotId.isBlank()) item { StudioPanel(Modifier.testTag("voice-create-advanced-card")) {
                    SettingsRow("高级：新建后付费音色", onClick = if (!enabled) null else ({ advancedCreation = !advancedCreation }), trailing = {
                        DaiyuIcon(DaiyuIcons.ChevronRight, if (advancedCreation) "收起" else "展开",
                            modifier = Modifier.settingsDisclosureRotation(advancedCreation),
                            tint = MiuixTheme.colorScheme.onSurfaceVariantSummary, size = 20.dp)
                    })
                    SettingsExpandableContent(advancedCreation) {
                        SettingsSwitchRow("新建后付费音色", postpaid, enabled = enabled) {
                            postpaid = it
                            if (it) { slotId = ""; manualSlotId = ""; manualId = false }
                            confirmation = null
                        }
                    }
                } }
                if (!postpaid && slotId.isBlank()) item { StudioPanel(Modifier.testTag("voice-create-manual-card")) {
                    SettingsRow("备用方式：从控制台复制 ID", onClick = if (busy) null else ({ manualId = !manualId }), trailing = {
                        DaiyuIcon(DaiyuIcons.ChevronRight, if (manualId) "收起" else "展开",
                            modifier = Modifier.settingsDisclosureRotation(manualId),
                            tint = MiuixTheme.colorScheme.onSurfaceVariantSummary, size = 20.dp)
                    })
                    SettingsExpandableContent(manualId) {
                        SettingsRow("打开豆包控制台", onClick = { if (current()) uriHandler.openUri("https://console.volcengine.com/speech/app") })
                        AccountField("名额 ID", manualSlotId, busy) { manualSlotId = it; slotId = ""; postpaid = false; confirmation = null }
                    }
                } }
                item { StudioHint(when {
                    postpaid -> "新建后付费音色可能产生费用。"
                    creationSlots.any { it.id == creationSlotId && !it.unused } -> "重新制作会覆盖已有声音并消耗制作次数，请核对名额。"
                    else -> "每次制作消耗所选名额的一次制作机会。"
                }) }
                item { Box(Modifier.testTag("voice-create-next-sample-card")) {
                    StudioAction("下一步：选择录音", onClick = if (!enabled || name.isBlank() || (!postpaid && (!creationSlotId.matches(Regex("S_[A-Za-z0-9_-]+")) || voices.firstOrNull { it.id == creationSlotId }?.canTrain == false))) null else ({
                        if (postpaid) { clearPageFeedback(); step = 1; agreed = false }
                        else {
                            val id = creationSlotId; val a = ak; val s = sk; val p = project
                            execute("名额校验失败，请检查账户与项目后重试。") { report ->
                                val origin = feedback.visit
                                val remote = resources.voices.findTrainingSlot(speech!!, id, a, s, p)
                                currentCoroutineContext().ensureActive()
                                check(current() && page == "CREATE" && step == 0 && !postpaid &&
                                    creationSlotId == id && ak == a && sk == s && project == p && feedback.visit == origin)
                                val message = when {
                                    remote == null -> "没有该名额 ID"
                                    !remote.canTrain -> "该名额正在制作、已锁定或次数已用完"
                                    else -> null
                                }
                                if (message != null) {
                                    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                                    report(message)
                                } else { clearPageFeedback(); step = 1; agreed = false }
                            }
                        }
                    }))
                } }
            }
            if (page == "CREATE" && step == 1) {
                item { StudioPanel(Modifier.testTag("voice-create-sample-card")) {
                    Box(Modifier.padding(start = 14.dp, end = 14.dp, top = 10.dp)) { StudioCaption("制作素材") }
                    StudioUpload(if (sampleUri == null) "选择本地录音" else "重新选择录音",
                        if (sampleUri == null) "从设备选择单人录音" else sampleName, "voice-training-sample", onClick = if (!enabled || pickerPending) null else ({
                            if (samplePicker.begin(frozenConfiguration.revision)) {
                                pickerPending = true
                                try { picker.launch("audio/*") }
                                catch (_: Exception) { samplePicker.deliver(null); pickerPending = samplePicker.pending; pickerResult++; feedback = feedback.report(feedback.visit, "未能打开录音选择器") }
                            }
                        }))
                } }
                item { StudioPanel {
                    StudioItem("怎样录制更清晰？", "在安静的房间只录一个人的声音。保持自然语速，避开背景音乐、回声和长时间停顿。", DaiyuIcons.Voice)
                } }
                item { Box(Modifier.testTag("voice-create-next-confirm-card")) {
                    StudioAction("下一步：确认制作", back = ::back, onClick = if (!enabled || sampleUri == null) null else ({ clearPageFeedback(); step = 2; agreed = false }))
                } }
                item { StudioHint("选取录音不会立即上传，确认制作后才会提交。") }
            }
            if (page == "CREATE" && step == 2) {
                item { StudioPanel(Modifier.testTag("voice-create-summary-card")) {
                    StudioLine("声音名称", name)
                    StudioLine("音色名额", if (postpaid) "新建后付费音色" else creationSlotId)
                    if (!postpaid) creationSlots.find { it.id == creationSlotId }?.remaining?.takeIf { it > 0 }?.let {
                        StudioLine("剩余制作次数", "$it 次 → ${it - 1} 次")
                    }
                } }
                item { StudioPanel { StudioItem("制作录音", sampleName, DaiyuIcons.Voice, onClick = if (busy) null else ::back) } }
                item { StudioPanel(Modifier.testTag("voice-create-consent-card")) {
                    SettingsSwitchRow("我有权使用此录音并同意本次上传制作", agreed, enabled = enabled) { agreed = it }
                } }
                item { Box(Modifier.testTag("voice-create-submit-card")) {
                    StudioAction("确认上传并制作", Modifier.testTag("voice-training-submit"), back = ::back, onClick = if (!enabled || !agreed || sampleUri == null) null else ({
                        val uri = sampleUri!!; val n = name; val slot = if (postpaid) null else creationSlotId
                        execute("制作结果未知，请先在原音色菜单查询状态，以免重复提交。") { report ->
                            val origin = feedback.visit
                            val sample = try { PersonalVoices.readSample(context, uri) }
                            catch (cancelled: CancellationException) { throw cancelled }
                            catch (_: Exception) {
                                report("录音读取失败，请检查文件格式、大小与访问权限。")
                                return@execute
                            }
                            try {
                                currentCoroutineContext().ensureActive()
                                if (!current() || feedback.visit != origin) throw CancellationException("account_page_changed")
                                val id = resources.voices.create(speech!!, sample, n, slot, confirmed = true)
                                currentCoroutineContext().ensureActive()
                                check(current() && feedback.visit == origin)
                                studio.clearSearch(); studio.selectedId = id
                                clearPageFeedback(); page = "LIST"; step = 0
                                val listVisit = feedback.visit
                                val created = resources.voices.find(id, speech)
                                if (created != null && created.needsCreationCheck) {
                                    checkingId = id
                                    try {
                                        resources.voices.checkCreationOnce(created, speech) {
                                            current() && page == "LIST" && feedback.visit == listVisit
                                        }
                                    } finally { checkingId = null }
                                }
                            } finally { sample.clear(); sampleUri = null; agreed = false }
                        }
                    }))
                } }
            }
            if (lifecycleState == Lifecycle.State.RESUMED && !latestConfigurationCurrent()) item { SettingsNote("配置已变化，请退出后重新打开。", error = true) }
            if (notice.isNotBlank()) item { SettingsNote(notice) }
            previewState.error?.let { value -> item { SettingsNote(value, error = true) } }
        }
        }
        if (page == "SYNC") detailSlot?.let { slot ->
            ChatSelectionSheet(if (slot.unused) "空闲名额" else slot.name, onDismiss = { detailSlot = null }, showCloseButton = false) {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                    StudioLine("音色 ID", slot.id)
                    StudioLine("状态", voiceStatus(slot))
                    StudioLine("剩余制作次数", if (slot.remaining >= 0) "${slot.remaining} 次" else "待查询")
                    if (slot.canTrain) StudioButton("用此名额制作", Modifier.fillMaxWidth(), enabled) {
                        if (enabled && current() && !busy && slot.account == account?.fingerprint) {
                            detailSlot = null; beginFlow("CREATE"); slotId = slot.id
                        }
                    }
                }
            }
        }
        if (menu) VoiceAccountSettingsSheet(
            onSelect = { navigate(it) }, onDismiss = { menu = false }, isEnabled = { !busy && current() })
        if (addMenu) VoiceAddSheet(
            onSelect = { beginFlow(it) }, onDismiss = { addMenu = false }, isEnabled = { !busy && current() })
        if (slotPicker && page == "CREATE" && step == 0) VoiceTonePicker(
            singleList = true,
            title = "选择音色名额", selectedId = if (postpaid) "" else slotId,
            options = creationSlots.mapIndexed { index, voice ->
                VoiceToneOption(voice.id, personalVoiceSlotTitle(voice, index), category = "个人音色",
                    summary = voice.id + " · " + voiceSlotSummary(voice),
                    enabled = enabled && voice.canTrain, tag = "voice-create-slot:${voice.id}")
            },
            onDismiss = { slotPicker = false; operation?.cancel() },
            modifier = Modifier.testTag("voice-create-slot-picker"),
            message = when {
                busy -> "正在查询云端音色名额…"
                creationSlots.isEmpty() -> notice.ifBlank { "云端暂无可用音色名额。" }
                else -> null
            },
            onSelect = { id ->
                val voice = creationSlots.firstOrNull { it.id == id }
                if (voice != null && enabled && !busy && current() && page == "CREATE" && step == 0 &&
                    creationSlots.any { it.account == account?.fingerprint && it.id == voice.id && it.canTrain }) {
                    slotId = voice.id; manualSlotId = ""; postpaid = false; manualId = false; confirmation = null; slotPicker = false
                }
            },
        )
        if (importSlotPicker && page == "IMPORT") VoiceTonePicker(
            singleList = true,
            title = "选取我的名额", selectedId = existingId,
            options = importSlots.mapIndexed { index, voice ->
                VoiceToneOption(voice.id, personalVoiceSlotTitle(voice, index), category = "个人音色",
                    summary = voice.id + " · " + (if (voice.status == 4) "已激活" else "复刻成功"),
                    enabled = enabled, tag = "voice-import-slot:${voice.id}")
            },
            onDismiss = { importSlotPicker = false; operation?.cancel() },
            modifier = Modifier.testTag("voice-import-slot-picker"),
            message = when {
                busy -> "正在查询云端已复刻声音…"
                ak.isBlank() || sk.isBlank() || project.isBlank() -> "请先保存同步账户信息，以查询云端已复刻的名额。"
                importSlots.isEmpty() -> notice.ifBlank { "云端暂无可导入的已复刻声音。" }
                else -> null
            },
            extraContent = {
                if (!busy && (ak.isBlank() || sk.isBlank() || project.isBlank())) {
                    SettingsRow("同步音色名额", showChevron = true, onClick = if (!enabled) null else ({ navigate("SYNC") }))
                }
            },
            onSelect = { id ->
                val voice = importSlots.firstOrNull { it.id == id }
                if (voice != null && enabled && !busy && current() && page == "IMPORT" &&
                    importCandidates.any { it.account == account?.fingerprint && it.id == voice.id && it.canImport }) {
                    existingId = voice.id; confirmation = null; importSlotPicker = false
                }
            },
        )
        if (projectPicker && page == "SYNC") ChatSelectionSheet("选择项目", onDismiss = { projectPicker = false },
            showCloseButton = false, titleFontSize = 18.sp) {
            Column(Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState())) {
                projects.forEach { item -> SettingsRadioRow(item.displayName, project == item.name,
                    enabled = item.allowed && !busy, summary = listOfNotNull(
                        item.name.takeIf { it != item.displayName },
                        "无此项目访问权限".takeIf { !item.allowed },
                    ).joinToString(" · ").ifBlank { null }) {
                    selectProject(item)
                } }
            }
        }
        voiceMenu?.let { pending ->
            voices.firstOrNull { it.account == pending.account && it.id == pending.id }
        }?.let { voice ->
            VoiceChoiceDialog(voice.name, listOf("QUERY" to "查看状态", "RENAME" to "修改名称", "REMOVE" to "移除本机记录"), "",
                onSelect = { action ->
                    voiceMenu = null
                    val latestVoice = resources.voices.state.value.firstOrNull { it.account == voice.account && it.id == voice.id }
                    if (enabled && current() && latestVoice != null) when (action) {
                        "QUERY" -> execute { resources.voices.refresh(latestVoice, speech!!) }
                        "RENAME" -> renameVoice = latestVoice
                        "REMOVE" -> if (!latestVoice.uncertain) ask(null) {
                            preview.stop(); withContext(Dispatchers.IO) { resources.voices.removeLocal(latestVoice) }
                        }
                    }
                }, onDismiss = { voiceMenu = null },
                isEnabled = { action -> enabled && (action != "REMOVE" || !voice.uncertain) })
        }
        renameVoice?.let { pending ->
            voices.firstOrNull { it.account == pending.account && it.id == pending.id }
        }?.let { voice ->
            key(voice.account, voice.id) {
                VoiceTextDialog("修改名称", voice.name,
                    onSave = { value ->
                        if (enabled && current() && value.isNotBlank()) {
                            feedback = feedback.nextVisit()
                            val origin = feedback.visit
                            busy = true
                            operation = scope.launch {
                                try {
                                    withContext(Dispatchers.IO) { resources.voices.renameLocal(voice, value) }
                                    if (current() && feedback.visit == origin) renameVoice = null
                                } catch (cancelled: CancellationException) { throw cancelled }
                                catch (failure: Exception) {
                                    if (current()) feedback = feedback.report(origin, voiceAccountFailure(failure, null))
                                } finally { busy = false }
                            }
                        }
                    }, onDismiss = { renameVoice = null })
            }
        }
        confirmation?.let { pending ->
            val confirm = {
                if (confirmation === pending && enabled && feedback.visit == pending.visit) execute(pending.failureNotice, block = pending.action)
            }
            if (pending.label == null) VoiceLocalRemovalSheet(onConfirm = confirm, onDismiss = { confirmation = null })
            else if (pending.voiceConsent) VoiceConsentDialog(pending.label,
                onConfirm = confirm, onDismiss = { confirmation = null })
            else DaiyuConfirmDialog("确认本次操作", pending.label, "确认", false,
                onConfirm = confirm, onDismiss = { confirmation = null })
        }
    }
}

@Composable
private fun AccountField(label: String, value: String, readOnly: Boolean, onChange: (String) -> Unit) {
    StudioInput(label, value, !readOnly, onChange)
}

internal fun voiceStatus(voice: PersonalVoices.Voice): String = when {
    voice.uncertain -> "提交结果未知，请在菜单中查看状态，勿重复提交"
    voice.catalogState == "Expired" -> "已到期"
    voice.catalogState == "Reclaimed" -> "已回收"
    voice.status == 1 || voice.catalogState == "Training" -> "训练中"
    voice.status == 3 -> "训练失败"
    voice.status == 4 || voice.catalogState == "Active" -> "已激活，无法再次制作"
    voice.status == 2 || voice.catalogState == "Success" -> "训练成功"
    voice.remaining == 0 -> "制作次数已用完"
    voice.unused -> "未使用名额"
    voice.status == 0 -> "未找到音色"
    voice.error.isNotBlank() -> "状态查询失败，请重试"
    else -> "待查询"
}

internal fun voiceSlotSummary(voice: PersonalVoices.Voice): String =
    voiceStatus(voice) + (if (voice.remaining >= 0) " · 剩余 ${voice.remaining} 次" else " · 次数待查询") +
        if (voice.showInMyVoices && voice.canTrain) " · 再次制作消耗本名额次数并覆盖已有声音" else ""

internal fun personalVoiceSlots(voices: List<PersonalVoices.Voice>, creating: Boolean, postpaid: Boolean): List<PersonalVoices.Voice> =
    voices.filter { if (creating) !postpaid && it.id.startsWith("S_") else !it.unused }
        .sortedWith(compareBy<PersonalVoices.Voice> { it.unused }.thenBy { it.name })

internal fun personalVoiceSlotTitle(voice: PersonalVoices.Voice, index: Int): String =
    if (voice.name == voice.id) "音色名额 ${index + 1}" else voice.name

@Composable
private fun DoubaoVoiceEntry(
    label: String, icon: ImageVector, modifier: Modifier, enabled: Boolean, onClick: () -> Unit,
) {
    val c = assistantPreviewPalette()
    Row(modifier.alpha(if (enabled) 1f else .52f)
        .clickable(enabled = enabled, role = Role.Button, onClick = onClick).heightIn(min = 70.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(35.dp).background(c.fieldBackground, CircleShape), contentAlignment = Alignment.Center) {
            Icon(icon, null, Modifier.size(20.dp), tint = c.accent)
        }
        Text(label, color = c.text, fontSize = 14.sp, fontWeight = FontWeight.Medium)
    }
}
