package app.daiyu.android.title

import android.content.Context
import android.content.SharedPreferences
import app.daiyu.android.model.ProviderProtocol
import app.daiyu.android.model.ProviderRequestOptions
import app.daiyu.android.model.ProviderSnapshot
import app.daiyu.android.storage.ConversationModelBinding
import app.daiyu.android.storage.ModelSettings
import app.daiyu.android.storage.ModelSettingsStore
import app.daiyu.android.storage.ProviderRepository
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/** Opaque profile identity, NOT the current chat-model selection. Never contains credentials. */
data class TitleModelBinding(val providerId: String, val modelId: String) {
    init { require(providerId.isNotBlank() && modelId.isNotBlank()) }
}
data class TitleModelSettings(
    val enabled: Boolean = false,
    val binding: TitleModelBinding? = null,
    val revision: String? = null,
    val automatic: Boolean = true,
    val entries: List<TitleModelEntry> = emptyList(),
)
data class TitleModelProfile(val binding: TitleModelBinding, val provider: ModelSettings)

class TitleModelUnavailableException : IllegalStateException("独立标题模型配置不可用，请检查模型绑定")

/** Worker-only. v2 stores directory references and protocol choices, never credentials,
 * headers or request bodies. A v1 profile stays bound to its own encrypted store. */
