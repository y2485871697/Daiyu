"""Tool fixtures exercise live runner admission, never revive a finished owner."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
TESTS = ROOT / 'app/src/androidTest/kotlin/app/daiyu/android'


class LiveExecutionOwnerFixtureContractTests(unittest.TestCase):
    def test_owner_is_captured_only_after_the_real_runner_reaches_its_model_gate(self):
        source = (TESTS / 'LiveExecutionOwnerFixtures.kt').read_text()
        for token in ('override fun bindOwner(owner: RunExecutionOwner) { captured.set(owner) }',
                      'RunnerOptions(receiptBatchExecutor = receiver)',
                      'runner.run(message, emptyList())',
                      'entered.countDown()\n                release.await()',
                      'check(entered.await(5, TimeUnit.SECONDS))',
                      'if (result.isDone) error(', 'owner = checkNotNull(captured.get())'):
            self.assertIn(token, source)
        self.assertLess(source.index('worker.start()'), source.index('check(entered.await'))
        self.assertLess(source.index('if (result.isDone)'), source.index('owner = checkNotNull'))
        self.assertEqual(1, source.count('entered.countDown()'))
        self.assertNotIn('finally { entered.countDown()', source)
        for token in ('getDeclaredField', 'getDeclaredConstructor', 'isAccessible', 'Thread.sleep'):
            self.assertNotIn(token, source)

    def test_completion_preserves_the_terminal_oracle_and_bounded_worker_cleanup(self):
        source = (TESTS / 'LiveExecutionOwnerFixtures.kt').read_text()
        complete = source.split('fun complete(): Message {', 1)[1].split('private fun stopAfterFailure', 1)[0]
        for token in ('release.countDown()', 'result.get(5, TimeUnit.SECONDS)', 'worker.join(5_000)',
                      'check(!worker.isAlive)', 'check(message.status == RunStatus.COMPLETED)',
                      'stopAfterFailure(failure)', 'throw failure'):
            self.assertIn(token, complete)
        self.assertLess(complete.index('release.countDown()'), complete.index('result.get('))
        cleanup = source.split('private fun stopAfterFailure', 1)[1]
        for token in ('runner.stop()', 'release.countDown()', 'worker.interrupt()',
                      'worker.join(5_000)', 'check(!worker.isAlive)', 'failure.addSuppressed(cleanup)'):
            self.assertIn(token, cleanup)
        self.assertIn('fixtures.forEach { fixture ->', source)
        self.assertIn('failure!!.addSuppressed(caught)', source)
        self.assertIn('failure?.let { throw it }', source)

    def test_browser_gui_and_device_tools_share_real_live_admission(self):
        for path in ('browser/BrowserDownloadLedgerAndroidTest.kt',
                     'browser/CatalogBrowserBindingAndroidTest.kt',
                     'gui/GuiCatalogProductionTest.kt',
                     'integration/tools/AndroidToolIntegrationTest.kt'):
            with self.subTest(path=path):
                source = (TESTS / path).read_text()
                self.assertIn('private val owners = LiveExecutionOwnerFixtures()', source)
                self.assertIn('owners.start(', source)
                self.assertIn('owners.close()', source)
                self.assertNotIn('var captured: RunExecutionOwner?', source)
                self.assertNotIn('var result: RunExecutionOwner?', source)
        source = (TESTS / 'integration/tools/AndroidToolIntegrationTest.kt').read_text()
        self.assertLess(source.index('readResources.forEach { it.close() }'), source.index('owners.close()'))

    def test_fresh_browser_root_is_removed_only_after_finally_observes_real_drain(self):
        source = (TESTS / 'browser/CatalogBrowserBindingAndroidTest.kt').read_text()
        method = source.split('fun testFreshFilesRootWorkerMkdirThenActualAndroidHostSucceedsWithoutPreviewIO()', 1)[1].split('fun testPrivateRootHelper', 1)[0]
        cleanup = method.split('} finally {', 1)[1]
        for token in ('binding?.let { opened ->', 'opened.close()',
                      'TimeUnit.SECONDS.toNanos(5)', 'opened.closeStatus().successful',
                      'assertTrue(opened.closeStatus().successful)', 'Files.walk(freshFiles.toPath())',
                      'testFailure?.addSuppressed(cleanup) ?: throw cleanup'):
            self.assertIn(token, cleanup)
        self.assertLess(cleanup.index('assertTrue(opened.closeStatus().successful)'), cleanup.index('Files.walk('))

    def test_retained_children_observe_real_parent_completion_before_finish(self):
        source = (TESTS / 'storage/SQLiteChildTaskStoreTest.kt').read_text()
        sealed = source.split('fun testSealedBindingCannotAdmitDirectedWorkAndSourceKeepsCapacityUntilDrain()', 1)[1].split('\n    fun ', 1)[0]
        self.assertLess(sealed.index('owners.complete(owner)'), sealed.index('supervisor.finishParent(binding)'))
        self.assertIn('ChildTaskCommandReceipt.Rejected("child_binding_closed")', sealed)
        self.assertIn('assertFalse(supervisor.isReleased(binding))', sealed)
        retained = source.split('fun testRetainedChildCompletesAfterParentCompletionAndSurvivesDatabaseReopen()', 1)[1].split('\n    fun ', 1)[0]
        for token in ('val parentMessage = owners.complete(owner)',
                      'assertEquals(RunStatus.COMPLETED, parentMessage.status)', 'db.save(parentMessage)',
                      'supervisor.finishParent(binding)', 'assertEquals(1L, child.cancelled.count)',
                      'assertEquals(row, restored)', 'assertEquals(ChildTaskStatus.COMPLETED, row.status)'):
            self.assertIn(token, retained)
        self.assertLess(retained.index('owners.complete(owner)'), retained.index('db.save(parentMessage)'))
        self.assertLess(retained.index('db.save(parentMessage)'), retained.index('supervisor.finishParent(binding)'))
        self.assertNotIn('parentMessage.copy(status = RunStatus.COMPLETED)', retained)
        self.assertLess(source.index('try { owners.close() } finally'), source.index('leases.forEach { it.close() }'))
