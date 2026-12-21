package app.daiyu.android.model.generation

import app.daiyu.android.model.ProviderProtocol
import app.daiyu.android.model.catalog.CatalogOutput
import app.daiyu.android.storage.ModelSettings
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MediaRegistryTest {
    private val raw = """{"version":1,"model_count":2,"live_model_count":2,"deprecated_model_count":0,"models":[
      {"endpoint_id":"cloud/demo-v1.5/text-to-video","category":"text-to-video","inputs":[
      {"name":"aspect_ratio","type":"enum","enum":["16:9","auto"]},
      {"name":"resolution","type":"enum","enum":["1080P"]},
      {"name":"duration","type":"enum","enum":["5s"]}]},
      {"endpoint_id":"other/demo","category":"image-to-image","inputs":[
      {"name":"image_size","type":"enum","enum":["square_hd","1024x768"]}]}]}"""
    private val settings = ModelSettings("https://sample.example.org/v1","demo-1.5","",false,generationOutput=CatalogOutput.VIDEO)
    private fun target(s: ModelSettings) = requireNotNull(MediaTarget.from("slot",s,false))
    private fun fields(s: ModelSettings) = requireNotNull(MediaRegistryIndex.parse(raw).find(target(s)).fields)
    private val option = MediaOption("16:9","1080p",5)
    private fun rejected(action: () -> Unit) = assertTrue(runCatching(action).isFailure)

    @Test fun onlyUniqueModeMatchesAndCompleteDocuments() {
        val index = MediaRegistryIndex.parse(raw)
        val t = target(settings)
        assertNull(MediaTarget.from("text",settings.copy(generationOutput=CatalogOutput.OTHER),false))
        assertEquals(option,fields(settings).choice("16:9","1080p",5))
        assertNull(fields(settings).choice(null,"1080p",5))
        rejected { index.find(t.copy(model="demo-15")) }
        rejected { index.find(t.copy(hasImage=true)) }
        val image = index.find(t.copy(model="other/demo",video=false,hasImage=true)).fields!!
        assertEquals("1024x768",image.choice(null,"1024x768",null)?.size)
        assertEquals("square_hd", image.sizeCodes["高清正方形"])
        rejected { MediaRegistryIndex.parse(raw.replace("other/demo","other/demo-v1.5").replace("image-to-image","text-to-video")).find(t) }
        rejected { MediaRegistryIndex.parse(raw.replace("\"version\":1", "\"version\":1,\"version\":1")) }
        rejected { MediaRegistryIndex.parse(raw.replace("\"model_count\":2", "\"model_count\":1")) }
    }
    @Test fun undeclaredPathsPreserveWireTypesAndConsumeOnePermit() {
        for (protocol in listOf(ProviderProtocol.RESPONSES, ProviderProtocol.CHAT_COMPLETIONS)) {
            val s = settings.copy(protocol=protocol)
            val plan = MediaWirePlan.resolve(target(s),option,s,null,MediaRegistryWire(fields(s),null))
            assertTrue(plan.label.contains("未验证"))
            val send = plan.newSend(s)
            val body = JSONObject().put("model",s.model).put(if (protocol == ProviderProtocol.RESPONSES) "input" else "messages",
                JSONArray().put(JSONObject().put("role","user").put("content",option.instruction)))
            send.apply(s,body)
            assertEquals("5s",body.get("duration")); assertEquals("1080P",body.get("resolution"))
            assertEquals("16:9",body.get("aspect_ratio"))
            rejected { send.apply(s,body) }
            rejected { plan.newSend(s.copy(requestOptions=s.requestOptions.copy(customBody="""{"seconds":6}"""))) }
        }
        for (s in listOf(settings.copy(responsesPath="/custom"),settings.copy(protocol=ProviderProtocol.MESSAGES))) {
            rejected { MediaRegistryWire(fields(s),null).placement(target(s),option,s) }
        }
    }
    @Test fun declaredFormatsAndContradictions() {
        fun write(properties: String): JSONObject {
            val contract = MediaServiceFields.parse(JSONObject("""{"properties":{$properties}}"""))
            val p = MediaRegistryWire(fields(settings),contract).placement(target(settings),option,settings)
            return JSONObject().also { p.write(it) }
        }
        val one = write(""""size":{"type":"string"},"seconds":{"type":"string"}""")
        assertEquals("1920x1080",one.get("size")); assertEquals("5",one.get("seconds"))
        val two = write(""""parameters":{"properties":{"width":{"type":"integer"},"height":{"type":"integer"},"duration":{"type":"integer"}}}""").getJSONObject("parameters")
        assertEquals(1920,two.get("width")); assertEquals(1080,two.get("height")); assertEquals(5,two.get("duration"))
        val base = """"ratio":{"type":"string"},"resolution":{"type":"string","enum":["1080p"]},"duration":{"type":"integer"}"""
        assertEquals("1080p",write(base).get("resolution"))
        rejected { write(base + """, "seconds":{"type":"string"}""") }
        rejected { write(base.replace("1080p","720p")) }
        rejected { write(base.replace("\"integer\"","\"integer\",\"maximum\":4")) }
    }
    @Test fun schemaBoundToServiceAccountAndRecheckedBeforeSend() {
        val s=settings.copy(endpoint="https://binding.example.org/v1")
        val plan=MediaWirePlan.resolve(target(s),option,s,null,MediaRegistryWire(fields(s),null))
        MediaServiceFields.observed(s.endpoint,"","""{"data":[{"id":"demo-1.5","supported_parameters":["size","seconds"]}]}""")
        assertNotNull(MediaServiceFields.lookup(s)); assertNull(MediaServiceFields.lookup(s.copy(apiKey="fixture")))
        rejected { plan.newSend(s) }
        MediaServiceFields.observed(s.endpoint,"","""{"data":[{"id":"demo-1.5","input_schema":{"oneOf":[]}}]}""")
        assertTrue(MediaServiceFields.lookup(s)!!.fields.isEmpty())
    }
    @Test fun conditionalRefreshAndInvalidUpdateRetainVerifiedDiskCopy() = runBlocking {
        val dir = Files.createTempDirectory("registry").toFile()
        val seen = mutableListOf<Request>()
        var code = 200; var payload = raw; var clock = 1_800_000_000_000L
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            seen.add(chain.request())
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("fixture")
                .header("ETag","\"first\"").body(payload.toResponseBody()).build()
        }.build()
        try {
            val store = RegistryCache(client) { clock }
            val first = store.load(dir)
            assertEquals("GET",seen.single().method); assertNull(seen.single().header("Authorization")); assertNull(seen.single().header("Cookie"))
            clock += 86_399_999; assertSame(first,store.load(dir)); assertEquals(1,seen.size)
            clock++; code=304; payload=""; assertSame(first,store.load(dir)); assertEquals(2,seen.size)
            assertEquals("\"first\"",seen.last().header("If-None-Match"))
            val restarted = RegistryCache(client) { clock }
            val saved = restarted.load(dir); assertEquals(2,seen.size)
            code=200; payload="{}"
            assertTrue(runCatching { restarted.load(dir,true) }.exceptionOrNull() is MediaLookupFailure)
            clock += 86_400_000; code=502; assertSame(saved,restarted.load(dir))
            assertEquals(first.counts,RegistryCache(client).cached(dir)?.counts)
            assertEquals(4,seen.size)
        } finally { dir.deleteRecursively(); client.dispatcher.executorService.shutdown() }
    }
}
