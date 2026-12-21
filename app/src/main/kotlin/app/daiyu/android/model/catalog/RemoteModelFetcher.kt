package app.daiyu.android.model.catalog

import app.daiyu.android.domain.ArkAgentPlanEndpoint
import app.daiyu.android.domain.providerBaseUri
import app.daiyu.android.model.ProviderHttpConnection
import app.daiyu.android.model.LegacyModelConnection
import app.daiyu.android.model.ModelHttpConnection
import app.daiyu.android.model.setMessagesCredential
import app.daiyu.android.model.ProviderHeaders
import app.daiyu.android.model.ProviderProtocol
import app.daiyu.android.model.ProviderRequestOptions
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URISyntaxException
import java.net.UnknownHostException
import java.util.concurrent.CancellationException
import javax.net.ssl.SSLException

/** Wire formats supported by the model catalogue endpoint. */
enum class RemoteModelProtocol {
    /** OpenAI and OpenAI-compatible services (`data[].id`). */
    OPENAI,
    /** Alias for services implementing the OpenAI models resource. */
    OPENAI_COMPATIBLE,
    /** Anthropic's models resource (`data[].id`, with display_name). */
    ANTHROPIC,
    /** Google Generative Language models resource (`models[].name`). */
    GEMINI,
    /** Alias for Google's Generative Language API. */
    GOOGLE
}

data class RemoteModel(
    val id: String,
    val displayName: String = id,
    val ownedBy: String? = null,
    val output: CatalogOutput? = null,
    val mediaInputs: CatalogMediaInputs? = null,
)

data class RemoteModelRequest(
    val baseUrl: String,
    val apiKey: String,
    val protocol: RemoteModelProtocol,
    /** Optional path relative to baseUrl. An empty value selects the protocol default. */
    val modelsPath: String = "",
    val timeoutMillis: Int = RemoteModelFetcher.DEFAULT_TIMEOUT_MILLIS,
    val anthropicVersion: String? = null,
    val customHeaders: ProviderHeaders = ProviderHeaders.EMPTY,
    val oauth: app.daiyu.android.model.oauth.CodexAuth? = null,
) {
    override fun toString(): String = "RemoteModelRequest(protocol=$protocol, apiKey=<redacted>)"
}

enum class RemoteModelFailure {
    INVALID_ENDPOINT,
    AUTHENTICATION,
    PERMISSION,
    ENDPOINT,
    RATE_LIMIT,
    SERVER,
    REDIRECT,
    TIMEOUT,
    NETWORK,
    TLS,
    PROTOCOL,
    REQUEST,
    CANCELLED
}

/** 获取失败只保留已收到的 HTTP 状态，排除响应正文、URL、外部 JSON 及传输异常链。 */
class RemoteModelException(
    val failure: RemoteModelFailure,
    val statusCode: Int? = null,
    cause: Throwable? = null
) : IOException(failure.name, cause) {
    val kind: RemoteModelFailure get() = failure
    val error: RemoteModelFailure get() = failure
}

typealias RemoteModelError = RemoteModelFailure

