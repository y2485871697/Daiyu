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
        self.assertIn('physicalVideoHistory.retaining(retainedVideoModelRows(preparedContext.messages.filterNot {', send)
        self.assertIn('it.conversationId == user.conversationId && it.id == user.id', send)
        self.assertIn('physicalVideoHistory.retaining(actionRevision.prefix)', send)
        self.assertIn('val modelVideoInputs = modelVideoHistory.inputs + if (reuseStoredUser) emptyList() else revisionVideos', send)
        self.assertIn('val videoInventory = modelVideoInputs.flatMap', send)
        self.assertIn('ControllerVideoHistory(database).assertCurrent(db, physicalVideoHistory, strictBlocks = true)', send)
        self.assertLess(send.index('messageActionStore.commitRevision(db, actionRevision)'),
                        send.index('preserveDraft = actionRevision != null'))
        self.assertIn('videoInputs = revisionVideos', send)
        self.assertIn('videoInputs = videoPlan?.inputs ?: modelVideoInputs', send)
        self.assertNotIn('check(videoPlan == null)', send)
        self.assertEqual(2, send.count('messageVideoFiles.preflightRevision(modelVideoHistory, requestProvider, user,'))
        self.assertEqual(2, send.count('messageVideoFiles.preflightRevision(modelVideoHistory, requestProvider, null,'))
        self.assertIn('messageVideos.preflightRevision(modelVideoHistory', send)

    def test_send_and_edit_reuse_prepared_rows_without_dropping_sql_receipts(self):
        store = (SRC / 'storage/MessageActionStore.kt').read_text()
        commit = store.split('fun commitRegenerationCut', 1)[1].split('fun rejectRetry', 1)[0]
        self.assertNotIn('ContextService.read(', commit)
        self.assertIn('matchesStoredHistory(db, target.conversationId, original, strictBlocks = true)', commit)
        self.assertIn('matchesStoredHistory(db, id, retained, strictBlocks = true)', commit)
        database = (SRC / 'storage/ConversationDatabase.kt').read_text()
        proof = database.split('fun matchesStoredHistory', 1)[1].split('fun videoInputs', 1)[0]
        self.assertIn('ORDER BY seq', proof)
        self.assertIn('storedMessage(db, id, row.id.value, decodeReuse, strictBlocks, compactRead = true) != row', proof)
        self.assertIn('!cursor.moveToNext()', proof)
        self.assertIn('verifiedHistory == null || writableDatabase.inTransaction()', database)
        self.assertIn('assertAppended(db, videoHistory,', database)

    def test_original_video_blocks_survive_identity_change_without_reusing_upload_permission(self):
        store = (SRC / 'storage/MessageActionStore.kt').read_text()
        self.assertNotIn('重新提交原视频需要新的上传批准', store)
        self.assertIn('val originalVideos = selected.blocks.videoAssets()', store)
        self.assertIn('MessageVideoBlockCodec.toAsset(block) in retainedVideos', store)
        self.assertIn('assets.restore(newOwner, refs, input.references.map { assets.read(input.owner, it) })', store)
        self.assertIn('regenerationRetained = if (replacementText == null) MessageHistoryCut.prefix(history, index) else null', store)
        self.assertNotIn('OpenRouterVideoCapability.grant', store)
        context = (SRC / 'context/ContextService.kt').read_text()
        action = context.split('internal fun prepareActionSend(', 1)[1].split('internal fun validateActionArchives', 1)[0]
        self.assertIn('validateActionArchives(db, id, retained)', action)
        self.assertIn('effective(db, id, retained, keepUser = keepUser)', action)
        video = (SRC / 'ControllerVideoHistory.kt').read_text()
        self.assertIn('MessageHistory.expand(this.rows).flatMap { it.inlineVideoInputs() }', video)
        controller = (SRC / 'ChatController.kt').read_text()
        for step in ('regenerationCut ?: actionRevision.original', 'physicalVideoHistory.retaining(actionRevision.prefix)',
                     'physicalVideoHistory.retaining(retainedVideoModelRows(preparedContext.messages',
                     'val revisionVideos = actionRevision?.videos.orEmpty()',
                     'modelVideoHistory.inputs + if (reuseStoredUser) emptyList() else revisionVideos',
                     'FrozenVideoApprovalRequest.forText(conversationId.value,',
                     'retainedSnapshot = retainedVideoHistory, resubmission = actionRevision != null'):
            self.assertIn(step, controller)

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

    def test_revision_assertions_compare_durable_identity_and_video_values(self):
        source = (ANDROID / 'ControllerMessageActionsTest.kt').read_text()
        tail = source.split('fun testRegenerationBeforeAttachmentTailDoesNotReadOrResendRemovedAssets()', 1)[1].split('fun testRegenerationAndEditOfOriginalVideo', 1)[0]
        for token in ('assertFalse(after.rows.last().runId == acceptedUser.runId)',
                      'assertEquals(first.first(), acceptedUser)',
                      'assertEquals(listOf(acceptedUser), seen.get())',
                      'assertTrue(after.inputs.isEmpty())'):
            self.assertIn(token, tail)
        branch = source.split('fun testRealVideoBranchRestoresIndependentOriginalWithoutSending()', 1)[1]
        for token in ('assertEquals(1, editRevision.videos.size)',
                      'assertEquals(reference.owner, editRevision.videos.single().owner)',
                      'assertEquals(listOf(reference), editRevision.videos.single().references)'):
            self.assertIn(token, branch)
        self.assertNotIn('assertEquals(listOf(MessageVideoInput(reference.owner', branch)

    def test_revision_failure_diagnostics_are_bounded_without_payloads_or_retries(self):
        source = (SRC / 'ChatController.kt').read_text()
        revision = source.split('private fun logRevisionPreparationFailure(', 1)[1].split('internal data class RegenerationPreview', 1)[0]
        send = source.split('private fun logSendModelPreparationFailure(', 1)[1].split('private fun logRevisionPreparationFailure(', 1)[0]
        for diagnostic in (revision, send):
            for token in ('failure.javaClass.name', 'failure.stackTrace.take(12)',
                          'it.className', 'it.methodName', 'it.lineNumber'):
                self.assertIn(token, diagnostic)
            for token in ('failure.message', 'failure.toString()', 'printStackTrace', 'Thread.sleep', 'sendPrepared('):
                self.assertNotIn(token, diagnostic)
        for stage in ('native_video', 'video_original', 'video_files', 'acceptance', 'send'):
            self.assertIn('logRevisionPreparationFailure("' + stage + '", failure)', source)
        for stage in ('context', 'image_route'):
            self.assertIn('logSendModelPreparationFailure("' + stage + '", failure)', source)
        self.assertIn('logSendModelPreparationFailure(modelPreparationStage, failure)', source)
        for stage in ('image_authorization', 'image_preflight', 'model_factory'):
            self.assertIn('modelPreparationStage = "' + stage + '"', source)
        self.assertIn('edit=$edit problem=${f.controller.problem} opens=${f.opens.get()}',
                      (ANDROID / 'ControllerMessageActionsTest.kt').read_text())
