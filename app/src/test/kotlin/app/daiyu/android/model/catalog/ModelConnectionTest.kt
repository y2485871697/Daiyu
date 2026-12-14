package app.daiyu.android.model.catalog

import app.daiyu.android.model.ProviderProtocol
import app.daiyu.android.storage.ModelSettings
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLException

class ModelConnectionTest {
    private fun draft(protocol: ProviderProtocol = ProviderProtocol.RESPONSES) =
        ModelSettings("https://draft.invalid", "", "draft-secret-canary", false, protocol = protocol)
    private class Connection(url: URL, private val status: Int, private val body: String) : HttpURLConnection(url) {
        var closed = false
        val output = ByteArrayOutputStream()
        override fun getOutputStream() = output
        override fun getErrorStream() = body.byteInputStream()
        override fun connect() = Unit
        override fun disconnect() { closed = true }
        override fun usingProxy() = false
        override fun getResponseCode() = status
        override fun getInputStream() = body.byteInputStream()
    }
    @Test fun testsTheExactUnsavedDraftForEveryProtocolWithoutReadingSavedCredentials() {
        for (protocol in listOf(ProviderProtocol.RESPONSES, ProviderProtocol.MESSAGES,
            ProviderProtocol.CHAT_COMPLETIONS, ProviderProtocol.GEMINI)) {
            lateinit var connection: Connection
            val body = if (protocol == ProviderProtocol.GEMINI) """{"models":[{"name":"models/test"}]}"""
                else """{"data":[{"id":"test"}]}"""
            val service = ModelCatalogService({ error("must not read saved credentials") }, RemoteModelFetcher { url ->
                Connection(url, 200, body).also { connection = it }
            })
            assertEquals(ModelConnectionResult.Connected(1), service.testDraft(draft(protocol)) { false })
            assertEquals("https://draft.invalid/" + if (protocol == ProviderProtocol.GEMINI) "v1beta/models" else "v1/models", connection.url.toString())
            val header = when (protocol) {
                ProviderProtocol.MESSAGES -> "x-api-key"
                ProviderProtocol.GEMINI -> "x-goog-api-key"
                else -> "Authorization"
            }
            assertEquals(if (header == "Authorization") "Bearer draft-secret-canary" else "draft-secret-canary", connection.getRequestProperty(header))
            assertTrue(connection.closed); assertFalse(connection.instanceFollowRedirects)
        }
    }
    @Test fun arkPlanProbesTheSelectedOfficialRouteWithNoModelOrPrompt() {
        val origin = "https://ark.cn-beijing.volces.com"
        val cases = listOf(
            Triple(ProviderProtocol.RESPONSES, "/api/plan/v3", "/api/plan/v3/responses"),
            Triple(ProviderProtocol.RESPONSES, "/api/plan/v3/responses/", "/api/plan/v3/responses"),
            Triple(ProviderProtocol.CHAT_COMPLETIONS, "/api/plan/v3", "/api/plan/v3/chat/completions"),
            Triple(ProviderProtocol.MESSAGES, "/api/plan", "/api/plan/v1/messages"),
            Triple(ProviderProtocol.MESSAGES, "/api/plan/v1/messages", "/api/plan/v1/messages"),
        )
        for ((protocol, path, probe) in cases) {
            val (kind, base) = when (protocol) {
                ProviderProtocol.MESSAGES -> "anthropic" to "/api/plan"
                ProviderProtocol.CHAT_COMPLETIONS -> "openai-compatible" to "/api/plan/v3"
                else -> "openai" to "/api/plan/v3"
            }
            val docs = """
                ${"```"}json
                {"provider":{"volcengine-agent-plan":{"kind":"$kind","options":{"baseURL":"$origin$base"},
                    "models":{"first":{},"second":{}}}}}
                ${"```"}
            """.trimIndent()
            val connections = mutableListOf<Connection>()
            val service = ModelCatalogService({ error("never use saved credentials") }, RemoteModelFetcher { url ->
                val response = if (connections.isEmpty()) Connection(url, 400,
                    """{"error":{"code":"MissingParameter","param":"","message":"The request failed because it is missing `model` parameter. Request id: private-canary"}}""")
                else Connection(url, 200, docs)
                response.also { connections.add(it) }
            })
            val result = service.testDraft(draft(protocol).copy(endpoint = origin + path, model = "unverified-model")) { false }
            assertEquals(ModelConnectionResult.Connected(2), result)
            assertEquals(2, connections.size)
            val (connection, catalog) = connections
            assertEquals(ArkPlanPublicCatalog.SOURCE, catalog.url.toString())
            assertEquals("GET", catalog.requestMethod)
            assertNull(catalog.getRequestProperty("Authorization"))
            assertNull(catalog.getRequestProperty("x-api-key"))
            assertFalse(catalog.instanceFollowRedirects)
            assertTrue(catalog.closed)
            assertEquals(origin + probe, connection.url.toString())
            assertEquals("POST", connection.requestMethod)
            assertEquals("{}", connection.output.toString("UTF-8"))
            assertEquals("application/json", connection.getRequestProperty("Content-Type"))
            assertEquals("Bearer draft-secret-canary", connection.getRequestProperty("Authorization"))
            assertNull(connection.getRequestProperty("x-api-key"))
            assertFalse(connection.instanceFollowRedirects)
            assertTrue(connection.closed)
            assertFalse(result.toString().contains("private-canary"))
        }
    }

