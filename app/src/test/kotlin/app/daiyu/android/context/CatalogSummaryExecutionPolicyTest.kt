package app.daiyu.android.context

import app.daiyu.android.model.ProviderProtocol
import app.daiyu.android.model.ProviderRequestOptions
import app.daiyu.android.storage.ModelSettings
import org.junit.Assert.*
import org.junit.Test

class CatalogSummaryExecutionPolicyTest {
    private val binding = SummaryModelBinding("summary-provider", "summary-only")
    private fun settings() = ModelSettings("https://summary.invalid", "summary-only", "synthetic-key", true,
        deviceStatusEnabled = true, contextWindowOverride = 32768)

    @Test fun defaultChatSummaryKeepsFrozenIdentityAndProjectsChatOptions() {
        val settings = ModelSettings("https://api.openai.com/v1/responses", "chat-model", "fixture-key",
            batteryEnabled = true, deviceStatusEnabled = true, contextWindowOverride = 64000,
            requestOptions = ProviderRequestOptions(
                customBody = """{"reasoning":{"effort":"low"},"max_output_tokens":9000,"temperature":0.5}""",
                openAiWebSearchEnabled = true))
        val snapshot = settings.requestSnapshot()
        val result = CatalogSummaryExecutionPolicy.chatConfiguration(snapshot, 32000)
        assertEquals(snapshot.endpoint, result.provider.endpoint)
            assertFalse(result.provider.requestOptions.openAiWebSearchEnabled)
            assertFalse(result.provider.requestOptions.customBody.contains("reasoning"))
            assertTrue(snapshot.requestOptions.customBody.contains("reasoning"))
        assertEquals(snapshot.protocol, result.provider.protocol)
        assertEquals(snapshot.model, result.provider.model)
        assertEquals(snapshot.apiKey, result.provider.apiKey)
        assertEquals(32000L, result.contextWindowTokens)
        assertFalse(result.provider.batteryEnabled); assertFalse(result.provider.deviceStatusEnabled)
        assertFalse(result.provider.requestOptions.openAiWebSearchEnabled)
        val body = org.json.JSONObject(result.provider.requestOptions.customBody)
        assertEquals(setOf("temperature"), body.keys().asSequence().toSet())
        assertTrue(snapshot.requestOptions.customBody.contains("reasoning"))
    }

    @Test fun oauthChatAndExplicitCatalogSummaryKeepTheSameCredentialReferenceWithoutApiKey() {
        val auth = app.daiyu.android.model.oauth.CodexAuth(java.util.UUID.randomUUID().toString())
        val settings = settings().copy(endpoint = app.daiyu.android.model.oauth.CodexOAuthProtocol.BASE_URL,
            responsesPath = "/responses", apiKey = "", oauth = auth, requestOptions = ProviderRequestOptions(
                customBody = """{"reasoning":{"effort":"high"},"max_output_tokens":9000}""", openAiWebSearchEnabled = true))
        val snapshot = settings.requestSnapshot()
        val candidates = listOf(
            CatalogSummaryExecutionPolicy.chatConfiguration(snapshot, 32000) to 8000,
            CatalogSummaryExecutionPolicy.configuration(binding, CatalogSummaryExecutionPolicy.summarySettings(settings)) to 8192,
        )
        for ((result, expectedOutput) in candidates) {
            assertEquals(auth, result.provider.oauth); assertEquals("", result.provider.apiKey)
            assertEquals(snapshot.endpoint, result.provider.endpoint)
            assertFalse(result.provider.requestOptions.openAiWebSearchEnabled)
            assertFalse(result.provider.requestOptions.customBody.contains("reasoning"))
            assertTrue(snapshot.requestOptions.customBody.contains("reasoning"))
            assertEquals(expectedOutput, result.maxOutputTokens)
        }
    }

    @Test fun defaultSummaryPreservesTheFrozenEffectiveWireModel() {
        val source = settings().copy(model = "configured-A", contextWindowOverride = null,
            requestOptions = ProviderRequestOptions(customBody = """{"model":"wire-B"}"""))
        val snapshot = source.requestSnapshot()
        val result = CatalogSummaryExecutionPolicy.chatConfiguration(snapshot, 32000)
        assertEquals("wire-B", result.provider.model)
        assertEquals("wire-B", result.apiModel)
        assertEquals("configured-A", snapshot.model)
        assertEquals("wire-B", org.json.JSONObject(snapshot.requestOptions.customBody).getString("model"))
    }

