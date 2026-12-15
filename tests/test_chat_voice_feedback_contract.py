"""检查聊天语音反馈的源码连接。"""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
SRC = ROOT / 'app/src/main/kotlin/app/daiyu/android'
CHAT = SRC / 'ui/screens/chat/conversation'


class ChatVoiceFeedbackContractTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.main = (SRC / 'MainActivity.kt').read_text()
        cls.button = (CHAT / 'SpeechMorphButton.kt').read_text()

    def test_missing_configuration_uses_short_toast_without_changing_shared_toasts(self):
        self.assertIn('private fun voiceConfigurationToast(text: String) { Toast.makeText(this, text, Toast.LENGTH_SHORT).show() }', self.main)
        self.assertIn('private fun toast(text: String) { Toast.makeText(this, text, Toast.LENGTH_LONG).show() }', self.main)
        for label in ('请先配置语音输入', '请先配置语音对话', '请先配置豆包实时通话', '请先下载离线语音包'):
            self.assertIn(label, self.main)

    def test_preflight_reuses_conversation_profile_and_existing_speech_validation(self):
        check = self.main.split('private fun chatVoiceConfigurationProblem(', 1)[1].split('private fun startUniversalVoice(', 1)[0]
        self.assertIn('mode == ChatMenuAction.VOICE_CHAT', check)
        self.assertIn('voiceRuntime.prepareSpeech(VoiceProfile.CONVERSATION).configuration', check)
        self.assertIn('else voiceRuntime.snapshot()', check)
        self.assertIn('catch (_: Exception) { return missing }', check)
        self.assertIn('config.duplexKey.isBlank()', check)
        self.assertIn('config.asrKey.isBlank()', check)
        self.assertIn('config.asrResource !in app.daiyu.android.voice.providers.DoubaoAsrProtocol.resources', check)
        self.assertIn('OfflineSpeechPack.state.value.ready', check)
        self.assertNotIn('if (mode == ChatMenuAction.VOICE_CHAT && offlineReady) return null', check)
        self.assertIn('return when (config.dictation)', check)
        self.assertIn('"SYSTEM" -> if (offlineReady) null', check)
        for forbidden in ('remoteVoice.', 'stopCascadeVoice(', 'invalidate', 'retainedPage =', 'VoiceConversationDialog', 'startCapture', 'authorizeReference'):
            self.assertNotIn(forbidden, check)

    def test_preflight_returns_before_mutation_dialog_or_audio_after_owner_recheck(self):
        action = self.main.split('onVoice = voice@{', 1)[1].split('onRegenerate =', 1)[0]
        owner = action.index('if (!currentChat()) return@voice')
        preflight = action.index('chatVoiceConfigurationProblem(voiceEntryMode)?.let { voiceConfigurationToast(it); return@voice }')
        self.assertLess(owner, preflight)
        for downstream in ('requestDictation(dictationStartup)', 'stopCascadeVoice()', 'remoteVoice.startDuplex', 'startUniversalVoice('):
            self.assertLess(preflight, action.index(downstream))
        close = action.index('CallEntryAction.HANG_UP -> { closeDoubaoCall(shownCall!!.sessionKey); return@voice }')
        self.assertLess(close, action.index('VoiceSettingsPreferences(applicationContext).enabled(feature)'))
        self.assertLess(close, preflight)
        self.assertIn('CallEntryAction.IGNORE_CLOSING -> return@voice', action)
        self.assertNotIn('doubaoCallPresentation.expand(', action)
        self.assertNotIn('if (remoteVoice.duplexActive) remoteVoice.invalidate()', action)

    def test_opt_in_dictation_timing_distinguishes_preflight_capture_and_first_text(self):
        trace = (SRC / 'diagnostics' / 'DictationStartupTrace.kt').read_text()
        self.assertIn('if (!RuntimeDiagnostics.enabled) return null', trace)
        self.assertIn('SystemClock.elapsedRealtime() - startedAtMs, epoch', trace)
        action = self.main.split('onVoice = voice@{', 1)[1].split('onRegenerate =', 1)[0]
        self.assertLess(action.index('DictationStartupTrace.begin()'), action.index('chatVoiceConfigurationProblem('))
        self.assertIn('remoteVoice.dictate(target, startupTrace)', self.main)
        self.assertIn('offlineHost.start(target, projection.text, projection.toVisible(selectionStart), projection.toVisible(selectionEnd), startupTrace)', self.main)
        offline = (SRC / 'voice' / 'offline' / 'OfflineComposerHost.kt').read_text()
        self.assertIn('override val startup = startupTrace', offline)
        for path, before, stage_start, stage_end in (
            ('ActivityRemoteVoiceHost.kt', 'DoubaoAsrProtocol.open(', 'CONNECT_BEGIN', 'CONNECT_READY'),
            ('voice/offline/OfflineSpeechSession.kt', 'device.load()', 'MODEL_LOAD_BEGIN', 'MODEL_READY'),
        ):
            source = (SRC / path).read_text()
            self.assertLess(source.index(f'DICTATION_{stage_start}'), source.index(before))
            self.assertLess(source.index(before), source.index(f'DICTATION_{stage_end}'))
            self.assertLess(source.index(f'DICTATION_{stage_end}'), source.index('DICTATION_MIC_READY'))
            self.assertIn('mark(Code.DICTATION_FIRST_PCM)', source)
            self.assertIn('mark(Code.DICTATION_FIRST_TEXT)', source)

    def test_remote_dictation_opens_on_connection_io_and_rechecks_before_capture(self):
        host = (SRC / 'ActivityRemoteVoiceHost.kt').read_text().split('private inner class Attempt(', 1)[1]
        io = host.split('withContext(Dispatchers.IO) {', 1)[1].split('coroutineScope {', 1)[0]
        self.assertEqual(1, io.count('audio.open {'))
        before, after = io.split('audio.open { scope.launch { fail() } }')
        self.assertIn('DICTATION_CONNECT_READY', before)
        self.assertTrue(before.rstrip().endswith('withContext(Dispatchers.Main.immediate) { check(current()) }\n'
                                                '                                currentCoroutineContext().ensureActive()'))
        self.assertRegex(after, r'^\s*withContext\(Dispatchers.Main.immediate\) \{\s*check\(current\(\)\)')
        self.assertLess(after.index('check(current())'), after.index('audio.startCapture'))
        self.assertLess(after.index('audio.startCapture'), after.index('mutableListeningTarget.value = target'))
        self.assertIn('audio.closeAndDrain()', host.split('fun cleanup()', 1)[1])
        audio = (SRC / 'voice/duplex/AndroidDuplexAudio.kt').read_text()
        self.assertRegex(audio, r'override fun open\(onFailure: .*?\{\s*synchronized\(lock\) \{\s*check\(!opened && !closing\)')

    def test_missing_offline_pack_stays_in_chat(self):
        request = self.main.split('fun requestDictation(', 1)[1].split('fun openContextPage()', 1)[0]
        self.assertIn('else voiceConfigurationToast("请先下载离线语音包")', request)
        self.assertNotRegex(request, r'retainedPage\s*=(?!=)')

    def test_press_interaction_drives_size_and_existing_morph_animation(self):
        for fragment in ('val interactionSource = remember { MutableInteractionSource() }',
                         'val pressed by interactionSource.collectIsPressedAsState()',
                         'val showPressFeedback = pressAnimationEnabled && enabled && (pressed || tapFeedback)',
                         'val expanded = listening || showPressFeedback',
                         'if (expanded) 32.dp else 20.dp',
                         'spring(dampingRatio = 0.65f)',
                         'interactionSource = interactionSource,',
                         'animate = generating || listening || showPressFeedback'):
            self.assertIn(fragment, self.button)
        self.assertLess(self.button.index('.graphicsLayer {'), self.button.index('.testTag("chat-voice-indicator")'))
        self.assertIn('.testTag("chat-voice").size(32.dp).clip(CircleShape)', self.button)
        self.assertIn('onLongClick = onLongClick,', self.button)
        self.assertNotIn('performHapticFeedback', self.button)
        self.assertNotIn('pointerInput', self.button)
        for fragment in ('remember(enabled) { mutableIntStateOf(0) }', 'LaunchedEffect(tapSequence, enabled)',
                         'tapFeedback = true', 'delay(180)', 'tapFeedback = false'):
            self.assertIn(fragment, self.button)

    def test_voice_size_animation_reads_state_only_in_the_graphics_layer(self):
        self.assertIn('val diameter = animateDpAsState(', self.button)
        self.assertNotIn('val diameter by animateDpAsState(', self.button)
        layer = self.button.split('.graphicsLayer {', 1)[1].split('}', 1)[0]
        self.assertIn('diameter.value / 20.dp', layer)
        self.assertIn('scaleX = scale', layer)
        self.assertIn('scaleY = scale', layer)
        self.assertIn('indicatorSize = 20.dp', self.button)
        self.assertNotIn('indicatorSize = diameter', self.button)

    def test_stopping_voice_clears_the_tap_hold_before_dispatch_and_shrinks_without_spring(self):
        action = self.button.split('onClick = {', 1)[1].split('contentAlignment', 1)[0]
        stop, start = action.split('} else if (pressAnimationEnabled) {', 1)
        self.assertIn('if (listening) {', stop)
        self.assertIn('tapSequence = 0', stop)
        self.assertIn('tapFeedback = false', stop)
        self.assertNotIn('tapSequence++', stop)
        self.assertLess(start.index('tapSequence++'), start.index('onClick()'))
        self.assertEqual(1, action.count('onClick()'))
        self.assertIn('animationSpec = if (expanded) spring(dampingRatio = 0.65f)\n'
                      '            else tween(durationMillis = 120, easing = LinearOutSlowInEasing)', self.button)

    def test_morph_frame_state_is_read_in_draw_not_composition(self):
        indicator = (CHAT / 'ContainedMorphLoadingIndicator.kt').read_text()
        before_draw, draw = indicator.split('Canvas(modifier = Modifier.fillMaxSize()) {', 1)
        self.assertNotIn('morphProgress.value', before_draw)
        self.assertNotIn('val from = IndicatorShapes[currentShape]', before_draw)
        for fragment in ('val progress = morphProgress.value',
                         'val from = IndicatorShapes[currentShape]',
                         'val to = IndicatorShapes[(currentShape + 1) % IndicatorShapes.size]',
                         'activityBlend.value', 'globalRotation.value'):
            self.assertIn(fragment, draw)

    def test_device_sources_cover_real_entry_side_effects_and_press_release_cancel(self):
        entries = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ChatVoiceEntryFeedbackActivityTest.kt').read_text()
        for fragment in ('retainedControls(activity).onVoice()', 'voiceConversationDialogOwner',
                         'voiceRequestEpoch', 'host.status.value', 'assertEquals(0, fixture.opens.get())',
                         'VoiceProfile.CONVERSATION', 'remote-voice-status', 'voice-universal-control',
                         'testConfiguredProfilesPassLocalPreflightWithoutStartingAudio'):
            self.assertIn(fragment, entries)
        gestures = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ChatVoiceModeMenuActivityTest.kt').read_text()
        for fragment in ('testVoicePressEnlargesAndReleaseRestoresWithoutMovingHitTarget',
                         'testCancelledVoicePressRestoresWithoutClickOrMenu',
                         'testQuickVoiceClickStillEnlargesBeforeReturningToIdle',
                         'testVoicePressScalesDrawingWithoutChangingIndicatorLayout',
                         'Animation must not resize the indicator layout',
                         'chat-voice-indicator', 'down(center)', 'cancel()',
                         'ui.mainClock.autoAdvance = false', 'ui.mainClock.advanceTimeByFrame()',
                         'node("chat-voice").assertIsNotEnabled()', 'pressedWidth > idleWidth',
                         'assertEquals(hitBounds,', 'assertTrue(events.isEmpty())'):
            self.assertIn(fragment, gestures)


if __name__ == '__main__':
    unittest.main()
