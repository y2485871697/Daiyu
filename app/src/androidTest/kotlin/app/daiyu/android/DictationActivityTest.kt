package app.daiyu.android

import android.Manifest
import android.content.pm.PackageManager
import app.daiyu.android.ui.screens.chat.conversation.ChatMenuAction
import android.os.Bundle
import androidx.compose.ui.test.*
import app.daiyu.android.voice.*
import app.daiyu.android.voice.offline.*
import java.util.concurrent.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking

/**
 * Real MainActivity/offline host/session/audio gate/ActivityResultRegistry; fake device/player only.
 * Permission results enter Activity.onRequestPermissionsResult, not the host callback directly.
 * No OS permission dialog, JNI model, microphone, network or speaker is used.
 */
@Suppress("DEPRECATION")
class DictationActivityTest : WiredActivityTestCase() {
    private class Platform {
        @Volatile var permission = true
        @Volatile var failDestroy = false
        @Volatile var creates = 0
        @Volatile var cancels = 0
        @Volatile var destroys = 0
        val listeners = CopyOnWriteArrayList<Attempt>()
    }
    private inner class Attempt(private val gate: AudioOwnerGate, private val owner: VoiceOwner,
        private val allowed: () -> Boolean, events: OfflineSpeechSession.Events) : OfflineSpeechAttempt {
        private val commands = ConcurrentLinkedQueue<Pair<String, CountDownLatch>>()
        private val wake = Semaphore(0)
        private val started = CountDownLatch(1)
        private val released = CountDownLatch(1)
        private val stoppedDelivered = CountDownLatch(1)
        private val finished = CountDownLatch(1)
        private val finalReady = CountDownLatch(1)
        private val listening = java.util.concurrent.atomic.AtomicReference<(() -> Unit)?>()
        private val listeningPublished = CountDownLatch(1)
        @Volatile private var text = ""
        @Volatile private var endpoint = false
        private val device = object : OfflineSpeechDevice {
            override fun load() = object : OfflineSpeechDevice.Decoder {
                override fun accept(samples: FloatArray) = Unit
                override fun ready() = false
                override fun decode() = Unit
                override fun text() = text
                override fun endpoint() = endpoint
                override fun finish() { check(finalReady.await(5, TimeUnit.SECONDS)) { "final not supplied" } }
                override fun close() = Unit
            }
            override fun microphone(): OfflineSpeechDevice.Microphone {
                platform.creates++
                return object : OfflineSpeechDevice.Microphone {
                    override fun start() { started.countDown() }
                    override fun read(samples: ShortArray): Int {
                        val command = commands.poll() ?: return 0
                        text = command.first
                        command.second.countDown()
                        return 1
                    }
                    override fun release() {
                        platform.cancels++; platform.destroys++
                        released.countDown(); wake.release()
                        check(!platform.failDestroy) { "synthetic release failure" }
                    }
                }
            }
            override fun now() = android.os.SystemClock.elapsedRealtime()
            override fun idle() { wake.acquire() }
        }
        private var firstPost = true
        private val session = OfflineSpeechSession(gate, owner, allowed, device,
            object : OfflineSpeechSession.Events by events {
                override fun captureStopped() {
                    events.captureStopped()
                    stoppedDelivered.countDown()
                }
            },
            execute = Executor { task ->
                Thread({ try { task.run() } finally { finished.countDown() } }, "test-offline-device").start()
            },
            post = { callback ->
                if (firstPost) { firstPost = false; listening.set(callback); listeningPublished.countDown() }
                else android.os.Handler(android.os.Looper.getMainLooper()).post { callback() }
            })
        override fun start() { session.start() }
        override fun close() {
            try { session.close() } finally { finalReady.countDown(); wake.release() }
        }
        fun awaitStarted() {
            assertTrue("offline device opened", started.await(5, TimeUnit.SECONDS))
            assertTrue("offline listening callback published", listeningPublished.await(5, TimeUnit.SECONDS))
        }
        fun onReadyForSpeech(ignored: Bundle) {
            awaitStarted()
            mainThread { listening.get()?.invoke() }
        }
        fun onEndOfSpeech() {
            endpoint = true
            commands += "" to CountDownLatch(1)
            wake.release()
            assertTrue("capture stop delivered", stoppedDelivered.await(5, TimeUnit.SECONDS))
            assertEquals("capture stopped before final", 0L, released.count)
        }
        fun onPartialResults(value: String) {
            if (finished.count == 0L || host.state.value.target == null) return
            val consumed = CountDownLatch(1)
            commands += value to consumed; wake.release()
            assertTrue("partial consumed", consumed.await(5, TimeUnit.SECONDS))
            awaitControl("owned partial published or retired") {
                host.state.value.preview == value || host.state.value.target == null
            }
        }
        fun onResults(value: String) {
            text = value; endpoint = true; finalReady.countDown()
            commands += value to CountDownLatch(1); wake.release()
            assertTrue("offline attempt terminated", finished.await(5, TimeUnit.SECONDS))
            instrumentation.waitForIdleSync()
        }
    }
    private class Player : VoiceHostPlayer {
        override val state = MutableStateFlow(SpeechPlaybackState())
        var closes = 0
        override fun bindOwner(owner: String) { state.value = SpeechPlaybackState(owner = owner) }
        override fun play(owner: String, requestId: String, text: String): Boolean {
            state.value = SpeechPlaybackState(owner, requestId, SpeechPhase.QUEUED)
            return true
        }
        override fun stop(owner: String) = error("must use strict release")
        override fun close() = error("best effort is not ownership release")
        override fun closeStrict() { closes++ }
    }
    private lateinit var platform: Platform
    private lateinit var host: OfflineComposerHost
    private lateinit var speech: VoiceHost
    private val players = mutableListOf<Player>()
    private var permissionRequests = 0
    private var uiVoicePreferences: Pair<Boolean?, String?>? = null

