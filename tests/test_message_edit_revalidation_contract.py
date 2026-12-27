"""Keep settled-message editing wired to fresh authoritative snapshots and unchanged commit CAS."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
SRC = ROOT / 'app/src/main/kotlin/app/daiyu/android'

class MessageEditRevalidationContract(unittest.TestCase):
    def test_snapshot_acceptance_rebinds_only_a_checked_edit_and_revokes_its_old_visit(self):
        source = (SRC / 'MainActivity.kt').read_text()
        accepted = source.split('messageActionSnapshot = candidate; messageActionKey = key', 1)[1].split('publishChat()', 1)[0]
        self.assertIn('candidate.refreshedEditTarget(editor.key, editor.target, editor.baseline)', accepted)
        self.assertIn('target = target, baseline = candidate, visit = Any()', accepted)
        self.assertNotIn('onSaveEdit', accepted)
        self.assertNotIn('onSend(', accepted)

    def test_initial_editor_captures_the_snapshot_that_authorized_its_source(self):
        source = (SRC / 'MainActivity.kt').read_text()
        self.assertIn('val baseline: app.daiyu.android.storage.MessageActionSnapshot', source)
        self.assertIn('InlineMessageEditor(key, outcome.text, target, checkNotNull(actionSnapshot),',
                      ' '.join(source.split()))
        self.assertIn('messageActionSnapshot == null -> "暂时无法核对消息；未保存编辑已保留"', source)

    def test_revalidation_keeps_owner_binding_and_history_structure_checks(self):
        source = (SRC / 'storage/MessageActionStore.kt').read_text()
        method = source.split('fun refreshedEditTarget(', 1)[1].split('fun matchesRendered', 1)[0]
        self.assertIn('original != (previous.renderedTargets[key] ?: previous.targets[key])', method)
        self.assertIn('current != original.copy(revision = revision)', method)
        self.assertIn('previous.editBaseline?.canRefresh(editBaseline, original) == true', method)
        baseline = (SRC / 'storage/MessageEditBaseline.kt').read_text()
        for required in ('rows.size != next.rows.size', 'index > source', 'before.run == target.runId',
                         'before.tailRevision == after.tailRevision', 'history.none { it.status == RunStatus.RUNNING }',
                         'segment.role != Message.ASSISTANT_ROLE'):
            self.assertIn(required, baseline)

    def test_admitted_receipt_keeps_owner_fences_without_requiring_the_pre_save_data_revision(self):
        source = (SRC / 'MainActivity.kt').read_text()
        owner = source.split('fun mountedEditorMatches() =', 1)[1].split('fun editorMatches()', 1)[0]
        for required in ('activityUsable()', 'voiceForeground', 'messageActionVisit === renderedActionVisit',
                         'selectionReady', 'selected?.id?.value == renderedConversation',
                         'editorGeneration == renderedEditorGeneration', 'inlineMessageEditor?.visit === renderedInlineVisit'):
            self.assertIn(required, owner)
        self.assertNotIn('dataRevision', owner)
        self.assertIn('fun editorMatches() = editorOwnerMatches() && dataRevision == controller.dataRevision', source)
        self.assertIn('isCurrent = { messageActionOwnerCurrent() && dataRevision == controller.dataRevision }', source)
        self.assertIn('isResultCurrent = ::messageActionOwnerCurrent', source)
        receipt_owner = source.split('fun messageActionOwnerCurrent() =', 1)[1].split('val messageCallbacks', 1)[0]
        for required in ('displayWindow == null', 'editorOwnerMatches()', 'draftRevision == renderedDraftRevision',
                         'retainedPage == "chat"', '!sidebarVisible', 'terminalEditor == null',
                         '!videoSending', '!imageHost.sending', '!shizukuWritesBlocked'):
            self.assertIn(required, receipt_owner)
        host = (SRC / 'ControllerMessageActions.kt').read_text()
        self.assertIn('if ((binding !== token && !sameConfirmation) || !isCurrent()) {', host)
        self.assertIn('confirmedRegeneration && regeneration && ownerEpoch === admittedOwner', host)
        self.assertIn('binding.snapshot === snapshot && binding.owner == owner', host)
        self.assertEqual(1, host.count('confirmedRegeneration = true'))
        self.assertIn('val current = ownerEpoch === admittedOwner && isResultCurrent()', host)
        tests = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ControllerMessageActionsTest.kt').read_text()
        self.assertIn('testAcceptedSaveReceiptSurvivesItsOwnRevisionButOldGestureCannotSendAgain', tests)
        self.assertIn('testChangedResultOwnerSuppressesAcceptedSaveReceiptWithoutReplaying', tests)

    def test_final_storage_compare_and_swap_is_not_relaxed(self):
        source = (SRC / 'storage/MessageActionStore.kt').read_text()
        commit = source.split('fun commitRevision(', 1)[1].split('private fun authorizeRevision', 1)[0]
        self.assertLess(commit.index('check(db.inTransaction()'), commit.index('authorizeRevision(db, revision)'))
        self.assertLess(commit.index('authorizeRevision(db, revision)'), commit.index('commitPrefix(db,'))
        authorize = source.split('private fun authorizeRevision(', 1)[1].split('private fun commitPrefix', 1)[0]
        self.assertIn('validateTargetBinding(db, target)', authorize)
        self.assertIn('validateTarget(target, original)', authorize)
        self.assertIn('require(database.matchesStoredHistory(db, target.conversationId, original, strictBlocks = true))', authorize)
        self.assertNotIn('ContextService.read(', authorize)
        validate = source.split('private fun validateTarget(', 1)[1].split('private fun displayed', 1)[0]
        self.assertIn('ContextRevision.digest(history) == target.revision', validate)
        self.assertIn('history.none { it.status == RunStatus.RUNNING }', validate)
        cut = source.split('private fun commitPrefix(', 1)[1].split('private fun authorizeBranch', 1)[0]
        self.assertIn('check(database.matchesStoredHistory(db, id, retained, strictBlocks = true))', cut)
        database = (SRC / 'storage/ConversationDatabase.kt').read_text()
        compare = database.split('fun matchesStoredHistory(', 1)[1].split('internal fun videoInputs', 1)[0]
        for guard in ('check(db.inTransaction())', 'WHERE conversation_id=? ORDER BY seq', 'for (row in expected)',
                      '!cursor.moveToNext() || cursor.getString(0) != row.id.value',
                      'storedMessage(db, id, row.id.value, decodeReuse, strictBlocks, compactRead = true) != row',
                      '!cursor.moveToNext()\n'):
            self.assertIn(guard, compare)
        tests = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ControllerMessageActionsTest.kt').read_text()
        self.assertIn('testEditWithLargeSegmentedHistoryChecksExactRowsAndRollsBackMutatingCut', tests)

    def test_cloud_unit_filter_and_activity_regression_are_wired(self):
        workflow = (ROOT / '.github/workflows/media-inline-checks.yml').read_text()
        self.assertIn("--tests '*MessageEditBaselineTest'", workflow)
        self.assertIn("'MessageEditBaselineTest'", workflow)
        self.assertIn('test_message_edit_revalidation_contract.py', workflow)
        activity = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/MessageActionsActivityTest.kt').read_text()
        self.assertIn('testStoppedAssistantSettlingRevalidatesTheUnchangedUserWithoutLosingItsEdit', activity)
        self.assertIn('testSameConversationRevisionChangeKeepsUnsavedTextAndBlocksOldTarget', activity)

if __name__ == '__main__':
    unittest.main()
