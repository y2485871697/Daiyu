"""Real ASR hypotheses render inside the composer without bypassing final/owner fences."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
SRC = ROOT / 'app/src/main/kotlin/app/daiyu/android'


class DictationLiveComposerContractTest(unittest.TestCase):
    def test_preview_projection_is_pure_and_keeps_the_original_final_chain(self):
        main = (SRC / 'MainActivity.kt').read_text()
        projection = main.split('private fun currentDictationProjection(', 1)[1].split('private fun applyRecognizedPartial(', 1)[0]
        for text in ('voiceEditorCurrent(target)', 'inlineMessageEditor != null', 'captured.second.preview(',
                     'original.edit(preview.text)', 'ComposerReferences(next).toSource(preview.cursor)'):
            self.assertIn(text, projection)
        for text in ('updateDraft(', '.accept(', 'publishChat(', 'database.'):
            self.assertNotIn(text, projection)
        self.assertIn('captured.accept(projection.text, recognized)', main)
        self.assertIn('captureDictationDraft(target)\n        offlineHost.start(target,', main)

    def test_all_real_partial_sources_feed_the_actual_composer(self):
        main = (SRC / 'MainActivity.kt').read_text()
        render = main.split('@Composable private fun projectedVoiceComposer()', 1)[1].split('private fun composerListening(', 1)[0]
        for text in ('remoteVoice.preview.collectAsStateWithLifecycle()',
                     'currentDictationProjection(offline, system, remotePreview)', 'text = projection?.text',
                     'selectionStart = projection?.cursor', 'dictationPreview = projection != null'):
            self.assertIn(text, render)
        remote = (SRC / 'ActivityRemoteVoiceHost.kt').read_text()
        self.assertIn('if (!result.final && result.text.isNotBlank())', remote)
        self.assertIn('applyPartialDraft(target, result.text)', remote)
        self.assertGreaterEqual(remote.count('mutablePreview.value = null'), 2)

    def test_idle_voice_projection_keeps_the_current_slot_but_not_stale_preview_or_listening(self):
        main = (SRC / 'MainActivity.kt').read_text()
        render = main.split('@Composable private fun projectedVoiceComposer()', 1)[1].split('private fun composerListening(', 1)[0]
        reuse = render.index('if (projection == null && !base.dictationPreview && base.listening == listening) base')
        self.assertLess(render.index('val base = chatState.composer'), reuse)
        self.assertLess(render.index('val listening = composerListening(system, offline, remote, universal)'), reuse)
        self.assertLess(reuse, render.index('else base.copy('))
        for field in ('text = projection?.text ?: base.text', 'selectionStart = projection?.cursor ?: base.selectionStart',
                      'selectionEnd = projection?.cursor ?: base.selectionEnd', 'listening = listening'):
            self.assertIn(field, render)
        self.assertLess(render.index('ReplayFrameProbe.finishSample('), render.index('return projected'))
        self.assertNotIn('remember(', render)

    def test_real_edits_and_stale_preview_callbacks_are_fenced(self):
        main = (SRC / 'MainActivity.kt').read_text()
        self.assertIn('currentDictationProjection() != dictationProjection', main)
        self.assertIn('(dictationProjection?.text ?: editor?.text ?: draft) != expected', main)
        self.assertIn('selectionStart = start.coerceIn(0, draft.length)', main)
        self.assertIn('selectionEnd = end.coerceIn(0, draft.length)', main)
        self.assertIn('invalidateEditorVoice(); dictationHost.invalidate(); offlineHost.invalidate()\n                    updateDraft(next)', main)
        composer = (SRC / 'ui/screens/chat/conversation/ChatComposer.kt').read_text()
        value_change = composer.split('onValueChange = { value ->', 1)[1].split('enabled = state.enabled,', 1)[0]
        self.assertIn('val accepted = editReferenceDraft(next,', value_change)
        self.assertNotIn('actions.onTextChange(', value_change)
        self.assertNotIn('actions.onSelectionChange(', value_change)
        self.assertIn('if (accepted) {', value_change)
        self.assertIn('return edit(references.source, next, start, end)', composer)
        models = (SRC / 'ui/screens/chat/conversation/ChatScreenModels.kt').read_text()
        self.assertIn('!dictationPreview && when {', models)
        self.assertIn('if (currentDictationProjection() != null) return@send', main)
        self.assertIn('if (currentDictationProjection() != null) return@supplement', main)

    def test_plain_input_uses_acknowledged_edits_and_rejects_the_pre_final_native_callback(self):
        main = (SRC / 'MainActivity.kt').read_text()
        editing = main.split('onProjectedDraftEdit = { expected, next, start, end ->', 1)[1].split('onSelectionChange =', 1)[0]
        for fragment in ('renderedDraftRevision != draftRevision',
                         '(dictationProjection?.text ?: editor?.text ?: draft) != expected',
                         'if (selectionStart != start || selectionEnd != end)',
                         'offlineHost.invalidate()', 'if (dictationDraft != null)'):
            self.assertIn(fragment, editing)
        device = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/DictationActivityTest.kt').read_text()
        method = device.split('fun testRemoteCallbacksKeepTheirCapturedDraftWhileSidebarStaysOpen()', 1)[1].split('fun testGlobalCall', 1)[0]
        for fragment in ('val staleEditor = retainedControls(activity)', 'val staleInput =',
                         'SemanticsActions.SetText].action', 'apply(target, "c")',
                         'assertFalse(checkNotNull(staleEditor.onProjectedDraftEdit).invoke("a", "a", 1, 1))',
                         'staleInput(androidx.compose.ui.text.AnnotatedString("a"))',
                         'assertDraft("ac"); assertSelection(2, 2)', 'activity = recreateActivity(activity)',
                         'assertEquals("ac", fixture.database.draft())', 'assertEquals(0, platform.creates)',
                         'assertEquals(0, fixture.opens.get())'):
            self.assertIn(fragment, method)
        self.assertLess(method.index('val staleInput ='), method.index('apply(target, "c")'))
        self.assertLess(method.index('apply(target, "c")'), method.index('staleInput(androidx'))
        plain = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ChatComposerReferencesActivityTest.kt').read_text()
        for fragment in ('fun testPlainBodyAndSelectionUseTheSameAcknowledgedEditPathAsReferences()',
                         'onTextChange = { error(', 'onSelectionChange = { _, _ -> error(',
                         'if (reject || state.value.text != expected) false',
                         'it(AnnotatedString("stale"))', 'assertDraft("ab"); assertSelection(1, 1)',
                         '"ac" to "acd"'):
            self.assertIn(fragment, plain)

    def test_normal_dictation_has_no_bottom_diagnostic_rows(self):
        main = (SRC / 'MainActivity.kt').read_text()
        entry = main.split('@Composable private fun DictationComposerEntry()', 1)[1].split('\n    }', 1)[0]
        for text in ('if (engineeringUi && pack.enabled)', 'if (engineeringUi && offline.preview.isNotEmpty())',
                     'if (engineeringUi && state.preview.isNotEmpty())', 'if (engineeringUi && state.listening)'):
            self.assertIn(text, entry)
        self.assertIn('engineeringUi, tag = "offline-speech-status"', entry)
        self.assertNotIn('basic.Text(text = offline.status', entry)
        notice = (SRC / 'ui/components/DictationStatusNotice.kt').read_text()
        self.assertIn('if (engineeringUi && state.status.isNotEmpty())', notice)
        self.assertIn('Toast.LENGTH_SHORT', notice)


    def test_device_regressions_persist_owned_partials_and_reject_stale_writes(self):
        offline = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/DictationActivityTest.kt').read_text()
        for fragment in ('testLivePartialsPersistWithoutAppendingAndFinalCorrectsTheCapturedRegion',
                         'testEditingPartialBackToOriginalStillRetiresRecognition',
                         'testStalePartialEditAndSendCallbacksCannotActOnTheNextHypothesis',
                         'assertEquals("before $partial after", fixture.database.draft())'):
            self.assertIn(fragment, offline)
        callback = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/MainVoiceProductionCallbackTest.kt').read_text()
        self.assertIn('testRemotePartialsPersistAndFinalPreservesReferencesWithoutNetworking', callback)
        self.assertIn('testSystemPartialPersistsAndSurvivesEditorDisposalWithoutSending', callback)


if __name__ == '__main__':
    unittest.main()
