package app.daiyu.android.model

import app.daiyu.android.domain.*
import app.daiyu.android.model.reconnect.FrozenReconnectAdapter
import app.daiyu.android.model.reconnect.ModelRequestRetry
import app.daiyu.android.model.reconnect.ReconnectDurationPreset
import app.daiyu.android.model.reconnect.ReconnectSettings
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.OutputStream

class ProviderDetailedFailureTest {
    private class Connection(val status: Int, val body: String) : ModelHttpConnection {
        override var requestMethod = "POST"
        override var doOutput = true
        override var instanceFollowRedirects = false
        override var connectTimeout = 0
        override var readTimeout = 0
        override val contentType = "application/json"
        override val inputStream get() = ByteArrayInputStream(body.toByteArray())
        override val errorStream get() = inputStream
        override val diagnosticRedactions = providerHeaderRedactions("Cookie", "sid=AbCdEf123; csrf=ZyX654321") + "bare-key-123"
        override fun responseHeader(name: String) = if (name == "x-request-id") "req-456" else null
        override fun setRequestProperty(name: String, value: String) {}
        override fun send(size: Long, write: (OutputStream) -> Unit) {}
        override fun responseCode(onRequestSent: () -> Unit): Int { onRequestSent(); return status }
        override fun disconnect() {}
    }
    @Test fun tlsDiagnosticsAreClosedAndNeverTurnIntoAuthOrReplayableFailures() {
        val canary = "private-host.invalid?access_token=private-canary"
        fun handshake(cause: Throwable) = javax.net.ssl.SSLHandshakeException(canary).apply { initCause(cause) }
        val connection = object : ModelHttpConnection by Connection(0, "") {
            override val tlsStage = ModelTlsStage.HANDSHAKE
        }
        val cycle = javax.net.ssl.SSLException(canary)
        cycle.initCause(java.io.IOException(canary, cycle))
        for ((failure, issue) in listOf(
            handshake(java.security.cert.CertificateExpiredException(canary)) to ModelTlsIssue.CERTIFICATE_EXPIRED,
            handshake(java.security.cert.CertificateNotYetValidException(canary)) to ModelTlsIssue.CERTIFICATE_NOT_YET_VALID,
            handshake(java.security.cert.CertPathValidatorException("Trust anchor for certification path not found. $canary")) to ModelTlsIssue.UNTRUSTED_CHAIN,
            handshake(java.security.cert.CertificateException(canary)) to ModelTlsIssue.CERTIFICATE,
            javax.net.ssl.SSLPeerUnverifiedException(canary) to ModelTlsIssue.PEER_IDENTITY,
            handshake(java.net.SocketException("Connection reset by peer $canary")) to ModelTlsIssue.RESET,
            handshake(java.io.EOFException(canary)) to ModelTlsIssue.CLOSED,
            handshake(java.net.SocketTimeoutException(canary)) to ModelTlsIssue.TIMEOUT,
            javax.net.ssl.SSLProtocolException(canary) to ModelTlsIssue.PROTOCOL,
            javax.net.ssl.SSLHandshakeException(canary) to ModelTlsIssue.HANDSHAKE,
            cycle to ModelTlsIssue.UNKNOWN)) {
            val error = providerTransportFailure(failure, false, ProviderRequestTrace(), connection, codex = true) as ModelRequestException
            assertEquals(ModelFailure.TLS, error.failure)
            assertEquals(ModelTlsDiagnostic(ModelTlsStage.HANDSHAKE, issue, true), error.diagnostic!!.transport!!.tls)
            assertNull(error.cause); assertNull(error.diagnostic!!.httpStatus)
            assertTrue(error.detailedMessage.contains("chatgpt.com"))
            assertTrue(error.detailedMessage.contains("HANDSHAKE / ${issue.name}"))
            assertFalse(error.diagnostic.toString().contains(canary)); assertFalse(error.detailedMessage.contains(canary))
            val retry = ModelRequestRetry()
            retry.capture(emptyList()) { fail("TLS must not replay") }
            retry.failed(error)
            assertFalse(retry.available)
        }
    }

