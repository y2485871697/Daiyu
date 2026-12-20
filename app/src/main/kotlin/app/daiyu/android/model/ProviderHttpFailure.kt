package app.daiyu.android.model

import app.daiyu.android.domain.VideoUploadException
import app.daiyu.android.domain.VideoUploadException.Field
import app.daiyu.android.domain.ModelProviderDetail
import app.daiyu.android.domain.ModelFailure
import app.daiyu.android.domain.ModelRequestDiagnostic
import app.daiyu.android.domain.ModelRequestException
import app.daiyu.android.domain.ProviderErrorCode
import app.daiyu.android.domain.RequestField
import app.daiyu.android.domain.RequestRejection
import org.json.JSONObject
import java.net.HttpURLConnection
import java.util.Timer
import java.util.TimerTask
import java.util.concurrent.atomic.AtomicBoolean

internal object ProviderHttpFailure {
    private const val MAX_ERROR_BYTES = 16 * 1024
    private val indexedTools = Regex("tools\\[[0-9]{1,4}](?:\\.type)?")
    private val indexedInclude = Regex("include\\[[0-9]{1,4}]")
    private val indexedReasoning = Regex("""input\[([0-9]{1,9})](?:\.encrypted_content)?""")
    private val encryptedReasoningMessage = Regex(
        """(?:The )?encrypted (?:content|reasoning item)(?: [^\r\n]+?)? could not be verified\.\s+(?:Reason:\s+)?(?:(?:The )?encrypted (?:content|reasoning item)|It) could not be decrypted or parsed\.?""",
        RegexOption.IGNORE_CASE,
    )

    fun from(connection: HttpURLConnection, status: Int, cancelled: () -> Boolean,
             diagnosticTimeoutMillis: Long = 1500, request: JSONObject? = null, extraRedactions: Collection<String> = emptyList()): ModelRequestException =
        from({ connection.errorStream }, connection::disconnect, status, cancelled, diagnosticTimeoutMillis, request,
            connection::getHeaderField, runCatching { connection.requestProperties.flatMap { (name, values) -> values.flatMap { providerHeaderRedactions(name, it) } } }.getOrDefault(emptyList()) + extraRedactions).exception

    fun from(connection: ModelHttpConnection, status: Int, cancelled: () -> Boolean,
             diagnosticTimeoutMillis: Long = 1500, request: JSONObject? = null, extraRedactions: Collection<String> = emptyList()): ModelRequestException =
        from({ connection.errorStream }, connection::disconnect, status, cancelled, diagnosticTimeoutMillis, request,
            connection::responseHeader, connection.diagnosticRedactions + extraRedactions).exception

    class ParsedFailure(val exception: ModelRequestException, val unsupportedMedia: Boolean)

    // Use the same bounded, cancellable diagnostic read, without interpreting a file error as a chat rejection.
    fun videoUpload(connection: ModelHttpConnection, status: Int, cancelled: () -> Boolean,
                    extraRedactions: Collection<String>): VideoUploadException {
        var field: Field? = null
        val result = from({ connection.errorStream }, connection::disconnect, status, cancelled, 1500, null,
            connection::responseHeader, connection.diagnosticRedactions + extraRedactions,
            uploadField = { field = it })
        return VideoUploadException(status, result.exception.diagnostic?.providerDetail, field)
    }

