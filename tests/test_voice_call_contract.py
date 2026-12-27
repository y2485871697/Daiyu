"""Targeted wiring contracts; call state behavior is covered by JVM tests."""
from pathlib import Path
import unittest
ROOT = Path(__file__).resolve().parents[1]
SRC = ROOT / "app/src/main/kotlin/app/daiyu/android"
class VoiceCallContractTest(unittest.TestCase):
    def test_call_personal_segments_and_existing_diagnostics_are_wired_at_production_entry(self):
        main = (SRC / 'MainActivity.kt').read_text()
        host = (SRC / 'ActivityUniversalVoiceHost.kt').read_text()
        adapter = (SRC / 'voice/control/AndroidUniversalPlayback.kt').read_text()
        self.assertIn('diagnostics = controller.diagnostics,', main)
        self.assertIn('RemoteVoiceHostPlayer(app, scope, runtime, speech, diagnostics = diagnostics,', host)
        self.assertIn('internal const val UNIVERSAL_PERSONAL_SEGMENT_CODE_POINTS = 32', host)
        self.assertIn('segmentCodePoints = if (personal == null) 300 else UNIVERSAL_PERSONAL_SEGMENT_CODE_POINTS', host)
        self.assertIn('override val failureReason get() = personalPlaybackFailure(binding.personal)', host)
        self.assertIn('VoiceChain(gate, trackedOutput, segmentCodePoints)', adapter)
        self.assertIn('personal.consume(requestId, exactText, UNIVERSAL_PERSONAL_SEGMENT_AUDIO_MS)', host)
        self.assertIn('SPEECH_PERSONAL_AUTHORIZATION_DENIED', host)
        self.assertIn('override fun failed(reason: String) = events.failed(reason)', host)

    def test_call_inherits_strict_source_reasoning_and_cleans_only_temporary_preference(self):
        controller = (SRC / 'ChatController.kt').read_text()
        create = controller.split('internal fun createVoiceCall(', 1)[1].split('internal fun discardVoiceCall', 1)[0]
        self.assertIn('val inheritedReasoning = reasoningPreference.snapshot(source?.value)', create)
        self.assertLess(create.index('snapshot(source?.value)'), create.index('database.create('))
        self.assertIn('else reasoningPreference.set(temporary.id.value, defaultVoiceReasoning(temporary.id, binding))', create)
        self.assertIn('VoiceReasoningSource(database.modelBinding(source), inheritedReasoning)', create)
        self.assertNotIn('ReasoningEffort.OFF', create)
        discard = controller.split('internal fun discardVoiceCall(', 1)[1].split('internal fun sendText', 1)[0]
        self.assertLess(discard.index('reasoningPreference.forget(owner.value)'), discard.index('database.delete(owner)'))
        self.assertIn('abandoned.forEach { reasoningPreference.forget(it.value); database.delete(it) }', controller)
        self.assertIn('temporary.forEach { reasoningPreference.forget(it.value); database.delete(it) }', controller)

    def test_call_buttons_and_mini_tap_use_existing_touch_feedback_without_changing_drag(self):
        overlay = (ROOT / "app/src/main/kotlin/app/daiyu/android/ui/screens/chat/conversation/DoubaoCallOverlay.kt").read_text()
        self.assertIn("import app.daiyu.android.ui.haptics.clickable", overlay)
        self.assertIn("import app.daiyu.android.ui.haptics.hapticClick", overlay)
        self.assertNotIn("import androidx.compose.foundation.clickable", overlay)
        self.assertIn("rememberUpdatedState(hapticClick(enabled, onExpand))", overlay)
        self.assertIn("if (enabled) detectTapGestures { latestExpand() }", overlay)
        self.assertIn(".clickable(enabled = enabled, role = Role.Button, onClick = onClick)", overlay)
        self.assertIn("val interactive = !morphing", overlay)
        self.assertNotIn("android.os.Vibrator", overlay)

    def test_voice_uses_its_own_model_and_depth_and_both_calls_use_the_conversation_character_clock(self):
        controller = (SRC / 'ChatController.kt').read_text()
        self.assertIn('setVoice(expected.owner.value, expected.binding.providerSlotId', controller)
        self.assertIn('rememberedVoiceModel(binding.providerSlotId', controller)
        database = (SRC / 'storage/ConversationDatabase.kt').read_text()
        self.assertIn('if (temporaryVoice) ConversationModelSelections.write', database)
        self.assertIn('VoiceCallModelMemory.readOrInitialize(db)', database)
        self.assertIn('isTemporaryVoice(id.value)) VoiceCallModelMemory.write(db, replacement)', database)
        main = (SRC / 'MainActivity.kt').read_text()
        actions = main.split('private fun voiceCallActions()', 1)[1].split('private fun closeDoubaoCall(', 1)[0]
        self.assertIn('onModelLongPress = { if (current()) {\n'
                      '                returnToVoiceCall(key) { openVoiceThinking(key) }\n'
                      '            } },', actions)
        self.assertIn('controller.setVoiceCallReasoning(voice, effort)', main)
        self.assertIn('needsModelSelection = model == null', controller)
        self.assertIn('if (created.needsModelSelection)', main)
        self.assertIn('if (resumeReady) resume()', main)
        reveal = (SRC / 'ui/screens/chat/conversation/CallCaptionReveal.kt').read_text()
        self.assertIn('MarkdownTypingState(emptyList())', reveal)
        self.assertIn('live = true, paceTerminal = true', reveal)
        self.assertIn('withFrameNanos', reveal)
        self.assertNotIn('Text(text,', (SRC / 'ui/screens/chat/conversation/DoubaoCallOverlay.kt').read_text())

    def test_reasoning_rejection_is_a_closed_diagnostic_not_a_network_title_or_spoken_text(self):
        observer = (SRC / 'voice/control/AndroidUniversalOwnerObserver.kt').read_text()
        self.assertIn('RequestReasoningEffort.entries.firstOrNull { it.unsupportedMessage == message.error }', observer)
        self.assertIn('unsupportedReasoning = unsupportedReasoning', observer)
        controller = (SRC / 'voice/control/VoiceCallController.kt').read_text()
        self.assertIn('value.unsupportedReasoning.takeIf { value.status == VoiceBodyStatus.FAILED }', controller)
        owner = (SRC / 'VoiceCallPresentationOwner.kt').read_text()
        self.assertIn('errorTitle = "通话遇到问题"', owner)
        self.assertIn('value.unsupportedReasoning?.unsupportedMessage', owner)
        overlay = (SRC / 'ui/screens/chat/conversation/DoubaoCallOverlay.kt').read_text()
        self.assertIn('val errorTitle: String = "连接遇到问题"', overlay)
        self.assertIn('DoubaoCallVisualState.ERROR -> errorTitle', overlay)

    def test_start_publishes_active_identity_before_asynchronous_recognition(self):
        controller = (SRC / 'voice/control/VoiceCallController.kt').read_text()
        listening = controller.split('private fun listen(session: Call)', 1)[1].split('private fun recognized', 1)[0]
        self.assertLess(listening.index('session.input = input'), listening.index('publish(session,'))
        self.assertLess(listening.index('VoiceControlPhase.CONNECTING'), listening.index('ports.recognize('))
        self.assertIn('if (session.input !== input || !admitted(session)) return', listening)
        main = (SRC / 'MainActivity.kt').read_text()
        self.assertIn('permit != null && universalVoice.state.value.active', main)

    def test_call_content_is_owned_by_each_call_and_cleaned_at_stop(self):
        controller = (SRC / 'voice/control/VoiceCallController.kt').read_text()
        self.assertIn('transcript: String = session.transcript', controller)
        self.assertIn('session.transcript = transcript', controller)
        stop = controller.split('private fun end(session: Call,', 1)[1]
        self.assertIn('mutable.value = VoiceControlState(', stop)
        self.assertNotIn('state.value.copy(', stop)
        owner = (SRC / 'VoiceCallPresentationOwner.kt').read_text()
        self.assertIn('responseLabel = "助手"', owner)
        self.assertIn('val responseLabel: String = "豆包"', (SRC / 'ui/screens/chat/conversation/DoubaoCallOverlay.kt').read_text())

    def test_personal_call_freezes_reference_and_checks_a_shared_transport_budget(self):
        host = (SRC / 'ActivityUniversalVoiceHost.kt').read_text()
        self.assertNotIn('require(speech.reference == null && !speech.isPersonal)', host)
        self.assertIn('PersonalVoiceCallAuthorization(identity,', host)
        self.assertIn('internal const val UNIVERSAL_PERSONAL_SEGMENT_AUDIO_MS = 15_000L', host)
        self.assertIn('universalPersonalVoiceCascadeLimits(limits)', host)
        self.assertIn('maxSegments.toLong() * UNIVERSAL_PERSONAL_SEGMENT_AUDIO_MS, limits.durationMillis)', host)
        self.assertIn('}, UNIVERSAL_PERSONAL_SEGMENT_AUDIO_MS)', host)
        self.assertIn('personal?.reserve(turn)', host)
        self.assertIn('personal?.accepted(turn, PersonalVoiceCascadeOwner(', host)
        self.assertIn('binding.personal?.answer(turn,', host)
        self.assertIn('personal.consume(requestId, exactText, UNIVERSAL_PERSONAL_SEGMENT_AUDIO_MS)', host)
        self.assertIn('personal?.close(); playback.closeAndDrain()', host)
        self.assertIn('binding.personal?.revoke()', host)
        player = (SRC / 'RemoteVoiceHostPlayer.kt').read_text()
        self.assertIn('frozen.upload?.current() != false', player)
        self.assertGreaterEqual(player.count('speechCurrent()'), 6)
        main = (SRC / 'MainActivity.kt').read_text()
        self.assertIn('voiceRuntime.authorizeReference(prepared)', main)
        self.assertNotIn('if (mode == ChatMenuAction.VOICE_CHAT && offlineReady) return null', main)

    def test_voice_uses_temporary_owner_without_editor_mutation(self):
        main = (SRC / "MainActivity.kt").read_text()
        send = main.split("submit = { turn, text, result ->", 1)[1].split("observe =", 1)[0]
        self.assertIn("voiceCallConversation", send)
        self.assertIn("universalAdmissionSnapshot != VoiceAdmission.READY", send)
        self.assertIn("target?.id?.value != turn.permit.conversationId", send)
        self.assertIn("submitAdmittedVoiceTurn(target, turn, text, result)", send)
        admitted = main.split("private fun submitAdmittedVoiceTurn(", 1)[1].split("private fun migrateUniversalEditor(", 1)[0]
        self.assertEqual(admitted.count("controller.sendText("), 1)
        self.assertIn("controller.sendText(target, 0, turn.number.toLong(), text, ticket, voiceConversation = true)", admitted)
        self.assertNotIn("updateDraft(", send + admitted)
        self.assertNotIn("sendDraft(", send + admitted)
        self.assertIn('仅对话前可更改', main)
        self.assertIn('voiceCallModelName = ticket.record.id', main)
        self.assertIn('voiceCallPresentation.begin(voiceCallAnchor', main)
    def test_dedicated_call_does_not_use_the_selected_or_latest_run_as_its_runtime_owner(self):
        activity = (SRC / "MainActivity.kt").read_text()
        admission = activity.split("private fun refreshUniversalAdmission()", 1)[1].split("private fun voiceConfigurationToast", 1)[0]
        self.assertIn("val owner = voiceCallConversation?.id", admission)
        self.assertIn("owner?.let(controller::activeFor)", admission)
        self.assertNotIn("controller.active\n", admission)
        for other_editor_state in ("pendingTextSend", "imageHost", "videoSending", "browserApproval", "mcpApproval"):
            self.assertNotIn(other_editor_state, admission)
        self.assertIn("voiceCallConversation?.id?.let(controller::voiceCallSubmissionAvailable)", activity)
        send = activity.split("onSend = send@{", 1)[1].split("onCancelQueuedSupplement", 1)[0]
        self.assertIn("invalidateEditorVoice()", send)
        self.assertNotIn("invalidateConfiguredVoice()", send)
        observer = (SRC / "voice/control/AndroidUniversalOwnerObserver.kt").read_text()
        self.assertEqual(2, observer.count("matching(controller.activeFor(conversation))"))

    def test_temporary_storage_is_excluded_from_normal_history_and_backups(self):
        db = (SRC / 'storage/ConversationDatabase.kt').read_text()
        self.assertIn("id NOT GLOB 'voice-call-*'", db)
        self.assertIn("conversation_id NOT GLOB 'voice-call-*'", db)
        controller = (SRC / 'ChatController.kt').read_text()
        self.assertGreaterEqual(controller.count('VoiceCallTempFiles.recover(application.cacheDir)'), 2)
        self.assertIn('database.delete(owner)', controller)
        self.assertIn('blobs.forConversation', (SRC / 'context/ContextService.kt').read_text())
    def test_background_call_keeps_service_but_task_removal_hangs_up(self):
        main = (SRC / 'MainActivity.kt').read_text()
        for method, end in [('onPause()', 'override fun onStop'), ('onStop()', 'override fun onDestroy')]:
            body = main.split('override fun ' + method, 1)[1].split(end, 1)[0]
            self.assertIn('pauseNonCallVoice()', body)
            self.assertNotIn('invalidateConfiguredVoice()', body)
        service = (SRC / 'voice/control/VoiceCallService.kt').read_text()
        self.assertIn('onTaskRemoved(rootIntent: Intent?) { end()', service)
        self.assertIn('START_NOT_STICKY', service)
    def test_model_output_is_text_only_and_non_search_device_tools_are_not_exposed(self):
        controller = (SRC / 'ChatController.kt').read_text()
        self.assertIn('requestOptions.copy(voiceTextOnly = true)', controller)
        self.assertIn('allowedToolNames = if (voiceConversation) setOf(RunBrowserTools.READ_TOOL_NAME, RunBrowserTools.WRITE_TOOL_NAME) else null', controller)
        self.assertIn('listOfNotNull(ordinaryBrowserScope(realOwner, task))', controller)
        self.assertIn('val ordinaryRun = !voiceConversation', controller)
        self.assertIn('followChatModelWindow = voiceConversation', controller)
        self.assertIn('!voiceConversation && conversationChildrenEnabled', controller)
    def test_voice_browser_reuses_the_ordinary_leaf_before_any_device_preparation(self):
        controller = (SRC / 'ChatController.kt').read_text()
        voice = controller.split('ordinaryFactory = if (voiceConversation)', 1)[1].split('else if (!ordinaryRun)', 1)[0]
        self.assertIn('listOfNotNull(ordinaryBrowserScope(realOwner, task))', voice)
        for forbidden in ('RunScreenLocation', 'TerminalPtyLaunch', 'RunOrdinaryGuiTools', 'RunOrdinaryGenerationTools'):
            self.assertNotIn(forbidden, voice)
        self.assertEqual(1, controller.count('return RunOrdinaryBrowserTools(application, realOwner, task'))
        self.assertIn('if (ordinaryRun || voiceConversation) browserSettings.snapshot()', controller)
        self.assertIn('settings.access == app.daiyu.android.browser.session.BrowserAccess.DISABLED', controller)

    def test_failed_answer_is_turn_local_and_never_automatically_resubmitted(self):
        controller = (SRC / 'voice/control/VoiceCallController.kt').read_text()
        failure = controller.split('if (value.status in setOf(VoiceBodyStatus.FAILED, VoiceBodyStatus.CANCELLED)', 1)[1]
        failure = failure.split('if (value.status !in', 1)[0]
        self.assertIn('session.responseFailed = true', failure)
        self.assertIn('session.searching = false; session.searchCompletion = null', failure)
        self.assertIn('releaseAnswer(session, false)', failure)
        self.assertNotIn('ports.submit', failure)
        self.assertNotIn('end(session', failure)

    def test_search_is_native_model_policy_and_not_a_separate_local_tool(self):
        controller = (SRC / 'ChatController.kt').read_text()
        self.assertIn('frozen.requestOptions.copy(voiceTextOnly = true)', controller)
        self.assertNotIn('RunVoiceSearchTools', controller)
        self.assertIn('onNativeSearch = { event -> publishNativeSearch(assistant, event) }', controller)
        owner = (SRC / 'voice/control/AndroidUniversalOwnerObserver.kt').read_text()
        self.assertIn('controller.nativeSearchState(owner)', owner)
        indicator = (SRC / 'ui/screens/chat/conversation/VoiceCallCompressionIndicator.kt').read_text()
        self.assertIn('正在搜索', indicator)
        self.assertIn('LaunchedEffect(compressing, completion, searching, searchCompletion, resetKey, running, browsing)', indicator)
        self.assertIn('if (running && !busy && (compressed || searched))', indicator)
        self.assertIn('delay(2_000)', indicator)
    def test_call_picker_and_initial_model_are_scoped_to_actual_call_binding(self):
        main = (SRC / 'MainActivity.kt').read_text()
        self.assertIn('voiceCallModelName = checkNotNull(created).modelName', main)
        close = main.split('private fun closeVoiceCall(key: Long)', 1)[1].split('private fun voiceCallActions()', 1)[0]
        self.assertLess(close.index('universalVoice::stop'), close.index('dismissChatModels()'))
        self.assertIn('chatModelConversation = if (forVoiceCall) voiceCallConversation?.id else selected?.id', main)
    def test_compaction_success_only_after_durable_application(self):
        runtime = (SRC / 'context/ProductionRunContext.kt').read_text()
        candidate = runtime.split('override fun compactRequests', 1)[1]
        self.assertNotIn('succeeded = true', candidate)
        self.assertIn('override fun compactionApplied()', runtime)
        runner = (ROOT / 'core-domain/src/main/kotlin/app/daiyu/android/domain/ChatRunner.kt').read_text()
        self.assertIn('if (committed != expected) { persistenceFailure = failure; throw failure } '
                      'revision = expected.revision } reopenAfterCompaction = true applied = true '
                      'compactedSinceSuccess = true runtime?.compactionApplied()', ' '.join(runner.split()))
    def test_caption_and_completion_state_live_above_presentation_branch(self):
        overlay = (SRC / 'ui/screens/chat/conversation/DoubaoCallOverlay.kt').read_text()
        session = overlay.split('private fun DoubaoCallSession(', 1)[1].split('private fun callClock', 1)[0]
        self.assertIn('val captionScroll = rememberScrollState()', session)
        self.assertIn('val compressionState = rememberVoiceCallCompressionState', session)
        self.assertIn('captionScroll = captionScroll', session)


