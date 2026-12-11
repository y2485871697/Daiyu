package app.daiyu.android.ui.screens.settings

import androidx.compose.runtime.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.daiyu.android.domain.ArkAgentPlanEndpoint
import app.daiyu.android.model.catalog.ModelConnectionResult
import app.daiyu.android.model.catalog.RemoteModelFailure
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean

internal typealias ModelConnectionTester =
    (ModelSettingsDraftUi, () -> Boolean, (ModelConnectionResult) -> Unit) -> Boolean

internal data class SettingsConnectionTestUi(val running: Boolean, val status: String?,
    val start: () -> Unit, val cancel: () -> Unit)

internal class SettingsConnectionDraftOwner(val draft: ModelSettingsDraftUi) {
    override fun equals(other: Any?): Boolean = other is SettingsConnectionDraftOwner && draft === other.draft
    override fun hashCode(): Int = System.identityHashCode(draft)
}

@Composable
internal fun rememberSettingsConnectionTest(draft: ModelSettingsDraftUi, enabled: Boolean,
    tester: ModelConnectionTester?): SettingsConnectionTestUi {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val currentTester by rememberUpdatedState(tester)
    val draftOwner = SettingsConnectionDraftOwner(draft)
    val currentDraftOwner by rememberUpdatedState(draftOwner)
    val currentEnabled by rememberUpdatedState(enabled)
    val visit = remember(lifecycle) { AtomicBoolean(true) }
    var request by remember { mutableStateOf<AtomicBoolean?>(null) }
    var status by remember { mutableStateOf<String?>(null) }
    fun cancel() { request?.set(true); request = null; status = null }
    DisposableEffect(lifecycle, visit) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_PAUSE) cancel() }
        lifecycle.addObserver(observer)
        onDispose { visit.set(false); cancel(); lifecycle.removeObserver(observer) }
    }
    DisposableEffect(draftOwner, enabled, tester != null) {
        onDispose { cancel() }
    }
    return SettingsConnectionTestUi(request != null, status, start = {
        val invoke = currentTester
        if (visit.get() && invoke != null && currentEnabled && request == null &&
            lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            val original = AtomicBoolean(false)
            val frozen = currentDraftOwner
            request = original; status = null
            val accepted = try {
                invoke(frozen.draft, original::get) { result ->
                    if (visit.get() && request === original && !original.get() && currentEnabled && currentDraftOwner == frozen &&
                        lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                        request = null; original.set(true); status = connectionTestMessageForEndpoint(result, frozen.draft.endpoint)
                    }
                }
            } catch (_: Exception) { false }
            if (!accepted && request === original) {
                original.set(true); request = null; status = connectionTestMessageForEndpoint(
                    ModelConnectionResult.Failed(RemoteModelFailure.REQUEST), frozen.draft.endpoint)
            }
        }
    }, cancel = ::cancel)
}

internal fun connectionTestMessage(result: ModelConnectionResult, speechOnly: Boolean = false): String = when (result) {
    ModelConnectionResult.SpeechConnected -> "语音合成成功"
    ModelConnectionResult.ArkPlanAuthenticated -> "Agent Plan 鉴权通过（未验证模型或推理）"
    is ModelConnectionResult.Connected -> "连接成功，返回 ${result.modelCount} 个模型"
    is ModelConnectionResult.Failed -> if (speechOnly) "语音合成失败" else "连接失败"
}

/** Only surface classified diagnostics, never upstream bodies, headers or URLs. */
internal fun connectionTestMessageForEndpoint(result: ModelConnectionResult, endpoint: String): String {
    if (result is ModelConnectionResult.Failed) {
        val uri = try { URI(endpoint.trim()) } catch (_: java.net.URISyntaxException) { null }
        val plan = ArkAgentPlanEndpoint.MESSAGES_PREFIX
        val openAi = ArkAgentPlanEndpoint.OPENAI_BASE_PATH
        if (uri != null && ArkAgentPlanEndpoint.matches(uri, ArkAgentPlanEndpoint.MESSAGES_BASE_PATH,
                plan, "$plan/messages", openAi, "$openAi/responses", "$openAi/chat/completions")) {
            val reason = when (result.reason) {
                RemoteModelFailure.AUTHENTICATION -> "鉴权失败，请检查 Agent Plan 的 API Key"
                RemoteModelFailure.PERMISSION -> "Agent Plan 拒绝访问，请检查套餐和 Key 权限"
                RemoteModelFailure.ENDPOINT -> "Agent Plan 接口不可用，请核对地址与上游格式"
                RemoteModelFailure.INVALID_ENDPOINT -> "地址与上游格式不匹配或地址无效"
                RemoteModelFailure.PROTOCOL -> "未收到预期的 Agent Plan 鉴权探测结果"
                RemoteModelFailure.RATE_LIMIT -> "上游限流"
                RemoteModelFailure.SERVER -> "上游服务异常"
                RemoteModelFailure.REDIRECT -> "上游返回重定向，未继续请求"
                RemoteModelFailure.TIMEOUT -> "请求超时"
                RemoteModelFailure.NETWORK -> "无法连接上游，请检查网络"
                RemoteModelFailure.TLS -> "TLS 连接失败"
                RemoteModelFailure.CANCELLED -> "测试已取消"
                RemoteModelFailure.REQUEST -> "Agent Plan 鉴权测试未通过"
            }
            val http = result.httpStatus?.takeIf { it in 300..599 }?.let { "（HTTP $it）" }.orEmpty()
            return "$reason$http"
        }
    }
    return connectionTestMessage(result, app.daiyu.android.voice.providers.DoubaoSpeech.isOpenspeech(endpoint))
}