    private fun configureUiVoicePreferences() {
        val context = instrumentation.targetContext
        val settings = context.getSharedPreferences("voice-settings", 0)
        val entry = context.getSharedPreferences("chat-voice-entry", 0)
        uiVoicePreferences = (if (settings.contains("input")) settings.getBoolean("input", false) else null) to
            entry.getString("mode", null)
        check(settings.edit().putBoolean("input", true).commit())
        check(entry.edit().putString("mode", ChatMenuAction.VOICE_INPUT.name).commit())
    }

    override fun cleanupAfterLegacy() {
        try {
            super.cleanupAfterLegacy()
        } finally {
            uiVoicePreferences?.let { (input, mode) ->
                val context = instrumentation.targetContext
                val settings = context.getSharedPreferences("voice-settings", 0).edit()
                if (input == null) settings.remove("input") else settings.putBoolean("input", input)
                check(settings.commit())
                val entry = context.getSharedPreferences("chat-voice-entry", 0).edit()
                if (mode == null) entry.remove("mode") else entry.putString("mode", mode)
                check(entry.commit())
                uiVoicePreferences = null
            }
        }
    }

    private fun field(target: Any, name: String, value: Any) {
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(target, value)
    }
    private fun call(name: String, vararg args: Any?): Any? = MainActivity::class.java.declaredMethods
        .single { it.name == name && it.parameterCount == args.size }
        .apply { isAccessible = true }.invoke(activity, *args)

    override fun createFixture(): RunControlFixture {
        configureUiVoicePreferences()
        return super.createFixture().also { fixture ->
            runBlocking {
                fixture.controller.voiceRuntime.save(VoiceConfiguration(engine = "SYSTEM", dictation = "SYSTEM"))
            }
        }
    }
    override fun setUp() {
        super.setUp()
        awaitControl("SYSTEM dictation profile ready") {
            fixture.controller.voiceRuntime.configuration.value?.dictation == "SYSTEM"
        }
        platform = Platform()
        mainThread {
            val gate = AudioOwnerGate()
            speech = call("getSpeechHost") as VoiceHost
            field(speech, "gate", gate)
            val playerFactory: () -> VoiceHostPlayer = { Player().also { players += it } }
            field(speech, "factory", playerFactory)
            val ready: () -> Boolean = { true }
            field(activity, "offlineSpeechReady", ready)
            val factory: (VoiceOwner, () -> Boolean, OfflineSpeechSession.Events) -> OfflineSpeechAttempt =
                { owner, allowed, events -> Attempt(gate, owner, allowed, events).also { platform.listeners += it } }
            field(activity, "offlineSpeechSessionFactory", factory)
            host = call("getOfflineHost") as OfflineComposerHost
            val permission: () -> Boolean = { platform.permission }
            field(host, "permission", permission)
            val launcher: () -> Unit = {
                field(activity, "offlineMicrophonePermissionOwner", host)
                permissionRequests++
            }
            field(host, "requestPermission", launcher)
        }
    }

    private fun result(text: String) = text