    private fun uploadDetail(root: JSONObject, headerId: String?, secrets: Collection<String>,
                             field: (Field?) -> Unit): ModelProviderDetail? {
        val error = root.optJSONObject("error") ?: root
        // Some validation responses use detail: [{loc: ["body", "purpose"], msg: ... , input: ...}].
        // Never serialize the validation object, input, multipart contents or arbitrary field names.
        val validation = error.optJSONArray("detail")?.optJSONObject(0)
        val loc = validation?.optJSONArray("loc")
        val path = loc?.let { (0 until it.length()).mapNotNull { i -> it.opt(i) as? String }
            .dropWhile { it == "body" }.joinToString(".") }
        field(when (scalar(error, "param") ?: scalar(error, "field") ?: path) {
            "purpose" -> Field.PURPOSE
            "file" -> Field.FILE
            "expires_after" -> Field.EXPIRES
            "expires_after.anchor", "expires_after[anchor]" -> Field.ANCHOR
            "expires_after.seconds", "expires_after[seconds]" -> Field.SECONDS
            else -> null
        })
        val message = scalar(error, "message") ?: scalar(error, "msg") ?: scalar(error, "error_description")
            ?: scalar(error, "detail") ?: scalar(validation, "msg") ?: scalar(root, "error")
        return ModelProviderDetail.sanitized(code = scalar(error, "code"),
            type = scalar(error, "type") ?: scalar(validation, "type"),
            message = message?.takeUnless { it.contains("Content-Disposition:", true) ||
                it.contains("data:video/", true) || it.contains("data:audio/", true) || it.contains("--daiyu-") },
            requestId = headerId ?: scalar(error, "request_id") ?: scalar(root, "request_id"), secrets = secrets)
    }

    fun nativeInput(connection: ModelHttpConnection, status: Int, cancelled: () -> Boolean,
                    request: JSONObject, plan: DirectMediaPlan?, extraRedactions: Collection<String> = emptyList()): ParsedFailure =
        from({ connection.errorStream }, connection::disconnect, status, cancelled, 1500, request,
            connection::responseHeader, connection.diagnosticRedactions + extraRedactions, plan)

