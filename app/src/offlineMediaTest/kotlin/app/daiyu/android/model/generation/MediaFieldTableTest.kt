package app.daiyu.android.model.generation

import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MediaFieldTableTest {
    @Test fun discoversOpaqueMountAndRequestFieldsWithoutTakingProducts() {
        for (video in listOf(true,false)) for (image in listOf(true,false)) {
            val brand = "orbit" + UUID.randomUUID().toString().take(8)
            val site = "https://$brand.org"
            val mount = "/"+UUID.randomUUID().toString().take(8)
            val t = MediaTarget("$brand-22.8-new","relay.example.org","responses",video,image,"cache")
            val mode = (if (image) "Image" else "Text")+" to "+(if (video) "Video" else "Image")
            val doc = "$site$mount/create.md"
            val form = "frame" + UUID.randomUUID().toString().take(6)
            val clock = if (image) "duration" else "x"
            val schema = "| Field | Type | Enum | Default | Description |\n|---|---|---|---|---|\n"+
                "| $form.p | string | 960p, 1440p | 960p | tier |\n"+
                (if (!image) "| $form.q | string | 7:5, 5:4 | 7:5 | aspect |\n" else "")+
                (if (video) "| $form.$clock | int | 13, 31 | 13 | seconds |\n" else "")
            val params = JSONObject().put("p","1440p")
            if (!image) params.put("q","7:5")
            if (video) params.put(clock,31)
            val endpoint = "# $mode - Create\n- Path: /$mode/${t.model}\n- Auth: Bearer dummy\n"+
                "### Request Body\n$schema\n#### Notes\nA / 20 + B / 70 <= 1\n### Response Body\n{}\n### Request Example\n${JSONObject().put(form,params)}\n### Response Example\n{}"
            fun load(content: String) = runBlocking {
                val urls = mutableListOf<String>()
                MediaLookupDocument.load(t,GenerationHttp { req ->
                    urls += req.url
                    val data = when (req.url) {
                        "$site/llms.txt" -> "[API Documentation]($site$mount/guide/entry)"
                        "$site$mount/llms.txt" -> "[$brand 22.8 New $mode Query](query.md)\n[$brand 22.8 New $mode Create]($doc)"
                        doc -> content
                        else -> if (urls.size == 1) "<rss><item><link>$site/</link></item></rss>" else "missing"
                    }
                    GenerationHttpResponse(200,data.toByteArray(),if (urls.size==1) "text/xml" else "text/markdown")
                },null,sensitive={ it.contains("Bearer") }).also {
                    assertFalse(urls.any { it.endsWith("query.md") })
                }
            }
            val page = load(endpoint)
            assertTrue(page.excerpt.contains("≤ 1"))
            if (image) for (name in listOf("frameRatio", "aspect_ratio", "aspectRatio")) {
                val extra = "| $form.$name | string | custom | - | output |\n"
                assertNull(load(endpoint.replace(schema, schema+extra)).direct())
            }
            assertEquals(doc,page.source); assertFalse(page.excerpt.contains("Bearer"))
            val result = requireNotNull(page.direct())
            val caps = requireNotNull(result.resolve(t,true))
            val ratio = if (image) null else "7:5"
            val seconds = if (video) 31 else null
            assertNull(caps.choice(ratio,"960p",seconds))
            val option = requireNotNull(caps.choice(ratio,"1440p",seconds))
            assertTrue(option in caps)
            val body = JSONObject()
            PublisherParameters.resolve(t,option,requireNotNull(result.publisher)).write(body)
            val sent = body.getJSONObject(form)
            assertEquals("1440p",sent.get("p")); assertEquals(!image,sent.has("q"))
            if (video) assertEquals(31,sent.get(clock))
        }
    }
}
