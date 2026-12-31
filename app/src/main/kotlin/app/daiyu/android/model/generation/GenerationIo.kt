package app.daiyu.android.model.generation

import java.io.ByteArrayOutputStream
import java.net.CookieHandler
import java.net.HttpURLConnection
import java.net.URL

/** 在父任务的工作线程上执行一次阻塞 IO。
 * 宿主负责持久记账、媒体校验与发布、下载 URL 授权及 SSRF/DNS 策略。
 * 输出和 CDN 请求排除凭据。
 */
class GenerationIo(
    internal val assets: GenerationAssets,
    private val attemptStore: GenerationAttemptStore,
    private val authorizeDownload: (String) -> Boolean,
    private val http: GenerationHttp = UrlConnectionGenerationHttp(),
    private val isCancelled: () -> Boolean = { false },
    /** Allocate a fresh handle for every parent-owned run; never reset/reuse a cancelled handle. */
    val cancellation: GenerationCancellation = GenerationCancellation(),
    private val requestAllowed: () -> Boolean = { true },
) {
    internal fun submit(plan: GenerationRequestPlan, parse: (GenerationHttpResponse) -> Submission): Submission {
        if (cancelled()) return Submission.NotExecuted(GenerationFailure.CANCELLED)
        if (!requestAllowed()) return Submission.NotExecuted(GenerationFailure.CONFIGURATION_PAUSED)
        // Construct every request byte/header before accounting and before any network operation.
        var request = GenerationHttpRequest("POST", plan.endpoint, headers(plan) +
            ("Content-Type" to plan.contentType), plan.body, plan.responseLimit)
        val reservation = try { attemptStore.reserve(plan.attempt) } catch (_: Exception) {
            return Submission.NotExecuted(GenerationFailure.STORE_UNAVAILABLE)
        }
        when (reservation) {
            is GenerationReservation.Existing -> {
                if (reservation.fingerprint != plan.fingerprint)
                    return Submission.NotExecuted(GenerationFailure.IDENTITY_CONFLICT)
                return reservation.submission ?: Submission.Unknown(GenerationFailure.ALREADY_ATTEMPTED)
            }
            GenerationReservation.Started -> Unit
        }
        // Once reserved, cancellation is ambiguous and must never reopen this identity for POST.
        val result = if (cancelled()) Submission.Unknown(GenerationFailure.CANCELLED)
        else if (!requestAllowed()) Submission.Unknown(GenerationFailure.CONFIGURATION_PAUSED) else {
            try {
                // All uploads share the durable reservation. An ambiguous upload never restarts.
                val refs = mutableListOf<String>()
                for (upload in plan.uploads) {
                    check(!cancelled() && requestAllowed())
                    val receipt = http.execute(upload, cancellation)
                    require(receipt.statusCode in 200..299 && receipt.statusCode != 206 && receipt.bytes.size <= upload.maxResponseBytes)
                    val row = app.daiyu.android.model.MessagesRequest.jsonObject(receipt.bytes.toString(Charsets.UTF_8), 32, true)
                    require(row.opt("code") == 0)
                    refs.add(StVideoApi.checkedId(row.getJSONObject("data").opt("ref")))
                }
                if (refs.isNotEmpty()) {
                    val resolved = org.json.JSONObject(plan.body.toString(Charsets.UTF_8)).put("images", org.json.JSONArray(refs))
                    request = GenerationHttpRequest("POST", plan.endpoint, request.headers, resolved.toString().toByteArray(), plan.responseLimit)
                    check(!cancelled() && requestAllowed())
                }
                val response = http.execute(request, cancellation)
                when {
                    cancelled() -> Submission.Unknown(GenerationFailure.CANCELLED)
                    response.statusCode !in 200..299 -> Submission.Unknown(GenerationFailure.HTTP, response.statusCode)
                    response.bytes.isEmpty() -> Submission.Unknown(GenerationFailure.EMPTY_RESPONSE)
                    response.bytes.size > request.maxResponseBytes -> Submission.Unknown(GenerationFailure.PROTOCOL)
                    else -> try {
                        if (refs.isNotEmpty()) require(app.daiyu.android.model.MessagesRequest.jsonObject(
                            response.bytes.toString(Charsets.UTF_8), 32, true).opt("id") !in refs)
                        parse(response)
                    } catch (_: Exception) { Submission.Unknown(GenerationFailure.PROTOCOL) }
                }
            } catch (failure: Exception) {
                Submission.Unknown(transportFailure(failure))
            }
        }
        // A failed outcome write must not erase a successful/partial result. The durable reservation
        // remains a tombstone; a later invocation sees Unknown, NEVER another POST.
        try { attemptStore.finish(plan.attempt, result) } catch (_: Exception) { /* keep known result */ }
        return result
    }

    /** One GET of this exact frozen task URL. Repeating this method is read-only, never resubmission. */
    internal fun poll(
        plan: GenerationRequestPlan,
        handle: GenerationHandle,
        parse: (GenerationHttpResponse) -> Submission,
    ): Submission {
        if (!matches(plan, handle)) return Submission.NotExecuted(GenerationFailure.INVALID_REQUEST)
        if (!requestAllowed()) return Submission.Unknown(GenerationFailure.CONFIGURATION_PAUSED, handle = handle)
        if (cancelled()) return Submission.Unknown(GenerationFailure.CANCELLED, handle = handle)
        val result = try {
            var response: GenerationHttpResponse? = null
            for (url in plan.pollUrls(handle.taskId)) {
                if (!requestAllowed()) return Submission.Unknown(GenerationFailure.CONFIGURATION_PAUSED, handle = handle)
                if (cancelled()) return Submission.Unknown(GenerationFailure.CANCELLED, handle = handle)
                try {
                    response = http.execute(GenerationHttpRequest("GET", url, headers(plan), null,
                        plan.responseLimit), cancellation)
                    if (response.statusCode in 200..299 || response.statusCode in setOf(401, 402, 403)) break
                } catch (failure: Exception) {
                    if (cancelled()) throw failure
                }
            }
            val received = response ?: return Submission.Unknown(GenerationFailure.TRANSPORT, handle = handle)
            when {
                cancelled() -> Submission.Unknown(GenerationFailure.CANCELLED, handle = handle)
                received.statusCode !in 200..299 -> Submission.Unknown(GenerationFailure.HTTP, received.statusCode, handle)
                received.bytes.isEmpty() -> Submission.Unknown(GenerationFailure.EMPTY_RESPONSE, handle = handle)
                received.bytes.size > plan.responseLimit -> Submission.Unknown(GenerationFailure.PROTOCOL, handle = handle)
                else -> try {
                    when (val parsed = parse(received)) {
                        is Submission.Unknown -> parsed.copy(handle = handle)
                        else -> parsed
                    }
                } catch (_: Exception) { Submission.Unknown(GenerationFailure.PROTOCOL, handle = handle) }
            }
        } catch (failure: Exception) { Submission.Unknown(transportFailure(failure), handle = handle) }
        // Transient read failures do not overwrite a known pending handle in durable storage.
        if (result is Submission.Completed || result is Submission.Pending ||
            (result is Submission.Unknown && result.reason == GenerationFailure.REMOTE_FAILED)) {
            try { attemptStore.finish(plan.attempt, result) } catch (_: Exception) { /* no resubmit */ }
        }
        return result
    }

    internal fun content(plan: GenerationRequestPlan, handle: GenerationHandle,
        parse: (GenerationHttpResponse) -> Submission): Submission {
        if (!requestAllowed()) return Submission.Unknown(GenerationFailure.CONFIGURATION_PAUSED, handle = handle)
        if (!matches(plan, handle) || !authorizeDownload(handle.contentUrl))
            return Submission.Unknown(GenerationFailure.DOWNLOAD_DENIED, handle = handle)
        if (cancelled()) return Submission.Unknown(GenerationFailure.CANCELLED, handle = handle)
        val result = try {
            val limit = if (plan.stationModel == null) plan.responseLimit else GenerationRequestPlan.MAX_VIDEO_BYTES
            val response = http.execute(GenerationHttpRequest("GET", handle.contentUrl, headers(plan), null,
                limit), cancellation)
            when {
                cancelled() -> Submission.Unknown(GenerationFailure.CANCELLED, handle = handle)
                response.statusCode !in 200..299 -> Submission.Unknown(GenerationFailure.HTTP, response.statusCode, handle)
                response.bytes.size > limit -> Submission.Unknown(GenerationFailure.PROTOCOL, handle = handle)
                else -> parse(response)
            }
        } catch (failure: Exception) { Submission.Unknown(transportFailure(failure), handle = handle) }
        if (result is Submission.Completed) try { attemptStore.finish(plan.attempt, result) } catch (_: Exception) { }
        return result
    }

    /** Explicit read/asset operation; errors retain the original output in the caller's Completed. */
    fun downloadAndCommit(plan: GenerationRequestPlan, output: GenerationOutput): GenerationAssetResult {
        if (output.index < 0 || output.source == null || output.failure != null)
            return GenerationAssetResult.Failed(GenerationFailure.INVALID_REQUEST)
        if (cancelled()) return GenerationAssetResult.Failed(GenerationFailure.CANCELLED)
        if (!requestAllowed()) return GenerationAssetResult.Failed(GenerationFailure.CONFIGURATION_PAUSED)
        val limit = if (plan.kind == GenerationKind.IMAGE) GenerationRequestPlan.MAX_IMAGE_BYTES
            else GenerationRequestPlan.MAX_VIDEO_BYTES
        val bytes: ByteArray
        val declared: String
        when (val source = output.source) {
            is GenerationSource.Inline -> { bytes = source.bytes; declared = source.mimeType }
            is GenerationSource.Remote -> {
                try {
                    // Parent authorization applies even to the fixed authenticated video URL.
                    if (!authorizeDownload(source.url)) {
                        return GenerationAssetResult.Failed(GenerationFailure.DOWNLOAD_DENIED)
                    }
                    GenerationRequestPlan.checkedDownload(source.url)
                    if (source.authenticated) {
                        // Only a generated /videos/{id}/content URL can receive the bearer token.
                        require(plan.protocol.isVideo)
                        val id = source.url.substringBeforeLast("/content").substringAfterLast('/')
                        require(validTaskId(id) && source.url == plan.taskUrls(id).second)
                    }
                } catch (_: Exception) { return GenerationAssetResult.Failed(GenerationFailure.DOWNLOAD_DENIED) }
                if (!requestAllowed()) return GenerationAssetResult.Failed(GenerationFailure.CONFIGURATION_PAUSED)
                val response = try {
                    http.execute(GenerationHttpRequest("GET", source.url,
                        if (source.authenticated) headers(plan) + ("Accept" to "video/*, application/octet-stream")
                        else emptyMap(), null, limit), cancellation)
                } catch (failure: Exception) { return GenerationAssetResult.Failed(transportFailure(failure)) }
                if (cancelled()) return GenerationAssetResult.Failed(GenerationFailure.CANCELLED)
                if (response.statusCode !in 200..299) return GenerationAssetResult.Failed(GenerationFailure.HTTP)
                bytes = response.bytes
                declared = response.mimeType.substringBefore(';').trim()
            }
        }
        if (cancelled()) return GenerationAssetResult.Failed(GenerationFailure.CANCELLED)
        if (bytes.isEmpty() || bytes.size > limit) return GenerationAssetResult.Failed(GenerationFailure.INVALID_MEDIA)
        return try {
            val info = assets.inspect(plan.kind, bytes.copyOf(), declared)
            require(if (plan.kind == GenerationKind.IMAGE)
                info.mimeType in setOf("image/png", "image/jpeg", "image/webp") && info.width > 0 && info.height > 0
            else info.mimeType in setOf("video/mp4", "video/webm"))
            if (cancelled()) GenerationAssetResult.Failed(GenerationFailure.CANCELLED)
            else GenerationAssetResult.Committed(assets.commit(plan.identity, output.index, plan.kind, bytes, info))
        } catch (_: Exception) { GenerationAssetResult.Failed(GenerationFailure.ASSET_REJECTED) }
    }

    internal fun batch(
        requests: List<GenerationRequest>,
        accepts: (GenerationProtocol) -> Boolean,
        submit: (GenerationRequestPlan) -> Submission,
    ): List<GenerationBatchItem> {
        val snapshot = requests.toList()
        if (snapshot.isEmpty()) return emptyList()
        if (snapshot.size > GenerationRequestPlan.MAX_BATCH || snapshot.map { it.identity }.toSet().size != snapshot.size)
            return snapshot.map { GenerationBatchItem(it.identity, Submission.NotExecuted(GenerationFailure.INVALID_BATCH)) }
        val plans = try {
            snapshot.map {
                if (!accepts(it.protocol)) throw GenerationPreflightException(GenerationFailure.INVALID_REQUEST)
                GenerationRequestPlan.prepare(it, assets)
            }
        } catch (failure: GenerationPreflightException) {
            // No valid sibling is sent if ANY item fails preflight.
            return snapshot.map { GenerationBatchItem(it.identity, Submission.NotExecuted(failure.failure)) }
        }
        return submitPlans(plans, submit)
    }

    internal fun submitPlans(plans: List<GenerationRequestPlan>, submit: (GenerationRequestPlan) -> Submission): List<GenerationBatchItem> {
        val parallelism = plans.maxOfOrNull { it.concurrency } ?: 1
        if (parallelism == 1 || plans.size <= 1) return plans.map { GenerationBatchItem(it.identity, submit(it)) }
        val pool = java.util.concurrent.Executors.newFixedThreadPool(minOf(parallelism, plans.size))
        var interrupted = false
        try {
            val results = plans.map { plan -> pool.submit(java.util.concurrent.Callable { GenerationBatchItem(plan.identity, submit(plan)) }) }
            return results.mapIndexed { index, future ->
                try { future.get() } catch (_: InterruptedException) {
                    interrupted = true
                    cancellation.cancel()
                    GenerationBatchItem(plans[index].identity, Submission.Unknown(GenerationFailure.CANCELLED))
                } catch (_: Exception) {
                    GenerationBatchItem(plans[index].identity, Submission.Unknown(if (cancelled()) GenerationFailure.CANCELLED else GenerationFailure.TRANSPORT))
                }
            }
        } finally {
            pool.shutdown()
            while (!pool.isTerminated) {
                try { pool.awaitTermination(1, java.util.concurrent.TimeUnit.SECONDS) }
                catch (_: InterruptedException) { interrupted = true; cancellation.cancel() }
            }
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    private fun cancelled(): Boolean = cancellation.isCancellationRequested ||
        Thread.currentThread().isInterrupted || try { isCancelled() } catch (_: Exception) { true }
    private fun transportFailure(failure: Exception): GenerationFailure =
        if (failure is GenerationCancelledException || cancelled()) GenerationFailure.CANCELLED
        else GenerationFailure.TRANSPORT
    private fun headers(plan: GenerationRequestPlan): Map<String, String> = plan.requestHeaders
    private fun matches(plan: GenerationRequestPlan, handle: GenerationHandle): Boolean =
        plan.protocol.isVideo && plan.identity == handle.identity &&
            plan.fingerprint == handle.planFingerprint && validTaskId(handle.taskId) &&
            (plan.stationModel == null || runCatching { StVideoApi.checkedId(handle.taskId) }.isSuccess) &&
            plan.taskUrls(handle.taskId) == (handle.pollUrl to handle.contentUrl)

    internal companion object {
        fun validTaskId(value: String): Boolean = value.matches(Regex("[A-Za-z0-9_-]{1,256}"))
    }
}

/** 使用固定长度流发送，防止 HttpURLConnection 因重定向或认证重放 POST。
 * 禁用重定向、Cookie、缓存、端点回退和重试；使用期间宿主不得安装进程级 CookieHandler。
 */
class UrlConnectionGenerationHttp(
    private val connect: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
) : GenerationHttp {
    override fun execute(request: GenerationHttpRequest): GenerationHttpResponse =
        execute(request, GenerationCancellation())

    override fun execute(
        request: GenerationHttpRequest,
        cancellation: GenerationCancellation,
    ): GenerationHttpResponse {
        // Begin before connection creation: cancellation cannot claim a delayed factory has exited.
        val execution = cancellation.begin()
        try {
            cancellation.throwIfCancelled()
            require(request.method == "POST" || request.method == "GET")
            require(request.maxResponseBytes > 0)
            GenerationRequestPlan.checkedDownload(request.url)
            check(CookieHandler.getDefault() == null) { "Generation requires isolated cookies" }
            val connection = connect(URL(request.url))
            // Register before any operation that can connect/write/read; late registration aborts.
            execution.register(connection)
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = 30_000
            connection.readTimeout = 120_000
            connection.requestMethod = request.method
            request.headers.forEach { (key, value) -> connection.setRequestProperty(key, value) }
            if (request.method == "POST") {
                val body = requireNotNull(request.body)
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(body.size)
                cancellation.throwIfCancelled()
                val output = connection.outputStream
                execution.register(output)
                try {
                    cancellation.throwIfCancelled()
                    output.write(body)
                } finally { execution.release(output) }
            } else require(request.body == null)
            cancellation.throwIfCancelled()
            val status = connection.responseCode
            cancellation.throwIfCancelled()
            if (status !in 200..299) {
                try {
                    connection.errorStream?.let { error ->
                        execution.register(error)
                        execution.release(error)
                    }
                } catch (failure: Exception) {
                    // Preserve the HTTP status on error-body failures, but never hide cancellation.
                    if (failure is GenerationCancelledException) throw failure
                }
                cancellation.throwIfCancelled()
                return GenerationHttpResponse(status, byteArrayOf())
            }
            require(connection.contentLengthLong <= request.maxResponseBytes)
            cancellation.throwIfCancelled()
            val input = connection.inputStream
            execution.register(input)
            val bytes = try {
                ByteArrayOutputStream().use { out ->
                    val buffer = ByteArray(8192)
                    while (true) {
                        cancellation.throwIfCancelled()
                        val count = input.read(buffer)
                        if (count < 0) break
                        require(out.size().toLong() + count <= request.maxResponseBytes)
                        out.write(buffer, 0, count)
                    }
                    out.toByteArray()
                }
            } finally { execution.release(input) }
            cancellation.throwIfCancelled()
            return GenerationHttpResponse(status, bytes, connection.contentType.orEmpty())
        } finally {
            execution.finish()
        }
    }
}
