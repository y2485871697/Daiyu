package app.daiyu.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.*
import androidx.compose.ui.unit.dp
import app.daiyu.android.ui.icons.DaiyuIcons
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import app.daiyu.android.ui.screens.settings.SettingsNote
import app.daiyu.android.ui.screens.settings.SettingsRow
import app.daiyu.android.ui.screens.settings.SettingsTextField
import app.daiyu.android.voice.account.VoiceAccountIdentity
import app.daiyu.android.voice.account.VoiceAccountResources
import app.daiyu.android.voice.account.VoiceCatalogPreferences
import app.daiyu.android.voice.account.VoiceProjectCatalog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

// Replacement only. Never copy stored secrets into an editor that can switch accounts.
internal class DoubaoAccessDraft {
    var ak by mutableStateOf("")
        private set
    var sk by mutableStateOf("")
        private set
    private var owner by mutableStateOf("")
    val empty get() = ak.isBlank() && sk.isBlank()
    fun mismatched(key: String) = owner.isNotEmpty() && owner != key.trim()
    fun valid(key: String) = key.isNotBlank() && !mismatched(key) && ak.isBlank() == sk.isBlank()

    fun edit(key: String, id: String = ak, secret: String = sk) {
        ak = id
        sk = secret
        if (empty) owner = "" else if (owner.isEmpty()) owner = key.trim()
    }
}

@Composable
internal fun DoubaoAccountForm(
    apiKey: String,
    access: DoubaoAccessDraft,
    hasSavedAccess: Boolean,
    enabled: Boolean,
    current: () -> Boolean,
    keyEditable: Boolean = true,
    onEdit: (String) -> Unit,
    onSave: () -> Unit,
) {
    val uri = LocalUriHandler.current
    val mismatch = access.mismatched(apiKey)
    StudioPanel(Modifier.testTag("voice-account-speech-card")) {
        Column(Modifier.padding(horizontal = 19.dp, vertical = 17.dp)) {
            StudioCaption("声音复刻", "制作与试听")
            StudioLabel("声音复刻 API Key")
            SettingsTextField("声音复刻 API Key", apiKey, { if (enabled && keyEditable && current()) onEdit(it) },
                password = true, enabled = enabled && keyEditable, compact = true, embedded = true)
        }
    }
    StudioPanel(Modifier.testTag("voice-account-credentials-card")) {
        Column(Modifier.padding(horizontal = 19.dp, vertical = 14.dp)) {
            StudioCaption("音色名额同步", link = "访问密钥管理 ↗", onLink = {
                if (enabled && current()) uri.openUri("https://console.volcengine.com/iam/keymanage/")
            })
            StudioLabel("AK  ·  Access Key ID")
            SettingsTextField("AK", access.ak, {
                if (enabled && current()) { access.edit(apiKey, id = it, secret = if (it == access.ak) access.sk else ""); onEdit(apiKey) }
            }, hint = "AK · Access Key ID", password = true, enabled = enabled, compact = true, embedded = true)
            StudioLabel("SK  ·  Secret Access Key")
            SettingsTextField("SK", access.sk, {
                if (enabled && current()) { access.edit(apiKey, secret = it); onEdit(apiKey) }
            }, hint = "SK · Secret Access Key", password = true, enabled = enabled, compact = true, embedded = true)
            if (mismatch) SettingsNote("API Key 已变更。请恢复原值，或清空两项后重新填写新账户的 AK 和 SK。", error = true)
            else if (access.ak.isBlank() != access.sk.isBlank()) SettingsNote("请同时填写 AK 和 SK，或将两项都留空。", error = true)
            else StudioHint(if (hasSavedAccess) "已配置 · 两项留空保留原密钥，更新时请同时填写。"
                else "可选 · 同步名额需要 AK 和 SK，请在同步页选择与 API Key 相同的项目。")
        }
    }
    VoiceAccountSaveButton("保存账户", "voice-account-save", enabled && (keyEditable || !access.empty) && access.valid(apiKey)) {
        if (enabled && current() && access.valid(apiKey)) onSave()
    }
    StudioPanel(Modifier.padding(top = 16.dp)) {
        StudioItem("打开豆包控制台", icon = DaiyuIcons.Globe, onClick = {
            if (enabled && current()) uri.openUri("https://console.volcengine.com/speech/app")
        })
    }
    StudioHint("声音复刻账户独立保存，不会改动朗读或实时通话的账户。")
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
