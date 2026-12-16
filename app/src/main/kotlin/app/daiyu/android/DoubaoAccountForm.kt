package app.daiyu.android

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Article
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.NorthEast
import androidx.compose.material.icons.outlined.ViewAgenda
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.ui.components.DaiyuConfirmDialog
import app.daiyu.android.ui.haptics.clickable
import app.daiyu.android.ui.haptics.selectable
import app.daiyu.android.ui.icons.DaiyuIcons
import app.daiyu.android.ui.navigation.PageBackHandler
import app.daiyu.android.ui.screens.assistants.assistantPreviewPalette
import app.daiyu.android.ui.screens.settings.LocalSettingsPageStyle
import app.daiyu.android.ui.screens.settings.SettingsNote
import app.daiyu.android.ui.screens.settings.SettingsTextField
import app.daiyu.android.ui.screens.settings.settingsPageBackground
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import app.daiyu.android.voice.account.VoiceAccountIdentity
import app.daiyu.android.voice.account.VoiceAccountResources
import app.daiyu.android.voice.account.VoiceCatalogPreferences
import app.daiyu.android.voice.account.VoiceProjectCatalog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

// Only the original account may display its local pair. Keep the baseline in memory for this visit.
internal class DoubaoAccessDraft(
    private val savedKey: String = "",
    private val savedAk: String = "",
    private val savedSk: String = "",
) {
    var ak by mutableStateOf(savedAk)
        private set
    var sk by mutableStateOf(savedSk)
        private set
    private var owner by mutableStateOf(if (savedAk.isBlank() && savedSk.isBlank()) "" else savedKey.trim())
    val hasSavedPair get() = savedAk.isNotBlank() && savedSk.isNotBlank()
    val empty get() = ak.isBlank() && sk.isBlank()
    fun mismatched(key: String) = owner.isNotEmpty() && owner != key.trim()
    fun original(key: String) = key.trim() == savedKey.trim()
    fun changed(key: String) = if (original(key)) ak.trim() != savedAk || sk.trim() != savedSk else !empty
    fun valid(key: String) = key.isNotBlank() && !mismatched(key) && ak.isBlank() == sk.isBlank() &&
        !(empty && changed(key))

    fun switchKey(key: String) {
        owner = ""
        if (original(key)) edit(key, savedAk, savedSk) else edit(key, "", "")
    }

    fun edit(key: String, id: String = ak, secret: String = sk) {
        ak = id
        sk = secret
        if (empty) owner = "" else if (owner.isEmpty()) owner = key.trim()
    }
}

private enum class AccountGroup { Speech, Access }
private enum class AccountDecision(val title: String) {
    Discard("放弃未保存的修改？"),
    ChangeKey("更改 API Key 并清空待保存的 AK、SK？"),
    ChangeId("更改 AK 并清空待保存的 SK？"),
}

