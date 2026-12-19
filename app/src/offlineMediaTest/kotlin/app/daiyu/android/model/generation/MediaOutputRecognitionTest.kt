package app.daiyu.android.model.generation

import app.daiyu.android.model.catalog.CatalogOutput
import app.daiyu.android.storage.ModelSettings
import java.util.UUID
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MediaOutputRecognitionTest {
    private fun token() = UUID.randomUUID().toString().take(8)
    private val base = ModelSettings("https://relay.example.org/v1", "unit-${token()}", "private-fixture", false)
    private fun reply(text: String, xml: Boolean = false) = GenerationHttpResponse(200,text.toByteArray(),if (xml) "text/xml" else "text/markdown")

    @Test fun noHintCanDiscoverEitherOutputAndRebindOnlyTheSameSlot() {
        for (video in listOf(false,true)) {
            val name = "orbit${token()}"
            val id = "$name-8.5"
            val s = base.copy(model="unpublished/$id")
            val mode = if (video) "Text to Video" else "Image to Image"
            val site = "https://$name.org"
            var gets = 0
            val http = GenerationHttp { r ->
                assertEquals("GET",r.method); assertNull(r.body); assertEquals(setOf("Accept"),r.headers.keys)
                assertFalse(r.url.contains("unpublished") || r.url.contains(base.apiKey) || r.url.contains("relay.example"))
                when (++gets) {
                    1 -> reply("<rss><item><link>$site/</link></item></rss>",true)
                    2 -> reply("[$id $mode Create](/entry.md)")
                    else -> reply("# $mode\n- Path: /create/$id\n### Request Body\n|Field path|Type|\n| name | string |")
                }
            }
            assertNull(MediaTarget.from("one",s,false))
            val initial = runBlocking { MediaOutputRecognition.resolve("one",s,http) }
            requireNotNull(initial); assertEquals(video,initial.video)
            assertEquals(initial,MediaTarget.from("one",s,false))
            val attached = requireNotNull(MediaTarget.from("one",s,true))
            assertTrue(attached.hasImage); assertEquals(video,attached.video)
            assertNotEquals(initial.cacheKey,attached.cacheKey)
            assertNull(MediaTarget.from("two",s,false))
            assertNull(MediaTarget.from("one",s.copy(endpoint="https://other.example.org/v1"),false))
            assertNull(MediaTarget.from("one",s.copy(catalogOutput=CatalogOutput.OTHER),false))
            assertEquals(initial,runBlocking { MediaOutputRecognition.resolve("one",s,http) })
            assertEquals(3,gets)
        }
    }

    @Test fun explicitOutputsAndSecretLikeIdsNeverSearchAndCancellationDoesNotPublish() {
        var calls = 0
        val http = GenerationHttp { calls++; reply("nothing",true) }
        runBlocking {
            for (output in CatalogOutput.values()) MediaOutputRecognition.resolve("one",base.copy(catalogOutput=output),http)
            for (model in listOf("sk-canary-canary",base.apiKey,"a/secret-value","alpha-chat","alpha-vl","alpha-vision","unsafe?token=x/unknown","https://site.org/unknown"))
                assertNull(MediaOutputRecognition.resolve("one",base.copy(model=model),http))
            val job = launch(start=CoroutineStart.UNDISPATCHED) { MediaOutputRecognition.resolve("one",base,http) }
            assertTrue(MediaOutputRecognition.pending("one",base))
            job.cancelAndJoin()
            assertFalse(MediaOutputRecognition.pending("one",base))
        }
        assertNull(MediaTarget.from("one",base,false)); assertEquals(0,calls)
    }

    @Test fun brandedHitFindsPublishedNestedIndexesAndOnlyDeclaredStandardSizes() {
        val brand = "nova${token()}"
        val site = "https://docs.$brand.org"
        val family = "series${token()}"
        val id = "$family-image-3"
        val key = "canvas${token()}"
        val s = base.copy(model=id)
        for (attached in listOf(false,true)) {
            val t = requireNotNull(MediaTarget.from("one",s,attached))
            val op = if (attached) "Edit" else "Generate"
            val endpoint = "$site/${token()}.md"
            var gets = 0
            val http = GenerationHttp { r ->
                when (++gets) {
                    1 -> reply("<rss><item><title>$family-3 | $brand</title><link>https://$brand.org/news</link></item></rss>",true)
                    2 -> reply("<rss><item><title>$brand Developers</title><link>$site/</link></item></rss>",true)
                    3 -> reply("[Image generation guide](/overview.md)\n[API guides and reference](/${token()}/llms.txt)")
                    4 -> reply("[API endpoint reference](/${token()}/llms.txt)")
                    5 -> reply("[Image $op streaming events](/events.md)\n[Images — $op]($endpoint)")
                    else -> {
                        assertEquals(endpoint,r.url)
                        reply("## $op image\n### Body Parameters\n- `model: string or \"$id\"`\n- `$key: optional string`\n  Recommended dimensions: `960x720`, `720x960`.\n### Returns\n- `other: string`\n  Recommended dimensions: `320x320`.")
                    }
                }
            }
            val evidence = requireNotNull(runBlocking { MediaLookupDocument.load(t,http,null).direct() })
            val caps = requireNotNull(evidence.resolve(t,true)); assertTrue(caps.fixedSizeOnly)
            assertEquals(listOf("960x720","720x960"),caps.parameters.resolutions)
            val out = JSONObject(); val option = requireNotNull(caps.choice(null,"720x960",null))
            PublisherParameters.resolve(t,option,requireNotNull(evidence.publisher)).write(out)
            assertEquals("720x960",out.get(key)); assertEquals(6,gets)
        }
    }
}