    private fun voice(expectNewAttempt: Boolean = true, phase: String = "start") {
        val previousCount = platform.listeners.size
        val selector = if (expectNewAttempt) hasContentDescription("语音输入") else
            hasContentDescription("语音输入") or hasContentDescription("停止语音输入")
        val button = ui.onNode(selector).assertIsDisplayed().assertIsEnabled()
        awaitNodeWindowFocus(button)
        button.performClick()
        ui.waitForIdle()
        if (expectNewAttempt) {
            try {
                awaitControl("$phase: one new owned offline attempt after voice click") {
                    platform.listeners.size == previousCount + 1 && host.state.value.target != null
                }
            } catch (failure: AssertionError) {
                var snapshot = ""
                controlMain {
                    val state = host.state.value
                    val config = fixture.controller.voiceRuntime.configuration.value
                    snapshot = "phase=$phase previous=$previousCount actual=${platform.listeners.size} " +
                        "listening=${state.listening} hasTarget=${state.target != null} creates=${platform.creates} " +
                        "cancels=${platform.cancels} destroys=${platform.destroys} permission=${platform.permission} " +
                        "requests=$permissionRequests lifecycle=${activity.lifecycle.currentState} " +
                        "ready=${fixture.controller.ready} busy=${fixture.controller.dataBusy} " +
                        "systemDictation=${config?.dictation == "SYSTEM"} opens=${fixture.opens.get()}"
                }
                throw AssertionError(snapshot, failure)
            }
            platform.listeners[previousCount].awaitStarted()
        }
    }
    private fun permissionResult(granted: Boolean) {
        mainThread {
            fun fields(value: Any): List<java.lang.reflect.Field> =
                generateSequence<Class<*>>(value.javaClass) { it.superclass }
                    .flatMap { it.declaredFields.asSequence() }.toList()

            // Resolve the real offline launcher, independently of registration order.
            val launcher = MainActivity::class.java.getDeclaredField("offlineMicrophonePermission")
                .apply { isAccessible = true }.get(activity)
            val candidateKeys = fields(launcher).asSequence()
                .filter { it.type == String::class.java }
                .mapNotNull { f ->
                    f.isAccessible = true
                    f.get(launcher) as? String
                }.toSet()
            val registry = activity.activityResultRegistry
            val registryFields = fields(registry)
            val map = registryFields.asSequence().mapNotNull { f ->
                f.isAccessible = true
                (f.get(registry) as? Map<*, *>)?.takeIf { values ->
                    candidateKeys.any { values[it] is Int }
                }
            }.single()
            val key = candidateKeys.single { map[it] is Int }
            val code = map[key] as Int
            // Substitute only the platform request; keep registry dispatch and permission parsing real.
            val launchedField = registryFields.single {
                it.name.contains("launchedKeys", ignoreCase = true)
            }.apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val launched = launchedField.get(registry) as MutableCollection<String>
            launched.add(key)
            activity.onRequestPermissionsResult(code, arrayOf(Manifest.permission.RECORD_AUDIO),
                intArrayOf(if (granted) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED))
        }
    }

    fun testRealMainProjectsOnlyOwnedRecognizerListeningAndFencesLateReady() {
        setDraft("base")
        assertDraft("base")
        awaitControl("initial draft persisted and dictation idle") {
            fixture.database.draft() == "base" && host.state.value.target == null
        }
        voice(phase = "initial")
        val first = platform.listeners.last()
        ui.onNodeWithContentDescription("语音输入").assertExists() // A click/PREPARING is not listening.
        assertFalse(host.state.value.listening)
        val firstTarget = checkNotNull(host.state.value.target)
        first.onReadyForSpeech(Bundle())
        awaitControl("same owned recognizer listening") {
            host.state.value.let { it.target == firstTarget && it.listening }
        }
        ui.waitUntil(5_000) {
            ui.onAllNodesWithContentDescription("停止语音输入")
                .fetchSemanticsNodes(atLeastOneRootRequired = false).size == 1
        }
        ui.onNodeWithContentDescription("停止语音输入").assertExists()
        assertTrue(host.state.value.listening)
        first.onEndOfSpeech()
        awaitControl("same recognizer waiting for final, not capturing") {
            host.state.value.let { it.target == firstTarget && !it.listening }
        }
        ui.waitUntil(5_000) {
            ui.onAllNodesWithContentDescription("语音输入")
                .fetchSemanticsNodes(atLeastOneRootRequired = false).size == 1
        }
        ui.onNodeWithContentDescription("语音输入").assertExists() // Waiting for final is not capture.
        assertFalse(host.state.value.listening)
        mainThread { activity.select(null) } // Same nullable conversation, a different editor owner.
        first.onReadyForSpeech(Bundle())
        instrumentation.waitForIdleSync()
        ui.onNodeWithContentDescription("语音输入").assertExists()
        assertFalse(host.state.value.listening)
        awaitControl("editor re-entry retires the old dictation target") { host.state.value.target == null }
        voice(phase = "after-editor-reentry")
        val hidden = platform.listeners.last()
        ui.onNodeWithContentDescription("打开侧边栏").performClick()
        hidden.onReadyForSpeech(Bundle())
        instrumentation.waitForIdleSync()
        backToChat(activity)
        ui.onNodeWithContentDescription("停止语音输入").assertExists()
        assertTrue(host.state.value.listening)
        voice(expectNewAttempt = false)
        awaitControl("explicit stop retires old dictation target") { host.state.value.target == null }
        voice(phase = "after-explicit-stop")
        val background = platform.listeners.last()
        mainThread { call("onPause") }
        background.onReadyForSpeech(Bundle())
        instrumentation.waitForIdleSync()
        mainThread { call("onResume") }
        ui.onNodeWithContentDescription("语音输入").assertExists()
        assertFalse(host.state.value.listening)
        assertEquals(0, fixture.opens.get())
    }

