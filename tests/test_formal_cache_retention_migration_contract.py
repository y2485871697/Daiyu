"""Keep current cache-duration UI coverage and the default real transport request."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
DEVICE = ROOT / 'app/src/androidTest/kotlin/app/daiyu/android'
MODEL = ROOT / 'app/src/test/kotlin/app/daiyu/android/model'


def method(source, signature):
    return source.split(signature, 1)[1].split('\n    fun ', 1)[0]


class FormalCacheRetentionMigrationContractTests(unittest.TestCase):
    def ordered(self, source, tokens):
        cursor = 0
        for token in tokens:
            position = source.find(token, cursor)
            self.assertGreaterEqual(position, cursor, token)
            cursor = position + len(token)

    def test_choice_helper_uses_the_current_lazy_item_and_closes_the_real_sheet(self):
        source = (DEVICE / 'ComposeActivityTestCase.kt').read_text()
        body = source.split('protected fun cacheRetention(', 1)[1].split('protected fun inlineBodyControl', 1)[0]
        self.ordered(body, ('lazyKey = "provider_cache_retention"', '.performClick()',
                            'awaitUniqueTag("provider-cache-retention-menu")',
                            'listOf("none", "5m", "1h")', 'if (change) option.performClick()',
                            'option.assertIsSelected()', 'Espresso.pressBack()',
                            'fetchSemanticsNodes().isEmpty()',
                            'node("provider-cache-retention-menu").assertDoesNotExist()'))
        production = (ROOT / 'app/src/main/kotlin/app/daiyu/android/ui/screens/settings/DaiyuPromptCacheFields.kt').read_text()
        self.assertIn('draft.copy(promptCacheRetention = values[index])', production)

    def test_gateway_edit_saves_and_reopens_retention_without_losing_any_gateway_field(self):
        source = (DEVICE / 'SessionGatewayMainSettingsTest.kt').read_text()
        body = method(source, 'fun testOrdinaryModelEditorDoesNotRebuildAndDiscardTheFiveGatewayFields()')
        self.ordered(body, ('copy(protocol = ProviderProtocol.MESSAGES)',
                            'SessionGatewayRule("custom.*", "custom/path", "unknown-ttl", "unknown-source", "my.key")',
                            'fixture.settings.save(', 'protocolChangeAuthorized = true)', 'openModels()', 'editModel("API Key", "changed-key")',
                            'cacheRetention("1h")', 'cacheRetention("5m", change = true)',
                            'assertEquals(before.copy(requestOptions = before.requestOptions.copy(sessionGateway = rule)), fixture.settings.load())',
                            'saveModel()', 'assertEquals(rule, saved.requestOptions.sessionGateway)',
                            'sessionGateway = rule, customBody = "", promptCacheRetention = DaiyuPromptCacheRetention.FIVE_MINUTES)), saved)',
                            'backToChat(activity)', 'openModels()', 'cacheRetention("5m")',
                            'assertEquals(saved, fixture.settings.load())', 'assertEquals(0, fixture.opens.get())'))
        self.assertNotIn('addInlineBodyField', body)
        self.assertIn('name != "testOrdinaryModelEditorDoesNotRebuildAndDiscardTheFiveGatewayFields"', source)

    def test_cancelled_duration_is_not_persisted_and_does_not_send_or_change_chat_data(self):
        body = method((DEVICE / 'SettingsProductActivityTest.kt').read_text(),
                      'fun testProductModelFormExcludesDeviceToolsAndCancelsCacheDuration()')
        self.ordered(body, ('copy(protocol = ProviderProtocol.MESSAGES)', 'fixture.settings.save(savedSettings, protocolChangeAuthorized = true)',
                            'val before = fixture.database.exportBackup()', 'openModels()',
                            'cacheRetention("1h")', 'cacheRetention("none", change = true)',
                            'assertEquals(savedSettings, fixture.settings.load())',
                            'assertEquals(before, fixture.database.exportBackup())',
                            'assertEquals(0, fixture.opens.get())', 'backToChat(activity)',
                            'openModels()', 'cacheRetention("1h")',
                            'assertEquals(savedSettings, fixture.settings.load())',
                            'assertEquals(before, fixture.database.exportBackup())',
                            'assertEquals(0, fixture.opens.get())', 'assertDraft("product models unsent")'))
        for tag in ('model-body-fields', 'model-body-field-add', 'model-body-fields-list',
                    'model-body-field-editor-list', 'settings-field:自定义请求体'):
            self.assertIn(f'node("{tag}").assertDoesNotExist()', body)
        self.assertNotIn('addInlineBodyField', body)
        self.assertNotIn('saveModel()', body)

    def test_default_wire_case_omits_custom_options_and_checks_both_cacheable_blocks(self):
        source = (MODEL / 'DaiyuPromptCacheWireTest.kt').read_text()
        body = source.split('@Test fun defaultMessagesPostCachesForOneHourWithoutCustomBody()', 1)[1].split('    @Test ', 1)[0]
        for token in ('protocol = ProviderProtocol.MESSAGES)', 'assertEquals("", config.requestOptions.customBody)',
                      'val body = capture(config)', 'body.getJSONArray("system")',
                      'body.getJSONArray("messages")', 'assertEquals("ephemeral", control.getString("type"))',
                      'assertEquals("1h", control.getString("ttl"))',
                      'assertFalse(body.has(DaiyuPromptCacheRetention.STORAGE_KEY))'):
            self.assertIn(token, body)
        self.assertNotIn('requestOptions =', body)
        self.assertIn('wire.body()', source)
        self.assertIn('MessagesModel(config, 128, { wire }', source)

    def test_invalid_storage_and_all_three_wire_choices_keep_their_existing_coverage(self):
        source = (MODEL / 'DaiyuPromptCachingTest.kt').read_text()
        for token in ('invalidStoredChoiceFailsClosedInsteadOfChangingThePreference',
                      'listOf<Any>(JSONObject.NULL, true, 1, "unknown")',
                      'assertThrows(IllegalStateException::class.java)',
                      'storageRoundTripUsesDaiyuKeyAndOldRecordsDefaultToOneHour'):
            self.assertIn(token, source)
        wire = (MODEL / 'DaiyuPromptCacheWireTest.kt').read_text()
        for token in ('actualMessagesPostUsesAllThreeChoicesWithoutSendingTheLocalKey',
                      'for (value in DaiyuPromptCacheRetention.entries)',
                      'otherProtocolsDoNotAcquireDaiyuCacheFields'):
            self.assertIn(token, wire)
