package app.daiyu.android.model.generation

import app.daiyu.android.delegation.ReasoningEffort
import app.daiyu.android.model.ProviderProtocol
import app.daiyu.android.model.ProviderRequestOptions
import app.daiyu.android.model.ProviderSnapshot
import app.daiyu.android.model.catalog.*
import app.daiyu.android.storage.ModelSettings
import java.io.File
import java.net.HttpURLConnection
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

/** Standalone on-device check. Pass a saved public HappyWan HTML page. No network or app storage. */
object MediaOutputDeviceCheck {
    private val base = ModelSettings("https://example.invalid/v1", "plain", "fixture", false)
    private fun target(s: ModelSettings, image: Boolean = false) = MediaTarget.from("slot", s, image)

    @JvmStatic fun main(args: Array<String>) = runBlocking {
        val file = File(args.single())
        require(file.length() in 1L..524288L)
        catalog()
        println("PASS catalog, persisted output, selection, snapshot, overrides, lookup exclusion")
        val html = file.readText()
        var gets = 0
        val docs = GenerationHttp { request ->
            check(request.url == HappyWan.PAGE && request.method == "GET" && request.body == null)
            check(request.headers == mapOf("Accept" to "text/html"))
            gets++
            GenerationHttpResponse(200, html.toByteArray(), "text/html; charset=UTF-8")
        }
        var requests = 0
        for (id in listOf("happywan", "vendor/HappyWan-Prime", "happywan-prime-us")) {
            for (image in listOf(false, true)) {
                val settings = base.copy(model = id)
                val t = requireNotNull(target(settings, image))
                check(t.video && t.host == "example.invalid")
                val evidence = HappyWan.load(t, docs)
                check(evidence.document && !evidence.byCitation)
                val caps = MediaCapabilities.parse(requireNotNull(evidence.resolve(t, true)).encode(), t)
                check(caps.parameters.durations == (2..45).toList())
                val four = !image && id == "vendor/HappyWan-Prime"
                check(caps.available(null, "4K", null) == four)
                check((MediaOption("17:9", "4K", 45) in caps) == four)
                check(!caps.available("17:9", "720p", null))
                check(!caps.available("16:9", "720p", 1) && !caps.available("16:9", "720p", 46))
                check(caps.choice("16:9", "720p", null) == null)
                check(MediaOption("9:16", "1080p", 2) in caps && MediaOption("1:1", "480p", 45) in caps)
                val clip = requireNotNull(caps.choice("4:3", "720p", 6))
                val policy = MediaDocumentPolicy.decode(JSONObject(evidence.policy.encode().toString()))
                if (four) check(HappyWan.placement(t, MediaOption("17:9", "4K", 6), policy).values["ratio"] == "DCI")
                for (protocol in listOf(ProviderProtocol.RESPONSES, ProviderProtocol.CHAT_COMPLETIONS)) {
                    val s = settings.copy(protocol = protocol)
                    val plan = MediaWirePlan.resolve(requireNotNull(target(s, image)), clip, s, null, policy)
                    val send = plan.newSend(s)
                    val parts = JSONArray().put(JSONObject().put("text", clip.instruction))
                    if (image) parts.put(JSONObject().put("type", if (protocol == ProviderProtocol.RESPONSES) "input_image" else "image_url"))
                    val row = JSONObject().put("role", "user").put("content", parts)
                    val key = if (protocol == ProviderProtocol.RESPONSES) "input" else "messages"
                    val body = JSONObject().put("model", id).put(key, JSONArray().put(row))
                    send.apply(s, body)
                    val p = body.getJSONObject("parameters")
                    check(p.length() == 4 && p.get("ratio") == "4:3" && p.get("resolution") == "720P")
                    check(p.get("duration") == 6 && p.get("reference_task_type") == "auto")
                    check(runCatching { send.apply(s, body) }.isFailure)
                    requests++
                }
            }
        }
        check(gets == 6 && requests == 12)
        val next = requireNotNull(target(base.copy(model = "happywan-future")))
        val updated = html.replace("happywan-prime", next.model).replace("DCI", "WIDE")
        val proof = HappyWan.parse(next, updated)
        val wide = requireNotNull(proof.resolve(next, true)?.choice("17:9", "4K", 6))
        check(HappyWan.placement(next, wide, proof.policy).values["ratio"] == "WIDE")
        check(runCatching { HappyWan.parse(next, html) }.isFailure)
        val t = requireNotNull(target(base.copy(model = "happywan")))
        check(runCatching { HappyWan.parse(t, html.substringBefore("<tbody>")) }.isFailure)
        val conflict = base.copy(model = "happywan", requestOptions = ProviderRequestOptions(customBody = """{"parameters":{"duration":5}}"""))
        check(runCatching { MediaWirePlan.resolve(requireNotNull(target(conflict)), MediaOption("4:3", "720p", 6),
            conflict, null) }.exceptionOrNull() is MediaConfigurationConflict)
        println("PASS documents=$gets mockRequests=$requests replayBlocked=$requests conflicts=1 truncatedPage=1")
    }

    private fun catalog() {
        val data = """{"data":[{"id":"novel-a","architecture":{"output_modalities":["video"]}},
            {"id":"novel-b","outputModalities":["image"]},
            {"id":"viewer","name":"HappyWan","input_modalities":["video","image"]},
            {"id":"viewer-t2v","output_modalities":["text"]},
            {"id":"mixed-t2v","output_modalities":["text","video"]},
            {"id":"clash-t2v","output_modalities":["video"],"architecture":{"outputModalities":["image"]}},
            {"id":"bad-t2v","output_modalities":"video"}]}"""
        val records = RemoteModelFetcher { url -> object : HttpURLConnection(url) {
            override fun connect() = Unit
            override fun disconnect() = Unit
            override fun usingProxy() = false
            override fun getResponseCode() = 200
            override fun getInputStream() = data.byteInputStream()
        } }.fetch(base.endpoint, "", RemoteModelProtocol.OPENAI)
        check(records.map { it.output } == listOf(CatalogOutput.VIDEO, CatalogOutput.IMAGE, null) + List(4) { CatalogOutput.OTHER })
        for (record in records) {
            val p = CatalogModelParameters.newModel(record).settings
            val saved = CatalogModelParametersCodec.decode(CatalogModelParametersCodec.encode(p))
            check(saved == p)
            val s = saved.applyTo(base, record.id)
            val frozen = ProviderSnapshot.capture(s).asModelSettings()
            check(frozen.catalogOutput == record.output)
            for (ref in listOf(false, true)) {
                val t = target(frozen, ref)
                when (record.output) {
                    CatalogOutput.VIDEO -> check(t?.video == true)
                    CatalogOutput.IMAGE -> check(t?.video == false)
                    else -> check(t == null)
                }
                if (t != null) check(runCatching { MediaCapabilityLookup.textSnapshot(frozen, ReasoningEffort.DEFAULT, true) }
                    .exceptionOrNull() is MediaLookupFailure)
            }
        }
        fun custom(body: String) = target(base.copy(catalogOutput = CatalogOutput.VIDEO,
            requestOptions = ProviderRequestOptions(customBody = body)))
        check(custom("""{"model":"another"}""") == null)
        check(custom("""{"daiyu_image_config":{}}""")?.video == false)
        check(target(base.copy(model = "happywan-chat")) == null)
        check(target(base.copy(model = "runway/viewer")) == null)
    }
}
