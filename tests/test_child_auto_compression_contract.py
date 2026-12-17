"""检查子任务自动压缩的源码连接。"""
from pathlib import Path
import unittest
ROOT = Path(__file__).resolve().parents[1]
APP = ROOT / 'app/src/main/kotlin/app/daiyu/android'
class ChildAutoCompressionContractTest(unittest.TestCase):
    def test_child_projection_is_automatic_and_only_uses_its_model_window(self):
        source = (APP / 'context/ProductionCompressionSettings.kt').read_text()
        child = source.split('internal fun childSettings(', 1)[1].split('\n}', 1)[0]
        self.assertIn('priorities = priorities.toList()', source)
        self.assertIn('coordinatorSettings().copy(', child)
        self.assertIn('automatic = true', child)
        self.assertIn('contextWindowTokens = snapshot.contextWindowOverride?.toLong()', child)
        self.assertNotIn('?:', child)
        self.assertIn('val automatic: Boolean = false', source)
    def test_production_child_uses_projection_and_preserves_no_unknown_capacity_guess(self):
        source = (APP / 'context/ProductionContextPreparation.kt').read_text()
        child = source.split('fun childRuntime(', 1)[1].split('private fun requireWorker', 1)[0]
        self.assertIn('snapshot().childSettings(snapshot)', child)
        self.assertIn('if (policy.contextTokens == null) return null', child)
        self.assertIn('CatalogSummaryExecutionPolicy.childConfiguration(snapshot,', child)
        self.assertIn('resolve(settings, usage)', child)
        self.assertIn('val current = ProductionCompressionSettingsStore(app).snapshot().childSettings(snapshot)', child)
        self.assertIn('RuntimeCompressionConfiguration(automatic = true) { usage -> resolve(current, usage) }', child)
        self.assertIn('automatic = true, agentLabel = agentLabel', child)
        self.assertNotIn('saved.contextWindowTokens', child)
        self.assertNotIn('frozen ?: configuration()', child)
        self.assertIn('val configuration = CatalogSummaryExecutionPolicy.childConfiguration', child)
        self.assertIn('ProviderSummaryModelResolver { configuration }.resolve(configuration.binding, port)', child)
    def test_only_configured_candidates_can_replace_a_missing_custom_summary(self):
        prep = (APP / 'context/ProductionContextPreparation.kt').read_text().split('fun childRuntime(', 1)[1]
        resolve = prep.split('fun resolve(current:', 1)[1].split('val archiveService', 1)[0]
        self.assertIn('checkNotNull(policy.contextTokens), binding, protocol)', resolve)
        self.assertIn('if (current.summaryModel == null) return candidate(null, null, usage)', resolve)
        self.assertEqual(resolve.count('candidate(null,'), 1)
        self.assertIn('if (current.priorities.isEmpty()) return candidate(current.summaryModel, current.summaryProtocol, usage)', resolve)
        self.assertIn('return resolveSummaryQueue(current.priorities, usage, ::requireWorker)', resolve)
        self.assertIn('candidate(item.binding, item.endpoint, checkNotNull(port))', resolve)
        queue = (APP / 'context/OrderedSummary.kt').read_text()
        self.assertIn('if (index == items.lastIndex) null else SummaryFallback', queue)
        self.assertIn('from(index + 1, next)', queue)
        self.assertIn('fallback?.check() ?: throw failure', queue)
        source = (APP / 'context/CatalogSummaryExecutionPolicy.kt').read_text()
        child = source.split('fun childConfiguration(', 1)[1].split('/** Project chat-only', 1)[0]
        self.assertIn('if (binding == null) chatConfiguration(snapshot, window)', child)
        self.assertIn('else requireNotNull(resolve(binding))', child)
        self.assertNotIn('?: chatConfiguration', child)
    def test_current_child_snapshot_and_per_request_usage_continue_through_existing_runtime(self):
        source = (APP / 'ChatController.kt').read_text()
        self.assertIn('application, childInitial, childProvider, childLabel, systemPrompt = assistantContext.systemPrompt)', source)
        self.assertIn('childUsage = checkNotNull(runtimeStore).childUsage, contextRuntime = childContext', source)
        run = (APP / 'context/ProductionRunContext.kt').read_text()
        self.assertIn('beforeClaim = { synchronized(requestLock) { requests.admit(request) } }', run)
        self.assertIn('OrderedSummary(model, ::checkCurrent, ::usage,', run)
        self.assertIn('HarnessContextSummarizer(selected, cancellation, definitions, systemPrompt,', run)
        self.assertIn('nextModel = next, archiveToolResult = archive', run)
        ordered = (APP / 'context/OrderedSummary.kt').read_text()
        self.assertIn('val next = nextUsage?.let { usage -> current.rebind?.let { rebind ->', ordered)
        self.assertIn('current.fallback?.accounting { rebind(usage()) } ?: rebind(usage())', ordered)
        self.assertIn('create(current, next)', ordered)
        self.assertIn('model = fallback.next(nextUsage?.invoke())', ordered)
        self.assertIn('createContext = { childProvider, initial ->', source)
        self.assertIn('systemPrompt = runModel.systemPrompt', source)
        batch = (ROOT / 'core-domain/src/main/kotlin/app/daiyu/android/domain/delegation/ChildModelBatch.kt').read_text()
        self.assertIn('contextRuntime = childContext', batch)
        self.assertIn('childContext?.prepare(candidate)', batch)
        binding = (APP / 'delegation/SavedSubAgentRuntimeBindings.kt').read_text()
        self.assertIn('resolveSavedModel(profile.providerId, profile.modelId)', binding)
if __name__ == '__main__': unittest.main()
