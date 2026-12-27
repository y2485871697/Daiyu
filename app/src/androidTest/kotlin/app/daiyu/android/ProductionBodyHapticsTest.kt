package app.daiyu.android

import androidx.compose.ui.test.*
import app.daiyu.android.domain.ModelEvent
import app.daiyu.android.domain.haptics.*
import app.daiyu.android.haptics.*
import java.util.concurrent.CopyOnWriteArrayList

class ProductionBodyHapticsTest : WiredActivityTestCase() {
    override val requiresWindowDraw = true

    private val times = CopyOnWriteArrayList<Long>()
    private val requests = CopyOnWriteArrayList<HapticRequest>()
    private val prefs = "body-port-${System.nanoTime()}"
    private val runtimeField = ChatApplication::class.java.getDeclaredField("hapticsRuntime").apply { isAccessible = true }
    private var original: HapticsRuntime? = null
    private var recording: HapticsRuntime? = null

    override fun createFixture(): RunControlFixture {
        val context = instrumentation.targetContext
        val app = context.applicationContext as ChatApplication
        mainThread {
            original = app.hapticsRuntime
            val runtime = HapticsRuntime(LocalHapticSettingsStore(context.getSharedPreferences(prefs, 0))) {
                object : HapticPort {
                    override fun play(request: HapticRequest): HapticDelivery {
                        if (request.generation && request.kind == HapticKind.TICK) {
                            requests.add(request)
                            times.add(android.os.SystemClock.uptimeMillis())
                        }
                        return HapticDelivery.PLAYED
                    }
                    override fun cancel() = Unit
                }
            }
            recording = runtime
            runtime.installForeground(app)
            runtimeField.set(app, runtime)
        }
        // This controller owns a fresh preference namespace, not the one from
        // FirstChatModeTest. An onboarding dialog would own focus instead of Send.
        return super.createFixture().also { fixture ->
            val startup = fixture.controller.startupContext
            val visitor = ChatOnboarding(startup.getSharedPreferences(ChatOnboarding.PREFERENCES, 0)) { true }
            check(!visitor.needsMode(false))
            visitor.guideShown()
            check(startup.getSharedPreferences("release-reminders", 0).edit()
                .putBoolean("auto_check_releases", false).commit())
        }
    }

    override fun cleanupFixture() {
        try { super.cleanupFixture() } finally {
            val context = instrumentation.targetContext
            mainThread {
                original?.let { runtimeField.set(context.applicationContext, it) }
                original = null
                recording?.close()
                recording = null
            }
            context.deleteSharedPreferences(prefs)
        }
    }

