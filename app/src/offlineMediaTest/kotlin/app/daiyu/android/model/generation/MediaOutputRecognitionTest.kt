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

    @Test fun outputIsOptInEvenWithGenerationNameCatalogOrCustomBody() {
        for (model in listOf("generic-chat", "any-t2v", "gpt-image-1", "unpublished/${token()}")) {
            for (hint in listOf(null, CatalogOutput.IMAGE, CatalogOutput.VIDEO, CatalogOutput.OTHER)) {
                val s = base.copy(model=model, catalogOutput=hint)
                assertNull(MediaTarget.from("one", s, false))
                assertNull(MediaTarget.from("one", s.copy(requestOptions = app.daiyu.android.model.ProviderRequestOptions(
                    """{"daiyu_media_reasoning":{"video_generation":{}}}""")), true))
                val image = requireNotNull(MediaTarget.from("one", s.copy(generationOutput=CatalogOutput.IMAGE), false))
                val video = requireNotNull(MediaTarget.from("one", s.copy(generationOutput=CatalogOutput.VIDEO), false))
                assertFalse(image.video); assertTrue(video.video); assertNotEquals(image.cacheKey, video.cacheKey)
                assertNull(MediaTarget.from("one", s, false))
            }
        }
    }

    @Test fun brandedHitFindsPublishedNestedIndexesAndOnlyDeclaredStandardSizes() {
        val brand = "nova${token()}"
        val site = "https://docs.$brand.org"
        val family = "series${token()}"
        val id = "$family-image-3"
        val key = "canvas${token()}"
        val s = base.copy(model=id, generationOutput=CatalogOutput.IMAGE)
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
    @Test fun differentPublisherBrandAndHtmlRequestEnumBindOnlyExactOutput() {
        for (video in listOf(true,false)) {
            val id = "orbit${token()}"
            val brand = "press${token()}.org"
            val settings = base.copy(model="privateSpace/$id", generationOutput=if (video) CatalogOutput.VIDEO else CatalogOutput.IMAGE)
            val landing = "https://www.$brand/release"
            val api = "https://docs.$brand/${token()}/$id-ref"
            val pub = "${id.uppercase()} 发布"
            val kind = if (video) "文生视频、图生视频" else "文生图、图生图"
            val doc = """<main><h1>$id API参考</h1><p>支持$kind</p><h2>调用</h2>
                <code>POST /tasks</code><h4>请求头</h4>Authorization: Bearer not-for-extraction
                <h4>请求体（Request Body）<span></span></h4><strong>model</strong> <code>string</code>
                可选值：<ul><li><code>$id</code></li><li><code>$id-plus</code></li></ul>
                <strong>input</strong> <code>object</code><p>输入</p>
                <h4>响应参数</h4><li><code>response-only</code></li></main>"""
            var page = doc
            var link = api
            var reads = 0
            val http = GenerationHttp { req ->
                reads++
                assertEquals("GET",req.method); assertNull(req.body); assertEquals(setOf("Accept"),req.headers.keys)
                assertFalse(listOf("privateSpace",base.apiKey,"relay.example").any { it in req.url })
                when {
                    "mkt=zh-CN" in req.url -> reply("<rss><item><title>$pub</title><link>$landing</link></item></rss>",true)
                    req.url.startsWith("https://www.bing.com/search?") -> reply("<rss><item><link>https://www.$id.org/</link></item></rss>",true)
                    req.url == "https://www.$id.org/llms.txt" -> GenerationHttpResponse(404,byteArrayOf())
                    req.url == landing -> reply("""<title>$pub</title><a href="$link">查看 API 文档</a>""")
                    req.url == api -> reply(page)
                    else -> error("Unexpected network destination")
                }
            }
            val target = requireNotNull(MediaTarget.from("public",settings,false))
            assertEquals(video,target.video); assertEquals(0,reads)
            val guide = runBlocking { MediaPublicGuide.find(target,http,{},{false}) }
            assertEquals(api,guide.source); assertFalse("Bearer" in guide.excerpt || "response-only" in guide.excerpt)
            fun rejected() {
                val result = runCatching { runBlocking { MediaPublicGuide.identify(id,"relay.example.org",http) { false } } }
                assertTrue(result.exceptionOrNull() is MediaLookupFailure || result.isSuccess && result.getOrNull()==null)
            }
            page = doc.replace("<code>$id</code>","<code>$id-other</code>")
            rejected()
            page = doc.replace("请求体（Request Body）","响应参数")
            rejected()
            page = doc.replace(kind,"文生图、文生视频")
            rejected()
            page = doc
            for (bad in listOf(api+"?token=x",api.replace(brand,"other.org"),api.replace("docs.","docs.evil."))) {
                link = bad; rejected()
            }
        }
    }
}
