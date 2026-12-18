package app.daiyu.android.mcp

import android.app.Application
import android.os.Looper
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import java.io.File
import javax.crypto.KeyGenerator

/** Standalone Android check. Only the explicit loopback mode connects, and only for discovery. */
object McpCatalogDeviceCheck {
    @JvmStatic fun main(args: Array<String>) {
        val root = File(args[0]).canonicalFile
        check(root.name.startsWith("dy-mcp-test-") && root.list()?.isEmpty() == true)
        val live = args[1] == "loopback"
        check(live || args[1] == "offline")
        if (Looper.myLooper() == null) Looper.prepare()
        val context = object : Application() { override fun getNoBackupFilesDir() = root }
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val store = McpSettingsStore(context) { key }
        val owner = McpSettingsOwner()
        val endpoint = if (live) "http://127.0.0.1:8787/mcp" else "https://fixture.invalid/mcp"
        val server = McpServer("test", "test", endpoint, "")
        var listing = ""
        val methods = mutableListOf<String>()
        val fixture = McpManagement(store) { target ->
            McpHttpSession(target, OkHttpClient.Builder().addInterceptor { chain ->
                val buf = Buffer(); checkNotNull(chain.request().body).writeTo(buf)
                val request = JSONObject(buf.readUtf8())
                val method = request.getString("method"); methods.add(method)
                val result = when (method) {
                    "initialize" -> """{"protocolVersion":"2025-03-26","capabilities":{"tools":{}},"serverInfo":{"name":"fixture","version":"1"}}"""
                    "notifications/initialized" -> null
                    "tools/list" -> listing
                    else -> error("unexpected method")
                }
                val body = if (result == null) "" else """{"jsonrpc":"2.0","id":${request.getLong("id")},"result":$result}"""
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).message("fixture")
                    .code(if (result == null) 202 else 200).header("Content-Type", "application/json")
                    .body(body.toResponseBody("application/json".toMediaType())).build()
            }.build())
        }
        fun tool(i: Int) = """{"name":"tool_$i","inputSchema":{"type":"object"}}"""
        fun reopen() = McpSettingsStore(context) { key }.snapshot()
        try {
            var before = store.save(listOf(server), owner, store.snapshot())
            val management = if (live) McpManagement(store) else fixture
            val counts = if (live) listOf(0) else listOf(64, 65, 89, 1025)
            for (count in counts) {
                if (!live) listing = (0 until count).joinToString(",", "{\"tools\":[", "]}") { tool(it) }
                methods.clear()
                val updated = management.refresh(before, server.id, owner)
                val catalog = updated.servers.single().catalog
                val names = catalog.map { it.name }
                if (live) check(names.size > 64) else {
                    check(methods == listOf("initialize", "notifications/initialized", "tools/list"))
                    check(names == (0 until count).map { "tool_$it" })
                }
                val restored = reopen().servers.single()
                check(restored.allowedTools == names.toSet() && restored.catalog.map { it.name } == names)
                check(restored.catalog.zip(catalog).all { (saved, fetched) -> saved.sameMetadata(fetched) })
                check(names.all(restored::eligible) && !restored.eligible(""))
                store.save(listOf(restored.withPolicy(disabledTools = names.toSet())), owner, updated)
                val off = reopen(); val disabled = off.servers.single()
                check(disabled.disabledTools == names.toSet() && names.none(disabled::eligible))
                store.save(listOf(disabled.withPolicy(disabledTools = setOf(names.last()))), owner, off)
                val oneOff = reopen(); val selective = oneOff.servers.single()
                check(selective.eligible(names.first()) && !selective.eligible(names.last()))
                before = store.save(listOf(selective.withPolicy(disabledTools = emptySet())), owner, oneOff)
                check(names.all(reopen().servers.single()::eligible))
                println("PASS ${args[1]} tools=${names.size} discovery, metadata, encrypted reopen, all/individual switches")
            }
            if (!live) {
                listing = """{"tools":[${tool(0)},${tool(0)}]}"""
                check(runCatching { fixture.refresh(before, server.id, owner) }.exceptionOrNull() is IllegalStateException)
                check(reopen().revision == before.revision)
                listing = """{"tools":[],"padding":"${"x".repeat(McpJson.Limit.CATALOG.bytes)}"}"""
                check(runCatching { fixture.refresh(before, server.id, owner) }.exceptionOrNull() is McpDataLimit)
                check(reopen().revision == before.revision)
                listing = """{"tools":[],"padding":[${"0,".repeat(McpJson.Limit.CATALOG.nodes)}0]}"""
                check(runCatching { fixture.refresh(before, server.id, owner) }.exceptionOrNull() is McpDataLimit)
                check(reopen().revision == before.revision && reopen().servers.single().catalog.size == counts.last())
                println("PASS duplicate, byte and node rejections retain previous directory")
            }
        } finally { store.clear(owner); owner.revoke() }
    }
}