    fun testMainRunningIsNotRecognitionListening() {
        val session = fixture.session(holdSeconds = 120)
        setDraft("request"); node("chat-send").performClick(); awaitTextSendResult(activity)
        ui.onNodeWithContentDescription("语音输入").assertExists()
        ui.onNodeWithContentDescription("停止语音输入").assertDoesNotExist()
        assertFalse(host.state.value.listening)
        session.release.countDown()
        awaitControl("run completed") { fixture.controller.active == null }
    }

    fun testActivityPermissionDenialGrantAndExplicitRetryNeverSend() {
        setDraft("original")
        setSelection(0, "original".length)
        platform.permission = false
        voice(expectNewAttempt = false)
        assertEquals(1, permissionRequests)
        assertEquals(0, platform.creates)
        permissionResult(false)
        assertTrue(host.state.value.status.contains("被拒绝"))
        assertDraft("original")
        voice(expectNewAttempt = false)
        assertEquals(2, permissionRequests)
        permissionResult(true)
        assertTrue(host.state.value.status.contains("再次点击"))
        assertEquals(0, platform.creates) // grant alone is not a microphone admission.
        platform.permission = true
        voice()
        assertEquals(1, platform.creates)
        platform.listeners.last().onPartialResults(result("not final"))
        instrumentation.waitForIdleSync()
        assertDraft("not final")
        assertEquals("not final", fixture.database.draft())
        assertEquals("not final", host.state.value.preview)
        platform.listeners.last().onResults(result("editable result"))
        instrumentation.waitForIdleSync()
        assertDraft("editable result")
        assertEquals(0, fixture.opens.get())
        assertNull(fixture.controller.active)
        assertEquals(1, platform.destroys)
    }

    fun testLivePartialsPersistWithoutAppendingAndFinalCorrectsTheCapturedRegion() {
        setDraft("before OLD after")
        setSelection(10, 7)
        voice()
        val attempt = platform.listeners.last()
        attempt.onReadyForSpeech(Bundle())
        val target = host.state.value.target
        for (partial in listOf("你", "你们好", "你好")) {
            attempt.onPartialResults(partial)
            assertDraft("before $partial after")
            assertSelection(7 + partial.length, 7 + partial.length)
            assertEquals("before $partial after", fixture.database.draft())
            assertEquals(target, host.state.value.target)
            assertTrue(host.state.value.listening)
        }
        for (tag in listOf("offline-speech-status", "offline-speech-preview", "dictation-partial", "dictation-stop"))
            node(tag).assertDoesNotExist()
        mainThread { retainedControls(activity).onSend("before 你好 after") }
        assertEquals(0, fixture.opens.get())
        assertNull(fixture.controller.active)
        attempt.onResults("你好！")
        assertDraft("before 你好！ after")
        assertEquals("before 你好！ after", fixture.database.draft())
        assertSelection(10, 10)
        assertNull(host.state.value.target)
        assertEquals(1, platform.destroys)
    }

