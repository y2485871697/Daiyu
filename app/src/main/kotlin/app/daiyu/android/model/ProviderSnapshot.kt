package app.daiyu.android.model

import app.daiyu.android.domain.ReadOnlyTool
import app.daiyu.android.model.catalog.CatalogMediaInputs
import app.daiyu.android.model.catalog.CatalogOutput
import app.daiyu.android.storage.ModelSettings
import java.util.Collections

enum class ProviderProtocol(val wireName: String) {
    RESPONSES("responses"),
    MESSAGES("messages"),
    CHAT_COMPLETIONS("chat_completions"),
    GEMINI("gemini"),
    UNKNOWN("unknown")
}

class UnsupportedProviderException(protocol: String) :
    IllegalArgumentException("不支持的模型协议: $protocol")

class MissingProviderCredentialException :
    IllegalArgumentException("模型供应商缺少凭据；请重新输入密钥")

/** Validated, immutable configuration retained for one run; diagnostics redact the key. */
class ProviderSnapshot private constructor(
    val usageIdentity: UsageModelIdentity?,
    val protocol: ProviderProtocol,
    val endpoint: String,
    val model: String,
    val apiKey: String,
    val oauth: app.daiyu.android.model.oauth.CodexAuth?,
    val responsesPath: String,
    val batteryEnabled: Boolean,
    val deviceStatusEnabled: Boolean,
    val requestOptions: ProviderRequestOptions,
    val customHeaders: ProviderHeaders,
    /** Effective image policy: catalog declaration first, otherwise the original host capability. */
    val imageInputSupported: Boolean?,
    val contextWindowOverride: Int?,
    val reasoningOverride: Boolean?,
    val visionOverride: Boolean?,
    val defaultVisionSupported: Boolean?,
    val catalogOutput: CatalogOutput?,
    val generationOutput: CatalogOutput,
    val catalogMediaInputs: CatalogMediaInputs?,
    tools: Set<ReadOnlyTool>
) {
    val tools: Set<ReadOnlyTool> =
        Collections.unmodifiableSet(tools.toSet())

    fun asModelSettings(): ModelSettings = ModelSettings(
        usageIdentity = usageIdentity,
        endpoint = endpoint,
        model = model,
        apiKey = apiKey,
        oauth = oauth,
        batteryEnabled = batteryEnabled,
        responsesPath = responsesPath,
        deviceStatusEnabled = deviceStatusEnabled,
        protocol = protocol,
        requestOptions = requestOptions,
        customHeaders = customHeaders,
        contextWindowOverride = contextWindowOverride,
        reasoningOverride = reasoningOverride,
        visionOverride = visionOverride,
        defaultVisionSupported = defaultVisionSupported, catalogOutput = catalogOutput,
        generationOutput = generationOutput, catalogMediaInputs = catalogMediaInputs,
    )

    internal fun withoutNativeSearch(): ProviderSnapshot = if (!requestOptions.nativeSearchRequested) this else
        capture(asModelSettings().copy(requestOptions = requestOptions.copy(preferNativeSearch = false)),
            protocol, imageInputSupported)

    override fun toString(): String =
        "ProviderSnapshot(protocol=${protocol.wireName}, endpoint=$endpoint, model=$model, " +
            "responsesPath=$responsesPath, batteryEnabled=$batteryEnabled, " +
            "deviceStatusEnabled=$deviceStatusEnabled, imageInputSupported=$imageInputSupported, tools=$tools, apiKey=<redacted>)"

    override fun equals(other: Any?): Boolean = other is ProviderSnapshot &&
        protocol == other.protocol && endpoint == other.endpoint && model == other.model &&
        apiKey == other.apiKey && oauth == other.oauth && responsesPath == other.responsesPath &&
        batteryEnabled == other.batteryEnabled && deviceStatusEnabled == other.deviceStatusEnabled &&
        contextWindowOverride == other.contextWindowOverride && reasoningOverride == other.reasoningOverride &&
        generationOutput == other.generationOutput &&
        catalogOutput == other.catalogOutput && catalogMediaInputs == other.catalogMediaInputs &&
        visionOverride == other.visionOverride && defaultVisionSupported == other.defaultVisionSupported && tools == other.tools && requestOptions == other.requestOptions && customHeaders == other.customHeaders && imageInputSupported == other.imageInputSupported

    override fun hashCode(): Int {
        var result = protocol.hashCode()
        result = 31 * result + endpoint.hashCode()
        result = 31 * result + model.hashCode()
        result = 31 * result + apiKey.hashCode()
        result = 31 * result + (oauth?.hashCode() ?: 0)
        result = 31 * result + responsesPath.hashCode()
        result = 31 * result + batteryEnabled.hashCode()
        result = 31 * result + deviceStatusEnabled.hashCode()
        result = 31 * result + tools.hashCode()
        result = 31 * result + requestOptions.hashCode()
        result = 31 * result + customHeaders.hashCode()
        result = 31 * result + (imageInputSupported?.hashCode() ?: 0)
        result = 31 * result + (contextWindowOverride ?: 0)
        result = 31 * result + (reasoningOverride?.hashCode() ?: 0)
        result = 31 * result + (visionOverride?.hashCode() ?: 0)
        result = 31 * result + (defaultVisionSupported?.hashCode() ?: 0)
        result = 31 * result + generationOutput.hashCode()
        result = 31 * result + (catalogOutput?.hashCode() ?: 0)
        result = 31 * result + (catalogMediaInputs?.hashCode() ?: 0)
        return result
    }

    companion object {
        fun capture(settings: ModelSettings): ProviderSnapshot = capture(settings, settings.protocol)

        fun capture(settings: ModelSettings, protocol: ProviderProtocol, imageInputSupported: Boolean? = null): ProviderSnapshot {
            if (settings.apiKey.isBlank() && settings.oauth == null) throw MissingProviderCredentialException()
            if (protocol == ProviderProtocol.UNKNOWN) settings.validate()
            else settings.copy(protocol = protocol).validate()
            return ProviderSnapshot(
                usageIdentity = settings.usageIdentity,
                protocol = protocol,
                endpoint = settings.endpoint,
                model = settings.model,
                apiKey = settings.apiKey,
                oauth = settings.oauth,
                responsesPath = settings.responsesPath,
                batteryEnabled = settings.batteryEnabled,
                deviceStatusEnabled = settings.deviceStatusEnabled,
                requestOptions = settings.requestOptions,
                customHeaders = settings.customHeaders,
                imageInputSupported = settings.visionOverride ?: settings.defaultVisionSupported ?: imageInputSupported,
                contextWindowOverride = settings.contextWindowOverride,
                reasoningOverride = settings.reasoningOverride,
                visionOverride = settings.visionOverride,
                defaultVisionSupported = settings.defaultVisionSupported, catalogOutput = settings.catalogOutput,
                generationOutput = settings.generationOutput, catalogMediaInputs = settings.catalogMediaInputs,
                tools = settings.enabledTools()
            )
        }

        fun from(settings: ModelSettings): ProviderSnapshot = capture(settings)

        fun from(settings: ModelSettings, protocol: ProviderProtocol): ProviderSnapshot =
            capture(settings, protocol)
    }
}