@Composable
internal fun DoubaoAccountForm(
    apiKey: String,
    access: DoubaoAccessDraft,
    enabled: Boolean,
    current: () -> Boolean,
    busy: Boolean,
    onBack: () -> Unit,
    keyEditable: Boolean = true,
    onEdit: (String) -> Unit,
    onSave: () -> Unit,
    notices: @Composable () -> Unit,
) {
    val uri = LocalUriHandler.current
    val focus = LocalFocusManager.current
    var compact by remember { mutableStateOf(false) }
    var expanded by remember { mutableStateOf<AccountGroup?>(null) }
    var attempted by remember { mutableStateOf(false) }
    var decision by remember { mutableStateOf<AccountDecision?>(null) }
    var replacement by remember { mutableStateOf("") }
    val keyChanged = !access.original(apiKey)
    val pairChanged = access.changed(apiKey)
    val dirty = keyChanged || pairChanged
    val valid = access.valid(apiKey)
    val canSave = enabled && !busy && dirty && (keyEditable || !keyChanged)
    val pairFilled = access.ak.isNotBlank() && access.sk.isNotBlank() && !access.mismatched(apiKey)
    val missingKey = attempted && apiKey.isBlank()
    val badPair = attempted && !missingKey && !valid

    fun ask(action: AccountDecision, value: String = "") {
        focus.clearFocus()
        replacement = value
        decision = action
    }
    fun back() {
        if (dirty && !busy) ask(AccountDecision.Discard) else onBack()
    }
    // The parent owns clean navigation. Block predictive dismissal while a draft needs a decision.
    PageBackHandler(enabled = dirty || busy, previewEnabled = false) { back() }
    fun editKey(value: String) {
        if (!enabled || !keyEditable || !current()) return
        if (value.trim() != apiKey.trim()) {
            if (pairChanged && !access.empty) return ask(AccountDecision.ChangeKey, value)
            access.switchKey(value)
        }
        attempted = false
        onEdit(value)
    }
    fun editAccess(id: String, secret: String) {
        if (!enabled || !current()) return
        if (id != access.ak && access.sk.isNotBlank()) {
            ask(AccountDecision.ChangeId, id)
        } else {
            attempted = false
            access.edit(apiKey, id, secret)
            onEdit(apiKey)
        }
    }
    fun save() {
        if (!canSave || !current()) return
        if (!access.valid(apiKey)) {
            attempted = true
            expanded = if (apiKey.isBlank()) AccountGroup.Speech else AccountGroup.Access
            return
        }
        focus.clearFocus()
        onSave()
    }
    val c = assistantPreviewPalette()
    val background = if (c.dark && MiuixTheme.colorScheme.background != Color.Black) Color(0xFF17151E)
        else settingsPageBackground()
    val title = "声音复刻账户"
    app.daiyu.android.diagnostics.ObserveFrameContext("screen", title)
    CompositionLocalProvider(LocalSettingsPageStyle provides true) {
        BoxWithConstraints(Modifier.fillMaxSize().testTag("voice-account").background(background).safeDrawingPadding(),
            contentAlignment = Alignment.TopCenter) {
            val small = maxWidth < 370.dp
            val gutter = if (small) 13.dp else 17.dp
            Column(Modifier.widthIn(max = 512.dp + gutter * 2).fillMaxSize()) {
                // Local function references compare equal across drafts; the remembered click
                // handlers need fresh captures when dirty or apiKey changes.
                AccountToolbar(title, small, busy, canSave, { back() }, { save() })
                Column(Modifier.fillMaxSize().testTag("page:$title").verticalScroll(rememberScrollState())
                    .padding(horizontal = gutter).padding(bottom = 26.dp)) {
                    AccountModes(compact, small, enabled) {
                        if (current() && compact != it) {
                            focus.clearFocus()
                            compact = it
                            expanded = null
                        }
                    }
                    fun toggle(group: AccountGroup) {
                        if (!current()) return
                        focus.clearFocus()
                        expanded = if (expanded == group) null else group
                    }
                    // Recreate only the editors on a presentation change, never the credential draft.
                    key(compact, decision, busy) {
                        AccountCard(AccountGroup.Speech, small, compact, expanded, enabled, apiKey.isNotBlank(),
                            changed = keyChanged, onToggle = { toggle(AccountGroup.Speech) }, onLink = {
                                if (current()) uri.openUri("https://console.volcengine.com/speech/app")
                            }) {
                            AccountSecret("API Key", "填写 API Key", apiKey, enabled && keyEditable,
                                small, keyChanged, missingKey, ::editKey)
                            if (missingKey) SettingsNote("请填写 API Key。", error = true)
                        }
                        AccountCard(AccountGroup.Access, small, compact, expanded, enabled, pairFilled,
                            changed = pairChanged, onToggle = { toggle(AccountGroup.Access) }, onLink = {
                                if (current()) uri.openUri("https://console.volcengine.com/iam/keymanage/")
                            }) {
                            key(access, keyChanged) {
                                AccountSecret("AK", "Access Key ID", access.ak, enabled, small, pairChanged && access.ak.isNotBlank(),
                                    badPair && access.ak.isBlank()) { editAccess(it, access.sk) }
                                Spacer(Modifier.height(11.dp))
                                AccountSecret("SK", "Secret Access Key", access.sk, enabled, small, pairChanged && access.sk.isNotBlank(),
                                    badPair && access.sk.isBlank()) { editAccess(access.ak, it) }
                            }
                            if (access.mismatched(apiKey)) SettingsNote("API Key 已变更。请清空两项后重新填写。", error = true)
                            else if (badPair && access.original(apiKey) && access.hasSavedPair) {
                                SettingsNote("请填写完整的 AK 和 SK，留空不会删除已保存的密钥。", error = true)
                            } else if (badPair) SettingsNote("请同时填写 AK 和 SK，或将两项都留空。", error = true)
                        }
                    }
                    notices()
                }
            }
        }
    }
    decision?.let { action ->
        val discard = action == AccountDecision.Discard
        fun dismiss() { decision = null; replacement = "" }
        DaiyuConfirmDialog(action.title, "", if (discard) "放弃" else "确认更改", destructive = true,
            preview = true, showCloseButton = false, onDismiss = ::dismiss, onConfirm = {
                if (decision == action && !busy) {
                    val value = replacement
                    dismiss()
                    if (discard) onBack()
                    else if (enabled && current()) {
                        attempted = false
                        if (action == AccountDecision.ChangeKey) {
                            access.switchKey(value)
                            onEdit(value)
                        } else {
                            access.edit(apiKey, value, "")
                            onEdit(apiKey)
                        }
                    }
                }
            })
    }
}

