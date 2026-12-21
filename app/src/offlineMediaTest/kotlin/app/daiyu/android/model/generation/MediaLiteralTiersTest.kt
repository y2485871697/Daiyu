package app.daiyu.android.model.generation

import app.daiyu.android.model.catalog.CatalogOutput
import app.daiyu.android.model.generation.MediaSearchResults.Candidate
import app.daiyu.android.storage.ModelSettings
import java.util.UUID
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MediaLiteralTiersTest {
    private class Fixture {
        val key = UUID.randomUUID().toString().take(8)
        val model = "animate-$key-3.4"
        val settings = ModelSettings("https://relay.example.org/v1",model,"fixture",false,generationOutput=CatalogOutput.VIDEO)
        val target = requireNotNull(MediaTarget.from("test",settings,true))
        val mode = mediaInputMode(true,true)
        val url = "https://docs-$key.org/reference/animate".toHttpUrl()
        val path = "render$key.level"
        val header = "# $model $mode API reference\nPOST /v1/animate\nRequest body parameters for image-to-video\nseconds integer: 7, 14\n"
        val declaration = "$path string: enum `960P`, `1.5k`"
        val table = "\nDefault resolution: 960P\nSupported combinations:\n| 960P | 7 seconds |\n| 1.5k | 14 seconds |"
        val text = header + declaration + table
        fun example(code: String, seconds: Int, id: String = model) = JSONObject().put("model",id)
            .put("render$key",JSONObject().put("level",code)).put("seconds",seconds).toString(2)
        fun action(): JSONObject {
            fun field(path: String,type: String) = JSONObject().put("path",path).put("type",type)
            fun axes(res: List<String>,times: List<Int>) = JSONObject().put("resolutions",JSONArray(res)).put("durations",JSONArray(times))
            val fields = JSONObject().put("resolution",field(path,"string")).put("duration",field("seconds","integer"))
            val binding = JSONObject().put("model",model).put("input",mode).put("fields",fields)
            val groups = JSONArray().put(axes(listOf("960P"),listOf(7))).put(axes(listOf("1.5k"),listOf(14)))
            val cap = JSONObject().put("parameters",axes(listOf("960P","1.5k"),listOf(7,14))).put("binding",binding).put("allow",groups)
            val proof = JSONObject().put("model",0).put("resolution",0).put("duration",0).put("allow",0)
            return JSONObject().put("action","submit_capability").put("capability",cap).put("evidence",proof)
        }
        fun submit(body: String = text, op: JSONObject = action()) =
            MediaResearchProof.submit(target,op,mapOf(0 to MediaReading(url,body,emptyList()))) { false }
    }

    @Test fun typedListPreservesBothWireValuesAndOnlyProvenPairsOnEachRoute() = runBlocking {
        for (native in listOf(true,false)) {
            val f = Fixture()
            val leads = listOf(Candidate(f.url,"${f.model} ${f.mode} API reference"))
            var searches = 0
            var reads = 0
            var turns = 0
            val web = object : MediaResearchWeb {
                override suspend fun search(t: MediaTarget,query: String,progress: () -> Unit): List<Candidate> {
                    searches++; return leads
                }
                override suspend fun read(t: MediaTarget,url: HttpUrl,visit: (HttpUrl) -> Boolean,progress: () -> Unit): MediaReading {
                    assertEquals(f.url,url); assertTrue(visit(url)); reads++
                    return MediaReading(url,f.text,emptyList())
                }
            }
            val evidence = MediaResearchAgent(f.target,web,{},{false},{}).run(if (native) leads else emptyList(),native) { _,_,_ ->
                if (turns++ == 0) JSONObject().put("action","read_page").put("id",0) else f.action().also {
                    it.getJSONObject("capability").put("defaults",JSONObject().put("resolution","960P"))
                }
            }
            assertEquals(if (native) 0 else 1,searches); assertEquals(1,reads); assertEquals(2,turns)
            val caps = requireNotNull(evidence.resolve(f.target,true))
            assertEquals("960p",caps.defaultHint)
            assertEquals(listOf("960p","1.5K"),caps.parameters.resolutions)
            assertEquals(mapOf("960p" to "960P","1.5K" to "1.5k"),evidence.publisher?.tiers)
            assertNull(caps.choice(null,"960p",14)); assertNull(caps.choice(null,"1.5K",7))
            for ((label,sec,wire) in listOf(Triple("960p",7,"960P"),Triple("1.5K",14,"1.5k"))) {
                val choice = requireNotNull(caps.choice(null,label,sec))
                val permit = MediaWirePlan.resolve(f.target,choice,f.settings,evidence.publisher).newSend(f.settings)
                val parts = JSONArray().put(JSONObject().put("text",choice.instruction)).put(JSONObject().put("type","input_image"))
                val body = JSONObject().put("model",f.model).put("input",JSONArray().put(JSONObject().put("role","user").put("content",parts)))
                permit.apply(f.settings,body)
                assertEquals(wire,body.getJSONObject("render${f.key}").get("level")); assertEquals(sec,body.getInt("seconds"))
                assertTrue(runCatching { permit.apply(f.settings,body) }.isFailure)
            }
        }
    }

    @Test fun examplesMustMatchOwnerModelAndTuple() {
        val f = Fixture()
        fun body(id: String,swap: Boolean) = f.header + f.example("960P",if (swap) 14 else 7) + "\n" +
            f.example("1.5k",if (swap) 7 else 14,id)
        assertTrue(f.submit(body(f.model,false)).selectable)
        assertTrue(runCatching { f.submit(body(f.model,true)) }.isFailure)
        assertTrue(runCatching { f.submit(body("${f.model}-other",false)) }.isFailure)
        assertTrue(runCatching { f.submit(body(f.model,false).replace("\"level\"","\"density\"")) }.isFailure)
    }

    @Test fun labelsProseIncompleteEnumsAndConflictingDeclarationsDoNotBind() {
        val f = Fixture()
        for (bad in listOf("",f.declaration.replace(f.path,"other"),f.declaration.uppercase(),
            "${f.path} string: recommended 960P, 1.5k",f.declaration + ", 3k",f.declaration + ", 960P",
            f.declaration + "\n" + f.declaration,f.declaration + "\nDisplay 960p",f.declaration + " except at night",
            "${f.path} integer: enum 960P, 1.5k","${f.path} string: enum 960P")) {
            assertTrue(bad,runCatching { f.submit(f.header + bad + f.table) }.isFailure)
        }
    }

    @Test fun translatedAndVerbatimFormsCannotBeMixedOrImplyDefaults() {
        val f = Fixture()
        fun reject(edit: (JSONObject) -> Unit) {
            val a = f.action(); edit(a.getJSONObject("capability"))
            assertTrue(runCatching { f.submit(op=a) }.isFailure)
        }
        reject { it.put("defaults",JSONObject().put("resolution","1.5k")) }
        reject { it.put("defaults",JSONObject().put("resolution","960p")) }
        reject { it.getJSONObject("binding").put("tiers",JSONObject().put("960p","960P").put("1.5K","1.5k")) }
        reject { it.getJSONArray("allow").getJSONObject(0).put("resolutions",JSONArray().put("960p")) }
        reject { it.getJSONArray("allow").getJSONObject(1).put("durations",JSONArray().put(7)) }
        reject { it.getJSONObject("parameters").getJSONArray("resolutions").put("960P") }
        reject { it.getJSONObject("parameters").getJSONArray("resolutions").put(123) }
        reject { it.getJSONObject("binding").getJSONObject("fields").getJSONObject("resolution").put("type","integer") }
    }

    @Test fun inventoryRemainsViewOnlyAndOnlyCitedFieldCanAuthorize() {
        val f = Fixture(); val a = f.action()
        a.getJSONObject("capability").remove("allow"); a.getJSONObject("evidence").remove("allow")
        val result = f.submit(op=JSONObject(a.toString()))
        assertFalse(result.selectable)
        val other = f.url.newBuilder().addPathSegment("other").build()
        val pages = mapOf(0 to MediaReading(f.url,f.text,emptyList()),
            1 to MediaReading(other,f.text.replace("enum","recommended"),emptyList()))
        a.getJSONObject("evidence").put("resolution",1)
        assertTrue(runCatching { MediaResearchProof.submit(f.target,a,pages) { false } }.isFailure)
    }
}
