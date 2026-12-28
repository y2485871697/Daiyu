package app.daiyu.android.diagnostics

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class FramePerformanceLogTest {
    @Test fun nearestGestureOverlapSurvivesRankingWithoutBecomingAnAttributedFrame() {
        val start = 1_000_000_000L
        val rows = mutableListOf<BackPerformanceRecorder.Incident>()
        val recorder = BackPerformanceRecorder({ start }, { 1L }, { rows.add(it) })
        recorder.start(Any(), BackPerformanceRecorder.Kind.CUSTOM_SWIPE)
        val stages = LongArray(10) { it.toLong() }
        fun frame(offset: Long, length: Long) = recorder.frame(start + offset, length, 11_600_000L, 120f, stages)
        frame(-1_000_000, 17_000_000)
        stages[1] = 100L
        frame(-5_000_000, 20_000_000)
        frame(-500_000, 500_000) // Ends exactly at the claim; no overlap.
        repeat(5) { frame(it * 8_333_333L, 30_000_000L) }
        recorder.end(BackPerformanceRecorder.End.PAUSED)
        val row = rows.single()
        assertEquals(2, row.overlapSlow)
        assertEquals(5, row.frames)
        assertEquals(5, row.slow)
        assertTrue(row.worst.size == 4 && row.worst.none { it.overlapsStart })
        val overlap = checkNotNull(row.startOverlap)
        assertEquals(-1_000_000L, overlap.vsyncOffset)
        assertEquals(17_000_000L, overlap.duration)
        assertEquals((0L..8L).toList(), overlap.stages)
    }

    private fun fixture(work: (File, FramePerformanceLog) -> Unit) {
        val directory = Files.createTempDirectory("page-frame-test").toFile()
        try { work(directory, FramePerformanceLog(directory, 2048)) } finally { directory.deleteRecursively() }
    }
    private fun row(n: Int) = JSONObject().put("page", "chat").put("sample", n)
    @Test fun queuedBatchCannotChangeWhenProducerReusesItsList() = fixture { _, log ->
        log.setEnabled(true)
        val guard = FramePerformanceLog::class.java.getDeclaredField("fileLock").apply { isAccessible = true }
        val rows = ArrayList(List(12) { row(it) })
        synchronized(checkNotNull(guard.get(log))) {
            log.appendRows(checkNotNull(log.captureEpoch()), rows)
            rows.clear()
            rows.add(row(999))
        }
        val result = log.export().getJSONArray("windows")
        assertEquals((0..11).toList(), (0 until result.length()).map { result.getJSONObject(it).getInt("sample") })
    }

    @Test fun stationaryTailJumpSurvivesRotationWithoutPairingAcrossGesturesPagesOrEpochs() = fixture { _, log ->
        log.setEnabled(true)
        val epoch = log.captureEpoch()!!
        fun draw(y: Int, owner: Int = 5, gesture: Int = 0) = JSONObject().put("kind", "chat_geometry")
            .put("event", "chat_list_draw").put("settled_owner", owner).put("touch_epoch", gesture)
            .put("tail_offset_px", y).put("tail_overflow_px", y - 900).put("correction_posted", y > 900)
            .put("unexpected", "private-canary")
        log.appendRows(epoch, listOf(draw(900), draw(990), draw(1101), draw(900), draw(900),
            draw(800, gesture = 1), draw(700, owner = 6, gesture = 1)))
        log.export()
        log.setEnabled(false); log.setEnabled(true)
        log.append(log.captureEpoch()!!, draw(600, owner = 6, gesture = 1))
        log.export()
        log.appendRows(log.captureEpoch()!!, List(30) { row(it).put("fixed", "x".repeat(500)) })
        val snapshot = log.export()
        assertFalse(snapshot.getJSONArray("windows").toString().contains("chat_list_draw"))
        val shifts = snapshot.getJSONArray("chat_tail_shift")
        assertEquals(3, shifts.length())
        assertFalse(shifts.toString().contains("private-canary"))
        assertTrue(shifts.getJSONObject(0).getJSONObject("after").getBoolean("correction_posted"))
        assertEquals(201, shifts.getJSONObject(2).getJSONObject("before").getInt("tail_overflow_px"))
        assertEquals(900, shifts.getJSONObject(2).getJSONObject("after").getInt("tail_offset_px"))
        log.clear()
        log.append(log.captureEpoch()!!, draw(500, owner = 6, gesture = 1))
        assertEquals(0, log.export().getJSONArray("chat_tail_shift").length())
    }
    @Test fun defaultOffCreatesNoLogsAndExportRemainsJson() = fixture { dir, log ->
        assertNull(log.captureEpoch()); log.append(0, row(1))
        assertEquals(0, log.export().getJSONArray("windows").length())
        assertTrue(dir.listFiles()!!.isEmpty())
    }
    @Test fun clearRejectsOldCaptureAndRetainsNewCapture() = fixture { _, log ->
        log.setEnabled(true); val old = log.captureEpoch()!!
        log.append(old, row(1)); log.export(); log.clear(); log.append(old, row(2))
        log.append(log.captureEpoch()!!, row(3))
        val rows = log.export().getJSONArray("windows")
        assertEquals(1, rows.length()); assertEquals(3, rows.getJSONObject(0).getInt("sample"))
    }
    @Test fun disableRetainsHistoryAndRejectsLateCallback() = fixture { _, log ->
        log.setEnabled(true); val old = log.captureEpoch()!!
        log.append(old, row(1)); log.setEnabled(false); log.append(old, row(2))
        assertNull(log.captureEpoch()); assertEquals(1, log.export().getJSONArray("windows").length())
    }
    @Test fun flushFailureCannotKeepRecordingEnabled() = fixture { _, log ->
        log.setEnabled(true); log.flushCapture = { error("private-canary") }
        log.setEnabled(false); assertNull(log.captureEpoch())
        log.flushCapture = null
        assertEquals(1, log.export().getLong("write_failures"))
        assertFalse(log.export().toString().contains("private-canary"))
    }
    @Test fun rotationHasThreeFilesAndSizeBound() = fixture { dir, log ->
        log.setEnabled(true)
        repeat(100) { log.append(log.captureEpoch()!!, row(it).put("fixed", "x".repeat(300))); log.export() }
        assertTrue(dir.listFiles()!!.size <= 3)
        assertTrue(dir.listFiles()!!.all { it.length() <= 2048 })
        val rows = log.export().getJSONArray("windows")
        assertEquals(99, rows.getJSONObject(rows.length() - 1).getInt("sample"))
        assertTrue(rows.getJSONObject(0).getInt("sample") > 0)
    }
    @Test fun workflowMotionSurvivesOrdinaryRotationAndClearsWithCapture() = fixture { dir, log ->
        log.setEnabled(true)
        val epoch = log.captureEpoch()!!
        val motion = row(-1).put("kind", "chat_geometry").put("event", "list_anchor_correction")
        log.appendRows(epoch, listOf(motion, row(-2).put("kind", "chat_geometry").put("event", "reply_text_draw")))
        repeat(24) {
            log.append(epoch, row(it).put("fixed", "x".repeat(500))); log.export()
        }
        val snapshot = log.export()
        val windows = snapshot.getJSONArray("windows")
        assertTrue(windows.getJSONObject(0).getInt("sample") >= 0)
        val saved = snapshot.getJSONArray("workflow_motion")
        assertEquals(1, saved.length())
        assertEquals(motion.toString(), saved.getJSONObject(0).toString())
        assertTrue(File(dir, "workflow-motion-0.jsonl").isFile)
        log.clear()
        assertEquals(0, log.export().getJSONArray("workflow_motion").length())
        assertFalse(File(dir, "workflow-motion-0.jsonl").exists())
    }
    @Test fun chatScrollRetentionKeepsShortBudgetMissesAndLongStallsFromMainWindowOnly() = fixture { _, log ->
        log.setEnabled(true)
        val scrolling = "chat/chat-scroll=drag" + ChatScrollFrameContext(
            ChatScrollFrameContext.Reply.RECEIVING, bounded = true, following = false).routeSuffix
        fun window(n: Int, page: String, window: String, maxUs: Long, misses: Int): JSONObject =
            row(n).put("page", page).put("window", window).put("max_us", maxUs)
                .put("over_budget_frames", misses).put("frames", org.json.JSONArray().put(0))
        log.appendRows(log.captureEpoch()!!, listOf(
            window(1, scrolling, "main", 12_000L, 1),
            window(2, scrolling, "main", 35_000L, 0),
            window(3, scrolling, "main", 8_000L, 0),
            window(4, "chat", "main", 40_000L, 1),
            window(5, scrolling, "dialog", 40_000L, 1),
        ))
        val saved = log.export().getJSONArray("chat_scroll_stalls")
        assertEquals(2, saved.length())
        assertEquals(1, saved.getJSONObject(0).getInt("sample"))
        assertEquals("chat/chat-scroll=drag/chat-reply=receiving/chat-tail=bounded/chat-follow=detached",
            saved.getJSONObject(0).getString("page"))
        assertEquals(2, saved.getJSONObject(1).getInt("sample"))
    }
    @Test fun truncatedRecordDoesNotDestroyValidEventExport() = fixture { dir, log ->
        File(dir, "frames-0.jsonl").writeText("{\"page\":\"chat\"}\n{\"unfinished\"")
        val snapshot = log.export()
        assertEquals(1, snapshot.getJSONArray("windows").length())
        assertEquals(1, snapshot.getLong("corrupt_rows_skipped"))
    }
    @Test fun rejectedFilesystemWriteIsCountedAndDoesNotThrowIntoCapture() = fixture { dir, _ ->
        val blockingFile = File(dir, "not-a-directory").apply { writeText("private-canary") }
        val log = FramePerformanceLog(blockingFile)
        log.setEnabled(true); log.append(log.captureEpoch()!!, row(1))
        val snapshot = log.export()
        assertEquals(1, snapshot.getLong("write_failures"))
        assertFalse(snapshot.toString().contains("private-canary"))
    }
    @Test fun snapshotFlushesActiveWindowBeforeWriterBarrier() = fixture { _, log ->
        log.setEnabled(true)
        log.flushCapture = { log.append(log.captureEpoch()!!, row(7)) }
        assertEquals(7, log.export().getJSONArray("windows").getJSONObject(0).getInt("sample"))
    }
    @Test fun fullWriterQueueDropsWithoutBlockingCaptureOrEnqueue() = fixture { dir, _ ->
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val log = FramePerformanceLog(dir, 2048) { file, bytes ->
            entered.countDown(); check(release.await(5, TimeUnit.SECONDS)); file.appendBytes(bytes)
        }
        log.setEnabled(true); val epoch = log.captureEpoch()!!
        try {
            log.append(epoch, row(0)); assertTrue(entered.await(2, TimeUnit.SECONDS))
            val submitted = CountDownLatch(1)
            Thread {
                assertEquals(epoch, log.captureEpoch())
                repeat(9) { log.append(epoch, row(it + 1)) }; submitted.countDown()
            }.start()
            assertTrue("capture/enqueue must not wait for disk", submitted.await(1, TimeUnit.SECONDS))
        } finally { release.countDown() }
        val snapshot = log.export()
        assertEquals(1, snapshot.getLong("queue_dropped_windows"))
        assertEquals(9, snapshot.getJSONArray("windows").length())
    }
    @Test fun primaryBatchUsesOneHandleButStillRollsBackOnlyTheFailedRow() = fixture { dir, _ ->
        var opens = 0
        var writes = 0
        val log = FramePerformanceLog(dir, 8192, openBatch = { file ->
            opens++
            object : java.io.FileOutputStream(file, true) {
                override fun write(bytes: ByteArray) {
                    if (++writes == 5) {
                        super.write(bytes, 0, 5)
                        throw java.io.IOException("injected partial record")
                    }
                    super.write(bytes)
                }
            }
        })
        log.setEnabled(true)
        log.appendRows(log.captureEpoch()!!, List(64) { row(it) })
        val snapshot = log.export()
        assertEquals(1, snapshot.getLong("write_failures"))
        assertEquals(0, snapshot.getLong("corrupt_rows_skipped"))
        assertEquals(2, opens)
        assertEquals(64, writes)
        val result = snapshot.getJSONArray("windows")
        assertEquals((0..63).filter { it != 4 }, (0 until result.length()).map { result.getJSONObject(it).getInt("sample") })
    }

    @Test fun batchRotationMatchesSingleRowsIncludingInterruptedTailAndOversize() = fixture { dir, _ ->
        val batch = FramePerformanceLog(File(dir, "batched"), 512)
        val single = FramePerformanceLog(File(dir, "single"), 512)
        val input = List(26) { row(it).put("body", "中".repeat(if (it == 22) 180 else 10 + it)) }
        for ((folder, writer) in listOf("batched" to batch, "single" to single)) {
            File(dir, folder).mkdirs()
            File(dir, "$folder/frames-0.jsonl").writeText("{\"unfinished\"")
            writer.setEnabled(true)
            val epoch = writer.captureEpoch()!!
            if (writer === batch) writer.appendRows(epoch, input)
            else input.forEach { writer.append(epoch, it); writer.export() }
            val result = writer.export()
            assertEquals(1L, result.getLong("write_failures"))
            assertTrue(File(dir, folder).listFiles()!!.all { it.length() <= 512 })
        }
        for (index in 0..2) assertArrayEquals(File(dir, "single/frames-$index.jsonl").readBytes(),
            File(dir, "batched/frames-$index.jsonl").readBytes())
    }

    @Test fun productionDrawIgnoresTraversalButKeepsGeometryAndOwnerChanges() {
        val seen = mutableListOf<Int>()
        val before = ChatGeometryTrace.sink
        val owner = ChatGeometryTrace.newId()
        try {
            ChatGeometryTrace.sink = { seen.add(it.getInt("top_px")) }
            fun sample(id: Long, step: Int, y: Int) = ChatGeometryTrace.sample("disclosure_draw",
                "owner" to id, "traversal" to step, "top_px" to y, "gesture" to step)
            sample(owner, 1, 8); sample(owner, 2, 8); sample(owner, 3, 9)
            sample(ChatGeometryTrace.newId(), 4, 9); sample(owner, 5, 9)
            assertEquals(listOf(8, 9, 9), seen)
        } finally { ChatGeometryTrace.sink = before }
    }

    @Test fun partialWriteRollsBackAndDoesNotPoisonLaterWrites() = fixture { dir, _ ->
        var fail = true
        val log = FramePerformanceLog(dir, 2048) { file, bytes ->
            if (fail) { file.appendBytes(bytes.copyOf(5)); error("write-failed") } else file.appendBytes(bytes)
        }
        log.setEnabled(true); log.append(log.captureEpoch()!!, row(1)); log.export()
        fail = false; log.append(log.captureEpoch()!!, row(2))
        val snapshot = log.export()
        assertEquals(1, snapshot.getLong("write_failures"))
        assertEquals(2, snapshot.getJSONArray("windows").getJSONObject(0).getInt("sample"))
    }
    @Test fun processInterruptedTailCannotSwallowTheNextSuccessfulWindow() = fixture { dir, log ->
        File(dir, "frames-0.jsonl").writeText("{\"unfinished\"")
        log.setEnabled(true); log.append(log.captureEpoch()!!, row(3))
        val snapshot = log.export()
        assertEquals(1, snapshot.getLong("corrupt_rows_skipped"))
        assertEquals(3, snapshot.getJSONArray("windows").getJSONObject(0).getInt("sample"))
    }
    @Test fun diagnosticSwitchExportAndClearShareTheSinglePersistedPreference() = fixture { dir, _ ->
        val store = DiagnosticLogStore(File(dir, "events.json"))
        store.setEnabled(true); assertNotNull(store.frames.captureEpoch())
        store.frames.append(store.frames.captureEpoch()!!, row(8))
        val snapshot = JSONObject(String(store.exportSnapshot(), Charsets.UTF_8))
        assertEquals("daiyu-diagnostics", snapshot.getString("format"))
        assertEquals(8, snapshot.getJSONObject("frame_performance").getJSONArray("windows").getJSONObject(0).getInt("sample"))
        store.clear(); assertNotNull(store.frames.captureEpoch())
        assertEquals(0, JSONObject(String(store.exportSnapshot(), Charsets.UTF_8)).getJSONObject("frame_performance").getJSONArray("windows").length())
        store.setEnabled(false); assertNull(store.frames.captureEpoch())
        assertFalse(DiagnosticLogStore(File(dir, "events.json")).load().enabled)
    }
    @Test fun multipleActivityCapturesFlushAndReleaseIndependently() = fixture { _, log ->
        log.setEnabled(true)
        val main = Any(); val login = Any()
        log.registerCapture(main) { log.append(log.captureEpoch()!!, row(1)) }
        log.registerCapture(login) { log.append(log.captureEpoch()!!, row(2)) }
        assertEquals(2, log.export().getJSONArray("windows").length())
        log.unregisterCapture(login)
        assertEquals(3, log.export().getJSONArray("windows").length())
        log.unregisterCapture(main)
        assertEquals(3, log.export().getJSONArray("windows").length())
    }
    @Test fun routeNormalizationNeverLeaksDynamicIdentity() {
        assertEquals("provider-detail", PerformanceRoute.part("provider:secret-provider"))
        assertEquals("detail", PerformanceRoute.part("detail:secret-task"))
        assertEquals("detail", PerformanceRoute.part("https://private.invalid"))
        assertEquals("context-management", PerformanceRoute.part("context-management"))
        assertEquals("detail", PerformanceScreenNames.label("private-assistant-name"))
    }
    @Test fun intendedVsyncUsesPreviousRouteForDelayedCallbacks() {
        val timeline = PerformanceRouteTimeline()
        timeline.change(100, "chat"); timeline.change(200, "settings")
        assertEquals("chat", timeline.pageAt(199)); assertEquals("settings", timeline.pageAt(200))
        assertEquals("transition", timeline.pageAt(99))
        repeat(100) { timeline.change(201L + it, "page-$it") }
        assertEquals("transition", timeline.pageAt(199))
    }
    private fun frame(time: Long, duration: Long = 10_000_000, first: Boolean = false, budget: Long = 16_666_666) =
        PerformanceFrame(time, duration, budget, 60.0, longArrayOf(-1, 2, 3, 4, 5, 6, 7, 8, -1), 2, first)
    @Test fun summaryRetainsRawStagesPercentilesAndHonestCallbackRate() {
        var json: JSONObject? = null
        val batch = PerformanceFrameBatch({ _, row -> json = row }, { 123L })
        batch.add(1, "chat", frame(1_000_000_000, 10_000_000))
        batch.add(1, "chat", frame(1_016_666_666, 20_000_000))
        batch.add(1, "chat", frame(1_033_333_332, 800_000_000, first = true))
        batch.flush("export")
        val row = json!!
        assertEquals(3, row.getInt("frame_count")); assertEquals(2, row.getInt("judged_frames"))
        assertEquals(1, row.getInt("over_budget_frames")); assertEquals(.5, row.getDouble("over_budget_ratio"), .0001)
        assertEquals(1, row.getInt("over_700ms")); assertEquals(800_000.0, row.getDouble("p99_us"), .001)
        assertEquals(60.0, row.getDouble("callback_fps"), .001)
        assertEquals(6, row.getInt("callback_drops")); assertEquals(-1, row.getJSONArray("frames").getJSONArray(0).getLong(3))
    }
    @Test fun routeEpochRefreshAndFrameCountSplitWindows() {
        val rows = mutableListOf<Pair<Long, JSONObject>>()
        val batch = PerformanceFrameBatch({ epoch, row -> rows.add(epoch to row) })
        batch.add(1, "chat", frame(1)); batch.add(1, "settings", frame(2))
        batch.add(2, "settings", frame(3)); batch.flush("pause")
        assertEquals(3, rows.size); assertEquals("chat", rows[0].second.getString("page"))
        assertEquals(1L, rows[1].first); assertEquals(2L, rows[2].first)
        assertTrue(rows[2].second.isNull("callback_fps"))
    }
    @Test fun repeatedDrawMetadataKeepsOnlyChangesIncludingLastField() {
        val samples = mutableListOf<Int>()
        ChatGeometryTrace.observe { row ->
            if (row.optString("event") == "chat_list_draw" && row.has("probe_px")) samples.add(row.getInt("probe_px"))
        }.use {
            for (value in listOf(31, 31, 32, 32, 31)) ChatGeometryTrace.record("chat_list_draw",
                "follow_bottom" to false, "height" to 320.5f, "optional" to null, "probe_px" to value)
        }
        assertEquals(listOf(31, 32, 31), samples)
    }

    @Test fun scrollWaitSamplesClassifyOnlyFixedStagesNotDynamicSymbols() {
        val samples = ScrollStackSamples()
        val stages = listOf("SQLiteRuntimeStore#releaseRunBindings" to "binding_release",
            "ChatController#cleanupRun" to "run_cleanup", "SQLiteConnection#execute" to "runtime_store",
            "BinderProxy#transactNative" to "binder", "ChatGeometryTrace#publish" to "geometry")
        stages.forEachIndexed { i, (symbol, _) ->
            samples.observe(1, JSONObject().put("kind", "main_slow_stack").put("seq", i)
                .put("start_ns", 0).put("at_ns", i + 1)
                .put("symbols", org.json.JSONArray().put("private-canary.$symbol").put("x.Choreographer#doFrame")))
        }
        val hits = checkNotNull(samples.overlaps(1, 0, 10))
        assertEquals(stages.size, hits.length())
        stages.forEachIndexed { i, (_, label) -> assertEquals(label, hits.getJSONArray(i).getString(3)) }
        assertFalse(hits.toString().contains("private-canary"))
    }

    @Test fun scrollStackKeepsNearestFixedCallerForFrameworkOperations() {
        val samples = ScrollStackSamples()
        val rows = listOf("GapComposer#startGroup" to "QuestionCardKt#QuestionInput",
            "SnapshotStateObserver#observeReads" to "MessageMarkdownKt#ClearanceText",
            "LayoutNodeSubcompositionsState#subcompose" to "WorkProcessCardKt#WorkProcessCard",
            "SlotWriter#removeSlots" to "unknown", "GapComposer#end" to "unknown")
        rows.forEachIndexed { i, (operation, caller) ->
            samples.observe(1, JSONObject().put("kind", "main_slow_stack").put("seq", i)
                .put("start_ns", 0).put("at_ns", i + 1).put("symbols", org.json.JSONArray()
                    .put("x.$operation").put("private-canary.$caller").put("x.ChatMessageListKt#ChatMessageList")))
        }
        val hits = checkNotNull(samples.overlaps(1, 0, 10))
        assertEquals(listOf("compose:question", "snapshot:clearance", "subcompose:workflow", "slot_remove", "compose:chat_list"),
            (0 until hits.length()).map { hits.getJSONArray(it).getString(3) })
        assertFalse(hits.toString().contains("private-canary"))
    }

    @Test fun navigationSamplesSeparateCoveredChatFromDestinationWithoutPersistingSymbols() {
        val samples = ScrollStackSamples()
        val callers = listOf("ChatMediaPreviewHostKt" to "media_host", "ChatPageHostKt" to "chat_host",
            "ChatScreenKt" to "chat_screen", "ChatComposerSurfaceKt" to "chat_layers", "ChatMenuLayerKt" to "chat_menu",
            "SettingsHomeScreenKt" to "settings_home", "ProviderManagementRouteKt" to "providers",
            "ProviderDirectoryPageKt" to "providers", "PageRetainedContentKt" to "retained_root",
            "PageBackGesturesKt" to "navigation_host")
        callers.forEachIndexed { i, (caller, _) ->
            samples.observe(1, JSONObject().put("kind", "main_slow_stack").put("seq", i)
                .put("start_ns", 0).put("at_ns", i + 1).put("symbols", org.json.JSONArray()
                    .put("x.GapComposer#startGroup").put("private-canary.$caller#invoke").put("x.PageBackGesturesKt#outer")))
        }
        val hits = checkNotNull(samples.overlaps(1, 0, 20))
        assertEquals(callers.map { "compose:${it.second}" },
            (0 until hits.length()).map { hits.getJSONArray(it).getString(3) })
        assertFalse(hits.toString().contains("private-canary"))
    }

    @Test fun scrollStackSeparatesWorkflowSubtreesWithoutRecordingSymbols() {
        val samples = ScrollStackSamples()
        val callers = listOf("WorkProcessCardKt#WorkStepRow" to "workflow_step",
            "WorkflowTimelineLayoutKt#WorkflowTimelineColumn" to "workflow_layout",
            "WorkflowNodeMotionKt#rememberWorkflowLineMotions" to "workflow_motion",
            "WorkflowNarrationKt#WorkflowNarrationContent" to "workflow_narration",
            "MessageContentKt#MessageContent" to "message_content",
            "ChatMessageListKt#AssistantWorkflow" to "workflow_host")
        callers.forEachIndexed { i, (caller, _) ->
            samples.observe(1, JSONObject().put("kind", "chat_scroll_stack").put("start_ns", 0)
                .put("end_ns", i + 1).put("symbols", org.json.JSONArray().put("x.GapComposer#startGroup")
                    .put("private-canary.$caller").put("x.WorkProcessCardKt#WorkProcessCard")))
        }
        val hits = checkNotNull(samples.overlaps(1, 0, 10))
        assertEquals(callers.map { "compose:${it.second}" }, (0 until hits.length()).map { hits.getJSONArray(it).getString(3) })
        assertFalse(hits.toString().contains("private-canary"))
    }

    @Test fun scrollTextSamplesKeepOriginalIndicesAndClassifyOnlyKnownOperations() {
        val stacks = ScrollStackSamples()
        val ms = 1_000_000L
        fun sample(at: Int, vararg symbols: String) {
            stacks.observe(4, JSONObject().put("kind", "main_slow_stack").put("seq", at)
                .put("start_ns", 0).put("at_ns", at * ms).put("symbols", org.json.JSONArray(symbols.toList())))
        }
        sample(11, "private-canary.GapComposer#changed")
        sample(12, "private-canary.StreamingTextClearance#availableHeight", "x.MessageMarkdownKt#ClearanceText\$placed")
        sample(14, "x.MessageMarkdownKt#ClearanceText", "x.MessageMarkdownKt#MarkdownTableRow")
        sample(18, "x.MarkdownPaintPublication#setPending", "x.MessageMarkdownKt#ClearanceText\$lambda\$42", "androidx.compose.ui.Node#draw")
        sample(21, "x.MarkdownInkKt#drawMarkdownInk")
        val f = frame(10 * ms, duration = 12 * ms, budget = 9 * ms).copy(stagesNs = longArrayOf(3*ms, ms, 2*ms, 2*ms, 3*ms))
        val route = "chat/chat-scroll=drag/chat-reply=receiving/chat-follow=detached"
        f.captureScrollWork(4, route, ScrollTextTiming(), stacks)
        var result: JSONObject? = null
        PerformanceFrameBatch({ _, row -> result = row }).apply { add(4, route, f); flush("test") }
        val row = checkNotNull(result)
        assertEquals("[[0,[[1,\"before\",\"height>placed\"],[2,\"anim\",\"leaf>table\"]," +
            "[3,\"draw\",\"pending>leaf_cb>draw\"],[4,\"after\",\"ink_draw\"]]]]", row.getJSONArray("scroll_text_samples").toString())
        assertFalse(row.toString().contains("private-canary"))
        assertFalse(row.toString().contains("lambda"))
        assertNull(f.copy().apply { captureScrollWork(5, route, ScrollTextTiming(), stacks) }.scrollTextHits)
    }

    @Test fun scrollTextProbeRejectsBrokenStagesAndRespectsExistingSampleLimit() {
        val stacks = ScrollStackSamples()
        repeat(15) { i -> stacks.observe(2, JSONObject().put("kind", "chat_scroll_stack").put("start_ns", 100)
            .put("end_ns", 100 + i).put("symbols", org.json.JSONArray().put("x.MarkdownInk#reportDraw"))) }
        for (stages in listOf(longArrayOf(1), longArrayOf(1, 2, 3, 4, -1), longArrayOf(1, 2, 3, 4, 100))) {
            val details = org.json.JSONArray()
            assertEquals(12, stacks.overlaps(2, 100, 200, stages, details)!!.length())
            assertEquals(12, details.length())
            assertEquals("[11,\"unknown\",\"receipt\"]", details.getJSONArray(11).toString())
        }
    }

    @Test fun shortLiveScrollMissSeparatesUiWorkFromOverlappingFramesAndKeepsExistingProbe() {
        val route = "chat/chat-scroll=scroll" + ChatScrollFrameContext(
            ChatScrollFrameContext.Reply.PRESENTATION_PENDING, bounded = false, following = false).routeSuffix
        val timing = ScrollTextTiming()
        val stacks = ScrollStackSamples()
        val ms = 1_000_000L
        val first = ScrollTextTiming.InputChange.FIRST_LAYOUT
        val changed = ScrollTextTiming.InputChange.CHANGED_TEXT
        val same = ScrollTextTiming.InputChange.SAME_TEXT
        // The late frame spans [10,32), but input through draw spans only [18,27).
        for ((start, kind) in listOf(9 to same, 11 to first, 18 to changed, 21 to same, 24 to changed, 27 to first))
            timing.add(ScrollTextTiming.Part.MEASURE, start * ms, (start + 2) * ms,
                ScrollTextTiming.MeasurePath.CLEARANCE, inputChange = kind)
        stacks.observe(3, JSONObject().put("kind", "chat_scroll_stack").put("start_ns", 19 * ms)
            .put("end_ns", 20 * ms).put("symbols", org.json.JSONArray().put("private-canary.MessageMarkdownKt#ClearanceText")))
        val miss = frame(10 * ms, duration = 22 * ms, budget = 17 * ms).copy(
            stagesNs = longArrayOf(8 * ms, 0, 5 * ms, ms, 3 * ms))
        miss.captureScrollWork(3, route, timing, stacks)
        var emitted: JSONObject? = null
        val batch = PerformanceFrameBatch({ _, row -> emitted = row })
        batch.add(3, route, miss)
        batch.flush("test")
        val summary = checkNotNull(emitted)
        assertEquals("[[0,2,2,2]]", summary.getJSONArray("scroll_measure_frame_first_changed_same").toString())
        assertEquals("[[0,1,0,2,1,1]]", summary.getJSONArray(
            "scroll_measure_starts_frame_before_input_ui_first_changed_same_after_draw").toString())
        assertEquals("[[0,[[-1,9000000,10000000,\"clearance\"]]]]", summary.getJSONArray(
            "scroll_stack_frame_seq_dispatch_offset_ns_sample_offset_ns_stage").toString())
        assertFalse(summary.toString().contains("private-canary"))
        assertNull(miss.copy(budgetNs = miss.totalNs).apply { captureScrollWork(3, route, timing, stacks) }.scrollText)
        assertNull(miss.copy().apply { captureScrollWork(3, "chat", timing, stacks) }.scrollText)
        assertNull(miss.copy().apply { captureScrollWork(3, route.replace("presentation-pending", "settled"),
            timing, stacks) }.scrollText?.measureCounts)
        for (reply in listOf("receiving", "running")) {
            val other = miss.copy(stagesNs = longArrayOf(-1, 0, 0, 0, 0))
            other.captureScrollWork(4, route.replace("presentation-pending", reply), timing, stacks)
            assertNotNull(other.scrollText?.measureCounts)
            assertNull(other.scrollText?.uiMeasures)
            assertNull(other.scrollStacks)
        }
    }

    @Test fun slowScrollKeepsOnlyOverlappingFixedStackLabelsAndInputCounts() {
        val index = ScrollStackSamples()
        fun stack(at: Long) = JSONObject().put("kind", "main_slow_stack").put("seq", 27)
            .put("start_ns", 10).put("at_ns", at).put("dispatch", "private-canary")
            .put("symbols", org.json.JSONArray().put("private-canary").put("x.StreamingWordWrap#plan"))
        index.observe(1, stack(100))
        index.observe(2, stack(99))
        index.observe(2, stack(100))
        index.observe(2, stack(200))
        assertNull(index.overlaps(3, 100, 200))
        val timing = ScrollTextTiming()
        timing.add(ScrollTextTiming.Part.MEASURE, 101, 103, ScrollTextTiming.MeasurePath.INK_ONLY,
            inputChange = ScrollTextTiming.InputChange.FIRST_LAYOUT,
            origin = ScrollTextTiming.Origin(ScrollTextTiming.RowKind.INDEXED, 70, 100))
        var emitted: JSONObject? = null
        val batch = PerformanceFrameBatch({ _, row -> emitted = row })
        timing.draws.add(ScrollDrawTiming.Kind.GEOMETRY, 98, 106)
        timing.draws.add(ScrollDrawTiming.Kind.CARD_OUTSIDE, 104, 109)
        timing.draws.add(ScrollDrawTiming.Kind.RECONNECT_COMPOSE, 99, 110)
        // Only [106, 109) belongs to this UI interval, not the previous dispatch.
        timing.draws.add(ScrollDrawTiming.Kind.CARD_HEADER, 100, 106)
        timing.draws.add(ScrollDrawTiming.Kind.CARD_HEADER, 105, 107)
        timing.draws.add(ScrollDrawTiming.Kind.INDEXED_TURNS, 105, 111)
        timing.draws.add(ScrollDrawTiming.Kind.CARD_HEADER, 109, 112)
        batch.add(2, "chat/chat-scroll=drag", frame(100).apply {
            scrollText = timing.sample(100, 200, countMeasureInputs = true, uiStagesNs = longArrayOf(6, 0, 1, 0, 2))
            scrollStacks = index.overlaps(2, 100, 200)
        })
        batch.flush("test")
        val summary = checkNotNull(emitted)
        assertEquals("[[0,[[27,-90,0,\"wrap\"]]]]", summary.getJSONArray(
            "scroll_stack_frame_seq_dispatch_offset_ns_sample_offset_ns_stage").toString())
        assertEquals("[[0,\"indexed\",-30,0,1,0,0,0]]", summary.getJSONArray(
            "scroll_largest_first_group_frame_role_row_body_offset_ns_ink_first_clearance_first_changed_same").toString())
        assertEquals("[[0,1,3,1,1,0]]", summary.getJSONArray(
            "scroll_ui_compose_frame_indexed_turns_calls_ns_card_header_calls_ns_lost").toString())
        assertEquals("[[0,0,0,1,3,0,0,0,0,0,0,0]]", summary.getJSONArray("scroll_ui_rows").toString())
        assertEquals("[[0,0,0,1,10,0,0,0,0,0,0,0]]", summary.getJSONArray(
            "scroll_row_frame_calls_ns_plain_compose_reconnect_compose_measure_place_workflow_compose_lost").toString())
        assertEquals("[[0,0,0,1,5,0]]", summary.getJSONArray(
            "scroll_card_draw_frame_inside_calls_ns_outside_calls_ns_lost").toString())
        assertEquals("[[0,0,0,0,0,0,0,1,6,0]]", summary.getJSONArray(
            "scroll_draw_frame_calls_ns_complete_partial_workflow_geometry_lost").toString())
        assertEquals("[[0,2,0,0]]", summary.getJSONArray("scroll_measure_ns_frame_first_changed_same").toString())
        assertEquals("[[0,1,0,0]]", summary.getJSONArray("scroll_measure_frame_first_changed_same").toString())
        assertFalse(summary.toString().contains("private-canary"))
        repeat(128) { index.observe(2, stack(300L + it)) }
        assertNull(index.overlaps(2, 100, 200))
        assertEquals(12, index.overlaps(2, 300, 500)!!.length())
    }

    @Test fun stallsRetainFrameAndNativeMeasureContextAfterOrdinaryRotation() = fixture { dir, log ->
        log.setEnabled(true)
        val epoch = log.captureEpoch()!!
        val batch = PerformanceFrameBatch({ _, row -> log.append(epoch, row.put("window", "main")) }, { 123L })
        val path = ScrollTextTiming.MeasurePath.CLEARANCE
        val change = ScrollTextTiming.InputChange.CHANGED_TEXT
        val timing = ScrollTextTiming()
        timing.add(ScrollTextTiming.Part.MEASURE, 2_000_000, 10_000_000, path, 6_000_000, change, 512, 980)
        val scroll = "chat/chat-session=selected/chat-scroll=scroll"
        batch.add(epoch, scroll, frame(1, duration = CHAT_SCROLL_STALL_US * 1_000).apply {
            scrollText = timing.sample(vsyncNs, vsyncNs + totalNs)
        })
        batch.flush("test")
        batch.add(epoch, scroll, frame(20_000_001, duration = 25_000_000, budget = 30_000_000))
        batch.flush("test")
        batch.add(epoch, "chat/chat-session=selected", frame(40_000_001, duration = 40_000_000))
        batch.flush("test")
        log.append(epoch, JSONObject().put("page", scroll).put("window", "main").put("max_us", 50_000)) // Not a frame window.
        log.export()
        repeat(24) {
            log.append(epoch, row(it).put("fixed", "x".repeat(500))); log.export()
        }
        val snapshot = log.export()
        val saved = snapshot.getJSONArray("chat_scroll_stalls")
        assertEquals(1, saved.length())
        val slow = saved.getJSONObject(0)
        assertEquals(scroll, slow.getString("page"))
        assertEquals("[0,\"changed_text\",512,980]", slow.getJSONArray(
            "scroll_text_longest_measure_frame_input_change_chars_max_width_px").getJSONArray(0).toString())
        assertEquals(5, slow.getJSONArray("scroll_text_longest_measure_frame_path_start_offset_ns_wall_ns_cpu_ns")
            .getJSONArray(0).length())
        assertFalse(snapshot.getJSONArray("windows").toString().contains(scroll))
        log.clear()
        assertEquals(0, log.export().getJSONArray("chat_scroll_stalls").length())
        assertFalse(File(dir, "chat-scroll-stalls-0.jsonl").exists())
    }

    @Test fun accessibilitySamplesDistinguishNodeQueryFromComposeUpdatingItsTree() {
        fun frame(cls: String, method: String) = StackTraceElement(cls, method, null, -1)
        val semantics = frame("androidx.compose.ui.semantics.SemanticsOwnerKt", "getAllUncoveredSemanticsNodesToIntObjectMap")
        val update = frame("androidx.compose.ui.platform.AndroidComposeViewAccessibilityDelegateCompat", "checkForSemanticsChanges")
        val query = frame("android.view.AccessibilityInteractionController", "findAccessibilityNodeInfoByAccessibilityIdUiThread")
        val send = frame("android.view.accessibility.AccessibilityManager", "sendAccessibilityEvent")
        val other = frame("app.daiyu.android.ui.ChatComposerSurfaceKt", "ComposerWorkspaceAccessibilityStrip")
        val classify = AccessibilityJankEvidence.Companion::classify
        assertEquals(AccessibilityJankEvidence.SYSTEM_NODE_QUERY, classify(arrayOf(semantics, update, query)))
        assertEquals(AccessibilityJankEvidence.COMPOSE_SEMANTICS_UPDATE, classify(arrayOf(semantics, update, send)))
        assertEquals(AccessibilityJankEvidence.SEMANTICS_TREE, classify(arrayOf(semantics)))
        assertEquals(AccessibilityJankEvidence.OTHER_ACCESSIBILITY, classify(arrayOf(send)))
        assertNull(classify(arrayOf(other)))
        assertEquals(AccessibilityJankEvidence.COMPOSE_SEMANTICS_UPDATE,
            AccessibilityJankEvidence.strongest(AccessibilityJankEvidence.COMPOSE_SEMANTICS_UPDATE, AccessibilityJankEvidence.SEMANTICS_TREE))
    }

    @Test fun accessibilityEvidenceRetainsOnlyFixedLabelsAndTimesAfterFrameLogRotation() = fixture { dir, log ->
        log.setEnabled(true)
        val epoch = log.captureEpoch()!!
        log.append(epoch, JSONObject().put("kind", "main_slow_stack").put("seq", 8)
            .put("start_ns", 1).put("at_ns", 9).put("accessibility_evidence", "system_node_query").put("symbols", "not_retained"))
        log.append(epoch, JSONObject().put("kind", "main_slow_message").put("seq", 8)
            .put("start_ns", 1).put("end_ns", 20).put("accessibility_evidence", "system_node_query").put("dispatch", "not_retained"))
        log.append(epoch, JSONObject().put("kind", "chat_scroll_stack").put("start_ns", 30).put("end_ns", 31)
            .put("accessibility_evidence", "compose_semantics_update").put("phase", "drag")
            .put("accessibility_enabled", true).put("touch_exploration", false))
        log.append(epoch, JSONObject().put("kind", "main_slow_stack").put("accessibility_evidence", "bogus"))
        log.export()
        repeat(24) {
            log.append(epoch, row(it).put("fixed", "x".repeat(500))); log.export()
        }
        val exported = log.export()
        val evidence = exported.getJSONArray("accessibility_activity")
        assertFalse(exported.getJSONArray("windows").toString().contains("system_node_query"))
        assertEquals(3, evidence.length())
        assertEquals(8L, evidence.getJSONObject(0).getLong("seq"))
        assertEquals(9L, evidence.getJSONObject(0).getLong("at_ns"))
        assertEquals(20L, evidence.getJSONObject(1).getLong("end_ns"))
        assertEquals("compose_semantics_update", evidence.getJSONObject(2).getString("accessibility_evidence"))
        assertEquals("drag", evidence.getJSONObject(2).getString("phase"))
        assertTrue(evidence.getJSONObject(2).getBoolean("accessibility_enabled"))
        assertFalse(evidence.getJSONObject(2).getBoolean("touch_exploration"))
        assertFalse(evidence.toString().contains("not_retained"))
        log.clear()
        assertEquals(0, log.export().getJSONArray("accessibility_activity").length())
        assertFalse(File(dir, "accessibility-activity-0.jsonl").exists())
    }

    @Test fun liveReplyWaitSurvivesDrawAndFollowFloodUntilExplicitClear() = fixture { dir, log ->
        log.setEnabled(true)
        val epoch = log.captureEpoch()!!
        fun event(name: String) = JSONObject().put("kind", "chat_geometry").put("event", name)
        val sparse = listOf("reply_running_viewport", "reply_running_body", "reply_ink_wait",
            "reply_reveal_draw_wait", "reply_body_blocked", "reply_terminal_viewport", "reply_terminal_body",
            "chat_composer_primary", "chat_primary_icon_draw")
        log.appendRows(epoch, sparse.map { event(it) })
        val frequent = listOf("disclosure_draw", "chat_tail_follow_draw", "reply_reveal_source", "reply_text_draw")
        log.appendRows(epoch, List(128) { event(frequent[it % frequent.size]).put("seq", it).put("fixed", "x".repeat(210)) })
        val snapshot = log.export()
        val saved = snapshot.getJSONArray("reply_progress")
        assertEquals(sparse, (0 until saved.length()).map { saved.getJSONObject(it).getString("event") })
        assertFalse(snapshot.getJSONArray("windows").toString().contains("reply_running_body"))
        assertFalse(snapshot.getJSONArray("workflow_motion").toString().contains("reply_ink_wait"))
        assertFalse(snapshot.getJSONArray("chat_tail_follow").toString().contains("reply_body_blocked"))
        assertTrue(File(dir, "reply-progress-0.jsonl").exists())
        log.clear()
        log.append(epoch, event("reply_running_body"))
        assertEquals(0, log.export().getJSONArray("reply_progress").length())
        assertFalse(File(dir, "reply-progress-0.jsonl").exists())
    }

    @Test fun selectionPressSurvivesOrdinaryRotationAndIsClearedWithOtherDiagnostics() = fixture { dir, log ->
        log.setEnabled(true)
        val epoch = log.captureEpoch()!!
        val press = JSONObject().put("kind", "chat_geometry").put("event", "chat_text_selection_press")
            .put("surface", "MARKDOWN").put("duration_ms", 612)
        log.append(epoch, press)
        log.export()
        repeat(24) {
            log.append(epoch, row(it).put("fixed", "x".repeat(500))); log.export()
        }
        val exported = log.export()
        assertFalse(exported.getJSONArray("windows").toString().contains("chat_text_selection_press"))
        assertEquals(1, exported.getJSONArray("chat_text_selection").length())
        assertEquals(612, exported.getJSONArray("chat_text_selection").getJSONObject(0).getInt("duration_ms"))
        log.clear()
        assertEquals(0, log.export().getJSONArray("chat_text_selection").length())
        assertFalse(File(dir, "chat-text-selection-0.jsonl").exists())
    }

    @Test fun sidebarMotionSeparatesDragOriginsTargetsAndStationaryAnchors() {
        fun phase(open: Boolean, offset: Float) = drawerMotionPhase(open, false, !open, offset, 800)
        assertEquals("closed", phase(false, Float.NaN))
        assertEquals("closed", phase(false, -800f))
        assertEquals("open", phase(true, 0f))
        assertEquals("drag-from-open", phase(true, -290f))
        assertEquals("drag-from-closed", phase(false, -290f))
        assertEquals("opening", drawerMotionPhase(true, true, true, -290f, 800))
        assertEquals("closing", drawerMotionPhase(false, true, false, -290f, 800))
        assertFalse("chat-sidebar/drawer=open/sidebar-list=idle".isNavigationMotionRoute())
        assertFalse("chat/drawer=closed/chat-scroll=drag".isNavigationMotionRoute())
        assertFalse("chat-sidebar/sidebar-list=dragging".isNavigationMotionRoute())
    }

    @Test fun sidebarMotionUsesRetainedPacingAndFixedStackLabels() = fixture { _, log ->
        log.setEnabled(true)
        val epoch = log.captureEpoch()!!
        val stacks = ScrollStackSamples()
        val batch = PerformanceFrameBatch({ e, row -> log.append(e, row.put("window", "main")) }, navigationSamples = stacks)
        val motions = listOf("drawer=drag-from-open", "drawer=closing", "drawer=drag-from-closed",
            "drawer=opening", "sidebar-list=drag", "sidebar-list=scroll")
        motions.forEachIndexed { index, label ->
            val at = (index + 1) * 100_000_000L
            stacks.observe(epoch, JSONObject().put("kind", "main_slow_stack").put("start_ns", at)
                .put("at_ns", at + 500).put("symbols", org.json.JSONArray()
                    .put("private-canary.ConversationSidePaneScaffoldKt#ConversationTextRow")))
            batch.add(epoch, "chat-sidebar/$label/chat-session=selected", frame(at, 30_000_000L))
            batch.flush("context")
            val row = log.export().getJSONArray("navigation_frames").let { it.getJSONObject(it.length() - 1) }
            assertTrue(row.getString("page").contains("/$label/"))
            assertEquals(1, row.getJSONArray("navigation_vsync_us_frame_start_delay_gap").length())
            assertTrue(row.getJSONArray("navigation_slow_samples").toString().contains("sidebar_row"))
            assertFalse(row.toString().contains("private-canary"))
        }
    }

    @Test fun sidebarSampleSplitsOnPhaseAndRejectsUnavailableCountersAndOldEpochs() {
        var calls = 0L
        val trace = SidebarMotionTrace("sidebar-list") {
            calls++
            buildMap {
                put("large_reads", calls * 3)
                put("gc_count", 100L - calls)
                if (calls == 1L) put("gc_ms", 3L)
            }
        }
        assertNull(trace.boundary(1, "idle", 1))
        assertEquals(0L, calls)
        assertNull(trace.boundary(1, "drag", 2))
        val drag = trace.boundary(1, "scroll", 4)!!
        assertEquals("drag", drag.getString("phase"))
        assertEquals(2L, drag.getLong("start_ns"))
        assertEquals(4L, drag.getLong("at_ns"))
        val delta = drag.getJSONObject("process_delta")
        assertEquals(3L, delta.getLong("large_reads"))
        assertFalse(delta.has("gc_count"))
        assertFalse(delta.has("gc_ms"))
        assertEquals("scroll", trace.boundary(1, "idle", 7)!!.getString("phase"))
        assertNull(trace.boundary(1, "drag", 8))
        assertNull(trace.boundary(2, "idle", 10))
        assertEquals(4L, calls)
    }

    @Test fun navigationPacingSurvivesRotationButDoesNotBridgeDifferentMotionOrLostCallbacks() = fixture { dir, log ->
        log.setEnabled(true)
        val epoch = log.captureEpoch()!!
        val batch = PerformanceFrameBatch({ e, row -> log.append(e, row.put("window", "main")) }, { 123L })
        val route = "chat/chat-session=selected/navigation=return"
        fun sample(intended: Long, actual: Long, mark: Long, drops: Int = 0) =
            frame(intended).copy(callbackDrops = drops).apply {
                navigationMarkNs = mark
                navigationVsyncNs = actual
                navigationStartDelayUs = if (actual > 0) (actual - intended) / 1_000 else -1L
            }
        batch.add(epoch, route, sample(1_000_000, 1_000_000, 1))
        batch.flush("interval")
        batch.add(epoch, route, sample(9_000_000, 17_000_000, 1))
        batch.add(epoch, route, sample(23_000_000, 25_000_000, 23_000_000))
        batch.add(epoch, route, sample(30_000_000, 33_000_000, 23_000_000, drops = 1))
        batch.add(epoch, route, sample(41_000_000, -1, 23_000_000))
        batch.add(epoch, route, sample(49_000_000, 49_000_000, 23_000_000))
        batch.flush("test")
        batch.add(epoch, "chat/navigation=idle", frame(66_000_000))
        batch.flush("test")
        log.export()
        repeat(24) {
            log.append(epoch, row(it).put("fixed", "x".repeat(500))); log.export()
        }
        val exported = log.export()
        assertFalse(exported.getJSONArray("windows").toString().contains(route))
        val motion = exported.getJSONArray("navigation_frames")
        assertEquals(2, motion.length())
        val column = "navigation_vsync_us_frame_start_delay_gap"
        assertEquals("[[0,0,-1]]", motion.getJSONObject(0).getJSONArray(column).toString())
        assertEquals("[[0,8000,16000],[1,2000,-1],[2,3000,-1],[3,-1,-1],[4,0,-1]]",
            motion.getJSONObject(1).getJSONArray(column).toString())
        log.clear()
        assertEquals(0, log.export().getJSONArray("navigation_frames").length())
        assertFalse(File(dir, "navigation-frames-0.jsonl").exists())
    }

    @Test fun indexedNativeFirstMeasurementsBelongOnlyToTheirUiIntervalAndRealMount() {
        val clock = ScrollTextTiming()
        val bundled = ScrollTextTiming.IndexedMount(9, true)
        fun measure(t: Long, row: ScrollTextTiming.IndexedMount, first: Boolean = true) {
            clock.add(ScrollTextTiming.Part.MEASURE, t, t + 2, ScrollTextTiming.MeasurePath.INK_ONLY,
                inputChange = if (first) ScrollTextTiming.InputChange.FIRST_LAYOUT else ScrollTextTiming.InputChange.SAME_TEXT,
                origin = ScrollTextTiming.Origin(ScrollTextTiming.RowKind.INDEXED, 80, t, indexed = row))
        }
        measure(102, bundled) // overlaps, but starts before input
        measure(103, bundled)
        measure(105, bundled)
        measure(108, ScrollTextTiming.IndexedMount(9, true)) // equal shape, different mount
        measure(111, ScrollTextTiming.IndexedMount(1, false))
        measure(114, ScrollTextTiming.IndexedMount(1, null))
        measure(117, bundled, first = false)
        measure(120, bundled) // at draw end
        val sample = clock.sample(100, 140, true, longArrayOf(3, 2, 6, 6, 3))
        assertArrayEquals(intArrayOf(4, 5, 2, 3, 3, 1, 1, 0), sample.indexedUiFirst)
        assertNull(clock.sample(100, 140, true).indexedUiFirst)
        assertNull(clock.sample(101, 140, true, longArrayOf(21, 1, 3, 2, 1)).indexedUiFirst)
        var emitted: JSONObject? = null
        val batch = PerformanceFrameBatch({ _, row -> emitted = row })
        batch.add(2, "chat/chat-scroll=drag", frame(100).apply { scrollText = sample })
        batch.flush("test")
        assertEquals("[[0,4,5,2,3,3,1,1,0]]", checkNotNull(emitted).getJSONArray(
            "scroll_indexed_ui_first_frame_mounts_calls_peak_bundle_hit_miss_no_lookup_partial").toString())
    }

    @Test fun navigationWorkKeepsNestedHandoffAndFastControlWithoutChargingItToFrames() {
        var now = 80_000_000L
        val work = NavigationWork({ 9L }, { now })
        val rows = mutableListOf<JSONObject>()
        val batch = PerformanceFrameBatch({ _, row -> rows.add(row) }, navigationWork = work)
        val root = work.begin(NavigationWork.Stage.ROOT)!!
        now += 2_000_000L
        val list = work.begin(NavigationWork.Stage.LIST)!!
        now += 5_000_000L
        list.finish(1)
        now += 3_000_000L
        root.finish(1)
        now = 101_000_000L
        work.begin(NavigationWork.Stage.TARGET)!!.finish()
        batch.add(9, "chat", frame(80_000_000L))
        batch.add(9, "settings/navigation=forward", frame(100_000_000L))
        batch.add(9, "settings/navigation=drag", frame(112_000_000L))
        batch.flush("test")
        assertFalse(rows.first().has("navigation_work"))
        assertEquals(0, rows[1].getInt("over_budget_frames"))
        val spans = rows[1].getJSONArray("navigation_work")
        assertEquals(3, spans.length())
        assertEquals("ROOT", spans.getJSONArray(0).getString(1))
        assertEquals(-20_000_000L, spans.getJSONArray(0).getLong(2))
        assertEquals(10_000_000L, spans.getJSONArray(0).getLong(3))
        assertEquals("LIST", spans.getJSONArray(1).getString(1))
        assertEquals(5_000_000L, spans.getJSONArray(1).getLong(3))
        assertEquals(1, spans.getJSONArray(1).getInt(4))
        val repeated = rows[2].getJSONArray("navigation_work").getJSONArray(1)
        assertEquals(spans.getJSONArray(1).getLong(0), repeated.getLong(0))
        assertEquals(-30_000_000L, repeated.getLong(2))
        assertFalse(rows[1].getBoolean("navigation_work_truncated"))
    }

    @Test fun navigationWorkDoesNotWalkPayloadsAndResetsIdentityAtCaptureBoundary() {
        class Payload {
            override fun equals(other: Any?): Boolean = error("no deep comparison")
            override fun hashCode(): Int = error("no payload hash")
            override fun toString(): String = error("no payload log")
        }
        val last = NavigationWork.Inputs()
        val a = Payload(); val b = Payload(); val c = Payload()
        assertEquals(2, last.changes(5, a, b, c))
        repeat(100) { assertEquals(0, last.changes(5, a, b, c)) }
        assertEquals(4, last.changes(5, b, b, c))
        assertEquals(8, last.changes(5, b, c, c))
        assertEquals(16, last.changes(5, b, c, a))
        assertEquals(28, last.changes(5, a, b, c))
        assertEquals(2, last.changes(6, a, b, c))
    }

    @Test fun retainedAndProviderWorkStayInRouteDetailAndDoNotCountAsFrames() {
        val stages = listOf(NavigationWork.Stage.RETAINED_MEASURE, NavigationWork.Stage.INDEXED_ROW,
            NavigationWork.Stage.INDEXED_TURNS, NavigationWork.Stage.PROVIDER_DIRECTORY,
            NavigationWork.Stage.PROVIDER_PROJECTION, NavigationWork.Stage.PROVIDER_HERO, NavigationWork.Stage.PROVIDER_SEARCH,
            NavigationWork.Stage.PROVIDER_FILTER, NavigationWork.Stage.PROVIDER_ROW,
            NavigationWork.Stage.PROVIDER_MEASURE)
        var epoch = 7L
        var now = 0L
        val work = NavigationWork({ epoch }, { now })
        stages.forEach { assertNull(work.begin(it)) }
        work.begin(NavigationWork.Stage.ROUTE)!!.finish()
        stages.forEach { stage ->
            now += 10L
            val ticket = work.begin(stage)!!
            now += 3L
            ticket.finish()
        }
        val stale = work.begin(NavigationWork.Stage.PROVIDER_ROW)!!
        now = 160_000_000L
        stages.forEach { assertNull(work.begin(it)) }
        epoch++
        stale.finish()
        val row = JSONObject()
        work.append(row, 7L, 0L, now)
        val details = row.getJSONArray("navigation_detail")
        assertEquals(stages.map { it.name }, List(details.length()) { details.getJSONArray(it).getString(1) })
        for (i in stages.indices) assertEquals(3L, details.getJSONArray(i).getLong(3))
        assertEquals(1, row.getJSONArray("navigation_work").length())
        assertFalse(row.has("frames"))
    }

    @Test fun navigationDetailIsRouteBoundAndRejectsStaleCapture() {
        var now = 0L
        var epoch = 1L
        val work = NavigationWork({ epoch }, { now })
        assertNull(work.begin(NavigationWork.Stage.REPLY))
        work.begin(NavigationWork.Stage.ROUTE)!!.finish()
        val reply = work.begin(NavigationWork.Stage.REPLY)!!
        now = 8_000_000L
        work.begin(NavigationWork.Stage.RECEIPTS)!!.finish()
        now += 1_000_000L
        reply.finish()
        val row = JSONObject()
        work.append(row, 1, now, now + 1)
        val spans = row.getJSONArray("navigation_detail")
        assertEquals(2, spans.length())
        assertEquals("REPLY", spans.getJSONArray(0).getString(1))
        assertEquals(-9_000_000L, spans.getJSONArray(0).getLong(2))
        assertEquals(9_000_000L, spans.getJSONArray(0).getLong(3))
        assertEquals("RECEIPTS", spans.getJSONArray(1).getString(1))
        assertFalse(row.getBoolean("navigation_detail_truncated"))
        now = 160_000_000L
        assertNull(work.begin(NavigationWork.Stage.SURFACE))
        work.begin(NavigationWork.Stage.ROUTE)!!.finish()
        val old = work.begin(NavigationWork.Stage.SETTINGS_ROWS)!!
        epoch = 2L
        old.finish()
        assertNull(work.begin(NavigationWork.Stage.SECTION))
        work.append(row, epoch, now, now + 1)
        assertEquals(0, row.getJSONArray("navigation_detail").length())
    }

    @Test fun navigationDetailFloodCannotEvictHandoffOrConfuseStableBindings() {
        val work = NavigationWork({ 1L }, { 20L })
        work.begin(NavigationWork.Stage.ROUTE)!!.finish()
        repeat(300) { work.begin(NavigationWork.Stage.WORKFLOW)!!.finish() }
        val row = JSONObject()
        work.append(row, 1, 20, 21)
        assertEquals("ROUTE", row.getJSONArray("navigation_work").getJSONArray(0).getString(1))
        assertFalse(row.getBoolean("navigation_work_truncated"))
        assertEquals(96, row.getJSONArray("navigation_detail").length())
        assertTrue(row.getBoolean("navigation_detail_truncated"))
        val inputs = NavigationWork.Inputs()
        val a = listOf(1); val b = listOf(1)
        assertEquals(2, inputs.changes(1, a, a, a) or inputs.stableChange(a))
        assertEquals(8, inputs.changes(1, a, b, a) or inputs.stableChange(a))
        assertEquals(32, inputs.changes(1, a, b, a) or inputs.stableChange(b))
        assertEquals(2, inputs.changes(2, a, a, b) or inputs.stableChange(a))
    }

    @Test fun navigationWorkDropsExpiredAndCrossEpochWorkAndBoundsOutput() {
        var epoch: Long? = null
        var now = 2L
        val work = NavigationWork({ epoch }, { now })
        assertNull(work.begin(NavigationWork.Stage.BIND))
        epoch = 1L
        val stale = work.begin(NavigationWork.Stage.ACTIONS)!!
        epoch = 2L
        stale.finish()
        val boundary = JSONObject()
        work.append(boundary, 2, now, now + 1)
        assertEquals(0, boundary.getJSONArray("navigation_work").length())
        work.begin(NavigationWork.Stage.BIND)!!.finish()
        now = 300_000_000L
        fun output(capture: Long) = JSONObject().also { work.append(it, capture, now, now + 1) }
        assertEquals(0, output(2).getJSONArray("navigation_work").length())
        repeat(300) { work.begin(NavigationWork.Stage.LIST)!!.finish() }
        assertEquals(0, output(1).getJSONArray("navigation_work").length())
        assertEquals(48, output(2).getJSONArray("navigation_work").length())
        assertTrue(output(2).getBoolean("navigation_work_truncated"))
        val future = JSONObject()
        work.append(future, 2, now - 5, now)
        assertEquals(0, future.getJSONArray("navigation_work").length())
    }

    @Test fun navigationPathsKeepOwnersAndDispatchWithoutDoubleCountingAdjacentFrames() {
        val stacks = ScrollStackSamples()
        val rows = mutableListOf<JSONObject>()
        val batch = PerformanceFrameBatch({ _, row -> rows.add(row) }, navigationSamples = stacks)
        fun sample(epoch: Long, seq: Long, at: Long, vararg names: String) {
            val symbols = org.json.JSONArray()
            names.forEach { symbols.put("private-canary.$it") }
            stacks.observe(epoch, JSONObject().put("kind", "main_slow_stack").put("seq", seq)
                .put("start_ns", 90_000_000L).put("at_ns", at).put("symbols", symbols))
        }
        sample(1, 7, 105_000_000L, "ToolRichDetailsUi#equals", "ChatTurnUi\$Assistant#equals",
            "GapComposer#changed", "ReconnectedAssistantTurnKt#ReconnectedAssistantTurnContent")
        sample(2, 7, 105_000_000L, "WorkProcessCardKt#private")
        sample(1, 8, 124_000_000L, "HardwareRenderer#nCreateHardwareBitmap", "PageBackPreviewLayers#capture")
        sample(1, 9, 135_000_000L, "MarkdownTypingState#update")
        stacks.observe(1, JSONObject().put("kind", "main_slow_message").put("seq", 7)
            .put("start_ns", 90_000_000L).put("end_ns", 111_000_000L).put("dispatch", "private-canary"))
        batch.add(1, "chat", frame(80_000_000L, 32_000_000L))
        batch.add(1, "settings/navigation=forward", frame(100_000_000L, 35_000_000L, budget = 38_000_000L))
        batch.flush("context")
        val row = rows.last()
        val paths = row.getJSONArray("navigation_paths")
        assertEquals(0, row.getInt("over_budget_frames"))
        assertEquals(2, paths.length())
        val first = paths.getJSONArray(0)
        assertEquals(-10_000_000L, first.getLong(1))
        assertEquals(5_000_000L, first.getLong(2))
        assertEquals(21_000_000L, first.getLong(3))
        assertEquals("tool_eq>reply_eq>changed>reconnect", first.getString(5))
        assertEquals(-1L, paths.getJSONArray(1).getLong(3))
        assertEquals("bitmap>preview", paths.getJSONArray(1).getString(5))
        assertFalse(row.toString().contains("private"))
    }

    @Test fun navigationPathsBoundSamplesAndIgnoreScrollProbe() {
        val stacks = ScrollStackSamples()
        val window = listOf(frame(100, 40_000_000L))
        val sample = JSONObject().put("kind", "chat_scroll_stack").put("start_ns", 100)
            .put("end_ns", 200).put("symbols", org.json.JSONArray().put("private-canary"))
        stacks.observe(1, sample)
        assertNull(stacks.navigationPaths(1, 100, window))
        repeat(48) { stacks.observe(1, sample.put("kind", "main_slow_stack").put("seq", it).put("at_ns", 200 + it)) }
        val paths = checkNotNull(stacks.navigationPaths(1, 100, window))
        assertEquals(32, paths.length())
        assertFalse(paths.toString().contains("private"))
        assertNull(stacks.navigationPaths(2, 100, window))
    }

    @Test fun navigationLeadIsBoundedSeparateAndNeverCarriesRoutesOrOldEpochs() {
        val rows = mutableListOf<JSONObject>()
        val stacks = ScrollStackSamples()
        val batch = PerformanceFrameBatch({ _, row -> rows.add(row) }, navigationSamples = stacks)
        fun miss(ms: Long) = frame(ms * 1_000_000L, 22_000_000L)
        fun motion(epoch: Long, ms: Long, phase: String): JSONObject {
            batch.add(epoch, "settings/navigation=$phase", frame(ms * 1_000_000L))
            batch.flush("context")
            return rows.last()
        }
        repeat(8) { batch.add(1, "private-page", miss(100L + it * 10L)) }
        batch.flush("route")
        stacks.observe(1, JSONObject().put("kind", "main_slow_stack").put("seq", 2)
            .put("start_ns", 170_000_000L).put("at_ns", 185_000_000L)
            .put("symbols", org.json.JSONArray().put("private-canary.ChatComposerKt#invoke")))
        val entry = motion(1, 200L, "forward")
        val prior = entry.getJSONArray("navigation_lead_frames")
        assertEquals(6, prior.length())
        assertEquals(-80_000L, prior.getJSONArray(0).getLong(0))
        assertEquals(-30_000L, prior.getJSONArray(5).getLong(0))
        assertEquals(1, entry.getInt("frame_count"))
        assertEquals(0, entry.getInt("over_budget_frames"))
        assertTrue(entry.getJSONArray("navigation_slow_samples").toString().contains("composer"))
        assertFalse(entry.toString().contains("private"))
        assertFalse(motion(1, 210L, "return").has("navigation_lead_frames"))
        batch.add(1, "chat", miss(220L))
        assertFalse(motion(1, 350L, "drag").has("navigation_lead_frames"))
        batch.add(1, "settings", miss(360L))
        assertFalse(motion(2, 380L, "return").has("navigation_lead_frames"))
        batch.add(2, "settings", miss(400L))
        assertTrue(motion(2, 425L, "return").has("navigation_lead_frames"))
    }

    @Test fun unavailableBudgetIsNotReportedAsSmooth() {
        var result: JSONObject? = null
        val batch = PerformanceFrameBatch({ _, row -> result = row })
        batch.add(1, "chat", frame(1, budget = -1)); batch.flush("export")
        val row = result!!
        assertEquals(0, row.getInt("judged_frames")); assertTrue(row.isNull("over_budget_ratio"))
        assertEquals(-1, row.getJSONArray("frames").getJSONArray(0).getLong(2))
    }
    @Test fun frameWorkHistoryCountsOnlyObservedOverlapsAndPreservesUnknownSizes() {
        val history = FrameWorkHistory(4)
        val encode = history.start(1, 100, RuntimeDiagnostics.Stage.CHECKPOINT_ENCODE, -1)!!
        encode.end = 200
        val write = history.start(1, 130, RuntimeDiagnostics.Stage.MESSAGE_WRITE, 4096, 3)!!
        write.end = 160
        history.start(1, 140, RuntimeDiagnostics.Stage.MESSAGE_WRITE, -1)
        history.start(2, 130, RuntimeDiagnostics.Stage.MESSAGE_WRITE, 8192)!!.end = 180
        assertNull(history.start(1, 150, RuntimeDiagnostics.Stage.MODEL_EVENT, 999))
        val overlaps = history.overlapping(1, 150, 190)
        assertEquals("[1,0,0,0]", overlaps.getJSONArray("CHECKPOINT_ENCODE").toString())
        assertEquals("[2,1,4096,1]", overlaps.getJSONArray("MESSAGE_WRITE").toString())
        assertEquals(2, overlaps.length())
        assertEquals(0, history.overlapping(1, 1, 100).length())
        assertFalse(history.overlapping(1, 200, 210).has("CHECKPOINT_ENCODE"))
        // A full ring only reports retained evidence, including a still-open interval.
        history.start(1, 300, RuntimeDiagnostics.Stage.SQL_TEXT_LARGE_READ, 2048)
        assertFalse(history.overlapping(1, 150, 190).has("CHECKPOINT_ENCODE"))
    }

    private fun memoryFrame(start: Long, duration: Long = 40_000_000L) =
        PerformanceFrame(start, duration, 16_666_667L, 60.0, LongArray(9), 0, false)

    @Test fun nativeGaugeIsOptionalThrottledAndNeverAnArtDelta() {
        var now = 2_000_000_000L
        var calls = 0
        val evidence = FrameMemoryEvidence(FrameWorkHistory(), read = { 5L }, clock = { now },
            nativeAllocated = { if (++calls == 1) 1234L else error("unavailable") })
        fun sample(): JSONObject {
            val frame = memoryFrame(now - 60_000_000L)
            evidence.observe(1, 1, "chat", frame)
            return checkNotNull(frame.memoryEvidence)
        }
        val first = sample()
        assertEquals(1234L, first.getLong("native_heap_allocated_bytes"))
        assertEquals(now, first.getLong("native_sample_ns"))
        evidence.observe(1, 1, "chat", memoryFrame(now - 60_000_000L))
        assertEquals(1, calls)
        now += 250_000_000L
        val next = sample()
        assertEquals(2, calls)
        assertFalse(next.has("native_heap_allocated_bytes"))
        assertFalse(next.getJSONObject("process_delta").has("native_heap_allocated_bytes"))
    }

    @Test fun selectedBuffersRequireBracketingSamplesAndTheSamePressureOwner() {
        var now = 1_000_000_000L
        var owner: CheckpointPressure? = CheckpointPressure()
        val evidence = FrameMemoryEvidence(FrameWorkHistory(), read = { null }, clock = { now },
            nativeAllocated = { -1L }, pressure = { owner })
        fun report(age: Long = 60_000_000L, epoch: Long = 1L): org.json.JSONObject {
            val frame = memoryFrame(now - age)
            evidence.observe(epoch, 8, "chat/chat-scroll=drag", frame)
            return checkNotNull(frame.memoryEvidence)
        }
        val key = "selected_buffer_bytes_delta"
        assertFalse(report().has(key))
        now += 150_000_000L
        checkNotNull(owner).apply {
            freshPayloadBytes.addAndGet(513)
            reusedColumnBytes.addAndGet(202)
            freshScratchBytes.addAndGet(83)
            measuredHistorySlabBytes.addAndGet(65536)
            measuredHistoryWitnessBytes.addAndGet(2345678)
        }
        val frame = report()
        assertFalse(frame.has("process_delta"))
        val sums = frame.getJSONObject(key)
        assertEquals(513L, sums.getLong("new_payload"))
        assertEquals(202L, sums.getLong("reused_column"))
        assertEquals(83L, sums.getLong("new_restore"))
        assertEquals(65536L, sums.getLong("history_slab"))
        assertEquals(2345678L, sums.getLong("history_witness"))
        now += 150_000_000L
        assertFalse(report(age = 160_000_000L).has(key))
        now += 150_000_000L
        owner = CheckpointPressure().apply { freshPayloadBytes.set(10000) }
        assertFalse(report().has(key))
        now += 150_000_000L
        assertFalse(report(epoch = 2L).has(key))
        now += 150_000_000L
        owner = null
        assertFalse(report(epoch = 2L).has(key))
    }

    @Test fun frameMemorySamplesBracketTheFrameAndOnlyEmitMonotonicProcessCounters() {
        val history = FrameWorkHistory()
        history.start(7, 1_020_000_000L, RuntimeDiagnostics.Stage.SQL_TEXT_LARGE_READ, 4096, 3)!!.end = 1_060_000_000L
        var now = 1_000_000_000L
        var value = 100L
        var calls = 0
        val evidence = FrameMemoryEvidence(history, read = { key ->
            calls++
            when (key) {
                "art.gc.bytes-freed" -> null
                "art.gc.blocking-gc-time" -> if (value > 100) 99L else 100L
                else -> value
            }
        }, clock = { now })
        val baseline = memoryFrame(900_000_000L, 1_000_000L)
        evidence.observe(1, 7, "chat", baseline)
        assertNull(baseline.memoryEvidence)
        now = 1_080_000_000L; value = 130
        val frame = memoryFrame(1_025_000_000L)
        evidence.observe(1, 7, "chat/chat-scroll=scroll", frame)
        val row = frame.memoryEvidence!!
        assertEquals(1_000_000_000L, row.getLong("since_ns"))
        assertEquals(1_000_000_000L, row.getLong("since_sample_end_ns"))
        assertEquals(now, row.getLong("sample_start_ns"))
        assertEquals(now, row.getLong("sample_ns"))
        val delta = row.getJSONObject("process_delta")
        assertEquals(30L, delta.getLong("art.gc.bytes-allocated"))
        assertFalse(delta.has("art.gc.bytes-freed"))
        assertFalse(delta.has("art.gc.blocking-gc-time"))
        assertEquals("[1,1,4096,0]", row.getJSONObject("observed_overlaps_count_sized_sum_open")
            .getJSONArray("SQL_TEXT_LARGE_READ_3").toString())
        val limited = memoryFrame(1_060_000_000L)
        now += 10_000_000L
        evidence.observe(1, 7, "chat-sidebar", limited)
        assertNull(limited.memoryEvidence)
        assertEquals(12, calls)
        now += 200_000_000L
        val otherPage = memoryFrame(now - 50_000_000L)
        evidence.observe(1, 7, "settings", otherPage)
        assertNull(otherPage.memoryEvidence)
        assertEquals(12, calls)
    }

    @Test fun navigationMemoryEvidenceFollowsTheMovingPageOnlyAndKeepsTheSharedThrottle() {
        var now = 2_000_000_000L
        var reads = 0
        val evidence = FrameMemoryEvidence(FrameWorkHistory(), read = { ++reads; 1L }, clock = { now })
        fun observe(page: String): JSONObject? {
            val frame = memoryFrame(now - 45_000_000L)
            evidence.observe(1, 1, page, frame)
            return frame.memoryEvidence
        }
        assertNull(observe("settings/navigation=idle"))
        assertEquals(0, reads)
        assertNotNull(observe("settings/navigation=forward"))
        now += 10_000_000L
        assertNull(observe("chat/navigation=return"))
        assertEquals(6, reads)
        now += 150_000_000L
        assertNotNull(observe("providers/navigation=drag"))
        now += 150_000_000L
        assertNotNull(observe("settings/navigation=return"))
        assertEquals(18, reads)
    }

    @Test fun frameMemoryOmitsDeltasWithoutABaselineOrAcrossEpochsAndDelayedCallbacks() {
        var now = 2_000_000_000L
        val evidence = FrameMemoryEvidence(FrameWorkHistory(), read = { 100L }, clock = { now })
        fun observe(epoch: Long = 1, runtime: Long = 7, start: Long = now - 50_000_000L): JSONObject {
            val frame = memoryFrame(start)
            evidence.observe(epoch, runtime, "chat-sidebar/sidebar-list=scroll", frame)
            return frame.memoryEvidence!!
        }
        assertFalse(observe().has("process_delta"))
        now += 200_000_000L
        assertFalse(observe(epoch = 2).has("process_delta"))
        now += 200_000_000L
        assertFalse(observe(epoch = 2, runtime = 8).has("process_delta"))
        now += 200_000_000L
        assertFalse(observe(epoch = 2, runtime = 8, start = now - 300_000_000L).has("process_delta"))
        now += 2_000_000_000L
        assertFalse(observe(epoch = 2, runtime = 8).has("process_delta"))
    }

    @Test fun frameMemoryEvidenceKeepsItsExactFrameIndexInBatchOutput() {
        val output = mutableListOf<JSONObject>()
        val batch = PerformanceFrameBatch({ _, row -> output += row })
        batch.add(1, "chat", memoryFrame(1_000_000_000L, 1_000_000L))
        val sampled = memoryFrame(1_020_000_000L)
        sampled.memoryEvidence = JSONObject().put("sample_ns", 1_070_000_000L)
        batch.add(1, "chat", sampled)
        batch.flush("test")
        assertEquals(1, output.size)
        val rows = output.single().getJSONArray("memory_samples_by_frame")
        assertEquals(1, rows.length())
        assertEquals(1, rows.getJSONArray(0).getInt(0))
        assertEquals(1_070_000_000L, rows.getJSONArray(0).getJSONObject(1).getLong("sample_ns"))
    }

}
