"""Conversation deletion failures remain safely rejected and diagnostically distinguishable."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
APP = ROOT / "app/src/main/kotlin/app/daiyu/android"


class ConversationDeleteDiagnosticsContractTest(unittest.TestCase):
    def test_delete_admission_keeps_all_existing_busy_guards_and_records_which_gate_rejected(self):
        controller = (APP / "ChatController.kt").read_text()
        gate = controller.split("private fun generationDeletionBlockedReason(", 1)[1].split(
            "private fun recordConversationDelete(", 1)[0]
        for guard, reason in (
            ("owners.isEmpty()", "EMPTY_SELECTION"), ("closed", "CONTROLLER_CLOSED"),
            ("!ready", "NOT_READY"), ("recoveryFailed", "RECOVERY_FAILED"),
            ("dataBusy", "DATA_OPERATION"), ("preparing", "PREPARATION"),
            ("conversationConfigurations.occupied", "CONVERSATION_CONFIGURATION"),
            ("catalogDeletionReaders != 0", "CATALOG_READERS"), ("generationReaders != 0", "GENERATION_READERS"),
            ("generationEntry != null", "GENERATION_ENTRY"),
            ("guiEntry != null", "GUI_ENTRY"), ("pendingShizuku != null", "PENDING_SHIZUKU"),
            ("pendingPlatformAction != null", "PENDING_PLATFORM_ACTION"),
            ("unacceptedTools.isNotEmpty()", "UNACCEPTED_TOOLS"),
            ("mainRuns.values.any { !it.allowsParallelConversations }", "NON_PARALLEL_MAIN_RUN"),
            ("owners.any { conversationDeletionBlocked(ConversationId(it)) }", "SELECTED_OWNER_BUSY"),
            ("!idleAvailable() || drainingRuns.isNotEmpty()", "IDLE_UNAVAILABLE"), ("hasLiveChildTasks()", "LIVE_CHILD_TASKS"),
            ("managedTerminalJobs.isNotEmpty()", "MANAGED_TERMINAL_JOBS"),
        ):
            self.assertIn(f"{guard} -> DeleteBlock.{reason}", gate)
        self.assertIn("conversationDeleteBlocked(block, selected?.size ?: -1)", controller)
        self.assertIn("throw ConversationDeleteBlocked(block)", controller)
        self.assertIn("val allowsParallelConversations get() = parallelText || parallelToolRun", controller)
        self.assertIn("mainRuns.values.all { it.allowsParallelConversations }", controller)
        self.assertIn("conversationDeleteBlocked(deletionBlock, deletionOwners.size)", controller)
        self.assertIn("check(deletionBlock == null)", controller)
        self.assertIn("DELETE_WORKER_FAILED", controller)
        self.assertIn("DELETE_COMPLETED", controller)

    def test_retained_diagnostics_use_a_closed_blocker_code_and_no_conversation_identity(self):
        diagnostics = (APP / "diagnostics/RuntimeDiagnostics.kt").read_text()
        main = (APP / "MainActivity.kt").read_text()
        self.assertIn("CONVERSATION_DELETE", diagnostics)
        self.assertIn('"conversation-delete-failures.jsonl"', diagnostics)
        self.assertIn("Code.DELETE_OWNER_BUSY, Code.DELETE_GLOBAL_BUSY, Code.DELETE_WORKER_FAILED", diagnostics)
        for event in ("DELETE_REQUESTED", "DELETE_OWNER_BUSY"):
            self.assertIn(event, main)
        self.assertIn("size = owners.size.toLong()", main)
        self.assertIn('value.put("deletion_blocker", deletionBlock.name)', diagnostics)
        self.assertIn('fun conversationDeleteBlocked(block: ConversationDeleteBlock, selected: Int)', diagnostics)
        self.assertIn('guard(onDataBusy = {', main)
        self.assertIn('RuntimeDiagnostics.ConversationDeleteBlock.DATA_OPERATION', main)
        busy = main.split('step = UiOperationStep.GUARD_DATA_BUSY', 1)[1].split('step = UiOperationStep.GUARD_ACTION', 1)[0]
        for token in ('if (controller.dataBusy)', 'onDataBusy?.invoke()', 'controller.dataStatus', 'return'):
            self.assertIn(token, busy)
        self.assertNotIn('操作或保存失败', busy)
        self.assertIn('CONVERSATION_DELETE_TIMINGS', diagnostics)
        self.assertIn('正在删除会话，完成后可切换和发送', (APP / 'ChatController.kt').read_text())
        self.assertIn('drawer-data-progress', (APP / 'ui/components/ConversationSidePaneScaffold.kt').read_text())
        controller = (APP / 'ChatController.kt').read_text()
        self.assertIn('toastOnly = true, deletionOwners = selected', controller)
        self.assertIn('if (dataOperation?.toastOnly == true) null else dataStatus', controller)
        self.assertIn('backupStatus = controller.dataStatusForDisplay', main)
        self.assertIn('controller.dataBusy -> controller.dataStatusForDisplay', main)
        self.assertIn('Toast.makeText(this, controller.dataStatus ?:', busy)
        self.assertIn('controller.consumeDataNotice()?.let { toast(it) }', main)
        # The retained event API accepts only categorical codes and bounded aggregate counts.
        self.assertNotIn("conversation.id.value", main.split("Stage.CONVERSATION_DELETE", 1)[1].split("fun confirmDelete(", 1)[0])

    def test_atomic_delete_and_existing_owner_safety_are_unchanged(self):
        activity = (APP / "MainActivity.kt").read_text()
        database = (APP / "storage/ConversationDatabase.kt").read_text()
        self.assertIn("conversations.partition { controller.conversationDeletionBlocked(it.id) }", activity)
        self.assertIn("controller.database.deleteConversations(owners)", activity)
        batch = database.split("fun deleteConversations(", 1)[1].split("private fun deleteConversation(", 1)[0]
        self.assertIn("transaction { db ->", batch)
        self.assertIn("check(deleteConversation(db, id) == 1)", batch)
        self.assertIn("assertConversationDeleted(db, id)", batch)


if __name__ == "__main__":
    unittest.main()