    @Test fun tlsStreamFailureKeepsPhaseAndDoesNotAssumeCodexOrHandshake() {
        val trace = ProviderRequestTrace(ModelRequestKind.RESUME)
        trace.headersReceived(); trace.frameReceived()
        val connection = object : ModelHttpConnection by Connection(0, "") {
            override val tlsStage = ModelTlsStage.REUSED
        }
        val failure = javax.net.ssl.SSLException("Connection closed by peer private-canary")
        val error = providerTransportFailure(failure, false, trace, connection) as ModelRequestException
        assertTrue(error.detailedMessage.contains("已收到 1 帧"))
        assertTrue(error.detailedMessage.contains("REUSED / CLOSED"))
        assertFalse(error.detailedMessage.contains("chatgpt.com")); assertFalse(error.detailedMessage.contains("private-canary"))
        val auth = providerTransportFailure(ModelRequestException(ModelFailure.AUTHENTICATION), false, trace, connection) as ModelRequestException
        assertEquals(ModelFailure.AUTHENTICATION, auth.failure); assertNull(auth.diagnostic!!.transport!!.tls)
    }

    @Test fun tlsHandshakeInterruptionIsObservedBeforeSendingAnyRequestBody() {
        okhttp3.mockwebserver.MockWebServer().use { server ->
            server.enqueue(okhttp3.mockwebserver.MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AT_START))
            val url = server.url("/model").newBuilder().host("127.0.0.1").scheme("https").build().toUrl()
            val connection = ModelHttpTransport.open(url, null)
            try {
                connection.requestMethod = "POST"; connection.doOutput = true
                connection.connectTimeout = 3000; connection.readTimeout = 3000
                connection.send(1) { fail("must not write the model body before TLS") }
                try { connection.responseCode(); fail("expected handshake interruption") }
                catch (_: java.io.IOException) { assertEquals(ModelTlsStage.HANDSHAKE, connection.tlsStage) }
            } finally { connection.disconnect() }
        }
    }

    @Test fun allHttpErrorStatusesKeepUnknownProviderCodesAndRequestIdWithoutSecrets() {
        for (status in listOf(400, 401, 403, 404, 413, 422, 429, 500, 503)) {
            val conn = Connection(status, """{"error":{"code":"vendor_901","type":"billing_error","message":"Insufficient balance ZyX654321 bare-key-123"}}""")
            val error = ProviderHttpFailure.from(conn, status, { false })
            assertEquals(status, error.diagnostic!!.httpStatus)
            assertEquals("vendor_901", error.diagnostic!!.providerDetail!!.code)
            assertEquals("req-456", error.diagnostic!!.providerDetail!!.requestId)
            assertTrue("HTTP $status: ${error.detailedMessage}", error.detailedMessage.contains("余额"))
            assertFalse(error.detailedMessage.contains("ZyX654321")); assertFalse(error.detailedMessage.contains("bare-key-123"))
        }
    }
    @Test fun scalarErrorsAndGeminiStatusAreVisibleWithoutInventingSseHttpStatus() {
        val scalar = ProviderHttpFailure.from(Connection(402, """{"error":"Balance depleted"}"""), 402, { false })
        assertEquals("Balance depleted", scalar.diagnostic!!.providerDetail!!.message)
        val gemini = ProviderHttpFailure.event(JSONObject("""{"code":429,"status":"RESOURCE_EXHAUSTED","message":"Quota exceeded"}"""))
        assertEquals(ModelFailure.RATE_LIMIT, gemini.failure)
        assertEquals("429", gemini.diagnostic!!.providerDetail!!.code)
        assertEquals("RESOURCE_EXHAUSTED", gemini.diagnostic!!.providerDetail!!.type)
        assertNull(gemini.diagnostic!!.httpStatus)
    }
    @Test fun onlyTheStructuredGatewaySignatureChangesRetryClassification() {
        val text = "gateway error: upstream failed or timed out before response"
        fun event(type: String, code: String? = null) = JSONObject().put("type", type)
            .put("message", text).apply { if (code != null) put("code", code) }
        val gateway = ProviderHttpFailure.event(event("gateway_error"))
        assertEquals(ModelFailure.SERVER, gateway.failure)
        assertEquals("gateway_error", gateway.diagnostic!!.providerDetail!!.type)
        assertNull(gateway.diagnostic!!.httpStatus)
        assertEquals(ModelFailure.SERVER, ProviderHttpFailure.event(event("error", "gateway_error")).failure)
        assertEquals(ModelFailure.REQUEST, ProviderHttpFailure.event(event("invalid_request_error", "gateway_error")).failure)
        assertEquals(ModelFailure.CONTEXT_LIMIT, ProviderHttpFailure.event(event("gateway_error", "context_length_exceeded")).failure)
        val wire = JSONObject().put("type", "error").put("error", event("gateway_error"))
        try {
            MessagesStream.read(("data: $wire\n\n").reader().buffered(), { false }) {}
            fail("expected Messages to keep the shared gateway classification")
        } catch (failure: ModelRequestException) { assertEquals(ModelFailure.SERVER, failure.failure) }
    }

    @Test fun structuredOverloadRetainsRetryAndDiagnosticsAcrossAllStreams() {
        val code = "server_is_overloaded"
        val type = "service_unavailable_error"
        for (error in listOf(JSONObject().put("type", type).put("code", code),
            JSONObject().put("code", code), JSONObject().put("type", type))) {
            checkRetryAcrossStreams(error, ModelFailure.SERVER)
        }
    }

    @Test fun accountConcurrencyLimitRetainsRetryAcrossAllStreams() {
        val message = "Concurrency limit exceeded for account, please retry later"
        for (error in listOf(JSONObject().put("message", message),
            JSONObject().put("type", "error").put("message", message),
            JSONObject().put("code", "concurrency_limit_exceeded"))) {
            checkRetryAcrossStreams(error, ModelFailure.RATE_LIMIT)
        }
        val flat = JSONObject().put("type", "error").put("message", message)
        try {
            ResponsesStream.read(("data: $flat\n\n").reader().buffered(), { false }) {}
            fail("expected a rate limit")
        } catch (failure: ModelRequestException) {
            assertEquals(ModelFailure.RATE_LIMIT, failure.failure)
            assertTrue(failure.detailedMessage.contains("同时处理的请求已达上限"))
            assertTrue(failure.detailedMessage.contains(message))
        }
    }

    @Test fun concurrencyDoesNotPromoteAmbiguousOrConflictingErrors() {
        val message = "Concurrency limit exceeded for account, please retry later"
        fun event() = JSONObject().put("message", message)
        for (error in listOf(event().put("type", "invalid_request_error"), event().put("code", "unknown"),
            event().put("param", "input"), event().put("status_code", 403), event().put("status", "FAILED_PRECONDITION"),
            event().put("message", "Echo: $message"), event().put("message", "please retry later"))) {
            assertEquals(error.toString(), ModelFailure.REQUEST, ProviderHttpFailure.event(error).failure)
        }
        assertEquals(ModelFailure.PERMISSION, ProviderHttpFailure.event(event().put("type", "permission_error")).failure)
        assertEquals(ModelFailure.CONTEXT_LIMIT, ProviderHttpFailure.event(event().put("code", "context_length_exceeded")).failure)
        val rejected = ProviderHttpFailure.from(Connection(400, event().toString()), 400, { false })
        assertEquals(ModelFailure.REQUEST, rejected.failure)
    }

    @Test fun byteLimitRejectionPreservesRedactionAndDistinguishesEncodedBodyFromReportedSize() {
        val message = "A bare-key-123 rejects inputs larger than 1048576 bytes (got 1061724 bytes)"
        fun rejected(text: String, field: String = "input", code: String = "invalid_request_error"): ModelRequestException {
            val error = JSONObject().put("type", "invalid_request_error").put("code", code).put("param", field).put("message", text)
            return ProviderHttpFailure.from(Connection(400, JSONObject().put("error", error).toString()), 400, { false })
        }
        val trace = ProviderRequestTrace().also { it.postBodyBytes = 1200000 }
        val failure = providerTransportFailure(rejected(message), false, trace) as ModelRequestException
        assertEquals(ModelFailure.REQUEST, failure.failure)
        assertEquals(RequestRejection.PAYLOAD_TOO_LARGE, failure.diagnostic!!.rejection)
        assertEquals(RequestField.INPUT, failure.diagnostic!!.field)
        assertEquals(400, failure.diagnostic!!.httpStatus)
        assertTrue(failure.detailedMessage.contains("输入超过字节上限"))
        assertTrue(failure.detailedMessage.contains("本次完整请求体：1200000"))
        assertTrue(failure.detailedMessage.contains("1061724 bytes"))
        assertFalse(failure.detailedMessage.contains("bare-key-123"))
        val retry = ModelRequestRetry(); retry.capture(emptyList()) {}; retry.failed(failure)
        assertFalse(retry.available)
        for (other in listOf(rejected(message, "model"), rejected(message.replace("1061724", "100")),
            rejected("something else"), rejected(message, code = "unsupported_parameter"))) {
            assertNotEquals(RequestRejection.PAYLOAD_TOO_LARGE, other.diagnostic!!.rejection)
            assertNull((providerTransportFailure(other, false, trace) as ModelRequestException).diagnostic!!.postBodyBytes)
        }
    }

    @Test fun onlyLockTimeoutConflictPermitsRetry() {
        for ((body, expected) in listOf("""{"error":{"code":"lock_timeout"}}""" to ModelFailure.TIMEOUT,
            """{"code":"conflict","message":"please retry later"}""" to ModelFailure.REQUEST,
            """{"type":"invalid_request_error","code":"lock_timeout"}""" to ModelFailure.REQUEST,
            """{"code":"lock_timeout","param":"input"}""" to ModelFailure.REQUEST)) {
            val failure = ProviderHttpFailure.from(Connection(409, body), 409, { false })
            assertEquals(expected, failure.failure); assertEquals(409, failure.diagnostic!!.httpStatus)
            val retry = ModelRequestRetry(); retry.capture(emptyList()) {}; retry.failed(failure)
            assertEquals(expected == ModelFailure.TIMEOUT, retry.available)
        }
    }

    @Test fun structuredTransientSignalsReachAllProtocolsWithoutInventingHttpStatuses() {
        for (code in listOf("request_timeout", "timeout_error", "gateway_timeout", "DEADLINE_EXCEEDED", "408"))
            checkRetryAcrossStreams(JSONObject().put("type", "error").put("code", code), ModelFailure.TIMEOUT)
        for (code in listOf("internal_server_error", "service_unavailable", "server_error", "bad_gateway", "503"))
            checkRetryAcrossStreams(JSONObject().put("type", "error").put("code", code), ModelFailure.SERVER)
        for (code in listOf("too_many_requests", "rate_limit_exceeded", "429"))
            checkRetryAcrossStreams(JSONObject().put("type", "error").put("code", code), ModelFailure.RATE_LIMIT)
        for ((key, value, expected) in listOf(Triple("status_code", 408, ModelFailure.TIMEOUT),
            Triple("http_status", "503", ModelFailure.SERVER), Triple("status", "DEADLINE_EXCEEDED", ModelFailure.TIMEOUT),
            Triple("code", 408, ModelFailure.TIMEOUT), Triple("status", 429, ModelFailure.RATE_LIMIT))) {
            val event = JSONObject().put(key, value)
            val failure = ProviderHttpFailure.event(event)
            assertEquals(expected, failure.failure)
            assertNull(failure.diagnostic!!.httpStatus)
        }
        for (event in listOf(JSONObject().put("type", "invalid_request_error").put("code", "request_timeout"),
            JSONObject().put("code", "request_timeout").put("status", 400),
            JSONObject().put("type", "error").put("message", "temporary timeout, retry later"),
            JSONObject().put("status_code", 403).put("code", "server_error"),
            JSONObject().put("type", "error").put("code", "request_timeout").put("param", "input"))) {
            assertEquals(ModelFailure.REQUEST, ProviderHttpFailure.event(event).failure)
        }
    }

    @Test fun onlyConfirmedHttpForbiddenCanRetryAndKeepsItsDetails() {
        val connection = Connection(403, """{"error":{"message":"api.openai.com returned HTTP 403"}}""")
        val failure = ProviderHttpFailure.from(connection, 403, { false })
        assertEquals(ModelFailure.PERMISSION, failure.failure)
        assertTrue(failure.detailedMessage.contains("PERMISSION · HTTP 403"))
        assertTrue(failure.detailedMessage.contains("api.openai.com returned HTTP 403"))
        val retry = ModelRequestRetry()
        retry.capture(emptyList()) {}
        retry.failed(failure)
        assertTrue(retry.available)
        assertTrue(FrozenReconnectAdapter.freeze(ReconnectSettings(), ProviderProtocol.RESPONSES).runnerPolicy().retryHttpForbidden)
        for (other in listOf(ModelRequestException(ModelFailure.PERMISSION),
            ProviderHttpFailure.event(JSONObject().put("type", "permission_error").put("code", 403)),
            ModelRequestException(ModelFailure.PERMISSION, ModelRequestDiagnostic(400)))) {
            retry.capture(emptyList()) {}
            retry.failed(other)
            assertFalse(retry.available)
        }
    }

    private fun checkRetryAcrossStreams(error: JSONObject, expected: ModelFailure) {
        val envelope = JSONObject().put("error", error)
        val frames = listOf(
            ProviderProtocol.RESPONSES to JSONObject().put("type", "response.failed").put("response", envelope),
            ProviderProtocol.RESPONSES to JSONObject().put("type", "error").put("error", error),
            ProviderProtocol.MESSAGES to JSONObject().put("type", "error").put("error", error),
            ProviderProtocol.CHAT_COMPLETIONS to envelope,
            ProviderProtocol.GEMINI to envelope)
        for ((protocol, frame) in frames) {
            val label = "$protocol $frame"
            val reader = ("data: $frame\n\n").reader().buffered()
            val retry = ModelRequestRetry()
            var restored = false
            retry.capture(emptyList()) { restored = true }
            try {
                when (protocol) {
                    ProviderProtocol.RESPONSES -> ResponsesStream.read(reader, { false }) {}
                    ProviderProtocol.MESSAGES -> MessagesStream.read(reader, { false }) {}
                    else -> NativeCompletionStream.read(protocol, reader, { false }) {}
                }
                fail(label)
            } catch (failure: ModelRequestException) {
                assertEquals(label, expected, failure.failure)
                assertNull(label, failure.diagnostic!!.httpStatus)
                assertEquals(label, error.opt("code"), failure.diagnostic!!.providerDetail!!.code)
                assertEquals(label, error.opt("type"), failure.diagnostic!!.providerDetail!!.type)
                retry.failed(failure)
                assertTrue(label, retry.available)
                val enabled = FrozenReconnectAdapter.freeze(ReconnectSettings(), protocol).runnerPolicy()
                val disabled = FrozenReconnectAdapter.freeze(ReconnectSettings(ReconnectDurationPreset.NONE), protocol).runnerPolicy()
                assertTrue(label, failure.failure in enabled.failures)
                assertNotNull(label, enabled.budgetFactory)
                // The default policy lists TIMEOUT but has no budget and zero retries.
                assertEquals(label, 0, disabled.maxAttempts)
                assertNull(label, disabled.budgetFactory)
                if (expected != ModelFailure.TIMEOUT) assertFalse(label, failure.failure in disabled.failures)
                var sends = 0
                retry.replay { assertTrue(label, restored); sends++ }
                assertEquals(label, 1, sends)
                assertFalse(label, retry.available)
            }
        }
    }

    @Test fun overloadDoesNotOverrideRejectionsOrUseProse() {
        fun classify(type: String, code: String) = ProviderHttpFailure.event(JSONObject()
            .put("type", type).put("code", code).put("message", "Our servers are currently overloaded. Please try again later.")).failure
        assertEquals(ModelFailure.SERVER, classify("error", "server_is_overloaded"))
        assertEquals(ModelFailure.REQUEST, classify("error", "unknown"))
        assertEquals(ModelFailure.REQUEST, classify("invalid_request_error", "server_is_overloaded"))
        assertEquals(ModelFailure.PERMISSION, classify("permission_error", "server_is_overloaded"))
        assertEquals(ModelFailure.AUTHENTICATION, classify("service_unavailable_error", "invalid_api_key"))
        assertEquals(ModelFailure.CONTEXT_LIMIT, classify("service_unavailable_error", "context_length_exceeded"))
        assertEquals(ModelFailure.REQUEST, classify("service_unavailable_error", "unsupported_parameter"))
    }

    @Test fun sseRedactsRawInputBeforeUrlAndCredentialNormalizationAcrossThreeDecoders() {
        val input = "联系 Alice https://internal.invalid/A123"
        val error = JSONObject().put("code", "vendor_reject").put("message", "Rejected $input 林小姐 ZyX654321")
        val frames = listOf(
            ProviderProtocol.RESPONSES to JSONObject().put("type", "error").put("error", error),
            ProviderProtocol.MESSAGES to JSONObject().put("type", "error").put("error", JSONObject(error.toString()).put("type", "invalid_request_error")),
            ProviderProtocol.CHAT_COMPLETIONS to JSONObject().put("error", error),
            ProviderProtocol.GEMINI to JSONObject().put("error", error))
        for ((protocol, frame) in frames) {
            val trace = ProviderRequestTrace().also { it.inheritRedactions(listOf(input, "林小姐", "ZyX654321")) }
            val reader = trace.reader(("data: $frame\n\n").byteInputStream())
            try {
                when (protocol) {
                    ProviderProtocol.RESPONSES -> ResponsesStream.read(reader, { false }) {}
                    ProviderProtocol.MESSAGES -> MessagesStream.read(reader, { false }) {}
                    else -> NativeCompletionStream.read(protocol, reader, { false }) {}
                }
                fail("expected provider failure")
            } catch (failure: ModelRequestException) {
                for (secret in listOf("Alice", "internal.invalid", "林小姐", "ZyX654321")) assertFalse(protocol.name + secret, failure.detailedMessage.contains(secret))
                assertEquals("vendor_reject", failure.diagnostic!!.providerDetail!!.code)
            }
        }
    }
    @Test fun requestCollectionIncludesShortChineseAndFailsClosedAtItsBound() {
        val request = JSONObject().put("input", "林小姐")
        assertTrue(providerRequestRedactions(request).contains("林小姐"))
        val array = org.json.JSONArray(); repeat(8194) { array.put("value$it") }
        assertTrue("" in providerRequestRedactions(JSONObject().put("input", array)))
    }
    @Test fun resumedRequestReusesOriginalPostRedactionsBeforeHttpErrorParsing() {
        val input = "联系 Alice https://internal.invalid/A123"
        val error = ProviderHttpFailure.from(Connection(503, JSONObject().put("error", JSONObject().put("message", input)).toString()),
            503, { false }, extraRedactions = listOf(input))
        assertFalse(error.detailedMessage.contains("Alice")); assertFalse(error.detailedMessage.contains("internal.invalid"))
    }
}
