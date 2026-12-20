package app.daiyu.android.model.generation

import app.daiyu.android.model.ProviderProtocol
import java.io.File
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrl

// Disposable CI probe, no credentials or model transport. Only fixed public GETs.
class RealPageProbeTest {
    private val client = OkHttpClient.Builder().followRedirects(false).retryOnConnectionFailure(false).callTimeout(16,TimeUnit.SECONDS).build()
    private fun get(url:String, doc:Boolean): Pair<String,ByteArray> {
        val b=Request.Builder().get().url(url).header("User-Agent","Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36")
        if(doc) b.header("Accept",MediaDocumentText.ACCEPT)
        return client.newCall(b.build()).execute().use {
            check(it.code==200) { "http=${it.code}" }
            it.header("Content-Type").orEmpty().substringBefore(';') to requireNotNull(it.body).byteStream().readNBytes(1048576)
        }
    }
    private fun cards(bytes:ByteArray):String {
        println("response=${bytes.size} mobile=${String(bytes).contains("sw-Card Algo")} simple=${String(bytes).contains("id=\"web\"")}")
        val dir=Files.createTempDirectory("dy-cards").toFile()
        try {
            val page=File(dir,"cards.html");val out=File(dir,"out")
            val encoded=Base64.getEncoder().encodeToString(bytes)
            page.writeText("""<!doctype html><meta charset="utf-8"><meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'unsafe-inline'"><body><script>
                const html=new TextDecoder().decode(Uint8Array.from(atob('$encoded'),c=>c.charCodeAt(0)));
                const doc=new DOMParser().parseFromString(html,'text/html');
                const rows=((document)=>${MediaSearchResults.RESULTS})(doc);
                document.body.textContent=btoa(unescape(encodeURIComponent(JSON.stringify(rows))));</script>""")
            val p=ProcessBuilder("/usr/bin/google-chrome","--headless","--disable-background-networking","--disable-sync","--no-first-run","--user-data-dir=${dir.path}/profile","--dump-dom",page.toURI().toString()).redirectOutput(out).redirectError(File(dir,"err")).start()
            try { check(p.waitFor(30,TimeUnit.SECONDS) && p.exitValue()==0) } finally { if(p.isAlive)p.destroyForcibly() }
            return String(Base64.getDecoder().decode(out.readText().substringAfter("<body>").substringBefore("</body>").trim()))
        } finally { dir.deleteRecursively() }
    }
    @Test fun englishHtml() = probe("happywan","https://help.aliyun.com/en/model-studio/happywan-video-generation-api-reference", "parameters.","ratio",2,45,"21:9,16:9,4:3,1:1,3:4,9:16")
    @Test fun negotiatedMarkdown() = probe("grok-imagine-video-1.5","https://docs.grok.com/developers/model-capabilities/video/generation", "","aspect_ratio",1,15,"1:1,16:9,9:16,4:3,3:4,3:2,2:3,21:9,5:2")
    private fun probe(id:String, oracle:String, parent:String, key:String, lo:Int, hi:Int, ratios:String) {
        val e=System.getenv("GITHUB_EVENT_PATH")
        org.junit.Assume.assumeTrue(System.getenv("GITHUB_ACTIONS")=="true" && e!=null &&
            JSONObject(File(e).readText()).optJSONObject("inputs")?.optString("check_id")?.equals("public-doc-WdU9CC-3")==true)
        val t=MediaTarget(id,"relay.domain.org","chat",true,false,"")
        val exact = oracle.toHttpUrl()
        check(MediaSearchResults.document(exact,t))
        val matches = listOf("video generation API", "video generation API reference", "API reference").mapIndexed { n, term ->
            val fixed = "https://search.yahoo.co.jp/search".toHttpUrl().newBuilder().addQueryParameter("p","$id $term").build()
            val bytes = get(fixed.toString(),false).second
            val raw = cards(bytes)
            val arr = JSONArray(raw)
            val hrefs = (0 until arr.length()).map { arr.getJSONArray(it).getString(0) }
            val results=runBlocking { MediaSearchResults.discover(t,"initial",null) { url,_,_ ->
                if (url.host!="search.yahoo.co.jp") null else raw
            }}
            val hit = results.indexOfFirst { it.url == exact }
            println("q=$n inHtml=${String(bytes).contains(oracle)} rows=${hrefs.size} asLink=${hrefs.contains(oracle)} accepted=${results.size} sameHost=${results.count { it.url.host==exact.host }} relevant=${results.count { MediaPublicGuide.relevant(t,it.description) }} exactIndex=$hit")
            hit >= 0
        }
        val (type,bytes)=get(oracle,true);println("doc $type bytes=${bytes.size}")
        for (img in listOf(false,true)) {
            val target=t.copy(hasImage=img)
            val body=checkNotNull(if (type=="text/markdown") MediaDocumentText.markdown(bytes) else MediaPublicGuide.typedBody(target,oracle,String(bytes))) { "no body" }
            val doc=MediaLookupDocument.rendered(target,oracle,body) { false }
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
        check(matches.any { it }) { "live search unavailable or did not include oracle" }
    }
}
