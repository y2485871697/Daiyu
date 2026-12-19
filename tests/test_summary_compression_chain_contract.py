"""Guard the production compression routes and per-request durable admission seams."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
APP = ROOT / "app/src/main/kotlin/app/daiyu/android"
DOMAIN = ROOT / "core-domain/src/main/kotlin/app/daiyu/android/domain"

class SummaryCompressionChainContract(unittest.TestCase):
    def test_confirm_submits_once_without_a_second_confirmation_surface(self):
        dialog = (APP / "ui/screens/chat/context/CompressionConversationDialog.kt").read_text()
        route = (APP / "ui/screens/chat/context/ContextManagementPanel.kt").read_text()
        self.assertIn('"确定", onConfirm', dialog)
        self.assertNotIn("context-compression-confirmation", dialog)
        self.assertIn("adapter.submitCompression(selection)", route)
        self.assertNotIn("adapter.requestCompression()", route)
        self.assertIn("state?.compressionAccepted == true && isCurrent()", route)

    def test_manual_snapshot_is_read_under_the_admitted_worker_not_on_open(self):
        adapter = (APP / "context/ContextManagementControllerAdapter.kt").read_text()
        controller = (APP / "ChatController.kt").read_text()
        submit = controller.split("private fun submitContextCompression", 1)[1].split("internal fun invalidateContextManagement", 1)[0]
        running, idle = submit.split("val token = IdleCompression(owner.conversationId)", 1)
        self.assertIn("else null", adapter.split("override fun submitCompression(selection:", 1)[1].split("private fun selectCompressionLegacy", 1)[0])
        self.assertLess(running.index("running.requestCompaction(create ="), running.index("backend.snapshotForCompression(lease)"))
        self.assertLess(running.index("if (!accepted) return"), running.index("postCompressionActivity(waiting)"))
        self.assertEqual(1, running.count("postCompressionActivity(waiting)"))
        self.assertNotIn("reservePreparation(", idle)
        self.assertLess(idle.index("contextManagementExecutor.execute"), idle.index("backend.snapshotForCompression(lease)"))
        self.assertLess(idle.index("backend.snapshotForCompression(lease)"), idle.index("backend.selectCompression(lease, snapshot, selection)"))
        self.assertIn("compressionFailureMessage(failure)", idle)

    def test_live_manual_request_only_queues_without_cancelling_the_tool_or_stream(self):
        runner = (DOMAIN / "ChatRunner.kt").read_text()
        queued = runner.split("fun requestCompaction(", 1)[1].split("@Volatile private var pauseRequested", 1)[0]
        self.assertLess(queued.index("!compactionAvailableLocked()"), queued.index("compactionSlot = CompactRequest"))
        self.assertNotIn("cancel", queued)
        self.assertIn("pendingCompact == null && cloudPressure == null", runner)
        self.assertIn("compactAtBoundary(cloudPressure = CloudPressure(input, threshold), boundaryRuntime = runtime)", runner)
        opened = runner.split("fun open(): ModelSession", 1)[1].split("val token =", 1)[0]
        self.assertIn("compactAtBoundary()", opened)

    def test_preparation_chunk_claim_checks_persistence_before_advancing_parent_revision(self):
        code = (APP / "context/SQLitePreparationRuntime.kt").read_text()
        claim = code.split("fun nextPort()", 1)[1].split("}) { supplied, usage", 1)[0]
        self.assertIn("check(db.insertOrThrow(CHUNKS", claim)
        self.assertIn('!= -1L) { "summary_preparation_chunk_admission_not_persisted" }', claim)
        self.assertLess(claim.index("check(db.insertOrThrow"), claim.index("update(db, row"))
        host = (APP / "ChatController.kt").read_text()
        self.assertIn("nextSummaryUsage =", host)

    def test_child_unknown_summary_is_durable_and_not_a_reported_zero(self):
        store = (APP / "model/usage/SQLiteChildUsageStore.kt").read_text()
        self.assertIn("checkpoint.context?.summaries.orEmpty()", store)
        self.assertIn('put("has_usage", if (record.snapshot == null) 0 else 1)', store)
        self.assertIn("record.snapshot?.let", store)
        self.assertIn("require(requestOwners.size == 1)", store)
        self.assertIn("if (missingSummary) missing++", store)
        self.assertIn("child_usage_admission_not_persisted", store)
        self.assertIn("child_usage_report_lost", store)

    def test_old_child_backups_preserve_reported_null_while_new_backups_keep_presence(self):
        codec = (APP / "backup/BackupChildTaskCodec.kt").read_text()
        self.assertIn('put("version", 7)', codec)
        self.assertIn('require(version in 1L..7L)', codec)
        self.assertIn('if (version < 7L) requestModelColumns.forEach', codec)
        self.assertIn('if (version < 5L) put("has_usage", 1)', codec)
        self.assertIn('val hasUsage = number(row, "has_usage")', codec)
        self.assertIn('WHERE u.has_usage=1', (APP / "storage/ConversationUsageStore.kt").read_text())

    def test_summary_projection_references_only_exact_same_message_tool_duplicates(self):
        code = (APP / "context/SummaryCheckpoint.kt").read_text()
        helper = code.split("private fun protocolEvidence", 1)[1].split("private fun projectedText", 1)[0]
        self.assertIn('item.opt("call_id") as? String ?: return item', helper)
        self.assertIn('message.blocks.withIndex()', helper)
        self.assertIn('block.invocation.id.value == callId', helper)
        self.assertIn('matches.singleOrNull() ?: return item', helper)
        self.assertIn('item.opt("name") == block.invocation.name', helper)
        self.assertIn('item.opt("arguments") == block.invocation.arguments', helper)
        self.assertIn('block.result != null && item.opt("output") == block.result', helper)
        self.assertIn('JSONObject().put("same_as_block", match.index)', helper)
        self.assertIn('.put("tool_call_id", callId).put("field", field)', helper)
        self.assertIn('project(protocolEvidence(m, raw))', code)
        self.assertIn('block.result?.let(::projectedText)', code)
        self.assertNotIn('substring', helper)
        self.assertNotIn('take(', helper)
        self.assertNotIn('remove(', helper)
        self.assertNotIn('historySegments', helper)
        summarizer = (APP / "context/ModelContextSummarizer.kt").read_text()
        self.assertIn('SummaryCheckpoint.validate(candidate)', summarizer)
        self.assertIn('SummaryCheckpoint.validate(request(candidate, repairTask, repairDeadline, worker))', summarizer)
        regressions = (ROOT / 'app/src/test/kotlin/app/daiyu/android/context/SummaryCheckpointTest.kt').read_text()
        self.assertIn('exactWireToolBodiesReferenceCompleteCanonicalEvidenceWithoutLosingMetadata', regressions)
        self.assertIn('wireEvidenceKeepsDifferentUnpairedOrAmbiguousBodiesInFull', regressions)

    def test_chunk_backup_and_main_child_context_wiring_are_retained(self):
        self.assertIn('read(db, "runtime_preparation_chunks"', (APP / "backup/BackupRuntimeUsageCodec.kt").read_text())
        child = (DOMAIN / "delegation/ToolEnabledChildRun.kt").read_text()
        self.assertIn("contextRuntime = contextRuntime", child)
        self.assertLess(child.index("store.started(record)"), child.index("childRunner.run"))
        ui = (APP / "ui/screens/chat/conversation/ChatMessageList.kt").read_text()
        self.assertIn("CompressionProgressNotice(activity", ui)
        self.assertIn("activity.id", ui)
        divider = (APP / "ui/screens/chat/conversation/ChatTimelineDivider.kt").read_text()
        self.assertIn("activity.agentLabel", divider)
        self.assertIn("model?.displayLabel", divider)

if __name__ == "__main__":
    unittest.main()
