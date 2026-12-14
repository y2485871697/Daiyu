package app.daiyu.android.domain

import org.junit.Assert.*
import org.junit.Test

class MessagesEndpointTest {
    @Test fun baseAndExplicitPathsResolveWithoutProbing() {
        assertEquals("http://example.invalid:8080/v1/messages", messagesEndpoint("http://example.invalid:8080/v1/"))
        for (address in listOf("https://example.invalid", "https://example.invalid/", "https://example.invalid/v1", "https://example.invalid/v1/"))
            assertEquals("https://example.invalid/v1/messages", messagesEndpoint(address))
        assertEquals("https://example.invalid/gateway/messages", messagesEndpoint("https://example.invalid/gateway/messages/"))
        assertEquals("HTTPS://example.invalid/v1/messages", messagesEndpoint("HTTPS://example.invalid"))
    }
    @Test fun arkPlanBasesResolveToMessagesOnlyOnTheOfficialOrigin() {
        val origin = "https://ark.cn-beijing.volces.com"
        for (path in listOf("/api/plan", "/api/plan/", "/api/plan/v1", "/api/plan/v1/messages/")) {
            assertEquals("$origin/api/plan/v1/messages", messagesEndpoint(origin + path))
        }
        for (base in listOf("$origin:8443/api/plan", "$origin/api/plan-extra",
            "$origin/api/%70lan", "https://ark.cn-beijing.volces.com.example.invalid/api/plan")) {
            assertEquals(base, messagesEndpoint(base))
        }
    }
    @Test fun wrongProtocolsUnsafeAndMalformedEndpointsAreRejectedWithoutLeaking() {
        for (address in listOf("ftp://example.invalid", "http://example.invalid:0", "https://secret@example.invalid", "https://example.invalid?key=secret", "https://example.invalid/#secret", "https://example.invalid/v1/responses/", "https://example.invalid/v1/chat/completions", "https://example.invalid/v1/%72esponses", "https://example.invalid:65536", "https://example.invalid/%synthetic-secret")) {
            try { messagesEndpoint(address); fail("invalid endpoint accepted") }
            catch (failure: IllegalArgumentException) { assertFalse(failure.message.orEmpty().contains("synthetic-secret")) }
        }
    }
}
