package app.daiyu.android

import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.os.Build
import android.os.Debug
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.test.InstrumentationTestCase
import android.view.*
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.test.platform.graphics.HardwareRendererCompat
import app.daiyu.android.domain.*
import app.daiyu.android.domain.runtime.ExecutionPhase
import app.daiyu.android.domain.runtime.RunCheckpoint
import app.daiyu.android.storage.*
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/** Isolated cloud experiment: actual chat gestures and frame clock, synthetic
 * storage envelopes with real BLOB comparisons in a private in-memory SQLite
 * table. Not a controller benchmark, not a phone trace or a formal gate. */
@Suppress("DEPRECATION")
@OptIn(ExperimentalComposeUiApi::class)
class CheckpointScrollPressureTest : InstrumentationTestCase() {
    private val heap = Runtime.getRuntime()
    private fun used() = heap.totalMemory() - heap.freeMemory()
    private val fields = listOf("bytes-allocated", "gc-count", "gc-time", "blocking-gc-count", "blocking-gc-time")
    private fun sample() = JSONObject().put("used", used()).apply {
        for (field in fields) Debug.getRuntimeStat("art.gc.$field")?.toLongOrNull()?.takeIf { it >= 0 }?.let { put(field, it) }
    }

    // Two equal live payloads occupy 11.25 MiB of a 16 MiB lease. Update one;
    // keep the other alive. The two immutable strings fit the ordinary fragment cache.
    private class Exercise(private val db: SQLiteDatabase) {
        private val history = JSONArray().put("x".repeat(2_900_000)).put("y".repeat(2_900_000))
        private val cache = RuntimeCheckpointReuse()
        private val writer = CheckpointJsonWriter(checkpointBuffers = cache)
        private val limit = RunCheckpointCodec.MAX_BYTES - RunCheckpointCodec.RECOVERY_RESERVE
        private val message = Message(MessageId("a"), ConversationId("c"), RunId("r"), "assistant", emptyList(), RunStatus.RUNNING)
        private var prior = RunCheckpoint(message, emptyList(), ExecutionPhase.BOUNDARY, owner = "synthetic", revision = 1)
        private fun tree(n: Int) = JSONObject().put("history", history).put("message", "增量🙂".repeat(n)).put("revision", n)
        private val reference = writer.writeCheckpointUtf8(tree(12), limit, true)
        private val other = writer.writeCheckpointUtf8(tree(1), limit, true)
        private val rowSize = 5760 * 1024
        private val proof = db.compileStatement("SELECT CAST(data AS BLOB)=? FROM probe WHERE slot=1")
        private val update = db.compileStatement("UPDATE probe SET data=CAST(? AS TEXT) WHERE slot=1")
        init {
            check(reference.size == rowSize && other.size == rowSize)
            val second = message.copy(id = MessageId("b"), conversationId = ConversationId("d"), runId = RunId("s"))
            cache.committed(prior.copy(message = second), "p", other)
            val bytes = writer.writeCheckpointUtf8(tree(0), limit, true)
            cache.committed(prior, "p", bytes)
            update.bindBlob(1, bytes)
            check(update.executeUpdateDelete() == 1)
            update.clearBindings()
        }
        private fun matches(bytes: ByteArray): Boolean {
            proof.bindBlob(1, bytes)
            return try { proof.simpleQueryForLong() == 1L } finally { proof.clearBindings() }
        }
        fun write(n: Int, staged: Boolean): Int {
            val next = prior.copy(revision = prior.revision + 1)
            val previous = checkNotNull(cache.appendCandidate(next, "p"))
            val out = if (staged) writer.stageAppend(tree(n), limit, previous)
                else CheckpointPayload(writer.writeCheckpointUtf8(tree(n), limit, true))
            val stamp = RuntimeCheckpointStamp.of(prior, "p")
            val bytes: ByteArray
            db.beginTransaction()
            try {
                val facts = checkNotNull(cache.preservation(stamp, matches(previous)))
                facts.preserve(next)
                bytes = out.finish(cache, stamp to facts)
                check(out.reusedWitness == staged && (bytes === previous) == staged && bytes.size == rowSize)
                update.bindBlob(1, bytes)
                try { check(update.executeUpdateDelete() == 1) } finally { update.clearBindings() }
                check(matches(bytes))
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
            cache.committed(next, "p", bytes)
            prior = next
            check(cache.expectedPayload("b") === other)
            return if (staged) 0 else bytes.size
        }
        fun confirm() = check(cache.expectedPayload("a").contentEquals(reference))
        fun close() { update.close(); proof.close(); cache.clear(); writer.clear() }
    }

