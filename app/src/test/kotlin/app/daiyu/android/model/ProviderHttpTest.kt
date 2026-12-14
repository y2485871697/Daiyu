package app.daiyu.android.model

import app.daiyu.android.domain.*
import app.daiyu.android.model.catalog.*
import app.daiyu.android.model.oauth.CodexAuth
import app.daiyu.android.storage.ModelSettings
import app.daiyu.android.ui.screens.settings.ModelSettingsDraftUi
import app.daiyu.android.ui.screens.settings.inlineFieldsSaveError
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import java.net.URL
import java.util.UUID
import java.util.concurrent.TimeUnit

class ProviderHttpTest {
    private val base = "http://provider.example:8080"
    private fun approved(url: String = base) = ModelSettings(url, "fixture", "fixture-key", false, approvedHttpBase = url)

    @Test fun allProtocolsRequireExactApprovalAndKeepItThroughRunSnapshot() {
        for ((protocol, path) in mapOf(ProviderProtocol.RESPONSES to "/v1/responses",
            ProviderProtocol.MESSAGES to "/v1/messages", ProviderProtocol.CHAT_COMPLETIONS to "/v1/chat/completions",
            ProviderProtocol.GEMINI to "/v1beta/models/fixture:streamGenerateContent?alt=sse")) {
            val settings = approved().copy(protocol = protocol)
            val frozen = settings.requestSnapshot().asModelSettings()
            assertEquals(settings, frozen)
            assertEquals(base + path, frozen.requestEndpoint())
            assertThrows(IllegalArgumentException::class.java) { settings.copy(approvedHttpBase = null).requestSnapshot() }
            for (other in listOf("$base/v1", "http://provider.example:8081", "http://other.example:8080")) {
                val changed = settings.copy(endpoint = other)
                assertThrows(IllegalArgumentException::class.java) { changed.validateConnection() }
                assertThrows(RemoteModelException::class.java) { catalogRequest(changed) }
            }
        }
    }

    @Test fun baseEditClearsApprovalAndBlocksSavingEvenIfAddressIsChangedBack() {
        val draft = ModelSettingsDraftUi(endpoint = base)
        assertTrue(draft.needsHttpApproval)
        assertTrue(draft.inlineFieldsSaveError().orEmpty().contains("HTTP"))
        val allowed = draft.copy(approvedHttpBase = base)
        assertNull(allowed.inlineFieldsSaveError())
        assertTrue(allowed.editBaseUrl("$base/a").editBaseUrl(base).needsHttpApproval)
        assertFalse(allowed.editBaseUrl("https://provider.example").needsHttpApproval)
    }

    @Test fun approvalNeverAllowsOtherAuthoritiesMalformedBasesOrOAuth() {
        for (bad in listOf("http://user@provider.example", "$base?q=test", "$base#fragment", "$base/../route",
            "http://provider.example:65536", "http://provider.example:0", "ftp://provider.example")) {
            assertThrows(IllegalArgumentException::class.java) { approved(bad).validateConnection() }
        }
        assertThrows(IllegalArgumentException::class.java) { ApprovedHttpConnection(URL("http://other.example/v1"), base) }
        assertThrows(IllegalArgumentException::class.java) { ApprovedHttpConnection(URL("$base/b"), "$base/a") }
        assertThrows(IllegalArgumentException::class.java) {
            approved().copy(apiKey = "", oauth = CodexAuth(UUID.randomUUID().toString())).validateConnection()
        }
    }

    @Test fun catalogUsesApprovedOriginAndNeverFollowsRedirect() {
        MockWebServer().use { server ->
            val url = server.url("/prefix/v1/responses").newBuilder().host("127.0.0.1").build().toString()
            val settings = approved(url)
            val service = ModelCatalogService({ settings })
            assertEquals(ModelConnectionResult.Failed(RemoteModelFailure.INVALID_ENDPOINT),
                service.testDraft(settings.copy(approvedHttpBase = null)) { false })
            assertEquals(0, server.requestCount)
            server.enqueue(MockResponse().setChunkedBody("""{"data":[{"id":"fixture"}]}""", 3))
            assertEquals("fixture", service.fetchSaved().single().id)
            val request = requireNotNull(server.takeRequest(2, TimeUnit.SECONDS))
            assertEquals("/prefix/v1/models", request.path)
            assertEquals("Bearer fixture-key", request.getHeader("Authorization"))
            server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", server.url("/never")))
            server.enqueue(MockResponse().setBody("must not run"))
            assertEquals(ModelConnectionResult.Failed(RemoteModelFailure.REDIRECT, 307), service.testDraft(settings) { false })
            assertEquals(2, server.requestCount)
        }
    }

    @Test fun realChatRequestStreamsChunkedReplyExactlyOnce() {
        MockWebServer().use { server ->
            val url = server.url("/").newBuilder().host("127.0.0.1").build().toString()
            val settings = approved(url).copy(protocol = ProviderProtocol.CHAT_COMPLETIONS)
            val frame = """{"choices":[{"index":0,"delta":{"content":"你好"},"finish_reason":"stop"}]}"""
            server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream")
                .setChunkedBody("data: $frame\n\ndata: [DONE]\n\n", 3))
            val history = listOf(Message(MessageId("u"), ConversationId("c"), RunId("r"), "user",
                listOf(MessageBlock.Text("u", "question")), RunStatus.COMPLETED))
            val events = mutableListOf<ModelEvent>()
            NativeCompletionModel(settings.requestSnapshot()).open(history).next(emptyList()) { events.add(it) }
            assertEquals("你好", events.filterIsInstance<ModelEvent.TextFinal>().single().text)
            val request = requireNotNull(server.takeRequest(2, TimeUnit.SECONDS))
            assertEquals("POST", request.method)
            assertEquals("/v1/chat/completions", request.path)
            assertEquals("Bearer fixture-key", request.getHeader("Authorization"))
            assertTrue(request.body.readUtf8().contains("question"))
            assertEquals(1, server.requestCount)
        }
    }
}
