"""Conversation deletion failures remain safely rejected and diagnostically distinguishable."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
APP = ROOT / "app/src/main/kotlin/app/daiyu/android"


class ConversationDeleteDiagnosticsContractTest(unittest.TestCase):
    def test_delete_admission_keeps_all_existing_busy_guards_and_records_which_gate_rejected(self):
        controller = (APP / "ChatController.kt").read_text()
        gate = controller.split("private fun generationDeletionBlockedReason(", 1)[1].split(
            "private fun generationDeletionAvailable(", 1)[0]
        for guard in (
            "closed", "!ready", "recoveryFailed", "dataBusy", "preparing",
            "conversationConfigurations.occupied", "catalogDeletionReaders != 0", "generationReaders != 0",
            "generationEntry != null", "virtualDisplayEntry != null", "guiEntry != null",
            "pendingShizuku != null", "pendingPlatformAction != null", "unacceptedTools.isNotEmpty()",
            "mainRuns.values.any { !it.parallelText }", "conversationDeletionBlocked",
        ):
            self.assertIn(guard, gate)
        self.assertIn("check(generationDeletionAvailable(selected)) { \"请等待后台子任务实际结束\" }", controller)
        self.assertIn("DELETE_WORKER_FAILED", controller)
        self.assertIn("DELETE_COMPLETED", controller)

    def test_retained_diagnostics_contain_only_stage_code_and_counts(self):
        diagnostics = (APP / "diagnostics/RuntimeDiagnostics.kt").read_text()
        main = (APP / "MainActivity.kt").read_text()
        self.assertIn("CONVERSATION_DELETE", diagnostics)
        self.assertIn('"conversation-delete-failures.jsonl"', diagnostics)
        self.assertIn("Code.DELETE_OWNER_BUSY, Code.DELETE_GLOBAL_BUSY, Code.DELETE_WORKER_FAILED", diagnostics)
        for event in ("DELETE_REQUESTED", "DELETE_OWNER_BUSY"):
            self.assertIn(event, main)
        self.assertIn("size = owners.size.toLong()", main)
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