@Composable
private fun AccountToolbar(title: String, small: Boolean, busy: Boolean, canSave: Boolean,
    onBack: () -> Unit, onSave: () -> Unit) {
    val c = assistantPreviewPalette()
    val ink = if (c.dark) c.text else Color(0xFF292932)
    val accent = if (c.dark) c.accent else Color(0xFF71578D)
    Row(Modifier.fillMaxWidth().heightIn(min = if (small) 58.dp else 62.dp).padding(horizontal = if (small) 9.dp else 13.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(46.dp).clip(CircleShape).clickable(enabled = !busy, role = Role.Button, onClick = onBack),
            contentAlignment = Alignment.Center) { Icon(DaiyuIcons.Back, "返回", Modifier.size(26.dp), tint = ink) }
        Text(title, Modifier.weight(1f), color = ink, fontSize = if (small) 17.sp else 18.sp,
            fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Box(Modifier.size(46.dp).testTag("voice-account-save").clip(CircleShape)
            .clickable(enabled = canSave && !busy, role = Role.Button, onClick = onSave),
            contentAlignment = Alignment.Center) {
            if (busy) CircularProgressIndicator(Modifier.size(18.dp).semantics { contentDescription = "保存中" },
                color = accent, strokeWidth = 2.dp)
            else Icon(DaiyuIcons.Check, "保存", Modifier.size(22.dp),
                tint = if (canSave) accent else if (c.dark) c.muted else Color(0xFFB3B2BE))
        }
    }
}

@Composable
private fun AccountModes(compact: Boolean, small: Boolean, enabled: Boolean, select: (Boolean) -> Unit) {
    val c = assistantPreviewPalette()
    val surface = studioSurface()
    BoxWithConstraints(Modifier.fillMaxWidth().padding(top = if (small) 1.dp else 4.dp, bottom = if (small) 15.dp else 18.dp),
        contentAlignment = Alignment.Center) {
        val width = minOf(maxWidth, if (small) 190.dp else 212.dp)
        val half = (width - 6.dp) / 2
        val offset by animateDpAsState(if (compact) 0.dp else half, label = "account-mode")
        Box(Modifier.width(width).clip(RoundedCornerShape(15.dp))
            .background(if (c.dark) c.fieldBackground else Color(0xFFEAEAF0)).padding(3.dp)) {
            Box(Modifier.matchParentSize().offset(x = offset)) {
                Spacer(Modifier.width(half).fillMaxHeight().background(surface, RoundedCornerShape(12.dp)))
            }
            Row(Modifier.fillMaxWidth().selectableGroup()) {
                for (simple in listOf(true, false)) {
                    val selected = compact == simple
                    val tint = if (selected) { if (c.dark) c.accent else Color(0xFF70588D) } else c.toolbar
                    Row(Modifier.weight(1f).heightIn(min = 34.dp).clip(RoundedCornerShape(12.dp))
                        .testTag(if (simple) "voice-account-compact" else "voice-account-form")
                        .selectable(selected, enabled = enabled, role = Role.Tab, onClick = { select(simple) }),
                        horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                        Icon(if (simple) Icons.Outlined.ViewAgenda else Icons.Outlined.Article, null, Modifier.size(16.dp), tint)
                        Spacer(Modifier.width(6.dp))
                        Text(if (simple) "精简" else "表单", color = tint, fontSize = 14.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium)
                    }
                }
            }
        }
    }
}

@Composable
private fun AccountCard(group: AccountGroup, small: Boolean, compact: Boolean, expanded: AccountGroup?,
    enabled: Boolean, filled: Boolean, changed: Boolean, onToggle: () -> Unit, onLink: () -> Unit,
    fields: @Composable () -> Unit) {
    val c = assistantPreviewPalette()
    val api = group == AccountGroup.Speech
    val accent = if (c.dark) c.accent else Color(0xFF755F8E)
    val mark = if (api) { if (c.dark) c.accent else Color(0xFF8167A4) }
        else if (c.dark) Color(0xFF98C3D8) else Color(0xFF547F94)
    val inset = if (small) 15.dp else 19.dp
    Column(Modifier.fillMaxWidth().padding(bottom = 15.dp)
        .testTag(if (api) "voice-account-speech-card" else "voice-account-credentials-card")
        .background(studioSurface(), RoundedCornerShape(if (small) 20.dp else 23.dp))
        .padding(horizontal = inset).padding(top = if (small) 12.dp else 15.dp, bottom = if (compact) 3.dp else 18.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(if (small) 34.dp else 38.dp).background(
                if (c.dark) mark.copy(alpha = .14f) else if (api) Color(0xFFEFEAFB) else Color(0xFFE6F3F7),
                RoundedCornerShape(13.dp)), contentAlignment = Alignment.Center) {
                if (api) StudioBars(1, mark, Modifier.size(23.dp), 5)
                else Icon(DaiyuIcons.Refresh, null, Modifier.size(22.dp), mark)
            }
            Spacer(Modifier.width(if (small) 8.dp else 11.dp))
            Text(if (api) "制作与试听" else "音色名额同步", Modifier.weight(1f), color = c.text,
                fontWeight = FontWeight.SemiBold, fontSize = if (small) 15.sp else 16.5.sp)
            Row(Modifier.heightIn(min = 44.dp).clickable(enabled = enabled, role = Role.Button, onClick = onLink),
                verticalAlignment = Alignment.CenterVertically) {
                Text(if (api) "豆包控制台" else "密钥管理", color = accent, fontSize = if (small) 12.sp else 13.sp)
                Spacer(Modifier.width(4.dp))
                Icon(Icons.Outlined.NorthEast, null, Modifier.size(15.dp), accent)
            }
        }
        Spacer(Modifier.height(if (small) 11.dp else 13.dp))
        if (compact && expanded != group) {
            Spacer(Modifier.fillMaxWidth().height(1.dp).background(if (c.dark) c.line else Color(0xFFEAEAF0)))
            Row(Modifier.fillMaxWidth().heightIn(min = 58.dp).clickable(enabled = enabled, role = Role.Button, onClick = onToggle),
                verticalAlignment = Alignment.CenterVertically) {
                Text(if (api) "API Key" else "AK / SK", Modifier.widthIn(min = 65.dp), color = c.text,
                    fontWeight = FontWeight.Medium, fontSize = 14.sp)
                Spacer(Modifier.width(12.dp))
                if (!api && filled && !changed) {
                    Icon(Icons.Outlined.CheckCircle, null, Modifier.size(15.dp), if (c.dark) Color(0xFF7FD5B7) else Color(0xFF278569))
                    Spacer(Modifier.width(5.dp))
                }
                val summary = when {
                    changed && filled -> "已修改"
                    changed -> if (api) "待填写" else "待补全"
                    !filled -> "未配置"
                    api -> "••••••••••"
                    else -> "已配置"
                }
                Text(summary, Modifier.weight(1f), fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    color = if (!changed) c.toolbar else if (filled) accent else c.danger)
                Text(if (filled) "更换" else "配置", color = accent, fontWeight = FontWeight.Medium, fontSize = 14.sp)
                Icon(DaiyuIcons.ChevronRight, null, Modifier.size(16.dp), accent)
            }
        } else {
            fields()
            if (compact) Row(Modifier.align(Alignment.End).heightIn(min = 44.dp)
                .clickable(enabled = enabled, role = Role.Button, onClick = onToggle), verticalAlignment = Alignment.CenterVertically) {
                Text("收起", color = accent, fontSize = 13.sp)
                Icon(DaiyuIcons.ChevronRight, null, Modifier.size(16.dp).rotate(-90f), accent)
            }
        }
    }
}

