package app.daiyu.android.model.catalog

import app.daiyu.android.model.ProviderProtocol
import app.daiyu.android.model.ProviderRequestOptions
import app.daiyu.android.model.ReasoningRequestPolicy
import app.daiyu.android.storage.EditingSettings
import app.daiyu.android.storage.ModelSettings
import org.json.JSONObject
import java.util.UUID

internal enum class CatalogModelSource { LOCAL, REMOTE }

/** The local per-model fields supported by the current host, without connection credentials. */
internal data class CatalogModelParameters(
    val localIdentity: String = UUID.randomUUID().toString(),
    val batteryEnabled: Boolean = false,
    val deviceStatusEnabled: Boolean = false,
    val requestOptions: ProviderRequestOptions = ProviderRequestOptions(openAiWebSearchEnabled = true),
    val contextWindowOverride: Int? = null,
    val reasoningOverride: Boolean? = null,
    val visionOverride: Boolean? = null,
    val source: CatalogModelSource = CatalogModelSource.LOCAL,
    val upstreamProtocol: ProviderProtocol? = null,
    val output: CatalogOutput? = null,
    val mediaInputs: CatalogMediaInputs? = null,
    // Explicit local choice only; imported output hints never enable generation.
    val generationOutput: CatalogOutput = CatalogOutput.OTHER,
) {
    init { require(upstreamProtocol != ProviderProtocol.UNKNOWN) }

    val reasoningSupported: Boolean get() = reasoningOverride ?: true
    val visionSupported: Boolean get() = visionOverride ?: true

    // A custom body may route to another wire model. Its inputs are not this record's.
    fun mediaInputsFor(model: String, options: ProviderRequestOptions): CatalogMediaInputs? =
        mediaInputs?.takeIf { ReasoningRequestPolicy.requestModel(model, options) == model }

    /** Retain only the CURRENT connection/credential; model-local policy comes from this record. */
    fun applyTo(current: ModelSettings, model: String): ModelSettings =
        forSelection(current, model).withStModelProtocol(upstreamProtocol)

    // Selecting a model persists provider preferences, not the run's protocol.
    fun forSelection(current: ModelSettings, model: String): ModelSettings = current.copy(
        model = model, batteryEnabled = batteryEnabled, deviceStatusEnabled = deviceStatusEnabled,
        requestOptions = requestOptions,
        contextWindowOverride = contextWindowOverride,
        reasoningOverride = reasoningOverride,
        visionOverride = visionOverride,
        defaultVisionSupported = true, catalogOutput = output,
        generationOutput = generationOutput,
        catalogMediaInputs = mediaInputsFor(model, requestOptions),
    )

    companion object {
        fun updated(settings: ModelSettings, previous: SavedCatalogModel<CatalogModelParameters>?): SavedCatalogModel<CatalogModelParameters> {
            val parameters = previous?.settings ?: CatalogModelParameters()
            return SavedCatalogModel(settings.model, previous?.displayName ?: settings.model,
                parameters.copy(batteryEnabled = settings.batteryEnabled,
                    deviceStatusEnabled = settings.deviceStatusEnabled, requestOptions = settings.requestOptions.copy(
                        openAiWebSearchEnabled = previous?.settings?.requestOptions?.openAiWebSearchEnabled
                            ?: settings.requestOptions.openAiWebSearchEnabled,
                        preferNativeSearch = previous?.settings?.requestOptions?.preferNativeSearch
                            ?: settings.requestOptions.preferNativeSearch)))
        }

        /** Preserve the loadForEditing error flag: its fallback options are NOT saved policy. */
        fun fromEditing(editing: EditingSettings): SavedCatalogModel<CatalogModelParameters> {
            check(!editing.requestOptionsUnavailable) { "原请求策略不可用，请先修复并保存配置" }
            return fromCurrent(editing.settings)
        }

        /** One-time migration of validated current settings, not loadForEditing fallback values. */
        fun fromCurrent(settings: ModelSettings) = SavedCatalogModel(
            settings.model, settings.model,
            CatalogModelParameters(batteryEnabled = settings.batteryEnabled,
                deviceStatusEnabled = settings.deviceStatusEnabled, requestOptions = settings.requestOptions),
        )

        /** Normal detached new-model defaults, NOT a copy of the active model's overrides. */
        fun newModel(remote: RemoteModel, source: CatalogModelSource = CatalogModelSource.REMOTE) =
            SavedCatalogModel(remote.id, remote.displayName, CatalogModelParameters(
                source = source, output = remote.output, mediaInputs = remote.mediaInputs))
    }
}

