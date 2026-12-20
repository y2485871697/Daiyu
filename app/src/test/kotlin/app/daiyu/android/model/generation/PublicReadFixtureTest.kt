package app.daiyu.android.model.generation

import app.daiyu.android.model.ProviderProtocol
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import okhttp3.OkHttpClient
import okhttp3.Request

// Disposable CI probe, no credentials or model transport. Only fixed public GETs.
class PublicReadFixtureTest {
    private val client = OkHttpClient.Builder().followRedirects(false).retryOnConnectionFailure(false).callTimeout(16,TimeUnit.SECONDS).build()
    private fun get(url:String, doc:Boolean): Pair<String,ByteArray> {
        val b=Request.Builder().get().url(url).header("User-Agent","Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36")
        if(doc) b.header("Accept",MediaDocumentText.ACCEPT)
        return client.newCall(b.build()).execute().use {
            check(it.code==200) { "http=${it.code}" }
            it.header("Content-Type").orEmpty().substringBefore(';') to requireNotNull(it.body).byteStream().readNBytes(4194304)
        }
    }
    @Test fun englishHtml() = probe("happywan","https://help.aliyun.com/en/model-studio/happywan-video-generation-api-reference", "parameters.","ratio",2,45,"21:9,16:9,4:3,1:1,3:4,9:16")
    @Test fun negotiatedMarkdown() = probe("grok-imagine-video-1.5","https://docs.grok.com/developers/model-capabilities/video/generation", "","aspect_ratio",1,15,"1:1,16:9,9:16,4:3,3:4,3:2,2:3,21:9,5:2")
    private fun probe(id:String, oracle:String, parent:String, key:String, lo:Int, hi:Int, ratios:String) {
        val e=System.getenv("GITHUB_EVENT_PATH")
        org.junit.Assume.assumeTrue(System.getenv("GITHUB_ACTIONS")=="true" && e!=null &&
            JSONObject(File(e).readText()).optJSONObject("inputs")?.optString("check_id")?.equals("checked-pages-e2zdEH")==true)
        val t=MediaTarget(id,"relay.domain.org","chat",true,false,"")
        val results=runBlocking {
            val term = "$id text to video official API documentation request parameters"
            MediaSearchResults.discover(t,term,null) { url,rss,_ ->
                when(url.host) {
                    "search.yahoo.co.jp" -> {
                        check(url.encodedPath=="/search" && url.queryParameter("p") in
                            listOf("$id video generation API reference", "$id video generation API"))
                        MediaSearchHtml.rows(String(get(url.toString(),false).second))
                    }
                    "www.bing.com", "html.duckduckgo.com" -> {
                        check(url.encodedPath in listOf("/search","/html/") && url.queryParameter("q")==term)
                        val data=runCatching { get(url.toString(),false).second }.getOrNull()
                        if(data==null) null else if(rss) String(data) else MediaSearchHtml.rows(String(data))
                    }
                    else -> error("unexpected search")
                }
            }
        }
        // Do not visit search-supplied paths. Evaluate rank, then replay an independently fixed document.
        val (type,bytes)=get(oracle,true);println("doc $type bytes=${bytes.size}")
        val selected = oracle
        for (img in listOf(false,true)) {
            val target=t.copy(hasImage=img)
            val sorted = MediaPageChoice.order(target,results)
            val hit=sorted.indexOfFirst { it.url.toString()==oracle }
            println("mode=$img count=${sorted.size} before=${results.indexOfFirst { it.url.toString()==oracle }} after=$hit firstHostMatch=${sorted.firstOrNull()?.url?.host==java.net.URI(oracle).host}")
            val trace = app.daiyu.android.model.LookupBrowserTrace()
            val body=checkNotNull(if (type=="text/markdown") MediaDocumentText.markdown(bytes) else runBlocking {
                MediaPageBody.read(target,okhttp3.HttpUrl.Companion.run { selected.toHttpUrl() },String(bytes),trace.start(app.daiyu.android.model.LookupBrowserTrace.Page.DOCUMENT),{null}) {null}
            }) { "no static body, trace=${JSONObject().also(trace::appendTo)}" }
            println(JSONObject().also(trace::appendTo))
            val doc=MediaLookupDocument.rendered(target,selected,body) { false }
            println("mode=$img chars=${doc.excerpt.length} typed=${doc.excerpt.contains(parent+"duration")} field=${doc.excerpt.contains(parent+key)}")
            val follow=img && parent.isEmpty()
            val axes=JSONObject().put("ratios",JSONArray(if(follow) listOf(MediaOption.FOLLOW_IMAGE) else ratios.split(','))).put("resolutions",JSONArray(listOf("1080p","720p","480p"))).put("durationRange",JSONObject().put("min",lo).put("max",hi).put("step",1))
            fun field(name:String,type:String)=JSONObject().put("path",parent+name).put("type",type)
            val fields=JSONObject().put("duration",field("duration","integer")).put("resolution",field("resolution","string"))
            if(!follow) fields.put("ratio",field(key,"string"))
            val binding=JSONObject().put("model",id).put("input",mediaInputMode(true,img)).put("fields",fields)
            if(parent.isNotEmpty())binding.put("tiers",JSONObject().put("1080p","1080P").put("720p","720P").put("480p","480P"))
            val reply=JSONObject().put("parameters",axes).put("allow",JSONArray().put(axes)).put("binding",binding)
            if(parent.isEmpty())reply.put("defaults",JSONObject().put("duration",8).put("resolution","480p"))
            val msg=JSONObject().put("role","assistant").put("content",reply.toString())
            val ev=doc.extract(ProviderProtocol.CHAT_COMPLETIONS,listOf(msg.toString()),null) {}
            check(ev.selectable)
            val caps=checkNotNull(ev.resolve(target,true));val choice=checkNotNull(caps.choice(if(follow)MediaOption.FOLLOW_IMAGE else "3:4","1080p",hi))
            val wire=JSONObject().also(PublisherParameters.resolve(target,choice,checkNotNull(ev.publisher))::write)
            val obj=if(parent.isEmpty())wire else wire.getJSONObject("parameters")
            check(obj.get("duration")==hi && obj.has(key)!=follow && obj.get("resolution")==if(parent.isEmpty())"1080p" else "1080P")
            println("wire checked ratios=${caps.parameters.ratios.size} tiers=${caps.parameters.resolutions.size} seconds=${caps.parameters.durations.size}")
        }
    }
}
