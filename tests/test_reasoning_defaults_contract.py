"""Production wiring for concrete reasoning defaults; runtime semantics have JVM tests."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
SRC = ROOT / 'app/src/main/kotlin/app/daiyu/android'

class ReasoningDefaultsContractTest(unittest.TestCase):
    def test_display_and_child_freeze_share_concrete_text_resolution(self):
        ui = (SRC / 'ui/components/subagent/SubAgentThinkingPreference.kt').read_text()
        runtime = (SRC / 'delegation/SavedSubAgentRuntimeBindings.kt').read_text()
        self.assertIn('ReasoningEffort.textPreference(profile.reasoning, config.effectiveReasoningEffort, config.model)', ui)
        self.assertIn('ReasoningEffort.textPreference(profile.reasoning, model.defaultReasoning, model.modelId)', runtime)
        self.assertNotIn('profile.reasoning ?: ReasoningEffort.DEFAULT', ui + runtime)

    def test_new_chat_inherits_before_replacing_the_editor(self):
        select = (SRC / 'MainActivity.kt').read_text().split('internal fun select(conversation: Conversation?)', 1)[1]
        self.assertLess(select.index('reasoningPreference.inheritDraft(selected?.id?.value)'), select.index('selected = conversation'))
        self.assertIn('selectionReady && conversation == null', select)

    def test_branch_and_regeneration_copy_before_publishing_or_sending(self):
        actions = (SRC / 'ChatController.kt').read_text().split('internal fun messageAction(action:', 1)[1].split('internal fun skillManagement', 1)[0]
        self.assertIn('branchReasoning = reasoningPreference.snapshot(target.conversationId.value)', actions)
        self.assertIn('reasoningPreference.retainAccepted(id.value, checkNotNull(branchReasoning))', actions)
        self.assertIn('if (retainBranchConfiguration(copy.id)) MessageActionResult.Branch(copy)', actions)
        self.assertIn('sendPrepared(token, owner, text, withChildren = conversationChildrenEnabled(owner), actionRevision = revision)', actions)
        self.assertNotIn('retainAccepted(prepared.conversation.id.value', actions)
        self.assertIn('retainBranchConfiguration(failure.locator.conversationId)', actions)

    def test_model_switch_restores_target_only_after_the_model_change(self):
        controller = (SRC / 'ChatController.kt').read_text()
        switch = controller.split('private fun switchChatReasoningModel(', 1)[1].split('internal fun selectProviderCatalogModel', 1)[0]
        self.assertIn('previousProvider == nextProvider && previousModel == nextModel', switch)
        self.assertIn('reasoningPreference.rememberedModel(nextProvider, nextModel)', switch)
        self.assertLess(switch.rindex('changeModel()'), switch.index('reasoningPreference.set(owner, next)'))
        self.assertLess(switch.index('reasoningPreference.set(owner, next)'), switch.index('reasoningPreference.rememberModel(previousProvider, previousModel, previous)'))
        self.assertIn('reasoningPreference.snapshot(owner)', switch)
        selection = controller.split('internal fun selectActiveProviderCatalogModel(', 1)[1].split('internal fun saveConversationGptSpeed(', 1)[0]
        for fragment in ['val expectedBinding = database.modelBinding(conversation)',
                         'switchChatReasoningModel(expectedBinding?.providerSlotId, expectedBinding?.localModelIdentity,',
                         'target.slotId, ticket.record.settings.localIdentity, owner = conversation?.value)',
                         'providers.selectConversationModel(target, targetSettings, ticket',
                         'check(database.bindModel(conversation, expectedBinding,']:
            self.assertIn(fragment, selection)
        self.assertIn('check(database.modelBinding(conversation) == expectedBinding)', selection)
        self.assertIn(
            'switchChatReasoningModel(expectedBinding?.providerSlotId, expectedBinding?.localModelIdentity,\n'
            '                target.slotId, ticket.record.settings.localIdentity, owner = conversation?.value) {\n'
            '                providers.selectConversationModel(target, targetSettings, ticket, cancelled) { binding ->\n'
            '                    check(database.bindModel(conversation, expectedBinding, binding))', selection)
        self.assertLess(selection.index('switchChatReasoningModel('), selection.index('providers.selectConversationModel('))
        self.assertLess(selection.index('providers.selectConversationModel('), selection.index('check(database.bindModel('))

    def test_video_preserves_frozen_reasoning_and_validates_final_payload_each_round(self):
        controller = (SRC / 'ChatController.kt').read_text()
        self.assertIn('ReasoningRequestPolicy.freeze(ProviderSnapshot.capture(saved), reasoningIntent)', controller)
        self.assertIn('projectVideoSettings(current.settings)', controller)
        request = (SRC / 'model/ResponsesModel.kt').read_text()
        original = request.index('videoPlan?.validateRequest(settings, request, input)')
        reasoning = request.index('ReasoningRequestPolicy.validate(request', original)
        final = request.index('videoPlan?.validateRequest(settings, request, videoWireInput)', reasoning)
        self.assertLess(final, request.index('val requestBytes =', final))
        policy = (SRC / 'model/videos/VideoRequestPolicy.kt').read_text().split('fun finalPayload(', 1)[1]
        self.assertIn('ReasoningRequestPolicy.validate(request, settings.protocol)', policy)
        self.assertIn('request.optJSONArray("input")?.toString() == input.toString()', policy)

    def test_no_implicit_fallback_to_provider_default_for_native_off(self):
        policy = (SRC / 'model/ReasoningRequestPolicy.kt').read_text()
        self.assertIn('RikkaHubReasoning.chat(body,', policy)
        self.assertIn('RikkaHubReasoning.gemini(body,', policy)
        mapping = (SRC / 'model/RikkaHubReasoning.kt').read_text()
        self.assertIn('val wire = if (enabled) effort.wireValue else "none"', mapping)
        self.assertIn('thinking.put("thinkingBudget", 0)', mapping)
        self.assertIn('require(!hasReasoning(body))', policy)
        options = (SRC / 'model/ProviderRequestOptions.kt').read_text()
        self.assertIn('if (config.has("thinkingConfig")) ReasoningRequestPolicy.validate(body, protocol)', options)

    def test_unrestricted_model_efforts_are_shared_by_main_display_picker_and_freeze(self):
        main = (SRC / 'MainActivity.kt').read_text()
        controller = (SRC / 'ChatController.kt').read_text()
        policy = (SRC / 'model/ReasoningRequestPolicy.kt').read_text()
        self.assertIn('ReasoningEffort.textChoices(confirmedReasoningModel)', main)
        self.assertIn('model = confirmedReasoningModel).displayName', main)
        self.assertIn('ReasoningRequestPolicy.freeze(provider, reasoningIntent)', controller)
        self.assertEqual(2, main.count('ReasoningRequestPolicy.requestModel(it.model, it.requestOptions)'))
        self.assertIn('reasoningPreference.retainAccepted(conversationId.value, reasoningIntent)', controller)
        self.assertIn('val effort = requested', policy)
        self.assertNotIn('ReasoningEffort.textPreference(requested, model = model)', policy)
        self.assertIn('ReasoningEffort.textChoices(config.model)', (SRC / 'ui/components/subagent/SubAgentThinkingPreference.kt').read_text())
        for name in ('ResponsesModel.kt', 'NativeCompletionModel.kt'):
            code = (SRC / 'model' / name).read_text()
            self.assertIn('summaryRequest: Boolean = false', code)
            self.assertIn('if (summaryRequest) null else settings.reasoningOverride,', code)
            self.assertIn('request.opt("model") as? String)', code)

class ReasoningMismatchContractTest(unittest.TestCase):
    def test_capability_mismatch_never_replaces_the_selected_level(self):
        source = (SRC / 'delegation/SubAgentModelSource.kt').read_text()
        preference = source.split('fun textPreference(', 1)[1].split('\n        }', 1)[0]
        self.assertNotIn('choices.first()', preference)
        self.assertIn('return preference', preference)
        picker = (SRC / 'ui/components/subagent/ConversationThinkingPicker.kt').read_text()
        self.assertEqual(1, picker.count('choices.getOrNull(selected)?.displayName ?: effort.displayName'))
        self.assertIn('if (subagent) "subagent-thinking-value" else "chat-thinking-value"', picker)

    def test_main_and_child_admission_keep_typed_chinese_failures(self):
        controller = (SRC / 'ChatController.kt').read_text()
        prepared = controller.split('val childPreparation = ', 1)[1].split('val requestProvider = try', 1)
        self.assertIn('failure.userMessage', prepared[0])
        self.assertIn('failure.userMessage', prepared[1].split('val requestAssistant', 1)[0])
        refresh = controller.split('private fun freezeSavedChildModels(', 1)[1].split('internal fun savedSubAgentProviders', 1)[0]
        self.assertIn('problem = failure.userMessage', refresh)
        self.assertIn('throw failure', refresh)

    def test_post_diagnostic_uses_actual_payload_not_error_message(self):
        for name in ('ResponsesModel.kt', 'MessagesModel.kt', 'NativeCompletionModel.kt'):
            source = (SRC / 'model' / name).read_text()
            if name.startswith('MessagesModel'):
                self.assertIn('ProviderHttpFailure.from(conn, status, cancelled::get, request = request)', source)
            else:
                wire = 'wireRequest' if name.startswith('ResponsesModel') else 'request'
                self.assertIn(f'ProviderHttpFailure.nativeInput(conn, status, cancelled::get, {wire},', source)
                self.assertIn('rejection.exception', source)
        source = (SRC / 'model/ProviderHttpFailure.kt').read_text()
        self.assertIn('from({ connection.errorStream }, connection::disconnect, status, cancelled, 1500, request,', source)
        exact = source.split('val effortParam = ', 1)[1].split('return ModelRequestDiagnostic', 1)[0]
        self.assertIn('rejection == RequestRejection.UNSUPPORTED_VALUE', exact)
        self.assertIn('gatewayField ?: raw?.takeIf', exact)
        self.assertIn('status in setOf(400, 422) && request != null && effortParam != null', exact)
        self.assertIn('ReasoningRequestPolicy.wireEffort(request, effortParam)', exact)
        self.assertNotIn('message', exact)

if __name__ == '__main__':
    unittest.main()