/** 获取远程模型目录：空响应返回空目录，传输或协议错误直接失败。 */
class RemoteModelFetcher(
    private val connect: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection }
) {

    fun fetch(request: RemoteModelRequest): List<RemoteModel> = fetch(request, isCancelled = { false })

    fun fetch(
        baseUrl: String,
        apiKey: String,
        protocol: RemoteModelProtocol,
        modelsPath: String = "",
        timeoutMillis: Int = DEFAULT_TIMEOUT_MILLIS,
        isCancelled: () -> Boolean = { false }
    ): List<RemoteModel> = execute(
        RemoteModelRequest(baseUrl, apiKey, protocol, modelsPath, timeoutMillis), isCancelled
    ) { body -> parseModels(body, protocol) }

    /** Pure transport/parser seam: facts from an injected connection are NOT runtime evidence. */
    internal fun fetchOpenRouterVideoFacts(
        request: RemoteModelRequest,
        exactModel: String,
        isCancelled: () -> Boolean = { false },
    ): OpenRouterVideoModelFacts {
        if (request.protocol != RemoteModelProtocol.OPENAI ||
            remoteModelsEndpoint(request.baseUrl, request.protocol, request.modelsPath) != OPENROUTER_MODELS_ENDPOINT) {
            throw RemoteModelException(RemoteModelFailure.INVALID_ENDPOINT)
        }
        return execute(request, isCancelled) { body ->
            parseOpenRouterVideoFacts(body, OPENROUTER_MODELS_ENDPOINT, exactModel)
        }
    }

    /** This public source never receives Provider credentials, headers, or overrides. */
    internal fun fetchArkPlanCatalog(
        protocol: ProviderProtocol,
        isCancelled: () -> Boolean,
        timeoutMillis: Int = DEFAULT_TIMEOUT_MILLIS,
    ): List<RemoteModel> {
        checkCancelled(isCancelled)
        var connection: HttpURLConnection? = null
        try {
            connection = connect(URL(ArkPlanPublicCatalog.SOURCE))
            connection.instanceFollowRedirects = false
            connection.connectTimeout = timeoutMillis
            connection.readTimeout = timeoutMillis
            connection.requestMethod = "GET"
            connection.setRequestProperty("Accept", "text/markdown")
            checkCancelled(isCancelled)
            val status = connection.responseCode
            checkCancelled(isCancelled)
            if (status != 200) {
                val failure = if (status in 300..399) RemoteModelFailure.REDIRECT else statusFailure(status)
                throw RemoteModelException(failure, status)
            }
            val body = readBody(connection.inputStream, isCancelled, MAX_PLAN_DOC_BYTES)
            checkCancelled(isCancelled)
            return ArkPlanPublicCatalog.parse(body, protocol).also { checkCancelled(isCancelled) }
        } finally {
            try { connection?.disconnect() } catch (_: Exception) { /* preserve read outcome */ }
        }
    }

    /** The Plan catalog can reject a valid Plan key. An empty request on the actual route
     * reaches model validation only after authentication; there is no model, input or inference. */
    internal fun testArkPlan(request: RemoteModelRequest, endpoint: String, isCancelled: () -> Boolean): ModelConnectionResult {
        val messages = ArkAgentPlanEndpoint.MESSAGES_PREFIX
        val openAi = ArkAgentPlanEndpoint.OPENAI_BASE_PATH
        val paths = when (request.protocol) {
            RemoteModelProtocol.ANTHROPIC -> arrayOf("$messages/messages")
            RemoteModelProtocol.OPENAI -> arrayOf("$openAi/responses", "$openAi/chat/completions")
            else -> emptyArray()
        }
        if (request.oauth != null || !ArkAgentPlanEndpoint.matches(parseCatalogBase(endpoint), *paths)) {
            throw RemoteModelException(RemoteModelFailure.INVALID_ENDPOINT)
        }
        return execute(request, isCancelled, arkProbeEndpoint = endpoint) { body ->
            val error = try { JSONObject(body).optJSONObject("error") } catch (_: JSONException) { null }
            if (error == null || error.opt("code") != "MissingParameter" ||
                (error.opt("param") != "model" && (error.opt("message") as? String)?.contains("missing `model` parameter") != true)) {
                throw RemoteModelException(RemoteModelFailure.REQUEST, 400)
            }
            ModelConnectionResult.ArkPlanAuthenticated
        }
    }

    private fun <T> execute(
        request: RemoteModelRequest,
        isCancelled: () -> Boolean,
        arkProbeEndpoint: String? = null,
        parse: (String) -> T,
    ): T {
        val (baseUrl, apiKey, protocol, modelsPath, timeoutMillis) = request
        val endpoint = arkProbeEndpoint ?: try {
            if (request.oauth != null) {
                require(protocol == RemoteModelProtocol.OPENAI && modelsPath.isEmpty())
                app.daiyu.android.model.oauth.CodexOAuthProtocol.requireEndpoint(baseUrl, "/responses")
                "$baseUrl/models?client_version=${app.daiyu.android.model.oauth.CodexOAuthProtocol.CLIENT_VERSION}&limit=100"
            } else remoteModelsEndpoint(baseUrl, protocol, modelsPath)
        } catch (_: IllegalArgumentException) {
            throw RemoteModelException(RemoteModelFailure.INVALID_ENDPOINT)
        }
        // Empty credentials are allowed for local/public catalogues; authenticated services
        // classify their response (normally 401) rather than being skipped client-side.
        if (apiKey.any { it == '\r' || it == '\n' }) {
            throw RemoteModelException(RemoteModelFailure.AUTHENTICATION)
        }
        if (timeoutMillis !in 1..MAX_TIMEOUT_MILLIS) {
            throw RemoteModelException(RemoteModelFailure.INVALID_ENDPOINT)
        }
        try {
            ProviderRequestOptions(anthropicVersion = request.anthropicVersion).validate(
                if (protocol == RemoteModelProtocol.ANTHROPIC) ProviderProtocol.MESSAGES else ProviderProtocol.RESPONSES)
        } catch (_: IllegalArgumentException) {
            throw RemoteModelException(RemoteModelFailure.REQUEST)
        }
        checkCancelled(isCancelled)

        val oauthHeaders = try { request.oauth?.let { app.daiyu.android.model.oauth.CodexOAuthRuntime.headers(it) } }
        catch (cancelled: java.util.concurrent.CancellationException) { throw cancelled }
        catch (_: Exception) { throw RemoteModelException(RemoteModelFailure.AUTHENTICATION) }
        checkCancelled(isCancelled)
        var connection: ModelHttpConnection? = null
        var configuringRequest = true
        try {
            val url = URL(endpoint)
            connection = if (url.protocol == "http") ProviderHttpConnection(url, baseUrl)
                else LegacyModelConnection(connect(url))
            // Never let the platform follow a Location header with the bearer credential.
            connection.instanceFollowRedirects = false
            connection.connectTimeout = timeoutMillis
            connection.readTimeout = timeoutMillis
            connection.requestMethod = if (arkProbeEndpoint == null) "GET" else "POST"
            request.customHeaders.applyTo(connection)
            connection.setRequestProperty("Accept", "application/json")
            if (apiKey.isNotEmpty()) when (protocol) {
                RemoteModelProtocol.ANTHROPIC -> {
                    setMessagesCredential(URI(endpoint), apiKey, connection::setRequestProperty)
                    connection.setRequestProperty("anthropic-version", request.anthropicVersion ?: ANTHROPIC_VERSION)
                }
                RemoteModelProtocol.GEMINI, RemoteModelProtocol.GOOGLE ->
                    connection.setRequestProperty("x-goog-api-key", apiKey)
                else -> connection.setRequestProperty("Authorization", "Bearer $apiKey")
            } else if (protocol == RemoteModelProtocol.ANTHROPIC) {
                // The version header is part of Anthropic's protocol even for a public test server.
                connection.setRequestProperty("anthropic-version", request.anthropicVersion ?: ANTHROPIC_VERSION)
            }
            oauthHeaders?.forEach { (key, value) -> connection.setRequestProperty(key, value) }
            if (arkProbeEndpoint != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
            }
            configuringRequest = false
            checkCancelled(isCancelled)
            if (arkProbeEndpoint != null) connection.send(2) { it.write("{}".toByteArray(Charsets.UTF_8)) }
            checkCancelled(isCancelled)
            val status = connection.responseCode()
            checkCancelled(isCancelled)
            if (arkProbeEndpoint != null && status == 400) {
                val body = connection.errorStream?.let { readBody(it, isCancelled, MAX_PROBE_BODY_BYTES) }.orEmpty()
                checkCancelled(isCancelled)
                val result = parse(body)
                checkCancelled(isCancelled)
                return result
            }
            if (status !in 200..299) {
                // Do not read untrusted error bodies, but release any error stream already supplied.
                try { connection.errorStream?.close() } catch (_: Exception) { /* preserve status */ }
                val failure = if (status in 300..399) RemoteModelFailure.REDIRECT else statusFailure(status)
                throw RemoteModelException(failure, status)
            }
            if (arkProbeEndpoint != null) throw RemoteModelException(RemoteModelFailure.PROTOCOL, status)
            val body = readBody(connection.inputStream, isCancelled, MAX_BODY_BYTES)
            checkCancelled(isCancelled)
            val models = parse(body)
            checkCancelled(isCancelled)
            if (request.oauth == null && modelsPath.isEmpty() && baseUrl.startsWith("https://") &&
                protocol in setOf(RemoteModelProtocol.OPENAI, RemoteModelProtocol.OPENAI_COMPATIBLE)) {
                app.daiyu.android.model.generation.MediaServiceFields.observed(baseUrl,apiKey,body)
            }
            checkCancelled(isCancelled)
            return models
        } catch (_: CancellationException) {
            throw CancellationException()
        } catch (_: InterruptedException) {
            throw InterruptedException()
        } catch (failure: RemoteModelException) {
            checkCancelled(isCancelled)
            // use() may have attached an external close failure as a suppressed exception.
            throw RemoteModelException(failure.failure, failure.statusCode)
        } catch (_: java.net.SocketTimeoutException) {
            checkCancelled(isCancelled)
            throw RemoteModelException(RemoteModelFailure.TIMEOUT)
        } catch (_: SSLException) {
            checkCancelled(isCancelled)
            throw RemoteModelException(RemoteModelFailure.TLS)
        } catch (_: java.io.InterruptedIOException) {
            checkCancelled(isCancelled)
            throw RemoteModelException(RemoteModelFailure.TIMEOUT)
        } catch (_: UnknownHostException) {
            checkCancelled(isCancelled)
            throw RemoteModelException(RemoteModelFailure.NETWORK)
        } catch (_: IOException) {
            checkCancelled(isCancelled)
            throw RemoteModelException(RemoteModelFailure.NETWORK)
        } catch (failure: RuntimeException) {
            // URLConnection configuration can reject a header/value, an already-connected
            // instance, or a security policy. Only sanitize these expected setup failures:
            // arbitrary runtime bugs (including those from later I/O) must remain visible.
            if (!configuringRequest || (failure !is IllegalArgumentException &&
                    failure !is IllegalStateException && failure !is SecurityException)) {
                throw failure
            }
            throw RemoteModelException(RemoteModelFailure.REQUEST)
        } finally {
            try { connection?.disconnect() } catch (_: Exception) { /* cleanup cannot mask result */ }
        }
    }

    /** 通过标志检查取消，等待阻塞 IO 返回或超时后断开连接。
     * 取消优先于传输、HTTP 和协议错误；校验、请求配置及程序错误仍原样抛出。
     */
    fun fetch(
        request: RemoteModelRequest,
        isCancelled: () -> Boolean
    ): List<RemoteModel> = execute(request, isCancelled) { body -> parseModels(body, request.protocol) }

    private fun checkCancelled(isCancelled: () -> Boolean) {
        if (Thread.currentThread().isInterrupted || isCancelled()) throw InterruptedException()
    }

    private fun readBody(stream: InputStream, isCancelled: () -> Boolean, maxBytes: Int): String {
        val bytes = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var total = 0
        stream.use { input ->
            while (true) {
                checkCancelled(isCancelled)
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                if (total > maxBytes) throw RemoteModelException(RemoteModelFailure.PROTOCOL)
                bytes.write(buffer, 0, count)
            }
        }
        return bytes.toString(Charsets.UTF_8.name())
    }

    private fun parseModels(body: String, protocol: RemoteModelProtocol): List<RemoteModel> {
        try {
            val root = JSONObject(body)
            // Pagination is not implemented: never present a partial page as a complete catalogue.
            val hasMore = root.opt("has_more")
            if (hasMore != null && hasMore !== JSONObject.NULL && hasMore != false) {
                throw RemoteModelException(RemoteModelFailure.PROTOCOL)
            }
            val nextPage = root.opt("nextPageToken")
            if (nextPage != null && nextPage !== JSONObject.NULL && nextPage != "") {
                throw RemoteModelException(RemoteModelFailure.PROTOCOL)
            }
            val values = when (protocol) {
                RemoteModelProtocol.GEMINI, RemoteModelProtocol.GOOGLE -> root.getJSONArray("models")
                else -> root.optJSONArray("data") ?: root.getJSONArray("models")
            }
            val result = ArrayList<RemoteModel>(values.length())
            val seen = LinkedHashSet<String>()
            for (index in 0 until values.length()) {
                val item = values.optJSONObject(index) ?: continue
                val idValue = when (protocol) {
                    RemoteModelProtocol.GEMINI, RemoteModelProtocol.GOOGLE -> item.opt("name")
                    else -> item.opt("id") ?: item.opt("slug")
                }
                // JSONObject.optString coerces numbers, booleans and objects into selectable IDs.
                val rawId = (idValue as? String)?.trim().orEmpty()
                if (rawId.isEmpty() || !seen.add(rawId)) continue
                val display = when (protocol) {
                    RemoteModelProtocol.ANTHROPIC -> stringField(item, "display_name")
                    RemoteModelProtocol.GEMINI, RemoteModelProtocol.GOOGLE -> stringField(item, "displayName")
                    else -> stringField(item, "display_name") ?: stringField(item, "displayName")
                        ?: stringField(item, "name")
                } ?: rawId
                val owner = stringField(item, "owned_by") ?: stringField(item, "ownedBy")
                result += RemoteModel(rawId, display, owner, CatalogOutput.read(item), CatalogMediaInputs.read(item))
            }
            return result
        } catch (_: JSONException) {
            throw RemoteModelException(RemoteModelFailure.PROTOCOL)
        }
    }

    private fun stringField(item: JSONObject, key: String): String? =
        (item.opt(key) as? String)?.trim()?.takeIf { it.isNotEmpty() }

    private fun statusFailure(status: Int): RemoteModelFailure = when (status) {
        401 -> RemoteModelFailure.AUTHENTICATION
        403 -> RemoteModelFailure.PERMISSION
        404, 405 -> RemoteModelFailure.ENDPOINT
        408 -> RemoteModelFailure.TIMEOUT
        429 -> RemoteModelFailure.RATE_LIMIT
        in 500..599 -> RemoteModelFailure.SERVER
        else -> RemoteModelFailure.REQUEST
    }

    companion object {
        const val DEFAULT_TIMEOUT_MILLIS: Int = 20_000
        const val MAX_TIMEOUT_MILLIS: Int = 120_000
        private const val MAX_BODY_BYTES: Int = 2 * 1024 * 1024
        private const val MAX_PLAN_DOC_BYTES: Int = 256 * 1024
        private const val MAX_PROBE_BODY_BYTES: Int = 16 * 1024
        private const val ANTHROPIC_VERSION = "2023-06-01"
    }
}

