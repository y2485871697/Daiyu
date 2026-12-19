package app.daiyu.android.storage

import app.daiyu.android.model.catalog.*
import java.io.File
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import app.daiyu.android.domain.providerBaseUri
import app.daiyu.android.domain.responsesEndpoint
import app.daiyu.android.domain.messagesEndpoint
import app.daiyu.android.model.ProviderProtocol
import app.daiyu.android.model.UnsupportedProviderException
import app.daiyu.android.domain.ReadOnlyTool
import app.daiyu.android.model.ProviderRequestOptions
import app.daiyu.android.model.ProviderSnapshot
import java.security.KeyStore
import java.util.UUID
import android.content.SharedPreferences
import org.json.JSONObject
import java.net.URI
import java.util.Collections
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import app.daiyu.android.model.ProviderHeaders

data class ModelSettings(val endpoint: String, val model: String, val apiKey: String, val batteryEnabled: Boolean, val responsesPath: String = "", val deviceStatusEnabled: Boolean = false, val protocol: ProviderProtocol = ProviderProtocol.RESPONSES, val requestOptions: ProviderRequestOptions = ProviderRequestOptions(), val customHeaders: ProviderHeaders = ProviderHeaders.EMPTY,
    // Run-local catalog projection; these values are not stored in connection preferences.
    val contextWindowOverride: Int? = null,
    val reasoningOverride: Boolean? = null,
    val visionOverride: Boolean? = null,
    val usageIdentity: app.daiyu.android.model.UsageModelIdentity? = null,
    val oauth: app.daiyu.android.model.oauth.CodexAuth? = null,
    val defaultVisionSupported: Boolean? = null,
    val catalogOutput: CatalogOutput? = null,
    val catalogMediaInputs: CatalogMediaInputs? = null,
    val generationOutput: CatalogOutput = CatalogOutput.OTHER,
) {
    val hasModelOverrides: Boolean get() = contextWindowOverride != null || reasoningOverride != null || visionOverride != null
    fun enabledTools(): Set<ReadOnlyTool> = buildSet {
        if (batteryEnabled) add(ReadOnlyTool.BATTERY)
        if (deviceStatusEnabled) add(ReadOnlyTool.DEVICE_STATUS)
    }
    fun requestEndpoint(): String = when (protocol) {
        ProviderProtocol.RESPONSES -> responsesEndpoint(endpoint, responsesPath)
        ProviderProtocol.MESSAGES -> {
            messagesEndpoint(endpoint)
        }
        ProviderProtocol.CHAT_COMPLETIONS, ProviderProtocol.GEMINI -> app.daiyu.android.model.NativeCompletionRequest.endpoint(this)
        ProviderProtocol.UNKNOWN -> throw UnsupportedProviderException(protocol.wireName)
    }
    fun requestSnapshot(): ProviderSnapshot = ProviderSnapshot.capture(this)
    override fun toString(): String =
        "ModelSettings(protocol=${protocol.wireName}, endpoint=$endpoint, model=$model, apiKey=<redacted>, batteryEnabled=$batteryEnabled, " +
            "responsesPath=$responsesPath, deviceStatusEnabled=$deviceStatusEnabled, requestOptions=$requestOptions)"
    fun validate() {
        require(!app.daiyu.android.voice.providers.DoubaoSpeech.isOpenspeech(endpoint)) { "豆包语音提供商不能用于聊天" }
        validateConnection()
        require(model.isNotBlank()) { "请先在模型页选择模型" }
    }
    fun validateConnection() {
        if (app.daiyu.android.voice.providers.DoubaoSpeech.isOpenspeech(endpoint))
            app.daiyu.android.voice.providers.DoubaoSpeech.validateBaseUrl(endpoint)
        requestEndpoint()
        if (oauth != null) {
            require(protocol == ProviderProtocol.RESPONSES) { "OAuth 仅支持 Responses 协议" }
            app.daiyu.android.model.oauth.CodexOAuthProtocol.requireEndpoint(endpoint, responsesPath)
            require(apiKey.isEmpty()) { "OAuth 不使用 API Key" }
            customHeaders.validateCodexRouting()
        }
        requestOptions.validate(protocol, requestOptions.nativeSearchEnabled(protocol, model, endpoint))
        require(contextWindowOverride == null || contextWindowOverride > 0) { "上下文窗口必须为正整数" }
        if ((hasModelOverrides || requestOptions.nativeSearchRequested) && requestOptions.customBody.isNotEmpty()) {
            val body = app.daiyu.android.model.MessagesRequest.jsonObject(requestOptions.customBody)
            require(!body.has("model") || body.opt("model") == model) { "自定义请求体 model 与能力声明所选模型冲突" }
        }
        require(model.length<=200 && (oauth != null || apiKey.isNotBlank()) && apiKey.length<=8192) {"请填写有效密钥"}
        require(!apiKey.contains('\n') && !apiKey.contains('\r')) {"密钥含非法换行"}
    }
}
class CredentialUnavailableException:IllegalStateException("已保存密钥不可用；请重新输入密钥")
data class EditingSettings(val settings:ModelSettings,val credentialUnavailable:Boolean,val requestOptionsUnavailable:Boolean = false,val headersUnavailable:Boolean = false,
    // Catalog presentation only; never used as the upstream request model.
    val modelDisplayName: String? = null,
)

