"""Wiring guards; actual wire/decode semantics are exercised by Kotlin JVM tests."""
from pathlib import Path
import unittest
R = Path(__file__).resolve().parents[1]
S = R / 'app/src/main/kotlin/app/daiyu/android'

class RikkaHubProtocolPortContractTest(unittest.TestCase):
    def test_protocol_selection_only_changes_mode_and_revokes_old_consent(self):
        source = (S/'ui/screens/settings/ModelSettingsScreen.kt').read_text()
        switch = source.split('internal fun ModelSettingsDraftUi.selectProtocol(', 1)[1].split('/**', 1)[0]
        self.assertIn('if (selected == protocol) this', switch)
        self.assertIn('protocol = selected', switch)
        self.assertIn('protocolChangeAuthorized = false', switch)
        for field in ('apiKey', 'customHeaders', 'responsesPath', 'headerFieldsValid', 'bodyFieldsValid', 'headerFieldRows', 'bodyFieldRows', 'anthropicVersion'):
            self.assertNotIn(field+' =', switch)

    def test_only_explicit_save_grants_protocol_change_authority(self):
        route = (S/'ui/screens/settings/ProviderManagementRoute.kt').read_text()
        creation_save = route.split('val saveNew: (ModelSettingsDraftUi) -> Unit = { submitted ->', 1)[1].split('controller.registerProvider(', 1)[0]
        self.assertIn('if (current(p) && configurationEnabled && creating === newProvider && '
                      'newProvider.draft === submitted && expected != null)', creation_save)
        self.assertRegex(route, r'controller\.registerProvider\(expected\.revision, p\.save, '
                                r'submitted\.providerName\.orEmpty\(\)\.trim\(\),\s*value\.getOrThrow\(\), '
                                r'submitted\.protocol != submitted\.savedProtocol, submitted\.providerEnabled,')
        self.assertEqual(route.count('controller.registerProvider('), 1)
        self.assertIn('submitted.savedProtocol == saved.protocol', route)
        self.assertIn('submitted.protocol != saved.protocol, submitted.requestOptionsReplacementAuthorized', route)
        controller = (S / 'ChatController.kt').read_text()
        register = controller.split('internal fun registerProvider(', 1)[1].split('internal val providerBalances', 1)[0]
        self.assertIn('value: ModelSettings, protocolChangeAuthorized: Boolean, enabled: Boolean', register)
        self.assertIn('providers.registerConfigured(expectedRevision, name, value, protocolChangeAuthorized, enabled, admit)', register)
        store = (S/'storage/ModelSettings.kt').read_text()
        self.assertIn('protocolChangeAuthorized: Boolean = false', store)
        self.assertIn('readProtocol() == settings.protocol || protocolChangeAuthorized', store)

    def test_protocol_and_path_are_not_account_replacement_signals(self):
        store = (S/'storage/ModelSettings.kt').read_text()
        change = store.split('val connectionChanged =', 1)[1].split('val previousOptionsValid', 1)[0]
        for field in ('endpoint', 'apiKey', 'customHeaders'):
            self.assertIn('previousConnection.'+field, change)
        self.assertNotIn('previousConnection.protocol', change)
        self.assertNotIn('previousConnection.responsesPath', change)
        self.assertIn('modelCatalog.configurationChange', store)
        self.assertIn('if (connectionChanged)', store)

    def test_inactive_path_is_retained_but_not_used_by_other_transports(self):
        self.assertNotIn('require(settings.responsesPath.isEmpty())', (S/'model/MessagesRequest.kt').read_text())
        self.assertNotIn('require(settings.responsesPath.isEmpty())', (S/'model/NativeCompletionRequest.kt').read_text())

    def test_main_and_child_still_share_frozen_request_policy(self):
        for path in ('ChatController.kt', 'delegation/SavedSubAgentRuntimeBindings.kt'):
            self.assertIn('ReasoningRequestPolicy.freeze', (S/path).read_text())
        policy = (S/'model/ReasoningRequestPolicy.kt').read_text()
        self.assertIn('RikkaHubReasoning.chat', policy)
        self.assertIn('RikkaHubReasoning.gemini', policy)
        self.assertIn('"adaptive"', policy)
        self.assertIn('"output_config"', policy)
        self.assertIn('require(!hasReasoning(body))', policy)

    def test_reported_thoughts_and_opaque_replay_are_distinct(self):
        stream = (S/'model/NativeCompletionStream.kt').read_text()
        for name in ('reasoning_content', 'reasoning_details', 'ReasoningDelta', 'ReasoningFinal', 'thoughtSignature'):
            self.assertIn(name, stream)
        self.assertNotIn('call.arguments.toString().ifEmpty', stream)
        self.assertIn('if (!done) throw ModelRequestException(ModelFailure.INCOMPLETE, transportInterrupted = true)', stream)

    def test_responses_confirm_tools_only_after_successful_terminal(self):
        stream = (S/'model/ResponsesStream.kt').read_text()
        section = stream.split('"response.output_item.done" ->', 1)[1].split('"response.completed" ->', 1)[0]
        self.assertNotIn('ToolReady', section)
        self.assertIn('calls.values.forEach { sink(ModelEvent.ToolReady(it)) }', stream)
        self.assertIn('if (failure is ModelDeliveryRejectedException)', stream)

    def test_server_tools_do_not_enter_the_local_tool_event_branch(self):
        stream = (S/'model/MessagesStream.kt').read_text()
        tail = stream.split('blocks.forEach { (index, block) ->', 1)[1]
        self.assertIn('"tool_use" -> deliver(ModelEvent.ToolReady', tail)
        self.assertNotIn('isServerToolUse', tail)
        self.assertIn('MessagesRequest.validateServerBlock', stream)

    def test_production_models_share_okhttp_without_platform_connection_fallback(self):
        for name in ('ResponsesModel', 'MessagesModel', 'NativeCompletionModel'):
            code = (S/'model'/f'{name}.kt').read_text()
            self.assertNotIn('openConnection()', code)
            self.assertIn('ModelHttpTransport.open(', code)
            self.assertIn('conn.send(', code)
        for path in ('context/ProviderSummaryModel.kt', 'model/auxiliary/AuxiliaryVisionModelAdapter.kt'):
            self.assertNotIn('openConnection()', (S/path).read_text())
        transport = (S/'model/ModelHttpConnection.kt').read_text()
        self.assertIn('.retryOnConnectionFailure(false)', transport)
        self.assertIn('override fun isOneShot() = true', transport)
        self.assertIn('networkStarted.compareAndSet(false, true)', transport)
        self.assertNotIn('.string()', transport)

    def test_upstream_pin_and_migration_scope_are_documented(self):
        notice = (R/'THIRD_PARTY/rikkahub/NOTICE.md').read_text()
        self.assertIn('ad2c4430d50ba52392b2941367f98ef59614cb73', notice)
        self.assertIn('ChatCompletionsStreamDecoder.kt', notice)
        self.assertIn('Interactions', notice)
        self.assertIn('Vertex', notice)
        self.assertIn('17739023ec1b0785cce58256d09ac0ede3301da8', notice)
        self.assertIn('supportsBuiltInSearch', notice)
        self.assertIn('倒数第二条非tool_result', notice)

if __name__ == '__main__':
    unittest.main()
