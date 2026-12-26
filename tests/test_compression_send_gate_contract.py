"""Source wiring checks; Android interaction assertions run in the instrumented batch."""
from pathlib import Path
import unittest
ROOT = Path(__file__).resolve().parents[1]
APP = ROOT / "app/src/main/kotlin/app/daiyu/android"
UI = APP / "ui/screens/chat/conversation"
class CompressionSendGateContractTest(unittest.TestCase):
    def test_only_current_main_actual_compression_blocks(self):
        source = (APP / "ChatController.kt").read_text()
        gate = source.split("internal fun isMainContextCompressing(", 1)[1].split("private val contextManagementExecutor", 1)[0]
        self.assertIn("if (conversationId == null) return false", gate)
        self.assertIn("it.running && !it.waiting && it.taskId == null && it.conversationId == conversationId.value", gate)
        self.assertIn("it.initial.conversationId == conversationId && it.runner.isCompacting()", gate)
        submit = source.split("private fun submitContextCompression(", 1)[1].split("internal fun invalidateContextManagement", 1)[0]
        self.assertLess(submit.index("canAcceptCompactionRequest()"), submit.index("postCompressionActivity(waiting)"))
        self.assertEqual(2, submit.count("override val compressionActivityId = submitted.id"))
        worker = (APP / "context/ContextManagementWorker.kt").read_text()
        self.assertIn("activityState = CompressionActivityState(lease.compressionActivityId?.let", worker)
    def test_only_direct_sends_are_fenced_during_compression(self):
        models = (UI / "ChatScreenModels.kt").read_text()
        self.assertIn("ComposerUi.sendsDirectly: Boolean get() = phase == ComposerPhase.IDLE || presentationOnly", models)
        self.assertIn("sendsDirectly -> !mainContextCompressing &&", models)
        activity = (APP / "MainActivity.kt").read_text()
        self.assertIn("mainContextCompressing = controller.isMainContextCompressing(selected?.id)", activity)
        self.assertNotIn("enabled = allowed && !controller.isMainContextCompressing", activity)
    def test_blocked_click_precedes_input_dismiss_and_has_neutral_visual(self):
        composer = (UI / "ChatComposer.kt").read_text()
        click = composer.split("ChatIconButton(primaryIcon, primaryLabel, {", 1)[1].split("iconSize = if", 1)[0]
        self.assertLess(click.index("if (compressionBlocked) actions.onCompressionSendBlocked()"), click.index("hideChatInputIme("))
        self.assertIn("val primaryClickable = pageActive && (primaryEnabled || compressionBlocked)", composer)
        self.assertIn("enabled = primaryClickable", click)
        self.assertIn("containerColor = if (needsParameters || compressionBlocked) MiuixTheme.colorScheme.onSurface", click)
        self.assertIn("tint = if (needsParameters || compressionBlocked) MiuixTheme.colorScheme.onSurface", click)
        self.assertIn(".controlGesture(actions, pageActive && primaryEnabled,", click)
        self.assertIn("state.mainContextCompressing && textAction && state.sendsDirectly", composer)
    def test_host_notices_and_guards_before_mutating_draft_or_voice(self):
        activity = (APP / "MainActivity.kt").read_text()
        self.assertIn('onCompressionSendBlocked = { toast("正在压缩上下文") }', activity)
        self.assertIn("onSend = send@{ text ->\n            if (!currentChat()) return@send\n            if (compressionSendBlocked()) return@send", activity)
        append = activity.split("onSupplement = supplement@", 1)[1].split("onCancelSend =", 1)[0]
        self.assertNotIn("compressionSendBlocked", append)
        self.assertIn("gestureOwner()?.let", append)
        self.assertIn("appendTo == null && compressionSendBlocked()", activity)
        draft = activity.split("private fun sendDraft(", 1)[1].split("private fun cancelPendingTextSend", 1)[0]
        self.assertLess(draft.index("compressionSendBlocked()"), draft.index("controller.sendText("))
        self.assertNotIn("controller.database.draft(", draft)
        supplement = activity.split("private fun submitSupplement(", 1)[1].split("private fun ", 1)[0]
        self.assertNotIn("compressionSendBlocked", supplement)
        self.assertLess(supplement.index("controller.canSupplement(owner)"), supplement.index("supplementDraft.begin("))
    def test_runner_final_admission_is_atomic_and_never_cancels_on_rejection(self):
        source = (ROOT / "core-domain/src/main/kotlin/app/daiyu/android/domain/ChatRunner.kt").read_text()
        admission = source.split("fun admitSupplement(", 1)[1].split("private fun completeAdmission", 1)[0]
        self.assertNotIn("compacting ||", admission)
        self.assertLess(admission.index("owner == null || terminal || terminalReserved || stopped.get()"), admission.index("pendingSupplements.addLast(pending)"))
        self.assertNotIn("compactingRuntime?.cancel()", admission)
        legacy = source.split("fun supplement(", 1)[1].split("fun admitSupplement(", 1)[0]
        self.assertIn("if (compacting || terminal", legacy)
        compact = source.split("fun compactAtBoundary(", 1)[1].split("fun contextSize(", 1)[0]
        self.assertLess(compact.index("compacting = true"), compact.index("manual?.create?.invoke"))
        self.assertLess(compact.index("compacting = false"), compact.index("finishedCompaction()"))
        self.assertNotIn("finishAutomaticWaiting()\n                selectedRuntime.beginCompaction", compact)
if __name__ == "__main__": unittest.main()