    fun testCancellingLivePartialKeepsRecognizedDraftAndRejectsLateFinal() {
        setDraft("original")
        setSelection(0, 8)
        voice()
        val attempt = platform.listeners.last()
        attempt.onReadyForSpeech(Bundle())
        attempt.onPartialResults("临时识别")
        assertDraft("临时识别")
        assertEquals("临时识别", fixture.database.draft())
        voice(expectNewAttempt = false)
        assertDraft("临时识别")
        attempt.onResults("late final")
        assertDraft("临时识别")
        assertEquals("临时识别", fixture.database.draft())
        assertEquals(0, fixture.opens.get())
    }

    fun testStopThenRecordAgainKeepsBothRoundsAndCurrentCursor() {
        setDraft("left😀tail")
        setSelection(6, 4)
        voice()
        val first = platform.listeners.last()
        first.onPartialResults("您好")
        assertDraft("left您好tail")
        voice(expectNewAttempt = false)
        assertDraft("left您好tail")
        assertSelection(6, 6)
        assertEquals("left您好tail", fixture.database.draft())
        voice()
        val second = platform.listeners.last()
        second.onPartialResults("世界")
        assertDraft("left您好世界tail")
        first.onResults("late from first")
        assertDraft("left您好世界tail")
        second.onResults("世界！")
        assertDraft("left您好世界！tail")
        assertSelection(9, 9)
        assertEquals("left您好世界！tail", fixture.database.draft())
        assertEquals("", host.state.value.status)
        assertEquals(0, fixture.opens.get())
    }

    fun testUserEditsLivePartialAndOldRecognitionCannotOverwriteIt() {
        setDraft("leftOLDtail")
        setSelection(4, 7)
        voice()
        val attempt = platform.listeners.last()
        attempt.onPartialResults("语音")
        assertDraft("left语音tail")
        setDraft("left用户修改tail")
        assertNull(host.state.value.target)
        attempt.onResults("late overwrite")
        assertDraft("left用户修改tail")
        assertEquals("left用户修改tail", fixture.database.draft())
        assertEquals(0, fixture.opens.get())
    }

    fun testEditingPartialBackToOriginalStillRetiresRecognition() {
        for (original in listOf("", "base")) {
            setDraft(original)
            if (original.isEmpty()) assertSelection(0, 0) else setSelection(0, original.length)
            voice()
            val attempt = platform.listeners.last()
            attempt.onPartialResults("临时识别")
            assertDraft("临时识别")
            assertNotNull(host.state.value.target)
            assertEquals("临时识别", fixture.database.draft())
            setDraft(original)
            assertDraft(original)
            assertNull(host.state.value.target)
            attempt.onResults("late final")
            assertDraft(original)
            assertEquals(original, fixture.database.draft())
            assertEquals(0, fixture.opens.get())
        }
    }

    fun testMovingCursorKeepsRecognizedTextAndRetiresTheRecorder() {
        setDraft("leftOLDtail")
        setSelection(4, 7)
        voice()
        val attempt = platform.listeners.last()
        attempt.onPartialResults("语音")
        assertDraft("left语音tail")
        setSelection(0, 0)
        assertDraft("left语音tail")
        assertSelection(0, 0)
        assertNull(host.state.value.target)
        attempt.onResults("late overwrite")
        assertEquals("left语音tail", fixture.database.draft())
        assertEquals(0, fixture.opens.get())
    }

    fun testStalePartialEditAndSendCallbacksCannotActOnTheNextHypothesis() {
        setDraft("original")
        setSelection(0, 8)
        voice()
        val attempt = platform.listeners.last()
        attempt.onPartialResults("第一版")
        assertDraft("第一版")
        val stale = retainedControls(activity)
        attempt.onPartialResults("最新识别")
        assertDraft("最新识别")
        mainThread {
            assertFalse(checkNotNull(stale.onProjectedDraftEdit).invoke("第一版", "陈旧修改", 4, 4))
            stale.onSend("original")
        }
        assertDraft("最新识别")
        assertEquals("最新识别", fixture.database.draft())
        assertNotNull(host.state.value.target)
        assertEquals(0, fixture.opens.get())
    }

    fun testSystemDictationReplacesOnlyCapturedForwardSelection() {
        setDraft("leftRIGHTtail")
        setSelection(4, 9)
        voice()
        platform.listeners.last().onResults(result("middle"))
        instrumentation.waitForIdleSync()
        assertDraft("leftmiddletail")
        assertSelection(10, 10)
        assertEquals(0, fixture.opens.get())
    }

    fun testSystemDictationInsertsAtCursorAndPreservesSuffix() {
        setDraft("lefttail")
        setSelection(4, 4)
        voice()
        platform.listeners.last().onResults(result("middle"))
        instrumentation.waitForIdleSync()
        assertDraft("leftmiddletail")
        assertSelection(10, 10)
        assertEquals(0, fixture.opens.get())
    }

