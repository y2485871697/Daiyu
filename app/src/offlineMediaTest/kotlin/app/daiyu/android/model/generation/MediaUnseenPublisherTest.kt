package app.daiyu.android.model.generation

import app.daiyu.android.domain.*
import app.daiyu.android.model.catalog.CatalogOutput
import app.daiyu.android.model.ProviderRequestOptions
import app.daiyu.android.storage.ModelSettings
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MediaUnseenPublisherTest {
    @Test fun noNativeSearchOpaqueIdentifiersMatrix() = exercise(true)
    @Test fun ordinaryTextExtractionOpaqueIdentifiers() = exercise(false)

    private fun exercise(table: Boolean) {
        for (video in listOf(false,true)) for (image in listOf(false,true)) {
            val suffix = UUID.randomUUID().toString().take(8)
            val brand = "Aster$suffix"
            val root = "https://lab.${brand.lowercase()}.org"
            val model = "opaque-$suffix"
            val query = ModelSettings("https://reader.example.org/v1", "reader", "private-fixture", false,
                requestOptions = ProviderRequestOptions())
            val settings = query.copy(endpoint="https://relay.example.org/v1",model=model,
                generationOutput=if (video) CatalogOutput.VIDEO else CatalogOutput.IMAGE)
            val t = requireNotNull(MediaTarget.from("slot",settings,image))
            val mode = mediaInputMode(video,image)
            val dir = "$root/llms.txt"
            val source = "$root/$suffix/start.md"
            val ratio = "canvas$suffix.bounds.frame"
            val res = "surface$suffix"
            val time = "clip.seconds$suffix"
            val typ = if (image) "string" else "integer"
            val extra = if (video) " | $time ($typ)" else ""
            val doc = "# $brand API reference · $model · $mode\n" + if (table)
                "| $ratio (string) | $res (string)$extra |\n| --- | --- |" + (if (video) " --- |" else "") +
                "\n| 7:5 | 1440p |" + (if (video) " 23 |" else "") + "\n| 5:4 | 960p |" + (if (video) " 11 |" else "")
            else "$ratio string: 7:5\n$res string: 1440p\n" + if (video) "$time $typ: 23 seconds" else ""
            val gets = mutableListOf<String>()
            var calls = 0
            val evidence = runBlocking {
                MediaCapabilityLookup.query(query,t.model,t.host,video,image,t.protocol,cacheKey=t.cacheKey,http=GenerationHttp { req ->
                    assertEquals("GET",req.method); assertNull(req.body); assertEquals(setOf("Accept"),req.headers.keys)
                    assertFalse(req.url.contains(t.host) || req.url.contains(query.apiKey))
                    gets.add(req.url)
                    when (gets.size) {
                        1 -> {
                            assertTrue(req.url.contains(model))
                            val rss = "<rss><item><title>$brand API documentation</title><link>$root/</link></item></rss>"
                            GenerationHttpResponse(200,rss.toByteArray(),"text/xml")
                        }
                        2 -> {
                            assertEquals(dir,req.url)
                            GenerationHttpResponse(200,"[$mode]($source)\n[$model](https://external.org/wrong)".toByteArray(),"text/plain")
                        }
                        else -> { assertEquals(source,req.url); GenerationHttpResponse(200,doc.toByteArray(),"text/markdown") }
                    }
                }, createPort={ snapshot, prompt ->
                    assertFalse(table); assertFalse(snapshot.requestOptions.nativeSearchRequested); assertTrue("binding" in prompt)
                    ModelPort { messages ->
                        val input = (messages.single().blocks.single() as MessageBlock.Text).text
                        assertTrue(input.contains(ratio) && input.contains(mode)); assertFalse(input.contains(t.host))
                        object : ModelSession {
                            override fun cancel() = Unit
                            override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                                calls++
                                fun field(path: String, type: String = "string") = JSONObject().put("path",path).put("type",type)
                                val fields = JSONObject().put("ratio",field(ratio)).put("resolution",field(res))
                                val axes = JSONObject().put("ratios",JSONArray().put("7:5")).put("resolutions",JSONArray().put("1440p"))
                                if (video) { fields.put("duration",field(time,typ)); axes.put("durations",JSONArray().put(23)) }
                                val binding = JSONObject().put("input",mode).put("model",model).put("fields",fields)
                                val answer = JSONObject().put("binding",binding).put("parameters",axes).put("allow",JSONArray().put(axes))
                                val part = JSONObject().put("type","output_text").put("text",answer.toString())
                                val row = JSONObject().put("type","message").put("role","assistant").put("content",JSONArray().put(part))
                                sink(ModelEvent.ProtocolOutput(listOf(row.toString())))
                            }
                        }
                    }
                })
            }
            assertEquals(3,gets.size); assertEquals(if (table) 0 else 1,calls); assertEquals(source,evidence.source)
            val caps = requireNotNull(evidence.resolve(t,true))
            val option = requireNotNull(caps.choice("7:5","1440p",if (video) 23 else null))
            if (table) assertNull(caps.choice("7:5","960p",if (video) 23 else null))
            val plan = MediaWirePlan.resolve(t,option,settings,evidence.publisher)
            assertEquals("按原厂格式发送，未实测中转兼容性",plan.label)
            val permit = plan.newSend(settings)
            val parts = JSONArray().put(JSONObject().put("text",option.instruction))
            if (image) parts.put(JSONObject().put("type","input_image"))
            val body = JSONObject().put("model",model).put("input",JSONArray().put(JSONObject().put("role","user").put("content",parts)))
            permit.apply(settings,body)
            assertEquals("7:5",body.getJSONObject("canvas$suffix").getJSONObject("bounds").get("frame"))
            assertEquals("1440p",body.get(res))
            if (video) {
                val seconds = body.getJSONObject("clip").get("seconds$suffix")
                if (image) assertEquals("23",seconds) else assertEquals(23,seconds)
            } else assertFalse(body.has("clip"))
            assertTrue(runCatching { permit.apply(settings,body) }.isFailure)
        }
    }
}
