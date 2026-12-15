package app.daiyu.android.ui.screens.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalDensity
import app.daiyu.android.ui.layout.FloatingPageActionsLayout
import app.daiyu.android.ui.layout.WidePageContent
import app.daiyu.android.ui.layout.horizontalCutoutPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import app.daiyu.android.ui.icons.DaiyuIcons
import app.daiyu.android.ui.icons.MoneyBag02
import app.daiyu.android.ui.screens.chat.conversation.ChatSelectionSheet

import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.State
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import app.daiyu.android.ui.icons.modelNameOpticalAlignment
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.daiyu.android.model.DaiyuPromptCacheRetention
import app.daiyu.android.model.GptSpeedMode
import app.daiyu.android.model.ProviderProtocol
import app.daiyu.android.ui.components.OptionSelectionSheet
import app.daiyu.android.ui.components.OptionSelectionItem
import app.daiyu.android.ui.components.deletionButtonColors
import app.daiyu.android.ui.icons.ModelBrandIcon
import app.daiyu.android.ui.haptics.miuix.TextButton
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * In-memory editing state only. Do not put this draft in saved state, logs or backups.
 * The host must validate and authorize save/fetch; displaying a checkbox is not authorization.
 * savedProtocol stays fixed for the editing session (copy() preserves it).
 */
internal data class ModelSettingsDraftUi(
    val oauth: app.daiyu.android.model.oauth.CodexAuth? = null,
    val providerName: String? = null,
    val protocol: ProviderProtocol = ProviderProtocol.RESPONSES,
    val endpoint: String = "",
    val responsesPath: String = "",
    val apiKey: String = "",
    val model: String = "",
    val batteryEnabled: Boolean = false,
    val deviceStatusEnabled: Boolean = false,
    val customBody: String = "",
    val speedMode: GptSpeedMode? = null,
    val codex: Boolean = false,
    val savedProtocol: ProviderProtocol = protocol,
    val protocolChangeAuthorized: Boolean = false,
    val requestOptionsReplacementAuthorized: Boolean = false,
    val anthropicVersion: String = "",
    val customHeaders: String = "",
    val headersReplacementAuthorized: Boolean = false,
    val sessionGateway: app.daiyu.android.model.sessiongateway.SessionGatewayRule = app.daiyu.android.model.sessiongateway.SessionGatewayRule(),
    val headerFieldsValid: Boolean = true,
    val bodyFieldsValid: Boolean = true,
    val headerFieldRows: List<ProviderFieldRow>? = null,
    val bodyFieldRows: List<ProviderFieldRow>? = null,
    val headerFieldsError: String? = null,
    val bodyFieldsError: String? = null,
    val providerEnabled: Boolean = true,
    val balanceOption: app.daiyu.android.balance.BalanceOption = app.daiyu.android.balance.BalanceOption(),
    val balanceConfiguration: app.daiyu.android.balance.BalanceConfiguration? = null,
    val promptCacheRetention: DaiyuPromptCacheRetention = DaiyuPromptCacheRetention.ONE_HOUR,
) {
    override fun toString(): String = "ModelSettingsDraftUi(protocol=$protocol, model=$model, apiKey=<redacted>, customBody=<redacted>)"
}

internal val RetainedModelSaveAction = SemanticsPropertyKey<() -> Unit>("RetainedModelSaveAction")

/** Saved readback can replace a draft with an equal value and a new editing authority. */
@Composable
internal fun rememberUpdatedSettingsDraft(draft: ModelSettingsDraftUi): State<ModelSettingsDraftUi> =
    remember { mutableStateOf(draft, referentialEqualityPolicy()) }.apply { value = draft }

internal data class ModelCatalogEntryUi(val id: String, val displayName: String = id, val apiModelId: String = id)

/** Endpoint selection is a draft edit. Only an explicit save authorizes rebinding. */
internal fun ModelSettingsDraftUi.selectProtocol(selected: ProviderProtocol): ModelSettingsDraftUi =
    if (selected == protocol) this else copy(
        protocol = selected,
        protocolChangeAuthorized = false,
    )

/**
 * Controlled UI: no store access, networking or background work. The host owns draft and catalog
 * lifecycle, cancels outdated requests and supplies errors. Tag results with catalogForDraft to
 * hide stale results after editing connection credentials. Selecting a model only edits the draft.
 */
