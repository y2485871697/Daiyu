package app.daiyu.android.ui.screens.settings

import android.content.Context
import android.util.JsonReader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPInputStream

/** Only the three data files can change outside an app update. The executable always comes from the APK. */
internal class FingerprintData(private val app: Context) {
    private val prefs by lazy { app.getSharedPreferences("fingerprint-data-v2", Context.MODE_PRIVATE) }
    private val root get() = File(app.noBackupFilesDir, "fingerprint-v2")
    private val revision by lazy { app.assets.open("fingerprint/source.txt").bufferedReader().use { it.readText().trim() } }
    private val current get() = "current-$revision"
    private val candidate get() = "pending-$revision"

    fun cached(): List<String> = listOfNotNull(prefs.getString(candidate, null), prefs.getString(current, null))
        .distinct().filter { it.matches(hash) && File(root, it).isDirectory }

    fun accepted(id: String) {
        if (prefs.getString(candidate, null) == id) prefs.edit().putString(current, id).remove(candidate).apply()
    }

    fun discard(id: String) {
        for (key in listOf(candidate, current)) if (prefs.getString(key, null) == id) prefs.edit().remove(key).apply()
    }

    fun open(id: String?, name: String): InputStream = if (id == null) {
        GZIPInputStream(app.assets.open("fingerprint/$name.fpdata"))
    } else File(File(root, id), name).inputStream().buffered()

    // Pin every visit. A downloaded snapshot becomes current only after the next visit decodes it successfully.
    fun refresh() {
        if (!busy.compareAndSet(false, true)) return
        scope.launch {
            try {
                val now = System.currentTimeMillis()
                if (now - prefs.getLong("checked-$revision", 0) in 0L until TimeUnit.HOURS.toMillis(6)) return@launch
                if (prefs.contains(candidate)) return@launch
                val request = Request.Builder().url("https://api.github.com/repos/Ikaleio/dubias/contents/data?ref=main").build()
                val listing = client.newCall(request).execute().use { response ->
                    check(response.isSuccessful)
                    val bytes = checkNotNull(response.body).source().peek()
                    check(!bytes.request(512L * 1024))
                    JSONArray(bytes.readUtf8())
                }
                val files = (0 until listing.length()).map { listing.getJSONObject(it) }.associateBy { it.getString("name") }
                val refs = names.map { name -> files.getValue(name).getString("sha").also { require(hash.matches(it)) } }
                val snapshot = digest(refs.joinToString(":").toByteArray())
                val bundled = app.assets.open("fingerprint/blobs.txt").bufferedReader().use { it.readLines() }
                if (refs != bundled && snapshot !in cached()) {
                    val dir = File(root, "pending")
                    dir.deleteRecursively(); check(dir.mkdirs())
                    val keep = cached().toSet()
                    root.listFiles()?.filter { it.name.matches(hash) && it.name !in keep }?.forEach { it.deleteRecursively() }
                    for ((i, name) in names.withIndex()) {
                        val target = File(dir, localNames[i])
                        if (refs[i] == bundled[i]) {
                            open(null, localNames[i]).use { input -> target.outputStream().use { input.copyTo(it) } }
                        } else {
                            val raw = File(dir, "download")
                            download(name, refs[i], files.getValue(name).getLong("size"), limits[i], raw)
                            if (i == 0) { projectBank(raw, target); raw.delete() } else check(raw.renameTo(target))
                        }
                    }
                    check(dir.renameTo(File(root, snapshot)))
                    prefs.edit().putString(candidate, snapshot).apply()
                }
                prefs.edit().putLong("checked-$revision", now).apply()
            } catch (_: Exception) {
                // Offline, changed while fetching, rate limited or incompatible: never replace a working set.
            } finally { busy.set(false) }
        }
    }

    private fun download(name: String, sha: String, size: Long, limit: Int, file: File) {
        require(size in 1L..limit.toLong())
        val request = Request.Builder().url("https://raw.githubusercontent.com/Ikaleio/dubias/main/data/$name").build()
        val digest = MessageDigest.getInstance("SHA-1") // Git blob identity from the same HTTPS directory listing
        digest.update("blob $size\u0000".toByteArray())
        client.newCall(request).execute().use { response ->
            check(response.isSuccessful)
            val input = checkNotNull(response.body).byteStream()
            file.outputStream().use { out ->
                val block = ByteArray(32768)
                var total = 0L
                while (true) {
                    val n = input.read(block)
                    if (n == -1) break
                    total += n; require(total <= size)
                    digest.update(block, 0, n); out.write(block, 0, n)
                }
                check(total == size && hex(digest.digest()) == sha)
            }
        }
    }

    // Stream past the large training matrices; the official ranker only consumes this projection.
    private fun projectBank(raw: File, out: File) {
        val bank = JSONObject()
        val models = JSONArray()
        JsonReader(raw.bufferedReader()).use { json ->
            json.beginObject()
            while (json.hasNext()) when (json.nextName()) {
                "built_at" -> bank.put("built_at", json.nextString())
                "models" -> {
                    json.beginArray()
                    while (json.hasNext()) {
                        val record = JSONObject(); json.beginObject()
                        while (json.hasNext()) when (val key = json.nextName()) {
                            "id", "display_name", "family", "family_name" -> record.put(key, json.nextString().also { require(it.length <= 256) })
                            "response_count" -> record.put(key, json.nextInt())
                            else -> json.skipValue()
                        }
                        json.endObject(); models.put(record); check(models.length() <= 1024)
                    }
                    json.endArray()
                }
                else -> json.skipValue()
            }
            json.endObject()
        }
        out.writeText(bank.put("models", models).toString())
    }

    private companion object {
        val names = listOf("unified_bank.json", "shared_detector.bin", "tokenizer_bank.json")
        val localNames = listOf("bank.json", "detector.bin", "tokens.json")
        val limits = listOf(64 shl 20, 32 shl 20, 512 shl 10)
        val busy = AtomicBoolean()
        val hash = Regex("[0-9a-f]{40}")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val client by lazy { OkHttpClient.Builder().followRedirects(false).retryOnConnectionFailure(false)
            .callTimeout(90, TimeUnit.SECONDS).build() }
        fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
        fun digest(bytes: ByteArray) = hex(MessageDigest.getInstance("SHA-256").digest(bytes)).take(40)
    }
}
