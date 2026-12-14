package app.daiyu.android.update

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

internal data class ReleaseApk(val url: HttpUrl, val size: Long, val sha256: String?,
    val repo: ReleaseRepo = ReleaseRepo.APP)

// Build the URL from the same repository as the checker, never from release text or html_url.
internal fun selectReleaseApk(json: JSONObject, tag: String, repo: ReleaseRepo = ReleaseRepo.APP): ReleaseApk? {
    val assets = json.optJSONArray("assets") ?: return null
    val main = if (repo == ReleaseRepo.SCREEN) {
        Regex("""daiyu-screen-release(?:-[0-9a-f]{7,40})?\.apk""", RegexOption.IGNORE_CASE)
    } else Regex("(?:代鱼|daiyu|app-release)(?:[-_.+][^/\\\\]*)?\\.apk", RegexOption.IGNORE_CASE)
    val excluded = Regex("虚拟屏|virtual|daiyu-screen-release|debug|unsigned|androidtest|synthetic|diagnostic|诊断|测试|(?:^|[-_.])test(?:[-_.]|$)", RegexOption.IGNORE_CASE)
    val candidates = buildList {
        for (i in 0 until assets.length()) {
            val asset = assets.optJSONObject(i) ?: continue
            val name = asset.opt("name") as? String ?: continue
            if (name.length !in 5..240 || name.any { it.isISOControl() } || !main.matches(name) ||
                (repo == ReleaseRepo.APP && excluded.containsMatchIn(name)) || asset.optString("state") != "uploaded") continue
            val size = asset.optLong("size", -1)
            if (size !in 1L..512L * 1024 * 1024) continue
            val digest = if (asset.isNull("digest")) null else {
                val text = asset.optString("digest")
                if (!Regex("sha256:[0-9a-fA-F]{64}").matches(text)) continue
                text.substringAfter(':').lowercase()
            }
            if (repo == ReleaseRepo.SCREEN && digest == null) continue
            val url = repo.web.toHttpUrl().newBuilder().addPathSegment("download")
                .addPathSegment(tag).addPathSegment(name).build()
            add(ReleaseApk(url, size, digest, repo))
        }
    }
    return candidates.singleOrNull()
}

private val assetHosts = setOf("release-assets.githubusercontent.com", "objects.githubusercontent.com",
    "github-releases.githubusercontent.com")
private val apkClient by lazy {
    OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(35, TimeUnit.SECONDS).callTimeout(20, TimeUnit.MINUTES).build()
}

internal class UpdateProblem(message: String) : IOException(message)

/** One user-initiated attempt. Only resume a partial file belonging to this same asset. */
internal class ApkTransfer(private val asset: ReleaseApk, private val calls: okhttp3.Call.Factory = apkClient) {
    @Volatile private var stopped = false
    @Volatile private var pending: okhttp3.Call? = null
    fun stop() { stopped = true; pending?.cancel() }
    private fun checkActive() { if (stopped) throw IOException("stopped") }

    fun download(file: File, onBytes: (Long) -> Unit) {
        val offset = file.length().takeIf { it in 1 until asset.size } ?: 0L
        var url = asset.url
        require(url.isHttps && url.host == "github.com" && url.port == 443 &&
            url.toString().startsWith("${asset.repo.web}/download/"))
        repeat(4) {
            val request = Request.Builder().url(url).header("Accept-Encoding", "identity")
                .header("User-Agent", "Daiyu-update-checker").apply {
                    if (offset > 0) header("Range", "bytes=$offset-")
                }.build()
            val call = calls.newCall(request)
            pending = call
            checkActive()
            call.execute().use { response ->
                if (response.isRedirect) {
                    val next = response.header("Location")?.let { url.resolve(it) }
                    if (next == null || !next.isHttps || next.port != 443 || next.host !in assetHosts ||
                        next.username.isNotEmpty() || next.password.isNotEmpty()) throw UpdateProblem("安装包地址无效")
                    url = next
                    return@repeat
                }
                val append = response.code == 206 && offset > 0 &&
                    response.header("Content-Range") == "bytes $offset-${asset.size - 1}/${asset.size}"
                if (!append && response.code != 200) throw UpdateProblem("无法获取安装包，请重试")
                val body = response.body ?: throw IOException()
                var count = if (append) offset else 0L
                if (body.contentLength() >= 0 && body.contentLength() != asset.size - count) throw UpdateProblem("安装包大小不符")
                onBytes(count)
                val buffer = ByteArray(64 * 1024)
                body.byteStream().use { input ->
                    java.io.FileOutputStream(file, append).use { output ->
                        var last = count
                        while (true) {
                            checkActive()
                            val read = input.read(buffer)
                            if (read < 0) break
                            checkActive()
                            count += read
                            if (count > asset.size) throw UpdateProblem("安装包大小不符")
                            output.write(buffer, 0, read)
                            if (count - last >= asset.size / 250) { onBytes(count); last = count }
                        }
                    }
                }
                if (count != asset.size) throw IOException("incomplete")
                checkActive()
                onBytes(count)
                return
            }
        }
        throw UpdateProblem("安装包跳转次数过多")
    }
}

internal fun verifyReleaseBytes(file: File, asset: ReleaseApk) {
    if (!file.isFile || file.length() != asset.size) throw UpdateProblem("安装包不完整，请重新下载")
    val expected = asset.sha256 ?: return
    val hash = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            hash.update(buffer, 0, n)
        }
    }
    if (hash.digest().joinToString("") { "%02x".format(it) } != expected) throw UpdateProblem("安装包校验失败，请重新下载")
}
