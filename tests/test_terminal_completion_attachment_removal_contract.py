"""Production routing and independent cloud regression coverage for retained terminal jobs and chips."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
MAIN = ROOT / "app/src/main/kotlin/app/daiyu/android"
UNIT = ROOT / "app/src/test/kotlin/app/daiyu/android"
DEVICE = ROOT / "app/src/androidTest/kotlin/app/daiyu/android"


class TerminalCompletionAttachmentRemovalContract(unittest.TestCase):
    def test_original_job_read_settles_only_strict_matching_completion_without_execution(self):
        source = (MAIN / "integration/tools/RunCommandTools.kt").read_text()
        read = source.split('"terminal_read", 1,', 1)[1].split('"read_image", 1,', 1)[0]
        self.assertIn("expected.transport.read(id, offset, limit)", read)
        self.assertIn("settleCompletion(id, expected, result)", read)
        settle = source.split("private fun settleCompletion", 1)[1].split("private fun refreshCompletionBeforeApproval", 1)[0]
        for token in ("TerminalJobCompletionEvidence.observed(result, expected.record)",
                      "awaitingCompletion[id] !== expected", "awaitingCompletion.remove(id)", "verifiedCompletions[id] = expected.callId"):
            self.assertIn(token, settle)
        approval = source.split("approve = { call ->", 1)[1].split("admit = { call ->", 1)[0]
        self.assertLess(approval.index("refreshCompletionBeforeApproval(call)"), approval.index("!fenced()"))
        refresh = source.split("private fun refreshCompletionBeforeApproval", 1)[1].split("fun tools()", 1)[0]
        self.assertIn("if (closed || unknown) null else awaitingCompletion.values.singleOrNull()", refresh)
        self.assertIn("expected.transport.read(id, 0, 1)", refresh)
        self.assertNotIn(".execute(", read + refresh)
        self.assertNotIn("unknown = false", read + refresh + settle)
        evidence = (MAIN / "terminal/TerminalJobCompletionEvidence.kt").read_text()
        for token in ('value.opt("owner") == record.owner', 'value.opt("scope") == record.scope',
                      'value.opt("session_id") == record.sessionId', 'value.opt("job_id") == record.jobId',
                      'value.opt("backend") == record.backend', 'value.opt("mode") == record.mode',
                      'value.opt("execution") == "executed"', 'value.opt("state") == "exited"',
                      'value.opt("output_complete") == true', 'value.opt("scope_drain_confirmed") == true',
                      'code is Int || code is Long'):
            self.assertIn(token, evidence)
        catalog = (MAIN / "integration/tools/RunCatalogTools.kt").read_text()
        self.assertIn('commands?.observeOutcomes(invocations.zip(results).filter { it.first.name == "terminal_exec" }', catalog)
        self.assertIn('fenceUncertainTools(uncertain - "terminal_exec")', catalog)
        self.assertIn('if ("terminal_exec" in names) commands?.markUnknown()', catalog)
        self.assertIn("originalJobCompletionReopensCommandAdmissionThroughTheCentralCatalogWithoutReplay",
                      (UNIT / "integration/tools/RunCatalogToolsTest.kt").read_text())

    def test_pending_snapshot_separates_command_status_from_the_tool_receipt(self):
        evidence = (MAIN / "terminal/TerminalJobCompletionEvidence.kt").read_text()
        for key in ('matchesLive(value, record)', 'value.opt("wait_pending") != true',
                    'value.isNull("process_identity_failure")', 'WaitState.FINALIZING_OUTPUT',
                    '.put("snapshot_only", true)', '.put("completed", false)', '.put("replay_allowed", false)'):
            self.assertIn(key, evidence)
        source = (MAIN / "integration/tools/RunCommandTools.kt").read_text()
        self.assertIn('TerminalJobCompletionEvidence.pendingSnapshot(raw, waiting)', source)
        self.assertIn('terminal_previous_job_in_progress:job_id=', source)
        self.assertIn('terminal_previous_outcome_unknown_no_resend', source)
        mapper = (MAIN / "ui/screens/chat/conversation/ChatTurnMapper.kt").read_text()
        self.assertIn('if (display.terminalWaiting) WorkStepState.AWAITING_EXIT', mapper)
        self.assertIn('if (display.terminalReadSucceeded) WorkStepState.OK', mapper)
        self.assertIn('if (display.terminalReadSucceeded) ToolActivityUi.OUTPUT_READ', mapper)
        command_tests = (UNIT / "integration/tools/RunCommandToolsTest.kt").read_text()
        for name in ('pendingAfterProcessExitDoesNotPublishAFinalExitCode',
                     'mismatchedPendingPollIsUnknownNotPendingAndDoesNotReplay',
                     'verifiedExitAtAdmissionClearsPreviousPendingWithoutReplay'):
            self.assertIn(name, command_tests)

    def test_unknown_terminal_card_is_retained_without_claiming_environment_or_dispatch(self):
        source = (MAIN / "ui/screens/chat/conversation/ChatScreenModels.kt").read_text()
        self.assertIn('!awaitingDispatch && (category !in setOf("terminal", "background_job")', source)
        self.assertIn('!executionTargetLabel.isNullOrBlank() || state == WorkStepState.UNKNOWN', source)
        regression = (UNIT / "ui/screens/chat/conversation/TerminalToolTargetTest.kt").read_text()
        self.assertIn("dispatchedUnknownWithoutTargetSurvivesCompletionAndRestoreWithoutInventingIdentity", regression)
        self.assertIn("assertNull(step.executionTargetLabel)", regression)
        self.assertIn("assertFalse(step.copy(awaitingDispatch = true).isVisibleInWorkflow)", regression)

    def test_attachment_membership_invalidates_raster_and_removal_remains_per_item(self):
        references = (MAIN / "ui/screens/chat/conversation/ComposerReferenceChips.kt").read_text()
        self.assertIn("ObserveComposerAttachmentVisual(references)", references)
        self.assertIn("key(reference.line, reference.serialized)", references)
        self.assertIn("ObserveComposerAttachmentVisual(state.items)",
                      (MAIN / "ui/screens/chat/attachments/ImageAttachments.kt").read_text())
        host = (MAIN / "ImageChatHost.kt").read_text().split("fun remove(key:", 1)[1].split("fun actions(", 1)[0]
        self.assertIn("target.attachments.remove(key)", host)
        self.assertIn("delete(listOf(removed.attachment))", host)
        self.assertIn("persisted = saved", host)
        self.assertNotIn("attachments.clear(", host)
        for name, token in (("ChatComposerReferencesActivityTest.kt", "testRemovingOneOfThreeReferencesKeepsSurvivorsAcrossEditingAndEditorRemount"),
                            ("ui/screens/chat/attachments/ImageAttachmentsUiTest.kt", "testRemovingOneCompactImageKeepsOtherAssetsAndTheirRasterPixels")):
            self.assertIn(token, (DEVICE / name).read_text())

    def test_removal_diagnostics_are_bounded_identity_only_and_distinguish_store_from_ui(self):
        source = (MAIN / "diagnostics/RuntimeDiagnostics.kt").read_text()
        for token in ('"owner_key"', '"draft_revision"', '"target_key"', '"before_count"', '"after_count"',
                      '"before_keys"', '"after_keys"', '"persisted"', '"visible"', '"height"',
                      'before.take(32).map(::identity)', 'after.take(32).map(::identity)',
                      '(!enabled && attachment == null && presentation == null)'):
            self.assertIn(token, source)
        self.assertIn("AttachmentPhase.PERSISTED", (MAIN / "MainActivity.kt").read_text())
        self.assertIn("AttachmentPhase.PERSIST_FAILED", (MAIN / "MainActivity.kt").read_text())
        self.assertIn("attachmentRemovalIsTraceableWithoutVerboseTracingAndNeverLogsSourceNames",
                      (UNIT / "diagnostics/RuntimeDiagnosticsTest.kt").read_text())


if __name__ == "__main__":
    unittest.main()