    // Deliver gestures only to the test activity's own placed chat list. Sample
    // list travel separately from FrameMetrics; event time is not frame start.
    private class Drag(val view: View, val x: Float, val y: Float, val travel: Float,
        val position: () -> Float) : Choreographer.FrameCallback {
        var active = false
        var events = 0
        var rejected = 0
        var stationary = 0
        var advances = 0
        private var last = 0f
        var min = 0f
        var max = 0f
        private var down = 0L
        private var error: Throwable? = null
        private var at = 0f
        private fun send(action: Int): Boolean {
            check(view.isAttachedToWindow && view.hasWindowFocus())
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, at, 0)
                .apply { source = InputDevice.SOURCE_TOUCHSCREEN }
            return try { view.dispatchTouchEvent(event) } finally { event.recycle() }
        }
        fun start() {
            min = position(); max = min; last = min
            down = SystemClock.uptimeMillis(); at = y
            check(send(MotionEvent.ACTION_DOWN)) { "chat drag not admitted" }
            active = true
            Choreographer.getInstance().postFrameCallback(this)
        }
        override fun doFrame(frameTimeNanos: Long) {
            if (!active) return
            try {
                val t = ((SystemClock.uptimeMillis() - down) % 1200L).toFloat()
                val next = y + travel * (1f - kotlin.math.abs(t - 600f) / 600f)
                // At the turnaround two callbacks can select the same point. Do not
                // replay a rejected sample. Keep the admission check on DOWN and
                // independently require real list movement in every whole window.
                if (next == at) stationary++ else {
                    at = next
                    if (!send(MotionEvent.ACTION_MOVE)) rejected++
                    events++
                }
                val p = position(); min = minOf(min, p); max = maxOf(max, p)
                if (p != last) advances++
                last = p
                Choreographer.getInstance().postFrameCallback(this)
            } catch (failure: Throwable) { error = failure }
        }
        fun stop() {
            active = false
            Choreographer.getInstance().removeFrameCallback(this)
            send(MotionEvent.ACTION_CANCEL)
            error?.let { throw it }
        }
    }
    private fun findList(v: View): Drag? {
        if (v is ViewRootForTest && v.isAttachedToWindow && v.isShown && v.hasWindowFocus()) {
            for (n in v.semanticsOwner.getAllSemanticsNodes(mergingEnabled = false)) {
                if (n.config.getOrNull(SemanticsProperties.TestTag) != "chat-messages" || !n.layoutInfo.isPlaced ||
                    !n.layoutInfo.coordinates.isAttached) continue
                val axis = n.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) ?: continue
                val r = n.boundsInRoot
                if (r.height > 200f && r.width > 100f && axis.maxValue() > 0f)
                    return Drag(v, r.center.x, r.top + r.height * .26f, r.height * .47f) { axis.value() }
            }
        }
        if (v is ViewGroup) for (i in 0 until v.childCount) findList(v.getChildAt(i))?.let { return it }
        return null
    }

    private fun experiment(host: MainActivity, writer: Exercise) {
        val output = File(checkNotNull(host.getExternalFilesDir(null)), "visual-diagnostics/checkpoint-scroll")
        check(output.mkdirs() || output.isDirectory)
        val frames = mutableListOf<LongArray>()
        val windows = JSONArray()
        val cap = heap.maxMemory()
        val worker = HandlerThread("checkpoint-scroll-frames").apply { start() }
        val listener = Window.OnFrameMetricsAvailableListener { _, f, drops ->
            if (frames.size < 20000) frames += longArrayOf(f.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP),
                f.getMetric(FrameMetrics.TOTAL_DURATION), f.getMetric(FrameMetrics.FIRST_DRAW_FRAME), drops.toLong(),
                f.getMetric(FrameMetrics.UNKNOWN_DELAY_DURATION), f.getMetric(FrameMetrics.LAYOUT_MEASURE_DURATION),
                f.getMetric(FrameMetrics.DRAW_DURATION))
        }
        val ballast = ArrayList<ByteArray>()
        val report = JSONObject().put("api", Build.VERSION.SDK_INT).put("pid", android.os.Process.myPid())
            .put("max", cap).put("windows", windows).put("zone", java.util.TimeZone.getDefault().id)
        var attached = false
        try {
            awaitControl("visible chat list") { findList(host.window.decorView) != null }
            Thread.sleep(500)
            controlMain { host.window.addOnFrameMetricsAvailableListener(listener, Handler(worker.looper)); attached = true }
            // Reserve headroom. No explicit GC within or between measured windows;
            // same ballast survives the full counterbalanced run. No device configuration changes.
            val slab = 128 * 1024
            val target = cap - maxOf(64L * 1024 * 1024, cap / 7)
            repeat(22) { ordinal ->
                if (ordinal == 2) {
                    System.gc(); Thread.sleep(400)
                    val count = ((target - used()).coerceAtLeast(0L) / slab).toInt()
                    repeat(count) { if (used() < target) ballast += ByteArray(slab) }
                    report.put("ballast", ballast.size.toLong() * slab)
                    Thread.sleep(300)
                }
                val staged = (ordinal % 2 == 1) != (ordinal / 2 % 2 == 1)
                lateinit var drag: Drag
                controlMain { drag = checkNotNull(findList(host.window.decorView)); drag.start() }
                val row = JSONObject().put("i", ordinal).put("staged", staged).put("before", sample())
                val starts = JSONArray(); val ends = JSONArray()
                val from = System.nanoTime()
                row.put("from", from).put("wall_ms", System.currentTimeMillis())
                var total = 0L
                try {
                    repeat(12) { k ->
                        val wait = from + k * 200_000_000L - System.nanoTime()
                        if (wait > 0) java.util.concurrent.TimeUnit.NANOSECONDS.sleep(wait)
                        starts.put(System.nanoTime())
                        total += writer.write(k + 1, staged)
                        ends.put(System.nanoTime())
                    }
                    val rest = from + 2_400_000_000L - System.nanoTime()
                    if (rest > 0) java.util.concurrent.TimeUnit.NANOSECONDS.sleep(rest)
                    row.put("until", System.nanoTime()).put("after", sample()).put("new_full", total)
                        .put("starts", starts).put("ends", ends)
                } finally { controlMain { drag.stop() } }
                writer.confirm()
                windows.put(row.put("moves", drag.events).put("range", (drag.max - drag.min).toDouble())
                    .put("stationary", drag.stationary).put("rejected", drag.rejected).put("changes", drag.advances))
                Thread.sleep(300)
            }
            check(ballast.isNotEmpty() && ballast.all { it.size == slab && it[0].toInt() == 0 })
        } finally {
            ballast.clear()
            if (attached) controlMain { host.window.removeOnFrameMetricsAvailableListener(listener) }
            worker.quitSafely(); worker.join(5000)
            check(!worker.isAlive)
            File(output, "windows.json").writeText(report.toString())
            File(output, "frames.tsv").bufferedWriter().use { out ->
                out.write("vsync_ns\ttotal_ns\tfirst\tdrops\tdelay_ns\tlayout_ns\tdraw_ns\n")
                frames.forEach { out.write(it.joinToString("\t") + "\n") }
            }
        }
        check(frames.isNotEmpty() && frames.size < 20000)
        check(windows.length() == 22)
        repeat(windows.length()) {
            val w = windows.getJSONObject(it)
            check(w.getInt("moves") - w.getInt("rejected") >= 4 && w.getInt("changes") >= 2 && w.getDouble("range") > 0) {
                "insufficient chat scroll in window $it"
            }
        }
    }

    fun testPairedCheckpointScroll() {
        val context = instrumentation.targetContext
        val app = context.applicationContext as ChatApplication
        val enabled = HardwareRendererCompat.isDrawingEnabled()
        val existing = linkedSetOf<MainActivity>()
        controlMain {
            val monitor = androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
            androidx.test.runner.lifecycle.Stage.values().filter { it != androidx.test.runner.lifecycle.Stage.DESTROYED }
                .forEach { existing.addAll(monitor.getActivitiesInStage(it).filterIsInstance<MainActivity>()) }
            existing.forEach { it.finish() }
        }
        awaitControl("previous hosts finished") { existing.all { it.isDestroyed } }
        RunControlFixture(context, beforeController = { db, prefs ->
            val c = db.create("default")
            repeat(20) { n ->
                val q = Message(MessageId("q$n"), c.id, RunId("r$n"), "user",
                    listOf(MessageBlock.Text("q", "合成问题 $n")), RunStatus.COMPLETED)
                val a = q.copy(id = MessageId("a$n"), role = "assistant", status = RunStatus.RUNNING,
                    blocks = listOf(MessageBlock.Text("a", "**第 $n 段**\n" + "滚动时核对后台快照的内存开销。".repeat(10))))
                db.send(q, a); db.save(a.copy(status = RunStatus.COMPLETED))
            }
            check(prefs.edit().putString("selected", c.id.value).commit())
        }).use { fixture ->
            awaitControl("fixture ready") { fixture.controller.ready }
            // The host reads onboarding from the controller's isolated context. Model
            // a returning visitor here, without changing app-wide running-mode settings.
            val startup = fixture.controller.startupContext
            val visitor = ChatOnboarding(startup.getSharedPreferences(ChatOnboarding.PREFERENCES, 0)) { true }
            check(!visitor.needsMode(false))
            visitor.guideShown()
            check(!ChatOnboarding(startup).needsGuide && !ChatOnboarding(startup).needsMode(false))
            check(startup.getSharedPreferences("release-reminders", 0).edit()
                .putBoolean("auto_check_releases", false).commit())
            val original = app.controller
            var host: MainActivity? = null
            try {
                if (!enabled) HardwareRendererCompat.setDrawingEnabled(true)
                controlMain { app.controller = fixture.controller }
                val activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
                host = activity
                SQLiteDatabase.create(null as SQLiteDatabase.CursorFactory?).use { db ->
                    db.execSQL("CREATE TABLE probe(slot INTEGER PRIMARY KEY, data TEXT NOT NULL)")
                    db.execSQL("INSERT INTO probe VALUES(1,'')")
                    val writer = Exercise(db)
                    try { experiment(activity, writer) } finally { writer.close() }
                }
            } finally {
                try {
                    controlMain { host?.finish() }
                    awaitControl("pressure host destroyed") { host?.isDestroyed != false }
                } finally {
                    controlMain { app.controller = original }
                    if (!enabled) HardwareRendererCompat.setDrawingEnabled(false)
                }
            }
        }
    }
}
