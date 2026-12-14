package app.daiyu.android

import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import androidx.compose.ui.test.*
import app.daiyu.android.diagnostics.ChatGeometryTrace
import app.daiyu.android.diagnostics.HapticTrace
import app.daiyu.android.domain.MessageBlock
import app.daiyu.android.domain.ModelEvent
import app.daiyu.android.domain.ModelSession
import app.daiyu.android.domain.ToolOutput
import app.daiyu.android.domain.ToolCallId
import app.daiyu.android.domain.ToolInvocation
import app.daiyu.android.domain.haptics.*
import app.daiyu.android.haptics.HapticsRuntime
import app.daiyu.android.haptics.LocalHapticSettingsStore
import app.daiyu.android.ui.haptics.TouchHaptics
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Real chat UI and haptic engine with a controlled model stream and a recording motor port. */
class SidebarReplyHapticsDiagnosticTest : WiredActivityTestCase() {
    override val requiresWindowDraw = true
    private val events = ConcurrentLinkedQueue<JSONObject>()
    private val prefs = "sidebar-reply-port-${System.nanoTime()}"
    private var original: HapticsRuntime? = null
    private var recording: HapticsRuntime? = null
    private var touchRegistration: AutoCloseable? = null
    private val toolOpens = AtomicInteger()
    private val toolRounds = ToolRounds()

    private class ToolRounds : ModelSession {
        class Round(val emit: (ModelEvent) -> Unit, val outputs: List<ToolOutput>) {
            val returnToRunner = CountDownLatch(1)
        }
        val entered = LinkedBlockingQueue<Round>()
        @Volatile private var current: Round? = null
        @Volatile private var cancelled = false

        override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
            val round = Round(sink, outputs)
            current = round
            entered.add(round)
            if (!cancelled) check(round.returnToRunner.await(120, TimeUnit.SECONDS))
        }