    private fun from(errorStream: () -> java.io.InputStream?, disconnect: () -> Unit, status: Int,
                     cancelled: () -> Boolean, diagnosticTimeoutMillis: Long, request: JSONObject?,
                     responseHeader: (String) -> String?, redactions: Collection<String>,
                     plan: DirectMediaPlan? = null, uploadField: ((Field?) -> Unit)? = null): ParsedFailure {
        var unsupportedMedia = plan != null && status in setOf(413, 415)
        var failure = when (status) {
            401 -> ModelFailure.AUTHENTICATION
            403 -> ModelFailure.PERMISSION
            404, 405, 410 -> ModelFailure.ENDPOINT
            408 -> ModelFailure.TIMEOUT
            429 -> ModelFailure.RATE_LIMIT
            in 300..399 -> ModelFailure.REDIRECT
            in 500..599 -> ModelFailure.SERVER
            else -> ModelFailure.REQUEST
        }
        var detail = ModelRequestDiagnostic(status, if (status == 413)
            RequestRejection.PAYLOAD_TOO_LARGE else RequestRejection.UNSPECIFIED)
        if (status == 429 || status in 502..504) detail = detail.copy(retryAfterMillis = runCatching {
            val value = responseHeader("Retry-After")?.trim()?.takeIf { it.length <= 64 } ?: return@runCatching null
            value.toLongOrNull()?.coerceIn(0L, 604_800L)?.times(1_000L) ?: run {
                val at = java.time.ZonedDateTime.parse(value, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME)
                (at.toInstant().toEpochMilli() - System.currentTimeMillis()).coerceIn(0L, 604_800_000L)
            }
        }.getOrNull())
        // A failed diagnostic read must not replace a confirmed HTTP rejection with a network error.
        if (status in 400..599) {
            checkCancelled(cancelled)
            val expired = AtomicBoolean(false)
            var timer: Timer? = null
            try {
                require(diagnosticTimeoutMillis in 1..1500)
                // The connection is already established; changing readTimeout cannot bound its current socket.
                timer = Timer("model-error-diagnostic", true)
                timer.schedule(object : TimerTask() {
                    override fun run() {
                        expired.set(true)
                        try { disconnect() } catch (_: Exception) {}
                    }
                }, diagnosticTimeoutMillis)
                val secrets = redactions + providerRequestRedactions(request)
                val headerId = requestId(responseHeader)
                detail = detail.copy(providerDetail = ModelProviderDetail.sanitized(requestId = headerId, secrets = secrets))
                errorStream()?.useProviderResource { stream ->
                    val bytes = ByteArray(MAX_ERROR_BYTES + 1)
                    var count = 0
                    var complete = false
                    while (count < bytes.size) {
                        checkCancelled(cancelled)
                        if (expired.get()) break
                        val read = stream.read(bytes, count, bytes.size - count)
                        if (read < 0) { complete = true; break }
                        if (read == 0) break
                        count += read
                    }
                    checkCancelled(cancelled)
                    if (complete && count <= MAX_ERROR_BYTES && !expired.get()) {
                        val root = MessagesRequest.jsonObject(String(bytes, 0, count, Charsets.UTF_8), 16, rejectDuplicateKeys = true)
                        if (uploadField != null) {
                            detail = detail.copy(providerDetail = uploadDetail(root, headerId, secrets, uploadField))
                            return@useProviderResource
                        }
                        val error = root.optJSONObject("error") ?: root
                        // A conflict alone is not retryable; require an explicit lock timeout.
                        if (status == 409 && error.opt("code") == "lock_timeout" && error.isNull("param") &&
                            (error.isNull("type") || error.opt("type") == "error" || error.opt("type") == "lock_timeout") &&
                            error.isNull("status") && error.isNull("status_code") && error.isNull("http_status")) {
                            failure = ModelFailure.TIMEOUT
                        }
                        val parsed = diagnostic(error, status, request, root.opt("error") as? String)
                        val semantic = if (status in setOf(400, 404, 422)) parsed
                            else detail.copy(providerCode = providerCode(error))
                        // Redaction masks request values (including the literal type "input_audio").
                        // Classify the bounded response here; only the boolean and sanitized detail escape.
                        if (plan != null && (status == 400 || status == 422) && failure == ModelFailure.REQUEST &&
                            semantic.rejection in setOf(RequestRejection.UNSPECIFIED, RequestRejection.UNSUPPORTED_VALUE,
                                RequestRejection.UNSUPPORTED_PARAMETER, RequestRejection.PAYLOAD_TOO_LARGE) &&
                            (semantic.field == null || semantic.field == RequestField.INPUT ||
                                semantic.field == RequestField.TOOLS && plan.responseVideos.isNotEmpty())) {
                            val message = scalar(error, "message") ?: scalar(error, "msg") ?:
                                scalar(error, "error_description") ?: (root.opt("error") as? String)
                            unsupportedMedia = message != null && message.length <= 4096 && plan.explicitlyRejected(message) &&
                                (semantic.field != RequestField.TOOLS || message.contains("video_read", true))
                        }
                        detail = semantic.copy(providerDetail = providerDetail(error,
                            headerId ?: scalar(error, "request_id") ?: scalar(root, "request_id"), secrets,
                            (root.opt("error") as? String), includeMessage = semantic.rejection != RequestRejection.ENCRYPTED_REASONING_REJECTED))
                    }
                }
            } catch (cancelled: InterruptedException) {
                throw cancelled
            } catch (cancelled: java.util.concurrent.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                unsupportedMedia = false
                checkCancelled(cancelled)
            } finally {
                timer?.cancel()
            }
        }
        checkCancelled(cancelled)
        val reason = if (detail.rejection == RequestRejection.CONTEXT_LIMIT) ModelFailure.CONTEXT_LIMIT else failure
        return ParsedFailure(ModelRequestException(reason, detail), unsupportedMedia)
    }

