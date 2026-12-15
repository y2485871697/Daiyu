package app.daiyu.android

import app.daiyu.android.voice.providers.DoubaoVoiceIdentity

import android.content.Context
import app.daiyu.android.storage.ModelSettings
import app.daiyu.android.storage.ModelSettingsStore
import app.daiyu.android.voice.personal.MimoPersonalVoices
import app.daiyu.android.voice.personal.PersonalVoiceCascadeBinding
import app.daiyu.android.voice.personal.PersonalVoiceCascadeGrant
import java.util.concurrent.CopyOnWriteArrayList
import app.daiyu.android.voice.providers.*
import app.daiyu.android.voice.duplex.DoubaoDuplexProtocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.UUID

/** Separate from chat credentials. The entire envelope (including keys) uses the existing vault. */
internal data class VoiceConfiguration(
    val revision: String = UUID.randomUUID().toString(),
    val engine: String = "SYSTEM",
    val endpoint: String = "", val key: String = "", val model: String = "",
    val provider: String = "", val voice: String = "",
    val dictation: String = "SYSTEM", val asrKey: String = "", val asrResource: String = DoubaoAsrProtocol.resources.first(),
    val duplexKey: String = "", val duplexVoice: String = DoubaoDuplexProtocol.DEFAULT_VOICE,
    val instructions: String = "你是代鱼，一个简洁、自然、友善的中文语音助手。",
    val customHeaders: app.daiyu.android.model.ProviderHeaders = app.daiyu.android.model.ProviderHeaders.EMPTY,
    val duplexProvider: String = "",
    val modelIdentity: String = "", val modelLabel: String = "",
    val mimoBaseModel: String = "",
) {
    override fun toString() = "VoiceConfiguration(redacted)"
    fun referenceOwner(): String = java.security.MessageDigest.getInstance("SHA-256")
        .digest((listOf(provider, endpoint, key) + if (customHeaders.isEmpty) emptyList() else listOf(customHeaders.encode())).joinToString("") { "${it.length}:$it" }.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
    fun speech() = SpeechProviderConfig(SpeechEngine.valueOf(engine), endpoint, key, model,
        if (voice.startsWith(MimoPersonalVoices.PREFIX)) referenceOwner() else provider,
        JSONObject(customHeaders.encode()).let { json -> json.keys().asSequence().associateWith { json.getString(it) } })
    fun encode(): String = JSONObject().apply {
        put("revision", revision); put("engine", engine); put("endpoint", endpoint); put("key", key)
        put("model", model); put("provider", provider); put("voice", voice); put("dictation", dictation)
        put("asrKey", asrKey); put("asrResource", asrResource); put("duplexKey", duplexKey)
        put("duplexVoice", duplexVoice); put("instructions", instructions)
        put("customHeaders", JSONObject(customHeaders.encode())); put("duplexProvider", duplexProvider)
        put("modelIdentity", modelIdentity); put("modelLabel", modelLabel)
        if (mimoBaseModel.isNotEmpty()) put("mimoBaseModel", mimoBaseModel)
    }.toString()
    companion object {
        fun decode(text: String): VoiceConfiguration {
            val j = JSONObject(text)
            return VoiceConfiguration(j.getString("revision"), j.getString("engine"), j.getString("endpoint"),
                j.getString("key"), j.getString("model"), j.getString("provider"), j.getString("voice"),
                j.getString("dictation"), j.getString("asrKey"), j.getString("asrResource").ifBlank { DoubaoAsrProtocol.resources.first() },
                j.getString("duplexKey"), j.getString("duplexVoice"), j.getString("instructions"),
                app.daiyu.android.model.ProviderHeaders.parse(j.optJSONObject("customHeaders")?.toString().orEmpty()),
                j.optString("duplexProvider"), j.optString("modelIdentity"), j.optString("modelLabel"), j.optString("mimoBaseModel"))
        }
    }
}

/** Identical case-insensitive effective-key merge to account identity and DoubaoSpeech.request. */
internal fun effectiveDoubaoAuthenticationKey(config: SpeechProviderConfig): String =
    headers(config, "X-Api-Key" to config.apiKey).entries
        .firstOrNull { it.key.equals("X-Api-Key", ignoreCase = true) }?.value.orEmpty()

internal typealias VoiceProfile = app.daiyu.android.voice.VoicePlaybackProfile

/** Called at the transport boundary, once per actual HTTP execute, never at queue admission. */
internal fun interface PersonalCascadeUpload {
    fun consume(requestId: String, exactText: String): Long
    fun current(): Boolean = true
}

internal class FrozenVoiceSpeech(
    val configuration: VoiceConfiguration,
    val reference: String? = null,
    val profile: VoiceProfile = VoiceProfile.READ_ALOUD,
    val doubaoPersonal: DoubaoPersonalVoice? = null,
    val doubaoResolver: (() -> DoubaoPersonalVoice?)? = null,
    val upload: PersonalCascadeUpload? = null,
    val playbackLimitMs: Long = 120_000L,
    val previewAccount: VoiceConfiguration? = null,
) {
    val isPersonal: Boolean get() = configuration.voice.startsWith(MimoPersonalVoices.PREFIX) ||
        (configuration.engine == "DOUBAO" && DoubaoVoiceIdentity.isPersonal(configuration.voice))
    fun withUpload(value: PersonalCascadeUpload, limitMs: Long): FrozenVoiceSpeech {
        check(previewAccount == null)
        return FrozenVoiceSpeech(configuration, reference, profile, doubaoPersonal, doubaoResolver, value, limitMs)
    }
    override fun toString() = "FrozenVoiceSpeech(redacted)"
}

/** Versioned encrypted envelope; absence is unconfigured, never another profile's selection. */
internal class VoiceProfileEnvelope(val profiles: Map<VoiceProfile, VoiceConfiguration>, val legacy: VoiceConfiguration? = null,
    val accounts: Map<String, VoiceConfiguration> = emptyMap()) {
    fun encode(): String = JSONObject().apply {
        put("schema", 2)
        put("profiles", JSONObject().apply { profiles.forEach { (profile, config) -> put(profile.name, JSONObject(config.encode())) } })
        legacy?.let { put("legacyPending", JSONObject(it.encode())) }
        put("accounts", JSONObject().apply { accounts.forEach { (engine, config) -> put(engine, JSONObject(config.encode())) } })
    }.toString()
    companion object {
        fun decode(text: String): VoiceProfileEnvelope {
            if (text.isEmpty()) return VoiceProfileEnvelope(VoiceProfile.entries.associateWith { VoiceConfiguration() })
            val json = JSONObject(text)
            if (!json.has("schema")) return VoiceProfileEnvelope(emptyMap(), VoiceConfiguration.decode(text))
            require(json.getInt("schema") == 2) { "voice_schema_unavailable" }
            val values = json.getJSONObject("profiles")
            return VoiceProfileEnvelope(VoiceProfile.entries.mapNotNull { profile ->
                if (values.has(profile.name)) profile to VoiceConfiguration.decode(values.getJSONObject(profile.name).toString()) else null
            }.toMap(), json.optJSONObject("legacyPending")?.let { VoiceConfiguration.decode(it.toString()) },
                listOf("DOUBAO", "MIMO").mapNotNull { engine -> json.optJSONObject("accounts")?.optJSONObject(engine)
                    ?.let { engine to VoiceConfiguration.decode(it.toString()) } }.toMap())
        }
    }
}

internal class ControllerVoiceRuntime(
    context: Context,
    /** State-only lookup supplied by the account leaf. It MUST NOT do network or disk I/O. */
    private val doubaoPersonalResolver: ((VoiceConfiguration) -> DoubaoPersonalVoice?)? = null,
) {
    private val vault = ModelSettingsStore(context.applicationContext, "voice-api-key", "voice-credentials-v1")
    val personal = MimoPersonalVoices.forContext(context.applicationContext)
    private val mutable = MutableStateFlow<VoiceConfiguration?>(null)
    val configuration = mutable.asStateFlow() // Compatibility: dictation/duplex/manual = READ_ALOUD.
    private val conversation = MutableStateFlow<VoiceConfiguration?>(null)
    val conversationConfiguration = conversation.asStateFlow()
    private val legacy = MutableStateFlow<VoiceConfiguration?>(null)
    val legacyConfiguration = legacy.asStateFlow()
    private val accountState = MutableStateFlow<Map<String, VoiceConfiguration>>(emptyMap())
    val accountConfigurations = accountState.asStateFlow()
    /** Envelope readiness only; personal media index loading is independent. */
    internal enum class LoadState { NOT_STARTED, LOADING, LOADED, FAILED, CANCELLED }
    private val loading = MutableStateFlow(LoadState.NOT_STARTED)
    val loadingState = loading.asStateFlow()
    @Volatile internal var loadState = LoadState.NOT_STARTED
        private set(value) { field = value; loading.value = value }
    @Volatile internal var loadFailureType: String? = null
        private set
    @Volatile private var failed = false
    @Volatile private var state = VoiceProfileEnvelope(emptyMap())
    private companion object { val lock = Any() } // Shared by runtimes that update the same envelope.
    private val listeners = CopyOnWriteArrayList<(VoiceProfile?) -> Unit>()
    private data class ReferenceRecord(val voice: MimoPersonalVoices.Voice, val digest: String)
    private val references = java.util.concurrent.ConcurrentHashMap<String, ReferenceRecord>()
    private fun envelope(value: String) = ModelSettings("https://voice-credentials.invalid/v1/responses", "voice-credential", value, false)
    private fun publish(value: VoiceProfileEnvelope) {
        state = value
        mutable.value = value.profiles[VoiceProfile.READ_ALOUD]
        conversation.value = value.profiles[VoiceProfile.CONVERSATION]
        legacy.value = value.legacy
        accountState.value = value.accounts
    }
    fun profileConfiguration(profile: VoiceProfile) = when (profile) {
        VoiceProfile.READ_ALOUD -> configuration
        VoiceProfile.CONVERSATION -> conversationConfiguration
    }
    fun observeInvalidation(listener: (VoiceProfile?) -> Unit): () -> Unit {
        listeners.add(listener)
        return { listeners.remove(listener) }
    }
    /** Account leaf must call this BEFORE replacing/removing an account record. No control lock. */
    fun invalidateSpeech(profile: VoiceProfile? = null) {
        var failure: Throwable? = null
        listeners.forEach { listener ->
            try { listener(profile) } catch (problem: Throwable) { if (failure == null) failure = problem }
        }
        failure?.let { throw it }
    }

    suspend fun load() = withContext(Dispatchers.IO) {
        loadState = LoadState.LOADING
        loadFailureType = null
        try {
            invalidateSpeech()
            synchronized(lock) {
                try {
                    val loaded = VoiceProfileEnvelope.decode(vault.load().apiKey)
                    loaded.profiles.values.forEach(::validate)
                    loaded.legacy?.let(::validate)
                    loaded.accounts.forEach { (engine, value) -> require(value.engine == engine); validate(value) }
                    publish(loaded.recoverPersonalAccounts()); failed = false
                    loadState = LoadState.LOADED
                } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (problem: Exception) {
                    failed = true; publish(VoiceProfileEnvelope(emptyMap()))
                    loadFailureType = problem.javaClass.simpleName
                    loadState = LoadState.FAILED
                }
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            loadState = LoadState.CANCELLED
            throw cancelled
        } catch (problem: Exception) {
            loadFailureType = problem.javaClass.simpleName
            loadState = LoadState.FAILED
            throw problem
        }
        personal.load()
    }

    /** Merge with the readable saved envelope, not an unloaded or failed in-memory snapshot. */
    suspend fun save(value: VoiceConfiguration, profile: VoiceProfile = VoiceProfile.READ_ALOUD,
        consumeLegacy: Boolean = false) = withContext(Dispatchers.IO) {
        validate(value)
        envelope(VoiceProfileEnvelope(state.profiles + (profile to value), state.legacy.takeUnless { consumeLegacy }, state.accounts).encode()).validate()
        // Fence new work first, then revoke and drain WITHOUT holding the storage/control lock.
        failed = true
        invalidateSpeech(profile)
        persist("voice_save_unconfirmed") { saved ->
            if (consumeLegacy) check(saved.legacy == value) { "voice_legacy_configuration_changed" }
            VoiceProfileEnvelope(saved.profiles + (profile to value.copy(revision = UUID.randomUUID().toString())),
                saved.legacy.takeUnless { consumeLegacy }, saved.accounts)
        }
    }
    suspend fun saveAccount(value: VoiceConfiguration) = withContext(Dispatchers.IO) {
        require(value.engine in setOf("DOUBAO", "MIMO"))
        validate(value)
        envelope(VoiceProfileEnvelope(state.profiles, state.legacy, state.accounts + (value.engine to value)).encode()).validate()
        failed = true
        invalidateSpeech()
        persist("voice_account_save_unconfirmed") { saved ->
            VoiceProfileEnvelope(saved.profiles, saved.legacy,
                saved.accounts + (value.engine to value.copy(revision = UUID.randomUUID().toString())))
        }
    }
    private suspend fun persist(unconfirmed: String, update: (VoiceProfileEnvelope) -> VoiceProfileEnvelope) {
        val savingContext = currentCoroutineContext()
        try {
            synchronized(lock) {
                savingContext.ensureActive()
                val saved = VoiceProfileEnvelope.decode(vault.load().apiKey).recoverPersonalAccounts()
                val next = update(saved)
                next.profiles.values.forEach(::validate)
                next.legacy?.let(::validate)
                next.accounts.forEach { (engine, value) -> require(value.engine == engine); validate(value) }
                val encoded = next.encode()
                savingContext.ensureActive()
                vault.save(envelope(encoded))
                check(vault.load().apiKey == encoded) { unconfirmed }
                publish(next); failed = false
                loadFailureType = null; loadState = LoadState.LOADED
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            loadState = LoadState.CANCELLED
            throw cancelled
        } catch (problem: Exception) {
            loadFailureType = problem.javaClass.simpleName
            loadState = LoadState.FAILED
            throw problem
        }
    }
    fun accountCurrent(value: VoiceConfiguration): Boolean = !failed && state.accounts[value.engine] == value

    /** Atomic explicit move into ONE chosen profile, without copying credentials into both. */
    suspend fun migrateLegacy(profile: VoiceProfile) {
        val previous = checkNotNull(legacy.value) { "voice_no_legacy_configuration" }
        save(previous, profile, consumeLegacy = true)
    }
    fun snapshot(profile: VoiceProfile = VoiceProfile.READ_ALOUD): VoiceConfiguration {
        check(!failed) { "voice_credentials_unavailable" }
        return checkNotNull(state.profiles[profile]) { "voice_profile_not_configured_explicit_migration_required" }
    }
    fun current(value: VoiceConfiguration, profile: VoiceProfile = VoiceProfile.READ_ALOUD): Boolean =
        !failed && state.profiles[profile] == value
    fun current(value: FrozenVoiceSpeech): Boolean {
        val account = value.previewAccount ?: return current(value.configuration, value.profile)
        return accountCurrent(account) && value.configuration == account.copy(
            voice = value.configuration.voice, model = MimoPersonalVoices.MODEL) &&
            personal.state.value.any { it.id == value.configuration.voice && it.providerId == account.referenceOwner() }
    }
    fun preparePersonalPreview(account: VoiceConfiguration, voice: String): FrozenVoiceSpeech {
        require(account.engine == "MIMO" && accountCurrent(account))
        require(personal.state.value.any { it.id == voice && it.providerId == account.referenceOwner() })
        return FrozenVoiceSpeech(account.copy(voice = voice, model = MimoPersonalVoices.MODEL), previewAccount = account)
    }

    fun prepareSpeech(profile: VoiceProfile = VoiceProfile.READ_ALOUD): FrozenVoiceSpeech {
        val value = snapshot(profile)
        if (value.engine != "SYSTEM") {
            require(value.key.isNotBlank() && value.endpoint.isNotBlank() && value.model.isNotBlank() &&
                value.provider.isNotBlank() && value.voice.isNotBlank()) { "voice_not_configured" }
            value.speech()
        }
        val resolver = if (value.engine == "DOUBAO" && DoubaoVoiceIdentity.isPersonal(value.voice))
            doubaoPersonalResolver?.let { lookup -> { lookup(value) } } else null
        return FrozenVoiceSpeech(value, profile = profile, doubaoPersonal = resolver?.invoke(), doubaoResolver = resolver)
    }
    fun prepareDuplex(value: VoiceConfiguration): app.daiyu.android.voice.duplex.DoubaoDuplexConfig {
        check(current(value))
        val personal = DoubaoVoiceIdentity.isPersonal(value.duplexVoice)
        val voice = if (personal) {
            val lookup = value.copy(engine = "DOUBAO", endpoint = "https://openspeech.bytedance.com",
                key = value.duplexKey, provider = value.duplexProvider, model = "seed-tts-2.0", voice = value.duplexVoice,
                customHeaders = app.daiyu.android.model.ProviderHeaders.EMPTY)
            check(doubaoPersonalResolver?.invoke(lookup)?.availableFor(value.duplexKey) == true)
            value.duplexVoice
        } else value.duplexVoice.takeIf { id -> realtimeSpeechVoices.any { it.id == id } } ?: DoubaoDuplexProtocol.DEFAULT_VOICE
        return app.daiyu.android.voice.duplex.DoubaoDuplexConfig(value.duplexKey, voice,
            value.instructions.ifBlank { "你是代鱼，一个简洁、自然、友善的中文语音助手。" } + "\n\n" +
                app.daiyu.android.voice.VoiceCallOutput.INSTRUCTIONS)
    }
    /** Local-only freeze; authorization is still required before any HTTP request. */
    suspend fun authorizeReference(prepared: FrozenVoiceSpeech): FrozenVoiceSpeech = withContext(Dispatchers.IO) {
        val value = prepared.configuration
        check(current(prepared)) { "voice_configuration_changed" }
        require(value.engine == "MIMO" && value.voice.startsWith(MimoPersonalVoices.PREFIX))
        val reference = personal.reference(value.voice, value.referenceOwner())
        val record = checkNotNull(personal.state.value.firstOrNull { it.id == value.voice && it.providerId == value.referenceOwner() })
        references[value.voice] = ReferenceRecord(record, PersonalVoiceCascadeGrant.digest(reference))
        check(current(prepared)) { "voice_configuration_changed" }
        FrozenVoiceSpeech(value, reference, prepared.profile, prepared.doubaoPersonal, prepared.doubaoResolver,
            prepared.upload, prepared.playbackLimitMs, prepared.previewAccount)
    }
    /** Cheap live state only. Suitable for grant callbacks: no I/O, runtime lock, or grant re-entry. */
    fun personalBinding(prepared: FrozenVoiceSpeech): PersonalVoiceCascadeBinding? {
        if (prepared.previewAccount != null || !current(prepared)) return null
        val value = state.profiles[prepared.profile] ?: return null
        val digest = if (value.voice.startsWith(MimoPersonalVoices.PREFIX)) {
            val cached = references[value.voice] ?: return null
            if (personal.state.value.none { it == cached.voice && it.providerId == value.referenceOwner() }) return null
            cached.digest
        } else {
            if (value.engine != "DOUBAO") return null
            val live = prepared.doubaoResolver?.invoke() ?: return null
            if (live.id != value.voice || !live.availableFor(effectiveDoubaoAuthenticationKey(value.speech()))) return null
            PersonalVoiceCascadeGrant.digest(listOf(live.id, live.account, live.status.toString(),
                live.models.sorted().joinToString(","), live.accepted.toString()).joinToString("|"))
        }
        val account = if (value.engine == "DOUBAO") {
            val actualKey = effectiveDoubaoAuthenticationKey(value.speech())
            PersonalVoiceCascadeGrant.digest("${DoubaoSpeech.UNIDIRECTIONAL_URL}|${actualKey.length}:$actualKey")
        } else value.referenceOwner()
        return PersonalVoiceCascadeBinding(account, value.revision, value.voice, digest)
    }
    /** Full local reference check happens off-main, OUTSIDE the grant lock, before consume/upload. */
    fun referenceStillCurrent(prepared: FrozenVoiceSpeech): Boolean = current(prepared) &&
        (prepared.reference == null || personal.reference(prepared.configuration.voice,
            prepared.configuration.referenceOwner()) == prepared.reference)
    suspend fun removePersonal(id: String) = withContext(Dispatchers.IO) {
        references.remove(id)
        invalidateSpeech() // Revoke synchronously, before deleting bytes/index.
        personal.remove(id)
    }
    private fun validate(v: VoiceConfiguration) {
        require(v.engine == "SYSTEM" || SpeechEngine.entries.any { it.name == v.engine })
        require(v.dictation in setOf("SYSTEM", "DOUBAO"))
        require(listOf(v.key, v.asrKey, v.duplexKey).none { '\r' in it || '\n' in it })
        if (v.engine != "SYSTEM") {
            require(v.key.isNotBlank() && v.model.isNotBlank() && v.provider.isNotBlank() && v.voice.isNotBlank())
            val uri = java.net.URI(v.endpoint)
            require(uri.scheme == "https" && !uri.host.isNullOrBlank() && uri.rawUserInfo == null &&
                uri.rawFragment == null && uri.rawQuery == null)
        }
        if (v.dictation == "DOUBAO") require(v.asrResource in DoubaoAsrProtocol.resources)
        if (v.voice.startsWith(MimoPersonalVoices.PREFIX))
            require(v.engine == "MIMO" && v.model == MimoPersonalVoices.MODEL)
        require(v.duplexVoice.isNotBlank())
        envelope(v.encode()).validate()
    }
}
