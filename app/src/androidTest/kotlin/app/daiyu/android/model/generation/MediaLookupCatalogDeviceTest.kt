package app.daiyu.android.model.generation

import app.daiyu.android.domain.*
import app.daiyu.android.model.ProviderRequestOptions
import app.daiyu.android.storage.ModelSettings
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test

/** Offline on Android: no app data, API connection, UI, or instrumentation setup required. */
class MediaLookupCatalogDeviceTest {
    private val model = "grok-imagine-video-1.5"
    private val catalog = "https://docs.x.ai/docs/models?fixture=directory"
    private val guide = "https://docs.grok.com/developers/model-capabilities/video/generation"

    @Test fun scopeIsNotAPageOrAnswer() {
        for (image in listOf(false, true)) {
            val prompt = MediaCapabilityLookup.instructions(true, image, model)
            check("site:docs.grok.com/developers/model-capabilities" in prompt && "Configuration" in prompt)
            check(listOf("duration", "resolution", "aspect_ratio").all { it in prompt })
            check(listOf("/video/", "https://", "720p", "16:9").none { it in prompt })
            check("site:" !in MediaCapabilityLookup.instructions(false, image, model))
            check("site:" !in MediaCapabilityLookup.instructions(true, image, "$model-lite"))
        }
    }

    private fun read(links: List<String>, text: String = "{}", opened: String? = null): Pair<Result<MediaLookupEvidence>, JSONObject> {
        val settings = ModelSettings("https://api.example.org/v1", "fixture", "offline-placeholder", false,
            requestOptions = ProviderRequestOptions(openAiWebSearchEnabled = true, voiceTextOnly = true, lookupSources = true))
        val snapshot = settings.requestSnapshot()
        var calls = 0
        val session = object : ModelSession {
            override fun cancel() = Unit
            override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                check(++calls == 1)
                val annotations = JSONArray()
                links.forEach { annotations.put(JSONObject().put("type", "url_citation").put("url", it)) }
                val output = JSONObject().put("type", "output_text").put("text", text).put("annotations", annotations)
                val action = if (opened == null) JSONObject().put("type", "search")
                    else JSONObject().put("type", "open_page").put("url", opened)
                sink(ModelEvent.NativeSearch("s", NativeSearchPhase.COMPLETED))
                sink(ModelEvent.ProtocolOutput(listOf(
                    JSONObject().put("type", "web_search_call").put("id", "s").put("status", "completed").put("action", action).toString(),
                    JSONObject().put("type", "message").put("content", JSONArray().put(output)).toString())))
            }
        }
        val result = runCatching { runBlocking {
            MediaCapabilityLookup.readResult(session, snapshot, "relay.example.org", model, true, settings) {}
        } }
        check(calls == 1)
        return result to requireNotNull(snapshot.requestOptions.lookupTrace).json()
    }

    @Test fun twoCatalogCitationsAreNotParameters() {
        val (answer, log) = read(listOf(catalog, catalog))
        val failure = answer.exceptionOrNull()
        check(failure is MediaLookupFailure && "只引用了原厂模型目录" in failure.message.orEmpty())
        check(log.getString("validation_site") == "EMPTY_ANSWER")
        check(log.getInt("source_count") == 1 && log.getInt("citation_links") == 2)
        check(log.getInt("reference_citations") == 0 && !log.getBoolean("reference_present"))
        check("fixture" !in log.toString() && "docs.x.ai" !in log.toString())
        check(!GrokVideoReference.accepts(catalog, false) && !GrokVideoReference.accepts(catalog.substringBefore('?'), false))
    }

    @Test fun openedPagesAndLookalikesAreNotCitations() {
        val (empty, log) = read(emptyList(), opened = guide)
        check("没有可核验" in empty.exceptionOrNull()?.message.orEmpty())
        check(log.getBoolean("reference_present") && log.getInt("reference_citations") == 0)
        for (other in listOf("https://docs.x.ai.example.org/docs/models", "http://docs.x.ai/docs/models", "$guide?fixture=1", "bad url")) {
            check("没有可核验" in read(listOf(catalog, other)).first.exceptionOrNull()?.message.orEmpty())
        }
    }

    @Test fun aGuideStillNeedsExplicitParametersAndReview() {
        val (empty, log) = read(listOf(catalog, guide))
        check("已引用原厂视频文档" in empty.exceptionOrNull()?.message.orEmpty())
        check(log.getInt("reference_citations") == 1)
        val body = """{"source":{"domain":"docs.grok.com","page":"generation"},"parameters":{"ratios":["9:16"]}}"""
        check(read(listOf(catalog), body, guide).first.isFailure)
        val answer = read(listOf(catalog, guide), body).first.getOrThrow()
        check(answer.source == guide && answer.verifiedOnly() == null)
    }

    companion object {
        @JvmStatic fun main(args: Array<String>) {
            check(args.contentEquals(arrayOf("offline")))
            val suite = MediaLookupCatalogDeviceTest()
            suite.scopeIsNotAPageOrAnswer()
            suite.twoCatalogCitationsAreNotParameters()
            suite.openedPagesAndLookalikesAreNotCitations()
            suite.aGuideStillNeedsExplicitParametersAndReview()
            println("MEDIA_CATALOG_DEVICE_OK 4/4")
        }
    }
}
