package app.daiyu.android.ui.screens.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.heightIn
import app.daiyu.android.ui.haptics.clickable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.Column
import app.daiyu.android.ui.icons.MoneyBag02
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.daiyu.android.balance.BalanceMoney
import app.daiyu.android.balance.BalanceOption
import app.daiyu.android.balance.BalanceResult
import app.daiyu.android.balance.BalanceState
import app.daiyu.android.balance.formatBalanceDisplay
import app.daiyu.android.balance.ui.ProviderBalanceAmount
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal typealias ProviderBalanceTester = (ModelSettingsDraftUi, () -> Boolean, (BalanceResult) -> Unit) -> Boolean

internal data class ProviderBalanceTestUi(val running: Boolean, val status: String?,
    val money: BalanceMoney?, val start: () -> Unit, val cancel: () -> Unit)

internal val BalanceOption.stNewApi: Boolean get() = enabled && preset == BalanceOption.PRESET_NEW_API

/** Disable only the independent poller on Auto. Keep its token in the encrypted slot for switching back. */
@Composable
private fun StBalanceFields(options: BalanceOption, enabled: Boolean, change: (BalanceOption) -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        ProviderSegments(listOf("自动", "NewAPI"), listOf("provider-balance-preset:auto", "provider-balance-preset:new_api"),
            if (options.stNewApi) 1 else 0, enabled,
            Modifier.fillMaxWidth().padding(vertical = 8.dp).testTag("provider-balance-preset"), textOnly = true) { index ->
            change(if (index == 0) options.copy(enabled = false)
                else BalanceOption.applyPreset(BalanceOption.PRESET_NEW_API, options).copy(enabled = true))
        }
        if (options.stNewApi) {
            SettingsTextField("访问令牌", options.accessToken, { change(options.copy(accessToken = it.trim())) },
                hint = "输入独立访问令牌", password = true, enabled = enabled, embedded = true, inlineLabel = true,
                compact = true, tag = "provider-balance-token")
        }
    }
}

/** Provider-bound balance options; test receipts never replace saved configuration. */
@Composable
internal fun ProviderBalanceFields(draft: ModelSettingsDraftUi, enabled: Boolean,
    onChange: (ModelSettingsDraftUi) -> Unit, testBalance: ProviderBalanceTester? = null,
    testUi: ProviderBalanceTestUi? = null) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val visit = remember(lifecycle) { AtomicBoolean(true) }
    DisposableEffect(visit) { onDispose { visit.set(false) } }
    val latestDraft by rememberUpdatedSettingsDraft(draft)
    val latestEnabled by rememberUpdatedState(enabled)
    val latestChange by rememberUpdatedState(onChange)
    val options = draft.balanceOption
    val test = testUi ?: rememberProviderBalanceTest(draft, enabled, testBalance)
    val presets = listOf(BalanceOption.PRESET_NEW_API, BalanceOption.PRESET_SUB2API,
        BalanceOption.PRESET_DEEPSEEK, BalanceOption.PRESET_CUSTOM)
    val names = listOf("NewAPI", "Sub2API", "DeepSeek", "自定义")
    fun change(value: BalanceOption) {
        if (visit.get() && latestEnabled && latestDraft === draft && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            test.cancel()
            latestChange(draft.copy(balanceOption = value))
        }
    }
    if (isStApi(draft.endpoint)) {
        StBalanceFields(options, enabled, ::change)
        if (options.stNewApi) BalanceTestControl(enabled, testBalance, test)
        return
    }
    Column(Modifier.fillMaxWidth()) {
        SettingsSwitchRow("启用余额查询", options.enabled, enabled = enabled, tag = "settings-switch:余额",
            leading = { ProviderOptionIcon(MoneyBag02) }) {
            change(options.copy(enabled = it))
        }
        if (options.enabled) {
            ProviderSegments(names, presets.map { "provider-balance-preset:$it" }, presets.indexOf(options.preset),
                enabled, Modifier.fillMaxWidth().padding(vertical = 8.dp).testTag("provider-balance-preset")) {
                change(BalanceOption.applyPreset(presets[it], options))
            }
            if (options.preset == BalanceOption.PRESET_NEW_API) {
                SettingsTextField("访问令牌", options.accessToken, { change(options.copy(accessToken = it)) },
                    hint = "输入访问令牌", password = true, enabled = enabled, embedded = true, inlineLabel = true, compact = true, tag = "provider-balance-token")
            } else {
                SettingsTextField("余额 API 路径", options.apiPath, { change(options.copy(apiPath = it)) },
                    hint = "/user/balance", enabled = enabled, embedded = true, inlineLabel = true, compact = true, tag = "provider-balance-path")
                androidx.compose.foundation.layout.Spacer(Modifier.heightIn(min = 10.dp))
                SettingsTextField("结果 JSON 键", options.resultPath, { change(options.copy(resultPath = it)) },
                    hint = "balance", enabled = enabled, embedded = true, inlineLabel = true, compact = true, tag = "provider-balance-result")
            }
            BalanceTestControl(enabled, testBalance, test)
        }
    }
}

