package app.daiyu.android.model

import app.daiyu.android.domain.ToolDefinition
import app.daiyu.android.model.catalog.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ModelNativeSearchSupportTest {
    private val tool = ToolDefinition("lookup", "Lookup", "{\"type\":\"object\",\"properties\":{}}")
    private val endpoint = "https://api.x.ai/v1"

    @Test fun bothPreferencesRoundTripAndLegacyMasterKeepsItsMeaning() {
        for (master in listOf(false, true)) for (native in listOf(false, true)) {
            val options = ProviderRequestOptions(openAiWebSearchEnabled = master, preferNativeSearch = native)
            assertEquals(options, ProviderRequestOptions.decode(options.encode()))
            assertEquals(master, options.searchToolsEnabled)
            assertEquals(master && native, options.nativeSearchRequested)
            assertEquals(master && native, options.nativeSearchEnabled(ProviderProtocol.RESPONSES, "grok-4", endpoint, listOf(tool)))
        }
        val legacy = JSONObject(ProviderRequestOptions(openAiWebSearchEnabled = true).encode()).apply { remove("prefer_native_search") }
        assertTrue(ProviderRequestOptions.decode(legacy.toString()).preferNativeSearch)
        assertFalse(ProviderRequestOptions.decode(null).searchToolsEnabled)
        assertTrue(ProviderRequestOptions.decode(null).preferNativeSearch)
        for (invalid in listOf<Any>("true", 1, JSONObject.NULL, JSONArray())) {
            assertThrows(IllegalStateException::class.java) {
                ProviderRequestOptions.decode(legacy.put("prefer_native_search", invalid).toString())
            }
        }
    }

    @Test fun catalogUpdatesAndTurningMasterOffPreserveNativePreference() {
        val original = CatalogModelEdit("grok-4", "Grok", searchTools = true, preferNativeSearch = false).newRecord()
        val off = CatalogModelEdit.from(original).copy(searchTools = false).applyTo(original)
        val reopened = CatalogModelParametersCodec.decode(CatalogModelParametersCodec.encode(off.settings))
        assertFalse(reopened.requestOptions.searchToolsEnabled)
        assertFalse(reopened.requestOptions.preferNativeSearch)
        val updated = CatalogModelParameters.updated(app.daiyu.android.storage.ModelSettings(endpoint, "grok-4", "synthetic", false), off)
        assertFalse(updated.settings.requestOptions.searchToolsEnabled)
        assertFalse(updated.settings.requestOptions.preferNativeSearch)
        assertTrue(CatalogModelEdit("new", "New").preferNativeSearch)
    }

    @Test fun customBodyCannotReenableSearchAfterEffectivePolicyDisablesIt() {
        val custom = """{"enable_search":true,"enable_enhancement":true,"web_search":{"enable":true}}"""
        val options = ProviderRequestOptions(customBody = custom, openAiWebSearchEnabled = true)
        val base = app.daiyu.android.storage.ModelSettings("https://dashscope.aliyuncs.com/compatible-mode/v1", "qwen-plus", "synthetic", false,
            protocol = ProviderProtocol.CHAT_COMPLETIONS, requestOptions = options)
        val variants = listOf(base.copy(requestOptions = options.copy(openAiWebSearchEnabled = false)),
            base.copy(requestOptions = options.copy(preferNativeSearch = false)), base.copy(model = "unsupported"))
        for (settings in variants) {
            val body = settings.requestOptions.apply(NativeCompletionRequest.body(settings, JSONArray(), listOf(tool), null),
                settings.protocol, settings.requestOptions.nativeSearchEnabled(settings.protocol, settings.model, settings.endpoint, listOf(tool)))
            for (field in listOf("enable_search", "enable_enhancement", "web_search")) assertFalse(body.has(field))
            assertEquals(custom, settings.requestOptions.customBody)
            assertEquals("lookup", body.getJSONArray("tools").getJSONObject(0).getJSONObject("function").getString("name"))
        }
    }

    @Test fun preferenceOffOrUnsupportedNeverSendsNativeChatFields() {
        val base = app.daiyu.android.storage.ModelSettings("https://dashscope.aliyuncs.com/compatible-mode/v1", "qwen-plus", "synthetic", false,
            protocol = ProviderProtocol.CHAT_COMPLETIONS,
            requestOptions = ProviderRequestOptions(openAiWebSearchEnabled = true, preferNativeSearch = false))
        for (settings in listOf(base, base.copy(model = "unknown", requestOptions = base.requestOptions.copy(preferNativeSearch = true)))) {
            val body = NativeCompletionRequest.body(settings, JSONArray(), listOf(tool), null)
            assertFalse(body.has("enable_search"))
            assertFalse(body.has("web_search_options"))
            assertEquals("lookup", body.getJSONArray("tools").getJSONObject(0).getJSONObject("function").getString("name"))
        }
    }

    @Test fun searchAvailabilityDependsOnProtocolNotModelNamesOrHosts() {
        val hosts = listOf("https://api.openai.com/v1", "https://api.deepseek.com/anthropic",
            "https://api.x.ai/v1", "https://dashscope.aliyuncs.com/compatible-mode/v1",
            "https://ark.cn-beijing.volces.com/api/v3", "https://generativelanguage.googleapis.com/v1beta",
            "https://api.anthropic.com/v1", "https://custom.invalid/v1", "https://api.mistral.ai/v1")
        for (host in hosts) for (model in listOf("unlisted-model", "gpt-6.1-sol", "deepseek-v4.1-flash",
            "custom/alias", "glm-unknown", "gpt-image-1", "", " ")) {
            for (protocol in ProviderProtocol.entries) {
                val expected = protocol in setOf(ProviderProtocol.RESPONSES, ProviderProtocol.MESSAGES, ProviderProtocol.GEMINI)
                assertEquals("$protocol/$host/$model", expected, ModelNativeSearchSupport.supports(protocol, model, host))
                assertEquals(expected, ProviderRequestOptions(openAiWebSearchEnabled = true)
                    .nativeSearchEnabled(protocol, model, host, listOf(tool)))
                assertFalse(ProviderRequestOptions(openAiWebSearchEnabled = true, preferNativeSearch = false)
                    .nativeSearchEnabled(protocol, model, host, listOf(tool)))
            }
        }
    }

    @Test fun geminiSearchCoexistsWithFunctionsAndMessagesProtectsTheServerToolName() {
        val options = ProviderRequestOptions(openAiWebSearchEnabled = true)
        assertTrue(options.nativeSearchEnabled(ProviderProtocol.GEMINI, "custom-alias", "https://proxy.invalid", listOf(tool)))
        assertFalse(options.nativeSearchEnabled(ProviderProtocol.MESSAGES, "custom-alias", "https://proxy.invalid",
            listOf(tool.copy(name = "web_search"))))
        assertTrue(options.nativeSearchEnabled(ProviderProtocol.MESSAGES, "deepseek-v4.1-flash", "https://api.deepseek.com",
            listOf(tool.copy(name = "deepseek_web_search"))))
    }
}