    fun event(error: JSONObject?, secrets: Collection<String> = emptyList(), requestId: String? = null): ModelRequestException {
        val kinds = setOf(error?.opt("type") as? String, error?.opt("code") as? String, error?.opt("status") as? String)
        val status = (error?.opt("code") as? Number)?.toString()?.toIntOrNull()
        val failure = when {
            status == 401 || kinds.any { it in setOf("authentication_error", "invalid_api_key", "UNAUTHENTICATED") } -> ModelFailure.AUTHENTICATION
            status == 403 || kinds.any { it in setOf("permission_error", "permission_denied", "PERMISSION_DENIED") } -> ModelFailure.PERMISSION
            error?.opt("type") == "not_found_error" -> ModelFailure.ENDPOINT
            listOf("code", "status", "http_status", "status_code").any { key ->
                val marker = scalar(error, key)?.takeIf { it.length == 3 }?.toIntOrNull() ?: return@any false
                marker in 400..499 && marker != 408 && marker != 429
            } -> ModelFailure.REQUEST
            // An explicit SSE failure type is not an invitation to negotiate a different
            // reasoning level. Some providers attach a conflicting parameter code as detail.
            error?.opt("type") == "rate_limit_error" && error.opt("code") == "unsupported_value" -> ModelFailure.RATE_LIMIT
            error?.opt("type") == "api_error" && error.opt("code") == "unsupported_value" -> ModelFailure.SERVER
            kinds.any { it in permanentStreamRejections } -> ModelFailure.REQUEST
            status == 429 || kinds.any { it in setOf("rate_limit_error", "rate_limit_exceeded", "insufficient_quota", "RESOURCE_EXHAUSTED") } -> ModelFailure.RATE_LIMIT
            status != null && status in 500..599 || kinds.any { it in setOf("api_error", "server_error", "overloaded_error", "UNAVAILABLE", "INTERNAL") } -> ModelFailure.SERVER
            isAccountConcurrencyLimit(error) -> ModelFailure.RATE_LIMIT
            isStreamGatewayError(error) || isStreamOverload(error) -> ModelFailure.SERVER
            else -> transientStreamFailure(error) ?: ModelFailure.REQUEST
        }
        val detail = if (failure == ModelFailure.REQUEST) diagnostic(error, null)
            else ModelRequestDiagnostic(providerCode = providerCode(error))
        return ModelRequestException(if (detail.rejection == RequestRejection.CONTEXT_LIMIT) ModelFailure.CONTEXT_LIMIT else failure, detail.copy(providerDetail = providerDetail(error,
            requestId ?: scalar(error, "request_id"), secrets)))
    }

    private val permanentStreamRejections = setOf("invalid_request_error", "invalid_argument", "INVALID_ARGUMENT",
        "unsupported_parameter", "unsupported_value", "model_not_found", "context_length_exceeded",
        "request_too_large", "payload_too_large", "input_too_large", "request_too_large_error")

    // Only recognize explicit, mutually compatible machine fields. SSE codes are not
    // HTTP response statuses and must never populate diagnostic.httpStatus.
    private fun transientStreamFailure(error: JSONObject?): ModelFailure? {
        if (error == null || !error.isNull("param")) return null
        var result: ModelFailure? = null
        for (key in listOf("type", "code", "status", "status_code", "http_status")) {
            if (error.isNull(key)) continue
            val value = scalar(error, key) ?: return null
            if (key == "type" && value == "error") continue
            val signal = when (value) {
                "408", "timeout", "timeout_error", "request_timeout", "request_timeout_error", "upstream_timeout",
                "gateway_timeout", "DEADLINE_EXCEEDED", "deadline_exceeded" -> ModelFailure.TIMEOUT
                "429", "too_many_requests", "rate_limit", "rate_limit_error", "rate_limit_exceeded",
                "concurrency_limit_exceeded", "RESOURCE_EXHAUSTED" -> ModelFailure.RATE_LIMIT
                "internal_server_error", "internal_error", "service_unavailable", "service_unavailable_error",
                "temporarily_unavailable", "bad_gateway", "upstream_error", "server_busy", "model_overloaded",
                "server_is_overloaded", "overloaded_error", "gateway_error", "server_error" -> ModelFailure.SERVER
                else -> if (value.length == 3 && (value.toIntOrNull() ?: 0) in 500..599) ModelFailure.SERVER else return null
            }
            if (result != null && result != signal) {
                // A 504 or 5xx envelope may carry a more specific timeout.
                if (signal == ModelFailure.RATE_LIMIT || result == ModelFailure.RATE_LIMIT) return null
                result = ModelFailure.TIMEOUT
            } else result = signal
        }
        return result
    }

