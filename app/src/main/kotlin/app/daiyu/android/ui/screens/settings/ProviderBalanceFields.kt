package app.daiyu.android.ui.screens.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import app.daiyu.android.ui.haptics.clickable
import app.daiyu.android.ui.icons.DaiyuIcon
import app.daiyu.android.ui.icons.DaiyuIcons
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
    val configuration = runCatching { draft.providerBalanceConfiguration() }.getOrNull()
    val options = draft.balanceOption
    val test = testUi ?: rememberProviderBalanceTest(draft, enabled, testBalance)
    val presets = listOf(BalanceOption.PRESET_CUSTOM, BalanceOption.PRESET_NEW_API,
        BalanceOption.PRESET_SUB2API, BalanceOption.PRESET_DEEPSEEK)
    val names = listOf("自定义", "NewAPI", "Sub2API", "DeepSeek")
    fun change(value: BalanceOption) {
        if (visit.get() && latestEnabled && latestDraft === draft && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            test.cancel()
            latestChange(draft.copy(balanceOption = value))
        }
    }
    var expanded by rememberSaveable(options.enabled) { mutableStateOf(options.enabled) }
    Column(Modifier.fillMaxWidth()) {
        SettingsSwitchRow("余额查询", options.enabled, enabled = enabled, tag = "settings-switch:余额",
            summary = "从提供商获取账户余额", leading = { ProviderOptionIcon(MoneyBag02) },
            accessory = if (!options.enabled) null else ({
                Box(Modifier.size(44.dp).testTag("provider-balance-expand")
                    .semantics { contentDescription = if (expanded) "收起余额设置" else "展开余额设置" }
                    .clickable(enabled = enabled, role = Role.Button) { expanded = !expanded },
                    contentAlignment = Alignment.Center) {
                    DaiyuIcon(DaiyuIcons.ChevronRight, null, size = 18.dp,
                        tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier.settingsDisclosureRotation(expanded))
                }
            })) { change(options.copy(enabled = it)) }
        if (options.enabled && expanded) {
            ProviderChoiceRow("预设模板", names.getOrElse(presets.indexOf(options.preset)) { "自定义" },
                "provider-balance-preset", enabled, names, presets.map { "provider-balance-preset:$it" },
                presets.indexOf(options.preset), fieldStyle = true) { change(BalanceOption.applyPreset(presets[it], options)) }
            if (options.preset == BalanceOption.PRESET_NEW_API) {
                ProviderFieldLabel("访问令牌")
                SettingsTextField("访问令牌", options.accessToken, { change(options.copy(accessToken = it)) },
                    hint = "输入访问令牌", password = true, enabled = enabled, compact = true, tag = "provider-balance-token")
            } else {
                ProviderFieldLabel("余额 API 路径")
                SettingsTextField("余额 API 路径", options.apiPath, { change(options.copy(apiPath = it)) },
                    hint = "/user/balance", enabled = enabled, compact = true, tag = "provider-balance-path")
                ProviderFieldLabel("结果 JSON 键")
                SettingsTextField("结果 JSON 键", options.resultPath, { change(options.copy(resultPath = it)) },
                    hint = "balance", enabled = enabled, compact = true, tag = "provider-balance-result")
            }
            val valid = runCatching { requireNotNull(configuration).validateProviderBinding() }.isSuccess
            ProviderActionButton(text = if (test.running) "正在测试余额查询" else "测试余额查询",
                enabled = enabled && testBalance != null && valid && !test.running, onClick = test.start,
                modifier = Modifier.testTag("provider-balance-test").padding(horizontal = 12.dp, vertical = 8.dp))
        }
        if (options.enabled) {
            test.money?.let { money ->
                Box(Modifier.fillMaxWidth().testTag("provider-balance-test-result")
                    .padding(horizontal = 12.dp, vertical = 8.dp), contentAlignment = Alignment.Center) {
                    ProviderBalanceAmount(formatBalanceDisplay(money.amount.toPlainString()),
                        modifier = Modifier.testTag("provider-balance-test-amount"), iconSize = 16.dp,
                        textStyle = MiuixTheme.textStyles.footnote1.copy(fontSize = 14.sp, lineHeight = 28.sp))
                }
            }
            test.status?.let { SettingsNote(it) }
        }
    }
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
            val cfg = runCatching { owner.draft.providerBalanceConfiguration() }.getOrNull()
            if (cfg == null || !cfg.queryEnabled || runCatching { cfg.validateProviderBinding() }.isFailure) {
                status = "请先完善提供商连接与余额查询设置"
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