    // HapticTrace is sampled; only the recording port counts actual requests.
    private inner class PaintProbe(private val label: String) : AutoCloseable {
        private val rows = java.util.ArrayDeque<String>()
        private val start = System.nanoTime()
        private var previousDraw = ""
        @Synchronized fun note(value: String) {
            if (rows.size == 128) rows.removeFirst()
            rows.addLast("${(System.nanoTime() - start) / 1_000_000L}ms $value motor=${times.size}")
        }
        private val haptics = app.daiyu.android.diagnostics.HapticTrace.observe { code, amount ->
            note("${code.name}:$amount")
        }
        private val geometry = app.daiyu.android.diagnostics.ChatGeometryTrace.observe { row ->
            when (row.optString("event")) {
                "reply_text_draw" -> {
                    val state = "source=${row.optInt("source_chars")} visible=${row.optInt("visible_chars")} " +
                        "ink=${row.optInt("ink_cursor_chars")} baseline=${row.optInt("ink_baseline_chars")} " +
                        "spent=${row.optInt("feedback_frontier")} bound=${row.optBoolean("feedback_bound")} " +
                        "detached=${row.optBoolean("detached_cursor")} painted=${row.optBoolean("has_painted_glyph")}"
                    if (state != previousDraw) { previousDraw = state; note(state) }
                }
                "reply_body_state" -> note("body=${row.optInt("body_chars")} complete=${row.optBoolean("request_complete")} " +
                    "history=${row.optBoolean("show_settled_history")} visible=${row.optBoolean("body_visible")}")
                "reply_drain_frame" -> note("drain=${row.optInt("age_ms")}ms ${row.optInt("from")}->${row.optInt("to")} " +
                    "drawn=${row.optInt("drawn")} spent=${row.optInt("spent")} filled=${row.optBoolean("filled")}")
                "reply_pending_leaf" -> note("goal=${row.optInt("goal")} offset=${row.optInt("offset")} " +
                    "candidate=${row.optInt("candidate")} native=${row.optInt("native")} selected=${row.optInt("selected")} " +
                    "paint=${row.optBoolean("paint")} height=${row.optInt("height")} available=${row.optInt("available")}")
                "reply_ink_wait" -> note("wait=${row.optString("phase")} drawn=${row.optDouble("last_drawn_chars")} " +
                    "admitted=${row.optInt("admitted_chars")} ready=${row.optBoolean("publication_ready")}")
                "background_reply_handoff" -> note("handoff=${row.optString("phase")} cursor=${row.optInt("body_cursor")}")
                else -> Unit
            }
        }
        override fun close() {
            geometry.close()
            haptics.close()
            val snapshot = synchronized(this) { rows.toList() }
            val dir = java.io.File(instrumentation.targetContext.getExternalFilesDir(null), "visual-diagnostics")
            dir.mkdirs()
            java.io.File(dir, "body-$label.json").writeText(org.json.JSONObject()
                .put("timeline", org.json.JSONArray(snapshot)).put("motor_uptime_ms", org.json.JSONArray(times))
                .put("background_requests", requests.count { it.background }).toString())
        }
    }

    fun testCompletedTransportStillTicksWhilePaintingButScrollingSettledBodyIsSilent() {
        val session = fixture.session("长段落继续逐字显示。".repeat(80) + "正文结束标记", holdSeconds = 120)
        val probe = PaintProbe("terminal")
        val automatic = ui.mainClock.autoAdvance
        try {
            setDraft("正文收尾触感")
            val send = node("chat-send")
            awaitNodeWindowFocus(send)
            send.performClick()
            ui.waitUntil(10_000) { session.entered.count == 0L }
            awaitTextSendResult(activity)
            node("chat-control").assertExists()
            // Do not drain synthetic frames while the model thread publishes
            // completion. The native window has its own independent draw clock.
            ui.mainClock.autoAdvance = false
            probe.note("release")
            session.release.countDown()
            ui.waitUntil(10_000) {
                if (fixture.controller.active != null) ui.mainClock.advanceTimeByFrame()
                fixture.controller.active == null
            }
            val before = times.size
            probe.note("transport-finished")
            try {
                ui.waitUntil(10_000) {
                    ui.mainClock.advanceTimeByFrame()
                    times.size >= before + 2
                }
            }
            catch (failure: ComposeTimeoutException) {
                throw AssertionError("Terminal ticks $before -> ${times.size}, control=${ui.onAllNodesWithTag("chat-control").fetchSemanticsNodes().size}, marker=${ui.onAllNodesWithText("正文结束标记", substring = true, useUnmergedTree = true).fetchSemanticsNodes().size}", failure)
            }
            ui.mainClock.autoAdvance = automatic
            ui.waitUntil(20_000) {
                if (!ui.mainClock.autoAdvance) ui.mainClock.advanceTimeByFrame()
                ui.onAllNodesWithTag("chat-send").fetchSemanticsNodes().size == 1
            }
            val settled = times.size
            node("chat-messages").performTouchInput { swipeDown() }
            node("chat-messages").performTouchInput { swipeUp() }
            ui.waitForIdle()
            assertEquals("Scrolling settled body must not replay generation ticks", settled, times.size)
        } finally {
            ui.mainClock.autoAdvance = automatic
            session.release.countDown()
            probe.close()
        }
    }

