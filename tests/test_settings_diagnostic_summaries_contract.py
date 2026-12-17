"""Source contracts for diagnostic row summaries; Android behavior is tested separately."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
HOST = ROOT / "app/src/main/kotlin/app/daiyu/android/ui/screens/settings/SettingsDiagnosticsHost.kt"
ACTIVITY = ROOT / "app/src/androidTest/kotlin/app/daiyu/android/SettingsDiagnosticsActivityTest.kt"


class SettingsDiagnosticSummariesContractTest(unittest.TestCase):
    def setUp(self):
        self.source = HOST.read_text()
        self.row = self.source.split("internal fun SettingsDiagnosticRow(", 1)[1]

    def test_export_summary_is_the_fixed_action_description(self):
        action = self.row.split('"export_logs" ->', 1)[1].split('"clear_logs" ->', 1)[0]
        self.assertIn('summary = "导出页面性能与诊断事件JSON"', action)
        self.assertNotRegex(action, r"summary\s*=\s*(?:status|ui\.)")

    def test_clear_summary_is_the_fixed_action_description(self):
        action = self.row.split('"clear_logs" ->', 1)[1]
        self.assertIn('summary = "清理所有日志"', action)
        self.assertNotRegex(action, r"summary\s*=\s*(?:status|ui\.)")

    def test_logging_row_keeps_its_description_when_recording_is_toggled(self):
        logging = self.row.split('"logging" ->', 1)[1].split('"export_logs" ->', 1)[0]
        self.assertIn("summary = status ?: ", logging)
        self.assertIn('summary = status ?: "记录页面帧率与故障；开启后查询失败会本机保存最近 2 次回答正文和来源链接，并包含在诊断导出中，分享前请检查敏感内容"', logging)
        self.assertIn("else -> ui.notice", self.row)
        for status in ("正在读取诊断日志…", "诊断日志不可用；可清除后重新记录"):
            self.assertIn(status, self.row)
        self.assertIn('fun mutate(success: String? = null, work: () -> Unit)', self.source)
        self.assertIn('mutate { checkNotNull(store).setEnabled(enabled) }', self.source)
        self.assertNotIn('已开启诊断记录', self.source)
        self.assertNotIn('已关闭诊断记录', self.source)

    def test_processing_hint_is_absent_without_removing_the_busy_guards(self):
        status = self.row.split("val status = when {", 1)[1].split("when (entry.id)", 1)[0]
        self.assertNotIn("正在处理诊断日志", self.source)
        self.assertNotIn("ui.busy", status)
        self.assertIn('summary = status ?: "记录页面帧率与故障；开启后查询失败会本机保存最近 2 次回答正文和来源链接，并包含在诊断导出中，分享前请检查敏感内容"', self.row)
        self.assertIn("enabled = available", self.row)
        self.assertIn("if (!admitted() || busy || pickerPending || store == null) return", self.source)
        self.assertIn("busy = true; notice = null", self.source)
        self.assertIn("finally { busy = false }", self.source)

    def test_operation_availability_keeps_busy_and_corruption_guards_not_recording_enabled(self):
        self.assertIn("val available = ui.state.loaded && !ui.state.unavailable && !ui.busy", self.row)
        self.assertIn("onClick = if (available) ui.export else null", self.row)
        self.assertIn("onClick = if (ui.state.loaded && !ui.busy) ui.clear else null", self.row)
        controls = self.source.split("private fun rememberSettingsDiagnostics(", 1)[1]
        for action in ("export", "clear"):
            block = controls.split(action + " = {", 1)[1].split("},", 1)[0]
            self.assertNotIn("state.enabled", block)
            self.assertIn("admitted()", block)
            self.assertIn("!busy && !pickerPending", block)

    def test_android_regression_covers_real_off_on_off_and_scoped_descriptions(self):
        source = ACTIVITY.read_text()
        case = source.split("fun testActionSummariesStayFixedAcrossLoggingToggleAndClearCancellation()", 1)[1].split("fun testRealProducer", 1)[0]
        self.assertGreaterEqual(case.count("assertActionSummaries()"), 4)
        self.assertEqual(case.count("assertLoggingSummary()"), 4)
        self.assertIn('hasText("记录页面帧率与故障；开启后查询失败会本机保存最近 2 次回答正文和来源链接，并包含在诊断导出中。分享前请检查敏感内容")', case)
        self.assertEqual(case.count('.assertIsOff()'), 2)
        self.assertIn('.assertIsOn()', case)
        self.assertIn('awaitControl("logging disabled")', case)
        self.assertIn('node("dialog-cancel").performClick()', case)
        self.assertIn('assertArrayEquals(durableBefore, fixture.diagnosticsFile.readBytes())', case)
        self.assertIn('assertDisabledSnapshotRetainsLog(saved, fixture.diagnostics.exportSnapshot())', case)
        self.assertIn('assertEquals(databaseBefore, fixture.database.exportBackup())', case)
        self.assertIn('assertEquals(0, fixture.opens.get())', case)
        self.assertIn('hasText(summary) and hasAnyAncestor(hasTestTag("settings-row:$title"))', source)
        self.assertIn('val actionableRow = hasTestTag("settings-row:$title") and hasClickAction()', source)
        self.assertIn('ui.onAllNodes(actionableRow).fetchSemanticsNodes().isNotEmpty()', source)
        self.assertIn('node("settings-row:$title").assertIsEnabled().assertHasClickAction()', source)
        self.assertNotRegex(case, r"Thread\.sleep|delay\(")
        export = source.split("fun testExportWritesOnlyStructuredSnapshotToAnExplicitDocumentTarget()", 1)[1].split("fun testDiagnosticWriteFailure", 1)[0]
        self.assertIn('awaitControl("logging disabled before export")', export)
        self.assertIn('assertDisabledSnapshotRetainsLog(actual, fixture.diagnostics.exportSnapshot())', export)
        self.assertIn('assertFalse(fixture.diagnostics.state.value.enabled)', export)
        helper = source.split("private fun assertDisabledSnapshotRetainsLog(", 1)[1].split("    fun testAction", 1)[0]
        for token in ('expected.remove("runtime_trace"); actual.remove("runtime_trace")',
                      'assertEquals(expected.toString(), actual.toString())',
                      'earlierTrace.length() - count + index', 'laterTrace.getJSONObject(index).toString()',
                      'Existing runtime evidence must survive cancellation/export',
                      'assertEquals(minOf(256, earlierTrace.length() + appended), laterTrace.length())',
                      'assertEquals("CHAT_PRESENTATION", row.getString("stage"))',
                      'assertEquals("END", row.getString("code"))', 'detail.get(key) is Number'):
            self.assertIn(token, helper)
        self.assertIn('"RUN_FAILED"', export)



if __name__ == "__main__":
    unittest.main()