    // Some gateways report an account concurrency rejection without a status or code.
    // Accept only the complete stream signature, never a substring or an HTTP rejection.
    private fun isAccountConcurrencyLimit(error: JSONObject?): Boolean {
        if (error == null || !error.isNull("param") || !error.isNull("status") ||
            !error.isNull("status_code") || !error.isNull("http_status")) return false
        val type = error.opt("type")
        val code = error.opt("code")
        if (!error.isNull("type") && type != "error" && type != "concurrency_limit_exceeded") return false
        if (!error.isNull("code") && code != "concurrency_limit_exceeded") return false
        if (type == "concurrency_limit_exceeded" || code == "concurrency_limit_exceeded") return true
        val message = error.opt("message") as? String ?: return false
        return message.length <= 128 && message.trim().removeSuffix(".").equals(
            "Concurrency limit exceeded for account, please retry later", ignoreCase = true)
    }

    // A structured gateway failure may arrive inside an HTTP-success stream. Do not infer
    // retry eligibility from the diagnostic prose or override an explicit rejection type.
    private fun isStreamGatewayError(error: JSONObject?): Boolean {
        val type = error?.opt("type") as? String
        val code = error?.opt("code") as? String
        return type == "gateway_error" && (code == null || code == "gateway_error") ||
            code == "gateway_error" && (type == null || type == "error")
    }

    // Some providers send one or both fields inside a successful SSE response.
    // Only accept compatible pairs; a conflicting rejection must not become a retry.
    private fun isStreamOverload(error: JSONObject?): Boolean {
        if (error == null) return false
        val type = error.opt("type")
        val code = error.opt("code")
        return when {
            code == "server_is_overloaded" -> error.isNull("type") || type == "error" || type == "service_unavailable_error"
            type == "service_unavailable_error" -> error.isNull("code")
            else -> false
        }
    }

    private val byteLimit = Regex("""\brejects [^\r\n]{1,128} larger than ([0-9]{1,12}) bytes \(got ([0-9]{1,12}) bytes\)\.?$""", RegexOption.IGNORE_CASE)

    // Some gateways omit param, or reject a specific effort without listing valid values.
    private val rejectedEffortField = Regex("""\b(?:unsupported|invalid) value:\s*['"]?(?:reasoning[._]effort|output_config\.effort|thinking\.type)\b""")
    private val rejectedLevel = Regex("""\b(?:minimal|low|medium|high|xhigh|max)['"]? (?:is )?(?:not supported|unsupported)\b""")

    // Match an explicit supported-list + rejected-field pair before request values are redacted.
    // Never infer a model's capabilities from its name, or pick a level from this untrusted list.
    private val declaredEfforts = Regex(
        """(?:支持的|可用的)推理强度\s*(?:为|是|[:：])\s*[\[\]a-z0-9_、，, /'"`-]{1,160}?[，,。]\s*(?:收到|传入)\s*['"`]?\s*(reasoning_effort|reasoning\.effort|output_config\.effort)['"`]?\s*[:：=]"""
    )

    // Some gateways omit param and use a dedicated error code instead of unsupported_value.
    // The code is sufficient for retry; only the outgoing request can identify the rejected level.
    private const val EFFORT_UNSUPPORTED = "effort_unsupported"
    private val effortPaths = setOf("reasoning_effort", "reasoning.effort", "output_config.effort",
        "generationConfig.thinkingConfig.thinkingLevel")

