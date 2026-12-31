package app.daiyu.android

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.os.Build
import android.os.Debug
import android.test.InstrumentationTestCase
import android.util.Base64
import androidx.test.platform.app.InstrumentationRegistry
import app.daiyu.android.context.ContextService
import app.daiyu.android.diagnostics.CheckpointPressure
import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.domain.*
import app.daiyu.android.domain.runtime.ReplyAdmissionGate
import app.daiyu.android.storage.ConversationDatabase
import app.daiyu.android.ui.screens.chat.conversation.ShortTableTrial
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Random
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONObject

/** Disposable Release only. Real database, controller and chat window; no external provider or tool. */
@Suppress("DEPRECATION")
class StorageSessionPressureTest : InstrumentationTestCase() {
    private fun <T> main(action: () -> T) = syntheticMain(instrumentation, action)
    private fun until(label: String, ready: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45)
        while (!ready()) { check(System.nanoTime() < deadline) { label }; Thread.sleep(25) }
    }

    private fun receipt(message: Message, n: Int): Message {
        val random = Random(n.toLong())
        val pixels = IntArray(600 * 560) { random.nextInt() or -0x1000000 }
        val png = Bitmap.createBitmap(pixels, 600, 560, Bitmap.Config.ARGB_8888)
        val output = ByteArrayOutputStream()
        try { check(png.compress(Bitmap.CompressFormat.PNG, 100, output)) } finally { png.recycle() }
        check(output.size() >= 1_000_000)
        val args = "{\"operation\":\"screenshot\"}"
        val result = JSONObject().put("observation_id", "synthetic-$n").put("width", 600).put("height", 560)
            .put("mime_type", "image/png").put("data_base64", Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP)).toString()
        val call = "screen-$n"
        val blocks = listOf(MessageBlock.Tool(ToolInvocation(ToolCallId(call), "screen", args), result))
        val protocol = listOf(JSONObject().put("type", "function_call").put("call_id", call).put("name", "screen")
            .put("arguments", args).toString(), JSONObject().put("type", "function_call_output").put("call_id", call)
            .put("output", result).toString())
        return message.copy(blocks = blocks, protocolItems = protocol,
            historySegments = listOf(MessageHistorySegment(message.id, message.role, blocks, protocol)))
    }

    private var rich = false
    private var expanded = false
    private fun seed(database: ConversationDatabase, lane: Int, dir: File, timelineOnly: Boolean = false,
        resend: Boolean = false, extraRows: Int = 0): Conversation {
        val c = database.create("default")
        val files = if (rich) RichReplayData.files(dir, lane) else null
        val db = database.writableDatabase
        db.beginTransaction()
        try {
            if (resend) SendHistoryPressure.seed(db, c)
            repeat(56) { i ->
                val key = "$lane-$i"
                val user = Message(MessageId("q-$key"), c.id, RunId("r-$key"), Message.USER_ROLE,
                    listOf(MessageBlock.Text("q", "数据库回放 $key")), RunStatus.COMPLETED)
                val text = "**记录 $key**\n\n|键|值|\n|---|---|\n|序号|$i|\n\n```kt\nval n = $i\n```\n\n".repeat(6)
                val answer = user.copy(id = MessageId("a-$key"), role = Message.ASSISTANT_ROLE,
                    blocks = listOf(MessageBlock.Text("a", text)))
                val row = if (i in 49..54) receipt(answer, lane * 6 + i - 49)
                    else if (files != null) RichReplayData.answer(answer, lane, i, files, expanded, extraRows) else answer
                db.insertOrThrow("messages", null, ContextService.messageValues(user))
                db.insertOrThrow("messages", null, ContextService.messageValues(
                    if (expanded) ExpandedWorkflowData.augment(row, lane, i) else row))
            }
            if (expanded) ExpandedBoundaries.seed(db, c, lane, archived = !timelineOnly)
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        return c
    }

    private fun start(f: PerformanceFixture, c: Conversation, model: ControlledPerformanceModel,
        lane: Int, privateProbe: Boolean = false,
        onSessionCreated: (ControlledPerformanceModel.Session) -> Unit = {}): ControlledPerformanceModel.Session {
        val prompt = "数据库并发 $lane"
        f.database.draft(c.id, prompt)
        val session = if (rich) model.enqueue(RichReplayData.stream(lane)) else model.enqueue()
        onSessionCreated(session)
        val ticket = ChatController.TextSendTicket()
        val done = CountDownLatch(1)
        var accepted = false
        val observation = if (privateProbe) RuntimeDiagnostics.checkpointPressure?.sendWindow else null
        main {
            check(f.controller.sendText(c, lane + 1L, 1, prompt, ticket) {
                observation?.let { window -> window.callbackUs = window.elapsedUs() }
                f.controller.acknowledgeTextSend(ticket)
                accepted = it is ChatController.TextSendResult.Accepted
                done.countDown()
            }) { "busy_$lane" }
        }
        if (privateProbe) {
            val signalled = done.await(45, TimeUnit.SECONDS)
            android.util.Log.i("DyPrivate", "send_callback=${if (signalled) 1 else 0}")
            android.util.Log.i("DyPrivate", "accepted=${if (accepted) 1 else 0}")
            if (signalled && !accepted) {
                // Never log the error string, which can contain private user input.
                val category = when (f.controller.problem) {
                    null -> 0
                    "会话未绑定助手，请选择助手", "会话助手不存在，请重新选择", "助手配置或记忆读取失败" -> 1
                    "请先配置并选择可用提供商", "请在模型设置里配置Responses地址、模型与密钥" -> 2
                    "未核对当前生成模型或输入方式，请在聊天框重新确认参数。未发送。" -> 3
                    else -> 4
                }
                android.util.Log.i("DyPrivate", "reject_category=$category")
            }
            check(signalled && accepted)
            val streamed = session.entered.await(45, TimeUnit.SECONDS)
            android.util.Log.i("DyPrivate", "opened_defs=${session.definitions}")
            android.util.Log.i("DyPrivate", "streamed=${if (streamed) 1 else 0}")
            android.util.Log.i("DyPrivate", "image_verified=${if (session.imagePlanVerified) 1 else 0}")
            check(streamed)
        } else {
            check(done.await(45, TimeUnit.SECONDS) && accepted) { "send_failed_$lane" }
            check(session.entered.await(45, TimeUnit.SECONDS)) { "stream_missing_$lane" }
        }
        sample("catalog_$lane", session.definitions)
        return session
    }

    private fun sample(stage: String, count: Int) {
        val rt = Runtime.getRuntime()
        val committed = rt.totalMemory()
        val used = committed - rt.freeMemory()
        val row = JSONObject().put("stage", stage).put("count", count).put("ns", System.nanoTime())
            .put("used", used).put("committed", committed).put("cap", rt.maxMemory())
            .put("native_allocated", Debug.getNativeHeapAllocatedSize())
        for (key in listOf("gc-count", "blocking-gc-count", "bytes-allocated", "bytes-freed", "gc-time", "blocking-gc-time")) {
            row.put(key, Debug.getRuntimeStat("art.gc.$key")?.toLongOrNull())
        }
        RuntimeDiagnostics.checkpointPressure?.let { pressure ->
            pressure.appendTo(row)
            if (stage == "begin" || stage == "switch" || stage == "end") {
                row.put("checkpoint_costs", pressure.replayCosts())
                    .put("checkpoint_buffers", org.json.JSONArray(pressure.bufferSnapshot().toList()))
                    .put("checkpoint_writes_us", org.json.JSONArray(pressure.writeIntervals().toList()))
                    .put("checkpoint_checks", org.json.JSONArray(pressure.comparisonSnapshot().toList()))
                    .put("runtime_row_reads", org.json.JSONArray(pressure.runtimeReadSnapshot().toList()))
                    .put("runtime_row_detail", org.json.JSONArray(pressure.runtimeDetailSnapshot().toList()))
            }
        }
        android.util.Log.i("DaiyuDbReplay", row.toString())
    }

    fun testParallelStorageSessions() {
        val target = instrumentation.targetContext
        check(target.packageName == "app.daiyu.android.synthetic" && instrumentation.context.packageName == "${target.packageName}.test")
        check(Build.VERSION.SDK_INT >= 29 && target.applicationInfo.isProfileableByShell)
        check(target.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0)
        val args = InstrumentationRegistry.getArguments()
        // Explicit storage-only mode for lab devices that do not permit an Activity.
        // Never switch modes after a launch failure, and never count it as a frame sample.
        val storageOnly = (args.getString("dbStorageOnly") ?: "false").toBooleanStrict()
        val motion = (args.getString("dbMotion") ?: "false").toBooleanStrict()
        require(!motion || !storageOnly)
        rich = (args.getString("dbRich") ?: "false").toBooleanStrict()
        val workflow = (args.getString("dbWorkflow") ?: "false").toBooleanStrict()
        require(!workflow || (rich && motion && !storageOnly))
        val lanes = checkNotNull(args.getString("dbSessions")).toInt()
        require(lanes in setOf(5, 10, 15, 20))
        expanded = (args.getString("dbExpanded") ?: "false").toBooleanStrict()
        require(!expanded || workflow)
        val sendPressure = (args.getString("dbSendPressure") ?: "false").toBooleanStrict()
        require(!sendPressure || expanded)
        if (workflow) WorkflowReplay.verifyFixture(expanded)
        val seconds = (args.getString("dbSeconds") ?: "120").toInt()
        require(seconds in 120..1800)
        val plan = MixedVisitPlan.select(args.getString("dbVisitProfile"), lanes, sendPressure, seconds)
        val frameWork = (args.getString("dbFrameWork") ?: "false").toBooleanStrict()
        // The bounded extra buffer is for fault isolation, never a private replay
        // or an acceptance heap measurement.
        require(!frameWork || (rich && motion && lanes == 5 && seconds == 120 && plan == null &&
            workflow && !expanded && !sendPressure && args.getString("dbArchiveLoad") == null &&
            args.getString("privateChatDigest") == null))
        val handset = args.getString("privateHandsetStage")
        if (handset != null) require(handset == "once_v1" && args.getString("privateChatDigest") != null)
        val isolation = args.getString("privateIsolation")?.let { name ->
            require(handset == null && args.getString("privateChatDigest") != null && plan == null &&
                args.getString("privateEditOnly") == null && args.getString("privateSweep") == null)
            IsolationLoad.entries.single { it.argument == name }
        }
        val strategy = args.getString("privateShortTable")
        require(strategy == null || (isolation == IsolationLoad.ONE && (strategy == "row" || strategy == "band")))
        args.getString("privateChatDigest")?.let { hash ->
            check(args.getString("privateChatLocalOnly") == "true" && args.getString("dbArchiveLoad") == null)
            check(expanded && workflow && rich && motion && !storageOnly && sendPressure && lanes == 20 && seconds == 120)
            val single = args.getString("privateSweep")
            require(single == null || (single == "once20_v1" && plan == null && args.getString("privateEditOnly") == null))
            if (handset != null) HandsetHistoryInput.stage(instrumentation, hash)
            val trial = strategy?.let { ShortTableTrial(bands = it == "band") }
            if (trial != null) main { trial.enter() }
            try {
                runPrivate(PrivateChatReplay(hash), plan, single != null, isolation)
                if (trial != null) {
                    trial.verify()
                    android.util.Log.i("DyPrivate", "table_arm=${if (trial.bands) 1 else 0} " +
                        "table_row_windows=${trial.rows} table_band_windows=${trial.groups}")
                }
            } finally {
                if (trial != null) main { trial.leave() }
            }
            return
        }
        require(args.getString("privateSweep") == null)
        val archiveLoad = args.getString("dbArchiveLoad")
        require(archiveLoad == null || archiveLoad == "roundtrip206_v1" && plan != null)
        val visitHeap = org.json.JSONArray()
        val application = target.applicationContext as ChatApplication
        val original = main { application.controller }
        val id = UUID.randomUUID().toString()
        val model = ControlledPerformanceModel(workflow, expanded)
        val previous = RuntimeDiagnostics.enabled
        fun launch() = instrumentation.startActivitySync(Intent(target, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        fun finish(screen: MainActivity) {
            main { screen.finish() }
            until("activity_destroy") { main { screen.isDestroyed } }
        }
        var screen: MainActivity? = if (storageOnly) null else launch()
        var fixture: PerformanceFixture? = null
        try {
            until("original_ready") { main { original.ready } }
            val f = PerformanceFixture(target, id, diagnosticsEnabled = true, controlledModel = model).also { fixture = it }
            if (rich && motion) {
                // Replay a returning visitor. Never select a running mode or change device permissions.
                val history = f.context.getSharedPreferences(ChatOnboarding.PREFERENCES, 0)
                val visitor = ChatOnboarding(history) { true }
                check(!visitor.needsMode(false))
                visitor.guideShown()
                check(!ChatOnboarding(f.context).needsGuide)
                check(f.context.getSharedPreferences("release-reminders", 0).edit()
                    .putBoolean("auto_check_releases", false).commit())
            }
            val controller = f.controller
            until("controller_ready") { main { controller.ready } }
            check(main { controller.problem == null })
            sample(if (storageOnly) "storage_setup" else "setup", lanes)
            val archive = if (archiveLoad == null) null else ArchiveRoundTrip(f.database)
            val conversations = List(lanes) { lane ->
                seed(f.database, lane, f.context.filesDir, extraRows = plan?.extraRows(lane) ?: 0)
                    .also { sample("seed", lane + 1) }
            }
            // A separate, idle timeline lets the real compression sequence run with all owners
            // still streaming. Never pre-open the measured panes or warm their first draw.
            val timeline = if (expanded) seed(f.database, lanes, f.context.filesDir, timelineOnly = true) else null
            val resend = if (sendPressure) seed(f.database, lanes + 1, f.context.filesDir, resend = true) else null
            val sendEvidence = JSONObject()
            val traceDrain = rich && motion && !expanded && !sendPressure
            // The same sampler and whole-run peak as resend. Never start a second
            // thread for visit lows; these are samples, not a post-GC live set.
            val liveHeap = if (sendPressure || rich && motion)
                SendHistoryPressure.HeapInterval(trackCollections = rich && motion && !sendPressure) else null
            var extra: Pair<Message, ControlledPerformanceModel.Session>? = null
            val boundaryRows = org.json.JSONArray()
            screen?.let(::finish); screen = null
            main { application.controller = controller }
            val activity = if (storageOnly) null else launch().also { screen = it }
            if (rich && motion) {
                val host = checkNotNull(activity)
                // In-process MotionEvents do not signal user activity to the system. This flag
                // lasts only for this foreground test window; it cannot unlock or acquire focus.
                main { host.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
                until("rich_window_not_ready") { main {
                    !host.isFinishing && host.window.decorView.isAttachedToWindow && host.hasWindowFocus()
                } }
                // A zero duration scale can close a card without one intermediate frame.
                // Inspect the actual test process, never override the animation clock.
                check(main { android.animation.ValueAnimator.areAnimatorsEnabled() }) { "replay_animators_disabled" }
                sample("window_ready", lanes)
            }
            val frames = activity?.let { SyntheticFrameCollector(instrumentation, it.window) }
            var replay: ComplexMotionReplay? = null
            var probe: WorkflowPaintProbe? = null
            val sessions = ArrayList<ControlledPerformanceModel.Session>()
            val owners = ArrayList<Message>()
            val flow = org.json.JSONArray()
            fun markFlow(point: String) {
                if (plan != null && workflow) ReplayFlowWindow.capture(flow, point, sessions)
            }
            val rates = linkedSetOf<Float>()
            val lifetime = if (liveHeap != null && motion) ReplayHistoryLifetime() else null
            if (lifetime != null) controller.replayHistoryObserver = lifetime::observe
            try {
                // Attach before the first synthetic send: enqueue starts the model immediately,
                // so attaching after the lane loop can miss the only preparing/typing window.
                if (workflow) probe = main { WorkflowPaintProbe(conversations, sessions, expanded) }
                liveHeap?.start()
                frames?.scenario("db_admission")
                conversations.forEachIndexed { lane, c ->
                    start(f, c, model, lane, onSessionCreated = { sessions.add(it) })
                    owners.add(checkNotNull(controller.activeFor(c.id)))
                    sample("entered", sessions.size)
                }
                val expected = owners.map { Triple(it.conversationId, it.id, it.runId) }.toSet()
                check(expected.size == lanes && controller.activeRunOwners() == expected)
                val initial = sessions.map { it.emitted.get() }
                val pressure = checkNotNull(RuntimeDiagnostics.checkpointPressure)
                fun admissions() = JSONObject().also { pressure.appendTo(it) }.getLong("cp_admitted_total")
                val baseline = admissions()
                val before = frames?.frameCount ?: 0
                frames?.scenario("db_switch")
                if (workflow) sample(if (expanded) "workflow_expanded_v1" else "workflow_v2", lanes)
                val motionRun = if (motion) ComplexMotionReplay(checkNotNull(activity), instrumentation,
                    checkNotNull(frames), rich, probe, expanded, collectFrameWork = frameWork) else null
                replay = motionRun
                if (rich) sample("rich_v1", lanes)
                markFlow("entered")
                sample("begin", lanes)
                lifetime?.sample("entered")
                // Use the asynchronous pane loader rather than the synchronous fixture shortcut.
                val select = if (storageOnly) null else MainActivity::class.java.getDeclaredMethod("selectPaneConversation", String::class.java)
                    .apply { isAccessible = true }
                val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds.toLong())
                var switches = 0
                while (if (plan != null) switches < plan.order.size else System.nanoTime() < end || switches < lanes) {
                    val lane = plan?.order?.get(switches) ?: (switches % lanes)
                    val c = conversations[lane]
                    liveHeap?.beginVisit()
                    if (motionRun != null && activity != null) {
                        rates.add(main { activity.window.decorView.display.refreshRate })
                        if (archive == null) motionRun.cycle(c, switches, lane) else {
                            archive.start(switches)
                            try { motionRun.cycle(c, switches, lane) } finally { archive.join() }
                        }
                        check(main { controller.preferences.getString("selected", null) == c.id.value })
                    } else if (activity == null) {
                        val window = f.database.displayMessages(c.id)
                        check(window.rows.last().second.id == owners[lane].id)
                        Thread.sleep(1000)
                    } else {
                        rates.add(main { checkNotNull(select).invoke(activity, c.id.value); activity.window.decorView.display.refreshRate })
                        Thread.sleep(1000)
                        until("selection_missing") { main { controller.preferences.getString("selected", null) == c.id.value } }
                    }
                    check(controller.activeRunOwners() == expected && sessions.all { it.drained.count > 0 }) { "lost_session" }
                    if (liveHeap != null) {
                        val stats = liveHeap.endVisit(switches, lane)
                        if (plan != null) visitHeap.put(stats)
                        android.util.Log.i("DaiyuDbReplay", stats.toString())
                    }
                    sample(if (storageOnly) "read" else "switch", ++switches)
                }
                if (plan != null) {
                    check(System.nanoTime() >= end) { "mixed_duration_short" }
                    plan.verify(checkNotNull(probe).rows, checkNotNull(motionRun).popupRows, visitHeap)
                }
                archive?.panes(checkNotNull(motionRun)) {
                    check(controller.activeRunOwners() == expected && sessions.all { it.drained.count > 0 })
                }
                if (timeline != null) {
                    checkNotNull(frames).scenario("db_compression")
                    boundaryRows.put(ExpandedBoundaries.replay(instrumentation, checkNotNull(activity), controller,
                        f.database, timeline, lanes))
                    check(controller.activeRunOwners() == expected && sessions.all { it.drained.count > 0 })
                }
                sample("end", switches)
                lifetime?.sample("switched")
                check(sessions.indices.all { sessions[it].emitted.get() > initial[it] })
                check(RuntimeDiagnostics.checkpointPressure === pressure && admissions() > baseline)
                if (frames != null) check(frames.frameCount > before && frames.overflow == 0L)
                // This phase starts only after the original full-lane assertions. Replace one
                // stream after the switch; never count a 21st owner as a 20-lane sample.
                if (resend != null) {
                    val motionDriver = checkNotNull(motionRun)
                    val paint = checkNotNull(probe)
                    motionDriver.switchPane(resend, switches, resend = true)
                    check(main { motionDriver.resendFocused(resend) }) { "resend_window_not_drawn" }
                    check(controller.activeRunOwners() == expected)
                    markFlow("before_stop")
                    main { check(controller.stop(owners.last())) }
                    val remaining = owners.dropLast(1).map { Triple(it.conversationId, it.id, it.runId) }.toSet()
                    until("resend_slot_not_drained") {
                        controller.activeRunOwners() == remaining && sessions.last().drained.count == 0L
                    }
                    markFlow("drained")
                    main { paint.armResend(lanes) { motionDriver.resendFocused(resend) } }
                    checkNotNull(frames).scenario("db_resend")
                    sendEvidence.put("lanes", lanes).put("prior_active", remaining.size)
                    lifetime?.sample("before")
                    val replacement = SendHistoryPressure.measure(pressure, sendEvidence) {
                        start(f, resend, model, lanes)
                    }
                    val owner = checkNotNull(controller.activeFor(resend.id))
                    extra = owner to replacement
                    val running = remaining + Triple(resend.id, owner.id, owner.runId)
                    check(controller.activeRunOwners() == running && running.size == lanes)
                    markFlow("replaced")
                    sample("resend_entered", lanes)
                    val post = SendHistoryPressure.HeapInterval()
                    post.start()
                    try { Thread.sleep(15_000L) } finally { post.end(sendEvidence, "post") }
                    check(controller.activeRunOwners() == running)
                    sendEvidence.put("stage", "resend_paint").put("ink", main { paint.resendInk })
                        .put("archive_seen", replacement.archiveSeen).put("retained", running.size)
                    android.util.Log.i("DaiyuDbReplay", sendEvidence.toString())
                    markFlow("after_resend")
                    sample("resend_end", lanes)
                    lifetime?.sample("after")
                }
            } finally {
                controller.replayHistoryObserver = null
                try { liveHeap?.end(sendEvidence, "live") } finally {
                    try { probe?.let { main { it.close() } } } finally { replay?.close(); frames?.close() }
                }
                if (liveHeap != null) android.util.Log.i("DaiyuDbReplay", JSONObject()
                    .put("stage", "live_heap").put("used", sendEvidence.getLong("live_peak"))
                    .put("count", sendEvidence.getInt("live_samples")).toString())
                if (liveHeap != null) sample("before_report", lanes)
                frames?.write(File(checkNotNull(target.getExternalFilesDir("db-replay")), "$id.jsonl"),
                    JSONObject().put("lanes", lanes).put("rates", org.json.JSONArray(rates.toList()))
                        .put("workflow", workflow).put("workflow_paint", probe?.rows).put("expanded", expanded)
                        .put("send_pressure", sendPressure).put("resend", sendEvidence).put("drain_trace", traceDrain)
                        .put("original_flow", flow).put("archive_load", archiveLoad)
                        .put("boundaries", boundaryRows).put("popups", replay?.popupRows)
                        .put("rich", rich).put("motion", replay?.intervals)
                        .put("slow_frame_work", replay?.frameWorkEvidence())
                        .put("visit_plan", plan?.evidence()?.put("heap", visitHeap))
                        .put("deltas", org.json.JSONArray(sessions.map { it.emitted.get() })), emptyList())
            }
            if (liveHeap != null) sample("after_report", lanes)
            markFlow("before_drain")
            val stop = extra?.let { owners.dropLast(1) + it.first } ?: owners
            // Separate from live/frame evidence. No waits between individual stops or reads.
            val drain = if (traceDrain)
                ReplayDrainTrace(checkNotNull(RuntimeDiagnostics.checkpointPressure)) else null
            try {
                stop.forEach { owner -> main { check(controller.stop(owner)) } }
                drain?.boundary("stop_requests")
                until("stop_drain") { controller.activeRunOwners().isEmpty() && sessions.all { it.drained.count == 0L } &&
                    (extra?.second?.drained?.count ?: 0L) == 0L }
                if (liveHeap != null) sample("owners_drained", lanes)
                lifetime?.sample("drained")
                drain?.boundary("drain_wait")
                (owners + listOfNotNull(extra?.first)).forEach { owner ->
                    val saved = f.database.messages(owner.conversationId, limit = 1).last().second
                    check(saved.id == owner.id && saved.runId == owner.runId && saved.status == RunStatus.STOPPED)
                    drain?.row()
                }
                markFlow("final")
                sample("persisted", owners.size)
                drain?.boundary("persist_read")
            } finally { drain?.close() }
            if (flow.length() > 0) {
                // The frame file closes before stop/drain. Preserve the final two
                // snapshots separately in bounded log rows, never by reopening it.
                for (i in (flow.length() - 2).coerceAtLeast(0) until flow.length()) {
                    val record = flow.getJSONObject(i)
                    android.util.Log.i("DaiyuDbReplay", record.put("stage", "original_flow").toString())
                }
            }
            if (workflow) sessions.forEachIndexed { lane, session ->
                val stream = checkNotNull(session.stream)
                android.util.Log.i("DaiyuDbReplay", JSONObject().put("stage", "workflow_source").put("lane", lane)
                    .put("ready", stream.terminalReady.get()).put("dispatch", stream.dispatched.get())
                    .put("produced", stream.produced.get()).put("verified", stream.completed.get()).toString())
            }
            check(frames == null || frames.overflow == 0L && frames.droppedReports == 0L) { "frame_collection_incomplete" }
            if (resend != null) {
                SendHistoryPressure.verifyPrefix(f.database.writableDatabase, resend)
                SendHistoryPressure.verifyRevision(resend)
                SendHistoryPressure.verifySizing()
                ProjectedHistoryCheck.verify()
                RuntimeRowCheck.verify()
                SendHistoryPressure.verifySendProof(f.database, resend)
                check(sendEvidence.getInt("verified_rows") > 0) { "send_proof_missing" }
                sample("resend_originals_verified", SendHistoryPressure.PREFIX)
                check(sendEvidence.getInt("reads") == 1 && sendEvidence.getInt("rows") == SendHistoryPressure.PREFIX + 114 &&
                    sendEvidence.getBoolean("archive_seen")) { "resend_history_not_proven" }
                check(sendEvidence.getInt("ink") > 0) { "resend_ink_not_drawn" }
                check(sendEvidence.getLong("used") <= 350L * 1024 * 1024) { "resend_heap_over_budget" }
                check(sendEvidence.getInt("post_samples") > 2 && sendEvidence.getInt("live_samples") > 2)
                if (plan != null) check((0 until visitHeap.length()).all {
                    visitHeap.getJSONObject(it).getLong("max_bytes") <= 350L * 1024 * 1024
                }) { "live_heap_over_budget" }
                check(maxOf(sendEvidence.getLong("live_peak"), sendEvidence.getLong("post_peak")) <= 350L * 1024 * 1024) {
                    "live_heap_over_budget"
                }
            }
            replay?.verify()
            probe?.verify(plan)
        } finally {
            try { fixture?.stopController() } finally {
                model.close()
                screen?.let(::finish)
                main { application.controller = original }
                try { fixture?.close() } finally { RuntimeDiagnostics.enabled = previous }
                if (rich && motion) sample("fixture_closed", lanes)
            }
        }
    }
    // Supplement only: no seed(), no archive substitution, no synthetic acceptance artifact.
    private fun runPrivate(input: PrivateChatReplay, plan: MixedVisitPlan?, singleSweep: Boolean,
        isolation: IsolationLoad?) {
        val target = instrumentation.targetContext
        val app = target.applicationContext as ChatApplication
        val original = main { app.controller }
        val saved = RuntimeDiagnostics.enabled
        val model = ControlledPerformanceModel(true, true)
        var fixture: PerformanceFixture? = null
        var host: MainActivity? = null
        var phase = "startup"
        fun log(value: String) { android.util.Log.i("DyPrivate", value) }
        try {
            until("original_ready") { main { original.ready } }
            phase = "import"
            val f = PerformanceFixture(target, UUID.randomUUID().toString(), diagnosticsEnabled = true,
                controlledModel = model, privateHistory = input).also { fixture = it }
            val ctl = f.controller
            phase = "ready"
            until("controller_ready") { main { ctl.ready } }
            check(main { ctl.problem == null })
            val history = f.context.getSharedPreferences(ChatOnboarding.PREFERENCES, 0)
            // Mirror the returning-visitor fixture, including its legacy-mode marker.
            // guideShown() alone still leaves the first-mode dialog owning focus.
            val visitor = ChatOnboarding(history) { true }
            check(!visitor.needsMode(false))
            visitor.guideShown()
            val startup = ChatOnboarding(ctl.startupContext)
            check(!startup.needsMode(false) && !startup.needsGuide)
            log("visitor_ready=1")
            check(f.context.getSharedPreferences("release-reminders", 0).edit().putBoolean("auto_check_releases", false).commit())
            phase = "selection"
            val chats = input.owners(f.database)
            phase = "pressure_guard"
            input.verifyPressureGuard(f.database, chats.first().id)
            log("pressure_guard=1")
            phase = "thumbnail_queue"
            checkThumbnailQueue(f.context.cacheDir)
            log("thumbnail_queue=1")
            phase = "checkpoint_turns"
            checkStreamingTurns()
            log("checkpoint_turns=1")
            phase = "row_check"
            RuntimeRowCheck.verify()
            ProjectedHistoryCheck.verifyLinkedReuse()
            log("private_row_verified=1")
            ctl.replayHistoryObserver = { _, rows, _ -> input.measureSharing(rows) }
            phase = "launch"
            main { app.controller = ctl }
            val activity = (instrumentation.startActivitySync(Intent(target, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity).also { host = it }
            main { activity.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or android.view.WindowManager.LayoutParams.FLAG_SECURE) }
            phase = "focus"
            try {
                until("private_focus") { main { !activity.isFinishing &&
                    activity.window.decorView.isAttachedToWindow && activity.hasWindowFocus() } }
            } finally {
                // No window titles, labels, screenshots or permission changes. Preserve
                // the same focus predicate and deadline on success and on timeout.
                main {
                    val view = activity.window.decorView
                    val interactive = activity.getSystemService(android.os.PowerManager::class.java)?.isInteractive == true
                    val locked = activity.getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked == true
                    val resumed = activity.lifecycle.currentState == androidx.lifecycle.Lifecycle.State.RESUMED
                    val other = Build.VERSION.SDK_INT >= 29 && android.view.inspector.WindowInspector
                        .getGlobalWindowViews().any { it !== view && it.hasWindowFocus() }
                    fun bit(flag: Boolean) = if (flag) 1 else 0
                    log("focus_interactive=${bit(interactive)} focus_locked=${bit(locked)} focus_resumed=${bit(resumed)}")
                    log("focus_other_root=${bit(other)} focus_attached=${bit(view.isAttachedToWindow)} focus_shown=${bit(view.isShown)}")
                }
            }
            log("focus_ready=1")
            if (isolation != null) {
                phase = "isolation"
                PrivateIsolation(instrumentation, activity, f, ::log).run(isolation, chats) { lane, prepare ->
                    start(f, chats[lane], model, lane, privateProbe = true, onSessionCreated = prepare)
                }
                return
            }
            if (InstrumentationRegistry.getArguments().getString("privateEditOnly") == "true") {
                phase = "edit"
                val heap = SendHistoryPressure.HeapInterval()
                val stats = JSONObject()
                heap.start()
                try { PrivateEditReplay(activity, instrumentation).run(chats, ::log) }
                finally { heap.end(stats, "edit"); log("edit_peak=${stats.getLong("edit_peak")}") }
                check(stats.getLong("edit_peak") <= 350L * 1024 * 1024)
                log("edit_pass=1")
                return
            }
            val sessions = ArrayList<ControlledPerformanceModel.Session>()
            val owners = ArrayList<Message>()
            val live = SendHistoryPressure.HeapInterval()
            val evidence = JSONObject()
            val order = plan?.order ?: chats.indices.toList()
            // The one-sweep diagnostic still admits all 20 owners and uses the
            // full per-lane motion/paint verifier, not the ten-visit mixed plan.
            val sweeps = if (plan == null && !singleSweep) 20 else 1
            if (singleSweep) check(order == (0 until 20).toList())
            val visits = IntArray(chats.size)
            var collector = SyntheticFrameCollector(instrumentation, activity.window)
            var drawError: Exception? = null
            var collectorOK = true
            fun observeDraw(label: String, verify: () -> Unit): Exception? = try {
                verify(); log("${label}_passed=1"); null
            } catch (failure: Exception) {
                log("${label}_passed=0")
                val line = failure.stackTrace.firstOrNull { it.fileName == "ComplexMotionReplay.kt" ||
                    it.fileName == "WorkflowPaintProbe.kt" }?.lineNumber ?: 0
                log("${label}_line=${line.coerceAtLeast(0)}")
                failure
            }
            fun reportProgress() {
                RuntimeDiagnostics.checkpointPressure?.let { pressure ->
                    val counters = JSONObject().also { pressure.appendTo(it) }
                    log("stream_input=${pressure.streamPieces.get()} stream_emit=${pressure.streamEmits.get()} stream_idle=${pressure.streamIdle.get()}")
                    log("stream_input_units=${pressure.streamUnits.get()} stream_emit_units=${pressure.streamEmitUnits.get()}")
                    log("row_proof_before=${pressure.compactBefore.get()}")
                    log("row_proof_after=${pressure.compactAfter.get()}")
                    log("prior_no_entry=${pressure.priorNoEntry.get()}")
                    log("prior_ineligible=${pressure.priorIneligible.get()}")
                    log("prior_byte_range=${pressure.priorByteRange.get()}")
                    log("prior_sql_changed=${pressure.priorSqlChanged.get()}")
                    log("row_byte_hits=${pressure.compactByteHits.get()}")
                    log("bound_rows=${pressure.compactBound.get()}")
                    log("bound_unchanged_body=${pressure.compactUnchangedBody.get()}")
                    log("bound_proof_bytes=${pressure.compactBoundBytes.get()}")
                    log("columns_fresh_bytes=${pressure.freshColumnBytes.get()}")
                    log("columns_reused_bytes=${pressure.reusedColumnBytes.get()}")
                    log("row_body_tree=${pressure.bodyTree.get()}")
                    log("row_history_tree=${pressure.historyTree.get()}")
                    val keys = listOf("payload", "second", "columns", "update", "verify")
                    pressure.writeIntervals().forEachIndexed { index, us -> log("write_${keys[index]}_us=$us") }
                    for (key in listOf("cp_pending", "cp_admitted_total", "cp_proven_total", "cp_absent_total",
                        "cp_mismatch_total", "cp_wait_us_total", "cp_held_us_total", "cp_encode_us_total",
                        "cp_prior_us_total", "cp_row_us_total", "cp_write_us_total", "cp_projected",
                        "cp_index_charge_high", "cp_link_cold", "cp_link_writes", "cp_frame_reads", "cp_frame_bytes", "cp_packed", "cp_small",
                        "cp_medium", "cp_large", "cp_four",
                        "cp_new_payload_b", "cp_reuse_payload_b", "cp_before_rows_us", "cp_finish_us", "cp_publish_us")) {
                        if (counters.has(key)) log("$key=${counters.getLong(key)}")
                    }
                }
                sessions.forEachIndexed { lane, session ->
                    session.stream?.let { stream ->
                        log("progress_lane=$lane")
                        log("reason_ticks=${stream.thinking.get()}")
                        log("body_ticks=${stream.bodyTicks}")
                        log("dispatches=${stream.dispatched.get()}")
                        log("receipts=${stream.produced.get()}")
                        log("sink_ms=${TimeUnit.NANOSECONDS.toMillis(stream.sinkNs())}")
                    }
                }
                sessions.forEach { session ->
                    log("sent_events=${session.emitted.get()}")
                    log("completed_flows=${session.stream?.completed?.get() ?: 0}")
                }
            }
            var sendPeak = 0L
            var visitPeak = 0L
            var progressReported = false
            live.start()
            try {
                log("cap=${Runtime.getRuntime().maxMemory()}")
                collector.scenario("private_admission")
                val pressure = checkNotNull(RuntimeDiagnostics.checkpointPressure)
                check(chats.size == 20 && pressure.sendWindow == null)
                chats.forEachIndexed { lane, c ->
                    phase = "send_$lane"
                    log("admitting=$lane")
                    live.beginVisit()
                    val window = CheckpointPressure.SendWindow()
                    pressure.sendWindow = window
                    try {
                        sessions.add(start(f, c, model, lane, privateProbe = true))
                        owners.add(checkNotNull(ctl.activeFor(c.id)))
                    } finally {
                        pressure.sendWindow = null
                        val interval = live.endVisit(lane, lane)
                        val phases = window.phasePeaks()
                        sendPeak = maxOf(sendPeak, window.peak.get(), interval.getLong("max_bytes"))
                        log("send_before_rows=${window.beforeWriteRows.get()} send_after_rows=${window.afterWriteRows.get()}")
                        log("send_step=${window.lastStep()} send_elapsed_us=${window.elapsedUs()} send_verified=${window.verifiedRows.get()}")
                        log("send_callback_us=${window.callbackUs} send_reads=${window.reads.get()}")
                        log("send_rows=${window.rows.get()}")
                        log("raw_attempts=${window.rawAttempts.get()} raw_copies=${window.rawCopies.get()} raw_bytes=${window.rawBytes.get()}")
                        log("raw_open_us=${window.rawOpenNs.get() / 1000} raw_consume_us=${window.rawConsumeNs.get() / 1000}")
                        log("alternate_rows=${window.alternateRows.get()} alternate_us=${window.alternateNs.get() / 1000}")
                        log("send_decode_peak=${window.peak.get()}")
                        log("send_window_peak=${maxOf(window.peak.get(), interval.getLong("max_bytes"))}")
                        // observe() records phase samples independently of sample().
                        // A short spike between two sampler ticks still counts.
                        for (step in CheckpointPressure.SendWindow.Step.entries) {
                            val phasePeak = phases.getLong(step.name)
                            sendPeak = maxOf(sendPeak, phasePeak)
                            val label = step.name.lowercase()
                            log("send_$label=$phasePeak send_${label}_at_us=${window.enteredUs(step)}")
                            log("cold_${label}_units=${window.restoredUnits(step)} wire_${label}_units=${window.rebuiltUnits(step)} " +
                                "compare_${label}_units=${window.comparedUnits(step)} paged_${label}_units=${window.pagedUnits(step)}")
                        }
                        log("admit_low=${interval.getLong("min_bytes")}")
                        log("admit_high=${interval.getLong("max_bytes")}")
                        val admitted = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }
                        sendPeak = maxOf(sendPeak, admitted)
                        log("admit_heap=$admitted")
                        log("flow_total=${sessions.sumOf { it.stream?.completed?.get()?.toLong() ?: 0L }}")
                    }
                    log("entered=${owners.size}")
                }
                val expected = owners.map { Triple(it.conversationId, it.id, it.runId) }.toSet()
                check(expected.size == 20 && ctl.activeRunOwners() == expected)
                val frameDb = f.database.readableDatabase
                fun countFrames() = frameDb.compileStatement("SELECT count(*) FROM runtime_history_frames").use { it.simpleQueryForLong() }
                log("running_frames=${countFrames()}")
                // One import, one set of owners and one continuous live-heap sampler.
                // Release each sweep's raw frame pages only after drain and verification.
                log("planned_visits=${order.size * sweeps}")
                for (sweep in 0 until sweeps) {
                    log("sweep=$sweep")
                    var paint: WorkflowPaintProbe? = null
                    var motion: ComplexMotionReplay? = null
                    var visitStats: PrivateVisitStats? = null
                    var sites: PrivateFrameSites? = null
                    val visitMaxima = LongArray(order.size)
                    try {
                        val initial = sessions.map { checkNotNull(it.stream).completed.get() }
                        val probe = main { WorkflowPaintProbe(chats, sessions, true) }.also { paint = it }
                        val driver = ComplexMotionReplay(activity, instrumentation, collector, true, probe, true).also { motion = it }
                        collector.scenario("private_cards")
                        val stats = PrivateVisitStats(live::sampleBoundary).also { visitStats = it; live.privateProfile = it; driver.privateProfile = it }
                        if (singleSweep) sites = PrivateFrameSites(stats)
                        val startNs = System.nanoTime()
                        val peaks = org.json.JSONArray()
                        for ((i, lane) in order.withIndex()) {
                            phase = "visit_$i"
                            stats.begin()
                            live.beginVisit()
                            val firstSegment = driver.intervals.length()
                            // Whole visit, not just the paint window. Only matched visible
                            // revisions entering and returning within this observation count.
                            val waits = ReplyAdmissionGate.ToolFrameTimes()
                            ctl.replyAdmission.toolFrameTimes = waits
                            try { driver.cycle(chats[lane], i, lane) } finally {
                                ctl.replyAdmission.toolFrameTimes = null
                                val sample = live.endVisit(i, lane)
                                val drawTimes = waits.snapshot()
                                log("tool_frame_calls=${drawTimes[0]} tool_frame_ready=${drawTimes[1]} tool_frame_wait_ns=${drawTimes[2]}")
                                stats.finish(::log)
                                logPublishedSizes(chats.mapNotNull { ctl.activeFor(it.id) }, main { activity.presentationCharges() }, ::log)
                                peaks.put(sample)
                                visitMaxima[i] = sample.getLong("max_ns")
                                visitPeak = maxOf(visitPeak, sample.getLong("max_bytes"))
                                log("interaction_peak=$visitPeak")
                                // Correlation with existing timestamps only. 0 = not over,
                                // 1 = between segments, including picker dialogs. No payloads.
                                fun at(t: Long): Int {
                                    if (t == 0L) return 0
                                    for (k in firstSegment until driver.intervals.length()) {
                                        val interval = driver.intervals.getJSONObject(k)
                                        if (t in interval.getLong("start_ns")..interval.getLong("end_ns")) return when (interval.getString("kind")) {
                                            "drawer_enter", "drawer_exit" -> 2
                                            "switch_draw" -> 3
                                            "workflow_live" -> 4
                                            "long_older" -> 5
                                            "long_newer" -> 6
                                            "settings_enter", "child_enter" -> 7
                                            "release", "child_swipe" -> 8
                                            else -> 9
                                        }
                                    }
                                    return 1
                                }
                                log("visit_low=${sample.getLong("min_bytes")}")
                                // Cumulative counters at each boundary, including failed sweeps.
                                log("input_total=${pressure.streamPieces.get()} direct_total=${pressure.streamDirect.get()} emit_total=${pressure.streamEmits.get()}")
                                log("row_no_entry_total=${pressure.priorNoEntry.get()} row_bound_total=${pressure.compactBound.get()}")
                                log("col_new_total=${pressure.freshColumnBytes.get()} col_reuse_total=${pressure.reusedColumnBytes.get()}")
                                log("payload_new_total=${pressure.freshPayloadBytes.get()} payload_reuse_total=${pressure.reusedPayloadBytes.get()}")
                                log("first_over_stage=${at(sample.getLong("first_over_ns"))}")
                                log("peak_stage=${at(sample.getLong("max_ns"))}")
                                RuntimeDiagnostics.checkpointPressure?.let { p ->
                                    log("visit_cold_total=${p.linkedCold.get()}")
                                    log("visit_reads_total=${p.frameReads.get()}")
                                }
                            }
                            check(ctl.activeRunOwners() == expected && sessions.all { it.drained.count > 0 })
                            val row = probe.rows.getJSONObject(i)
                            val intervals = probe.privateWaitNs
                            log("sink_pre_entry_ns=${intervals[0]} phase_reason_ns=${intervals[1]} phase_ready_ns=${intervals[2]} " +
                                "phase_before_dispatch_ns=${intervals[3]} phase_dispatch_ns=${intervals[4]}")
                            row.optJSONObject("all_writers_us")?.let { writers ->
                                // All writers; nested intervals are not additive with their parents.
                                for (stage in listOf("wait", "held", "encode", "enter", "prior", "row", "write", "finish", "publish",
                                        "payload", "second", "columns", "update", "verify"))
                                    log("writers_${stage}_us=${writers.getLong(stage)}")
                            }
                            val states = listOf("initial", "verify", "body", "reason", "ready", "await_dispatch", "dispatch", "produced")
                            log("paint_index=$i paint_lane=$lane paint_start=${states.indexOf(row.getString("phase_start"))} " +
                                "paint_finish=${states.indexOf(row.getString("phase_end"))} paint_body_ticks=${row.getLong("body_ticks")} " +
                                "paint_sink_ns=${row.getLong("sink_ns")} paint_window_ns=${row.getLong("window_ns")}")
                            log("paint_png=${if (row.getBoolean("png")) 1 else 0}")
                            for (field in listOf("receipts", "running_to_result", "states", "expanded_mask", "command_chars", "output_chars",
                                "step_draws", "terminal_draws", "dispatch_start", "dispatch_end", "produced_start", "produced_end", "new_reason_deltas", "new_body_deltas", "ink_max", "following", "terminal_pairs",
                                "new_rounds", "waiting_text", "waiting_reasoning", "p_draw", "sink_checkpoint_wait_ns",
                                "sink_checkpoint_calls", "sink_checkpoint_held_ns", "projection_samples", "projection_running",
                                "projection_growth", "projection_attached", "surface_calls", "surface_open", "surface_clipped",
                                "gate_open", "gate_blocked", "prior_body_unsettled", "prior_ready", "prior_displayed", "prior_drawn",
                                "prior_text", "prior_reason", "prior_hidden", "prior_work", "prior_generation", "prior_unknown",
                                "thought_clipped", "terminal_clipped", "thought_draws", "first_ink_ms", "first_growth_ms", "last_growth_ms",
                                "p_notgt", "p_nt", "p_wait", "frontiers", "ready_start", "ready_end", "p_map", "p_card", "p_ok", "p_cut", "p_raw"))
                                log("paint_$field=${row.getLong(field)}")
                            visits[lane]++
                            log("visit=${sweep * order.size + i} lane=$lane cards=${row.getInt("opened")} draws=${row.getInt("draws")} ink=${row.getInt("ink_advances")} heap=${peaks.getJSONObject(i).getLong("max_bytes")}")
                        }
                        phase = "progress"
                        val ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
                        val delta = sessions.mapIndexed { i, s -> checkNotNull(s.stream).completed.get() - initial[i] }
                        log("elapsed=$ms flows=${delta.joinToString(",")} frames=${collector.frameCount} lost=${collector.droppedReports}")
                        check(ms >= 120000 && delta.all { it > 0 })
                        check(collector.frameCount > 0 && collector.overflow == 0L && collector.droppedReports == 0L)
                        if (plan == null) MixedVisitPlan.verifyFull(probe.rows, driver.popupRows, peaks)
                        else plan.verify(probe.rows, driver.popupRows, peaks)
                    } finally {
                        live.privateProfile = null
                        try { sites?.close() } finally { visitStats?.close() }
                        paint?.let { main { it.close() } }; motion?.close(); collector.close()
                        log("collector_overflow=${collector.overflow}")
                        log("collector_drop=${collector.droppedReports}")
                        log("collector_frames=${collector.frameCount}")
                        collectorOK = collectorOK && collector.overflow == 0L && collector.droppedReports == 0L
                        motion?.let { driver ->
                            sites?.summary(::log)
                            collector.reportChatWindows(driver.intervals, ::log, sites)
                            collector.reportNavigation(driver.intervals, ::log, sites)
                            for (i in 0 until visitMaxima.size) if (visitMaxima[i] != 0L) {
                                // Near the visit peak, not necessarily in a frame.
                                sites?.report(20, i, visitMaxima[i] - 64_000_000L, 128_000_000L, ::log)
                            }
                            val popups = driver.popupRows
                            for (i in 0 until popups.length()) {
                                val popup = popups.getJSONObject(i)
                                // Preserve the per-window motion verdict even if another
                                // independent gate fails before verify() can report it.
                                log("popup_open_draws=${popup.getInt("open_motion_draws")} popup_exit_draws=${popup.getInt("exit_motion_draws")}")
                                log("popup_overflow=${popup.getLong("collector_overflow_count")}")
                                log("popup_drop=${popup.getLong("framework_dropped_reports")}")
                            }
                        }
                    }
                    phase = "draw_observation"
                    val motionError = observeDraw("motion") { checkNotNull(motion).verify() }
                    checkNotNull(paint).reportCoverage(plan, ::log)
                    val paintError = observeDraw("paint") { checkNotNull(paint).verify(plan) }
                    drawError = motionError ?: paintError
                    log("completed_visits=${visits.sum()}")
                    // A failed sweep cannot be repaired by subsequent sweeps. Drain the
                    // streams and report the original gate; never award partial coverage.
                    if (maxOf(sendPeak, visitPeak, live.peakSoFar()) > 350L * 1024 * 1024 ||
                        drawError != null || !collectorOK || sweep + 1 == sweeps) break
                    collector = SyntheticFrameCollector(instrumentation, activity.window)
                }
                progressReported = true
                reportProgress()
                phase = "drain"
                owners.forEach { owner -> main { check(ctl.stop(owner)) } }
                until("stop_drain") { ctl.activeRunOwners().isEmpty() && sessions.all { it.drained.count == 0L } }
                check(f.database.readableDatabase.compileStatement("SELECT count(*) FROM runtime_history_frames").use { it.simpleQueryForLong() } == 0L)
                log("runtime_history_frames=0")
                log("frames_drained=1")
            } finally {
                try { collector.close() } finally {
                    live.end(evidence, "live")
                    log("peak=${evidence.getLong("live_peak")}")
                    if (!progressReported) reportProgress()
                }
            }
            phase = "budget"
            val wholePeak = maxOf(evidence.getLong("live_peak"), sendPeak, visitPeak)
            log("whole_sampled_peak=$wholePeak")
            check(wholePeak in 1L..(350L * 1024 * 1024))
            phase = "draw"
            drawError?.let { throw it }
            phase = "coverage"
            check(collectorOK)
            if (plan == null) {
                check(visits.size == 20 && visits.all { it == sweeps })
                log("verified_visits=${visits.sum()}")
            }
            if (plan == null && !singleSweep) log("private_pass=1") else log("diagnostic_pass=1")
        } catch (failure: Exception) {
            log("failed=$phase type=${failure.javaClass.simpleName}")
            // No exception messages, paths, arguments, IDs, owners or stack text.
            var cause: Throwable? = failure
            repeat(4) {
                val item = cause ?: return@repeat
                val sources = listOf("PrivateEditReplay.kt", "PrivateChatReplay.kt", "StorageSessionPressureTest.kt",
                    "ReleaseSyntheticPerformanceTest.kt", "ComplexMotionReplay.kt", "PopupReplay.kt", "WorkflowPaintProbe.kt",
                    "MixedVisitPlan.kt", "RuntimeRowCheck.kt", "ProjectedHistoryCheck.kt", "SyntheticFrameCollector.kt", "PrivateIsolation.kt")
                val local = item.stackTrace.firstOrNull { frame -> frame.fileName in sources }
                log("fault_source=${sources.indexOf(local?.fileName) + 1}")
                log("fault_line=${local?.lineNumber?.coerceAtLeast(0) ?: 0}")
                cause = item.cause
            }
            throw IllegalStateException("private_replay_$phase")
        } finally {
            try { fixture?.stopController() } finally {
                model.close()
                host?.let { a -> main { a.finish() }; until("private_destroy") { main { a.isDestroyed } } }
                main { app.controller = original }
                try { fixture?.close() } finally { RuntimeDiagnostics.enabled = saved }
            }
        }
    }
}
