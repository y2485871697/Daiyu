"""Guard attachment revision boundaries; real SQLite/model regressions live on Android."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
SRC = ROOT / 'app/src/main/kotlin/app/daiyu/android'
ANDROID = ROOT / 'app/src/androidTest/kotlin/app/daiyu/android'


class AttachmentRevisionContract(unittest.TestCase):
    def test_route_inventory_is_projected_but_acceptance_checks_full_original(self):
        source = (SRC / 'ChatController.kt').read_text()
        send = source.split('private fun sendPrepared(', 1)[1].split('internal fun messageAction(', 1)[0]
        self.assertLess(send.index('val preparedContext = try'), send.index('val videoInventory ='))
        self.assertIn('physicalVideoHistory.retaining(retainedVideoModelRows(preparedContext.messages))', send)
        self.assertIn('physicalVideoHistory.retaining(actionRevision.prefix)', send)
        self.assertIn('val modelVideoInputs = modelVideoHistory.inputs + revisionVideos', send)
        self.assertIn('val videoInventory = modelVideoInputs.flatMap', send)
        self.assertIn('ControllerVideoHistory(database).assertCurrent(db, physicalVideoHistory)', send)
        self.assertLess(send.index('messageActionStore.commitRevision(db, actionRevision)'),
                        send.index('preserveDraft = actionRevision != null'))
        self.assertIn('videoInputs = revisionVideos', send)
        self.assertIn('videoInputs = videoPlan?.inputs ?: modelVideoInputs', send)
        self.assertNotIn('check(videoPlan == null)', send)
        self.assertEqual(2, send.count('messageVideoFiles.preflightRevision(modelVideoHistory'))
        self.assertIn('messageVideos.preflightRevision(modelVideoHistory', send)

    def test_original_sidecars_survive_identity_change_without_reusing_upload_permission(self):
        store = (SRC / 'storage/MessageActionStore.kt').read_text()
        self.assertNotIn('重新提交原视频需要新的上传批准', store)
        self.assertIn('val videoInputs = history.flatMap { SQLiteMessageVideoStore.readVerified(db, it) }', store)
        self.assertIn('it.owner.messageId == selected.id.value', store)
        self.assertIn('assets.restore(owner, rebound, contents)', store)
        self.assertIn('MessageRevision(target, history, prefix, user, retainedVideos)', store)
        self.assertNotIn('OpenRouterVideoCapability.grant', store)
        context = (SRC / 'context/ContextService.kt').read_text()
        action = context.split('internal fun prepareActionSend(', 1)[1].split('internal fun validateActionArchives', 1)[0]
        self.assertIn('SQLiteMessageVideoStore.readVerified', action)
        self.assertIn('effective(db, id, retained, suppliedVideos = inputs)', action)
        self.assertIn('it.videoTokens + DaiyuCompaction.videoTokens(pendingVideos)', action)

    def test_resubmission_requires_fresh_explicit_decision_and_binds_real_editor(self):
        session = (SRC / 'ControllerVideoSession.kt').read_text()
        self.assertIn('fun showResubmission(prompt: VideoApprovalGate.Prompt, text: String, decision: (Boolean) -> Unit) = decision(false)', session)
        self.assertIn('if (resubmission) ui.showResubmission(prompt, request.text, decide)', session)
        self.assertIn('acceptedHistory = retainedSnapshot.appended(user, assistant, inputs)', session)
        self.assertIn('snapshot.same(ControllerVideoHistory(database).capture(snapshot.conversation))', session)
        main = (SRC / 'MainActivity.kt').read_text()
        ui = main.split('private val videoUi = object', 1)[1].split('private var toolLocationDialog', 1)[0]
        for token in ('inlineMessageEditor?.text ?: draft', 'inlineMessageEditor?.target',
                      '.setMessage(prompt.disclosure)', '.setHapticPositiveButton("允许本次上传")',
                      'answer(false)', 'dialog.setOnDismissListener'):
            self.assertIn(token, ui)
        for name in ('testRegenerationBeforeAttachmentTailDoesNotReadOrResendRemovedAssets',
                     'testRegenerationAndEditOfOriginalVideoKeepFileReferencesAndDraftWithoutOldReplies',
                     'testImageAdditionRebindsVideoAndFailedAcceptanceKeepsOriginalSidecarsAndDraft',
                     'testRegenerationWithArchivedVideoUsesSummaryWithoutReopeningOriginal'):
            self.assertIn('fun ' + name, (ANDROID / 'ControllerMessageActionsTest.kt').read_text())
        self.assertIn('testResubmissionRequiresFreshDecisionAndRejectsCancelAndStaleApproval',
                      (ANDROID / 'ControllerVideoSessionTest.kt').read_text())