/** A detached preview, not an authorization. Snapshots preserve absent versus explicitly empty fields. */
class NonSecretRestorePlan internal constructor(
    private val storeIdentity: Any,
    before: Map<String, Any?>,
    after: Map<String, Any?>,
    val isNoOp: Boolean,
    val credentialRebindRequired: Boolean
) {
    internal fun belongsTo(identity: Any): Boolean = storeIdentity === identity
    val before: Map<String, Any?> = Collections.unmodifiableMap(LinkedHashMap(before))
    val after: Map<String, Any?> = Collections.unmodifiableMap(LinkedHashMap(after))
}
class ModelSettingsStore internal constructor(
    context: Context,
    private val keyAliasPrefix: String,
    private val namespace: String = "model-settings",
) {
    constructor(context:Context):this(context,"model-api-key")
    init {
        require(namespace.matches(Regex("[a-zA-Z0-9._-]+"))) { "模型设置 namespace 无效" }
        require(keyAliasPrefix.isNotBlank())
    }
    init { app.daiyu.android.model.oauth.CodexOAuthRuntime.initialize(context) }
    private val preferences=context.getSharedPreferences(namespace,Context.MODE_PRIVATE)
    private val restoreIdentity = Any()
    internal val modelCatalog by lazy { FileSavedModelCatalogPersistence(
        File(context.filesDir, if (namespace == "model-settings") "model-catalog/primary.bin"
            else "model-catalog/$namespace.bin"), CatalogModelParametersCodec) }
    /** Only for a permanently retired slot under the registry lock. Shared OAuth accounts
     * are not owned by this slot; remove their reference, not the account itself. */
    internal fun clearRetiredProvider() = modelCatalog.readConfiguration {
        synchronized(lock) {
            val owner = preferences.getString("key-owner", null)
            val alias = preferences.getString("key-alias", null)
            if (owner != null && alias != null && alias.startsWith("$keyAliasPrefix.$owner.")) {
                val suffix = alias.removePrefix("$keyAliasPrefix.$owner.")
                if (runCatching { UUID.fromString(suffix).toString() == suffix }.getOrDefault(false)) {
                    keyStore().deleteEntry(alias)
                }
            }
            check(preferences.edit().clear().commit())
            failedStores.remove(preferences)
        }
        modelCatalog.current()?.let { check(modelCatalog.deleteProvider(it.providerIdentity)) }
        Unit
    }
    internal fun modelCatalogSnapshot(): SavedModelCatalogSnapshot<CatalogModelParameters> =
        modelCatalog.readConfiguration {
        checkCatalogConfiguration()
        clearMissingCatalogSelection()
        modelCatalog.registerFrom {
            val editing = synchronized(lock) { editingWithoutCredential(includeHeadersState = false) }
            check(!editing.requestOptionsUnavailable) { "请求策略已损坏；请先明确修复再导入模型" }
            val current = editing.settings
            check(current.endpoint.isNotBlank()) { "请先保存服务商配置" }
            check(current.protocol != ProviderProtocol.UNKNOWN) { "请先修复模型协议" }
            if (current.model.isBlank()) emptyList() else listOf(CatalogModelParameters.fromCurrent(current))
        }
        }
    /** 读取本地目录元数据，排除凭据；已删除供应商保持删除状态。 */
    internal fun localModelCatalogSnapshot(): SavedModelCatalogSnapshot<CatalogModelParameters>? = modelCatalog.readConfiguration {
        checkCatalogConfiguration()
        modelCatalog.current()
    }
    /** Effective target for local consent; never decrypts credentials or connection headers. */
    internal fun catalogRequestEndpoint(apiModel: String): String = summaryRequestMetadata(apiModel).requestEndpoint()

    /** Consent metadata only: never decrypt keys/headers or validate an empty credential. */
    internal fun summaryRequestMetadata(apiModel: String? = null): ModelSettings {
        val metadata = synchronized(lock) {
            checkCatalogConfiguration()
            val editing = editingWithoutCredential(includeHeadersState = false)
            check(!editing.requestOptionsUnavailable) { "模型请求策略不可用" }
            editing.settings.copy(model = apiModel ?: editing.settings.model)
        }
        if (!isStModelEndpoint(metadata.endpoint) || metadata.model.isBlank()) return metadata
        val parameters = modelCatalog.readRegisteredModel(metadata.model)?.settings
        return if (apiModel != null && parameters != null) parameters.applyTo(metadata, apiModel)
        else metadata.withStModelProtocol(parameters?.upstreamProtocol)
    }

    internal fun loadForRun(modelId: String? = null): ModelSettings = modelCatalog.readConfiguration {
        clearMissingCatalogSelection()
        val current = load()
        check(modelId != null || current.model.isNotBlank()) { "请先在模型页选择模型" }
        val selected = modelCatalog.readRegisteredModel(modelId ?: current.model)
        if (modelId == null) current.copy(
            requestOptions = current.requestOptions.copy(openAiWebSearchEnabled =
                selected?.settings?.requestOptions?.openAiWebSearchEnabled ?: current.requestOptions.openAiWebSearchEnabled,
                preferNativeSearch = selected?.settings?.requestOptions?.preferNativeSearch ?: current.requestOptions.preferNativeSearch),
            contextWindowOverride = selected?.settings?.contextWindowOverride,
            reasoningOverride = selected?.settings?.reasoningOverride, visionOverride = selected?.settings?.visionOverride,
            defaultVisionSupported = true, catalogOutput = selected?.settings?.output,
            generationOutput = selected?.settings?.generationOutput ?: CatalogOutput.OTHER,
            catalogMediaInputs = selected?.settings?.mediaInputsFor(current.model, current.requestOptions),
        ).withStModelProtocol(selected?.settings?.upstreamProtocol)
        else checkNotNull(selected) { "摘要模型不在本地目录中" }.let { it.settings.applyTo(current, it.id) }
    }

    internal fun checkCatalogConfiguration() = synchronized(lock) {
        check(!catalogRecoveryRequired()) { "提供商保存未完成；请重新输入密钥并保存配置" }
    }
    private fun catalogRecoveryRequired(): Boolean = try {
        preferences.getBoolean(CATALOG_PENDING, false)
    } catch (_: Exception) { true }

    /** Directory browsing needs only the protocol, never key decryption or execution readiness. */
    internal fun localModelCatalogProtocol(): ProviderProtocol = synchronized(lock) {
        check(!catalogRecoveryRequired()) { "提供商保存未完成；请重新输入密钥并保存配置" }
        readProtocol().also { check(it != ProviderProtocol.UNKNOWN) { "模型协议无效；请到模型设置重新选择" } }
    }

    /** Worker-only strict path: UI must retain this ticket from the displayed local snapshot. */
    internal fun selectCatalogModel(expected: ModelSettings, selection: CatalogModelSelection<CatalogModelParameters>,
        cancelled: () -> Boolean = { false },
    ): Unit =
        modelCatalog.consumeSelection(selection) { record -> synchronized(lock) {
            val current = load()
            check(current == expected) { "模型配置已变更，请重新打开选择器" }
            check(!cancelled()) { "模型选择页面已关闭" }
            val selected = record.settings.forSelection(current, record.id)
            selected.withStModelProtocol(record.settings.upstreamProtocol).validate()
            if (selected != current) save(selected)
        } }

    internal fun renameCatalogModel(
        selection: CatalogModelSelection<CatalogModelParameters>, name: String, cancelled: () -> Boolean,
    ): CatalogLocalEditResult = modelCatalog.editSelection(selection, name, cancelled)

    internal fun deleteCatalogModel(
        selection: CatalogModelSelection<CatalogModelParameters>, cancelled: () -> Boolean,
    ): CatalogLocalEditResult = deleteCatalogModels(listOf(selection), cancelled)

    internal fun deleteCatalogModels(
        selections: List<CatalogModelSelection<CatalogModelParameters>>, cancelled: () -> Boolean,
        committed: () -> Unit = {},
    ): CatalogLocalEditResult = modelCatalog.readConfiguration {
        val result = modelCatalog.deleteSelections(selections, cancelled)
        // The catalog rename has committed. A preference failure must not report a failed deletion.
        if (result == CatalogLocalEditResult.APPLIED) {
            committed()
            runCatching { clearMissingCatalogSelection() }
        }
        result
    }

    /** Catalog absence is the durable cleanup receipt, including after process death. No key read/rotation. */
    internal fun clearMissingCatalogSelection(): Unit = modelCatalog.readConfiguration {
        val catalog = modelCatalog.current() ?: return@readConfiguration
        synchronized(lock) {
            val selected = preferences.getString("model", "").orEmpty()
            if (selected.isNotBlank() && catalog.models.none { it.id == selected }) {
                check(preferences.edit().putString("model", "").commit()) { "模型选择清理未保存" }
            }
        }
    }

    internal fun nonSecretConfiguration(): Map<String, Any?> = synchronized(lock) { readNonSecretConfiguration() }
    private fun readNonSecretConfiguration(includeProtocol: Boolean = true): Map<String, Any?> = buildMap {
        listOf("endpoint", "model", "responses-path").forEach { key ->
            if(preferences.contains(key)) put(key, preferences.getString(key, null))
        }
        listOf("battery", "device-status").forEach { key ->
            if(preferences.contains(key)) put(key, preferences.getBoolean(key, false))
        }
        if(includeProtocol && preferences.contains("protocol")) put("protocol", preferences.getString("protocol", null))
    }

    /** Manual recovery only; importing backup metadata never calls this API automatically.
     * Reads the five legacy fields and optional protocol, never all preferences or credential material.
     * Empty JSON is a true no-op; omissions keep their old value and presence.
     */
    fun prepareNonSecretRestore(configuration: JSONObject): NonSecretRestorePlan = synchronized(lock) {
        val supplied = validateRestoreConfiguration(configuration)
        val before = readNonSecretConfiguration()
        val after = LinkedHashMap(before)
        after.putAll(supplied)
        if(supplied["protocol"] == "responses") after.remove("protocol")
        if(supplied.isNotEmpty()) {
            val protocol = after["protocol"] ?: "responses"
            require(protocol in setOf("responses", "messages", "chat_completions", "gemini")) { "模型协议无效" }
            if(protocol != "responses") {
                require(after["responses-path"] == null || after["responses-path"] == "") { "所选协议不使用 Responses 路径" }
                (after["endpoint"] as? String)?.takeIf { it.isNotEmpty() }?.let {
                    ModelSettings(it, after["model"] as? String ?: "restore-model", "validation-only", false,
                        protocol = ProviderProtocol.entries.first { p -> p.wireName == protocol }).requestEndpoint()
                }
            }
            if (protocol == "responses") (after["endpoint"] as? String)?.takeIf { it.isNotEmpty() }?.let {
                responsesEndpoint(it, after["responses-path"] as? String ?: "")
            }
            // Backup data is not authorization to execute device tools.
            after["battery"] = false
            after["device-status"] = false
        }
        val rebind = listOf("endpoint", "responses-path", "model").any { before[it] != after[it] }
            || (before["protocol"] ?: "responses") != (after["protocol"] ?: "responses")
        NonSecretRestorePlan(restoreIdentity, before, after, supplied.isEmpty(), rebind)
    }

    /** Apply only after explicit user approval of this preview. Commit and compensation never touch keys. */
    fun applyNonSecretRestore(plan: NonSecretRestorePlan, authorized: Boolean): Unit = modelCatalog.configurationChange { synchronized(lock) {
        require(authorized) { "恢复配置需要明确授权" }
        require(plan.belongsTo(restoreIdentity)) { "恢复计划不属于当前设置" }
        check(preferences !in failedStores) { "模型设置存储不可用；请重新保存" }
        check(readNonSecretConfiguration() == plan.before) { "模型设置已变化；请重新预览恢复计划" }
        if(plan.isNoOp) return@synchronized
        val changed = configurationFields.filter { name ->
            plan.before.containsKey(name) != plan.after.containsKey(name) || plan.before[name] != plan.after[name]
        }
        // Do not remove an existing gate, even when this preview changes only tool switches.
        val gateWasPresent = preferences.contains(REBIND_REQUIRED)
        val gateWasRequired = credentialRebindRequired()
        val writeGate = plan.credentialRebindRequired && !gateWasRequired
        if(changed.isEmpty() && !writeGate) return@synchronized
        try {
            val editor = preferences.edit()
            changed.forEach { putField(editor, it, plan.after) }
            if(writeGate) editor.putBoolean(REBIND_REQUIRED, true)
            check(editor.commit()) { "配置恢复提交失败" }
            // Rebound connections remain gated until an explicit credential save rotates identity.
            // Tool-only restores still update the active model's durable local policy.
            if (!plan.credentialRebindRequired) {
                val editing = editingWithoutCredential(includeHeadersState = false)
                if (!editing.requestOptionsUnavailable) modelCatalog.updateExistingRegisteredModel(editing.settings.model) {
                    CatalogModelParameters.updated(editing.settings, it)
                }
            }
        } catch (_: Exception) {
            val restored = try {
                val editor = preferences.edit()
                changed.forEach { putField(editor, it, plan.before) }
                if(writeGate) {
                    if(gateWasPresent) editor.putBoolean(REBIND_REQUIRED, gateWasRequired)
                    else editor.remove(REBIND_REQUIRED)
                }
                editor.commit()
            } catch (_: Exception) { false }
            if(!restored) failedStores.add(preferences)
            throw IllegalStateException("配置未恢复；原设置补偿失败时须显式重新保存")
        }
    } }

    private fun readProtocol(): ProviderProtocol = try {
        if(!preferences.contains("protocol")) ProviderProtocol.RESPONSES
        else when(preferences.getString("protocol", null)) {
            "responses" -> ProviderProtocol.RESPONSES
            "messages" -> ProviderProtocol.MESSAGES
            "chat_completions" -> ProviderProtocol.CHAT_COMPLETIONS
            "gemini" -> ProviderProtocol.GEMINI
            else -> ProviderProtocol.UNKNOWN
        }
    } catch (_: Exception) { ProviderProtocol.UNKNOWN }

    private fun credentialRebindRequired(): Boolean = try {
        preferences.getBoolean(REBIND_REQUIRED, false)
    } catch (_: Exception) { true } // Malformed gate fails closed before any decryption.

    private fun readOAuth(): app.daiyu.android.model.oauth.CodexAuth? =
        if (!preferences.contains("oauth-reference")) null
        else preferences.getString("oauth-reference", null)?.let { app.daiyu.android.model.oauth.CodexAuth(it) }

    private fun readRequestOptions(): ProviderRequestOptions = ProviderRequestOptions.decode(
        if (preferences.contains("request-options")) preferences.getString("request-options", null)
            ?: throw IllegalStateException("模型请求配置无效；请重新保存") else null)

    private fun readRequestHeaders(): ProviderHeaders {
        if (!preferences.contains("request-headers") && !preferences.contains("request-headers-iv")) return ProviderHeaders.EMPTY
        val encrypted = preferences.getString("request-headers", null) ?: throw CredentialUnavailableException()
        require(encrypted.length <= 32 * 1024)
        val iv = preferences.getString("request-headers-iv", null) ?: throw CredentialUnavailableException()
        require(iv.length <= 32)
        val alias = preferences.getString("key-alias", null) ?: throw CredentialUnavailableException()
        if (!alias.startsWith("$keyAliasPrefix.")) throw CredentialUnavailableException()
        val key = existingKey(alias) ?: throw CredentialUnavailableException()
        val nonce = Base64.decode(iv, Base64.NO_WRAP)
        require(nonce.size == 12)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, nonce))
        cipher.updateAAD("$namespace/provider-headers-v1".toByteArray(Charsets.UTF_8))
        return ProviderHeaders.parse(String(cipher.doFinal(Base64.decode(encrypted, Base64.NO_WRAP)), Charsets.UTF_8))
    }

    private fun editingWithoutCredential(includeHeadersState: Boolean = true): EditingSettings {
        val values = readNonSecretConfiguration(includeProtocol = false)
        // Connection headers are not model-local policy and are never decrypted here.
        var optionsUnavailable = false
        val options = try {
            readRequestOptions().also {
                val protocol = readProtocol()
                if (protocol != ProviderProtocol.UNKNOWN) it.validate(protocol, it.nativeSearchEnabled(protocol, preferences.getString("model", "") ?: "", preferences.getString("endpoint", "") ?: ""))
            }
        } catch (_: Exception) {
            optionsUnavailable = true; ProviderRequestOptions()
        }
        return EditingSettings(ModelSettings(values["endpoint"] as? String ?: "", values["model"] as? String ?: "", "",
            values["battery"] as? Boolean ?: false, values["responses-path"] as? String ?: "",
            values["device-status"] as? Boolean ?: false, readProtocol(), options, oauth = readOAuth()), true, optionsUnavailable,
            includeHeadersState && (preferences.contains("request-headers") || preferences.contains("request-headers-iv")))
    }
    private fun keyStore()=KeyStore.getInstance("AndroidKeyStore").apply {load(null)}
    private fun existingKey(alias:String)=keyStore().getKey(alias,null) as? SecretKey
    private fun newKey(alias:String):SecretKey=KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore").apply {
        init(KeyGenParameterSpec.Builder(alias,KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT).setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
    }.generateKey()
    private fun discardKey(alias:String) {try {keyStore().deleteEntry(alias)} catch (_:Exception) {}}
    fun loadForEditing():EditingSettings=synchronized(lock) {
        if(preferences in failedStores || credentialRebindRequired() || catalogRecoveryRequired() || readProtocol() == ProviderProtocol.UNKNOWN) {
            return@synchronized editingWithoutCredential()
        }
        val values=preferences.all
        var unavailable=false
        var optionsUnavailable = false
        val options=try { readRequestOptions().also { it.validate(readProtocol(), it.nativeSearchEnabled(readProtocol(),
            values["model"] as? String ?: "", values["endpoint"] as? String ?: "")) } }
        catch (_:Exception) {unavailable=true;optionsUnavailable=true;ProviderRequestOptions()}
        val apiKey=try {
            val encrypted=values["key"] as? String
            if(encrypted==null) {
                if(values.keys.any {it in setOf("key","iv","key-alias")}) throw CredentialUnavailableException()
                ""
            } else {
                val alias=if("key-alias" in values) values["key-alias"] as? String ?: throw CredentialUnavailableException() else keyAliasPrefix
                // Isolated profiles must never decrypt a copied main-model alias or use its legacy key.
                if (namespace != "model-settings" && !alias.startsWith("$keyAliasPrefix."))
                    throw CredentialUnavailableException()
                val key=existingKey(alias) ?: throw CredentialUnavailableException()
                val iv=values["iv"] as? String ?: throw CredentialUnavailableException()
                val cipher=Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE,key,GCMParameterSpec(128,Base64.decode(iv,Base64.NO_WRAP)))
                String(cipher.doFinal(Base64.decode(encrypted,Base64.NO_WRAP)),Charsets.UTF_8)
            }
        } catch (_:Exception) {unavailable=true;""}
        var headersUnavailable = false
        val headers = if (!unavailable) try { readRequestHeaders() }
            catch (_: Exception) { unavailable = true; headersUnavailable = true; ProviderHeaders.EMPTY }
        else {
            headersUnavailable = preferences.contains("request-headers") || preferences.contains("request-headers-iv")
            ProviderHeaders.EMPTY
        }
        EditingSettings(ModelSettings(values["endpoint"] as? String ?: "",values["model"] as? String ?: "",apiKey,
            values["battery"] as? Boolean ?: false,values["responses-path"] as? String ?: "",values["device-status"] as? Boolean ?: false,readProtocol(),options,headers, oauth = readOAuth()),unavailable,optionsUnavailable,headersUnavailable)
    }
    fun load():ModelSettings=synchronized(lock) {
        check(readProtocol() != ProviderProtocol.UNKNOWN) {"模型协议无效；请到模型设置重新选择"}
        check(preferences !in failedStores) {"模型设置存储不可用；请重新保存"}
        if(credentialRebindRequired() || catalogRecoveryRequired()) throw CredentialUnavailableException()
        val loaded=loadForEditing()
        if(loaded.credentialUnavailable) throw CredentialUnavailableException()
        loaded.settings
    }
    /** Legacy live-remote entry. New local pickers must use selectCatalogModel with their ticket. */
    fun selectModel(expected: ModelSettings, model: String): Unit = modelCatalog.configurationChange { synchronized(lock) {
        check(load() == expected) { "模型配置已变更，请重新打开选择器" }
        val local = modelCatalogSnapshot().selectionFor(model)
        if (local != null) selectCatalogModel(expected, local)
        else if (model != expected.model) {
            // A remotely discovered, not-yet-local model uses detached defaults, NEVER active overrides.
            save(CatalogModelParameters().forSelection(expected, model))
        }
    } }
    fun save(settings:ModelSettings, protocolChangeAuthorized: Boolean = false, requestOptionsReplacementAuthorized: Boolean = false, headersReplacementAuthorized: Boolean = false, allowUnselectedModel: Boolean = false):Unit=modelCatalog.configurationChange { synchronized(lock) {
        if (allowUnselectedModel) settings.validateConnection() else settings.validate()
        val previousEditing = loadForEditing()
        val previousConnection = previousEditing.settings
        val connectionChanged = previousEditing.credentialUnavailable ||
            previousConnection.endpoint != settings.endpoint || previousConnection.apiKey != settings.apiKey ||
            previousConnection.customHeaders != settings.customHeaders || previousConnection.oauth != settings.oauth
        val previousOptionsValid = try {
            val previousOptions = readRequestOptions()
            val previousProtocol = readProtocol()
            if (previousProtocol != ProviderProtocol.UNKNOWN) previousOptions.validate(previousProtocol, previousOptions.nativeSearchEnabled(
                previousProtocol, previousConnection.model, previousConnection.endpoint))
            true
        } catch (_: Exception) { false }
        require(!previousEditing.headersUnavailable ||
            (!preferences.contains("request-headers") && !preferences.contains("request-headers-iv")) || headersReplacementAuthorized) { "原请求头不可用；替换或清除需要明确确认" }
        require(previousOptionsValid || requestOptionsReplacementAuthorized) { "请求策略已损坏；替换或重置需要明确确认" }
        require(readProtocol() == settings.protocol || protocolChangeAuthorized) {"切换协议需要明确保存确认"}
        val previous=preferences.all
        val owner=previous["key-owner"] as? String ?: UUID.randomUUID().toString()
        val alias="$keyAliasPrefix.$owner.${UUID.randomUUID()}"
        var committed=false
        var attempted=false
        var catalogReplaced=false
        try {
            val key = newKey(alias)
            val cipher=Cipher.getInstance("AES/GCM/NoPadding");cipher.init(Cipher.ENCRYPT_MODE,key)
            val encrypted=Base64.encodeToString(cipher.doFinal(settings.apiKey.toByteArray(Charsets.UTF_8)),Base64.NO_WRAP)
            val headerCipher = if (settings.customHeaders.isEmpty) null else Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(Cipher.ENCRYPT_MODE, key)
                updateAAD("$namespace/provider-headers-v1".toByteArray(Charsets.UTF_8))
            }
            val encryptedHeaders = headerCipher?.let {
                Base64.encodeToString(it.doFinal(settings.customHeaders.encode().toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
            }
            attempted=true
            committed=preferences.edit().putString("endpoint",settings.endpoint).putString("model",settings.model)
                .remove("approved-http-base") // Drop obsolete per-address consent on the next save.
                .putString("responses-path",settings.responsesPath).putBoolean("device-status",settings.deviceStatusEnabled).putBoolean("battery",settings.batteryEnabled)
                .apply {
                    if(settings.protocol != ProviderProtocol.RESPONSES) putString("protocol", settings.protocol.wireName)
                    else remove("protocol")
                }
                .apply {
                    if(settings.requestOptions == ProviderRequestOptions()) remove("request-options")
                    else putString("request-options", settings.requestOptions.encode())
                }
                .apply {
                    if (headerCipher == null) { remove("request-headers"); remove("request-headers-iv") }
                    else {
                        putString("request-headers", encryptedHeaders)
                        putString("request-headers-iv", Base64.encodeToString(headerCipher.iv, Base64.NO_WRAP))
                    }
                }
                .apply { if (settings.oauth == null) remove("oauth-reference") else putString("oauth-reference", settings.oauth.id) }
                .putString("key-owner",owner).putString("key-alias",alias).putString("iv",Base64.encodeToString(cipher.iv,Base64.NO_WRAP)).putString("key",encrypted)
                .apply { if (connectionChanged) putBoolean(CATALOG_PENDING, true) }
                .remove(REBIND_REQUIRED).commit()
            check(committed) {"模型设置保存失败"}
            // Still under catalog -> settings locks. A catalog failure compensates preferences below.
            // A connection/key change starts a fresh identity, even if wire model IDs happen to match.
            if (connectionChanged) {
                val speechOnly = app.daiyu.android.voice.providers.DoubaoSpeech.isOpenspeech(settings.endpoint)
                val initialModels = if (speechOnly) app.daiyu.android.voice.providers.DoubaoSpeech.catalogModels.map { (id, label) ->
                    CatalogModelParameters.newModel(RemoteModel(id, label), CatalogModelSource.LOCAL)
                } else if (settings.model.isBlank()) emptyList() else listOf(CatalogModelParameters.fromCurrent(settings))
                modelCatalog.replaceRegisteredProvider(initialModels)
                catalogReplaced = true
                modelCatalog.register(initialModels)
                check(preferences.edit().remove(CATALOG_PENDING).commit()) { "提供商目录保存未确认" }
            } else {
                if (previousConnection.model.isNotBlank() && previousConnection.model != settings.model && !previousEditing.requestOptionsUnavailable) {
                    modelCatalog.updateExistingRegisteredModel(previousConnection.model) {
                        CatalogModelParameters.updated(previousConnection, it)
                    }
                }
                if (settings.model.isNotBlank()) modelCatalog.updateRegisteredModel(settings.model) { CatalogModelParameters.updated(settings, it) }
            }
        } catch (_:Exception) {
            if (catalogReplaced) {
                failedStores.add(preferences)
                // A published catalog must not be paired with compensated old credentials.
                runCatching { preferences.edit().putBoolean(CATALOG_PENDING, true).commit() }
                throw IllegalStateException("提供商保存未完成；请重新输入密钥并保存配置")
            }
            if(!attempted) discardKey(alias)
            else {
                val restored=try {
                    val editor=preferences.edit()
                    fields.forEach {name->when(val value=previous[name]) {
                        null->editor.remove(name)
                        is String->editor.putString(name,value)
                        is Boolean->editor.putBoolean(name,value)
                        else->error("设置字段类型无效")
                    }}
                    editor.commit()
                } catch (_:Exception) {false}
                if(restored) discardKey(alias) else {
                    failedStores.add(preferences)
                    // A failed commit may already have removed the gate in SharedPreferences' memory.
                    // Keep a pre-existing rebind requirement fail-closed across reopen where storage permits.
                    if(previous[REBIND_REQUIRED] == true) {
                        try { preferences.edit().putBoolean(REBIND_REQUIRED, true).commit() } catch (_: Exception) {}
                    }
                }
            }
            throw IllegalStateException("模型设置未保存；请重新保存")
        }
        if(committed) {
            failedStores.remove(preferences)
            val oldAlias=previous["key-alias"] as? String
            val oldOwner=previous["key-owner"] as? String
            if(oldAlias!=null && oldOwner==owner && oldAlias.startsWith("$keyAliasPrefix.$owner.")) {
                val suffix=oldAlias.removePrefix("$keyAliasPrefix.$owner.")
                if(runCatching {UUID.fromString(suffix).toString()==suffix}.getOrDefault(false)) discardKey(oldAlias)
            }
        }
    } }
    companion object {
        private val lock=Any()
        private val failedStores=java.util.Collections.newSetFromMap(java.util.WeakHashMap<SharedPreferences,Boolean>())
        private const val REBIND_REQUIRED = "credential-rebind-required"
        private const val CATALOG_PENDING = "catalog-configuration-pending"
        private val configurationFields = listOf("endpoint", "model", "responses-path", "device-status", "battery", "protocol")
        private val fields = configurationFields + listOf("oauth-reference", "request-options", "request-headers", "request-headers-iv", "key-owner", "key-alias", "iv", "key", REBIND_REQUIRED, CATALOG_PENDING)

        private fun putField(editor: SharedPreferences.Editor, name: String, values: Map<String, Any?>) {
            if(!values.containsKey(name)) editor.remove(name)
            else when(val value = values[name]) {
                null -> editor.putString(name, null)
                is String -> editor.putString(name, value)
                is Boolean -> editor.putBoolean(name, value)
                else -> error("设置字段类型无效")
            }
        }

        // Intentionally stricter than backup metadata: this data will become active model settings.
        private fun validateRestoreConfiguration(configuration: JSONObject): Map<String, Any?> = buildMap {
            configuration.keys().forEach { name ->
                require(name in configurationFields) { "拒绝凭据或未知配置字段" }
                val value = configuration.get(name)
                if(name == "battery" || name == "device-status") {
                    require(value is Boolean) { "工具开关须为布尔值" }
                } else {
                    require(value is String) { "配置字段须为文本" }
                    if(name == "protocol") require(value in setOf("responses", "messages", "chat_completions", "gemini")) { "模型协议无效" }
                    require(value.length <= if(name == "model") 200 else 2000) { "配置字段过长" }
                    require(!value.contains('\n') && !value.contains('\r')) { "配置字段含非法换行" }
                    if(value.isNotEmpty()) when(name) {
                        "endpoint" -> {
                            providerBaseUri(value)
                        }
                        "responses-path" -> {
                            responsesEndpoint("https://restore.invalid", value)
                            require(!value.contains("..") && !URI(value).path.orEmpty().contains("..")) { "非法 Responses 路径" }
                        }
                        "model" -> require(value.isNotBlank()) { "模型名称不能为空白" }
                    }
                }
                put(name, value)
            }
        }
    }
}