        override fun cancel() {
            cancelled = true
            current?.returnToRunner?.countDown()
        }
    }
    private val runtimeField = ChatApplication::class.java.getDeclaredField("hapticsRuntime").apply { isAccessible = true }
    private val sidebarState = MainActivity::class.java.getDeclaredMethod("getSidebarVisible").apply { isAccessible = true }

    private fun event(kind: String, vararg fields: Pair<String, Any>) {
        events.add(JSONObject().put("uptime_ms", SystemClock.uptimeMillis()).put("kind", kind).apply {
            fields.forEach { (key, value) -> put(key, value) }
        })
    }

    override fun createFixture(): RunControlFixture {
        val app = instrumentation.targetContext.applicationContext as ChatApplication
        mainThread {
            original = app.hapticsRuntime
            val runtime = HapticsRuntime(LocalHapticSettingsStore(app.getSharedPreferences(prefs, 0))) {
                object : HapticPort {
                    override fun play(request: HapticRequest): HapticDelivery {
                        event("motor", "generation" to request.generation, "background" to request.background,
                            "effect" to request.kind.name)
                        return HapticDelivery.PLAYED
                    }
                    override fun cancel() = event("motor_cancel")
                }
            }
            recording = runtime
            runtime.installForeground(app)
            runtimeField.set(app, runtime)
            touchRegistration = TouchHaptics.install(runtime)
        }
        return if (name == "testFreshToolCardsBeforeAndAfterDrawerCloseWithoutBodyTicks") {
            RunControlFixture(instrumentation.targetContext, modelFactory = {
                CatalogFixturePort { toolOpens.incrementAndGet(); toolRounds }
            })
        } else super.createFixture()
    }

    override fun cleanupFixture() {
        try { super.cleanupFixture() } finally {
            val app = instrumentation.targetContext.applicationContext as ChatApplication
            mainThread {
                touchRegistration?.close(); touchRegistration = null
                original?.let { runtimeField.set(app, it); TouchHaptics.install(it) }
                original = null
                recording?.close(); recording = null
            }
            app.deleteSharedPreferences(prefs)
        }
    }

    private fun drawer(open: Boolean) {
        event("drawer_action", "open" to open)
        if (open) {
            ui.onNodeWithContentDescription("打开侧边栏").assertIsDisplayed().performTouchInput { click() }
            node("conversation-drawer").assertIsDisplayed()
        } else {
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        }
        awaitControl("drawer host flag becomes $open") { sidebarState.invoke(activity) == open }
        ui.waitForIdle()
        event("drawer_settled", "open" to open)
    }

    fun testLongReasoningAndTwoThousandCharacterReplyAcrossDrawerToggles() {
        val session = fixture.session(text = "", holdSeconds = 120)
        val haptics = HapticTrace.observe { code, amount -> event("haptic", "code" to code.name, "amount" to amount) }
        val geometry = ChatGeometryTrace.observe { row ->
            when (row.optString("event")) {
                "reply_text_draw" -> event("draw", "lane" to row.optString("lane"),
                    "visible_chars" to row.optInt("visible_chars", -1), "source_chars" to row.optInt("source_chars", -1),
                    "ink_cursor_chars" to row.optDouble("ink_cursor_chars", -1.0),
                    "has_painted_glyph" to row.optBoolean("has_painted_glyph"),
                    "source_drawn" to row.optBoolean("source_drawn"))
                "reply_body_state" -> event("body_state", "visible" to row.optBoolean("body_visible"),
                    "reasoning_ready" to row.optBoolean("reasoning_ready"),
                    "body_chars" to row.optInt("body_chars"), "pending_chars" to row.optInt("pending_chars"))
                "background_reply_handoff" -> event("handoff", "stage" to row.optString("phase"),
                    "background" to row.optBoolean("background"), "viewport_detached" to row.optBoolean("viewport_detached"),
                    "body_cursor" to row.optInt("body_cursor", -1), "reasoning_cursor" to row.optInt("reasoning_cursor", -1))
            }
        }
        val passage = "山脚下的气象站亮起一盏灯。林小满打开木窗，看见云从山脊落下来。她把观测本翻到新的一页，等雨打在屋檐上。\n\n"
        fun generationTicks() = events.count { it.optString("kind") == "motor" && it.optBoolean("generation") }
        val body = passage.repeat(60).take(2_000)
        val reasoning = "先安排来信的线索，再考虑人物如何在结尾回应。".repeat(32)
        try {
            setDraft("长思考后写两千字故事")
            val send = node("chat-send")
            awaitNodeWindowFocus(send)
            send.performClick()
            ui.waitUntil(10_000) { session.entered.count == 0L }
            val emit = checkNotNull(session.sink.get())
            event("phase", "name" to "reasoning_chat")
            emit(ModelEvent.ReasoningDelta("think", reasoning.take(160), cumulative = true))
            // Leave the transport in reasoning, with no answer delta at all.
            awaitControl("reasoning is flowing before the drawer opens") {
                val message = fixture.controller.active
                val items = message?.reportedReasoning.orEmpty() +
                    message?.historySegments.orEmpty().flatMap { it.reportedReasoning }
                items.any { it.text.startsWith(reasoning.take(20)) }
            }
            SystemClock.sleep(2_000)
            drawer(true)
            val beforeReasoning = generationTicks()
            event("phase", "name" to "reasoning_drawer_no_body")
            for (end in listOf(320, 480, reasoning.length)) {
                emit(ModelEvent.ReasoningDelta("think", reasoning.take(end), cumulative = true))
                SystemClock.sleep(1_500)
            }
            mainThread {
                assertNotNull(fixture.controller.active)
                assertTrue(checkNotNull(fixture.controller.active).blocks.filterIsInstance<MessageBlock.Text>().none { it.text.isNotEmpty() })
            }
            assertEquals("Covered reasoning deltas must not drive the motor", beforeReasoning, generationTicks())
            drawer(false)
            emit(ModelEvent.ReasoningFinal("think", reasoning))
            fun sendPart(index: Int, phase: String) {
                event("phase", "name" to phase)
                val end = 500 * (index + 1)
                event("body_input", "total_chars" to end)
                emit(ModelEvent.TextDelta("body", body.substring(index * 500, end)))
                awaitControl("body transport reaches $end chars") {
                    fixture.controller.active?.blocks?.filterIsInstance<MessageBlock.Text>()
                        ?.any { it.itemId == "body" && it.text.length == end } == true
                }
            }
            sendPart(0, "body_chat")
            ui.waitUntil(18_000) {
                events.any {
                    it.optString("kind") == "draw" && it.optString("lane") == "body" &&
                        it.optBoolean("has_painted_glyph")
                }
            }
            drawer(true)
            val beforeBody = generationTicks()
            sendPart(1, "body_drawer")
            SystemClock.sleep(1_750)
            assertEquals("Covered answer deltas must not drive the motor", beforeBody, generationTicks())
            drawer(false)
            sendPart(2, "body_first_close")
            ui.waitUntil(18_000) { generationTicks() > beforeBody }
            SystemClock.sleep(2_500)
            event("phase", "name" to "body_second_open")
            drawer(true)
            SystemClock.sleep(500)
            drawer(false)
            sendPart(3, "body_second_close")
            SystemClock.sleep(2_000)
            assertEquals("Drawer transitions must keep the original model request", 1, fixture.opens.get())
            event("phase", "name" to "transport_complete")
            session.release.countDown()
            awaitControl("transport completed") { fixture.controller.active == null }
        } finally {
            session.release.countDown()
            geometry.close()
            haptics.close()
            writeTrace("sidebar-reply-haptics")
        }
    }

    fun testFreshToolCardsBeforeAndAfterDrawerCloseWithoutBodyTicks() {
        val haptics = HapticTrace.observe { code, amount -> event("haptic", "code" to code.name, "amount" to amount) }
        try {
            setDraft("工具卡片触感检查")
            val send = node("chat-send")
            awaitNodeWindowFocus(send)
            send.performClick()
            fun nextRound(): ToolRounds.Round = requireNotNull(toolRounds.entered.poll(15, TimeUnit.SECONDS)) {
                "No model round arrived after the previous tool dispatch"
            }
            var round = nextRound()
            fun freshCard(id: String): Boolean {
                event("phase", "name" to id)
                val call = ToolInvocation(ToolCallId(id), "wait_seconds", """{"seconds":3}""")
                round.emit(ModelEvent.ToolReady(call))
                // A received tool event is intentionally hidden until dispatch. Return to the
                // production runner so its local wait actually starts, without emitting prose.
                round.returnToRunner.countDown()
                val header = ui.onNodeWithTag("tool-step-header:$id", useUnmergedTree = true)
                val displayed = try {
                    ui.waitUntil(8_000) { header.isDisplayed() }
                    true
                } catch (_: ComposeTimeoutException) { false }
                event("tool_header", "id" to id, "displayed" to displayed)
                round = nextRound()
                event("tool_receipt", "id" to id, "output_count" to round.outputs.size)
                return displayed
            }
            val before = freshCard("tool_before_drawer")
            drawer(true)
            drawer(false)
            val after = freshCard("tool_after_first_close")
            drawer(true)
            drawer(false)
            val again = freshCard("tool_after_second_close")
            assertTrue("All three comparison headers must be visible ($before/$after/$again)", before && after && again)
            assertEquals("Drawer transitions must keep the original model session", 1, toolOpens.get())
        } finally {
            haptics.close()
            try { fixture.controller.stop() } finally {
                toolRounds.cancel()
                writeTrace("sidebar-tool-card-haptics")
            }
        }
    }

    private fun writeTrace(stem: String) {
        val snapshot = events.toList()
        val dir = File(instrumentation.targetContext.getExternalFilesDir(null), "visual-diagnostics").apply { mkdirs() }
        File(dir, "$stem-${Build.VERSION.SDK_INT}.jsonl")
            .writeText(snapshot.joinToString("\n", postfix = "\n"))
        var phase = "setup"
        val counts = linkedMapOf<String, MutableMap<String, Int>>()
        for (row in snapshot) {
            val kind = row.optString("kind")
            if (kind == "phase") { phase = row.getString("name"); continue }
            if (kind == "drawer_action") phase = "${phase}:drawer_${row.getBoolean("open")}"
            val label = when (kind) {
                "motor" -> when {
                    !row.getBoolean("generation") -> "touch_${row.getString("effect")}"
                    row.getBoolean("background") -> "background_${row.getString("effect")}"
                    else -> "foreground_${row.getString("effect")}"
                }
                "draw" -> "draw_${row.getString("lane")}"
                "haptic" -> row.getString("code")
                else -> kind
            }
            val bucket = counts.getOrPut(phase) { linkedMapOf() }
            bucket[label] = (bucket[label] ?: 0) + 1
        }
        counts.forEach { (name, count) -> Log.i("DaiyuSidebarHaptics", "$stem $name $count") }
    }
}