    private fun gatewayEffortField(error: JSONObject?, status: Int?, raw: String?, message: String,
        request: JSONObject?): String? {
        if (status != null && status != 400 && status != 422) return null
        if (error == null || (!error.isNull("param") && raw == null)) return null
        val code = scalar(error, "code")?.lowercase()
        val type = scalar(error, "type")?.lowercase()
        val explicit = code == EFFORT_UNSUPPORTED || type == EFFORT_UNSUPPORTED
        val field = declaredEfforts.find(message)?.groupValues?.get(1)
        if (!explicit && field == null) return null
        if (code !in setOf(null, "", "400", "422", "invalid_request_error", "invalid_value",
                "invalid_parameter_value", "unsupported_value", "invalid_argument", "bad_request", EFFORT_UNSUPPORTED)) return null
        if (type !in setOf(null, "", "error", "invalid_request_error", "invalid_argument", "bad_request", EFFORT_UNSUPPORTED)) return null
        if (listOf("status", "http_status", "status_code").any { key ->
                scalar(error, key)?.lowercase() !in setOf(null, "", "400", "422", "invalid_argument", "bad_request")
            }) return null
        if (!explicit) return field?.takeIf { raw.isNullOrBlank() || raw == field }
        if (!raw.isNullOrBlank() && raw !in effortPaths && raw != "reasoning" && raw != "effort") return null
        if (raw in effortPaths) return raw
        if (request != null) {
            effortPaths.singleOrNull { ReasoningRequestPolicy.wireEffort(request, it) != null }?.let { return it }
        }
        // No unique wire value (e.g. an SSE error). Classify without inventing a level.
        return field ?: "effort"
    }

    private fun diagnostic(error: JSONObject?, status: Int?, request: JSONObject? = null,
        fallbackMessage: String? = null): ModelRequestDiagnostic {
        val rejection = when (error?.opt("code") as? String) {
            "model_not_found" -> RequestRejection.MODEL_UNAVAILABLE
            "unsupported_parameter" -> RequestRejection.UNSUPPORTED_PARAMETER
            "unsupported_value" -> RequestRejection.UNSUPPORTED_VALUE
            "context_length_exceeded" -> RequestRejection.CONTEXT_LIMIT
            "request_too_large", "payload_too_large", "input_too_large", "request_too_large_error" -> RequestRejection.PAYLOAD_TOO_LARGE
            else -> RequestRejection.UNSPECIFIED
        }
        val raw = error?.opt("param") as? String
        if (error != null && status in setOf(400, 422) && raw == "input" && rejection == RequestRejection.UNSPECIFIED &&
            (error.isNull("code") || error.opt("code") == "invalid_request_error")) {
            val text = scalar(error, "message") ?: scalar(error, "msg")
            val sizes = text?.takeIf { it.length <= 4096 }?.let { byteLimit.find(it.trim()) }?.groupValues
            if (sizes != null && sizes[1].toLong() in 1L until sizes[2].toLong()) {
                return ModelRequestDiagnostic(status, RequestRejection.PAYLOAD_TOO_LARGE, RequestField.INPUT,
                    providerCode = providerCode(error))
            }
        }
        // Match the complete HTTP error signature, not an arbitrary 400 or an SSE error. A
        // provider may echo a shortened ciphertext here; do not export this message as a detail.
        if (status == 400 && error?.opt("type") == "invalid_request_error" &&
            (error.isNull("code") || error.opt("code") in setOf("invalid_encrypted_content", "invalid_request_error"))) {
            val index = raw?.let { indexedReasoning.matchEntire(it)?.groupValues?.get(1)?.toInt() }
            val message = error.opt("message") as? String
            if ((error.isNull("param") || raw == "input" || index != null) &&
                message != null && encryptedReasoningMessage.matches(message.trim())) {
                return ModelRequestDiagnostic(status, RequestRejection.ENCRYPTED_REASONING_REJECTED,
                    RequestField.INPUT, providerCode = providerCode(error), rejectedReasoningInputIndex = index)
            }
        }
        val field = RequestField.entries.firstOrNull { it.wireName == raw } ?: when {
            raw != null && raw.length <= 32 && indexedTools.matches(raw) -> RequestField.TOOLS
            raw != null && raw.length <= 32 && indexedInclude.matches(raw) -> RequestField.INCLUDE
            raw in setOf("reasoning.effort", "reasoning.summary", "reasoning_effort", "output_config.effort",
                "generationConfig.thinkingConfig.thinkingLevel") -> RequestField.REASONING
            else -> null
        }
        val effortField = raw in setOf("reasoning", "reasoning.effort", "reasoning_effort", "thinking",
            "thinking.type", "output_config.effort", "enable_thinking", "thinking_mode")
        val message = (error?.opt("message") as? String).orEmpty().take(MAX_ERROR_BYTES).lowercase()
        val gatewayField = gatewayEffortField(error, status, raw, message.ifEmpty {
            (scalar(error, "msg") ?: scalar(error, "error_description") ?: fallbackMessage).orEmpty().take(MAX_ERROR_BYTES).lowercase()
        }, request)
        val invalidThinkingValue = error?.isNull("code") == true && error.opt("type") == "invalid_request_error" ||
            error?.opt("code") in setOf("invalid_request_error", "invalid_value", "invalid_parameter_value")
        val namesEffort = effortField || raw == null && rejectedEffortField.containsMatchIn(message)
        val valueRejected = rejection == RequestRejection.UNSPECIFIED && invalidThinkingValue &&
            (namesEffort || raw == null && listOf("reasoning.effort", "reasoning_effort", "thinking").any(message::contains)) &&
            listOf("not supported", "unsupported", "supported values", "must be", "cannot be disabled", "only supports").any(message::contains) &&
            (listOf("none", "disabled", "unsupported value", "invalid value", "supported values", "only supports", "must be enabled").any(message::contains) ||
                namesEffort && rejectedLevel.containsMatchIn(message))
        val reasoningRejected = namesEffort && rejection == RequestRejection.UNSUPPORTED_VALUE || valueRejected || gatewayField != null
        val effortParam = gatewayField ?: raw?.takeIf { rejection == RequestRejection.UNSUPPORTED_VALUE }
        val effort = if (status in setOf(400, 422) && request != null && effortParam != null)
            ReasoningRequestPolicy.wireEffort(request, effortParam) else null
        return ModelRequestDiagnostic(status,
            if (reasoningRejected) RequestRejection.UNSUPPORTED_VALUE else rejection,
            if (reasoningRejected) RequestField.REASONING else field,
            unsupportedReasoningEffort = effort, reasoningLevelRejected = reasoningRejected,
            providerCode = providerCode(error))
    }