class TitleModelSettingsStore internal constructor(
    private val preferences: SharedPreferences,
    private val loadModel: () -> ModelSettings,
    private val saveModel: (ModelSettings, Boolean, Boolean) -> Unit,
    private val namespace: String = NAMESPACE,
    private val providers: ProviderRepository? = null,
    private val legacyLabels: SharedPreferences? = null,
) {
    private constructor(context: Context, providers: ProviderRepository, model: ModelSettingsStore) : this(
        context.getSharedPreferences(NAMESPACE, Context.MODE_PRIVATE), model::load,
        { p, protocol, options -> model.save(p, protocol, options) }, providers = providers,
        legacyLabels = context.getSharedPreferences("settings-model-selection", Context.MODE_PRIVATE))
    internal constructor(context: Context, providers: ProviderRepository) : this(context, providers,
        ModelSettingsStore(context, "title-model-api-key", "title-model-provider"))
    constructor(context: Context) : this(context, ProviderRepository(context))

    // Settings mutation, job admission and session publication share ONE monitor. Callbacks
    // only fence in-memory capabilities; transport cancellation always runs outside it.
    internal val admissionGate: Any get() = lock
    internal fun observeRevocation(owner: Any, revoke: () -> List<app.daiyu.android.domain.ModelSession>) = synchronized(lock) {
        revocations.getOrPut(namespace) { mutableMapOf() }[owner] = revoke
    }
    internal fun removeRevocation(owner: Any) = synchronized(lock) { revocations[namespace]?.remove(owner); Unit }
    private fun <T> change(checkCurrent: () -> Unit = {}, write: () -> T): T {
        var sessions: List<app.daiyu.android.domain.ModelSession> = emptyList()
        try {
            return synchronized(lock) {
                checkCurrent()
                sessions = revocations[namespace]?.values?.flatMap { it() }.orEmpty()
                write()
            }
        } finally {
            sessions.forEach { try { it.cancel() } catch (_: Exception) { } }
        }
    }

    fun snapshot(): TitleModelSettings = synchronized(lock) { read() }

    fun resolve(binding: TitleModelBinding): ProviderSnapshot = synchronized(lock) {
        withResolved(read(), binding) { it }
    }

    internal fun freezeQueue(revision: String?): List<TitleAttempt> = synchronized(lock) {
        val config = read()
        if (!config.automatic || !config.enabled || config.revision != revision) unavailable()
        config.entries.mapNotNull { entry ->
            try { withResolved(entry) { TitleAttempt(entry.binding, it) } }
            catch (_: TitleModelUnavailableException) { null }
        }
    }

    // Keep the directory witness through the admission/commit callback. Only resolution
    // failures are translated; a failed SQLite transaction must never trigger a retry.
    private fun <T> withResolved(config: TitleModelSettings, binding: TitleModelBinding,
        block: (ProviderSnapshot) -> T): T {
        if (!config.automatic || !config.enabled) unavailable()
        val entry = config.entries.singleOrNull { it.binding == binding } ?: unavailable()
        return withResolved(entry, block)
    }
    private fun <T> withResolved(entry: TitleModelEntry, block: (ProviderSnapshot) -> T): T {
        val binding = entry.binding
        var resolved = false
        fun deliver(value: ModelSettings): T {
            val snapshot = value.forTitle(entry).requestSnapshot()
            resolved = true
            return block(snapshot)
        }
        try {
            if (entry.legacy) {
                val provider = loadModel()
                validate(provider)
                check(entry.identity == titleDigest(identity(provider)))
                return deliver(provider)
            }
            val target = ConversationModelBinding(binding.providerId, binding.modelId)
            return checkNotNull(providers).withConversationModel(target) { _, store, record, _ ->
                val catalog = checkNotNull(store.localModelCatalogSnapshot())
                val value = record.settings.applyTo(store.load(), record.id)
                check(value.titleIdentity(catalog.providerIdentity) == entry.identity)
                deliver(value)
            }
        } catch (failure: Exception) {
            if (resolved || failure is java.util.concurrent.CancellationException || failure is InterruptedException) throw failure
            unavailable()
        }
    }

    /** Serialize the final DB CAS with disable/rebind, including a credential change. */
    fun <T> whileCurrent(binding: TitleModelBinding?, frozen: ProviderSnapshot, revision: String?, commit: () -> T): T = synchronized(lock) {
        val current = read()
        if (!current.automatic || current.revision != revision) unavailable()
        if (binding == null) {
            if (current.enabled) unavailable()
            commit()
        } else withResolved(current, binding) {
            if (it != frozen) unavailable()
            commit()
        }
    }

    /** Only a complete list replacement can erase the queue. */
    fun disable() { change { update(read(), enabled = false) } }

    internal fun setAutomatic(expected: String?, automatic: Boolean) = edit(expected) {
        update(it, automatic = automatic)
    }
    internal fun setCustom(expected: String?, enabled: Boolean) = edit(expected) {
        update(it, enabled = enabled)
    }
    internal fun replace(expected: String?, entries: List<TitleModelEntry>) = edit(expected) {
        update(it, enabled = entries.isNotEmpty(), entries = entries)
    }
    private fun edit(expected: String?, write: (TitleModelSettings) -> TitleModelSettings): TitleModelSettings {
        lateinit var current: TitleModelSettings
        return change(checkCurrent = {
            current = read()
            check(current.revision == expected)
        }) { write(current) }
    }
    private fun update(current: TitleModelSettings, automatic: Boolean = current.automatic,
        enabled: Boolean = current.enabled, entries: List<TitleModelEntry> = current.entries): TitleModelSettings {
        val next = TitleModelSettings(enabled, entries.firstOrNull()?.binding.takeIf { enabled },
            UUID.randomUUID().toString(), automatic, entries.toList())
        persist(encode(next))
        return next
    }

    fun save(profile: TitleModelProfile, enabled: Boolean = true,
        protocolChangeAuthorized: Boolean = false, requestOptionsReplacementAuthorized: Boolean = false) = change {
        validate(profile.provider)
        // Do not allow a changed endpoint/protocol/model to steal an existing opaque binding.
        val previous = try { read() } catch (_: Exception) { null }
        val existing = previous?.entries?.singleOrNull { it.binding == profile.binding }
        require(existing == null || (existing.legacy && existing.identity == titleDigest(identity(profile.provider)))) {
            "修改标题模型配置必须使用新的固定绑定"
        }
        val legacy = JSONObject().put("version", 1).put("state", "ready").put("enabled", enabled)
            .put("binding", JSONObject().put("provider", profile.binding.providerId).put("model", profile.binding.modelId))
            .put("identity", identity(profile.provider)).put("revision", UUID.randomUUID().toString())
        val raw = if (previous?.automatic == false) encode(readLegacy(legacy).copy(automatic = false)) else legacy.toString()
        fenced.add(namespace)
        try {
            write(SAVING)
            saveModel(profile.provider, protocolChangeAuthorized, requestOptionsReplacementAuthorized)
            write(raw)
        } catch (_: Exception) {
            // commit=false/throw may already have changed the in-memory value, even to 'ready'.
            try { write(SAVING) } catch (_: Exception) { }
            unavailable()
        }
        fenced.remove(namespace)
        Unit
    }

    private fun persist(raw: String) {
        fenced.add(namespace)
        try { write(raw) } catch (_: Exception) {
            try { write(SAVING) } catch (_: Exception) { }
            unavailable()
        }
        fenced.remove(namespace)
    }
    private fun write(raw: String) {
        check(preferences.edit().putString(KEY, raw).commit())
        check(preferences.getString(KEY, null) == raw)
    }
    private fun read(): TitleModelSettings {
        if (namespace in fenced) unavailable()
        try {
            val raw = preferences.getString(KEY, null) ?: return TitleModelSettings()
            val parser = JSONTokener(raw)
            val json = parser.nextValue()
            require(json is JSONObject && parser.nextClean() == '\u0000')
            require(json.get("state") == "ready" && json.get("enabled") is Boolean)
            require((json.get("revision") as String).isNotBlank())
            if (json.get("version") == 1) return readLegacy(json)
            require(json.get("version") == 2)
            json.fields("version", "state", "enabled", "automatic", "revision", "entries")
            val array = json.getJSONArray("entries")
            val entries = List(array.length()) { index ->
                val item = array.getJSONObject(index)
                item.fields("key", "provider", "name", "endpoint", "slot", "model", "identity", "legacy")
                TitleModelEntry(item.get("key") as String, item.get("provider") as String, item.get("name") as String,
                    if (item.isNull("endpoint")) null else protocol(item.get("endpoint") as String),
                    TitleModelBinding(item.get("slot") as String, item.get("model") as String),
                    item.get("identity") as String, item.get("legacy") as Boolean)
            }
            val enabled = json.getBoolean("enabled")
            return TitleModelSettings(enabled, entries.firstOrNull()?.binding.takeIf { enabled },
                json.getString("revision"), json.get("automatic") as Boolean, entries).also { validateList(it) }
        } catch (_: Exception) { unavailable() }
    }

    private fun readLegacy(json: JSONObject): TitleModelSettings {
        json.fields("version", "state", "enabled", "binding", "identity", "revision")
        val binding = if (json.isNull("binding")) null else json.getJSONObject("binding").let {
            it.fields("provider", "model")
            TitleModelBinding(it.get("provider") as String, it.get("model") as String)
        }
        val enabled = json.getBoolean("enabled")
        require(binding != null || !enabled)
        require((binding == null) == json.isNull("identity"))
        val entries = if (binding == null) emptyList() else {
            val raw = json.get("identity") as String
            val info = JSONObject(raw)
            val metadata = ModelSettings(info.get("endpoint") as String, info.get("model") as String, "", false,
                protocol = protocol(info.get("protocol") as String))
            val label = legacyLabels?.getString("title.label", null)?.takeIf { " / " in it }
            val key = legacyLabels?.getString("title.key", null)?.takeIf { it.isNotBlank() } ?: "legacy/${binding.modelId}"
            listOf(TitleModelEntry(key, label?.substringBefore(" / ") ?: "标题模型",
                label?.substringAfter(" / ")?.ifBlank { metadata.model } ?: metadata.model, metadata.titleEndpoint(), binding, titleDigest(raw), legacy = true))
        }
        return TitleModelSettings(enabled, binding, json.getString("revision"), entries = entries)
    }

    private fun JSONObject.fields(vararg names: String) = require(keys().asSequence().toSet() == names.toSet())
    private fun protocol(value: String) = ProviderProtocol.entries.single { it.wireName == value && it != ProviderProtocol.UNKNOWN }
    private fun validateList(settings: TitleModelSettings) {
        val entries = settings.entries
        require(!settings.enabled || entries.isNotEmpty())
        require(entries.distinctBy { it.key }.size == entries.size && entries.distinctBy { it.binding }.size == entries.size)
        require(entries.count { it.legacy } <= 1)
    }
    private fun encode(settings: TitleModelSettings): String {
        validateList(settings)
        val entries = JSONArray()
        settings.entries.forEach { entry ->
            entries.put(JSONObject().put("key", entry.key).put("provider", entry.provider).put("name", entry.name)
                .put("endpoint", entry.endpoint?.wireName ?: JSONObject.NULL).put("slot", entry.binding.providerId)
                .put("model", entry.binding.modelId).put("identity", entry.identity).put("legacy", entry.legacy))
        }
        return JSONObject().put("version", 2).put("state", "ready").put("enabled", settings.enabled)
            .put("automatic", settings.automatic).put("revision", settings.revision).put("entries", entries).toString()
    }

    companion object {
        internal const val NAMESPACE = "conversation-title-settings"
        internal const val KEY = "title-model-v1"
        private const val SAVING = "{\"version\":1,\"state\":\"saving\"}"
        private val lock = Any()
        private val fenced = mutableSetOf<String>()
        private val revocations = mutableMapOf<String, MutableMap<Any, () -> List<app.daiyu.android.domain.ModelSession>>>()
        private fun unavailable(): Nothing = throw TitleModelUnavailableException()
        private fun validate(provider: ModelSettings) {
            require(!provider.batteryEnabled && !provider.deviceStatusEnabled)
            // No custom body can override the model, inject instructions, or enable built-in tools.
            require(provider.requestOptions == ProviderRequestOptions()) { "标题模型不接受自定义请求策略" }
            provider.validate()
        }
        private fun identity(p: ModelSettings): String = JSONObject().put("endpoint", p.endpoint)
            .put("model", p.model).put("protocol", p.protocol.wireName).put("path", p.responsesPath)
            .put("options", p.requestOptions.encode()).put("battery", p.batteryEnabled)
            .put("deviceStatus", p.deviceStatusEnabled).toString()
    }
}
