from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
MAIN = ROOT / 'app/src/main/kotlin/app/daiyu/android'

class AuxiliaryModelDefaultsContract(unittest.TestCase):
    def test_title_uses_the_accepted_request_snapshot_not_a_global_lookup(self):
        controller = (MAIN / 'ChatController.kt').read_text()
        self.assertIn('coordinator.prepare(saved.id, run, requestProvider)', controller)
        coordinator = (MAIN / 'title/TitleModelCoordinator.kt').read_text()
        self.assertIn('if (!config.automatic) return@synchronized TitlePreparation(TitleOutcome.DISABLED)', coordinator)
        self.assertEqual(coordinator.count('TitlePreparation(TitleOutcome.DISABLED)'), 1)
        self.assertIn('if (!config.enabled && currentProvider == null) return@synchronized TitlePreparation(TitleOutcome.BINDING_UNAVAILABLE)', coordinator)
        self.assertIn('if (!config.enabled) listOf(TitleAttempt(null, checkNotNull(currentProvider))) '
                      'else settings.freezeQueue(config.revision)', ' '.join(coordinator.split()))
        self.assertIn('if (attempts.isEmpty()) return@synchronized TitlePreparation(TitleOutcome.BINDING_UNAVAILABLE)', coordinator)
        self.assertNotIn('freezeActive', coordinator)
        self.assertNotIn('loadModel', coordinator)

    def test_both_settings_follow_chat_and_hide_model_rows_when_custom_is_off(self):
        ui = MAIN / 'ui/screens/settings'
        title = (MAIN / 'title/TitleModelSettingsPanel.kt').read_text().split('internal fun TitleModelSettingsPanel(', 1)[1]
        compression = (ui / 'CompressionSettingsScreen.kt').read_text()
        self.assertIn('custom = settings.enabled', title.split('ModelPriorityPage(', 1)[1])
        self.assertIn('custom = value.summaryModel != null', compression.split('ModelPriorityPage(', 1)[1])
        page = (ui / 'ModelPriorityPage.kt').read_text()
        self.assertIn('summary = "关闭时沿用对话模型。"', page)
        self.assertIn('var apiIndex by remember(entries, custom) { mutableStateOf<Int?>(null) }', page)
        listing = page.split('if (custom) item("priority-list") {', 1)[1].split('\n            }', 1)[0]
        self.assertIn('rows.forEachIndexed { index, entry -> key(entry.key)', listing)
        self.assertIn('PriorityRow(entry, index,', listing)
        self.assertIn('testTag("priority-add")', listing)
        row = page.split('private fun PriorityRow(', 1)[1].split('private fun DirectionButton(', 1)[0]
        self.assertIn('entry.endpoint?.let { api ->', row)
        self.assertIn('testTag("priority-protocol:$index")', row)

    def test_running_manual_summary_receives_the_original_run_model(self):
        controller = (MAIN / 'ChatController.kt').read_text()
        self.assertIn('token.summaryPreparation, requestProvider,', controller)
        self.assertIn('runFor(original)?.takeIf { it.runner === running }', controller)
        self.assertIn('capacity.sendBudgetTokens, currentProvider, systemPrompt = capacity.systemPrompt)', controller)
        worker = (MAIN / 'context/ContextManagementWorker.kt').read_text()
        self.assertIn('else selection.binding == null', worker)
        self.assertIn('if (frozenCurrent != null) chatModel(frozenCurrent, windowTokens, usage)', worker)
        self.assertIn('val frozenCurrent = if (useCurrent) requireNotNull(currentProvider)', worker)
        self.assertIn('else describeSelection(lease, selection)', worker)
        self.assertIn('profiles.describeSelection(selection), selection.protocol.takeIf { selection.binding != null }', worker)
        self.assertIn('else freezeCandidate(lease, saved, checkNotNull(candidate), usage)', worker)
        self.assertIn('requireNotNull(profiles.freeze(candidate.descriptor, usage, candidate.endpoint))', worker)
        self.assertIn('require(model.binding == candidate.descriptor.binding)', worker)
        self.assertIn('freezeCandidate(lease, saved, candidate, nextUsage())', worker)
        self.assertNotIn('resolveSummaryQueue(', worker)
        self.assertNotIn('describeQueue(', worker)

    def test_default_title_retains_the_configuration_revision_and_revocation_checks(self):
        store = (MAIN / 'title/TitleModelSettingsStore.kt').read_text()
        current = store.split('fun <T> whileCurrent(', 1)[1].split('\n    }', 1)[0]
        self.assertIn('if (!current.automatic || current.revision != revision) unavailable()', current)
        default, custom = current.split('else withResolved(current, binding)', 1)
        self.assertIn('if (binding == null)', default)
        self.assertLess(default.index('if (current.enabled) unavailable()'), default.index('commit()'))
        self.assertLess(custom.index('if (it != frozen) unavailable()'), custom.index('commit()'))
        coordinator = (MAIN / 'title/TitleModelCoordinator.kt').read_text()
        self.assertIn('settings.whileCurrent(attempt.binding, attempt.provider, job.configurationRevision)', coordinator)
        self.assertIn('closed || job.revoked || Thread.currentThread().isInterrupted', coordinator)
        self.assertIn('if (cancelled(job)) return@synchronized TitleOutcome.OWNER_REVOKED', coordinator)
        self.assertIn('settings.whileCurrent(attempt.binding, provider, job.configurationRevision) { '
                      'saved = commits.commit(job.original, title, receipt())', ' '.join(coordinator.split()))

    def test_auxiliary_vision_only_freezes_for_pictures_when_native_is_explicitly_off(self):
        controller = (MAIN / 'ChatController.kt').read_text()
        capture = controller.split('internal fun captureImageRoute(', 1)[1].split('internal fun independentConfigurationChanging', 1)[0]
        self.assertIn('main.imageInputSupported != false || !independentModels.visionSelection().enabled', capture)
        self.assertLess(capture.index('main.imageInputSupported != false'), capture.index('independentModels.freeze('))
        send = controller.split('val imageHistory =', 1)[1].split('var auxiliaryPort:', 1)[0]
        self.assertIn('if (videoPlan != null) emptyList() else preparedContext.messages', send)
        self.assertNotIn('physicalVideoHistory.rows', send)
        self.assertNotIn('actionRevision?.prefix', send)
        self.assertIn('requiresAuxiliaryVision(requestProvider, imageHistory)', send)
        self.assertNotIn('imageHistory + user', send)
        self.assertIn('preparedContext.frozen.pendingMessages.singleOrNull()', send)
        self.assertLess(controller.index('val preparedContext ='), controller.index('val imageHistory ='))
        self.assertIn('if (auxiliaryNeeded) independentModels.visionSelection()', send)
        self.assertIn('auxiliaryFrozen == null || independentModels.isCurrent(auxiliaryEpoch)', send)
        helper = (MAIN / 'model/auxiliary/AuxiliaryModelSelection.kt').read_text()
        self.assertIn('main.imageInputSupported == false && MessageHistory.expand(history)', helper)
        self.assertIn('row.blocks.any { it is MessageBlock.Image }', helper)
        self.assertIn('require(candidate.snapshot.imageInputSupported == true)', helper)

    def test_independent_picker_uses_selected_catalog_capability_and_updates_confirmed_label_first(self):
        source = (MAIN / 'ui/screens/settings/IndependentModelScreen.kt').read_text()
        self.assertIn('if (slot == IndependentModelSettings.Slot.VISION) choice.selection.record.settings.visionSupported', source)
        self.assertIn('else if (choice.key == selectedKey) record?.imageInput else null', source)
        self.assertIn('store.save(slot, settings, assistantId, enabled, images)', source)
        self.assertLess(source.index('record = saved'), source.index('source.remember(feature, choice)'))
        self.assertLess(source.index('label = choice.label'), source.index('source.remember(feature, choice)'))
        self.assertLess(source.index('selectedKey = choice.key'), source.index('source.remember(feature, choice)'))

    def test_saved_title_is_silent_but_refresh_and_failure_notices_remain(self):
        controller = (MAIN / 'ChatController.kt').read_text()
        self.assertNotIn('会话标题已保存', controller)
        self.assertIn('TitleOutcome.SAVED -> null', controller)
        self.assertIn('TitleOutcome.SAVED) titleRevision++', controller)
        self.assertIn('标题或用量保存结果未确认', controller)
        self.assertIn('独立标题配置不可用', controller)
        activity = (MAIN / 'MainActivity.kt').read_text()
        self.assertIn('controller.consumeTitleNotice()?.let { toast(it) }', activity)

if __name__ == '__main__':
    unittest.main()
