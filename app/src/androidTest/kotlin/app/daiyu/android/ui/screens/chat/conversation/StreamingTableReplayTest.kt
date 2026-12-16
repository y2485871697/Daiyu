package app.daiyu.android.ui.screens.chat.conversation

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.test.InstrumentationTestCase
import android.view.InputDevice
import android.view.MotionEvent
import android.view.PixelCopy
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import androidx.test.platform.graphics.HardwareRendererCompat
import app.daiyu.android.MainActivity
import app.daiyu.android.MarkdownBlock
import app.daiyu.android.MarkdownParser
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.diagnostics.ChatGeometryTrace
import app.daiyu.android.domain.RunStatus
import app.daiyu.android.ui.app.AgentAppTheme
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONObject

/** Real window clock. No test frame pumping, invalidate, force-scroll or synthetic paint receipt. */
@Suppress("DEPRECATION")
class StreamingTableReplayTest : InstrumentationTestCase() {
    fun testSingleTableUntouched() = replay(false, Mode.STILL)
    fun testSingleTableStayAway() = replay(false, Mode.AWAY)
    fun testSingleTableReturn() = replay(false, Mode.RETURN)
    fun testTwoTablesUntouched() = replay(true, Mode.STILL)
    fun testTwoTablesReturn() = replay(true, Mode.RETURN)

    private enum class Mode { STILL, AWAY, RETURN }

    // Synthetic list and three-column tables. Match raw and visible UTF-16 budgets separately.
    private fun sample(long: Boolean): String {
        val raw = if (long) 2261 else 501
        val visible = if (long) 1499 else 392
        val sentence = "观察记录和事后转述应当分开核对。下面按时间排列材料，表中每一行只代表一种说法。"
        val base = buildString {
            append("**坠机与外星人传闻**\n\n")
            append("1. 目击记录：先区分原始描述和后来的解释。\n2. 公开资料：对照不同版本，保留没有结论的部分。\n\n")
            repeat(if (long) 2 else 1) { section ->
                append(sentence.repeat(if (long) 4 else 1)).append("\n\n")
                append("| 事件 | 当时的说法 | 资料说明 |\n|---|---|---|\n")
                repeat(if (long) 14 else 4) { row ->
                    val topic = listOf("残骸", "气球", "目击", "遗骸")[row % 4]
                    val item = if (long) "**$topic${section * 14 + row + 1}**" else topic
                    val gap = if (long) "  " else " "
                    append("|$gap$item$gap|${gap}有关不明物体的转述$gap|${gap}尚缺可核对的记录$gap|\n")
                }
                append("\n")
            }
            append("**小结**：")
        }
        fun display(s: String) = markdownBlocksDisplayText(MarkdownParser.parse(s)).length
        val body = base + sentence.repeat(40).take(visible - display(base) - 3) + "。完。"
        val result = body.replaceFirst("|---|", "|---" + "-".repeat(raw - body.length) + "|")
        check(result.length == raw && display(result) == visible)
        check(MarkdownParser.parse(result).filterIsInstance<MarkdownBlock.Table>().map { it.header.size } ==
            if (long) listOf(3, 3) else listOf(3))
        return result
    }

    private fun main(action: () -> Unit) {
        var error: Throwable? = null
        instrumentation.runOnMainSync { try { action() } catch (t: Throwable) { error = t } }
        error?.let { throw it }
    }

