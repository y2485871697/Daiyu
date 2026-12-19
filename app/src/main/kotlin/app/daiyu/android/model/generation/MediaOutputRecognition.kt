package app.daiyu.android.model.generation

import app.daiyu.android.GenerationPublicNetworkHttp
import app.daiyu.android.model.ReasoningRequestPolicy
import app.daiyu.android.storage.ModelSettings
import java.net.URI
import java.security.MessageDigest
import kotlinx.coroutines.*

/** Ephemeral output decisions, never field mappings, document contents or send permits. */
internal object MediaOutputRecognition {
    private data class Decision(val video: Boolean?, val time: Long)
    private val cache = linkedMapOf<String,Decision>()
    private val active = mutableMapOf<String,Int>()
    private val privateToken = Regex("(?i)(?:^|[-_.])(?:key|token|secret|password|bearer|private|internal|localhost)(?:$|[-_.])|[0-9a-f]{24,}|[a-z0-9]{32,}|[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}")
    private val nonGenerator = Regex("(?i)(?:^|[-_.])(?:chat|assistant|instruct|vision|vl|reader|qa|analysis|caption|understanding|embedding|rerank|speech|tts|asr|ocr)(?:$|[-_.])")
    private fun key(slot: String, s: ModelSettings, model: String): String {
        val data = listOf(slot,s.protocol.wireName,s.endpoint,s.responsesPath,s.model,model,s.requestOptions.customBody).joinToString("\u0000")
        return MessageDigest.getInstance("SHA-256").digest(data.toByteArray()).joinToString("") { "%02x".format(it) }
    }
    @Synchronized fun known(slot: String, s: ModelSettings, model: String): Boolean? = cache[key(slot,s,model)]?.video
    fun pending(slot: String, s: ModelSettings): Boolean {
        val id = runCatching { ReasoningRequestPolicy.requestModel(s.model,s.requestOptions) }.getOrNull() ?: return false
        return synchronized(this) { key(slot,s,id) in active }
    }

    suspend fun resolve(slot: String, s: ModelSettings, http: GenerationHttp = GenerationPublicNetworkHttp()): MediaTarget? {
        MediaTarget.from(slot,s,false)?.let { return it }
        val model = runCatching { ReasoningRequestPolicy.requestModel(s.model,s.requestOptions) }.getOrNull() ?: return null
        if (s.catalogOutput != null && model == s.model || s.requestOptions.voiceTextOnly) return null
        val host = runCatching { URI(s.endpoint).host }.getOrNull() ?: return null
        val id = model.substringAfterLast('/')
        if (!model.matches(Regex("[a-zA-Z0-9._-]+(?:/[a-zA-Z0-9._-]+)*")) ||
            nonGenerator.containsMatchIn(id) || privateToken.containsMatchIn(id) ||
            !id.any { it.isLetter() } || MediaCapabilityLookup.sensitive(model,s) || model.contains(host,true) || id.matches(Regex("(?i).+\\.[a-z]{2,}"))) return null
        val key = key(slot,s,model)
        synchronized(this) {
            val last = cache[key]
            if (last != null && (last.video != null || System.nanoTime()-last.time < 60_000_000_000L)) return MediaTarget.from(slot,s,false)
            active[key] = (active[key] ?: 0) + 1
        }
        try {
            delay(300) // do not search intermediate model selections
            val video = try {
                withTimeoutOrNull(18_000L) {
                    withContext(Dispatchers.IO) { MediaPublicGuide.identify(model,host,http) { MediaCapabilityLookup.sensitive(it,s) } }
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { null }
            currentCoroutineContext().ensureActive()
            synchronized(this) {
                if (cache[key]?.video == null) cache[key] = Decision(video,System.nanoTime())
                if (cache.size > 128) cache.remove(cache.keys.first())
            }
            return MediaTarget.from(slot,s,false)
        } finally {
            synchronized(this) {
                val count = active.getValue(key)-1
                if (count == 0) active.remove(key) else active[key] = count
            }
        }
    }
}
