package app.daiyu.android.diagnostics

import app.daiyu.android.ChatController.PreparationRevocation
import app.daiyu.android.ImageSendCancellationSource
import app.daiyu.android.ImageSendHandle
import app.daiyu.android.domain.*
import app.daiyu.android.media.ImageAttachmentOwner
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class RuntimeDiagnosticsTest {
    @Test fun heapPeakAndLaterBlockingWindowSurviveIndependentRingWraps() {
        val cap = 1L shl 42 // synthetic samples above any real heap on the JVM runner
        val trace = HeapPeakTrace(4, 17, cap)
        val counters = LongArray(6)
        var time = 0L
        fun tick(heap: Long, blocking: Long) {
            time += 40_000_000L
            counters[4] = blocking
            trace.sample(time, time + 300, heap, -1, counters)
        }
        repeat(137) { tick(100, 8) }
        assertNull(trace.report())
        trace.runtime(RuntimeDiagnostics.Stage.TOOL_EXECUTION, RuntimeDiagnostics.Code.BEGIN, 18, 123456789, 912345678)
        trace.runtime(RuntimeDiagnostics.Stage.SQL_TEXT_LARGE_READ, RuntimeDiagnostics.Code.BEGIN, 19, 1000000, 3)
        val token = trace.beginSite(HeapSite.NEW_HISTORY_WITNESS, 1000000, 3)
        tick(cap - 10, 8)
        trace.endSite(token, HeapSite.NEW_HISTORY_WITNESS, 1000000, 3, true)
        trace.runtime(RuntimeDiagnostics.Stage.SQL_TEXT_LARGE_READ, RuntimeDiagnostics.Code.END, 19, 1000000, 3, true)
        trace.runtime(RuntimeDiagnostics.Stage.TOOL_EXECUTION, RuntimeDiagnostics.Code.END, 18, 123456789, 912345678, true)
        repeat(300) { trace.frameSample(); tick(50, 8) }
        tick(75, 9)
        repeat(300) { trace.frameSample(); tick(20, 9) }
        val report = checkNotNull(trace.report())
        val peak = report.windows[0]
        assertEquals(cap - 10, peak.heap)
        val events = peak.events.toList().chunked(HeapPeakTrace.EVENT_WIDTH)
        assertEquals(43, events.size)
        assertEquals(19L, events[2][10]); assertEquals(3L, events[2][8])
        assertEquals(token, events[2][6]); assertEquals(token, events[3][6])
        assertEquals(HeapPeakTrace.Kind.SITE_DONE.ordinal.toLong(), events[3][4])
        assertEquals(0L, events[6][9]); assertEquals(0L, events[6][10])
        val samples = peak.samples.toList().chunked(HeapPeakTrace.SAMPLE_WIDTH)
        assertEquals(60, samples.size); assertEquals(peak.seq, samples[39][0])
        assertEquals(cap - 10, samples[39][3]); assertEquals(8L, samples.last()[11])
        assertEquals(2, java.lang.Long.bitCount(samples[39][5]))
        val later = report.windows[1]
        val art = later.samples.toList().chunked(HeapPeakTrace.SAMPLE_WIDTH)
        assertEquals(75L, later.heap); assertEquals(8L, art[38][11]); assertEquals(9L, art[39][11])
        assertEquals(0L, art[39][5]); assertEquals(later.seq, art[39][0]); assertTrue(peak.seq < later.seq)
        assertEquals(136 * HeapPeakTrace.EVENT_WIDTH, later.events.size)
        assertFalse(peak.events.contains(123456789L)); assertFalse(peak.events.contains(912345678L))
        tick(cap - 5, 9)
        assertEquals(cap - 5, trace.report()!!.windows[0].heap)
        assertEquals(later.seq, trace.report()!!.windows[1].seq)
    }

    @Test fun historyBatchPhasesOnlyReportAnonymousOverlapAndCloseOnFailure() {
        val trace = HeapPeakTrace(1, 17, 1L shl 42)
        val counters = LongArray(6)
        val stages = listOf(RuntimeDiagnostics.Stage.HISTORY_BATCH_CONTENT, RuntimeDiagnostics.Stage.HISTORY_BATCH_MARKDOWN,
            RuntimeDiagnostics.Stage.HISTORY_BATCH_LAYOUT, RuntimeDiagnostics.Stage.HISTORY_BATCH_MEDIA)
        stages.forEachIndexed { i, stage ->
            val token = trace.beginHistoryBatch(stage)
            assertTrue(token < 0)
            trace.sample(i * 10L, i * 10L + 1L, trace.limit + i, -1, counters)
            trace.endHistoryBatch(token, stage, done = i != stages.lastIndex)
        }
        trace.sample(40, 41, 0, -1, counters)
        val report = checkNotNull(trace.report())
        val window = report.windows[0]
        val samples = window.samples.toList().chunked(HeapPeakTrace.SAMPLE_WIDTH)
        val keys = report.json().getJSONArray("stage_keys_and_bits")
        val bits = (0 until keys.length()).filter { bit -> keys.getString(bit) in stages.map { it.name } }
        assertEquals(stages.size, bits.size)
        assertEquals(bits.map { 1L shl it } + 0L, samples.map { it[5] })
        val events = window.events.toList().chunked(HeapPeakTrace.EVENT_WIDTH)
        assertEquals(8, events.size)
        assertTrue(events.all { it[3] == 0L && it[7] == -1L && it[8] == 0L && it[10] == 0L })
        assertEquals(HeapPeakTrace.Kind.SPAN_FAILED.ordinal.toLong(), events.last()[4])
        assertEquals(events[6][6], events[7][6])
    }

    @Test fun numericSiteTotalsOutliveEventsWithoutDoubleCountingLogicalWorkOrReuse() {
        val trace = HeapPeakTrace(1, 17, 1L shl 42)
        val counts = LongArray(6)
        fun site(key: HeapSite, size: Int, field: Long = 0, ok: Boolean = true) {
            val token = trace.beginSite(key, size, field)
            trace.endSite(token, key, size, field, ok)
        }
        site(HeapSite.NEW_COLUMN, 100_000)
        site(HeapSite.REUSE_PAYLOAD, 300_000)
        site(HeapSite.NEW_RECEIPT_SCRATCH, 400_000)
        site(HeapSite.NEW_JSON_OUTPUT, 500_000)
        site(HeapSite.NEW_PAYLOAD, 900_000, ok = false)
        repeat(180) { site(HeapSite.NEW_SQL_SLAB, 65536, 10) }
        site(HeapSite.WORK_SQL_STRING, 700_000, 11)
        site(HeapSite.RANGE_COLUMN, 800_000, 1000000)
        repeat(40) { trace.sample(100, 105, 100, 0, counts) }
        trace.sample(200, 210, trace.limit, 0, counts)
        counts[4]++
        trace.sample(220, 225, 100, 0, counts)
        repeat(64) { trace.frameSample(); trace.sample(230, 240, 100, 0, counts) }
        val report = checkNotNull(trace.report())
        for (window in report.windows) {
            val rows = window.events.toList().chunked(HeapPeakTrace.EVENT_WIDTH)
            assertEquals(136, rows.size)
            assertEquals(listOf(10L, 11L, 11L, 0L, 0L), rows.take(96).takeLast(5).map { it[8] })
            val samples = window.samples.toList().chunked(HeapPeakTrace.SAMPLE_WIDTH)
            assertEquals(60, samples.size)
            assertEquals(listOf(100000L, 180L * 65536, 400000L, 500000L, 300000L, 1L), samples.last().drop(13))
        }
        val root = Files.createTempDirectory("both-peak-windows").toFile()
        try {
            val files = HeapPeakFiles()
            assertTrue(files.save(root, trace) { true })
            assertTrue(root.listFiles()!!.single().length() < 48L * 1024)
            val disk = HeapPeakFiles().export(root, null).getJSONObject(0)
            for (name in listOf("high_water", "last_process_blocking_gc_increase")) {
                val saved = disk.getJSONObject(name).getJSONArray("samples")
                assertEquals(60, saved.length())
                assertEquals(180L * 65536, saved.getJSONArray(59).getLong(14))
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun missingOrResetArtCountersDoNotInventBlockingAndDirectoryIsBounded() {
        val root = Files.createTempDirectory("peak-files").toFile()
        val files = HeapPeakFiles()
        try {
            for (epoch in 1L..4L) {
                val trace = HeapPeakTrace(epoch, 36, 1L shl 42)
                fun tick(n: Long) = trace.sample(100, 110, 50, -1, longArrayOf(1, 2, 3, 4, n, -1))
                tick(-1); tick(88); tick(1); tick(-1); tick(2)
                assertNull(trace.report())
                tick(3)
                assertTrue(files.save(root, trace) { true })
                repeat(100) { tick(3) }
                assertTrue(files.save(root, trace) { true })
                assertFalse(files.save(root, trace) { false })
                val data = files.export(root, trace.report())
                assertEquals(minOf(2L, epoch).toInt(), data.length())
            }
            val bytes = root.listFiles()!!
            assertEquals(2, bytes.size); assertTrue(bytes.all { it.length() < 48 * 1024 })
            val recovered = HeapPeakFiles().export(root, null)
            assertEquals(4L, recovered.getJSONObject(0).getLong("epoch"))
            assertEquals(3L, recovered.getJSONObject(1).getLong("epoch"))
            assertTrue(recovered.getJSONObject(0).has("last_process_blocking_gc_increase"))
            assertFalse(recovered.getJSONObject(0).has("high_water"))
            bytes.first { it.name.endsWith(".bin") }.writeText("invalid-private-file")
            assertEquals(1, files.export(root, null).length())
            assertFalse(files.export(root, null).toString().contains("invalid-private-file"))
            files.clear(root); assertEquals(0, files.export(root, null).length())
        } finally { root.deleteRecursively() }
    }

    @Test fun heapEvidenceUsesActualSqlBuffersWithoutBodiesAndClearIsAnEpochBarrier() {
        RuntimeDiagnostics.install(Files.createTempDirectory("heap-log").toFile())
        RuntimeDiagnostics.awaitWrites(); RuntimeDiagnostics.enabled = false; RuntimeDiagnostics.clear()
        try {
            assertNull(HeapPeaks.current)
            RuntimeDiagnostics.enabled = true
            val trace = checkNotNull(HeapPeaks.current)
            val n = app.daiyu.android.storage.SQLiteText.CHUNK_BYTES
            val sql = app.daiyu.android.storage.SQLiteText
            val result = sql.streamHistorySlabs(n, n.toLong(), {}, { slab, _, count ->
                slab.fill(65); count
            }) { input ->
                val scratch = CharArray(2048)
                var read = 0
                while (true) {
                    val count = input.read(scratch)
                    if (count < 0) break
                    read += count
                }
                read
            }
            assertEquals(n, result.value)
            assertEquals(n, result.witness!!.size)
            val failure = IllegalArgumentException("private-example-never-export")
            val caught = runCatching { heapSite<Unit>(HeapSite.NEW_PAYLOAD, n) { throw failure } }.exceptionOrNull()
            assertSame(failure, caught)
            trace.runtime(RuntimeDiagnostics.Stage.UI_DISPATCH, RuntimeDiagnostics.Code.DROPPED, 0, -1, -1)
            trace.sample(100, 120, trace.limit + 1, -1, LongArray(6))
            val report = RuntimeDiagnostics.exportHeapPeaks().getJSONObject(0)
            val peak = report.getJSONObject("high_water")
            val rows = peak.getJSONArray("events")
            fun count(kind: HeapPeakTrace.Kind, site: HeapSite, bytes: Int) = (0 until rows.length()).count { i ->
                val r = rows.getJSONArray(i)
                r.getInt(4) == kind.ordinal && r.getInt(5) == site.ordinal && r.getInt(7) == bytes
            }
            assertEquals(1, count(HeapPeakTrace.Kind.SITE_DONE, HeapSite.NEW_HISTORY_WITNESS, n))
            assertEquals(1, count(HeapPeakTrace.Kind.SITE_DONE, HeapSite.NEW_HISTORY_SLAB, 65536))
            assertEquals(1, count(HeapPeakTrace.Kind.SITE_FAILED, HeapSite.NEW_PAYLOAD, n))
            assertEquals(0, count(HeapPeakTrace.Kind.SITE_DONE, HeapSite.NEW_PAYLOAD, n))
            assertEquals(1L, rows.getJSONArray(rows.length() - 1).getLong(11))
            assertFalse(report.toString().contains("private-example")); assertFalse(report.toString().contains("AAAAAAAA"))
            RuntimeDiagnostics.clear()
            trace.sample(121, 130, trace.limit + 2, 0, LongArray(6))
            assertNotSame(trace, HeapPeaks.current); assertEquals(0, RuntimeDiagnostics.exportHeapPeaks().length())
            RuntimeDiagnostics.enabled = false
            assertNull(HeapPeaks.current)
        } finally { RuntimeDiagnostics.enabled = false; RuntimeDiagnostics.clear() }
    }

    @Test fun archiveToolFailuresAreRetainedWithoutArgumentsOrExceptionText() {
        RuntimeDiagnostics.install(Files.createTempDirectory("archive-tool-failure").toFile())
        val root = installedTraceRoot()
        val retained = root.resolve("archive-tool-failures.jsonl")
        RuntimeDiagnostics.awaitWrites(); RuntimeDiagnostics.clear(); RuntimeDiagnostics.enabled = false
        try {
            RuntimeDiagnostics.enabled = true
            RuntimeDiagnostics.archiveToolFailure("read_compacted_history", IllegalArgumentException("private-archive-id"))
            RuntimeDiagnostics.archiveToolFailure("context_archive_page", java.io.IOException("private-file-name"))
            RuntimeDiagnostics.awaitWrites()
            val rows = retained.readLines()
            assertEquals(2, rows.size)
            val history = org.json.JSONObject(rows[0])
            assertEquals("ARCHIVE_TOOL_COMPACTED_READ", history.getString("stage"))
            assertEquals("REJECTED", history.getString("code"))
            val page = org.json.JSONObject(rows[1])
            assertEquals("ARCHIVE_TOOL_PAGE_READ", page.getString("stage"))
            assertEquals("FAILURE", page.getString("code"))
            val text = rows.joinToString("\n")
            assertFalse(text.contains("private-archive-id"))
            assertFalse(text.contains("private-file-name"))
        } finally { RuntimeDiagnostics.enabled = false; RuntimeDiagnostics.clear() }
    }

    // install() keeps the first directory for the process, including when another test installed it.
    private fun installedTraceRoot(): java.io.File =
        RuntimeDiagnostics::class.java.getDeclaredField("directory").apply { isAccessible = true }
            .get(RuntimeDiagnostics) as java.io.File

    @Test fun attachmentEntryDiagnosticsAreOptInBoundedAndSurviveTraceRotation() {
        RuntimeDiagnostics.install(Files.createTempDirectory("attachment-entry-trace").toFile())
        val root = installedTraceRoot()
        val retained = root.resolve("attachment-entries.jsonl")
        val file = RuntimeDiagnostics.AttachmentEntryRoute.FILE_PICKER
        val folder = RuntimeDiagnostics.AttachmentEntryRoute.FOLDER_PICKER
        val external = RuntimeDiagnostics.AttachmentEntryRoute.EXTERNAL_OPEN
        val click = RuntimeDiagnostics.AttachmentEntryPhase.SHEET_CLICK
        val blocked = RuntimeDiagnostics.AttachmentEntryPhase.CHAT_BLOCKED
        val busy = RuntimeDiagnostics.AttachmentEntryReason.ACTIVE_RUN
        RuntimeDiagnostics.awaitWrites(); RuntimeDiagnostics.clear(); RuntimeDiagnostics.enabled = false
        try {
            RuntimeDiagnostics.attachmentEntry(file, click)
            RuntimeDiagnostics.awaitWrites()
            assertFalse(retained.exists())
            RuntimeDiagnostics.enabled = true
            repeat(48) { RuntimeDiagnostics.attachmentEntry(file, click, count = it) }
            RuntimeDiagnostics.attachmentEntry(folder, RuntimeDiagnostics.AttachmentEntryPhase.LAUNCH_REQUESTED)
            RuntimeDiagnostics.attachmentEntry(external, blocked, busy, 1)
            RuntimeDiagnostics.awaitWrites()
            val withRing = RuntimeDiagnostics.export()
            assertEquals(50, withRing.length()) // Same entry in the main ring and retained file must not be duplicated.
            for (index in 0..2) root.resolve("trace-$index.jsonl").delete()
            val rows = RuntimeDiagnostics.export()
            assertEquals(48, rows.length())
            for (index in 0..47) assertEquals("ATTACHMENT_ENTRY", rows.getJSONObject(index).getString("stage"))
            assertEquals(folder.name, rows.getJSONObject(46).getJSONObject("attachment").getString("route"))
            val detail = rows.getJSONObject(47).getJSONObject("attachment")
            assertEquals(setOf("route", "phase", "reason", "count"), detail.keys().asSequence().toSet())
            assertEquals(external.name, detail.getString("route"))
            assertEquals(blocked.name, detail.getString("phase"))
            assertEquals(busy.name, detail.getString("reason"))
            assertEquals(1, detail.getInt("count"))
            RuntimeDiagnostics.clear()
            assertFalse(retained.exists())
            assertEquals(0, RuntimeDiagnostics.export().length())
        } finally { RuntimeDiagnostics.enabled = false; RuntimeDiagnostics.clear() }
    }

    @Test fun sampledToolCardOutcomesSurviveTraceRotationWithoutRetainingTextHaptics() {
        RuntimeDiagnostics.install(Files.createTempDirectory("tool-card-haptics").toFile())
        val root = installedTraceRoot()
        RuntimeDiagnostics.awaitWrites(); RuntimeDiagnostics.clear(); RuntimeDiagnostics.enabled = false
        val stage = RuntimeDiagnostics.Stage.REPLY_HAPTIC
        val draw = RuntimeDiagnostics.Code.TOOL_CARD_DRAW
        val skipped = RuntimeDiagnostics.Code.TOOL_CARD_MOTOR_SKIPPED
        try {
            RuntimeDiagnostics.event(stage, draw)
            RuntimeDiagnostics.enabled = true
            RuntimeDiagnostics.event(stage, skipped)
            RuntimeDiagnostics.event(stage, RuntimeDiagnostics.Code.INK_DRAW)
            RuntimeDiagnostics.awaitWrites()
            for (index in 0..2) root.resolve("trace-$index.jsonl").delete()
            val rows = RuntimeDiagnostics.export()
            assertEquals(1, rows.length())
            assertEquals(skipped.name, rows.getJSONObject(0).getString("code"))
            assertTrue(root.resolve("tool-card-haptics.jsonl").isFile)
            RuntimeDiagnostics.clear()
            assertFalse(root.resolve("tool-card-haptics.jsonl").exists())
        } finally { RuntimeDiagnostics.enabled = false; RuntimeDiagnostics.clear() }
    }

    @Test fun genericUiFailureTraceIsOptInRetainedAndSanitized() {
        RuntimeDiagnostics.install(Files.createTempDirectory("ui-operation-failures").toFile())
        val root = installedTraceRoot()
        val retained = root.resolve("ui-operation-failures.jsonl")
        val failure = IllegalStateException("private failure message", IllegalArgumentException("private cause")).apply {
            stackTrace = arrayOf(StackTraceElement("app.daiyu.android.MainActivity", "selectPaneConversation", "PrivateFile.kt", 123))
        }
        val read = RuntimeDiagnostics.UiOperationStep.PANE_READ
        val busy = RuntimeDiagnostics.UiOperationStep.GUARD_DATA_BUSY
        RuntimeDiagnostics.awaitWrites(); RuntimeDiagnostics.clear(); RuntimeDiagnostics.enabled = false
        try {
            RuntimeDiagnostics.uiOperationFailure(read, failure)
            RuntimeDiagnostics.awaitWrites()
            assertFalse(retained.exists())
            RuntimeDiagnostics.enabled = true
            repeat(8) { RuntimeDiagnostics.uiOperationFailure(read, failure) }
            RuntimeDiagnostics.uiOperationFailure(busy, failure)
            RuntimeDiagnostics.awaitWrites()
            assertEquals(9, RuntimeDiagnostics.export().length())
            for (index in 0..2) root.resolve("trace-$index.jsonl").delete()
            val rows = RuntimeDiagnostics.export()
            assertEquals(8, rows.length())
            assertEquals("UI_OP_PANE_READ", rows.getJSONObject(0).getString("code"))
            val last = rows.getJSONObject(7)
            assertEquals("UI_OPERATION_FAILURE", last.getString("stage"))
            assertEquals("UI_OP_GUARD_DATA_BUSY", last.getString("code"))
            assertEquals("java.lang.IllegalStateException", last.getString("exception_type"))
            assertEquals(123, last.getJSONArray("frames").getJSONObject(0).getInt("line"))
            for (secret in listOf("private failure message", "private cause", "PrivateFile.kt")) {
                assertFalse(rows.toString().contains(secret))
            }
            RuntimeDiagnostics.clear()
            assertFalse(retained.exists())
            assertEquals(0, RuntimeDiagnostics.export().length())
        } finally { RuntimeDiagnostics.enabled = false; RuntimeDiagnostics.clear() }
    }

    @Test fun caughtRunSliceFailureSurvivesTraceChurnWithoutExceptionMessages() {
        RuntimeDiagnostics.install(Files.createTempDirectory("run-slice-failures").toFile())
        RuntimeDiagnostics.awaitWrites(); RuntimeDiagnostics.clear(); RuntimeDiagnostics.enabled = true
        try {
            val cause = OutOfMemoryError("private payload").apply {
                stackTrace = arrayOf(StackTraceElement("app.daiyu.android.storage.SQLiteRuntimeStore", "commit", "Source.kt", 158))
            }
            val work = RuntimeDiagnostics.begin(RuntimeDiagnostics.Stage.SQL_TEXT_LARGE_READ, revision = 2, size = 540872)
            try { RuntimeDiagnostics.runSliceFailure(PersistenceException(cause)) } finally { work.end() }
            RuntimeDiagnostics.awaitWrites()
            repeat(8) {
                repeat(48) { RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.UI_DISPATCH, RuntimeDiagnostics.Code.END) }
                RuntimeDiagnostics.awaitWrites()
            }
            val exported = RuntimeDiagnostics.export()
            val row = (0 until exported.length()).map(exported::getJSONObject)
                .single { it.optString("stage") == "RUN_SLICE_FAILURE" }
            assertEquals("OOM", row.getString("code"))
            val live = row.getJSONArray("oom_active")
            assertEquals(1, live.length())
            assertEquals("SQL_TEXT_LARGE_READ", live.getJSONArray(0).getString(0))
            assertEquals(540872L, live.getJSONArray(0).getLong(3))
            val group = row.getJSONObject("oom_overlap_10s").getJSONArray("SQL_TEXT_LARGE_READ_2")
            assertEquals(540872L, group.getLong(2))
            assertEquals(1L, group.getLong(3))
            assertEquals("commit", row.getJSONArray("frames").getJSONObject(0).getString("method"))
            assertFalse(row.toString().contains("private payload"))
            RuntimeDiagnostics.clear()
            assertEquals(0, RuntimeDiagnostics.export().length())
        } finally { RuntimeDiagnostics.enabled = false; RuntimeDiagnostics.clear() }
    }

    @Test fun contextCancellationDistinguishesImageRevocationAndWorkerInterruptAfterRingRotation() {
        RuntimeDiagnostics.install(Files.createTempDirectory("send-context-cancellations").toFile())
        val directory = installedTraceRoot()
        val retained = directory.resolve("send-context-cancellations.jsonl")
        RuntimeDiagnostics.awaitWrites(); RuntimeDiagnostics.clear(); RuntimeDiagnostics.enabled = false
        try {
            val handle = ImageSendHandle(ImageAttachmentOwner("private-chat", "private-editor"), 1)
            assertTrue(handle.cancel(ImageSendCancellationSource.CHAT_HIDDEN))
            assertTrue(handle.cancel(ImageSendCancellationSource.HOST_CLOSED))
            assertFalse(handle.beginCommit())
            val failure = CancellationException("private payload").apply {
                stackTrace = arrayOf(StackTraceElement("app.daiyu.android.context.ContextPreparationCoordinator", "freeze", "Source.kt", 117))
            }
            RuntimeDiagnostics.sendContextCancellation(failure, null, handle.firstCancellationSource(), true, false)
            RuntimeDiagnostics.awaitWrites()
            assertFalse(retained.exists())
            RuntimeDiagnostics.enabled = true
            RuntimeDiagnostics.sendContextCancellation(failure, null, handle.firstCancellationSource(), true, false)
            RuntimeDiagnostics.sendContextCancellation(failure, PreparationRevocation.EXECUTION_LEASE, null, true, false)
            RuntimeDiagnostics.sendContextCancellation(failure, null, null, false, true)
            RuntimeDiagnostics.awaitWrites()
            assertEquals(3, RuntimeDiagnostics.export().length()) // No duplicates between ring and retained rows.
            for (index in 0..2) directory.resolve("trace-$index.jsonl").delete()
            val rows = RuntimeDiagnostics.export()
            assertEquals(3, rows.length())
            val imageRow = rows.getJSONObject(0)
            val image = imageRow.getJSONObject("send_cancellation")
            assertEquals("SEND_CONTEXT_CANCELLATION", imageRow.getString("stage"))
            assertEquals("CANCELLED", imageRow.getString("failure_kind"))
            assertEquals("freeze", imageRow.getJSONArray("frames").getJSONObject(0).getString("method"))
            assertEquals("CHAT_HIDDEN", image.getString("image_source"))
            assertTrue(image.getBoolean("token_cancelled"))
            assertFalse(image.getBoolean("worker_interrupted"))
            assertEquals("EXECUTION_LEASE", rows.getJSONObject(1).getJSONObject("send_cancellation").getString("revocation"))
            val interrupt = rows.getJSONObject(2).getJSONObject("send_cancellation")
            assertTrue(interrupt.getBoolean("worker_interrupted"))
            assertFalse(interrupt.getBoolean("token_cancelled"))
            for (secret in listOf("private-chat", "private-editor", "private payload")) assertFalse(rows.toString().contains(secret))
            RuntimeDiagnostics.clear()
            assertFalse(retained.exists())
        } finally { RuntimeDiagnostics.enabled = false; RuntimeDiagnostics.clear() }
    }

    @Test fun conversationDeleteRejectionSurvivesRingRotationWithoutConversationIdentity() {
        RuntimeDiagnostics.install(Files.createTempDirectory("conversation-delete-failures").toFile())
        val directory = installedTraceRoot()
        RuntimeDiagnostics.awaitWrites(); RuntimeDiagnostics.clear(); RuntimeDiagnostics.enabled = false
        try {
            RuntimeDiagnostics.conversationDeleteBlocked(RuntimeDiagnostics.ConversationDeleteBlock.GUI_ENTRY, 3)
            RuntimeDiagnostics.enabled = true
            RuntimeDiagnostics.conversationDeleteBlocked(RuntimeDiagnostics.ConversationDeleteBlock.PREPARATION, 2)
            RuntimeDiagnostics.awaitWrites()
            for (index in 0..2) directory.resolve("trace-$index.jsonl").delete()
            val exported = RuntimeDiagnostics.export()
            val row = (0 until exported.length()).map(exported::getJSONObject)
                .single { it.optString("stage") == "CONVERSATION_DELETE" }
            assertEquals("DELETE_GLOBAL_BUSY", row.getString("code"))
            assertEquals("PREPARATION", row.getString("deletion_blocker"))
            assertEquals(2L, row.getLong("bytes_or_size"))
            assertFalse(row.has("reason"))
            assertFalse(row.has("conversation_id"))
            assertTrue(directory.resolve("conversation-delete-failures.jsonl").isFile)
            RuntimeDiagnostics.clear()
            assertEquals(0, RuntimeDiagnostics.export().length())
            assertFalse(directory.resolve("conversation-delete-failures.jsonl").exists())
        } finally { RuntimeDiagnostics.enabled = false; RuntimeDiagnostics.clear() }
    }

    @Test fun imagePreparationTimingsSurviveRingRotationAndAreClearedWithDiagnostics() {
        RuntimeDiagnostics.install(Files.createTempDirectory("image-send-timings").toFile())
        val directory = installedTraceRoot()
        RuntimeDiagnostics.awaitWrites(); RuntimeDiagnostics.clear(); RuntimeDiagnostics.enabled = false
        try {
            assertEquals("unchanged", RuntimeDiagnostics.measureImageSendPreparation(1L, 1L) { timings ->
                assertNull(timings)
                "unchanged"
            })
            RuntimeDiagnostics.enabled = true
            repeat(10) { revision ->
                RuntimeDiagnostics.measureImageSendPreparation(revision + 10L, 2L) { timings ->
                    val trace = checkNotNull(timings)
                    trace.reached(RuntimeDiagnostics.ImageSendMilestone.CONTEXT_READY)
                    trace.reached(RuntimeDiagnostics.ImageSendMilestone.HISTORY_VERIFY_END)
                }
                RuntimeDiagnostics.awaitWrites()
            }
            // Simulate all three fast trace slots having aged out without flooding the async writer.
            for (index in 0..2) directory.resolve("trace-$index.jsonl").delete()
            val exported = RuntimeDiagnostics.export()
            assertEquals(8, exported.length())
            val row = exported.getJSONObject(7)
            assertEquals("IMAGE_SEND_PREPARE", row.getString("stage"))
            assertEquals("END", row.getString("code"))
            assertFalse(row.has("image_send_acceptance_rejection"))
            assertEquals(19L, row.getLong("revision_or_count"))
            assertEquals(2L, row.getLong("bytes_or_size"))
            val marks = row.getJSONObject("image_send_through_ms")
            assertEquals(setOf("CONTEXT_READY", "HISTORY_VERIFY_END"), marks.keys().asSequence().toSet())
            assertTrue(marks.getLong("CONTEXT_READY") in 0L..marks.getLong("HISTORY_VERIFY_END"))
            assertTrue(marks.getLong("HISTORY_VERIFY_END") <= row.getLong("elapsed_ms"))
            RuntimeDiagnostics.clear()
            assertEquals(0, RuntimeDiagnostics.export().length())
        } finally { RuntimeDiagnostics.enabled = false; RuntimeDiagnostics.clear() }
    }

    @Test fun imageAcceptanceRejectionKeepsOnlyFixedReasonAndFirstCancellationSourcesAfterRotation() {
        RuntimeDiagnostics.install(Files.createTempDirectory("image-send-acceptance").toFile())
        val directory = installedTraceRoot()
        RuntimeDiagnostics.awaitWrites(); RuntimeDiagnostics.clear(); RuntimeDiagnostics.enabled = true
        try {
            val result = RuntimeDiagnostics.measureImageSendPreparation(6510L, 3L) { timing ->
                val trace = checkNotNull(timing)
                trace.reached(RuntimeDiagnostics.ImageSendMilestone.RESOURCES_READY)
                trace.blocked(RuntimeDiagnostics.ImageAcceptanceBlock.PREPARATION_REVOKED,
                    PreparationRevocation.CONTEXT_VISIT, ImageSendCancellationSource.CHAT_HIDDEN)
                trace.blocked(RuntimeDiagnostics.ImageAcceptanceBlock.TOKEN_CANCELLED)
                "unchanged"
            }
            assertEquals("unchanged", result)
            RuntimeDiagnostics.awaitWrites()
            for (index in 0..2) directory.resolve("trace-$index.jsonl").delete()
            val exported = RuntimeDiagnostics.export()
            assertEquals(1, exported.length())
            val row = exported.getJSONObject(0)
            assertEquals("IMAGE_SEND_PREPARE", row.getString("stage"))
            assertEquals("REJECTED", row.getString("code"))
            val detail = row.getJSONObject("image_send_acceptance_rejection")
            assertEquals(setOf("reason", "revocation", "image_source"), detail.keys().asSequence().toSet())
            assertEquals("PREPARATION_REVOKED", detail.getString("reason"))
            assertEquals("CONTEXT_VISIT", detail.getString("revocation"))
            assertEquals("CHAT_HIDDEN", detail.getString("image_source"))
            val marks = row.getJSONObject("image_send_through_ms")
            assertTrue(marks.has("RESOURCES_READY"))
            assertFalse(marks.has("ACCEPTANCE_START"))
        } finally { RuntimeDiagnostics.enabled = false; RuntimeDiagnostics.clear() }
    }

    @Test fun processIdentityKeepsEventsOnJvmAndSurvivesTraceClears() {
        RuntimeDiagnostics.install(Files.createTempDirectory("runtime-process-identity").toFile())
        RuntimeDiagnostics.awaitWrites(); RuntimeDiagnostics.clear(); RuntimeDiagnostics.enabled = true
        try {
            RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.SUMMARY_TOTAL, RuntimeDiagnostics.Code.BEGIN)
            RuntimeDiagnostics.awaitWrites()
            val first = RuntimeDiagnostics.export()
            assertEquals(1, first.length())
            val identity = first.getJSONObject(0)
            assertEquals(-1, identity.getInt("process_id")) // No Android process service on the JVM.
            val started = identity.getLong("process_started_ns")
            RuntimeDiagnostics.clear()
            RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.HISTORY_RECEIPT, RuntimeDiagnostics.Code.CHAT_HISTORY_READ)
            RuntimeDiagnostics.awaitWrites()
            val second = RuntimeDiagnostics.export()
            assertEquals(1, second.length())
            assertEquals(identity.getInt("process_id"), second.getJSONObject(0).getInt("process_id"))
            assertEquals(started, second.getJSONObject(0).getLong("process_started_ns"))
        } finally { RuntimeDiagnostics.enabled = false; RuntimeDiagnostics.clear() }
    }

    @Test fun popupRequestsKeepTheirOwnTimestampAndEpochWithoutOpeningACapture() {
        RuntimeDiagnostics.install(Files.createTempDirectory("runtime-popup-request").toFile())
        RuntimeDiagnostics.awaitWrites(); RuntimeDiagnostics.clear(); RuntimeDiagnostics.enabled = false
        try {
            val epoch = RuntimeDiagnostics.backEpoch()
            val token = PopupPerformance.capture.recorder.compositionToken()
            RuntimeDiagnostics.popupRequest(PopupPerformanceCapture.Type.ASSISTANT_PICKER, epoch, 123L)
            RuntimeDiagnostics.popupRequest(PopupPerformanceCapture.Type.MODEL_PICKER, epoch, 456L)
            RuntimeDiagnostics.awaitWrites()
            val rows = RuntimeDiagnostics.export()
            assertEquals(2, rows.length())
            for (index in 0..1) {
                val row = rows.getJSONObject(index)
                assertEquals("POPUP_PERFORMANCE", row.getString("stage"))
                assertEquals("OPEN_REQUEST", row.getString("code"))
                assertEquals(if (index == 0) "ASSISTANT_PICKER" else "MODEL_PICKER", row.getString("kind"))
                assertEquals(if (index == 0) 123L else 456L, row.getLong("event_ns"))
                assertFalse(row.has("sampling_start")); assertFalse(row.has("opened_ns"))
                assertFalse(row.has("text")); assertFalse(row.has("host"))
            }
            assertEquals(token, PopupPerformance.capture.recorder.compositionToken())
            RuntimeDiagnostics.clear()
            RuntimeDiagnostics.popupRequest(PopupPerformanceCapture.Type.ASSISTANT_PICKER, epoch, 789L)
            RuntimeDiagnostics.awaitWrites(); assertEquals(0, RuntimeDiagnostics.export().length())
        } finally { RuntimeDiagnostics.enabled = false; RuntimeDiagnostics.clear() }
    }

    @Test fun presentationBreadcrumbsAreNumericAndAvailableWithoutVerboseTracing() {
        RuntimeDiagnostics.install(Files.createTempDirectory("chat-presentation").toFile())
        RuntimeDiagnostics.awaitWrites(); RuntimeDiagnostics.clear(); RuntimeDiagnostics.enabled = false
        try {
            RuntimeDiagnostics.chatPresentation(ChatPresentationPhase.PAGE, 23,
                ChatPresentationSnapshot(511, rows = 17, width = 320, height = 480, missing = 2, epoch = 3, parent = 4_294_967_307L))
            RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.MODEL_REQUEST, RuntimeDiagnostics.Code.BEGIN)
            RuntimeDiagnostics.awaitWrites()
            val rows = RuntimeDiagnostics.export()
            assertEquals(1, rows.length())
            val row = rows.getJSONObject(0)
            assertEquals("CHAT_PRESENTATION", row.getString("stage"))
            val detail = row.getJSONObject("presentation")
            assertEquals(setOf("phase", "visit", "flags", "rows", "width", "height", "missing", "epoch", "parent"),
                detail.keys().asSequence().toSet())
            assertEquals("PAGE", detail.getString("phase"))
            assertEquals(23, detail.getInt("visit")); assertEquals(511L, detail.getLong("flags"))
            assertEquals(17, detail.getInt("rows")); assertEquals(320, detail.getInt("width"))
            assertEquals(480, detail.getInt("height")); assertEquals(2, detail.getInt("missing"))
            assertEquals(3, detail.getInt("epoch")); assertEquals(4_294_967_307L, detail.getLong("parent"))
            for (key in detail.keys().asSequence().filter { it != "phase" }) assertTrue(detail.get(key) is Number)
            assertFalse(RuntimeDiagnostics.enabled)
        } finally { RuntimeDiagnostics.clear() }
    }

    @Test fun presentationTraceDeduplicatesPerPhaseButRetainsResumeAndGeometryTransitions() {
        val records = mutableListOf<Triple<ChatPresentationPhase, Int, ChatPresentationSnapshot>>()
        val trace = ChatPresentationTrace(7) { phase, visit, snapshot -> records += Triple(phase, visit, snapshot) }
        val initial = ChatPresentationSnapshot(255, 3, 320, 480, 1)
        repeat(1000) {
            trace.record(ChatPresentationPhase.PAGE, initial)
            trace.record(ChatPresentationPhase.LIST, initial)
            trace.record(ChatPresentationPhase.DRAW, initial)
        }
        assertEquals(3, records.size)
        val resumed = initial.copy(flags = initial.flags or 512L)
        trace.record(ChatPresentationPhase.PAGE, resumed)
        trace.record(ChatPresentationPhase.PAGE, resumed)
        trace.record(ChatPresentationPhase.LIST, initial.copy(missing = 0))
        trace.record(ChatPresentationPhase.DRAW, initial.copy(height = 500))
        trace.record(ChatPresentationPhase.PAGE, initial)
        assertEquals(7, records.size)
        assertTrue(records.all { it.second == 7 })
        assertEquals(listOf(initial, resumed, initial), records.filter { it.first == ChatPresentationPhase.PAGE }.map { it.third })
        val next = ChatPresentationTrace(8) { phase, visit, snapshot -> records += Triple(phase, visit, snapshot) }
        next.record(ChatPresentationPhase.PAGE, initial)
        assertEquals(8, records.size); assertEquals(8, records.last().second)
    }

    @Test fun identicalLayerDrawIsRecordedAgainAfterARealResumeEpoch() {
        val records = mutableListOf<Pair<ChatPresentationPhase, ChatPresentationSnapshot>>()
        val trace = ChatPresentationTrace(7) { phase, _, snapshot -> records += phase to snapshot }
        fun frame() {
            val snapshot = ChatPresentationSnapshot(2047, width = 320, height = 640, epoch = trace.epoch, parent = 9)
            trace.record(ChatPresentationPhase.RECORD, snapshot)
            trace.record(ChatPresentationPhase.DRAW, snapshot)
        }
        repeat(1000) { frame() }
        assertEquals(2, records.size)
        trace.nextEpoch()
        repeat(1000) { frame() }
        assertEquals(4, records.size)
        assertEquals(listOf(0, 0, 1, 1), records.map { it.second.epoch })
        assertTrue(records.all { it.second.parent == 9L })
    }

    @Test fun attachmentRemovalIsTraceableWithoutVerboseTracingAndNeverLogsSourceNames() {
        RuntimeDiagnostics.install(Files.createTempDirectory("attachment-trace").toFile())
        RuntimeDiagnostics.awaitWrites(); RuntimeDiagnostics.clear(); RuntimeDiagnostics.enabled = false
        try {
            val secret = "content://private/password-canary.txt"
            RuntimeDiagnostics.composerAttachments(RuntimeDiagnostics.AttachmentKind.REFERENCE,
                RuntimeDiagnostics.AttachmentPhase.REMOVE_APPLIED, "private-owner", 42, secret,
                listOf(secret, "survivor"), listOf("survivor"), accepted = true, persisted = true, visible = true)
            RuntimeDiagnostics.awaitWrites()
            val rows = RuntimeDiagnostics.export()
            assertEquals(1, rows.length())
            val row = rows.getJSONObject(0)
            assertEquals("COMPOSER_ATTACHMENT", row.getString("stage"))
            val detail = row.getJSONObject("attachment")
            assertEquals("REMOVE_APPLIED", detail.getString("phase"))
            assertEquals(42, detail.getLong("draft_revision"))
            assertEquals(2, detail.getInt("before_count")); assertEquals(1, detail.getInt("after_count"))
            assertEquals(detail.getJSONArray("before_keys").getString(1), detail.getJSONArray("after_keys").getString(0))
            assertTrue(detail.getBoolean("persisted")); assertTrue(detail.getBoolean("visible"))
            assertFalse(rows.toString().contains("canary")); assertFalse(rows.toString().contains("private-owner"))
            assertFalse(rows.toString().contains("survivor")); assertFalse(RuntimeDiagnostics.enabled)
        } finally { RuntimeDiagnostics.clear() }
    }

    @Test fun videoRemoveGateSeparatesCleanupAndPickerFromAnEnabledRemoveButton() {
        RuntimeDiagnostics.install(Files.createTempDirectory("video-remove-gate").toFile())
        RuntimeDiagnostics.awaitWrites(); RuntimeDiagnostics.clear(); RuntimeDiagnostics.enabled = false
        try {
            for ((recovering, pickerOpen) in listOf(true to false, false to true, false to false)) {
                RuntimeDiagnostics.videoRemoveGate(17, 2, routeEnabled = true, selectionBusy = false,
                    visible = true, fenced = false, storageFailed = false, recovering = recovering, pickerOpen = pickerOpen)
            }
            RuntimeDiagnostics.awaitWrites()
            val rows = RuntimeDiagnostics.export()
            assertEquals(3, rows.length())
            val gates = (0 until rows.length()).map { rows.getJSONObject(it).getJSONObject("attachment") }
            assertTrue(gates.all { it.getString("kind") == "VIDEO" && it.getString("phase") == "REMOVE_GATE" })
            assertTrue(gates[0].getBoolean("recovering_or_cleaning"))
            assertTrue(gates[1].getBoolean("picker_open"))
            assertEquals(listOf(false, false, true), gates.map { it.getBoolean("remove_enabled") })
        } finally { RuntimeDiagnostics.clear() }
    }

    @Test fun traceIsBoundedPairsFailuresAndNeverRecordsExceptionOrBusinessText() {
        RuntimeDiagnostics.install(Files.createTempDirectory("runtime-trace").toFile())
        RuntimeDiagnostics.awaitWrites()
        RuntimeDiagnostics.clear()
        RuntimeDiagnostics.enabled = true
        val failure = OutOfMemoryError("private-chat-screenshot-password-canary")
        assertSame(failure, assertThrows(OutOfMemoryError::class.java) {
            RuntimeDiagnostics.measure(RuntimeDiagnostics.Stage.CHECKPOINT_ENCODE, 27, 2_000_000) { throw failure }
        })
        RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.GUI_VALIDATE, RuntimeDiagnostics.Code.LOCAL_PIXELS_CHANGED, 81, 1)
        RuntimeDiagnostics.awaitWrites()
        val initial = RuntimeDiagnostics.export()
        val text = initial.toString()
        assertTrue(text.contains("CHECKPOINT_ENCODE"))
        assertTrue(text.contains("OOM"))
        assertTrue(text.contains("heap_used"))
        assertTrue(text.contains("frames"))
        assertFalse(text.contains("private-chat"))
        RuntimeDiagnostics.enabled = false
        RuntimeDiagnostics.measure(RuntimeDiagnostics.Stage.MODEL_REQUEST) { 1 }
        RuntimeDiagnostics.awaitWrites()
        assertEquals(initial.length(), RuntimeDiagnostics.export().length())
        RuntimeDiagnostics.enabled = true
        repeat(400) { RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.UI_PUBLISH, RuntimeDiagnostics.Code.END, count = it.toLong()) }
        RuntimeDiagnostics.awaitWrites()
        assertTrue(RuntimeDiagnostics.export().length() <= 256)
        val oldSpan = RuntimeDiagnostics.begin(RuntimeDiagnostics.Stage.UI_PUBLISH)
        RuntimeDiagnostics.clear()
        oldSpan.end(failure)
        RuntimeDiagnostics.awaitWrites()
        assertEquals(0, RuntimeDiagnostics.export().length())
        RuntimeDiagnostics.enabled = false
    }
    @Test fun pixelTraceRetainsOnlyDimensionsRegionAndExactChangedTileBounds() {
        RuntimeDiagnostics.install(Files.createTempDirectory("runtime-pixel-trace").toFile())
        RuntimeDiagnostics.awaitWrites(); RuntimeDiagnostics.clear(); RuntimeDiagnostics.enabled = true
        try {
            val region = app.daiyu.android.gui.GuiBounds(992, 2432, 1216, 2640)
            val tile = app.daiyu.android.gui.GuiBounds(1184, 2624, 1216, 2640)
            RuntimeDiagnostics.pixels(app.daiyu.android.gui.GuiVisualPixels.Check(RuntimeDiagnostics.Code.LOCAL_PIXELS_CHANGED,
                1216, 2640, 1216, 2640, 49, 1, region, listOf(tile), false))
            RuntimeDiagnostics.awaitWrites()
            val row = RuntimeDiagnostics.export().getJSONObject(0)
            assertEquals("GUI_VALIDATE", row.getString("stage"))
            assertEquals("LOCAL_PIXELS_CHANGED", row.getString("code"))
            assertTrue(row.getBoolean("admitted")); assertFalse(row.getBoolean("target_tile_changed"))
            assertEquals("DIAGNOSTIC_ONLY", row.getString("pixel_policy"))
            assertEquals(49, row.getInt("bytes_or_size")); assertEquals(1, row.getInt("revision_or_count"))
            assertEquals("[1216,2640,1216,2640]", row.getJSONArray("dimensions").toString())
            assertEquals("[992,2432,1216,2640]", row.getJSONArray("compared_region").toString())
            assertEquals("[[1184,2624,1216,2640]]", row.getJSONArray("changed_tile_bounds").toString())
            assertFalse(row.has("data_base64")); assertFalse(row.has("png")); assertFalse(row.has("text"))
        } finally { RuntimeDiagnostics.enabled = false; RuntimeDiagnostics.clear() }
    }

    @Test fun phaseMilestonesKeepTheirSpanAndIgnoreClosedOrClearedSpans() {
        RuntimeDiagnostics.install(Files.createTempDirectory("runtime-phase-trace").toFile())
        RuntimeDiagnostics.awaitWrites(); RuntimeDiagnostics.clear(); RuntimeDiagnostics.enabled = true
        try {
            val span = RuntimeDiagnostics.begin(RuntimeDiagnostics.Stage.SUMMARY_REQUEST)
            span.mark(RuntimeDiagnostics.Code.FIRST_EVENT)
            span.mark(RuntimeDiagnostics.Code.FIRST_TEXT, size = 12, count = 3)
            span.end(); span.mark(RuntimeDiagnostics.Code.PROTOCOL_TERMINAL)
            RuntimeDiagnostics.awaitWrites()
            val rows = RuntimeDiagnostics.export()
            assertEquals(4, rows.length())
            assertEquals(listOf("BEGIN", "FIRST_EVENT", "FIRST_TEXT", "END"),
                (0 until rows.length()).map { rows.getJSONObject(it).getString("code") })
            assertTrue((0 until rows.length()).all { rows.getJSONObject(it).getLong("span") == span.id })
            val stale = RuntimeDiagnostics.begin(RuntimeDiagnostics.Stage.GUI_CAPTURE)
            RuntimeDiagnostics.clear(); stale.mark(RuntimeDiagnostics.Code.CAPTURE_CALLBACK); stale.end()
            RuntimeDiagnostics.awaitWrites(); assertEquals(0, RuntimeDiagnostics.export().length())
        } finally { RuntimeDiagnostics.enabled = false; RuntimeDiagnostics.clear() }
    }

    @Test fun spanRegistrationNeverWaitsForDiagnosticDiskLock() {
        RuntimeDiagnostics.install(Files.createTempDirectory("runtime-lock").toFile())
        RuntimeDiagnostics.awaitWrites()
        RuntimeDiagnostics.clear()
        RuntimeDiagnostics.enabled = true
        val field = RuntimeDiagnostics::class.java.getDeclaredField("lock").apply { isAccessible = true }
        val lock = field.get(RuntimeDiagnostics) as java.util.concurrent.locks.ReentrantLock
        val done = java.util.concurrent.CountDownLatch(1)
        val worker = Thread {
            try { RuntimeDiagnostics.begin(RuntimeDiagnostics.Stage.UI_PUBLISH).end() }
            finally { done.countDown() }
        }
        lock.lock()
        try {
            worker.start()
            assertTrue("diagnostic registration waited for file I/O", done.await(1, java.util.concurrent.TimeUnit.SECONDS))
        } finally { lock.unlock(); worker.join(1000) }
        RuntimeDiagnostics.awaitWrites()
        assertEquals(0, RuntimeDiagnostics.export().length())
        RuntimeDiagnostics.enabled = false
    }

    @Test fun fatalWriteCannotRestoreClearedOrDisabledGeneration() {
        RuntimeDiagnostics.install(Files.createTempDirectory("runtime-fatal").toFile())
        RuntimeDiagnostics.awaitWrites()
        RuntimeDiagnostics.clear()
        RuntimeDiagnostics.enabled = true
        val field = RuntimeDiagnostics::class.java.getDeclaredField("generation").apply { isAccessible = true }
        val generation = field.get(RuntimeDiagnostics) as java.util.concurrent.atomic.AtomicLong
        val write = RuntimeDiagnostics::class.java.getDeclaredMethod("writeFatalAtEpoch",
            Throwable::class.java, Thread::class.java, java.lang.Long.TYPE).apply { isAccessible = true }
        val oldEpoch = generation.get()
        RuntimeDiagnostics.clear()
        write.invoke(RuntimeDiagnostics, IllegalStateException("private-fatal-canary"), Thread.currentThread(), oldEpoch)
        assertEquals(0, RuntimeDiagnostics.export().length())
        val currentEpoch = generation.get()
        RuntimeDiagnostics.enabled = false
        write.invoke(RuntimeDiagnostics, OutOfMemoryError("private-fatal-canary"), Thread.currentThread(), currentEpoch)
        assertEquals(0, RuntimeDiagnostics.export().length())
    }

    @Test fun modelFailureExportsOnlyClosedTransportObservationsAndRespectsDisable() {
        RuntimeDiagnostics.install(Files.createTempDirectory("runtime-model-transport").toFile())
        RuntimeDiagnostics.awaitWrites(); RuntimeDiagnostics.clear(); RuntimeDiagnostics.enabled = true
        try {
            val diagnostic = ModelRequestDiagnostic(transport = ModelTransportDiagnostic(
                ModelTransportPhase.READING_STREAM, ModelTransportCause.PARTIAL_SSE_FRAME, ModelRequestKind.RESUME,
                210, 190, 3, 50, true, false, eofSeen = true, partialFrame = true, localDisconnectRequested = true,
                socketDetail = ModelSocketDetail.RESET))
            RuntimeDiagnostics.begin(RuntimeDiagnostics.Stage.MODEL_REQUEST).end(ModelRequestException(ModelFailure.NETWORK, diagnostic))
            RuntimeDiagnostics.awaitWrites()
            val rows = RuntimeDiagnostics.export()
            val row = rows.getJSONObject(rows.length() - 1)
            assertEquals("READING_STREAM", row.getString("transport_phase"))
            assertEquals("PARTIAL_SSE_FRAME", row.getString("transport_cause"))
            assertEquals("RESUME", row.getString("request_kind"))
            assertEquals(210L, row.getLong("request_elapsed_ms"))
            assertEquals(3L, row.getLong("sse_frames"))
            assertTrue(row.getBoolean("eof_seen")); assertTrue(row.getBoolean("partial_sse_frame"))
            assertTrue(row.getBoolean("local_disconnect_requested"))
            assertEquals("RESET", row.getString("socket_detail"))
            assertFalse(row.getBoolean("completion_received"))
            for (forbidden in listOf("url", "headers", "body", "message", "cause", "suppressed")) assertFalse(row.has(forbidden))
            RuntimeDiagnostics.enabled = false
            RuntimeDiagnostics.begin(RuntimeDiagnostics.Stage.MODEL_REQUEST).end(ModelRequestException(ModelFailure.NETWORK, diagnostic))
            RuntimeDiagnostics.awaitWrites()
            assertEquals(rows.length(), RuntimeDiagnostics.export().length())
        } finally { RuntimeDiagnostics.enabled = false; RuntimeDiagnostics.clear() }
    }

    private fun recoveryGeometry() = ChatRecoveryGeometry(
        1216, 1900, 0, 160, true, 7, 23, 80, 3, false, true, true, false,
        12, 30, 2400, (0..20).map { ChatRecoveryGeometry.Item(it, it * 100, 100) })

    @Test fun contentRecoveryIsEdgeTriggeredBoundedAndRejectsOldTimeouts() {
        var now = 1_000_000_000L
        val incidents = mutableListOf<ChatRecoveryRecorder.Incident>()
        val capture = ChatRecoveryRecorder({ now }, { 9 }) { incidents += it }
        assertNull(capture.active(true))
        capture.draw(recoveryGeometry())
        assertFalse(capture.observing)
        capture.active(false)
        val first = capture.active(true)!!
        assertNull(capture.active(true))
        repeat(ChatRecoveryRecorder.MAX_FRAMES) { now += 1_000_000L; capture.draw(recoveryGeometry()) }
        assertEquals(1, incidents.size)
        assertEquals(ChatRecoveryRecorder.End.LIMIT, incidents.single().end)
        assertEquals(16, incidents.single().frames.size)
        assertTrue(incidents.single().frames.all { it.geometry.items.size == 6 })
        capture.draw(recoveryGeometry()); assertEquals(1, incidents.size)
        capture.active(false); capture.active(true)
        capture.timeout(first)
        assertTrue(capture.observing)
        now += ChatRecoveryRecorder.WINDOW_NS
        capture.draw(recoveryGeometry())
        assertEquals(ChatRecoveryRecorder.End.TIMEOUT, incidents.last().end)
        assertTrue(incidents.last().frames.isEmpty())
        capture.active(false); capture.active(true); capture.draw(recoveryGeometry()); capture.active(false)
        assertEquals(ChatRecoveryRecorder.End.INACTIVE, incidents.last().end)
        assertEquals(1, incidents.last().frames.size)
    }

    @Test fun contentRecoveryUsesAutomaticNumericOnlyExportAndClearEpoch() {
        RuntimeDiagnostics.install(Files.createTempDirectory("content-recovery").toFile())
        RuntimeDiagnostics.awaitWrites(); RuntimeDiagnostics.clear(); RuntimeDiagnostics.enabled = false
        try {
            var now = 1_000_000_000L
            val capture = ChatRecoveryRecorder({ now })
            val completed = ChatRecoveryGeometry.Reply(4L, true, true, true, true,
                ChatRecoveryGeometry.Item(79, 900, 100), 100, 2, 84L)
            capture.active(true)
            capture.active(false, recoveryGeometry().copy(reply = completed))
            capture.active(true)
            val clipped = completed.copy(item = completed.item?.copy(offset = -100), visiblePixels = 0)
            repeat(ChatRecoveryRecorder.MAX_FRAMES) { now++; capture.draw(recoveryGeometry().copy(reply = clipped)) }
            RuntimeDiagnostics.enabled = true; RuntimeDiagnostics.enabled = false
            val rows = RuntimeDiagnostics.export()
            assertEquals(1, rows.length())
            val row = rows.getJSONObject(0)
            assertEquals("CHAT_RECOVERY", row.getString("stage"))
            assertEquals("NATIVE_DRAW_LAYOUT_NOT_PRESENTATION", row.getString("semantics"))
            assertEquals(setOf("stage", "code", "time_ms", "serial", "elapsed_ns", "end", "semantics", "before", "frames"),
                row.keys().asSequence().toSet())
            val frame = row.getJSONArray("frames").getJSONObject(0)
            assertEquals(setOf("viewport", "attached", "first", "total_items", "reveal_epoch", "initial_pending",
                "resume_pending", "following", "scrolling", "nested", "items", "reply", "offset_ns"), frame.keys().asSequence().toSet())
            assertEquals(6, frame.getJSONArray("items").length())
            val prior = row.getJSONObject("before")
            assertEquals(6, prior.getJSONArray("items").length())
            assertTrue(prior.getJSONObject("reply").getBoolean("terminal_drawn"))
            assertEquals(100, prior.getJSONObject("reply").getInt("visible_px"))
            assertEquals(0, frame.getJSONObject("reply").getInt("visible_px"))
            assertEquals(84L, frame.getJSONObject("reply").getLong("body_cursor_chars"))
            assertTrue(row.toString().toByteArray().size + 1 < 16 * 1024)
            capture.active(false); capture.active(true); capture.draw(recoveryGeometry())
            RuntimeDiagnostics.clear()
            capture.finish(ChatRecoveryRecorder.End.DETACHED)
            assertEquals(0, RuntimeDiagnostics.export().length())
        } finally { RuntimeDiagnostics.enabled = false; RuntimeDiagnostics.clear() }
    }

    @Test fun toolConfirmationDiagnosticsExportOnlyNumericCardinality() {
        RuntimeDiagnostics.install(Files.createTempDirectory("runtime-tool-cardinality").toFile())
        val root = installedTraceRoot()
        RuntimeDiagnostics.awaitWrites(); RuntimeDiagnostics.clear(); RuntimeDiagnostics.enabled = true
        try {
            val transport = ModelTransportDiagnostic(ModelTransportPhase.DECODING, ModelTransportCause.PROTOCOL,
                ModelRequestKind.POST, 12, 10, 3, 0, true, true,
                streamStage = ModelStreamStage.RESPONSE_COMPLETED, streamIssue = ModelStreamIssue.TOOL_UNCONFIRMED,
                announcedToolCalls = 2, confirmedToolCalls = 1, matchedToolCalls = 0,
                terminalOutputCount = 1, announcedSlotMin = 0, announcedSlotMax = 2)
            RuntimeDiagnostics.begin(RuntimeDiagnostics.Stage.MODEL_REQUEST)
                .end(ModelRequestException(ModelFailure.PROTOCOL, ModelRequestDiagnostic(transport = transport)))
            RuntimeDiagnostics.awaitWrites()
            val rows = RuntimeDiagnostics.export()
            val row = rows.getJSONObject(rows.length() - 1)
            assertEquals("TOOL_UNCONFIRMED", row.getString("stream_issue"))
            assertEquals(2, row.getInt("announced_tool_calls"))
            assertEquals(1, row.getInt("confirmed_tool_calls"))
            assertEquals(0, row.getInt("matched_tool_calls"))
            assertEquals(1, row.getInt("terminal_output_count"))
            assertEquals(0, row.getInt("announced_slot_min"))
            assertEquals(2, row.getInt("announced_slot_max"))
            for (key in listOf("call_id", "name", "arguments", "output", "body", "message")) assertFalse(row.has(key))
            // Every protocol failure is retained, not only unconfirmed tools.
            RuntimeDiagnostics.begin(RuntimeDiagnostics.Stage.MODEL_REQUEST).end(ModelRequestException(ModelFailure.PROTOCOL,
                ModelRequestDiagnostic(transport = transport.copy(streamStage = ModelStreamStage.MESSAGE_STOP,
                    streamIssue = ModelStreamIssue.VALIDATION))))
            RuntimeDiagnostics.awaitWrites()
            val retainedOnDisk = root.resolve("tool-unconfirmed.jsonl").readLines().map { org.json.JSONObject(it) }
            assertEquals(listOf("TOOL_UNCONFIRMED", "VALIDATION"), retainedOnDisk.map { it.getString("stream_issue") })
            repeat(8) {
                repeat(48) { RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.UI_DISPATCH, RuntimeDiagnostics.Code.END) }
                RuntimeDiagnostics.awaitWrites()
            }
            val exported = RuntimeDiagnostics.export()
            assertEquals(256, exported.length())
            val retained = (0 until exported.length()).map(exported::getJSONObject)
                .single { it.optString("stream_issue") == "TOOL_UNCONFIRMED" }
            assertEquals(2, retained.getInt("announced_tool_calls"))
            assertEquals("MESSAGE_STOP", (0 until exported.length()).map(exported::getJSONObject)
                .single { it.optString("stream_issue") == "VALIDATION" }.getString("stream_stage"))
            RuntimeDiagnostics.enabled = false
            RuntimeDiagnostics.begin(RuntimeDiagnostics.Stage.MODEL_REQUEST)
                .end(ModelRequestException(ModelFailure.PROTOCOL, ModelRequestDiagnostic(transport = transport)))
            RuntimeDiagnostics.awaitWrites()
            assertEquals(exported.toString(), RuntimeDiagnostics.export().toString())
            RuntimeDiagnostics.clear()
            assertEquals(0, RuntimeDiagnostics.export().length())
        } finally { RuntimeDiagnostics.enabled = false; RuntimeDiagnostics.clear() }
    }

}
