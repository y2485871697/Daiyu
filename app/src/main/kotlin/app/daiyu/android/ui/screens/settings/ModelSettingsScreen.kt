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
import app.daiyu.android.ui.app.destructiveColors
import app.daiyu.android.ui.app.LocalAppearanceDark
import app.daiyu.android.ui.haptics.clickable
import app.daiyu.android.ui.haptics.material.IconButton
import app.daiyu.android.ui.icons.DaiyuIcon
import androidx.compose.foundation.layout.Row
import androidx.compose.ui.semantics.Role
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
    hasChanges: Boolean = true,
    deleteEnabled: Boolean = enabled,
    stClaudeOnly: Boolean = false,
    hasClaude: Boolean = app.daiyu.android.model.catalog.isClaudeModelId(draft.model),
    onSaveBalance: ((ModelSettingsDraftUi) -> Unit)? = null,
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
    val canSave = enabled && hasChanges && (!oauthOnly || draft.oauth != null) && !LocalProviderConfigurationSavePending.current
    val canDelete = enabled && deleteEnabled && !LocalProviderConfigurationSavePending.current
    FloatingPageActionsLayout(modifier.imePadding().fillMaxSize().background(settingsPageBackground()),
        content = { bottomSpacerMinHeight ->
        // With the keyboard up, keep the focused field's bring-into-view viewport above any error feedback.
        val editingWithIme = providerName != null && WindowInsets.ime.getBottom(LocalDensity.current) > 0
        val reserved = if (editingWithIme) bottomSpacerMinHeight else 0.dp
        SettingsScaffoldPage(title = pageTitle, onBack = { connection.cancel(); balance.cancel(); onBack() },
            modifier = Modifier.fillMaxSize().padding(bottom = reserved), listState = listState,
            bottomSpacerMinHeight = bottomSpacerMinHeight - reserved, actions = {
                if (providerName != null) {
                    if (onDelete != null) IconButton(enabled = canDelete, modifier = Modifier.testTag("provider-delete"), onClick = {
                        if (latestEnabled && latestDeleteEnabled && latestDraft === draft) {
                            connection.cancel(); balance.cancel(); onDelete()
                        }
                    }) {
                        DaiyuIcon(DaiyuIcons.Delete, "删除提供商", size = 22.dp,
                            tint = if (!canDelete) MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = .5f)
                                else if (LocalAppearanceDark.current) Color(0xffff99a3) else destructiveColors().container)
                    }
                    IconButton(onClick = submit, enabled = canSave, modifier = Modifier.testTag("model-save")
                        .semantics { this[RetainedModelSaveAction] = submit }) {
                        if (showSaveSuccess) {
                            DaiyuIcon(DaiyuIcons.Check, "已保存", Modifier.testTag("model-save-status"),
                                tint = Color(0xFF34B233), size = 23.dp)
                        } else DaiyuIcon(DaiyuIcons.Check, if (providerName.isEmpty()) "保存并管理模型" else "保存配置",
                            tint = if (canSave) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = .5f),
                            size = 23.dp)
                    }
                }
            }) {
            headerContent()
            item(key = "model_connection") {
                if (providerName == null) SettingsSectionTitle("连接配置")
                SettingsCard {
                    if (providerName != null) {
                        ProviderCardHeader("基础配置", DaiyuIcons.Provider) {
                            if (testConnection != null) {
                                val active = enabled && !connection.running
                                Row(Modifier.testTag("model-connection-test").heightIn(min = 48.dp)
                                    .clickable(enabled = active, role = Role.Button, onClick = connection.start),
                                    verticalAlignment = Alignment.CenterVertically) {
                                    val tint = if (active) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurfaceVariantSummary
                                    DaiyuIcon(DaiyuIcons.Lightning, null, tint = tint, size = 17.dp)
                                    Text(if (connection.running) "正在测试连接" else "测试连接",
                                        style = MiuixTheme.textStyles.body2, color = tint)
                                }
                            }
                        }
                        SettingsTextField("名称", draft.providerName ?: providerName,
                            { changeDraft(draft.copy(providerName = it)) }, hint = "例如：工作账号",
                            enabled = enabled, compact = true, inlineLabel = true, tag = "provider-name")
                    }
                    if (providerName == null) ProviderFieldLabel("Base URL")
                    SettingsTextField("Base URL", draft.endpoint, { changeDraft(draft.copy(endpoint = it)) },
                        hint = "https://example.com", enabled = enabled && !speechOnly && !oauthOnly, compact = true, inlineLabel = providerName != null)
                    if (providerName == null && !oauthOnly) ProviderFieldLabel("API Key")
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
                    }, hint = "输入 API Key", password = true, enabled = enabled, compact = true, inlineLabel = providerName != null)
                    val showProtocol = !speechOnly && !oauthOnly && (!stClaudeOnly || draft.savedProtocol == ProviderProtocol.UNKNOWN)
                    if (showProtocol) ProviderProtocolFields(draft, enabled, changeDraft)
                    if (providerName != null && draft.protocol == ProviderProtocol.GEMINI && showProtocol) {
                        SettingsTextField("Gemini 模型 ID", draft.model, { changeDraft(draft.copy(model = it)) },
                            hint = "填写服务支持的模型 ID", enabled = enabled, compact = true, inlineLabel = true)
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
                    if (providerName != null) {
                        SettingsSwitchRow("启用提供商", draft.providerEnabled, tag = "settings-switch:启用",
                            enabled = enabled && (onDelete == null || deleteEnabled)) {
                            changeDraft(draft.copy(providerEnabled = it))
                        }
                    } else Spacer(Modifier.height(8.dp))
                    if (testConnection != null) {
                        if (providerName == null) {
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
                if (providerName == null) SettingsSectionTitle("自定义请求头") else Spacer(Modifier.height(10.dp))
                ProviderGroupItem(first = true, last = !groupBalance) {
                    if (providerName != null) ProviderCardHeader("高级配置", DaiyuIcons.Settings)
                    if (providerName == null) ProviderHeadersEditor(draft, enabled, changeDraft)
                    else SettingsRow("自定义请求头", if (enabled) ({ advanced = "自定义请求头" }) else null,
                        leading = { ProviderOptionIcon(DaiyuIcons.Terminal) }, tag = "model-custom-headers",
                        trailing = { ProviderValue(if (draft.customHeaders.isBlank()) "未设置" else "已设置") })
                }
            }
            if (!speechOnly && (draft.protocol == ProviderProtocol.MESSAGES || hasClaude)) item(key = "provider_cache_retention") {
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
                            trailing = { ProviderValue(if (isStApi(draft.endpoint)) {
                                if (draft.balanceOption.stNewApi) "NewAPI" else "自动"
                            } else if (!draft.balanceOption.enabled) "已关闭" else when (draft.balanceOption.preset) {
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
                                    ModelBrandIcon(entry.apiModelId, Modifier.size(24.dp), displayName = entry.displayName,
                                        tint = MiuixTheme.colorScheme.onSurfaceVariantSummary, providerName = providerName.orEmpty())
                                },
                            )
                        }
                    }
                }
            }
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
        val message = fieldsSaveError ?: errorText
        if (providerName != null && !message.isNullOrBlank()) WidePageContent(fillHeight = false) { sidePadding ->
            Column(Modifier.fillMaxWidth().horizontalCutoutPadding().navigationBarsPadding()
                .padding(horizontal = sidePadding).padding(horizontal = 16.dp)
                .background(settingsPageBackground(), RoundedCornerShape(14.dp))) {
                ProviderFormError(message)
            }
        }
    }
    advanced?.let { title ->
        var temporary by remember(title, draft) { mutableStateOf(draft) }
        val headers = title == "自定义请求头"
        val headerIssue = if (headers && !temporary.headerFieldsValid) {
            temporary.headerFieldsError ?: "请检查请求头"
        } else null
        // Keep invalid drafts out of the provider without showing a balance error before a test.
        val canApply = enabled && headerIssue == null &&
            (headers || !temporary.balanceOption.enabled || temporary.canQueryProviderBalance())
        ChatSelectionSheet(title, { advanced = null }, showCloseButton = false, plainSurface = true,
            titleStart = {
                IconButton(onClick = { advanced = null }) {
                    DaiyuIcon(DaiyuIcons.Close, "取消", size = 22.dp, tint = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                }
            }, titleEnd = {
                IconButton(enabled = canApply, onClick = {
                    if (canApply && latestEnabled && latestDraft === draft && advanced == title) {
                        advanced = null
                        if (headers || onSaveBalance == null) changeDraft(temporary)
                        else {
                            connection.cancel(); balance.cancel()
                            onSaveBalance(temporary)
                        }
                    }
                }, modifier = Modifier.testTag("provider-advanced-apply")) {
                    DaiyuIcon(DaiyuIcons.Check, "应用", size = 23.dp,
                        tint = if (canApply) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = .5f))
                }
        }) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                if (headers) ProviderInlineFields(temporary, enabled, headers = true, inSheet = true) { temporary = it }
                else ProviderBalanceFields(temporary, enabled, { temporary = it }, testBalance)
                headerIssue?.let { SettingsNote(it, error = true) }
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