@Composable
private fun BalanceTestControl(enabled: Boolean, testBalance: ProviderBalanceTester?, test: ProviderBalanceTestUi) {
    val canTest = enabled && testBalance != null && !test.running
    if (test.money == null) ProviderActionButton(text = if (test.running) "正在测试余额查询" else "测试余额查询",
        enabled = canTest, onClick = test.start,
        modifier = Modifier.testTag("provider-balance-test").padding(horizontal = 12.dp, vertical = 8.dp))
    test.money?.let { money ->
        Box(Modifier.fillMaxWidth().testTag("provider-balance-test-result")
            .heightIn(min = 48.dp).clickable(enabled = canTest,
                role = Role.Button, onClickLabel = "重新测试余额查询", onClick = test.start)
            .padding(horizontal = 12.dp, vertical = 8.dp), contentAlignment = Alignment.Center) {
            ProviderBalanceAmount(formatBalanceDisplay(money.amount.toPlainString()),
                modifier = Modifier.testTag("provider-balance-test-amount"), iconSize = 16.dp,
                textStyle = MiuixTheme.textStyles.footnote1.copy(fontSize = 14.sp, lineHeight = 28.sp))
        }
    }
    test.status?.let { ProviderFormError(it, tag = "provider-balance-test-status") }
}

@Composable
internal fun rememberProviderBalanceTest(draft: ModelSettingsDraftUi, enabled: Boolean,
    tester: ProviderBalanceTester?): ProviderBalanceTestUi {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val currentTester by rememberUpdatedState(tester)
    val owner = SettingsConnectionDraftOwner(draft)
    val currentOwner by rememberUpdatedState(owner)
    val currentEnabled by rememberUpdatedState(enabled)
    val visit = remember(lifecycle) { AtomicBoolean(true) }
    var request by remember { mutableStateOf<AtomicBoolean?>(null) }
    var status by remember { mutableStateOf<String?>(null) }
    var money by remember { mutableStateOf<BalanceMoney?>(null) }
    fun cancel() { request?.set(true); request = null; status = null; money = null }
    DisposableEffect(lifecycle, visit) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_PAUSE) cancel() }
        lifecycle.addObserver(observer)
        onDispose { visit.set(false); cancel(); lifecycle.removeObserver(observer) }
    }
    DisposableEffect(owner, enabled, tester != null) { onDispose { cancel() } }
    return ProviderBalanceTestUi(request != null, status, money, start = {
        val invoke = currentTester
        if (visit.get() && invoke != null && currentEnabled && currentOwner == owner && request == null &&
            lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            if (!owner.draft.canQueryProviderBalance()) {
                status = "请检查余额查询设置和连接地址"
            } else {
                val flag = AtomicBoolean(false)
                request = flag; status = null; money = null
                val accepted = try {
                    invoke(owner.draft, flag::get) { result ->
                        scope.launch {
                            if (visit.get() && !flag.get() && request === flag && currentEnabled && currentOwner == owner &&
                                lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                                flag.set(true); request = null
                                money = (result as? BalanceResult.Available)?.money
                                status = when (result) {
                                    is BalanceResult.Available -> null
                                    else -> BalanceState(configured = true, result = result).project().statusText + "（仅本次测试，未保存）"
                                }
                            }
                        }
                    }
                } catch (_: Exception) { false }
                if (!accepted && request === flag) { flag.set(true); request = null; status = "当前不可测试余额，请稍后重试" }
            }
        }
    }, cancel = ::cancel)
}
