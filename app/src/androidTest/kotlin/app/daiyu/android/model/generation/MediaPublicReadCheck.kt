package app.daiyu.android.model.generation

import app.daiyu.android.model.catalog.CatalogOutput
import app.daiyu.android.GenerationPublicNetworkHttp
import app.daiyu.android.storage.ModelSettings
import java.io.File
import java.io.PrintWriter
import java.net.URI
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

/** Explicit device CLI, never part of JUnit. No provider, user settings, key or generation call.
 * An optional directory of recorded GET responses exercises identical parsing without a network. */
object MediaPublicReadCheck {
    @JvmStatic fun main(args: Array<String>) {
        require(args.size in 4..5 && args[2] in listOf("video","image") && args[3] in listOf("text","image"))
        val out = File(args[0]); require(out.createNewFile())
        PrintWriter(out).use { log ->
            val reader = ModelSettings("https://reader.example.org/v1", "reader", "offline-fixture", false)
            val settings = reader.copy(endpoint="https://relay.example.org/v1",model=args[1])
            val identifyOnly = args.getOrNull(4) == "--identify"
            val dir = if (identifyOnly) null else args.getOrNull(4)?.let(::File)
            val network = GenerationPublicNetworkHttp()
            var count = 0
            try {
                val http = GenerationHttp { req ->
                    check(req.method=="GET" && req.body==null && req.headers.keys==setOf("Accept"))
                    check(++count <= 20)
                    val uri = URI(req.url)
                    log.print("GET ${uri.host}${uri.path} "); log.flush()
                    val result = if (dir==null) network.execute(req) else {
                        val index = File(dir,"urls").readLines().indexOf(req.url)
                        if (index < 0) GenerationHttpResponse(404,byteArrayOf(),"text/plain")
                        else GenerationHttpResponse(200,File(dir,"$index.body").readBytes(),File(dir,"$index.mime").readText())
                    }
                    log.println("${result.statusCode} ${result.bytes.size}"); log.flush(); result
                }
                check(settings.catalogOutput == null)
                log.println("local=${MediaTarget.from("fixture",settings,false)?.video} outputHint=none")
                val chosen = settings.copy(generationOutput=if (args[2]=="video") CatalogOutput.VIDEO else CatalogOutput.IMAGE)
                val t = requireNotNull(MediaTarget.from("fixture",chosen,args[3]=="image"))
                check(count == 0 && t.video == (args[2]=="video"))
                log.println("TARGET_OK video=${t.video} image=${t.hasImage} gets=$count")
                if (identifyOnly) {
                    val guide = runBlocking { MediaPublicGuide.find(t,http,{}) { MediaCapabilityLookup.sensitive(it,settings) } }
                    log.println("IDENTIFY_OK source=${guide.source} gets=$count posts=0")
                    return
                }
                // In local-only mode a previously redacted extraction can be checked
                // against the captured public page. Never read this file on live GETs.
                val saved = dir?.resolve("answer.json")?.takeIf { it.isFile }
                val evidence = if (saved != null) runBlocking {
                    require(saved.length() in 1L..24576L)
                    val page = MediaLookupDocument.load(t, http, null)
                    val row = JSONObject().put("role", "assistant").put("content", saved.readText())
                    page.extract(app.daiyu.android.model.ProviderProtocol.CHAT_COMPLETIONS, listOf(row.toString()), null) {}
                } else runBlocking {
                    MediaCapabilityLookup.query(reader,t.model,t.host,t.video,t.hasImage,t.protocol,cacheKey=t.cacheKey,http=http,
                        createPort={ _,_ -> error("text extraction required") })
                }
                val caps = requireNotNull(evidence.resolve(t,true))
                log.println("axes=${caps.parameters} groups=${caps.groupCount}")
                val res = caps.parameters.resolutions.first { caps.available(null,it,null) }
                val ratio = caps.parameters.ratios.firstOrNull { caps.available(it,res,null) }
                val seconds = caps.parameters.durations.firstOrNull { caps.available(ratio,res,it) }
                val option = requireNotNull(caps.choice(ratio,res,seconds))
                val wire = MediaWirePlan.resolve(t,option,settings,evidence.publisher).newSend(settings)
                val parts = JSONArray().put(JSONObject().put("text",option.instruction))
                if (t.hasImage) parts.put(JSONObject().put("type","input_image"))
                val body = JSONObject().put("model",t.model).put("input",JSONArray().put(JSONObject().put("role","user").put("content",parts)))
                wire.apply(settings,body); body.remove("model"); body.remove("input")
                log.println("${evidence.mode} $body")
                log.println("PUBLIC_READ_OK live=${dir==null} gets=$count posts=0")
            } catch (e:Throwable) {
                log.println("${e.javaClass.simpleName} ${e.message?.take(120)}")
                throw e
            }
        }
    }
}