    fun testSystemDictationRejectsMovedSelectionEvenAfterItReturns() {
        setDraft("leftRIGHTtail")
        setSelection(9, 4)
        voice()
        val old = platform.listeners.last()
        setSelection(0, 0)
        setSelection(9, 4)
        old.onResults(result("stale"))
        instrumentation.waitForIdleSync()
        assertDraft("leftRIGHTtail")
        assertSelection(9, 4)
        assertEquals(0, fixture.opens.get())
    }

    fun testActivityEditReentryAndBackgroundReleaseAndDiscardOldTargets() {
        setDraft("base")
        voice()
        val edited = platform.listeners.last()
        setDraft("user edit")
        edited.onResults(result("must not overwrite edit"))
        instrumentation.waitForIdleSync()
        assertDraft("user edit")
        voice()
        val reentered = platform.listeners.last()
        mainThread { activity.select(null) } // Same nullable conversation, new editor generation.
        reentered.onPartialResults(result("late preview"))
        reentered.onResults(result("must not overwrite new editor"))
        instrumentation.waitForIdleSync()
        assertDraft("user edit")
        assertEquals("", host.state.value.preview)
        voice()
        val background = platform.listeners.last()
        mainThread { call("onPause") }
        background.onResults(result("must not write while backgrounded"))
        instrumentation.waitForIdleSync()
        mainThread { call("onResume") }
        assertDraft("user edit")
        assertEquals(3, platform.cancels)
        assertEquals(3, platform.destroys)
        assertEquals(3, platform.creates) // Resume never reopens the microphone.
        assertEquals(0, fixture.opens.get())
    }

    fun testActivityNewSessionAndConversationRejectOldFinalAndKeepRecognizedDraft() {
        setDraft("base")
        voice()
        val old = platform.listeners.last()
        voice(expectNewAttempt = false) // Explicit stop.
        awaitControl("explicit stop retires old dictation target") { host.state.value.target == null }
        voice() // Same editor/revision, different dictation sessionId.
        old.onResults(result("old session"))
        instrumentation.waitForIdleSync()
        assertDraft("base")
        val current = platform.listeners.last()
        current.onPartialResults(result("preview only"))
        current.onResults(result(""))
        instrumentation.waitForIdleSync()
        assertDraft("basepreview only")
        voice()
        val oldConversation = platform.listeners.last()
        val other = fixture.database.create()
        fixture.database.draft(other.id, "other draft")
        mainThread { activity.select(other) }
        oldConversation.onResults(result("old conversation"))
        instrumentation.waitForIdleSync()
        assertDraft("other draft")
        assertEquals(0, fixture.opens.get())
    }

    fun testActivityDestructionReleasesAndRecreationNeverReopensMicrophone() {
        setDraft("base")
        awaitVisualIdle()
        assertDraft("base")
        assertEquals("base", fixture.database.draft())
        voice(phase = "start after persisted draft")
        val old = platform.listeners.last()
        val gateField = MainActivity::class.java.getDeclaredField("audioGate").apply { isAccessible = true }
        val processGate = gateField.get(activity)
        activity = recreateActivity(activity)
        assertSame(processGate, gateField.get(activity))
        old.onResults(result("old activity"))
        instrumentation.waitForIdleSync()
        assertDraft("base")
        assertEquals(1, platform.cancels)
        assertEquals(1, platform.destroys)
        assertEquals(1, platform.creates)
    }

    fun testActivityReadAloudPreemptsDictationAndLateResultsCannotWrite() {
        setDraft("base")
        voice()
        val late = platform.listeners.last()
        mainThread { assertTrue(speech.speak(speech.owner, "answer", "visible answer")) }
        assertEquals(1, platform.cancels)
        assertEquals(1, platform.destroys)
        assertEquals(1, players.size)
        late.onResults(result("late"))
        instrumentation.waitForIdleSync()
        assertDraft("base")
        voice() // Symmetric takeover must strictly close the old TTS player first.
        assertEquals(1, players.single().closes)
        assertEquals(2, platform.creates)
    }

    fun testActivityStrictRecognizerReleaseFailureNeverAdmitsReadingOrNewMicrophone() {
        voice()
        platform.failDestroy = true
        mainThread { assertFalse(speech.speak(speech.owner, "answer", "must not play")) }
        assertTrue(players.isEmpty())
        assertEquals(1, platform.cancels)
        assertEquals(1, platform.destroys)
        voice(expectNewAttempt = false) // Retire the failed old attempt.
        voice(expectNewAttempt = false) // A genuinely new attempt must hit the same poisoned gate.
        assertEquals(1, platform.creates)
        assertTrue(players.isEmpty())
        assertEquals(0, fixture.opens.get())
    }

