from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]


class RegressionFixtureContractTests(unittest.TestCase):
    def test_catalog_seed_types_are_not_qualified_through_fixture_app(self):
        paths = (
            "ControllerChildModelsTest.kt",
            "ControllerChildRetentionTest.kt",
            "model/usage/ControllerUsageAttributionTest.kt",
        )
        for path in paths:
            with self.subTest(path=path):
                source = (ROOT / "app/src/androidTest/kotlin/app/daiyu/android" / path).read_text()
                for name in ("SavedCatalogModel", "CatalogModelParameters", "CatalogCommitResult"):
                    qualified = "app.daiyu.android.model.catalog." + name
                    self.assertIn("import " + qualified + "\n", source)
                    body = "\n".join(line for line in source.splitlines() if not line.startswith("import "))
                    self.assertNotIn(qualified, body)
                self.assertIn("CatalogModelParameters(localIdentity = child.id)", source)
                self.assertIn("== CatalogCommitResult.COMMITTED", source)

    def test_consuming_pty_poll_returns_on_first_success(self):
        source = (ROOT / "app/src/test/kotlin/app/daiyu/android/terminal/PtySessionHostTest.kt").read_text()
        helper = source.split("fun await(condition: () -> Boolean)", 1)[1].split("        try {", 1)[0]
        self.assertIn("2_000_000_000L", helper)
        self.assertIn("if (condition()) return", helper)
        self.assertNotIn("while (!condition()", helper)
        self.assertIn("assertTrue(condition())", helper)
        self.assertIn("contentEquals(\"tail\".toByteArray())", source)
        self.assertIn("assertEquals(\"\", session.readAvailable().getString(\"stdout_base64\"))", source)

    def test_usage_controller_injects_and_closes_the_real_shizuku_host(self):
        source = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/model/usage/ControllerUsageAttributionTest.kt').read_text()
        self.assertIn('import app.daiyu.android.shizuku.ShizukuAuthorization', source)
        self.assertIn('private val shizukuAuthorization = ShizukuAuthorization(app)', source)
        self.assertIn('shizukuAuthorizationOverride = shizukuAuthorization', source)
        self.assertIn('controller.stop(); controller.close(); shizukuAuthorization.close(); app.balances.close()', source)
        self.assertIn('val accepted = f.controller.sendWithChildren(f.conversation, "parent task")', source)
        self.assertIn('assertNotNull(f.controller.problem, accepted)', source)
        for token in ('assertEquals(2L, stats.summary.main.requestSnapshotCount)',
                      'assertEquals(1L, stats.summary.child.requestSnapshotCount)',
                      'assertEquals(25L, stats.summary.combined.input.reportedTokens)',
                      'assertEquals(6L, stats.summary.combined.output.reportedTokens)',
                      'assertEquals(10L, stats.summary.combined.cached.reportedTokens)'):
            self.assertIn(token, source)

    def test_receipt_read_failure_uses_the_real_reader_for_all_original_projections(self):
        source = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ToolReceiptPauseActivityTest.kt').read_text()
        self.assertNotIn('toolReceiptReadFailed', source)
        method = source.split('fun testReturnedResultsWithoutLiveOwnerStayUnknownAcrossBothHostProjectionPathsUntilTheirExactReadCompletes()', 1)[1].split('private fun verifyFailedReceiptRead(', 1)[0]
        self.assertIn('for (useDisplay in listOf(false, true)) for (status in listOf(RunStatus.RUNNING, RunStatus.COMPLETED))', method)
        self.assertIn('complete.invoke(activity, request, currentKey(), snapshot)', method)
        self.assertIn('verifyFailedReceiptRead(useDisplay, status)', method)
        failure = source.split('private fun verifyFailedReceiptRead(', 1)[1]
        for token in ('activity.toolReceiptReader = { _, _ ->', 'entered.countDown()',
                      'throw java.io.IOException("receipt read unavailable")',
                      'entered.await(8, TimeUnit.SECONDS)', 'call("publishChat")',
                      'field("toolReceiptRequested").get(activity) == null',
                      'field("toolReceiptRequest").get(activity) == null',
                      'loadedKey()?.canDisplayFor(currentKey()) != true',
                      'assertEquals(List(3) { WorkStepState.UNKNOWN }',
                      'assertEquals(List(3) { ToolActivityUi.UNKNOWN }',
                      'activity.toolReceiptReader = receiptReader', 'awaitReceipts()',
                      'assertEquals(expected, steps().map { it.state })',
                      'assertEquals(0, fixture.opens.get())', 'displayState.value = previousDisplay'):
            self.assertIn(token, failure)
        self.assertNotIn('val pending = Job()', failure)
        self.assertEqual(2, failure.count('assertEquals(0, fixture.opens.get())'))
        self.assertIn('ui.onNodeWithTag("tool-step-header:receipt-$index").scrollToVisible()', source)