class FloatingVoiceCallContract(unittest.TestCase):
    def test_navigation_keeps_only_service_backed_calls_and_the_original_send_owner(self):
        activity = (ROOT / 'app/src/main/kotlin/app/daiyu/android/MainActivity.kt').read_text()
        self.assertIn('if (!continuingVoiceCall()) invalidateConfiguredVoice()', activity)
        self.assertIn('!exactActive || (!continuing && navigationExcluded)', activity)
        self.assertIn('target?.id?.value != turn.permit.conversationId', activity)
        self.assertIn('it.turn.permit.id == call.permitId && it.turn.permit.conversationId == active.conversationId.value', activity)
        sidebar = activity.split('private var sidebarVisible: Boolean', 1)[1].split('private class ContextManagementVisit', 1)[0]
        self.assertIn('pauseNonCallVoice(keepDictation = true)', sidebar)
        self.assertNotIn('invalidateConfiguredVoice()', sidebar)
        self.assertIn('foreground = activityUsable() && voiceForeground && retainedPage == "chat" && !sidebarVisible', activity)

    def test_call_has_one_global_surface_without_foreground_handoff(self):
        activity = (SRC / 'MainActivity.kt').read_text()
        floating = (SRC / 'VoiceCallFloatingWindow.kt').read_text()
        refresh = activity.split('private fun refreshFloatingCall() {', 1)[1].split('private fun returnToVoiceCall(', 1)[0]
        self.assertIn('floatingCall.update(shown, actions, floatingCallAnchor, floatingCallButtonMotion,', refresh)
        self.assertIn('inApp = voiceForeground', refresh)
        self.assertNotIn('if (voiceForeground)', refresh)
        self.assertNotIn('retainedPage', refresh)
        self.assertNotIn('floatingCallReturnKey', activity)
        self.assertNotIn('floatingCallHandoffEpoch', activity)
        self.assertNotIn('callUi = pageCallUi', activity)
        self.assertNotIn('initiallyVisible', floating)
        self.assertNotIn('fun present(', floating)
        self.assertIn('previous.detached', floating)
        self.assertIn('TYPE_APPLICATION_OVERLAY', floating)
        self.assertIn('onUnavailable()', floating)

    def test_global_window_keeps_in_app_genie_and_scopes_fade_to_external_close(self):
        floating = (SRC / 'VoiceCallFloatingWindow.kt').read_text()
        dismiss = floating.split('private fun dismiss(current: CallWindow)', 1)[1].split('private fun fade(', 1)[0]
        self.assertIn('if (current.inApp)', dismiss)
        self.assertIn('current.genieClosing = true', dismiss)
        self.assertIn('} else fade(current)', dismiss)
        self.assertIn('LaunchedEffect(inApp, genieClosing, motion.transforming)', floating)
        self.assertIn('FLAG_LAYOUT_IN_SCREEN', floating)
        self.assertIn('viewTreeObserver.addOnPreDrawListener(syncOrigin)', floating)
        self.assertIn('viewTreeObserver.removeOnPreDrawListener(syncOrigin)', floating)
        self.assertNotIn('composition.translationX =', floating)
        self.assertNotIn('composition.translationY =', floating)
        self.assertIn('getLocationInWindow(local)', floating)
        self.assertIn('private var originCommitted = false', floating)
        self.assertIn('val matches = x == params.x && y == params.y', floating)
        self.assertIn('if (matches) originCommitted = true', floating)
        self.assertIn('val strictPlacement = !originCommitted || genieClosing || inApp && entryGenie && motion.transforming', floating)
        self.assertIn('val placed = fading || !strictPlacement || matches', floating)
        self.assertIn('if (!placed) postInvalidateOnAnimation()', floating)
        self.assertIn('else panel.inflate(dp(28).toFloat())', floating)
        overlay = (SRC / 'ui/screens/chat/conversation/DoubaoCallOverlay.kt').read_text()
        self.assertIn('internal fun FloatingVoiceCallSurface(', overlay)
        self.assertIn('firstPresentation && animationAllowed && !state.skipEntryAnimation', overlay)

    def test_call_transition_consumes_touches_without_system_opacity_clamp(self):
        floating = (SRC / 'VoiceCallFloatingWindow.kt').read_text()
        self.assertNotIn('FLAG_NOT_TOUCHABLE', floating)
        self.assertIn('private val inputBlocked get() = departing || genieClosing || inApp && entryGenie && motion.transforming', floating)
        self.assertIn('inputBlocked || super.onInterceptTouchEvent(event)', floating)
        self.assertIn('inputBlocked || super.onTouchEvent(event)', floating)
        fixture = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/VoiceCallFloatingWindowTest.kt').read_text()
        self.assertIn('assertInputPolicy(params)', fixture)
        self.assertIn('listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_CANCEL)', fixture)
        self.assertIn('assertTouchDispatch(root, emptyList()) { motion.transforming = false }', fixture)
        self.assertIn('listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)', fixture)

    def test_external_fade_draw_observer_is_scoped_to_the_native_animation(self):
        fixture = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/VoiceCallFloatingWindowTest.kt').read_text()
        fade = fixture.split('private fun awaitNativeFade(', 1)[1].split('private fun assertTouchDispatch(', 1)[0]
        self.assertIn('await("complete visible baseline before external close") { drewBaseline }', fade)
        order = ('HardwareRendererCompat.isDrawingEnabled()',
                 'if (!drawing) androidx.test.platform.graphics.HardwareRendererCompat.setDrawingEnabled(true)',
                 'await("complete visible baseline before external close") { drewBaseline }',
                 'awaitCommittedDraw(root)',
                 'main { closing = true; root.postOnAnimation(redrawWhileClosing); close() }',
                 'await(message) { drewIntermediateFrame }',
                 'root.removeCallbacks(redrawWhileClosing); windows.onDraw = null',
                 'if (!drawing) androidx.test.platform.graphics.HardwareRendererCompat.setDrawingEnabled(false)')
        self.assertEqual([fade.index(token) for token in order],
                         sorted(fade.index(token) for token in order))
        committed = fixture.split('private fun awaitCommittedDraw(', 1)[1].split('private fun panel(', 1)[0]
        self.assertIn('registerFrameCommitCallback { frame.countDown() }', committed)
        self.assertIn('frame.await(2, java.util.concurrent.TimeUnit.SECONDS)', committed)
        for forbidden in ('setDuration(', 'setUpdateListener(', 'setDurationScale(', 'SystemClock.sleep('):
            self.assertNotIn(forbidden, fade)
        self.assertIn('root.postOnAnimation(redrawWhileClosing)', fade)
        self.assertIn('if (!closing || drewIntermediateFrame || !root.isAttachedToWindow) return', fade)
        self.assertIn('root.postOnAnimation(this)', fade)
        self.assertIn('root.removeCallbacks(redrawWhileClosing)', fade)
        self.assertIn('windows.onDraw = { view ->', fade)
        self.assertIn('root.alpha > 0f && root.alpha < 1f', fade)
        self.assertIn('root.scaleX < 1f && root.scaleY < 1f', fade)
        self.assertIn('await(message) { drewIntermediateFrame }', fade)
        self.assertEqual(2, fade.count('root.invalidate()'))

    def test_native_raster_capture_waits_for_each_backdrop_without_weakening_pixels(self):
        fixture = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/VoiceCallFloatingWindowTest.kt').read_text()
        raster = fixture.split('fun frozenSystemWindowPanelHasNoOpacityJumpWhenItBecomesLive()', 1)[1]
        capture = raster.split('fun capture(', 1)[1].split('        try {', 1)[0]
        self.assertIn('deadline: Long = SystemClock.uptimeMillis() + 2_000', capture)
        self.assertIn('root.setBackgroundColor(expectedBackground)', capture)
        self.assertNotIn('awaitCommittedDraw(root)', capture)
        self.assertIn('while (true)', capture)
        self.assertIn('takeScreenshot()', capture)
        self.assertIn('image.getPixel(controlX, controlY)', capture)
        self.assertIn('kotlin.math.abs(channel(control) - channel(expectedBackground)) < 8', capture)
        self.assertIn('val timely = SystemClock.uptimeMillis() <= deadline', capture)
        self.assertIn('composed || !timely', capture)
        self.assertIn('Integer.toHexString(control), composed && timely)', capture)
        self.assertIn('image.recycle()', capture)
        self.assertNotIn('motion.progress', capture)
        self.assertIn('capture(root, "live-dark", android.graphics.Color.BLACK, liveDeadline).recycle()', raster)
        self.assertIn('capture(root, "live-light", android.graphics.Color.WHITE, liveDeadline)', raster)
        for stage, background in (('frozen-dark', 'BLACK'), ('frozen-light', 'WHITE')):
            self.assertIn('capture(root, "' + stage + '", android.graphics.Color.' + background + ')', raster)
        for assertion in ('channel(control[0]) < 8', 'channel(control[1]) > 247',
                          'channel(control[2]) > 247', 'for (i in 1..9)',
                          'kotlin.math.abs(channel(colors[0]) - channel(colors[1])) <= 4',
                          'kotlin.math.abs(channel(colors[1]) - channel(colors[2])) <= 4'):
            self.assertIn(assertion, raster)

    def test_call_configuration_uses_overlay_dialog_without_replacing_the_call(self):
        activity = (SRC / 'MainActivity.kt').read_text()
        preview = (SRC / 'ui/components/PreviewDialog.kt').read_text()
        dialog = (SRC / 'ui/components/PreviewOverlayDialog.kt').read_text()
        self.assertIn('LocalPreviewOverlayWindow provides voiceCallModelPicker', activity)
        self.assertIn('LocalPreviewOverlayWindow provides true', activity)
        self.assertIn('PreviewWindowDialog(onDismissRequest', preview)
        self.assertIn(') : ComponentDialog(context)', dialog)
        self.assertIn('setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)', dialog)
        self.assertIn('setParentCompositionContext(parent)', dialog)
        self.assertIn('DialogWindowProvider', dialog)

    def test_call_model_picker_uses_one_admission_for_global_window_return(self):
        activity = (SRC / 'MainActivity.kt').read_text()
        actions = activity.split('private fun voiceCallActions(', 1)[1].split('private fun openVoiceCallModelPicker(', 1)[0]
        self.assertIn('returnToVoiceCall(key) { openVoiceCallModelPicker(key) }', actions)
        self.assertNotIn('external:', actions)
        self.assertNotIn('voiceCallActions().onSelectModel()', actions)
        admission = activity.split('private fun openVoiceCallModelPicker(key: Long) {', 1)[1].split('private fun closeDoubaoCall(', 1)[0]
        for guard in ('!activityUsable()', '!voiceForeground', 'retainedPage != "chat"',
                      'sidebarVisible', 'voiceCallHasDialogue', 'it.sessionKey == key',
                      'DoubaoCallPresentation.CLOSING', '!universalVoice.state.value.active',
                      'VoiceControlPhase.SUBMITTING', 'isMainContextCompressing'):
            self.assertIn(guard, admission)
        self.assertLess(admission.index('return'), admission.index('universalVoice.setModelPicker(true)'))
        self.assertIn('openChatModels(forVoiceCall = true)', admission)

    def test_call_anchor_samples_live_coordinates_in_the_drawn_frame(self):
        screen = (SRC / 'ui/screens/chat/conversation/ChatScreen.kt').read_text()
        composer = (SRC / 'ui/screens/chat/conversation/ChatComposer.kt').read_text()
        self.assertIn('private class ChatCallAnchorCoordinates', screen)
        self.assertIn('coordinates.positionOnScreen()', screen)
        self.assertIn('composer.positionOnScreen().y', screen)
        pre_draw = screen.split('OnPreDrawListener {', 1)[1].split('observer.addOnPreDrawListener', 1)[0]
        draw = screen.split('.windowInsetsPadding(conversationInsets)', 1)[1].split('}, messages', 1)[0]
        self.assertNotIn('latestCallAnchorChanged(anchor)', pre_draw)
        self.assertIn('.drawWithContent {', draw)
        self.assertIn('callCoordinates.read()?.copy(imeInsets = latestCallIme())', draw)
        self.assertIn('latestCallAnchorChanged(anchor)', draw)
        self.assertNotIn('LaunchedEffect(presentationActive, voiceAnchor', screen)
        self.assertIn('onVoiceAnchorCoordinates(it)', composer)
        floating = (SRC / 'VoiceCallFloatingWindow.kt').read_text()
        configuration = floating.split('override fun onConfigurationChanged(', 1)[1].split('override fun onLayout(', 1)[0]
        self.assertNotIn('placeInitial(', configuration)

    def test_call_drag_releases_only_fitted_height_without_changing_motion_recipes(self):
        floating = (SRC / 'VoiceCallFloatingWindow.kt').read_text()
        placement = floating.split('private fun placeInitial(', 1)[1].split('private fun fullHeight(', 1)[0]
        self.assertIn('current.expandedHeight = fullHeight(current)', placement)
        self.assertIn('val fittedHeight = bottom?.let', placement)
        move = floating.split('private fun move(', 1)[1].split('private fun applyMove(', 1)[0]
        self.assertLess(move.index('if (delta == Offset.Zero) return'), move.index('current.manuallyDragged = true'))
        self.assertIn('restoreFullHeight(current)', move)
        self.assertNotIn('resize(current)', move)
        self.assertIn('current.postOnAnimation(current.moveFrame)', move)
        restore = floating.split('private fun restoreFullHeight(', 1)[1].split('private fun move(', 1)[0]
        self.assertIn('ValueAnimator.ofFloat(current.panelBounds.height, current.expandedHeight)', restore)
        self.assertIn('current.pendingHeight = it.animatedValue as Float', restore)
        self.assertIn('scheduleMove(current)', restore)
        self.assertIn('current.heightRestore !== it', restore)
        self.assertIn('!ValueAnimator.areAnimatorsEnabled()', restore)
        self.assertIn('internal const val RESTORE_MILLIS = 220L', floating)
        resize = floating.split('private fun resize(', 1)[1].split('private data class ImePlacement', 1)[0]
        self.assertIn('if (current.heightRestore != null)', resize)
        apply_move = floating.split('private fun applyMove(', 1)[1].split('private fun clamp(', 1)[0]
        self.assertIn('current.pendingHeight ?: current.panelBounds.height', apply_move)
        self.assertIn('bounds.top + height).translate(delta)', apply_move)
        cancel = floating.split('private fun cancelHeightRestore(', 1)[1].split('private fun restoreFullHeight(', 1)[0]
        self.assertLess(cancel.index('current.heightRestore = null'), cancel.index('animator?.cancel()'))
        for start, end in (('private fun dismiss(current:', 'private fun fade('),
                           ('private fun remove(', 'override fun close('),
                           ('fun release()', 'override fun onDetachedFromWindow()')):
            self.assertIn('cancelHeightRestore(', floating.split(start, 1)[1].split(end, 1)[0])
        self.assertIn('internal const val CLOSE_MILLIS = 180L', floating)
        fixture = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/VoiceCallFloatingWindowTest.kt').read_text()
        self.assertIn('valid drag immediately starts, rather than jumps through, IME release', fixture)
        self.assertIn('drag release must draw a genuinely intermediate height', fixture)
        self.assertIn('IME updates and unchanged configuration cannot finish the drag animation', fixture)
        self.assertIn('height restoration must already have intermediate displacement', fixture)
        self.assertIn('height restoration must not finish before displacement', fixture)
        self.assertIn('IME reversal starts from the displayed bounds', fixture)
        self.assertIn('resetTailMetadata = true', fixture)
        self.assertIn('light touch must retain composer following', fixture)
        self.assertIn('IME retract preserves manual full-height placement', fixture)
        ime = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ChatComposerImeActivityTest.kt').read_text()
        self.assertIn('dismissal anchor must not jump ahead or lag behind the composer', ime)
        self.assertIn('Actual intermediate dismissal motion missing', ime)
        self.assertIn('dismissal forwards intermediate IME occlusion', ime)
        screen = (SRC / 'ui/screens/chat/conversation/ChatScreen.kt').read_text()
        self.assertIn('WindowInsets.imeAnimationSource', screen)
        self.assertIn('WindowInsets.imeAnimationTarget', screen)
        self.assertIn('insets.getBottom(density) - navigationBars.getBottom(density)', screen)
        self.assertIn('copy(imeInsets = latestCallIme())', screen)
        self.assertIn('if (drawerSearchOwnsIme) 0', screen)
        self.assertIn('previousAnchor.composerTop', placement)
        self.assertIn('current.imeComposerBaseline ?: (start + (previousAnchor.imeInsets?.bottom ?: ime.source))', placement)
        self.assertIn('val end = baseline - ime.target', placement)
        self.assertIn('transition.endComposerTop - transition.startComposerTop', placement)
        self.assertIn('if (progress >= 1f)', placement)
        self.assertIn('current.imeComposerBaseline = null', placement)
        self.assertNotIn('ValueAnimator', placement)

    def test_manual_and_untouched_ime_share_one_compact_panel_without_automatic_mini(self):
        floating = (SRC / 'VoiceCallFloatingWindow.kt').read_text()
        manual = floating.split('private fun placeManualIme(', 1)[1].split('private fun imeVisible(', 1)[0]
        placement = floating.split('private fun placeInitial(', 1)[1].split('private fun imeHeight(', 1)[0]
        self.assertIn('compactHeight(current)', manual)
        self.assertIn('compactHeight(current)', placement)
        self.assertNotIn('onMinimize()', manual)
        self.assertNotIn('overlaps(', manual)
        self.assertNotIn('manualImeSuppressed', floating)
        self.assertIn('saved.bounds.bottom + anchor.composerTop - saved.composerTop', manual)
        self.assertIn('Rect(saved.bounds.left, bottom - height, saved.bounds.right, bottom)', manual)
        self.assertIn('current.panelBounds = saved.bounds', manual)
        self.assertNotIn('ValueAnimator', manual)
        height = floating.split('private fun compactHeight(', 1)[1].split('private fun fullHeight(', 1)[0]
        self.assertIn('CallImeCompactLayout.HEIGHT_DP', height)
        self.assertNotIn('panelBounds', height)
        overlay = (SRC / 'ui/screens/chat/conversation/DoubaoCallOverlay.kt').read_text()
        self.assertIn('const val HEIGHT_DP = 238', overlay)
        self.assertIn('if (compression < 1f)', overlay)
        self.assertIn('imeCompactProgress = if (closing) lastLiveCompression else imeCompactProgress', overlay)
        self.assertIn('imeCompact = if (closing) lastLiveCompact else imeCompact', overlay)
        self.assertIn('onClick = actions.onMinimize', overlay)
        fixture = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/VoiceCallFloatingWindowTest.kt').read_text()
        for assertion in ('keyboard dismissal restores the complete saved manual rect',
                          'manual height shares the existing IME animation progress',
                          'manual horizontal placement is never re-centered',
                          'ordinary call updates cannot resize an IME-adjusted window',
                          'IME never invokes the user MINI action',
                          'compact status lines are removed, not clipped',
                          'expand with IME open returns to the same compact panel'):
            self.assertIn(assertion, fixture)

    def test_native_drag_keeps_local_content_and_wave_reads_clock_only_during_draw(self):
        floating = (SRC / 'VoiceCallFloatingWindow.kt').read_text()
        composition = floating.split('setContent {', 1)[1].split('private var touchPosition', 1)[0]
        self.assertIn('completion, Rect(Offset.Zero, panelSize)', composition)
        self.assertIn('panelPosition = { panelOffset }', composition)
        self.assertNotIn('panelBounds.topLeft', composition)
        self.assertIn('LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)', composition)
        self.assertNotIn('LayoutParams(metrics.widthPixels, metrics.heightPixels)', floating)
        self.assertIn('current.renderAnchor = anchor.translate(', floating)
        self.assertIn('current.postOnAnimation(current.moveFrame)', floating)
        self.assertIn('Size(panel.width.roundToInt().toFloat(), panel.height.roundToInt().toFloat())', floating)
        dispatch = floating.split('override fun dispatchTouchEvent(', 1)[1].split('private val inputBlocked', 1)[0]
        self.assertIn('Offset(event.rawX, event.rawY)', dispatch)
        self.assertIn('event.pointerCount == 1 && !inputBlocked', dispatch)
        self.assertIn('position - dragPosition', dispatch)
        self.assertIn('super.dispatchTouchEvent(cancel)', dispatch)
        for start, end in (('private fun dismiss(current:', 'private fun fade('),
                           ('private fun remove(', 'override fun close('),
                           ('fun release()', 'override fun onDetachedFromWindow()')):
            self.assertIn('cancelNativeDrag(', floating.split(start, 1)[1].split(end, 1)[0])
        overlay = (SRC / 'ui/screens/chat/conversation/DoubaoCallOverlay.kt').read_text()
        wave = overlay.split('internal fun CallWave(', 1)[1].split('private fun CallGlyph(', 1)[0]
        self.assertNotIn('phaseMillis ?: elapsed', wave.split('Canvas(Modifier.matchParentSize())', 1)[0])
        self.assertIn('phaseMillis ?: elapsed', wave.split('Canvas(Modifier.matchParentSize())', 1)[1])

    def test_external_close_is_visual_only_and_detaches_after_its_own_animation(self):
        floating = (ROOT / 'app/src/main/kotlin/app/daiyu/android/VoiceCallFloatingWindow.kt').read_text()
        self.assertIn('TYPE_APPLICATION_OVERLAY', floating)
        self.assertIn('FLAG_NOT_FOCUSABLE', floating)
        self.assertIn('FLAG_NOT_TOUCH_MODAL', floating)
        self.assertNotIn('FLAG_NOT_TOUCHABLE', floating)
        self.assertIn('inputBlocked || super.onInterceptTouchEvent(event)', floating)
        self.assertIn('inputBlocked || super.onTouchEvent(event)', floating)
        self.assertIn('alpha(0f).scaleX(.88f).scaleY(.88f)', floating)
        self.assertIn('window === current', floating)
        self.assertIn('withEndAction', floating)
        self.assertNotIn('startUniversalVoice', floating)
        self.assertNotIn('startDuplex', floating)
        self.assertNotIn('RECORD_AUDIO', floating)
        self.assertIn('VoiceCallFloatingWindowTest', (ROOT / '.github/workflows/doubao-call-motion-checks.yml').read_text())

    def test_ime_content_uses_displayed_geometry_and_drag_keeps_the_complete_shadow_viewport(self):
        floating = (SRC / 'VoiceCallFloatingWindow.kt').read_text()
        overlay = (SRC / 'ui/screens/chat/conversation/DoubaoCallOverlay.kt').read_text()
        frame = floating.split('private fun syncFrame(', 1)[1].split('private fun remove(', 1)[0]
        self.assertIn('(current.expandedContentHeight - panel.height) / contentTravel', frame)
        self.assertIn('current.imePlacement != null || current.heightRestore != null && current.imeCompact', frame)
        self.assertIn('dragDuringSettledImeTailKeepsContentProgressUntilHeightRestoreCompletes', (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/VoiceCallFloatingWindowTest.kt').read_text())
        self.assertIn('val left = frame.left.roundToInt()', frame)
        self.assertIn('val top = frame.top.roundToInt()', frame)
        self.assertNotIn('roundToInt().coerceAtLeast(0)', frame)
        self.assertIn('val expandedHeight = if (imeCompact || compression > 0f) imeExpandedHeight else maxHeight', overlay)
        self.assertIn('space(expandedControls, CallImeCompactLayout.controls)', overlay)
        self.assertIn('graphicsLayer { alpha = statusOpacity }', overlay)
        self.assertNotIn('if (!imeCompact)', overlay)
        fixture = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/VoiceCallFloatingWindowTest.kt').read_text()
        self.assertIn('imeContentFadesAndMovesWithDisplayedPanelHeightThroughReversal', fixture)
        self.assertIn('genuinely partially transparent pixels', fixture)
        self.assertIn('ordinary height restore is not IME compact', fixture)
        self.assertIn('continuousDiagonalDragKeepsFullShadowViewportAndLocalContentFixed', fixture)
        self.assertIn('diagonal edge dragging never resizes the native surface', fixture)
        continuous = fixture.split('fun continuousDiagonalDragKeepsFullShadowViewportAndLocalContentFixed()', 1)[1].split('@Test fun ', 1)[0]
        for token in ('time >= last', 'if (time == last)', 'assertEquals(72, inputFrames.size)',
                      'inputFrames.zipWithNext().all { (a, b) -> b > a }', 'windows.updatesPerFrame.values.all { it == 1 }'):
            self.assertIn(token, continuous)


if __name__ == '__main__':
    unittest.main()