    @Test fun blankSummaryWindowIsUnlimitedWithoutChangingProviderOrWireLimits() {
        val source = settings().copy(contextWindowOverride = null)
        val config = CatalogSummaryExecutionPolicy.configuration(binding,
            CatalogSummaryExecutionPolicy.summarySettings(source))
        assertNull(config.provider.contextWindowOverride)
        assertEquals(Long.MAX_VALUE, config.contextWindowTokens)
        assertEquals(16_384, config.maxOutputTokens)
        assertEquals(Long.MAX_VALUE - config.maxOutputTokens - config.providerOverheadTokens,
            config.inputBudgetTokens)
        val resolver = ProviderSummaryModelResolver({ config })
        val bound = requireNotNull(resolver.resolve(binding))
        assertEquals(32_768, bound.outputPolicy?.retryLimit(config.maxOutputTokens))
        assertEquals(DaiyuCompaction.MAX_INPUT_BYTES, bound.inputLimitBytes)
    }

    @Test fun blankWindowKeepsFirstPriorityAndDoesNotBorrowChatCapacity() {
        val preferred = settings().copy(contextWindowOverride = null)
        val visited = mutableListOf<SummaryModelBinding>()
        val selected = resolveSummaryQueue(listOf(binding, SummaryModelBinding("backup", "other")), null, {}) { item, _ ->
            visited += item
            val config = CatalogSummaryExecutionPolicy.childConfiguration(settings().requestSnapshot(), 8192L, item) {
                CatalogSummaryExecutionPolicy.configuration(it, preferred)
            }
            requireNotNull(ProviderSummaryModelResolver({ config }).resolve(item))
        }
        assertEquals(listOf(binding), visited)
        assertEquals(binding, selected.binding)
        assertEquals(Long.MAX_VALUE, selected.contextWindowTokens)
    }

    @Test fun selectedCapacityAndTriStateAreFrozenWithoutChangingOriginalSettings() {
        for (protocol in listOf(ProviderProtocol.RESPONSES, ProviderProtocol.MESSAGES))
            for (reasoning in listOf<Boolean?>(null, false, true)) {
                val source = settings().copy(protocol = protocol, reasoningOverride = reasoning, visionOverride = false)
                val config = CatalogSummaryExecutionPolicy.configuration(binding, source)
                assertEquals(32768L, config.contextWindowTokens)
                assertEquals(config.contextWindowTokens - config.maxOutputTokens - config.reasoningReserveTokens - config.providerOverheadTokens,
                    config.inputBudgetTokens)
                assertEquals(8192, config.maxOutputTokens)
                assertEquals(reasoning, config.provider.reasoningOverride)
                assertEquals(false, config.provider.visionOverride)
                assertFalse(config.provider.asModelSettings().batteryEnabled)
                assertFalse(config.provider.asModelSettings().deviceStatusEnabled)
                assertTrue(source.batteryEnabled && source.deviceStatusEnabled)
                assertEquals(source.apiKey, config.provider.asModelSettings().apiKey)
            }
    }

    @Test fun InsufficientCapacityAndCustomOverridesAreRejected() {
        val invalid = listOf(settings().copy(contextWindowOverride = 512),
            settings().copy(requestOptions = ProviderRequestOptions(customBody = """{"max_output_tokens":99999}""")),
            settings().copy(requestOptions = ProviderRequestOptions(customBody = """{"model":"other"}""")))
        for (source in invalid) {
            var rejected = false
            try { CatalogSummaryExecutionPolicy.configuration(binding, source) } catch (_: IllegalArgumentException) { rejected = true }
            assertTrue(rejected)
        }
        val large = CatalogSummaryExecutionPolicy.configuration(binding, settings().copy(contextWindowOverride = Int.MAX_VALUE))
        assertEquals(large.contextWindowTokens - large.maxOutputTokens - large.providerOverheadTokens, large.inputBudgetTokens)
    }
}
