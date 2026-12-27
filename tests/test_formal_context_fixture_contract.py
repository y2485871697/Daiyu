"""Protect cloud-pressure policy and explicit summary responsibilities during fixture migration."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
DEVICE = ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/context'


class FormalContextFixtureContractTests(unittest.TestCase):
    def test_token_tail_trigger_uses_current_full_window_policy_and_keeps_legacy_branch(self):
        source = (ROOT / 'core-domain/src/main/kotlin/app/daiyu/android/domain/context/ContextPolicy.kt').read_text()
        body = source.split('fun shouldCompress(', 1)[1].split('/** Sending capacity', 1)[0]
        self.assertIn('enabled && contextTokens != null', body)
        self.assertIn('CodexContextPolicy.autoCompactLimit(contextTokens, triggerPercent)', body)
        self.assertIn('else estimatedTokens >= (contextTokens - reserveTokens) * triggerPercent / 100', body)
        self.assertNotIn('compactSpec', body)
        tests = (ROOT / 'core-domain/src/test/kotlin/app/daiyu/android/domain/context/ContextPolicyBoundaryTest.kt').read_text()
        for token in ('tokenTailTriggerUsesTheFullWindowRegardlessOfReservation',
                      'listOf(32_000L, 128_000L, 272_000L)', 'listOf(1_000L, 4_000L)',
                      'listOf<Long?>(null, 16_000L)', 'policy.shouldCompress(threshold - 1)',
                      'policy.shouldCompress(threshold)', 'policy.shouldCompress(28_799)',
                      'policy.shouldCompress(28_800)'):
            self.assertIn(token, tests)

    def test_preparation_pressure_fixture_leaves_compression_to_the_runner(self):
        source = (DEVICE / 'ContextServiceTest.kt').read_text()
        body = source.split('fun testProductionPreparationLeavesHarnessPressureToTheRunner()', 1)[1].split('fun testOverflowWithoutConfirmedCloudInput', 1)[0]
        for token in ('seed(3, repetitions = 4500)', 'val original = service.displayHistory(owner)',
                      'CompressionPolicy(true, 131072, reserveTokens = 0, tokenTail = true)',
                      'service.prepareSend(owner, policy, ContextSummarizer { summaries++;',
                      'assertEquals(0, summaries)', 'assertEquals(original, prepared.messages)',
                      'assertTrue(compressionRows(owner).isEmpty())'):
            self.assertIn(token, body)
        self.assertNotIn('TokenTailCompression.historyTokens', body)

    def test_prepare_keeps_pending_and_isolation_without_reintroducing_local_hard_gate(self):
        source = (DEVICE / 'ProductionContextPreparationTest.kt').read_text()
        body = source.split('fun testTokenTailPreparationKeepsOversizedPendingWithoutSummaryReadOrLocalRejection()', 1)[1].split('\n    fun ', 1)[0]
        for token in ('assertEquals(1948L, frozen.policy.sendBudgetTokens)',
                      'val text = "too large ".repeat(1000)', 'assertTrue(frozen.policy.tokenTail)',
                      'assertFalse(frozen.policy.enabled)', 'val prepared = coordinator.prepare(frozen)',
                      'assertEquals(listOf(pending), prepared.messages)',
                      'assertTrue(prepared.history.messages.isEmpty())', 'assertNull(prepared.archiveId)',
                      'prepared.expectedHistoryRevision',
                      'assertEquals(listOf(ProductionCompressionSettingsStore.NAMESPACE), reads)',
                      'assertEquals(text, db.draft())', 'assertTrue(db.conversations().isEmpty())'):
            self.assertIn(token, body)
        service = (ROOT / 'app/src/main/kotlin/app/daiyu/android/context/ContextService.kt').read_text()
        prepare = service.split('private fun prepareSendInternal(', 1)[1].split('return before to revision', 1)
        self.assertEqual(2, len(prepare))
        self.assertIn('effective(db, id, originals, activeOnly = true)', prepare[0])
        for local_gate in ('estimateSendContextTokens(', 'shouldCompress(', 'fitsSendBudget(', 'summarizer.summarize('):
            self.assertNotIn(local_gate, prepare[0] + body)

    def test_explicit_summary_uses_frozen_model_and_keeps_wire_and_original_history_oracles(self):
        source = (DEVICE / 'SummaryProfilePreparationTest.kt').read_text()
        body = source.split('fun testSavedProfileFreezeThenExplicitCompressionUsesFrozenOptionsAndPublishesSummary()', 1)[1].split('\n    private fun ', 1)[0]
        order = ('val original = service.displayHistory(owner)', 'val frozen = coordinator.freeze(',
                 'assertTrue(frozen.policy.enabled)', 'assertEquals(0, connections)', 'store.save(profile(',
                 'val uncompressed = coordinator.prepare(frozen)', 'assertEquals(0, connections)',
                 'assertNull(uncompressed.archiveId)', 'assertEquals(original, uncompressed.history.messages)',
                 'val bound = checkNotNull(frozen.runtimeModel)', 'val archive = service.compress(',
                 'val prepared = coordinator.prepare(afterCompression)', 'assertEquals(1, connections)')
        cursor = 0
        for token in order:
            position = body.find(token, cursor)
            self.assertGreaterEqual(position, cursor, token)
            cursor = position + len(token)
        for token in ('val afterCompression = coordinator.freeze(owner, emptyList(), cancellation, usage.usagePort,',
                      'fail("consumed preparation must reject replay")',
                      'assertEquals("此次准备已失效，请重新准备", failure.message)',
                      'HarnessContextSummarizer(bound, cancellation,', 'retainTail = false',
                      'replayProtocol = ProviderProtocol.RESPONSES', 'assertEquals(archive, prepared.archiveId)',
                      'assertNotNull(prepared.archiveId)', 'assertEquals(original, service.displayHistory(owner))',
                      'assertEquals("wire-summary", request.getString("model"))',
                      'assertEquals(0.4, request.getDouble("temperature"), 0.0)',
                      'assertEquals(0.8, request.getDouble("top_p"), 0.0)',
                      'assertEquals("auto", request.getString("service_tier"))',
                      'assertEquals(2000, request.getInt("max_output_tokens"))',
                      'request.getJSONArray("tools").length() == 0'):
            self.assertIn(token, body)

    def test_child_trigger_keeps_full_window_boundary_separate_from_harness_retention(self):
        source = (ROOT / 'app/src/test/kotlin/app/daiyu/android/context/ChildCompressionSettingsTest.kt').read_text()
        for token in ('assertFalse(policy.shouldCompress(217599L))',
                      'assertTrue(policy.shouldCompress(217600L))',
                      'assertFalse(policy.shouldCompress(spec.thresholdTokens))',
                      'assertEquals(202368L, spec.thresholdTokens)',
                      'assertEquals(42864L, spec.retainTokens)',
                      'assertEquals(267904L, policy.sendBudgetTokens)',
                      'main.coordinatorSettings()).shouldCompress(Long.MAX_VALUE)',
                      'for (mainAutomatic in listOf(false, true))',
                      '32768 -> 26214L', '272000 -> 217600L',
                      'if (threshold == null) assertFalse(policy.shouldCompress(Long.MAX_VALUE))',
                      'assertFalse(policy.shouldCompress(threshold - 1))',
                      'assertTrue(policy.shouldCompress(threshold))'):
            self.assertIn(token, source)


    def test_device_token_tail_trigger_uses_full_window_not_harness_cutoff(self):
        source = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/context/TokenTailCompressionTest.kt').read_text()
        for token in ('assertFalse(policy.shouldCompress(202368))',
                      'assertFalse(policy.shouldCompress(217599))',
                      'assertTrue(policy.shouldCompress(217600))',
                      'assertTrue(policy.fitsSendBudget(267904))',
                      'assertFalse(policy.fitsSendBudget(267905))',
                      'reserveTokens = 2000).shouldCompress(6400)'):
            self.assertIn(token, source)
        self.assertNotIn('assertTrue(policy.shouldCompress(202368))', source)
