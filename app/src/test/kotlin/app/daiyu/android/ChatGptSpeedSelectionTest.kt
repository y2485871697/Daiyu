package app.daiyu.android

import app.daiyu.android.model.GptSpeedMode
import app.daiyu.android.model.ProviderProtocol
import app.daiyu.android.model.ProviderRequestOptions
import app.daiyu.android.storage.EditingSettings
import app.daiyu.android.storage.ModelSettings
import app.daiyu.android.storage.ProviderEditorSlot
import org.junit.Assert.*
import org.junit.Test

class ChatGptSpeedSelectionTest {
    private fun selection(mode: GptSpeedMode? = null, model: String = "gpt-5", body: String = "", codex: Boolean = false,
        protocol: ProviderProtocol = ProviderProtocol.RESPONSES) = ChatGptSpeedSelection(ProviderEditorSlot("provider", 1),
        EditingSettings(ModelSettings("https://example.invalid", model, "fixture", false, protocol = protocol,
            requestOptions = ProviderRequestOptions(speedMode = mode, customBody = body, codex = codex)), false))

    @Test fun displayLabelUsesTheBoundCatalogAliasWithoutChangingRequestOrSpeed() {
        val original = selection(body = "{\"model\":\"gpt-5.1\"}")
        val renamed = original.copy(editing = original.editing.copy(modelDisplayName = "自定义展示名称"))
        assertEquals("自定义展示名称", renamed.displayLabel)
        assertEquals(original.editing.settings, renamed.editing.settings)
        assertEquals("gpt-5", renamed.editing.settings.model)
        assertEquals(original.mode, renamed.mode)
        assertEquals(original.next(), renamed.next())
        assertEquals("再次改名", renamed.copy(editing = renamed.editing.copy(modelDisplayName = "再次改名")).displayLabel)
    }

    @Test fun displayLabelFallsBackOnlyWhenNoUsableCatalogNameExists() {
        for (name in listOf(null, "", "  ")) {
            val current = selection().let { it.copy(editing = it.editing.copy(modelDisplayName = name)) }
            assertEquals("gpt-5", current.displayLabel)
            assertEquals("模型", current.copy(editing = current.editing.copy(settings = current.editing.settings.copy(model = ""))).displayLabel)
        }
        val current = selection(model = "").let { it.copy(editing = it.editing.copy(modelDisplayName = "只有展示名称")) }
        assertEquals("只有展示名称", current.displayLabel)
    }

    @Test fun configurationEqualityExcludesOnlyTheRegistryRevision() {
        val original = selection()
        assertTrue(original.hasSameConfiguration(original.copy()))
        assertTrue(original.hasSameConfiguration(original.copy(editor = original.editor.copy(registryRevision = 2))))
        assertNotEquals(original, original.copy(editor = original.editor.copy(registryRevision = 2)))
        assertFalse(original.hasSameConfiguration(null))
        assertFalse(original.hasSameConfiguration(original.copy(editor = original.editor.copy(slotId = "other"))))
        listOf(
            original.editing.copy(credentialUnavailable = true),
            original.editing.copy(requestOptionsUnavailable = true),
            original.editing.copy(headersUnavailable = true),
            original.editing.copy(settings = original.editing.settings.copy(model = "other")),
            original.editing.copy(settings = original.editing.settings.copy(contextWindowOverride = 32000)),
            original.editing.copy(settings = original.editing.settings.copy(requestOptions =
                original.editing.settings.requestOptions.copy(speedMode = GptSpeedMode.FAST))),
        ).forEach { assertFalse(original.hasSameConfiguration(original.copy(editing = it))) }
    }

    @Test fun cyclesThreeModesAndLeavesNullUnchangedUntilAnAction() {
        val original = selection()
        assertEquals(GptSpeedMode.NORMAL, original.mode)
        assertNull(original.editing.settings.requestOptions.speedMode)
        var current = original
        listOf(GptSpeedMode.FAST, GptSpeedMode.ULTRA_FAST, GptSpeedMode.NORMAL).forEach { expected ->
            val next = current.next()
            assertEquals(expected, next)
            current = current.copy(editing = current.editing.copy(settings = current.editing.settings.copy(
                requestOptions = current.editing.settings.requestOptions.copy(speedMode = next))))
        }
    }

    @Test fun modelMatchUsesTheFinalMergedModelAndExistingProtocolBoundary() {
        assertEquals(GptSpeedMode.NORMAL, selection(model = "vendor/nested/GPT-5").mode)
        assertNull(selection(model = "foo-gpt-5").mode)
        assertNull(selection(body = "{\"model\":\"claude-sonnet\"}").mode)
        assertEquals(GptSpeedMode.NORMAL, selection(model = "other", body = "{\"model\":\"gpt-5\"}").mode)
        assertNull(selection(body = "{\"model\":null}").mode)
        assertNull(selection(body = "not json").mode)
        assertNull(selection(protocol = ProviderProtocol.CHAT_COMPLETIONS).mode)
    }

    @Test fun unavailableConfigurationNeverAdvertisesSpeed() {
        val original = selection()
        listOf(original.editing.copy(credentialUnavailable = true), original.editing.copy(requestOptionsUnavailable = true),
            original.editing.copy(headersUnavailable = true)).forEach { assertNull(original.copy(editing = it).mode) }
    }

    @Test fun codexAndOAuthCanCycleThroughUltraFast() {
        val legacy = selection(mode = GptSpeedMode.FAST, codex = true)
        assertEquals(GptSpeedMode.ULTRA_FAST, legacy.next())
        val oauth = legacy.copy(editing = legacy.editing.copy(settings = legacy.editing.settings.copy(
            endpoint = "https://chatgpt.com/backend-api/codex", responsesPath = "/responses", apiKey = "",
            oauth = app.daiyu.android.model.oauth.CodexAuth("00000000-0000-0000-0000-000000000001"),
            requestOptions = legacy.editing.settings.requestOptions.copy(codex = false))))
        oauth.editing.settings.validate()
        assertEquals(GptSpeedMode.ULTRA_FAST, oauth.next())
        val ultra = oauth.copy(editing = oauth.editing.copy(settings = oauth.editing.settings.copy(
            requestOptions = oauth.editing.settings.requestOptions.copy(speedMode = oauth.next()))))
        ultra.editing.settings.validate()
        assertEquals(GptSpeedMode.NORMAL, ultra.next())
    }

    @Test fun speedDoesNotAlterReasoningOrOtherRequestOptions() {
        val original = selection(body = "{\"reasoning\":{\"effort\":\"high\"},\"service_tier\":\"custom\"}")
        val changed = original.editing.settings.requestOptions.copy(speedMode = original.next())
        assertEquals(original.editing.settings.requestOptions.customBody, changed.customBody)
        assertEquals(original.editing.settings.requestOptions.copy(speedMode = GptSpeedMode.FAST), changed)
    }

    @Test fun successMessagesMatchTheRequestedTextExactly() {
        assertEquals("已切换标准速度", chatGptSpeedToast(GptSpeedMode.NORMAL))
        assertEquals("已切换快速速度", chatGptSpeedToast(GptSpeedMode.FAST))
        assertEquals("已切换极速速度", chatGptSpeedToast(GptSpeedMode.ULTRA_FAST))
    }
}
