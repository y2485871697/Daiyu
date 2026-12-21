package app.daiyu.android.model.generation

import android.content.Context
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.net.Proxy
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.Buffer

/** Shared public metadata only. No provider, account, prompt or model enters the request. */
internal object MediaRegistryStore {
    private val store = RegistryCache()
    suspend fun cached(context: Context) = withContext(Dispatchers.IO) { store.cached(context.noBackupFilesDir) }
    suspend fun load(context: Context, force: Boolean = false) = withContext(Dispatchers.IO) { store.load(context.noBackupFilesDir, force) }
}

internal class RegistryCache(private val transport: Call.Factory? = null, private val now: () -> Long = System::currentTimeMillis) {
    private companion object {
        const val URL = "https://raw.githubusercontent.com/gokayfem/ComfyUI-fal-API/main/data/fal_registry.json"
        const val FORMAT = "Daiyu/FalRegistry/1"
        const val MAX_BYTES = 16 * 1024 * 1024
        const val DAY_MS = 24L * 60 * 60 * 1000
        const val UNAVAILABLE = "暂时无法获取媒体模型参数目录，且没有可用缓存，请检查网络或稍后重试"

    }

    private val client by lazy {
        OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .proxyAuthenticator(Authenticator.NONE)
            .authenticator(Authenticator.NONE)
            .cookieJar(CookieJar.NO_COOKIES)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    private data class Header(
        val version: String, // SHA-256 of the exact UTF-8 payload, independent of file time and size
        val size: Int,
        val checkedAt: Long,
        val etag: String,
        val modified: String,
    )

    private class Entry(val file: File, val header: Header, val index: MediaRegistryIndex)
    private class Download(val bytes: ByteArray?, val etag: String, val modified: String)
    private class Attempt(val file: File, val success: Boolean)
    private val mutex = Mutex()
    private var memory: Entry? = null
    @Volatile private var completed: Attempt? = null

    suspend fun cached(directory: File): MediaRegistryIndex? = withContext(Dispatchers.IO) {
        mutex.withLock {
            val file = File(directory, "fal_registry.bin")
            val cached = memory?.takeIf { it.file == file } ?: recover { read(file, null) }
            if (cached != null) memory = cached
            cached?.index
        }
    }

    suspend fun load(directory: File, force: Boolean = false): MediaRegistryIndex {
        // Snapshot before dispatch: overlapping callers share even a failed or forced refresh.
        val observed = completed
        return withContext(Dispatchers.IO) {
            val file = File(directory, "fal_registry.bin")
            mutex.withLock {
                ensureActive()
                val last = completed
                val cached = memory?.takeIf { it.file == file }
                if (last !== observed && last?.file == file) {
                    if (force && !last.success) throw MediaLookupFailure(if (cached == null) UNAVAILABLE else "同步失败，仍使用本地参数")
                    return@withLock cached?.index ?: throw MediaLookupFailure(UNAVAILABLE)
                }
                val old = cached ?: recover { read(file, null) }
                ensureActive()
                memory = old
                if (!force && old != null && now() - old.header.checkedAt in 0L until DAY_MS) {
                    return@withLock old.index
                }
                val fresh = recover { refresh(file, old) }
                val result = fresh ?: old
                ensureActive()
                memory = result
                completed = Attempt(file, fresh != null)
                if (fresh == null && force) throw MediaLookupFailure(if (old == null) UNAVAILABLE else "同步失败，仍使用本地参数")
                result?.index ?: throw MediaLookupFailure(UNAVAILABLE)
            }
        }
    }

    private suspend inline fun <T> recover(block: () -> T): T? = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        null
    }

    private suspend fun refresh(file: File, old: Entry?): Entry {
        val reply = fetch(old?.header)
        val job = currentCoroutineContext()
        job.ensureActive()
        val bytes = reply.bytes
        val next = if (bytes == null) {
            // A 304 proves freshness only for the representation we actually requested.
            requireNotNull(old)
            val header = old.header.copy(
                checkedAt = now(),
                etag = reply.etag.ifEmpty { old.header.etag },
                modified = reply.modified.ifEmpty { old.header.modified },
            )
            Entry(file, header, old.index)
        } else {
            val version = digest(bytes)
            val index = if (old != null && version == old.header.version) old.index else parse(bytes)
            Entry(file, Header(version, bytes.size, now(), reply.etag, reply.modified), index)
        }
        job.ensureActive()
        // A full disk must not invalidate a verified in-memory result or truncate the old file.
        recover {
            val payload = bytes ?: file.inputStream().use { stream ->
                val input = DataInputStream(stream)
                val header = readHeader(input)
                require(header.version == next.header.version)
                readPayload(input, header)
            }
            publish(file, next.header, payload, job)
        }
        return next
    }