/**
 * Resolves a model-list resource without probing the network. Explicit paths are restricted to
 * paths on the validated provider authority, preventing query-string API-key leaks and redirects.
 */
fun remoteModelsEndpoint(
    baseUrl: String,
    protocol: RemoteModelProtocol,
    modelsPath: String = "",
): String {
    val base = parseCatalogBase(baseUrl)
    if (modelsPath.isNotEmpty()) {
        require(modelsPath.startsWith("/") && !modelsPath.startsWith("//"))
        val relative = parseRelativePath(modelsPath)
        return base.toString().trimEnd('/') + relative
    }
    val path = base.path.orEmpty().trimEnd('/')
    val defaultSuffix = when (protocol) {
        RemoteModelProtocol.GEMINI, RemoteModelProtocol.GOOGLE -> "/models"
        else -> "/models"
    }
    val withVersion = when {
        path.endsWith("/models") -> base.toString().trimEnd('/')
        path.endsWith("/v1") || path.endsWith("/v1beta") -> base.toString().trimEnd('/') + defaultSuffix
        path.isEmpty() -> base.toString().trimEnd('/') +
            if (protocol == RemoteModelProtocol.GEMINI || protocol == RemoteModelProtocol.GOOGLE) "/v1beta/models" else "/v1/models"
        else -> base.toString().trimEnd('/') + defaultSuffix
    }
    // Re-parse the result so encoded or accidentally malformed paths cannot escape validation.
    parseCatalogBase(withVersion)
    return withVersion
}

private fun parseCatalogBase(value: String): URI {
    val uri = providerBaseUri(value)
    require(uri.rawPath.none { it.code < 0x20 || it == ' ' })
    rejectTraversal(uri.path)
    return uri
}

private fun parseRelativePath(path: String): String {
    val uri = try { URI(path) } catch (_: URISyntaxException) {
        throw IllegalArgumentException("模型目录路径无效")
    }
    require(uri.scheme == null && uri.rawAuthority == null && uri.query == null && uri.fragment == null)
    rejectTraversal(uri.path)
    return uri.rawPath.trimEnd('/').ifEmpty { "/" }
}

private fun rejectTraversal(path: String) {
    require(path.split('/').none { it == "." || it == ".." })
}