    internal fun requestId(header: (String) -> String?): String? {
        for (name in listOf("x-request-id", "request-id", "anthropic-request-id", "x-goog-request-id")) {
            val value = try { header(name) }
            catch (failure: InterruptedException) { throw failure }
            catch (failure: java.util.concurrent.CancellationException) { throw failure }
            catch (_: Exception) { null }
            if (!value.isNullOrBlank() && value.length <= 128) return value
        }
        return null
    }

    private fun scalar(error: JSONObject?, key: String): String? = when (val value = error?.opt(key)) {
        is String -> value
        is Number -> value.toString()
        else -> null
    }

    private fun providerDetail(error: JSONObject?, requestId: String?, secrets: Collection<String> = emptyList(),
                               fallbackMessage: String? = null, includeMessage: Boolean = true) =
        ModelProviderDetail.sanitized(code = scalar(error, "code"), type = scalar(error, "type") ?: scalar(error, "status"),
            message = if (includeMessage) scalar(error, "message") ?: scalar(error, "msg") ?: scalar(error, "error_description") ?: fallbackMessage else null,
            requestId = requestId, secrets = secrets)

    private fun providerCode(error: JSONObject?): ProviderErrorCode? =
        sequenceOf(error?.opt("code"), error?.opt("type"))
            .mapNotNull { rawCode -> ProviderErrorCode.entries.firstOrNull { it.wireName == rawCode } }.firstOrNull()

    private fun checkCancelled(cancelled: () -> Boolean) {
        if (cancelled() || Thread.currentThread().isInterrupted) throw InterruptedException()
    }
}