    fun testSidebarAndSettingsKeepTheExactDictationAndSaveItsFinalDraft() {
        setDraft("a"); voice()
        val attempt = platform.listeners.last()
        val target = host.state.value.target
        attempt.onReadyForSpeech(Bundle())
        mainThread { call("openSidebar") }
        attempt.onPartialResults("b")
        assertEquals(target, host.state.value.target)
        assertEquals("ab", fixture.database.draft())
        mainThread { call("dismissSidebarState"); call("setRetainedPage", "settings") }
        assertEquals(target, host.state.value.target)
        attempt.onResults("c")
        assertEquals("ac", fixture.database.draft())
        assertEquals(1, platform.creates)
        assertNull(host.state.value.target)
        assertEquals(0, fixture.opens.get())
    }

    fun testSidebarFinalCommitsWithoutReopeningChat() {
        setDraft("a"); voice()
        val attempt = platform.listeners.last()
        attempt.onReadyForSpeech(Bundle())
        mainThread { call("openSidebar") }
        attempt.onPartialResults("b")
        assertEquals("ab", fixture.database.draft())
        attempt.onResults("c")
        assertEquals("ac", fixture.database.draft())
        assertNull(host.state.value.target)
        mainThread { call("dismissSidebarState") }
        assertDraft("ac"); assertSelection(2, 2)
        assertEquals(1, platform.creates)
        assertEquals(0, fixture.opens.get())
    }

    fun testHiddenChatStillReleasesOnPauseAndStopWithoutAcceptingLateFinal() {
        setDraft("a"); voice()
        val attempt = platform.listeners.last()
        attempt.onReadyForSpeech(Bundle())
        mainThread { call("setRetainedPage", "settings") }
        attempt.onPartialResults("b")
        assertEquals("ab", fixture.database.draft())
        mainThread { call("onPause"); call("onStop") }
        assertNull(host.state.value.target)
        attempt.onReadyForSpeech(Bundle())
        attempt.onResults("late final")
        mainThread { call("onResume"); call("setRetainedPage", "chat") }
        assertDraft("ab")
        assertEquals("ab", fixture.database.draft())
        assertEquals(1, platform.creates)
        assertEquals(1, platform.cancels)
        assertEquals(1, platform.destroys)
        assertEquals(0, fixture.opens.get())
    }

    @Suppress("UNCHECKED_CAST")
    fun testRemoteCallbacksKeepTheirCapturedDraftWhileSidebarStaysOpen() {
        setDraft("a")
        val staleEditor = retainedControls(activity)
        val staleInput = checkNotNull(node("chat-draft").fetchSemanticsNode()
            .config[androidx.compose.ui.semantics.SemanticsActions.SetText].action)
        mainThread {
            fun value(name: String): Any? = MainActivity::class.java.getDeclaredField(name)
                .apply { isAccessible = true }.get(activity)
            val target = DictationDraftTarget(null, value("editorGeneration") as Long,
                value("draftRevision") as Long)
            call("captureDictationDraft", target)
            val remote = (value("remoteVoice\$delegate") as Lazy<*>).value!!
            val apply = remote.javaClass.getDeclaredField("applyDraft").apply { isAccessible = true }
                .get(remote) as (DictationDraftTarget, String) -> Unit
            call("openSidebar")
            call("applyRecognizedPartial", target, "b")
            assertEquals("ab", fixture.database.draft())
            apply(target, "c")
            assertEquals("ac", fixture.database.draft())
            assertNull(value("dictationDraft"))
            call("dismissSidebarState")
            assertFalse(checkNotNull(staleEditor.onProjectedDraftEdit).invoke("a", "a", 1, 1))
            staleInput(androidx.compose.ui.text.AnnotatedString("a"))
            assertEquals("ac", fixture.database.draft())
        }
        assertDraft("ac"); assertSelection(2, 2)
        assertEquals("ac", fixture.database.draft())
        mainThread { call("openSidebar") }
        mainThread { call("dismissSidebarState") }
        assertDraft("ac"); assertSelection(2, 2)
        activity = recreateActivity(activity)
        assertDraft("ac")
        assertEquals("ac", fixture.database.draft())
        assertEquals(0, platform.creates)
        assertEquals(0, fixture.opens.get())
    }