    @Test fun arkPlanCatalogFailuresKeepAuthenticationButDoNotMaskCancellation() {
        val plan = draft().copy(endpoint = "https://ark.cn-beijing.volces.com/api/plan/v3")
        for (scenario in listOf("unavailable", "malformed", "timeout", "cancel")) {
            var cancelled = false
            var calls = 0
            val service = ModelCatalogService({ error("no saved credentials") }, RemoteModelFetcher { url ->
                calls++
                if (calls == 1) Connection(url, 400, """{"error":{"code":"MissingParameter","param":"model"}}""")
                else when (scenario) {
                    "unavailable" -> Connection(url, 503, "")
                    "malformed" -> Connection(url, 200, "not a catalog")
                    else -> {
                        cancelled = scenario == "cancel"
                        throw SocketTimeoutException()
                    }
                }
            })
            val expected = if (scenario == "cancel") ModelConnectionResult.Failed(RemoteModelFailure.CANCELLED)
                else ModelConnectionResult.ArkPlanAuthenticated
            assertEquals(expected, service.testDraft(plan) { cancelled })
            assertEquals(2, calls)
        }
    }

    @Test fun arkPlanRequiresTheExactValidationResponseAndPreservesFailures() {
        val plan = draft().copy(endpoint = "https://ark.cn-beijing.volces.com/api/plan/v3")
        for ((status, reason) in listOf(401 to RemoteModelFailure.AUTHENTICATION, 403 to RemoteModelFailure.PERMISSION,
            400 to RemoteModelFailure.REQUEST, 200 to RemoteModelFailure.PROTOCOL, 307 to RemoteModelFailure.REDIRECT)) {
            var count = 0
            val service = ModelCatalogService({ error("no fallback") }, RemoteModelFetcher { url ->
                count++
                Connection(url, status, """{"error":{"code":"MissingParameter","param":"input","message":"private-canary"}}""")
            })
            assertEquals(ModelConnectionResult.Failed(reason, status), service.testDraft(plan) { false })
            assertEquals(1, count)
        }
        val never = ModelCatalogService({ error("no fallback") }, RemoteModelFetcher { error("must not connect") })
        assertEquals(ModelConnectionResult.Failed(RemoteModelFailure.CANCELLED), never.testDraft(plan) { true })
        assertEquals(ModelConnectionResult.Failed(RemoteModelFailure.INVALID_ENDPOINT),
            never.testDraft(plan.copy(protocol = ProviderProtocol.MESSAGES)) { false })
        assertEquals(ModelConnectionResult.Failed(RemoteModelFailure.INVALID_ENDPOINT),
            never.testDraft(plan.copy(responsesPath = "/other")) { false })
    }