@Composable
internal fun ModelSettingsScreen(
    draft: ModelSettingsDraftUi,
    onDraftChange: (ModelSettingsDraftUi) -> Unit,
    onSave: (ModelSettingsDraftUi) -> Unit,
    onFetchCatalog: (ModelSettingsDraftUi) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    errorText: String? = null,
    credentialUnavailable: Boolean = false,
    requestOptionsUnavailable: Boolean = false,
    headersUnavailable: Boolean = false,
    catalog: List<ModelCatalogEntryUi> = emptyList(),
    isFetchingCatalog: Boolean = false,
    catalogStatusText: String? = null,
    catalogForDraft: ModelSettingsDraftUi? = null,
    catalogEnabled: Boolean = true,
    enabled: Boolean = true,
    engineeringUi: Boolean = false,
    testConnection: ModelConnectionTester? = null,
    onManageLocalModels: (() -> Unit)? = null,
    pageTitle: String = "模型设置",
    headerContent: LazyListScope.() -> Unit = {},
    showCatalog: Boolean = true,
    providerName: String? = null,
    testBalance: ProviderBalanceTester? = null,
    onDelete: (() -> Unit)? = null,
    listState: LazyListState = rememberLazyListState(),
    speechOnly: Boolean = false,
    onOAuthLogin: (() -> Unit)? = null,
    oauthLoginRunning: Boolean = false,
    saveSucceeded: Boolean = false,
    deleteEnabled: Boolean = enabled,
) {
    val oauthOnly = draft.oauth != null || onOAuthLogin != null
    val latestDraft by rememberUpdatedSettingsDraft(draft)
    val latestEnabled by rememberUpdatedState(enabled && !LocalProviderConfigurationSavePending.current)
    val latestDeleteEnabled by rememberUpdatedState(deleteEnabled && !LocalProviderConfigurationSavePending.current)
    val connection = rememberSettingsConnectionTest(draft, enabled, testConnection)
    val balance = rememberProviderBalanceTest(draft, enabled, testBalance)
    var fieldsSaveError by remember(draft) { mutableStateOf<String?>(null) }
    val focusManager = LocalFocusManager.current
    val submit: () -> Unit = {
        if (latestEnabled && latestDraft === draft && (!oauthOnly || draft.oauth != null)) {
            connection.cancel(); balance.cancel()
            fieldsSaveError = draft.providerRequestDraft(speechOnly).inlineFieldsSaveError()
            // A focused field restarts the IME when readback switches it from read-only
            // to editable. End the edit before that transition, without moving the list.
            if (providerName != null && fieldsSaveError == null) focusManager.clearFocus(force = true)
            if (fieldsSaveError == null) onSave(draft)
        }
    }
    val changeDraft: (ModelSettingsDraftUi) -> Unit = { if (latestEnabled && latestDraft === draft) { connection.cancel(); balance.cancel(); onDraftChange(it) } }
    val catalogIsCurrent = catalogForDraft?.let {
        it.endpoint == draft.endpoint && it.responsesPath == draft.responsesPath &&
            it.protocol == draft.protocol && it.apiKey == draft.apiKey && it.model == draft.model &&
            it.anthropicVersion == draft.anthropicVersion && it.customHeaders == draft.customHeaders
    } == true
    val showSaveSuccess = providerName != null && saveSucceeded && !LocalProviderConfigurationSavePending.current &&
        fieldsSaveError == null && errorText.isNullOrBlank()
    var advanced by remember(draft) { mutableStateOf<String?>(null) }
    val actionInsets = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
    FloatingPageActionsLayout(modifier.imePadding().fillMaxSize().background(settingsPageBackground()),
        content = { bottomSpacerMinHeight ->
        // With the keyboard up, keep the focused field's bring-into-view viewport above Save.
        val editingWithIme = providerName != null && WindowInsets.ime.getBottom(LocalDensity.current) > 0
        val reserved = if (editingWithIme) bottomSpacerMinHeight else 0.dp
        SettingsScaffoldPage(title = pageTitle, onBack = { connection.cancel(); balance.cancel(); onBack() },
            modifier = Modifier.fillMaxSize().padding(bottom = reserved), listState = listState,
            bottomSpacerMinHeight = bottomSpacerMinHeight - reserved) {
            if (providerName != null) item(key = "provider_enabled") {
                ProviderDetailIdentity(draft.providerName ?: providerName, draft.endpoint, draft.protocol, speechOnly, oauthOnly,
                    draft.providerEnabled, enabled && (onDelete == null || deleteEnabled)) { changeDraft(draft.copy(providerEnabled = it)) }
            }
            headerContent()
            item(key = "model_connection") {
                if (providerName == null) SettingsSectionTitle("连接配置")
                SettingsCard {
                    if (providerName != null) {
                        ProviderFieldLabel("提供商名称")
                        SettingsTextField("名称", draft.providerName ?: providerName,
                            { changeDraft(draft.copy(providerName = it)) }, hint = "例如：工作账号",
                            enabled = enabled, compact = true, tag = "provider-name")
                    }
                    ProviderFieldLabel("Base URL")
                    SettingsTextField("Base URL", draft.endpoint, { changeDraft(draft.copy(endpoint = it)) },
                        hint = "https://example.com", enabled = enabled && !speechOnly && !oauthOnly, compact = true)
                    if (!oauthOnly) ProviderFieldLabel("API Key")
                    if (onOAuthLogin != null) {
                        TextButton(text = if (oauthLoginRunning) "正在登录" else if (draft.oauth == null) "使用 OpenAI 登录" else "重新登录 OpenAI",
                            enabled = enabled && !oauthLoginRunning,
                            onClick = { if (latestEnabled && latestDraft === draft && !oauthLoginRunning) { connection.cancel(); balance.cancel(); onOAuthLogin() } },
                            colors = ButtonDefaults.textButtonColorsPrimary(),
                            modifier = Modifier.testTag("provider-oauth-login").fillMaxWidth().heightIn(min = 48.dp)
                                .padding(horizontal = 12.dp, vertical = 8.dp))
                        if (draft.oauth != null) SettingsNote("已登录 OpenAI Codex")
                    } else if (!oauthOnly) SettingsTextField("API Key", draft.apiKey, { key ->
                        changeDraft(draft.copy(apiKey = key))
                    }, hint = "输入 API Key", password = true, enabled = enabled, compact = true)
                    if (!speechOnly && !oauthOnly) ProviderProtocolFields(draft, enabled, changeDraft)
                    if (providerName != null && draft.protocol == ProviderProtocol.GEMINI && !speechOnly && !oauthOnly) {
                        ProviderFieldLabel("Gemini 模型 ID")
                        SettingsTextField("Gemini 模型 ID", draft.model, { changeDraft(draft.copy(model = it)) },
                            hint = "填写服务支持的模型 ID", enabled = enabled, compact = true)
                    }
                    if (credentialUnavailable) SettingsNote("密钥失效，请重输", error = true)
                    if (draft.savedProtocol == ProviderProtocol.UNKNOWN) SettingsNote("协议无效，请重选", error = true)
                    if (providerName == null && draft.protocol == ProviderProtocol.RESPONSES) {
                        ProviderChoiceRow("Responses 路径", draft.responsesPath.ifBlank { "/v1/responses" },
                            "responses-path-select", enabled, listOf("/v1/responses", "/responses"),
                            listOf("prompt-choice:0", "prompt-choice:1"),
                            listOf("/v1/responses", "/responses").indexOf(draft.responsesPath.ifBlank { "/v1/responses" })) { index ->
                            changeDraft(draft.copy(responsesPath = if (index == 0) "/v1/responses" else "/responses"))
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    if (testConnection != null) {
                        if (providerName != null) {
                            ProviderActionButton(text = if (connection.running) "正在测试连接" else "测试连接",
                                enabled = enabled && !connection.running, onClick = connection.start,
                                modifier = actionInsets.testTag("model-connection-test"))
                        } else {
                            TextButton(text = if (connection.running) "正在测试连接" else "测试连接",
                                enabled = enabled && !connection.running, onClick = connection.start,
                                modifier = Modifier.testTag("model-connection-test").fillMaxWidth().padding(12.dp))
                        }
                        connection.status?.let { message ->
                            Text(text = message, style = MiuixTheme.textStyles.body2,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.testTag("model-connection-status").fillMaxWidth()
                                    .padding(horizontal = 28.dp, vertical = 12.dp))
                        }
                    }
                    if (requestOptionsUnavailable) {
                        SettingsNote("原请求策略不可用；替换需要明确确认", error = true)
                        SettingsSwitchRow("授权替换策略", draft.requestOptionsReplacementAuthorized, enabled = enabled) {
                            changeDraft(draft.copy(requestOptionsReplacementAuthorized = it))
                        }
                    }
                    if (headersUnavailable) {
                        SettingsNote("原请求头不可用；请重新输入或明确清除", error = true)
                        SettingsSwitchRow("授权替换或清除请求头", draft.headersReplacementAuthorized, enabled = enabled) {
                            changeDraft(draft.copy(headersReplacementAuthorized = it))
                        }
                    }
                }
            }
            if (providerName == null) item(key = "model_current") {
                SettingsSectionTitle("当前模型")
                SettingsCard {
                    SettingsTextField("模型名", draft.model, { changeDraft(draft.copy(model = it)) }, enabled = enabled, compact = true)
                }
            }
            val groupBalance = providerName != null && onOAuthLogin == null && !speechOnly
            if (!speechOnly) item(key = "provider_headers") {
                if (providerName == null) SettingsSectionTitle("自定义请求头") else SettingsSectionTitle("高级配置")
                ProviderGroupItem(first = true, last = !groupBalance) {
                    if (providerName == null) ProviderHeadersEditor(draft, enabled, changeDraft)
                    else SettingsRow("自定义请求头", if (enabled) ({ advanced = "自定义请求头" }) else null,
                        leading = { ProviderOptionIcon(DaiyuIcons.Terminal) }, tag = "model-custom-headers",
                        trailing = { ProviderValue(if (draft.customHeaders.isBlank()) "未设置" else "已设置") })
                }
            }
            if (!speechOnly && draft.protocol == ProviderProtocol.MESSAGES) item(key = "provider_cache_retention") {
                if (providerName == null) {
                    SettingsSectionTitle("自定义请求体")
                    SettingsCard { DaiyuPromptCacheFields(draft, enabled, changeDraft) }
                } else ProviderGroupItem(first = false, last = !groupBalance) {
                    DaiyuPromptCacheFields(draft, enabled, changeDraft)
                }
            }
            if (providerName != null) {
                if (!speechOnly && onOAuthLogin == null) item(key = "provider_balance") {
                    ProviderGroupItem(first = !groupBalance, last = true) {
                        SettingsRow("余额查询", if (enabled) ({ advanced = "余额查询" }) else null,
                            leading = { ProviderOptionIcon(MoneyBag02) }, tag = "provider-balance-open",
                            trailing = { ProviderValue(if (!draft.balanceOption.enabled) "已关闭" else when (draft.balanceOption.preset) {
                                app.daiyu.android.balance.BalanceOption.PRESET_NEW_API -> "NewAPI"
                                app.daiyu.android.balance.BalanceOption.PRESET_SUB2API -> "Sub2API"
                                app.daiyu.android.balance.BalanceOption.PRESET_DEEPSEEK -> "DeepSeek"
                                else -> "自定义"
                            }) })
                    }
                }
            }
            if (showCatalog && onManageLocalModels != null) item(key = "local_models") {
                SettingsCard { SettingsRow("本地模型", onClick = { if (enabled) { connection.cancel(); balance.cancel(); onManageLocalModels() } },
                    tag = "model-local-manage") }
            }
            if (showCatalog) {
            item(key = "model_catalog") {
                SettingsSectionTitle("远端模型目录")
                SettingsCard {
                    TextButton(
                        text = if (isFetchingCatalog) "获取中" else "获取模型",
                        onClick = { connection.cancel(); balance.cancel(); onFetchCatalog(draft) },
                        enabled = enabled && catalogEnabled && !isFetchingCatalog,
                        modifier = Modifier.testTag("model-catalog-fetch").fillMaxWidth().padding(12.dp),
                    )
                }
                if (catalogIsCurrent && !catalogStatusText.isNullOrBlank()) SettingsNote(catalogStatusText)
            }
            if (catalogIsCurrent) {
                // One lazy item per result: large supplier catalogs do not inflate one giant card.
                catalog.forEachIndexed { index, entry ->
                    item(key = "model_catalog_${index}_${entry.id}") {
                        SettingsCard {
                            SettingsRow(
                                title = entry.displayName,
                                textModifier = Modifier.modelNameOpticalAlignment(),
                                summary = entry.id.takeIf { it != entry.displayName },
                                onClick = { changeDraft(draft.copy(model = entry.id)) },
                                leading = {
                                    ModelBrandIcon(entry.id, Modifier.size(24.dp), displayName = entry.displayName,
                                        tint = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                                },
                            )
                        }
                    }
                }
            }
            }
            if (onDelete != null) item(key = "provider_delete") {
                ProviderActionButton(text = "删除提供商", enabled = enabled && deleteEnabled, onClick = {
                    if (latestEnabled && latestDeleteEnabled && latestDraft === draft) {
                        connection.cancel(); balance.cancel(); onDelete()
                    }
                }, colors = deletionButtonColors(),
                    modifier = Modifier.testTag("provider-delete").padding(horizontal = 28.dp, vertical = 12.dp))
            }
            if (providerName == null) item(key = "model_save") {
                val error = fieldsSaveError ?: errorText
                if (!error.isNullOrBlank()) SettingsNote(error, error = true)
                val saveModifier = Modifier.testTag("model-save")
                    .semantics { this[RetainedModelSaveAction] = submit }
                TextButton(
                    text = "保存",
                    onClick = submit,
                    colors = ButtonDefaults.textButtonColorsPrimary(),
                    enabled = enabled,
                    modifier = saveModifier.padding(horizontal = 20.dp, vertical = 8.dp)
                        .fillMaxWidth().heightIn(min = 48.dp),
                )
            }
        }
    }) {
        if (providerName != null) WidePageContent(fillHeight = false) { sidePadding ->
            // Mirror the list's safe area, wide-screen gutters and SettingsCard's outer inset.
            Column(Modifier.fillMaxWidth().horizontalCutoutPadding().navigationBarsPadding()
                .padding(horizontal = sidePadding).padding(horizontal = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally) {
                val fieldError = fieldsSaveError
                if (showSaveSuccess || fieldError != null || !errorText.isNullOrBlank()) {
                    Column(Modifier.padding(horizontal = 12.dp)
                        .background(settingsPageBackground(), RoundedCornerShape(14.dp))) {
                        if (showSaveSuccess) {
                            Text("已保存", style = MiuixTheme.textStyles.body2, color = Color(0xFF34B233),
                                textAlign = TextAlign.Center,
                                modifier = Modifier.testTag("model-save-status").padding(horizontal = 16.dp, vertical = 8.dp))
                        }
                        if (fieldError != null) ProviderFormError(fieldError)
                        else if (!errorText.isNullOrBlank()) ProviderFormError(errorText)
                    }
                }
                val saveModifier = actionInsets.testTag("model-save").semantics { this[RetainedModelSaveAction] = submit }
                ProviderActionButton(
                    text = if (providerName.isEmpty()) "保存并管理模型" else "保存配置",
                    onClick = submit,
                    enabled = enabled && (!oauthOnly || draft.oauth != null),
                    modifier = saveModifier,
                )
            }
        }
    }
    advanced?.let { title ->
        var temporary by remember(title, draft) { mutableStateOf(draft) }
        val headers = title == "自定义请求头"
        val issue = when {
            headers && !temporary.headerFieldsValid -> temporary.headerFieldsError ?: "请检查请求头"
            !headers && temporary.balanceOption.enabled && runCatching {
                checkNotNull(temporary.providerBalanceConfiguration()).validateProviderBinding()
            }.isFailure -> "请检查余额查询设置和连接地址"
            else -> null
        }
        ChatSelectionSheet(title, { advanced = null }, showCloseButton = false, footer = {
            TextButton("取消", onClick = { advanced = null }, modifier = Modifier.weight(1f))
            TextButton("应用", enabled = enabled && issue == null, colors = ButtonDefaults.textButtonColorsPrimary(),
                onClick = {
                    if (latestEnabled && latestDraft === draft && advanced == title) {
                        advanced = null
                        changeDraft(temporary)
                    }
                }, modifier = Modifier.weight(1f).testTag("provider-advanced-apply"))
        }) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                if (headers) ProviderInlineFields(temporary, enabled, headers = true, inSheet = true) { temporary = it }
                else ProviderBalanceFields(temporary, enabled, { temporary = it }, testBalance)
                issue?.let { SettingsNote(it, error = true) }
            }
        }
    }
}

@Composable
internal fun ResponsesPathRow(title: String, path: String, enabled: Boolean, onSelect: (String) -> Unit) {
    var choosing by remember { mutableStateOf(false) }
    val options = listOf("/v1/responses", "/responses")
    SettingsRow(title, summary = path.ifBlank { options.first() },
        tag = "responses-path-select:$title", showChevron = true, onClick = if (enabled) ({ choosing = true }) else null)
    if (choosing && enabled) OptionSelectionSheet(title, onDismiss = { choosing = false }) {
        options.forEach { option ->
            OptionSelectionItem(option, selected = option == path.ifBlank { options.first() }, enabled = enabled,
                onClick = { if (enabled) onSelect(option) })
        }
    }
}