    private fun digest(bytes: ByteArray): String =
        Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes))

    private suspend fun parse(bytes: ByteArray): MediaRegistryIndex {
        val raw = bytes.decodeToString(throwOnInvalidSequence = true)
        currentCoroutineContext().ensureActive()
        return MediaRegistryIndex.parse(raw)
    }

    private suspend fun read(file: File, cached: Entry?): Entry? {
        if (!file.isFile) return null
        return file.inputStream().use { stream ->
            val input = DataInputStream(stream)
            val header = readHeader(input)
            require(stream.channel.size() - stream.channel.position() == header.size.toLong())
            // Compare the version from this open file, not a possibly stale stat of its path.
            val index = if (cached != null && cached.header.version == header.version) cached.index else {
                val bytes = readPayload(input, header)
                currentCoroutineContext().ensureActive()
                parse(bytes)
            }
            Entry(file, header, index)
        }
    }

    private fun readHeader(input: DataInputStream): Header = with(input) {
        require(readUTF() == FORMAT)
        val header = Header(readUTF(), readInt(), readLong(), readUTF(), readUTF())
        require(header.size in 1..MAX_BYTES && header.version.length == 44)
        require(header.etag == validator(header.etag) && header.modified == validator(header.modified))
        header
    }

    private fun readPayload(input: DataInputStream, header: Header): ByteArray {
        val bytes = ByteArray(header.size)
        input.readFully(bytes)
        require(input.read() == -1 && digest(bytes) == header.version)
        return bytes
    }

    private fun publish(file: File, header: Header, bytes: ByteArray, job: CoroutineContext) {
        val temp = File.createTempFile("fal_registry_", ".tmp", file.parentFile)
        try {
            temp.outputStream().use { stream ->
                with(DataOutputStream(stream)) {
                    writeUTF(FORMAT)
                    writeUTF(header.version)
                    writeInt(header.size)
                    writeLong(header.checkedAt)
                    writeUTF(header.etag)
                    writeUTF(header.modified)
                    for (offset in bytes.indices step 65536) {
                        job.ensureActive()
                        write(bytes, offset, minOf(65536, bytes.size - offset))
                    }
                    flush()
                }
                stream.fd.sync()
            }
            job.ensureActive()
            Files.move(temp.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            temp.delete()
        }
    }

    private fun validator(value: String?): String =
        value?.takeIf { it.length <= 1024 && it.all { c -> c in ' '..'~' } }.orEmpty()

    private suspend fun fetch(old: Header?): Download = suspendCancellableCoroutine { continuation ->
        val request = Request.Builder().url(URL)
            .header("Accept", "application/json")
            .header("Accept-Encoding", "identity")
        if (old != null) {
            if (old.etag.isNotEmpty()) request.header("If-None-Match", old.etag)
            if (old.modified.isNotEmpty()) request.header("If-Modified-Since", old.modified)
        }
        val call = (transport ?: client).newCall(request.build())
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)

            override fun onResponse(call: Call, response: Response) {
                val result = try {
                    response.use {
                        val etag = validator(it.header("ETag"))
                        val modified = validator(it.header("Last-Modified"))
                        val bytes = when (it.code) {
                            200 -> download(it, continuation.context)
                            304 -> {
                                require(old != null && (old.etag.isNotEmpty() || old.modified.isNotEmpty()))
                                require(etag.isEmpty() || old.etag.isEmpty() ||
                                    etag.removePrefix("W/") == old.etag.removePrefix("W/"))
                                null
                            }
                            else -> throw IOException()
                        }
                        Download(bytes, etag, modified)
                    }
                } catch (e: Exception) {
                    continuation.resumeWithException(e)
                    return
                }
                continuation.resume(result)
            }
        })
    }

    private fun download(response: Response, job: CoroutineContext): ByteArray {
        require(response.header("Content-Encoding", "identity").equals("identity", ignoreCase = true))
        require(response.header("Content-Range") == null)
        val body = requireNotNull(response.body)
        val length = body.contentLength()
        require(length == -1L || length in 1L..MAX_BYTES.toLong())
        val source = body.source()
        val buffer = Buffer()
        while (true) {
            job.ensureActive()
            val count = source.read(buffer, minOf(65536L, MAX_BYTES + 1L - buffer.size))
            if (count == -1L) break
            require(buffer.size <= MAX_BYTES)
        }
        require(buffer.size > 0 && (length == -1L || length == buffer.size))
        return buffer.readByteArray()
    }
}