    @Test fun meteredArkAndSimilarHostsKeepTheCatalogGet() {
        for (endpoint in listOf("https://ark.cn-beijing.volces.com/api/v3", "https://ark.cn-beijing.volces.com.example.invalid/api/plan/v3")) {
            lateinit var captured: Connection
            val service = ModelCatalogService({ error("no fallback") }, RemoteModelFetcher { url ->
                Connection(url, 200, """{"data":[]}""").also { captured = it }
            })
            assertEquals(ModelConnectionResult.Connected(0), service.testDraft(draft().copy(endpoint = endpoint)) { false })
            assertEquals("$endpoint/models", captured.url.toString())
            assertEquals("GET", captured.requestMethod)
        }
    }

    @Test fun emptyPublicDirectoryIsSuccessNotAuthenticationEvidence() {
        val service = ModelCatalogService({ error("saved source") }, RemoteModelFetcher { url -> Connection(url, 200, """{"data":[]}""") })
        assertEquals(ModelConnectionResult.Connected(0), service.testDraft(draft().copy(apiKey = "")) { false })
    }
    @Test fun preservesTypedHttpFailuresAndReturnsNoSensitiveDetails() {
        for ((status, reason) in listOf(401 to RemoteModelFailure.AUTHENTICATION, 403 to RemoteModelFailure.PERMISSION,
            404 to RemoteModelFailure.ENDPOINT, 408 to RemoteModelFailure.TIMEOUT, 429 to RemoteModelFailure.RATE_LIMIT,
            500 to RemoteModelFailure.SERVER, 302 to RemoteModelFailure.REDIRECT)) {
            val service = ModelCatalogService({ error("saved source") }, RemoteModelFetcher { url -> Connection(url, status, "secret-body-canary") })
            val result = service.testDraft(draft()) { false }
            assertEquals(ModelConnectionResult.Failed(reason, status), result)
            assertFalse(result.toString().contains("secret")); assertFalse(result.toString().contains("draft.invalid"))
        }
    }
    @Test fun preservesTlsTimeoutAndMalformedResponseFailures() {
        for ((failure, expected) in listOf(SSLException("private-canary") to RemoteModelFailure.TLS,
            SocketTimeoutException("private-canary") to RemoteModelFailure.TIMEOUT)) {
            val service = ModelCatalogService({ error("saved source") }, RemoteModelFetcher { throw failure })
            assertEquals(ModelConnectionResult.Failed(expected), service.testDraft(draft()) { false })
        }
        val malformed = ModelCatalogService({ error("saved source") }, RemoteModelFetcher { url -> Connection(url, 200, "bad-json-private-canary") })
        assertEquals(ModelConnectionResult.Failed(RemoteModelFailure.PROTOCOL), malformed.testDraft(draft()) { false })
    }
    @Test fun cancellationAndInvalidEndpointDoNotOpenAConnection() {
        val service = ModelCatalogService({ error("saved source") }, RemoteModelFetcher { error("must not connect") })
        assertEquals(ModelConnectionResult.Failed(RemoteModelFailure.CANCELLED), service.testDraft(draft()) { true })
        assertEquals(ModelConnectionResult.Failed(RemoteModelFailure.INVALID_ENDPOINT), service.testDraft(draft().copy(endpoint = "http://draft.invalid:65536")) { false })
    }
    @Test fun cancellationTakesPriorityOverAConcurrentTransportFailure() {
        val cancelled = AtomicBoolean(false)
        val service = ModelCatalogService({ error("saved source") }, RemoteModelFetcher {
            cancelled.set(true); throw SSLException("private-canary")
        })
        assertEquals(ModelConnectionResult.Failed(RemoteModelFailure.CANCELLED), service.testDraft(draft(), cancelled::get))
    }
}
