"""检查通话浮层的源码连接。"""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
SRC = ROOT / 'app/src/main/kotlin/app/daiyu/android'
CHAT = SRC / 'ui/screens/chat/conversation'

class DoubaoCallSheetContractTest(unittest.TestCase):
    def test_production_uses_one_global_window_not_a_chat_composer_sibling(self):
        screen = (CHAT / 'ChatScreen.kt').read_text()
        self.assertIn('DoubaoCallOverlay(callUi, callActions', screen)
        self.assertIn('voiceAnchor.translate(-overlayOrigin)', screen)
        self.assertIn('composerTop = composerBounds', screen)
        main = (SRC / 'MainActivity.kt').read_text()
        self.assertNotIn('val pageCallUi = shownVoiceCall()', main)
        self.assertNotIn('callUi = pageCallUi,', main)
        self.assertIn('floatingCall.update(shown, actions, floatingCallAnchor, floatingCallButtonMotion,', main)
        self.assertIn('else doubaoCallActions()', main)
        self.assertNotIn('engineeringUi || remoteVoice.duplexActive', main)

    def test_actual_entry_bounds_and_original_indicator_are_retained(self):
        composer = (CHAT / 'ChatComposer.kt').read_text()
        self.assertIn('onVoiceAnchorBounds(it.boundsInRoot())', composer)
        self.assertIn('listening = !callEntryOnly && state.listening', composer)
        button = (CHAT / 'SpeechMorphButton.kt').read_text()
        self.assertIn('indicatorSize = 20.dp', button)
        self.assertIn('description ?: if (listening)', button)

    def test_call_mode_selection_does_not_hide_task_loading_without_a_call(self):
        composer = (CHAT / 'ChatComposer.kt').read_text()
        entry = composer.split('val callOwnsIndicator =', 1)[1].split('callMotion =', 1)[0]
        call_ownership, voice_entry = entry.split('val callEntryOnly =', 1)
        self.assertEqual('callUi != null || callEntryMotion != null', call_ownership.strip())
        entry_policy, button = voice_entry.split('SpeechMorphButton(', 1)
        self.assertIn('state.voiceMode == ChatMenuAction.VOICE_CHAT', entry_policy)
        self.assertIn('state.voiceMode == ChatMenuAction.VOICE_DOUBAO', entry_policy)
        self.assertIn('generating = !callOwnsIndicator && state.showGenerationLoading(),', button)
        self.assertIn('listening = !callEntryOnly && state.listening,', button)
        self.assertIn('pressAnimationEnabled = !callEntryOnly,', button)

    def test_live_global_call_drives_voice_button_independently_of_generation(self):
        main = (SRC / 'MainActivity.kt').read_text()
        screen = (CHAT / 'ChatScreen.kt').read_text()
        composer = (CHAT / 'ChatComposer.kt').read_text()
        button = (CHAT / 'SpeechMorphButton.kt').read_text()
        self.assertIn('shownVoiceCall(): DoubaoCallUi? = voiceCallPresentation.state ?: doubaoCallPresentation.state', main)
        self.assertIn('callInProgress = shownVoiceCall().isLiveForVoiceButton(),', main)
        self.assertIn('callInProgress = callInProgress,', screen)
        self.assertIn('callInProgress = pageActive && (callInProgress || callUi.isLiveForVoiceButton()),', composer)
        self.assertIn('else if (callInProgress) stateDescription = "通话中"', button)
        self.assertIn('|| callInProgress || callMotion?.transforming == true', button)

    def test_hangup_freezes_before_immediate_backend_stop_and_completion_only_unmounts(self):
        main = (SRC / 'MainActivity.kt').read_text()
        actions = main.split('private fun doubaoCallActions()', 1)[1].split('@Composable private fun projectedVoiceComposer()', 1)[0]
        close = main.split('private fun closeDoubaoCall(key: Long)', 1)[1].split('private fun doubaoCallActions()', 1)[0]
        self.assertLess(close.index('beginClose(key, SystemClock.elapsedRealtime())'), close.index('remoteVoice.stopDuplex(key)'))
        self.assertIn('onHangUp = { if (current()) closeDoubaoCall(key) }', actions)
        completion = actions.split('onCloseAnimationFinished =', 1)[1]
        self.assertIn('finishClose(completedKey)', completion)
        self.assertNotIn('stopDuplex', completion)
        self.assertIn('remoteVoice.setDuplexMuted(key,', actions)
        self.assertIn('remoteVoice.setDuplexSpeaker(key,', actions)

    def test_minimize_is_presentation_only_and_typing_does_not_hangup(self):
        main = (SRC / 'MainActivity.kt').read_text()
        self.assertIn('onMinimize = { if (current()) doubaoCallPresentation.minimize(key) }', main)
        self.assertIn('!applyingDictationDraft && !doubaoCallPresentation.onDraftChanged(selected?.id?.value, remoteVoice.duplexActive)', main)
        owner = (SRC / 'DoubaoCallPresentationOwner.kt').read_text()
        self.assertNotIn('remoteVoice', owner)
        self.assertIn('fun finishClose(key: Long)', owner)
        self.assertIn('state?.sessionKey == key', owner)

    def test_session_snapshot_not_debug_text_drives_the_picture(self):
        main = (SRC / 'MainActivity.kt').read_text()
        self.assertIn('host.duplexSnapshot.collect', main)
        owner = (SRC / 'DoubaoCallPresentationOwner.kt').read_text()
        self.assertIn('snapshot.state.transcript', owner)
        self.assertIn('snapshot.state.reply', owner)
        self.assertNotIn('split(', owner)
        self.assertIn('snapshot.sessionKey == previous.sessionKey', owner)

    def test_long_captions_wrap_and_scroll_without_redesigning_the_panel(self):
        overlay = (CHAT / 'DoubaoCallOverlay.kt').read_text()
        caption = overlay.split('private fun CaptionLine(', 1)[1].split('@Composable', 1)[0]
        self.assertIn('heightIn(min = 20.dp)', caption)
        self.assertIn('softWrap = true', caption)
        self.assertNotIn('maxLines = 1', caption)
        self.assertIn('Modifier.height(captionHeight)', overlay)
        self.assertIn('(expandedBody - expandedControls - 142.dp).coerceIn(36.dp, 80.dp)', overlay)
        self.assertIn('space(expandedCaptions, CallImeCompactLayout.captions)', overlay)
        self.assertIn('if (expandedBody < 250.dp) 72.dp else 78.dp', overlay)
        self.assertIn('space(expandedControls, CallImeCompactLayout.controls)', overlay)
        self.assertIn('padding(top = space(if (shortFocus) 0.dp else 8.dp, 0.dp)', overlay)
        self.assertIn('bottom = space(if (shortFocus) 0.dp else 6.dp, 0.dp)', overlay)
        self.assertIn('Spacer(Modifier.height(space(if (shortFocus) 0.dp else 13.dp, 0.dp)))', overlay)
        body = overlay.split('testTag("doubao-call-body")', 1)[1].split('private class CallCaptionFollow', 1)[0]
        self.assertNotIn('verticalScroll', body)
        self.assertNotIn('scrollable(', body)
        self.assertEqual(1, overlay.count('.verticalScroll('))
        self.assertNotIn('Spacer(Modifier.height(19.dp))', overlay)
        self.assertIn('padding(top = 7.dp, bottom = 5.dp).nestedScroll(containment).verticalScroll(', overlay)
        self.assertIn('val iconColor = Color(style.icon)', overlay)
        self.assertIn('CallGlyph(CallControl.MIC, iconColor', overlay)
        self.assertIn('CallGlyph(CallControl.HANG_UP, iconColor', overlay)

    def test_telephone_text_and_real_activity_edges_are_wired_before_presentation(self):
        control = (SRC / 'voice/control/VoiceCallController.kt').read_text()
        self.assertIn('val spokenText = app.daiyu.android.voice.VoiceCallOutput.text(', control)
        self.assertIn('session.reply = spokenText', control)
        self.assertIn('answer.playback?.body(spokenText, answer.final)', control)
        assistant = (SRC / 'assistants/AssistantRunContext.kt').read_text()
        runtime = (SRC / 'ControllerVoiceRuntime.kt').read_text()
        self.assertIn('VoiceCallOutput.INSTRUCTIONS', assistant)
        self.assertIn('VoiceCallOutput.INSTRUCTIONS', runtime)
        observer = (SRC / 'voice/control/AndroidUniversalOwnerObserver.kt').read_text()
        self.assertIn('controller.observeNativeSearch(owner)', observer)
        self.assertIn('searchObservation.close()', observer)
        self.assertIn('controller.observeMainCompression', (SRC / 'MainActivity.kt').read_text())
        controller = (SRC / 'ChatController.kt').read_text()
        self.assertIn('activity.copy(succeeded = false, failure = null)', controller)
        ordinary = (SRC / 'model/ResponsesSearchProtocol.kt').read_text()
        self.assertIn('fun displayText(', ordinary)
        self.assertIn('来源：', ordinary)

    def test_preview_orb_model_and_svg_paths_are_consumed_by_native_renderer(self):
        geometry = (CHAT / 'DoubaoGenieGeometry.kt').read_text()
        overlay = (CHAT / 'DoubaoCallOverlay.kt').read_text()
        for value in ('DURATION_MILLIS = 420', 'ORB_DIAMETER = 66f', 'HALO_INSET = 7f',
                      'MINI_DIAMETER = 37f', 'MINI_WAVE_SCALE = .65f',
                      'floatArrayOf(12f, 21f, 29f, 20f, 11f)',
                      'floatArrayOf(0f, 500f, 900f, 300f, 700f)',
                      '0xFFEEE6FB', '0xFFA18AC7', '0xFFF6F2FC',
                      '0xFFE9DDF9', '0xFF9471BD', '0xFFEEE5F9', '0xFFA58CC5', '0xFF9F87BA',
                      'm7 10 5 5 5-5M7 5h10', 'M14 4h6v6m-6 0 6-6M10 20H4v-6m0 6 6-6'):
            self.assertIn(value, geometry)
        for value in ('DoubaoGenieGeometry.orbStyle(', 'DoubaoGenieGeometry.orbFrame(',
                      'Color(style.background)', 'Color(style.bars)', 'Color(style.halo)',
                      'Color(style.icon)', 'withInfiniteAnimationFrameNanos', 'Brush.radialGradient(',
                      'PathParser().parsePathString(svg).toPath()',
                      'DoubaoGenieGeometry.COLLAPSE_PATH', 'DoubaoGenieGeometry.EXPAND_PATH'):
            self.assertIn(value, overlay)
        self.assertIn('if (compact && connecting) 2300f else if (responding) 750f else 1450f', geometry)
        self.assertIn('pulse(elapsedMillis, 3000f)', geometry)
        self.assertIn('val width = 3f * barScale * unit', overlay)
        self.assertIn('(index - 2) * 6f * barScale * unit', overlay)

    def test_connecting_visual_is_removed_while_backend_connection_admission_remains(self):
        overlay = (CHAT / 'DoubaoCallOverlay.kt').read_text()
        owner = (SRC / 'DoubaoCallPresentationOwner.kt').read_text()
        session = (SRC / 'voice/duplex/DoubaoDuplexSession.kt').read_text()
        self.assertIn('val visualState: DoubaoCallVisualState = DoubaoCallVisualState.LISTENING', overlay)
        self.assertIn('DuplexPhase.IDLE, DuplexPhase.CONNECTING,', owner)
        self.assertIn('DuplexPhase.LISTENING, DuplexPhase.THINKING -> if (snapshot.muted)', owner)
        for removed in ('DoubaoCallVisualState.CONNECTING', 'DoubaoCallVisualState.RECONNECTING',
                        '正在连接', '正在建立通话连接', '正在重新连接', '正在恢复通话连接',
                        'style.spinner', 'drawArc(', 'connecting = connecting'):
            self.assertNotIn(removed, overlay)
        self.assertIn('if (!style.showWave) return@Canvas', overlay)
        self.assertIn('update(DuplexPhase.CONNECTING)', session)
        created = session.split('"session.created" ->', 1)[1].split('"conversation.item.input_audio_transcription.started"', 1)[0]
        self.assertIn('if (opened && !created)', created)
        self.assertIn('update(DuplexPhase.LISTENING)', created)
        self.assertIn('audio.startCapture capture@', created)

    def test_entrance_and_exit_use_the_same_cubic_bezier_without_changing_duration(self):
        overlay = (CHAT / 'DoubaoCallOverlay.kt').read_text()
        self.assertIn('CallMotionEasing = CubicBezierEasing(0.2f, 0f, 0f, 1f)', overlay)
        self.assertIn('progress.animateTo(1f, tween(DoubaoGenieGeometry.DURATION_MILLIS, easing = CallMotionEasing))', overlay)
        self.assertIn('progress.animateTo(0f, tween(remaining.coerceAtLeast(1), easing = CallMotionEasing))', overlay)
        self.assertNotIn('LinearEasing', overlay)

    def test_native_tail_drives_both_labels_and_waves_not_server_done_or_microphone_bytes(self):
        session = (SRC / 'voice/duplex/DoubaoDuplexSession.kt').read_text()
        audio = (SRC / 'voice/duplex/AndroidDuplexAudio.kt').read_text()
        owner = (SRC / 'DoubaoCallPresentationOwner.kt').read_text()
        overlay = (CHAT / 'DoubaoCallOverlay.kt').read_text()
        for value in ('audio.finishPlayback(audioEpoch)', 'generation == playbackGeneration',
                      'audioEpoch == epoch', '(id.isEmpty() || id == responseId) && tailRequested'):
            self.assertIn(value, session)
        self.assertIn('diagnosed(DUPLEX_OUTPUT_DONE_WITHOUT_PCM) { check(turnBytes > 0) }', session)
        self.assertIn('"response.done" -> if (acceptResponse(e, false)) {', session)
        self.assertIn('val reply = text.accept(e)', session)
        self.assertIn('val completeText = e.optString("type") == "response.output_text.done"', session)
        self.assertIn('replySpokenCharacters = replyClock.visible', session)
        self.assertIn('replySpokenCharacters = snapshot.state.replySpokenCharacters', owner)
        self.assertNotIn('copy(reply = text.accept(e), phase = DuplexPhase.SPEAKING)', session)
        self.assertIn('packet.onDrained.invoke()', audio)
        self.assertIn('playbackHeadPosition', audio)
        self.assertIn('writtenFrames += it / 2', audio)
        self.assertIn('DuplexPhase.LISTENING, DuplexPhase.THINKING ->', owner)
        self.assertIn('DuplexPhase.SPEAKING -> DoubaoCallVisualState.RESPONDING', owner)
        self.assertEqual(2, overlay.count('Text(state.statusLabel(compressionState.dots)'))
        self.assertEqual(2, overlay.count('CallWave(state.orbState()'))
        self.assertIn('if (muted && visualState == DoubaoCallVisualState.LISTENING)', overlay)

    def test_shared_420ms_progress_reverses_a_frozen_raster_not_live_child_layers(self):
        overlay = (CHAT / 'DoubaoCallOverlay.kt').read_text()
        screen = (CHAT / 'ChatScreen.kt').read_text()
        self.assertIn('remember(callUi?.sessionKey) { DoubaoCallMotionState() }', screen)
        self.assertIn('callMotion = motionState.takeIf { callUi != null }', screen)
        self.assertIn('motion = motionState', screen)
        self.assertIn('val progress = motion.progress', overlay)
        close = overlay.split('DoubaoCallPresentation.CLOSING -> {', 1)[1].split('DisposableEffect(motion)', 1)[0]
        self.assertLess(close.index('layer.toImageBitmap()'), close.index('progress.animateTo(0f'))
        self.assertIn('DoubaoGenieGeometry.DURATION_MILLIS * progress.value', close)
        self.assertNotIn('progress.snapTo(', close)
        self.assertIn('if (!morphing || !snapshotReady)', overlay)
        self.assertIn('val bitmap = frozenBitmap ?: return@drawWithContent', overlay)
        self.assertIn('if (!morphing || (closing && frozenBitmap == null && progress.value == 1f))', overlay)
        self.assertNotIn('else drawLayer(layer)', overlay)
        self.assertIn('running = !closing && !morphing', overlay)

    def test_motion_captures_one_padded_raster_and_reads_progress_only_in_draw(self):
        overlay = (CHAT / 'DoubaoCallOverlay.kt').read_text()
        entrance = overlay.split('if (firstPresentation && animationAllowed && !state.skipEntryAnimation) {', 1)[1].split('} else {', 1)[0]
        self.assertLess(entrance.index('layer.toImageBitmap()'), entrance.index('progress.animateTo(1f'))
        self.assertIn('CallShadowOutset = 28.dp', overlay)
        self.assertEqual(2, overlay.count('val content = layer.toImageBitmap()'))
        self.assertIn('if (android.os.Build.VERSION.SDK_INT >= 28) return this', overlay)
        self.assertIn('channel * 255 + alpha / 2', overlay)
        self.assertNotIn('.dropShadow(', overlay)
        self.assertNotIn('.shadow(14.dp', overlay)
        self.assertIn('private fun Density.createCallPanelShadow(size: IntSize, cornerRadius: Dp): ImageBitmap', overlay)
        self.assertIn('android.graphics.Canvas(bitmap)', overlay)
        self.assertIn('android.graphics.BlurMaskFilter(blur.toPx()', overlay)
        self.assertIn('layer(14.dp, 4.dp, .24f)', overlay)
        self.assertIn('layer(7.dp, 0.dp, .12f)', overlay)
        self.assertIn('val cornerRadius = if (mini) 23.dp else 29.dp', overlay)
        self.assertIn('remember(panelSize, cornerRadius, density)', overlay)
        self.assertIn('recordedShadow = shadow', overlay)
        self.assertIn('layer.record(size = IntSize(size.width.roundToInt(), size.height.roundToInt()))', overlay)
        self.assertEqual(2, overlay.count('content.restoreLegacyCallCaptureAlpha().withCallPanelShadow(shadow)'))
        self.assertIn('drawImage(checkNotNull(recordedShadow), topLeft = Offset(-padding, -padding))', overlay)
        record = overlay.split('layer.record(size =', 1)[1].split('snapshotReady = true', 1)[0]
        self.assertNotIn('drawImage(', record)
        composite = overlay.split('private fun ImageBitmap.withCallPanelShadow', 1)[1].split('private val CallInk', 1)[0]
        self.assertIn('source.config == android.graphics.Bitmap.Config.HARDWARE', composite)
        self.assertIn('source.copy(android.graphics.Bitmap.Config.ARGB_8888, false)', composite)
        self.assertLess(composite.index('drawBitmap(shadow.asAndroidBitmap()'), composite.index('drawBitmap(content,'))
        self.assertIn('(shadow.width - content.width) / 2f', composite)
        self.assertIn('(shadow.height - content.height) / 2f', composite)
        self.assertIn('.outset(padding * endpointSize / size.width, padding * endpointSize / size.height)', overlay)
        self.assertIn('size.height).outset(padding)', overlay)
        panel = overlay.split('private fun CallGeniePanel(', 1)[1]
        composition = panel.split('LaunchedEffect(state.presentation, animationAllowed)', 1)[0]
        composition += panel.split('val panelWidth =', 1)[1].split('.drawWithContent {', 1)[0]
        self.assertNotIn('progress.value', composition)
        morph = overlay.split('// Never replay the full live display list once per strip.', 1)[1].split('.clip(shape)', 1)[0]
        self.assertIn('drawImage(bitmap)', morph)
        self.assertIn('if (progress.value == 1f)', morph)
        self.assertIn('drawImage(bitmap, dstOffset = IntOffset(-outset, -outset), dstSize = captureSize)', morph)
        self.assertNotIn('drawLayer(', morph)

    def test_genie_tapers_to_zero_at_the_voice_entry_without_a_visible_dot(self):
        overlay = (CHAT / 'DoubaoCallOverlay.kt').read_text()
        morph = overlay.split('// Never replay the full live display list once per strip.', 1)[1].split('.clip(shape)', 1)[0]
        self.assertIn('val endpointCenter = anchorBounds.center - position', morph)
        self.assertIn('val endpointSize = 6.dp.toPx() * DoubaoGenieGeometry.smooth(p / .25f)', morph)
        for axis in 'xy':
            self.assertIn(f'endpointCenter.{axis} - endpointSize / 2f', morph)
        self.assertNotIn('drawCircle(', morph)
        self.assertNotIn('rasterAlpha', morph)
        stop = morph.index('if (p <= 0f) return@drawWithContent')
        self.assertLess(stop, morph.index('DoubaoGenieGeometry.strips(p,'))

    def test_real_audio_starts_private_and_snapshot_tracks_only_live_routes(self):
        audio = (SRC / 'voice/duplex/AndroidDuplexAudio.kt').read_text()
        host = (SRC / 'ActivityRemoteVoiceHost.kt').read_text()
        ports = (SRC / 'voice/duplex/DuplexPorts.kt').read_text()
        overlay = (CHAT / 'DoubaoCallOverlay.kt').read_text()
        self.assertIn('check(route?.startPrivate() != false)', audio)
        self.assertNotIn('route?.setSpeaker(true)', audio)
        self.assertIn('if (Build.VERSION.SDK_INT >= 31) target(false) else 0', audio)
        self.assertIn('privateCommunicationRouteTarget(devices.map { it.id to it.type }, current)', audio)
        self.assertIn('prior.advance(state, SystemClock.elapsedRealtime(),', host)
        self.assertIn('call.speaker.takeUnless { call.state.value.phase.isCallTerminal() }', host)
        self.assertIn('val speaker: Boolean = false', host)
        self.assertIn('val speaker: Boolean = false', overlay)
        self.assertIn('val speaker: Boolean get() = false', ports)

    def test_outgoing_pcm_bursts_do_not_share_the_eight_callback_message_limit(self):
        socket = (SRC / 'voice/network/BoundedWebSocket.kt').read_text()
        limits = (SRC / 'voice/network/VoiceNetworkAdapters.kt').read_text()
        self.assertIn('OUTBOUND_MESSAGES = 64', limits)
        self.assertIn('OUTBOUND_BYTES = FRAME_BYTES + 14', limits)
        self.assertIn('QUEUED_MESSAGES = 8', limits)
        self.assertIn('!outboundQueueHasRoom(engine().outQueue, size)', socket)
        self.assertIn('!outboundQueueHasRoom(engine().outQueue, frame.payloadData.remaining())', socket)
        self.assertNotIn('outQueue.size >= NetworkLimits.QUEUED_MESSAGES', socket)

if __name__ == '__main__':
    unittest.main()
