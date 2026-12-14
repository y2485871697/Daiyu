package app.daiyu.android.domain

import org.junit.Assert.*
import org.junit.Test

class ResponsesEndpointTest {
    @Test fun baseAndFullAddressesResolveWithoutProbing() {
        assertEquals("http://example.invalid:8080/v1/responses", responsesEndpoint("http://example.invalid:8080/v1/"))
        for (address in listOf("https://example.invalid", "https://example.invalid/"))
            assertEquals("https://example.invalid/v1/responses", responsesEndpoint(address))
        for (address in listOf("https://example.invalid/v1", "https://example.invalid/v1/"))
            assertEquals("https://example.invalid/v1/responses", responsesEndpoint(address))
        for (address in listOf("https://example.invalid/v1/responses", "https://example.invalid/custom/responses", "https://example.invalid/custom"))
            assertEquals(address, responsesEndpoint(address))
        assertEquals("https://example.invalid/api/responses", responsesEndpoint("https://example.invalid/api/", "/responses"))
        assertEquals("https://example.invalid/responses", responsesEndpoint("https://example.invalid", "/responses"))
    }
    @Test fun arkPlanUsesResponsesOnTheSameSubscriptionPrefix() {
        val base = "https://ark.cn-beijing.volces.com/api/plan/v3"
        assertEquals("$base/responses", responsesEndpoint(base))
        assertEquals("$base/responses", responsesEndpoint("$base/"))
        assertEquals("$base/responses", responsesEndpoint("$base/responses"))
        assertEquals("$base/custom", responsesEndpoint(base, "/custom"))
        // Don't change explicit URLs or the independent metered route.
        val metered = "https://ark.cn-beijing.volces.com/api/v3"
        assertEquals(metered, responsesEndpoint(metered))
        val other = "https://example.invalid/api/plan/v3"
        assertEquals(other, responsesEndpoint(other))
    }
    @Test fun unsafeAddressesAndWrongProtocolAreRejected() {
        for (address in listOf("ftp://example.invalid", "http://example.invalid:0", "https://key@example.invalid", "https://example.invalid?key=secret",
            "https://example.invalid/#key", "https://example.invalid/v1/chat/completions")) {
            try { responsesEndpoint(address);fail(address) } catch (_: IllegalArgumentException) { }
        }
        for (path in listOf("responses", "//other.invalid/responses", "/responses?key=secret", "/responses#key", "https://other.invalid/responses")) {
            try { responsesEndpoint("https://example.invalid", path);fail(path) } catch (_: IllegalArgumentException) { }
        }
    }
    @Test fun finalPathAndMalformedUrisAreRejectedWithoutInputLeak() {
        for(path in listOf("/chat/completions","/chat/completions/","/chat/%63ompletions")) {
            try {responsesEndpoint("https://example.invalid/v1",path);fail("wrong protocol accepted")}
            catch(_:IllegalArgumentException) {}
        }
        for(address in listOf("https://example.invalid:65536","https://example.invalid/%synthetic-secret","https://example.invalid/with space")) {
            try {responsesEndpoint(address);fail("invalid URI accepted")}
            catch(failure:IllegalArgumentException) {assertFalse(failure.message.orEmpty().contains("synthetic-secret"))}
        }
        try {responsesEndpoint("https://example.invalid","/responses?key=synthetic-secret%");fail("invalid path accepted")}
        catch(failure:IllegalArgumentException) {assertFalse(failure.message.orEmpty().contains("synthetic-secret"))}
        assertEquals("HTTPS://example.invalid/v1/responses",responsesEndpoint("HTTPS://example.invalid"))
    }

}