    private fun replay(long: Boolean, mode: Mode) {
        val text = sample(long)
        val seed = text.indexOf("\n")
        val context = instrumentation.targetContext
        val folder = File(checkNotNull(context.getExternalFilesDir(null)), "visual-diagnostics/table-replay/$name")
        check(folder.mkdirs() || folder.isDirectory)
        val worker = HandlerThread("table-window-copy").apply { start() }
        val writer = Handler(worker.looper)
        val enabled = HardwareRendererCompat.isDrawingEnabled()
        val events = StringBuffer()
        val ready = CountDownLatch(1)
        val region = Rect()
        val turn = mutableStateOf(ChatTurnUi.Assistant("answer", finalText = text.take(seed),
            status = RunStatus.RUNNING, isStreaming = true))
        val control = ReplyPresentationControl(turn.value.listKey, initiallyLive = true)
        val playback = ReplyPlayback(control, runtimePaused = false)
        val history = List(10) { ChatTurnUi.User("history-$it", "资料整理示例 $it") }
        val request = ChatScrollRequest(1)
        var start = SystemClock.uptimeMillis()
        fun now() = SystemClock.uptimeMillis() - start
        var follows = false
        var left = false
        var acceptedDowns = 0
        var extraSwipes = 0
        var tailState = ""
        var landedAt: Long? = null
        var presses = 0
        var tables = 0
        var lastInk = -1
        var lastPaint = -1
        var lastLimit = -1
        var detached = false
        var lastDrawAt = -100_000L
        fun record(row: JSONObject) {
            val event = row.optString("event")
            when (event) {
                "chat_tail_follow_press" -> presses++
                "chat_tail_follow_draw" -> {
                    val next = row.optBoolean("follow")
                    if (!next && presses > 0) left = true
                    val state = listOf(next, row.optBoolean("outer_can_scroll"), row.optBoolean("inner_at_end"),
                        row.optBoolean("tail_clipped_below"), row.optBoolean("dragging")).joinToString()
                    follows = next
                    // A press or a follow flag alone is not a return. Observe the actual final row.
                    val landed = next && row.optString("status") == "COMPLETED" && row.optBoolean("visible") &&
                        !row.optBoolean("outer_can_scroll", true) && row.optBoolean("inner_at_end") &&
                        !row.optBoolean("tail_clipped_below", true) && !row.optBoolean("dragging", true)
                    landedAt = if (landed) landedAt ?: now() else null
                    if (state == tailState) return
                    tailState = state
                }
                "reply_detached_state" -> {
                    follows = row.optBoolean("follow")
                    detached = row.optBoolean("detached")
                    if (detached && !follows) left = true
                }
                "reply_text_draw" -> {
                    if (row.optString("lane") != "body") return
                    tables = maxOf(tables, row.optInt("table_count"))
                    lastInk = row.optInt("ink_cursor_chars", -1)
                    lastPaint = row.optInt("feedback_frontier", -1)
                    lastLimit = row.optInt("visible_chars", -1)
                    if (now() - lastDrawAt < 100 && !row.optBoolean("source_drawn")) return
                    lastDrawAt = now()
                }
                "reply_reveal_source", "reply_running_body", "reply_terminal_body", "reply_ink_wait", "reply_reveal_draw_wait",
                "reply_body_blocked", "background_reply_handoff", "chat_tail_scroll_transfer" -> Unit
                else -> return
            }
            events.append("${now()}\t$row\n")
        }
        var host: MainActivity? = null
        val lease = ChatGeometryTrace.observe(::record)
        try {
            if (!enabled) HardwareRendererCompat.setDrawingEnabled(true)
            val activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            host = activity
            lateinit var view: ComposeView
            main {
                view = ComposeView(activity)
                activity.setContentView(view)
                view.setContent {
                    AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                        Box(Modifier.fillMaxSize()) {
                            ChatPageHost("table-replay", Modifier.size(370.dp, 656.dp)) { _, report ->
                                ChatConversationLayers(Modifier.fillMaxSize().onGloballyPositioned {
                                    val area = it.boundsInWindow()
                                    region.set(area.left.toInt(), area.top.toInt(), area.right.toInt(), area.bottom.toInt())
                                }, messages = { inset ->
                                    ChatMessageList(history + turn.value, ChatScreenActions(), scrollRequest = request,
                                        composerBottomInset = inset, replyPlayback = playback,
                                        onPresentationReady = { if (it) ready.countDown(); report(it) })
                                }, composer = { Box(Modifier.fillMaxWidth().height(96.dp)) })
                            }
                        }
                    }
                }
            }
            check(ready.await(12, TimeUnit.SECONDS)) { "No initial presentation" }
            val before = if (long) 7800 else 4200
            val end = if (long) 6146 else 5247
            val actions = mutableListOf<Pair<Int, () -> Unit>>()
            fun at(ms: Int, block: () -> Unit) { actions += ms to block }
            // Observed long-answer landmarks; earlier chunks and the short-answer transport are interpolated.
            val points = if (long) listOf(-before to seed, -281 to 1990, -4 to 2019, 475 to 2072,
                1385 to 2139, 2364 to 2183, 3293 to 2228, 3925 to 2261)
            else listOf(-before to seed, 0 to 277, 5094 to 501)
            points.zipWithNext().forEach { (a, b) ->
                for (time in a.first until b.first step 125) {
                    val size = a.second + (b.second - a.second) * (time - a.first) / (b.first - a.first)
                    at(time) { turn.value = turn.value.copy(finalText = text.take(size)) }
                }
            }
            at(points.last().first) { turn.value = turn.value.copy(finalText = text, isStreaming = long) }
            at(end) { turn.value = turn.value.copy(status = RunStatus.COMPLETED, isStreaming = false) }
            var terminal = false
            var fingerDown = false
            fun swipe(time: Int, duration: Int, from: Float, to: Float, extra: Boolean = false) {
                var send = true
                val steps = maxOf(4, duration / 16)
                for (i in 0..steps) at(time + duration * i / steps) {
                    if (i == 0 && extra) {
                        send = !follows
                        if (send) extraSwipes++
                    }
                    if (!send) return@at
                    // A slow emulator can deliver several move events in one millisecond. Keep
                    // the gesture's own clock (never in the future), and log actual delivery too.
                    val down = start + time
                    val stamp = minOf(SystemClock.uptimeMillis(), down + duration * i / steps)
                    val action = when (i) {
                        0 -> MotionEvent.ACTION_DOWN
                        steps -> MotionEvent.ACTION_UP
                        else -> MotionEvent.ACTION_MOVE
                    }
                    val y = from + (to - from) * i / steps
                    val point = IntArray(2).also { view.getLocationInWindow(it) }
                    val touch = MotionEvent.obtain(down, stamp, action, region.exactCenterX() - point[0],
                        region.top - point[1] + y * region.height(), 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
                    val accepted = try { view.dispatchTouchEvent(touch) } finally { touch.recycle() }
                    fingerDown = i != steps
                    if (i == 0) {
                        if (accepted) acceptedDowns++
                        events.append("${now()}\tinput-down planned=$time extra=$extra accepted=$accepted follow=$follows\n")
                    }
                }
            }
            if (mode != Mode.STILL) {
                if (long) {
                    swipe(0, 68, .40f, .40f)
                    swipe(755, 528, .30f, .54f)
                    swipe(1704, 57, .70f, .10f)
                } else {
                    swipe(0, 206, .27f, .53f)
                    if (mode == Mode.RETURN) swipe(7106, 56, .70f, .10f)
                }
            }
            // Keep the original gesture-only window distinct from the additional control.
            // The historical amount scrolled is unknown; one upward swipe may not reach the tail.
            val boundary = if (long) 8500 else 9900
            if (mode == Mode.RETURN) {
                at(boundary) {
                    events.append("${now()}\toriginal-end follow=$follows landed=${landedAt != null} receipt=$terminal\n")
                }
                repeat(14) { swipe(boundary + 250 + it * 900, 290, .76f, .06f, extra = true) }
            }
            fun picture() {
                val time = now()
                val crop = Rect(region).apply { bottom -= height() / 6 }
                if (crop.isEmpty) return
                val image = Bitmap.createBitmap(288, 288 * crop.height() / crop.width(), Bitmap.Config.ARGB_8888)
                PixelCopy.request(activity.window, crop, image, { result ->
                    if (result == PixelCopy.SUCCESS) File(folder, "$time.png").outputStream().use {
                        image.compress(Bitmap.CompressFormat.PNG, 100, it)
                    } else events.append("$time\tcopy-error=$result\n")
                    image.recycle()
                }, writer)
            }
            val samples = StringBuilder("ms\tsource\tstatus\tcursor\tlimit\tink\tpaint\ttables\tfollow\tdetached\tpending\treceipt\tpresses\tcontrols\tlanded\n")
            var released = false
            var cursor = 0L
            fun observe() {
                val current = turn.value
                cursor = control.diagnosticBodyProgress().second
                terminal = control.hasTerminalDrawReceipt(current)
                val pending = control.pending(current)
                val controls = control.needsComposerControls(current)
                released = current.status == RunStatus.COMPLETED && !pending && !controls
                samples.appendLine(listOf(now(), current.finalText.length, current.status, cursor, lastLimit, lastInk,
                    lastPaint, tables, follows, !follows && detached, pending, terminal, presses, controls,
                    landedAt != null).joinToString("\t"))
            }
            for (time in -before..(end + 20000) step 150) at(time) { observe() }
            for (time in -before..(end + 20000) step 600) at(time) { picture() }
            val scheduled = actions.sortedBy { it.first }
            start = SystemClock.uptimeMillis() + before
            lastDrawAt = -100_000L
            events.append("begin\t$start\n")
            for ((time, action) in scheduled) {
                SystemClock.sleep((time - now()).coerceAtLeast(0L))
                main(action)
                if (time > end + 4600 && when (mode) {
                    Mode.STILL -> terminal
                    Mode.AWAY -> cursor == 392L && released
                    Mode.RETURN -> time > boundary && released && follows && !fingerDown &&
                        landedAt?.let { now() - it >= 3000 } == true
                }) break
            }
            main { observe(); picture() }
            File(folder, "progress.tsv").writeText(samples.toString())
            val state = "$name cursor=$cursor tables=$tables tracePresses=$presses accepted=$acceptedDowns " +
                "additional=$extraSwipes left=$left follow=$follows receipt=$terminal released=$released landed=$landedAt"
            android.util.Log.i("TableReplay", state)
            assertEquals(state, if (long) 2 else 1, tables)
            // The geometry trace is rate limited. Count actual accepted down events separately.
            val planned = when (mode) { Mode.STILL -> 0; Mode.AWAY -> 1; Mode.RETURN -> if (long) 3 else 2 }
            assertEquals(state, planned + extraSwipes, acceptedDowns)
            assertEquals(state, if (long) 1499L else 392L, cursor)
            if (mode != Mode.STILL) assertTrue(state, left)
            assertTrue(state, released)
            when (mode) {
                Mode.STILL -> { assertTrue(state, follows); assertTrue(state, terminal) }
                Mode.AWAY -> assertFalse(state, follows)
                Mode.RETURN -> {
                    // An already settled background reply must not manufacture a foreground receipt.
                    // Require the real tail geometry and released controls, and retain the window
                    // frames for direct comparison with the untouched case on this same device.
                    assertTrue(state, follows)
                    assertNotNull(state, landedAt)
                }
            }
        } finally {
            lease.close()
            main { host?.finish() }
            worker.quitSafely()
            worker.join(3000)
            File(folder, "events.tsv").writeText(events.toString())
            if (!enabled) HardwareRendererCompat.setDrawingEnabled(false)
        }
    }
}