    fun testReplyCompletedInBackgroundResumesPaintTicksWithoutReopeningTheModel() {
        mainThread {
            val store = checkNotNull(recording).store
            assertTrue(store.write(store.read().copy(background = false)))
            assertFalse(store.read().backgroundOn)
            assertTrue(store.read().generationOn)
        }
        val session = fixture.session("后台完成后仍应继续逐字输出。".repeat(80), holdSeconds = 120)
        val states = java.util.ArrayDeque<String>()
        val handoffs = java.util.ArrayDeque<String>()
        val draws = java.util.ArrayDeque<String>()
        val haptics = java.util.concurrent.ConcurrentHashMap<app.daiyu.android.diagnostics.RuntimeDiagnostics.Code,
            java.util.concurrent.atomic.AtomicInteger>()
        val originalAutoAdvance = ui.mainClock.autoAdvance
        var resumeTicks = -1
        var resumeHaptics = emptyMap<String, Int>()
        val hapticObservation = app.daiyu.android.diagnostics.HapticTrace.observe { code, _ ->
            haptics.getOrPut(code) { java.util.concurrent.atomic.AtomicInteger() }.incrementAndGet()
        }
        val observation = app.daiyu.android.diagnostics.ChatGeometryTrace.observe { row ->
            val event = row.optString("event")
            val trace = when (event) {
                "background_reply_handoff", "reply_drain_frame", "reply_pending_leaf" -> handoffs
                "reply_text_draw" -> draws
                "reply_presentation", "reply_reveal_source", "reply_body_state" -> states
                else -> null
            }
            if (trace != null) {
                if (trace.size == (if (trace === handoffs) 32 else 48)) trace.removeFirst()
                trace.addLast(row.toString())
            }
        }
        try {
            setDraft("后台返回触感连续性")
            val send = node("chat-send")
            awaitNodeWindowFocus(send)
            send.performClick()
            ui.waitUntil(10_000) { session.entered.count == 0L }
            val emit = checkNotNull(session.sink.get())
            awaitTextSendResult(activity)
            emit(ModelEvent.TextDelta("body", "前台先显示一些文字。".repeat(20)))
            ui.waitUntil(10_000) { times.size >= 2 }
            val original = activity
            mainThread { assertTrue(original.moveTaskToBack(true)) }
            ui.waitUntil(5_000) { original.lifecycle.currentState == androidx.lifecycle.Lifecycle.State.CREATED }
            val backgroundTicks = times.size
            val cursor = app.daiyu.android.diagnostics.RuntimeDiagnostics.Code.BACKGROUND_CURSOR
            val beforeCursor = haptics[cursor]?.get() ?: 0
            emit(ModelEvent.TextDelta("body", "关闭后台振动也不暂停文字。".repeat(30)))
            ui.waitUntil(5_000) { (haptics[cursor]?.get() ?: 0) > beforeCursor }
            assertFalse("Background vibration is off, not background ink", requests.any { it.background })
            session.release.countDown()
            ui.waitUntil(10_000) { fixture.controller.active == null }
            assertEquals("Background completion must not deliver paint ticks", backgroundTicks, times.size)
            val beforeResume = times.size
            resumeTicks = beforeResume
            resumeHaptics = haptics.mapKeys { it.key.name }.mapValues { it.value.get() }
            ui.mainClock.autoAdvance = false
            mainThread {
                instrumentation.targetContext.startActivity(android.content.Intent(instrumentation.targetContext, MainActivity::class.java)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
            }
            ui.waitUntil(5_000) {
                ui.mainClock.advanceTimeByFrame()
                original.lifecycle.currentState == androidx.lifecycle.Lifecycle.State.RESUMED
            }
            ui.waitUntil(10_000) {
                ui.mainClock.advanceTimeByFrame()
                times.size >= beforeResume + 2
            }
            assertEquals("Resuming reveal must not open another request", 1, fixture.opens.get())
            ui.mainClock.autoAdvance = originalAutoAdvance
            ui.waitUntil(20_000) {
                if (!ui.mainClock.autoAdvance) ui.mainClock.advanceTimeByFrame()
                ui.onAllNodesWithTag("chat-send").fetchSemanticsNodes().size == 1
            }
            node("chat-control").assertDoesNotExist()
            val settled = times.size
            node("chat-messages").performTouchInput { swipeDown() }
            node("chat-messages").performTouchInput { swipeUp() }
            ui.waitForIdle()
            assertEquals("Settled history remains silent", settled, times.size)
        } catch (failure: Throwable) {
            mainThread {
                val directory = java.io.File(activity.getExternalFilesDir(null), "visual-diagnostics").apply { mkdirs() }
                java.io.File(directory, "background-body-${android.os.Build.VERSION.SDK_INT}.jsonl")
                    .writeText((states + handoffs + draws).joinToString("\n", postfix = "\n"))
                java.io.File(directory, "background-haptics-${android.os.Build.VERSION.SDK_INT}.json")
                    .writeText(org.json.JSONObject().put("codes", org.json.JSONObject(haptics.mapKeys { it.key.name }
                        .mapValues { it.value.get() })).put("before_resume_codes", org.json.JSONObject(resumeHaptics))
                        .put("ticks", times.size).put("before_resume_ticks", resumeTicks).toString())
            }
            throw failure
        } finally {
            session.release.countDown()
            observation.close()
            hapticObservation.close()
            ui.mainClock.autoAdvance = originalAutoAdvance
        }
    }

    fun testGrowingAnswerAfterReasoningPaintsAndTicksBeforeTransportEnds() {
        val session = fixture.session("完成", holdSeconds = 120)
        val probe = PaintProbe("workflow-stream")
        try {
            setDraft("分段说明优化策略")
            val button = node("chat-send")
            awaitNodeWindowFocus(button)
            button.performClick()
            ui.waitUntil(10_000) { session.entered.count == 0L }
            awaitTextSendResult(activity)
            val send = checkNotNull(session.sink.get())
            send(ModelEvent.ReasoningFinal("thought", "检查现有数据"))
            ui.waitUntil(10_000) { ui.onAllNodesWithTag("work-process-header").fetchSemanticsNodes().isNotEmpty() }
            val seed = java.util.concurrent.atomic.AtomicBoolean()
            val watch = app.daiyu.android.diagnostics.ChatGeometryTrace.observe { row ->
                if (row.optString("event") == "reply_body_state" && row.optInt("pending_chars") > 0) seed.set(true)
            }
            try {
                send(ModelEvent.TextDelta("body", "## 现在调整策"))
                ui.waitUntil(10_000) { seed.get() }
            } finally { watch.close() }
            val table = "| 优先级 | 接下来集中处理 | 目标 |\n| --- | --- | --- |\n" +
                "| P0 | 历史列表绘制 | 降低峰值 |\n| P1 | 会话切换 | 缩短等待 |\n"
            listOf("略\n\n" + "逐步核对新增内容。".repeat(7), table, "后续只根据实测结果调整。".repeat(5)).forEachIndexed { i, burst ->
                val marker = "核对完成第${i}段"
                val before = times.size
                send(ModelEvent.TextDelta("body", burst + "\n\n" + marker + "\n\n"))
                ui.waitUntil(15_000) { ui.onAllNodesWithText(marker, substring = true, useUnmergedTree = true)
                    .fetchSemanticsNodes().isNotEmpty() }
                ui.waitUntil(5_000) { times.size >= before + 2 }
                assertEquals(1L, session.release.count)
                probe.note("painted-$i from=$before")
            }
            val screen = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
            try {
                val dir = java.io.File(activity.getExternalFilesDir(null), "visual-diagnostics").apply { mkdirs() }
                java.io.File(dir, "workflow-stream.png").outputStream().use {
                    check(screen.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
                }
            } finally { screen.recycle() }
        } finally { session.release.countDown(); probe.close() }
    }

    fun testActualSendPaintsBodyAndDeliversGenerationTicksToMotorPort() {
        val session = fixture.session("结束", holdSeconds = 120)
        val probe = PaintProbe("burst")
        try {
            val draft = "正文触感验证"
            setDraft(draft)
            assertDraft(draft)
            val button = node("chat-send")
            awaitNodeWindowFocus(button)
            button.assertIsDisplayed().assertIsEnabled().assertContentDescriptionEquals("发送").performClick()
            try {
                ui.waitUntil(10_000) { session.entered.count == 0L }
            } catch (failure: androidx.compose.ui.test.ComposeTimeoutException) {
                val pending = fixture.controller.textSendState()
                throw AssertionError("Send clicked with matching draft and enabled button; " +
                    "ready=${fixture.controller.ready}, preparing=${pending != null}, " +
                    "receipt=${pending?.result?.javaClass?.simpleName}, active=${fixture.controller.active != null}, " +
                    "modelOpens=${fixture.opens.get()}, persistedDraftMatches=${fixture.database.draft() == draft}", failure)
            }
            // A model open is not the Activity send receipt. Otherwise the entire
            // first burst can be mounted as an already-present history baseline.
            awaitTextSendResult(activity)
            node("chat-control").assertExists()
            val send = checkNotNull(session.sink.get())
            repeat(4) { n ->
                val marker = "正文第${n}段"
                val before = times.size
                probe.note("emit-$n")
                send(ModelEvent.TextDelta("body", "\n\n" + "实验文字".repeat(16) + marker))
                try { ui.waitUntil(10_000) { ui.onAllNodesWithText(marker, substring = true, useUnmergedTree = true)
                    .fetchSemanticsNodes().isNotEmpty() } } catch (failure: androidx.compose.ui.test.ComposeTimeoutException) {
                    throw AssertionError("Missing burst $n, ticks=${times.size}, tree=${ui.onAllNodes(isRoot(), useUnmergedTree = true).printToString(maxDepth = 24)}", failure)
                }
                probe.note("marker-$n")
                try { ui.waitUntil(5_000) { times.size >= before + 2 } }
                catch (failure: androidx.compose.ui.test.ComposeTimeoutException) {
                    throw AssertionError("Burst $n reached its marker but motor ticks went from $before to ${times.size}", failure)
                }
            }
            assertTrue("Four separately painted bursts must reach the motor", times.size >= 8)
        } finally {
            session.release.countDown(); probe.close()
        }
    }
    fun testScrollingToEarlierMessagesKeepsThePaintedLiveBodyTicking() {
        val conversation = fixture.database.create("default")
        repeat(12) { index ->
            val user = app.daiyu.android.domain.Message(app.daiyu.android.domain.MessageId("older-user-$index"),
                conversation.id, app.daiyu.android.domain.RunId("older-run-$index"),
                app.daiyu.android.domain.Message.USER_ROLE,
                listOf(app.daiyu.android.domain.MessageBlock.Text("body", "older question $index")),
                app.daiyu.android.domain.RunStatus.COMPLETED)
            val answer = user.copy(id = app.daiyu.android.domain.MessageId("older-answer-$index"),
                role = app.daiyu.android.domain.Message.ASSISTANT_ROLE,
                blocks = listOf(app.daiyu.android.domain.MessageBlock.Text("body", "older answer $index")),
                status = app.daiyu.android.domain.RunStatus.RUNNING)
            fixture.database.send(user, answer)
            fixture.database.save(answer.copy(status = app.daiyu.android.domain.RunStatus.COMPLETED))
        }
        mainThread { activity.select(conversation) }
        awaitControl("history ready") { !fixture.controller.dataBusy && retainedControls(activity).messageActionsEnabled }
        val session = fixture.session(holdSeconds = 120)
        val haptics = java.util.concurrent.ConcurrentHashMap<app.daiyu.android.diagnostics.RuntimeDiagnostics.Code,
            java.util.concurrent.atomic.AtomicInteger>()
        val states = java.util.ArrayDeque<String>()
        val detached = java.util.concurrent.atomic.AtomicBoolean()
        val viewportCursor = java.util.concurrent.atomic.AtomicInteger(-1)
        val hapticObservation = app.daiyu.android.diagnostics.HapticTrace.observe { code, _ ->
            haptics.getOrPut(code) { java.util.concurrent.atomic.AtomicInteger() }.incrementAndGet()
        }
        val geometryObservation = app.daiyu.android.diagnostics.ChatGeometryTrace.observe { row ->
            if (row.optString("event") == "reply_detached_state") detached.set(row.optBoolean("detached"))
            if (row.optString("event") == "background_reply_handoff" && row.optBoolean("viewport_detached") &&
                row.optString("phase") == "release") viewportCursor.set(row.optInt("body_cursor", -1))
            if (row.optString("event") in setOf("reply_detached_state", "reply_reveal_source", "reply_body_state", "background_reply_handoff")) {
                if (states.size == 32) states.removeFirst()
                states.addLast(row.toString())
            }
        }
        try {
            setDraft("scroll during body output")
            val send = node("chat-send")
            awaitNodeWindowFocus(send); send.performClick()
            ui.waitUntil(10_000) { session.entered.count == 0L }
            val emit = checkNotNull(session.sink.get())
            emit(ModelEvent.TextDelta("body", "正文持续向前显示。".repeat(180)))
            ui.waitUntil(10_000) { times.size >= 3 }
            node("chat-messages").performTouchInput { swipeDown() }
            node("chat-messages").scrollToDescendant(hasTestTag("chat-turn:older-user-6"))
            node("chat-turn:older-user-6").assertIsDisplayed()
            ui.waitUntil(5_000) { detached.get() }
            val before = times.size
            emit(ModelEvent.TextDelta("body", "接着输出新的正文。".repeat(48)))
            try { ui.waitUntil(10_000) { times.size >= before + 3 } }
            catch (failure: androidx.compose.ui.test.ComposeTimeoutException) {
                throw AssertionError("Detached body ticks $before -> ${times.size}, " +
                    "haptics=${haptics.mapKeys { it.key.name }.mapValues { it.value.get() }}, states=$states", failure)
            }
            assertEquals(1, fixture.opens.get())
            assertNotNull(fixture.controller.active)
            node("chat-turn:older-user-6").assertIsDisplayed()
            val replyId = checkNotNull(fixture.controller.active).id.value
            node("chat-messages").scrollToDescendant(hasTestTag("chat-turn:$replyId"))
            ui.waitUntil(5_000) { viewportCursor.get() > 0 }
            assertEquals("Returning to the live row must not reopen the model", 1, fixture.opens.get())
        } finally {
            geometryObservation.close()
            hapticObservation.close()
            session.release.countDown()
        }
    }

    fun testEnabledBackgroundOutputCommitsAndUsesBackgroundMotorRequestsWithoutReopen() {
        mainThread {
            val store = checkNotNull(recording).store
            assertTrue(store.write(store.read().copy(background = true, backgroundReasoning = true)))
        }
        val session = fixture.session(holdSeconds = 120)
        try {
            setDraft("background output and feedback")
            val send = node("chat-send")
            awaitNodeWindowFocus(send); send.performClick()
            ui.waitUntil(10_000) { session.entered.count == 0L }
            val emit = checkNotNull(session.sink.get())
            awaitTextSendResult(activity)
            val codes = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
            val samples = java.util.concurrent.ConcurrentHashMap<String, String>()
            val feedback = app.daiyu.android.diagnostics.HapticTrace.observe { code, _ -> codes.add(code.name) }
            val geometry = app.daiyu.android.diagnostics.ChatGeometryTrace.observe { row ->
                val event = row.optString("event")
                when (event) {
                    "reply_text_draw", "reply_body_state", "reply_ink_wait", "reply_reveal_source", "reply_detached_state" ->
                        samples[event] = row.toString()
                }
            }
            try {
                emit(ModelEvent.TextDelta("body", "foreground prefix"))
                ui.waitUntil(10_000) { times.size >= 1 }
                assertTrue("Prefix must reach the foreground port", requests.any { !it.background })
            } catch (failure: ComposeTimeoutException) {
                throw AssertionError("Prefix ticks=${times.size}, active=${fixture.controller.active != null}, " +
                    "opens=${fixture.opens.get()}, sampled=$codes, geometry=$samples", failure)
            } finally { geometry.close(); feedback.close() }
            mainThread { assertTrue(activity.moveTaskToBack(true)) }
            ui.waitUntil(5_000) { activity.lifecycle.currentState == androidx.lifecycle.Lifecycle.State.CREATED }
            val before = requests.size
            emit(ModelEvent.TextDelta("body", "后台继续提交正文并输出振动。".repeat(8)))
            ui.waitUntil(10_000) { requests.drop(before).any { it.background } }
            assertTrue(checkNotNull(fixture.controller.active).blocks
                .filterIsInstance<app.daiyu.android.domain.MessageBlock.Text>().any { it.text.contains("后台继续提交正文") })
            assertFalse(checkNotNull(fixture.controller.runState(checkNotNull(fixture.controller.active))).pauseRequested)
            assertEquals(1, fixture.opens.get())
        } finally { session.release.countDown() }
    }

    fun testOptedInBackgroundSpendsBodyInkAndReturnDoesNotReplaySettledOutput() {
        mainThread {
            val store = checkNotNull(recording).store
            assertTrue(store.write(store.read().copy(background = true, backgroundReasoning = true)))
        }
        val session = fixture.session("后台连续输出。".repeat(160), holdSeconds = 120)
        val automatic = ui.mainClock.autoAdvance
        try {
            val draft = "后台按同一正文进度输出"
            setDraft(draft)
            val send = node("chat-send")
            awaitNodeWindowFocus(send)
            send.performClick()
            try {
                ui.waitUntil(10_000) { session.entered.count == 0L }
            } catch (timeout: ComposeTimeoutException) {
                val pending = fixture.controller.textSendState()
                val persistedDraftMatches = runCatching { fixture.database.draft() == draft }.getOrNull()
                throw AssertionError("Background haptics fixture did not enter the model after send: " +
                    "ready=${fixture.controller.ready}, preparing=${pending != null}, " +
                    "receipt=${pending?.result?.javaClass?.simpleName}, active=${fixture.controller.active != null}, " +
                    "modelOpens=${fixture.opens.get()}, persistedDraftMatches=$persistedDraftMatches", timeout)
            }
            val emit = checkNotNull(session.sink.get())
            awaitTextSendResult(activity)
            emit(ModelEvent.TextDelta("body", "前台起始。".repeat(30)))
            ui.waitUntil(10_000) { times.size >= 2 }
            val original = activity
            mainThread { assertTrue(original.moveTaskToBack(true)) }
            ui.waitUntil(5_000) { original.lifecycle.currentState == androidx.lifecycle.Lifecycle.State.CREATED }
            val before = requests.count { it.background }
            emit(ModelEvent.TextDelta("body", "后台仍有正文继续推进。".repeat(60)))
            ui.waitUntil(10_000) { requests.count { it.background } >= before + 4 }
            session.release.countDown()
            ui.waitUntil(10_000) { fixture.controller.active == null }
            val terminal = requests.count { it.background }
            ui.waitUntil(10_000) { requests.count { it.background } >= terminal + 2 }
            ui.mainClock.autoAdvance = false
            mainThread {
                instrumentation.targetContext.startActivity(android.content.Intent(instrumentation.targetContext, MainActivity::class.java)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
            }
            ui.waitUntil(5_000) {
                ui.mainClock.advanceTimeByFrame()
                var focused = false
                controlMain {
                    focused = original.lifecycle.currentState == androidx.lifecycle.Lifecycle.State.RESUMED &&
                        original.window.decorView.hasWindowFocus()
                }
                focused
            }
            ui.mainClock.autoAdvance = automatic
            node("chat-send").assertIsDisplayed()
            assertEquals(1, fixture.opens.get())
            assertTrue(requests.any { it.background })
            node("chat-control").assertDoesNotExist()
            val settled = times.size
            node("chat-messages").performTouchInput { swipeDown() }
            node("chat-messages").performTouchInput { swipeUp() }
            ui.waitForIdle()
            assertEquals("Returning or scrolling cannot replay spent background ink", settled, times.size)
        } finally { session.release.countDown(); ui.mainClock.autoAdvance = automatic }
    }

}