    fun testGlobalCallKeepsOneVisibleWindowAcrossActualActivityLifecycle() {
        fun shell(command: String) = android.os.ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand(command)).bufferedReader().use { it.readText().trim() }
        fun value(target: Any, name: String): Any? = target.javaClass.getDeclaredField(name)
            .apply { isAccessible = true }.get(target)
        val context = instrumentation.targetContext
        val packageName = context.packageName
        val oldMode = Regex("SYSTEM_ALERT_WINDOW: (allow|ignore|deny|default|foreground)")
            .find(shell("appops get $packageName SYSTEM_ALERT_WINDOW"))?.groupValues?.get(1) ?: "default"
        lateinit var floating: VoiceCallFloatingWindow
        lateinit var owner: VoiceCallPresentationOwner
        lateinit var state: MutableStateFlow<app.daiyu.android.voice.control.VoiceControlState>
        var key = 0L
        var paused = false
        var stateReady = false
        var floatingReady = false
        try {
            val hadMicrophone = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            shell("appops set $packageName SYSTEM_ALERT_WINDOW allow")
            if (!hadMicrophone) shell("pm grant $packageName android.permission.RECORD_AUDIO")
            val created = CountDownLatch(1)
            var conversation: app.daiyu.android.domain.Conversation? = null
            mainThread { fixture.controller.createVoiceCall(null) { conversation = it?.conversation; created.countDown() } }
            assertTrue("temporary call owner created", created.await(5, TimeUnit.SECONDS))
            assertNotNull(conversation)
            mainThread {
                owner = value(activity, "voiceCallPresentation") as VoiceCallPresentationOwner
                val universal = call("getUniversalVoice") as ActivityUniversalVoiceHost
                val control = value(universal, "controller")!!
                @Suppress("UNCHECKED_CAST")
                val mutable = value(control, "mutable") as MutableStateFlow<app.daiyu.android.voice.control.VoiceControlState>
                state = mutable
                stateReady = true
                field(activity, "voiceCallConversation", conversation!!)
                field(activity, "voiceCallServiceReady", true)
                state.value = app.daiyu.android.voice.control.VoiceControlState(
                    phase = app.daiyu.android.voice.control.VoiceControlPhase.LISTENING, permitId = "presentation-only")
                owner.begin(null, "presentation-only", android.os.SystemClock.elapsedRealtime(), null, "GPT")
                key = checkNotNull(owner.state).sessionKey
                call("refreshFloatingCall")
                floating = (value(activity, "floatingCallDelegate") as Lazy<*>).value as VoiceCallFloatingWindow
                floatingReady = true
            }
            awaitControl("call visible while Activity is still resumed") { floating.isShowing(key) }
            lateinit var root: android.view.View
            mainThread {
                root = value(floating, "window") as android.view.View
                assertNotSame(activity.window.decorView, root.rootView)
                assertEquals(1f, (root.layoutParams as android.view.WindowManager.LayoutParams).alpha, 0f)
                instrumentation.callActivityOnPause(activity)
                paused = true
                assertTrue("pause cannot hide the call", floating.isShowing(key))
                instrumentation.callActivityOnStop(activity)
                assertTrue("stop cannot hide the call", floating.isShowing(key))
                assertSame(root, value(floating, "window"))
                instrumentation.callActivityOnStart(activity)
                instrumentation.callActivityOnResume(activity)
                paused = false
            }
            ui.waitForIdle()
            mainThread {
                assertTrue("returning does not wait for an inline draw", floating.isShowing(key))
                assertSame(root, value(floating, "window"))
                assertEquals(key, checkNotNull(owner.state).sessionKey)
                assertEquals(1f, (root.layoutParams as android.view.WindowManager.LayoutParams).alpha, 0f)
            }
            assertEquals(0, platform.creates)
            assertEquals(0, fixture.opens.get())
        } finally {
            try { mainThread {
                if (stateReady) state.value = app.daiyu.android.voice.control.VoiceControlState()
                field(activity, "voiceCallServiceReady", false)
                call("clearVoiceCallConversation")
                if (floatingReady) floating.hide()
                if (paused) {
                    instrumentation.callActivityOnStart(activity)
                    instrumentation.callActivityOnResume(activity)
                }
            } } finally {
                // Revoking RECORD_AUDIO kills this instrumentation UID; the emulator owns this grant.
                shell("appops set $packageName SYSTEM_ALERT_WINDOW $oldMode")
            }
        }
    }
}