internal object CatalogModelParametersCodec : CatalogRecordCodec<CatalogModelParameters> {
    override fun withMediaInputs(record: CatalogModelParameters, inputs: CatalogMediaInputs?) =
        if (record.mediaInputs == inputs) record else record.copy(mediaInputs = inputs)

    override fun encode(record: CatalogModelParameters): String = JSONObject()
        .put("source", record.source.name)
        .put("local_identity", record.localIdentity)
        .put("battery", record.batteryEnabled)
        .put("device_status", record.deviceStatusEnabled)
        .put("request_options", record.requestOptions.encode())
        .put("context_window_override", record.contextWindowOverride ?: JSONObject.NULL)
        .put("reasoning_override", record.reasoningOverride ?: JSONObject.NULL)
        .put("vision_override", record.visionOverride ?: JSONObject.NULL)
        .apply { if (record.generationOutput != CatalogOutput.OTHER) put("generation_output", record.generationOutput.name) }
        .apply { record.output?.let { put("catalog_output", it.name) } }
        .apply { record.mediaInputs?.let {
            put("catalog_media_inputs", JSONObject().put("audio", it.audio ?: JSONObject.NULL)
                .put("video", it.video ?: JSONObject.NULL))
        } }
        .apply { record.upstreamProtocol?.let { put("upstream_protocol", it.wireName) } }.toString()

    override fun decode(encoded: String): CatalogModelParameters {
        val value = JSONObject(encoded)
        val required = setOf("local_identity", "battery", "device_status", "request_options")
        val optional = setOf("context_window_override", "reasoning_override", "vision_override", "source",
            "upstream_protocol", "catalog_output", "catalog_media_inputs", "generation_output")
        val keys = value.keys().asSequence().toSet()
        require(keys.containsAll(required) && keys.all { it in required || it in optional })
        fun optionalBoolean(key: String): Boolean? = if (!value.has(key) || value.isNull(key)) null
            else value.get(key) as? Boolean ?: error("Invalid capability override")
        val context = if (!value.has("context_window_override") || value.isNull("context_window_override")) null
            else (value.get("context_window_override") as? Int)?.also { require(it > 0) }
                ?: error("Invalid context window override")
        val mediaInputs = if (!value.has("catalog_media_inputs")) null else {
            val inputs = value.get("catalog_media_inputs") as? JSONObject ?: error("Invalid catalog inputs")
            require(inputs.keys().asSequence().toSet() == setOf("audio", "video"))
            fun flag(name: String): Boolean? = if (inputs.isNull(name)) null
                else inputs.get(name) as? Boolean ?: error("Invalid catalog input flag")
            CatalogMediaInputs(flag("audio"), flag("video")).takeIf { it.audio != null || it.video != null }
        }
        val identity = value.get("local_identity") as? String ?: error("Invalid local identity")
        require(UUID.fromString(identity).toString() == identity)
        return CatalogModelParameters(identity,
            value.get("battery") as? Boolean ?: error("Invalid battery flag"),
            value.get("device_status") as? Boolean ?: error("Invalid device flag"),
            ProviderRequestOptions.decode(value.get("request_options") as? String ?: error("Invalid model options")),
            context, optionalBoolean("reasoning_override"), optionalBoolean("vision_override"),
            if (value.has("source")) CatalogModelSource.valueOf(value.getString("source")) else CatalogModelSource.LOCAL,
            mediaInputs = mediaInputs,
            generationOutput = if (value.isNull("generation_output")) CatalogOutput.OTHER
                else CatalogOutput.valueOf(value.getString("generation_output")),
            output = if (value.isNull("catalog_output")) null else CatalogOutput.valueOf(value.getString("catalog_output")),
            upstreamProtocol = if (value.isNull("upstream_protocol")) null else requireNotNull(
                ProviderProtocol.entries.singleOrNull { it.wireName == value.get("upstream_protocol") }
            ) { "Invalid upstream protocol" })
    }
}