@Composable
private fun AccountSecret(label: String, hint: String, value: String, enabled: Boolean, small: Boolean,
    changed: Boolean, missing: Boolean, onChange: (String) -> Unit) {
    val c = assistantPreviewPalette()
    val colors = MiuixTheme.colorScheme
    val fill = if (c.dark) colors.surfaceContainerHigh else Color(0xFFF6F6F9)
    val shape = RoundedCornerShape(14.dp)
    val focus = remember { FocusRequester() }
    var focused by remember { mutableStateOf(false) }
    LaunchedEffect(missing) { if (missing && enabled) focus.requestFocus() }
    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).background(fill, shape)
        .border(1.dp, if (missing) colors.error else if (focused) c.accent else Color.Transparent, shape),
        verticalAlignment = Alignment.CenterVertically) {
        val width = if (label == "API Key") { if (small) 74.dp else 82.dp } else if (small) 45.dp else 52.dp
        Text(label, Modifier.widthIn(min = width).padding(start = if (small) 12.dp else 15.dp, end = 6.dp),
            color = if (missing) colors.error else if (changed) c.accent else c.text,
            fontWeight = FontWeight.Medium, fontSize = 14.sp)
        Spacer(Modifier.width(1.dp).height(17.dp).background(if (c.dark) c.line else Color(0xFFDCDCE5)))
        Box(Modifier.weight(1f).focusRequester(focus).onFocusChanged { focused = it.hasFocus }) {
            MiuixTheme(colors = colors.copy(surfaceContainerHigh = fill)) {
                SettingsTextField(if (label == "API Key") "声音复刻 API Key" else label, value, onChange,
                    hint = hint, password = true, enabled = enabled, compact = true, embedded = true)
            }
        }
    }
}

internal const val DOUBAO_ACCESS_FAILURE = "账户保存未确认，请核对 AK／SK、项目访问权限及本机存储后重试。"

// Saving the API key publishes a new revision and can immediately dispose the editor.
// Verify and commit an explicit replacement to the target fingerprint before that handoff.
internal suspend fun VoiceAccountResources.saveDoubaoAccess(
    target: VoiceConfiguration,
    draft: DoubaoAccessDraft,
    preferred: String,
    current: () -> Boolean,
): VoiceCatalogPreferences.Credentials? {
    require(draft.valid(target.key))
    if (draft.empty) return null // API-only save never erases or transfers an existing pair.
    if (!draft.changed(target.key)) return null
    val identity = VoiceAccountIdentity.from(target.speech())
    val a = draft.ak.trim()
    val s = draft.sk.trim()
    require(listOf(a, s).none { '\r' in it || '\n' in it })
    check(current())
    val selected = VoiceProjectCatalog.selectProject(projects.list(a, s), preferred)
    currentCoroutineContext().ensureActive()
    check(current())
    withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        preferences.save(identity.fingerprint, a, s, selected.name)
    }
    return VoiceCatalogPreferences.Credentials(a, s, selected.name)
}
