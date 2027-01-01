package app.daiyu.android.diagnostics

import app.daiyu.android.domain.*
import app.daiyu.android.model.ProviderProtocol
import app.daiyu.android.model.ProviderRequestTrace
import app.daiyu.android.model.reconnect.FrozenReconnectAdapter
import app.daiyu.android.model.reconnect.ReconnectSettings
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference

class DiagnosticLogStoreTest {
    private fun fixture(work: (File, DiagnosticLogStore) -> Unit) {
        val root = Files.createTempDirectory("diagnostics-test").toFile()
        try { val file = File(root, "diagnostics/state.json"); work(file, DiagnosticLogStore(file, clock = { 123L })) }
        finally { root.deleteRecursively() }
    }
    @Test fun reconnectDistinguishesRepeated524FromAnUnsentAttemptAndOmitsProviderText() = fixture { _, store ->
        RuntimeDiagnostics.install(Files.createTempDirectory("runtime-reconnect").toFile())
        RuntimeDiagnostics.awaitWrites(); store.setEnabled(true); store.clear()
        val failure = ModelRequestDiagnostic(524, providerDetail = ModelProviderDetail.sanitized(
            message = "private-canary", requestId = "sensitive-id"))
        val adapter = FrozenReconnectAdapter.freeze(ReconnectSettings(), ProviderProtocol.RESPONSES)
        val budget = checkNotNull(adapter.runnerPolicy().budgetFactory).create(1, ModelFailure.SERVER, failure)
        try {
            repeat(2) {
                val binding = budget.attach {}
                try {
                    val trace = ProviderRequestTrace()
                    trace.phase = ModelTransportPhase.SENDING
                    trace.phase = ModelTransportPhase.WAITING_HEADERS
                    trace.headersReceived()
                } finally { binding.close() }
                assertNull(ReconnectAttemptLog.current())
                budget.updateReason(ModelFailure.SERVER, failure)
            }
            budget.attach {}.close()
            budget.updateReason(ModelFailure.NETWORK, null)
            val scope = budget.attach {}
            try {
                val trace = ProviderRequestTrace(ModelRequestKind.RESUME)
                trace.phase = ModelTransportPhase.WAITING_HEADERS
                trace.headersReceived()
                budget.recovered()
            } finally { scope.close() }
            RuntimeDiagnostics.awaitWrites()
            val rows = JSONObject(String(store.exportSnapshot(), Charsets.UTF_8)).getJSONArray("reconnect_attempts")
            val events = (0 until rows.length()).map { rows.getJSONObject(it) }
            assertEquals(1, events.map { it.getString("segment") }.distinct().size)
            assertEquals("WAITING_RETRY", events.first().getString("step"))
            val sent = events.filter { it.getString("step") == "WAITING_HEADERS" }
            assertEquals(listOf(1, 2, 4), sent.map { it.getInt("attempt") })
            assertEquals("RESUME", sent.last().getString("request_kind"))
            val errors = events.filter { it.getString("step") == "ATTEMPT_FAILED" }
            assertEquals(listOf(524, 524, -1), errors.map { it.optInt("http_status", -1) })
            assertTrue(errors.all { it.getLong("attempt_elapsed_ms") >= 0 })
            assertFalse(errors.last().has("sent_at_ms"))
            assertEquals(3, events.last().getInt("send_count"))
            assertEquals("RECOVERED", events.last().getString("step"))
            assertFalse(rows.toString().contains("private-canary")); assertFalse(rows.toString().contains("sensitive-id"))
        } finally { budget.finish("stopped"); store.clear(); store.setEnabled(false) }
    }

    @Test fun reconnectLogIsOptInBoundedAndFencesClearedAndDetachedCallbacks() = fixture { _, store ->
        RuntimeDiagnostics.install(Files.createTempDirectory("runtime-reconnect-bounds").toFile())
        RuntimeDiagnostics.awaitWrites(); store.setEnabled(false); store.clear()
        try {
            val trace = ReconnectAttemptLog("test", 1)
            trace.waiting(ModelFailure.NETWORK, null)
            assertNull(trace.attach())
            store.setEnabled(true)
            val scope = checkNotNull(trace.attach())
            val late = try { ProviderRequestTrace() } finally { scope.close() }
            store.clear()
            late.phase = ModelTransportPhase.WAITING_HEADERS
            trace.finish("stopped", false)
            RuntimeDiagnostics.awaitWrites()
            assertEquals(0, RuntimeDiagnostics.exportReconnects().length())
            repeat(7) { chunk ->
                repeat(30) { ReconnectAttemptLog("test", chunk * 30 + it).waiting(ModelFailure.SERVER, null) }
                RuntimeDiagnostics.awaitWrites()
            }
            val tail = RuntimeDiagnostics.exportReconnects()
            assertEquals(192, tail.length()); assertEquals(18, tail.getJSONObject(0).getInt("round"))
            store.clear(); assertEquals(0, RuntimeDiagnostics.exportReconnects().length())
        } finally { store.clear(); store.setEnabled(false) }
    }

    @Test fun tlsFailureSurvivesTraceRotationWithoutCredentialsAndClearsWithDiagnostics() {
        RuntimeDiagnostics.install(Files.createTempDirectory("runtime-model-tls").toFile())
        RuntimeDiagnostics.awaitWrites(); RuntimeDiagnostics.clear(); RuntimeDiagnostics.enabled = true
        try {
            val diagnostic = ModelRequestDiagnostic(transport = ModelTransportDiagnostic(
                ModelTransportPhase.SENDING, ModelTransportCause.TLS, ModelRequestKind.POST, 15, null, 0, null,
                false, false, tls = ModelTlsDiagnostic(ModelTlsStage.HANDSHAKE, ModelTlsIssue.RESET, true)))
            val failure = ModelRequestException(ModelFailure.TLS, diagnostic)
            RuntimeDiagnostics.begin(RuntimeDiagnostics.Stage.MODEL_REQUEST).end(failure)
            RuntimeDiagnostics.awaitWrites()
            repeat(16) {
                repeat(24) { RuntimeDiagnostics.begin(RuntimeDiagnostics.Stage.MODEL_EVENT).end() }
                RuntimeDiagnostics.awaitWrites()
            }
            val rows = RuntimeDiagnostics.export()
            val row = (0 until rows.length()).map { rows.getJSONObject(it) }.single { it.optString("model_failure") == "TLS" }
            assertEquals("HANDSHAKE", row.getString("tls_stage")); assertEquals("RESET", row.getString("tls_issue"))
            assertTrue(row.getBoolean("tls_codex")); assertFalse(row.toString().contains("chatgpt.com"))
            for (key in listOf("url", "headers", "body", "message", "cause", "certificate")) assertFalse(row.has(key))
            RuntimeDiagnostics.clear(); RuntimeDiagnostics.enabled = false
            RuntimeDiagnostics.begin(RuntimeDiagnostics.Stage.MODEL_REQUEST).end(failure)
            assertEquals(0, RuntimeDiagnostics.export().length())
        } finally { RuntimeDiagnostics.enabled = false; RuntimeDiagnostics.clear() }
    }

    @Test fun bodyDrawTraceDistinguishesRemountAndRewindFromAnotherSourceOrWindow() {
        val trace = ReplyBodyDrawTrace(clock = { 123L })
        trace.setEnabled(true)
        trace.observe(1, 10, 100, 0, 100, 70, false)
        trace.observe(1, 10, 100, 0, 100, 90, false)
        trace.observe(2, 11, 100, 0, 100, 1, false)
        assertEquals(0, trace.export().length())
        trace.observe(1, 12, 100, 0, 100, 2, false)
        trace.observe(1, 13, 100, 100, 200, 1, false)
        trace.observe(1, 13, 100, 100, 200, 1, false)
        val rows = trace.export()
        assertEquals(2, rows.length())
        val rewind = rows.getJSONObject(0)
        assertEquals(123L, rewind.getLong("time_ms"))
        assertEquals(1L, rewind.getLong("draw_source"))
        assertEquals(10L, rewind.getLong("previous_owner"))
        assertEquals(90, rewind.getInt("previous_cursor_chars"))
        assertEquals(2, rewind.getInt("cursor_chars"))
        assertTrue(rewind.getBoolean("cursor_backwards"))
        assertFalse(rows.getJSONObject(1).getBoolean("same_source_span"))
        assertFalse(rows.getJSONObject(1).getBoolean("cursor_backwards"))
    }

    @Test fun bodyDrawTraceIsOptInAndBoundedAndClearsItsBaselines() {
        val trace = ReplyBodyDrawTrace()
        trace.observe(1, 10, 100, 0, 100, null, true)
        trace.setEnabled(true)
        trace.observe(1, 11, 100, 0, 100, 1, false)
        assertEquals(0, trace.export().length())
        repeat(ReplyBodyDrawTrace.MAX_RECEIPTS + 1) { index ->
            val owner = 20L + index
            trace.observe(1, owner, 100, 0, 100, null, true)
        }
        assertEquals(ReplyBodyDrawTrace.MAX_RECEIPTS, trace.export().length())
        assertEquals(21L, trace.export().getJSONObject(0).getLong("owner"))
        trace.setEnabled(false)
        trace.setEnabled(true)
        trace.observe(1, 120, 100, 0, 100, 1, false)
        assertEquals(20L + ReplyBodyDrawTrace.MAX_RECEIPTS,
            trace.export().getJSONObject(ReplyBodyDrawTrace.MAX_RECEIPTS - 1).getLong("owner"))
        trace.clear()
        trace.observe(1, 121, 100, 0, 100, 0, false)
        assertEquals(0, trace.export().length())
    }

    @Test fun exportsBodyDrawTransitionsSeparatelyFromFrameSamples() = fixture { _, store ->
        store.setEnabled(true)
        try {
            RuntimeDiagnostics.recordReplyBodyDraw(1, 2, 50, 0, 50, null, true)
            RuntimeDiagnostics.recordReplyBodyDraw(1, 3, 50, 0, 50, 0, false)
            val row = JSONObject(String(store.exportSnapshot(), Charsets.UTF_8))
                .getJSONArray("reply_body_draw_transitions").getJSONObject(0)
            assertTrue(row.getBoolean("cursor_backwards"))
            assertTrue(row.isNull("previous_cursor_chars"))
        } finally {
            store.clear()
            store.setEnabled(false)
        }
    }

    @Test fun messageDeleteTraceIsOptInBoundedSeparateAndClearable() = fixture { _, store ->
        fun rows() = JSONObject(String(store.exportSnapshot(), Charsets.UTF_8)).getJSONArray("message_delete_trace")
        store.load()
        store.clear()
        try {
            RuntimeDiagnostics.messageDelete(RuntimeDiagnostics.DeleteStep.TAP)
            assertEquals(0, rows().length())
            store.setEnabled(true)
            RuntimeDiagnostics.messageDelete(RuntimeDiagnostics.DeleteStep.DOWN_ENABLED)
            repeat(127) { RuntimeDiagnostics.messageDelete(RuntimeDiagnostics.DeleteStep.TAP) }
            RuntimeDiagnostics.messageDelete(RuntimeDiagnostics.DeleteStep.BINDING_SAME_SNAPSHOT)
            store.setEnabled(false)
            RuntimeDiagnostics.messageDelete(RuntimeDiagnostics.DeleteStep.COMMITTED)
            val events = rows()
            assertEquals(128, events.length())
            assertEquals("TAP", events.getJSONObject(0).getString("code"))
            assertEquals("BINDING_SAME_SNAPSHOT", events.getJSONObject(127).getString("code"))
            assertEquals(setOf("time_ms", "code"), events.getJSONObject(127).keys().asSequence().toSet())
            assertEquals(0, RuntimeDiagnostics.exportRegeneration().length())
            store.clear()
            assertEquals(0, rows().length())
        } finally {
            store.clear()
            store.setEnabled(false)
        }
    }

    @Test fun defaultsOffAndDisabledEventsDoNotCreateAFile() = fixture { file, store ->
        assertEquals(DiagnosticLogState(loaded = true), store.load())
        store.record(DiagnosticEvent.RUN_COMPLETED)
        assertFalse(file.exists())
        assertEquals(0, JSONObject(String(store.exportSnapshot(), Charsets.UTF_8)).getJSONArray("events").length())
    }
    @Test fun enablingAndEventsSurviveReopenButDisablingRetainsHistory() = fixture { file, store ->
        store.setEnabled(true); store.record(DiagnosticEvent.DATA_STARTED)
        val reopened = DiagnosticLogStore(file)
        assertEquals(DiagnosticLogState(true, true, 1), reopened.load())
        reopened.setEnabled(false); reopened.record(DiagnosticEvent.RUN_FAILED)
        assertEquals(DiagnosticLogState(true, false, 1), DiagnosticLogStore(file).load())
    }
    @Test fun clearKeepsEnablementAndDoesNotClearAnyOtherFile() = fixture { file, store ->
        val unrelated = File(file.parentFile.parentFile, "operation-journal.json").apply { writeText("UNKNOWN private-canary") }
        store.setEnabled(true); store.record(DiagnosticEvent.RUN_FAILED)
        store.clear()
        assertEquals(DiagnosticLogState(true, true, 0), DiagnosticLogStore(file).load())
        assertEquals("UNKNOWN private-canary", unrelated.readText())
        assertFalse(String(store.exportSnapshot(), Charsets.UTF_8).contains("private-canary"))
    }
    @Test fun boundedEntriesEvictOldestAndSnapshotNeverChangesAfterClear() = fixture { file, _ ->
        var tick = 0L
        val store = DiagnosticLogStore(file, clock = { tick++ })
        store.setEnabled(true)
        repeat(DiagnosticLogStore.MAX_ENTRIES + 2) { store.record(DiagnosticEvent.DATA_COMPLETED) }
        assertEquals(DiagnosticLogStore.MAX_ENTRIES, store.state.value.count)
        assertTrue(file.length() <= DiagnosticLogStore.MAX_BYTES)
        val snapshot = store.exportSnapshot()
        val rows = JSONObject(String(snapshot, Charsets.UTF_8)).getJSONArray("events")
        assertEquals(2L, rows.getJSONObject(0).getLong("time_ms"))
        assertEquals((DiagnosticLogStore.MAX_ENTRIES + 1).toLong(), rows.getJSONObject(rows.length() - 1).getLong("time_ms"))
        store.clear()
        assertEquals(DiagnosticLogStore.MAX_ENTRIES, JSONObject(String(snapshot, Charsets.UTF_8)).getJSONArray("events").length())
        assertEquals(0, store.state.value.count)
    }
    @Test fun malformedUnknownOversizedAndInvalidUtf8DoNotExportAndExplicitClearRecovers() = fixture { file, _ ->
        file.parentFile.mkdirs()
        val bad = listOf("not-json".toByteArray(), "{\"version\":2,\"enabled\":true,\"events\":[]}".toByteArray(),
            ByteArray(DiagnosticLogStore.MAX_BYTES + 1) { 32 }, byteArrayOf(0xc3.toByte(), 0x28))
        for (bytes in bad) {
            file.writeBytes(bytes)
            val store = DiagnosticLogStore(file)
            assertTrue(store.load().unavailable)
            assertThrows(IllegalStateException::class.java) { store.exportSnapshot() }
            assertArrayEquals(bytes, file.readBytes())
            store.clear()
            assertEquals(DiagnosticLogState(true, false, 0), DiagnosticLogStore(file).load())
        }
    }
    @Test fun failedWriteDoesNotReportEnabledOrChangeDurableBytes() = fixture { file, store ->
        store.setEnabled(false)
        val before = file.readBytes()
        val failing = DiagnosticLogStore(file, write = { _, _ -> error("private-failure-canary") })
        assertThrows(IllegalStateException::class.java) { failing.setEnabled(true) }
        assertFalse(failing.state.value.enabled)
        assertTrue(failing.state.value.unavailable)
        assertArrayEquals(before, file.readBytes())
        assertFalse(failing.state.value.toString().contains("private-failure-canary"))
    }
    @Test fun strictSchemaRejectsUnknownEventsKeysTypesAndTrailingValues() = fixture { file, _ ->
        file.parentFile.mkdirs()
        val valid = "{\"version\":1,\"enabled\":true,\"events\":[{\"time_ms\":123,\"event\":\"RUN_COMPLETED\"}]}"
        val invalid = listOf(valid.replace("RUN_COMPLETED", "UNKNOWN"),
            valid.replace("123", "-1"), valid.replace("123", "1.5"),
            valid.replace("true", "\"true\""), valid.replace("123", "\"123\""),
            valid.replace("\"version\":1", "\"extra\":0,\"version\":1"),
            valid.replace("\"time_ms\":123", "\"extra\":0,\"time_ms\":123"), valid + " {}")
        for (text in invalid) {
            file.writeText(text)
            val store = DiagnosticLogStore(file)
            assertTrue(text, store.load().unavailable)
            assertThrows(IllegalStateException::class.java) { store.exportSnapshot() }
            assertEquals(text, file.readText())
        }
    }
    @Test fun recordWriteFailureDoesNotThrowOrChangeTheBusinessOwnedBytesAndClearCanRecover() = fixture { file, store ->
        store.setEnabled(true); store.record(DiagnosticEvent.RUN_COMPLETED)
        val before = file.readBytes()
        var fail = true
        val recovering = DiagnosticLogStore(file, write = { target, bytes ->
            if (fail) error("private-error-canary") else target.writeBytes(bytes)
        })
        recovering.record(DiagnosticEvent.RUN_FAILED)
        assertTrue(recovering.state.value.unavailable)
        assertArrayEquals(before, file.readBytes())
        assertThrows(IllegalStateException::class.java) { recovering.clear() }
        assertArrayEquals(before, file.readBytes())
        fail = false; recovering.clear()
        assertEquals(DiagnosticLogState(true, false, 0), DiagnosticLogStore(file).load())
    }
    @Test fun exportUsesOnlyTheFixedMetadataContract() = fixture { _, store ->
        store.setEnabled(true); store.record(DiagnosticEvent.RUN_WAITING_USER)
        val json = JSONObject(String(store.exportSnapshot(), Charsets.UTF_8))
        assertEquals(setOf("format", "version", "enabled", "events", "privacy", "frame_performance",
            "message_delete_trace", "regeneration_trace", "runtime_trace", "heap_pressure", "memory_runtime", "summary_attempts", "reconnect_attempts", "linux_install_attempts", "video_chat_attempts", "child_task_trace", "native_model_streams", "reply_body_draw_transitions"), json.keys().asSequence().toSet())
        assertEquals("daiyu-diagnostics", json.getString("format")); assertEquals(2, json.getInt("version"))
        assertTrue(json.getJSONArray("runtime_trace").length() <= 256)
        assertTrue(json.getJSONArray("heap_pressure").length() <= 2)
        assertTrue(json.getJSONArray("memory_runtime").length() <= 2)
        assertTrue(json.getJSONArray("reconnect_attempts").length() <= 192)
        assertTrue(json.getJSONArray("linux_install_attempts").length() <= 96)
        assertTrue(json.getJSONArray("video_chat_attempts").length() <= 96)
        val row = json.getJSONArray("events").getJSONObject(0)
        assertEquals(setOf("time_ms", "event"), row.keys().asSequence().toSet())
        assertEquals(123L, row.getLong("time_ms")); assertEquals("RUN_WAITING_USER", row.getString("event"))
    }
    @Test fun heapExportIncludesOnlyKnownLabelsAndNumericRowsAndClearsWithTheStore() = fixture { _, store ->
        RuntimeDiagnostics.install(Files.createTempDirectory("diag-high-water").toFile())
        store.setEnabled(true)
        try {
            store.clear()
            val trace = checkNotNull(HeapPeaks.current)
            val token = trace.beginSite(HeapSite.NEW_SQL_SLAB, 65536, 11)
            trace.endSite(token, HeapSite.NEW_SQL_SLAB, 65536, 11, true)
            trace.sample(100, 105, trace.limit + 1, -1, LongArray(6))
            fun heaps() = JSONObject(String(store.exportSnapshot(), Charsets.UTF_8)).getJSONArray("heap_pressure")
            val exported = heaps()
            assertEquals(1, exported.length())
            val record = exported.getJSONObject(0)
            assertEquals(2, record.getInt("version"))
            val keys = setOf("version", "process_started_ns", "epoch", "heap_max_bytes", "report_ms", "report_ns",
                "event_columns", "sample_columns", "site_note", "kinds", "site_keys", "stage_keys_and_bits", "high_water")
            assertEquals(keys, record.keys().asSequence().toSet() - "last_process_blocking_gc_increase")
            assertEquals(HeapSite.entries.map { it.name }, (0 until record.getJSONArray("site_keys").length()).map {
                record.getJSONArray("site_keys").getString(it)
            })
            val high = record.getJSONObject("high_water")
            assertEquals(setOf("seq", "ns", "heap_used", "events", "samples"), high.keys().asSequence().toSet())
            for ((name, max) in listOf("events" to 136, "samples" to 60)) {
                val rows = high.getJSONArray(name)
                assertTrue(rows.length() in 1..max)
                val width = record.getString(name.dropLast(1) + "_columns").split(',').size
                for (i in 0 until rows.length()) {
                    val row = rows.getJSONArray(i)
                    assertEquals(width, row.length())
                    for (j in 0 until width) assertTrue(row.get(j) is Number)
                }
            }
            store.clear()
            assertEquals(0, heaps().length())
        } finally { store.setEnabled(false); store.clear() }
    }

    @Test fun clearReplacesAnAbandonedPendingFileWithoutTouchingOtherFiles() = fixture { file, store ->
        store.setEnabled(true); store.record(DiagnosticEvent.RUN_FAILED)
        val pending = File(file.parentFile, "${file.name}.pending").apply { writeText("abandoned diagnostic metadata") }
        val unrelated = File(file.parentFile, "unrelated.pending").apply { writeText("unrelated canary") }
        DiagnosticLogStore(file).clear()
        assertFalse(pending.exists())
        assertEquals("unrelated canary", unrelated.readText())
        assertEquals(DiagnosticLogState(true, true, 0), DiagnosticLogStore(file).load())
    }
    @Test fun concurrentRecordClearAndExportKeepValidBoundedState() = fixture { file, store ->
        store.setEnabled(true)
        val start = CountDownLatch(1); val error = AtomicReference<Throwable?>()
        val workers = (0..2).map { worker -> Thread {
            try {
                start.await()
                repeat(12) {
                    when (worker) { 0 -> store.record(DiagnosticEvent.RUN_COMPLETED); 1 -> store.clear(); else -> store.exportSnapshot() }
                }
            } catch (failure: Throwable) { error.set(failure) }
        }.apply { start() } }
        start.countDown(); workers.forEach { it.join(10_000); assertFalse(it.isAlive) }
        error.get()?.let { throw it }
        val reopened = DiagnosticLogStore(file).load()
        assertFalse(reopened.unavailable); assertTrue(reopened.enabled)
        assertEquals(store.state.value, reopened)
    }
    @Test fun asyncSpeechIsQueuedWithoutIoAndPreservesOccurrenceTimesAndOrder() = fixture { file, _ ->
        val pending = mutableListOf<Runnable>()
        var time = 10L
        val store = DiagnosticLogStore(file, clock = { time }, executor = java.util.concurrent.Executor { pending += it })
        store.setEnabled(true)
        val before = file.readBytes()
        store.recordAsync(DiagnosticEvent.SPEECH_HTTP_STARTED)
        time = 25L
        store.recordAsync(DiagnosticEvent.SPEECH_HTTP_COMPLETED)
        assertArrayEquals(before, file.readBytes())
        assertEquals(2, pending.size)
        time = 99L
        pending.forEach { it.run() }
        val rows = JSONObject(file.readText()).getJSONArray("events")
        assertEquals("SPEECH_HTTP_STARTED", rows.getJSONObject(0).getString("event"))
        assertEquals(10L, rows.getJSONObject(0).getLong("time_ms"))
        assertEquals("SPEECH_HTTP_COMPLETED", rows.getJSONObject(1).getString("event"))
        assertEquals(25L, rows.getJSONObject(1).getLong("time_ms"))
        assertEquals(2, DiagnosticLogStore(file).load().count)
    }
    @Test fun asyncSpeechRespectsDisabledStateAndDoesNotCreateAFile() = fixture { file, _ ->
        val pending = mutableListOf<Runnable>()
        val store = DiagnosticLogStore(file, executor = java.util.concurrent.Executor { pending += it })
        store.recordAsync(DiagnosticEvent.SPEECH_REQUEST_ACCEPTED)
        pending.forEach { it.run() }
        assertFalse(file.exists())
        assertEquals(0, store.load().count)
    }
    @Test fun clearInvalidatesAlreadyQueuedSpeechEvents() = fixture { file, _ ->
        val pending = mutableListOf<Runnable>()
        val store = DiagnosticLogStore(file, executor = java.util.concurrent.Executor { pending += it })
        store.setEnabled(true)
        store.recordAsync(DiagnosticEvent.SPEECH_PLAYER_QUEUED)
        store.clear()
        pending.forEach { it.run() }
        assertEquals(DiagnosticLogState(true, true, 0), DiagnosticLogStore(file).load())
    }
    @Test fun disableAndReenableDoNotReplayAnOldQueuedStage() = fixture { file, _ ->
        val pending = mutableListOf<Runnable>()
        val store = DiagnosticLogStore(file, executor = java.util.concurrent.Executor { pending += it })
        store.setEnabled(true)
        store.recordAsync(DiagnosticEvent.SPEECH_HTTP_STARTED)
        store.setEnabled(false)
        store.setEnabled(true)
        store.recordAsync(DiagnosticEvent.SPEECH_REQUEST_ACCEPTED)
        pending.forEach { it.run() }
        val rows = JSONObject(file.readText()).getJSONArray("events")
        assertEquals(1, rows.length())
        assertEquals("SPEECH_REQUEST_ACCEPTED", rows.getJSONObject(0).getString("event"))
    }
    @Test fun rejectedAsyncSubmissionIsNonfatalAndMarksTheNextAcceptedEvent() = fixture { file, _ ->
        var reject = true
        val pending = mutableListOf<Runnable>()
        val store = DiagnosticLogStore(file, executor = java.util.concurrent.Executor {
            if (reject) throw java.util.concurrent.RejectedExecutionException("private-rejection-canary")
            pending += it
        })
        store.setEnabled(true)
        store.recordAsync(DiagnosticEvent.SPEECH_HTTP_STARTED)
        reject = false
        store.recordAsync(DiagnosticEvent.SPEECH_HTTP_COMPLETED)
        pending.single().run()
        val rows = JSONObject(file.readText()).getJSONArray("events")
        assertEquals(2, rows.length())
        assertEquals("DIAGNOSTIC_EVENTS_DROPPED", rows.getJSONObject(0).getString("event"))
        assertEquals("SPEECH_HTTP_COMPLETED", rows.getJSONObject(1).getString("event"))
        assertFalse(file.readText().contains("private-rejection-canary"))
    }
    @Test fun asyncWriteFailureDoesNotEscapeOrReplaceDurableHistory() = fixture { file, store ->
        store.setEnabled(true)
        store.record(DiagnosticEvent.RUN_COMPLETED)
        val before = file.readBytes()
        val failing = DiagnosticLogStore(file, write = { _, _ -> error("private-canary") },
            executor = java.util.concurrent.Executor { it.run() })
        failing.recordAsync(DiagnosticEvent.SPEECH_PLAYER_QUEUED)
        assertTrue(failing.state.value.unavailable)
        assertArrayEquals(before, file.readBytes())
    }
    @Test fun speechEventsKeepTheExistingFixedMetadataSchemaAndOldHistory() = fixture { file, store ->
        store.setEnabled(true)
        store.record(DiagnosticEvent.DATA_COMPLETED)
        val reopened = DiagnosticLogStore(file, executor = java.util.concurrent.Executor { it.run() })
        reopened.recordAsync(DiagnosticEvent.SPEECH_NATIVE_STARTED)
        val json = JSONObject(file.readText())
        assertEquals(setOf("version", "enabled", "events"), json.keys().asSequence().toSet())
        assertEquals(1, json.getInt("version"))
        val rows = json.getJSONArray("events")
        assertEquals("DATA_COMPLETED", rows.getJSONObject(0).getString("event"))
        assertEquals("SPEECH_NATIVE_STARTED", rows.getJSONObject(1).getString("event"))
        for (index in 0 until rows.length()) {
            assertEquals(setOf("time_ms", "event"), rows.getJSONObject(index).keys().asSequence().toSet())
        }
        assertEquals(2, DiagnosticLogStore(file).load().count)
    }

    @Test fun productionAsyncWriterRunsOffCallerThreadWithoutBlockingTheCaller() = fixture { file, _ ->
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val writerThread = AtomicReference<Thread?>()
        var initializing = true
        val store = DiagnosticLogStore(file, write = { target, bytes ->
            if (!initializing) {
                writerThread.set(Thread.currentThread())
                started.countDown()
                assertTrue(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
            }
            target.parentFile.mkdirs()
            target.writeBytes(bytes)
            if (!initializing) finished.countDown()
        })
        store.setEnabled(true)
        initializing = false
        try {
            store.recordAsync(DiagnosticEvent.SPEECH_NATIVE_PREPARING)
            assertTrue(started.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertNotSame(Thread.currentThread(), writerThread.get())
        } finally { release.countDown() }
        assertTrue(finished.await(5, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(1, DiagnosticLogStore(file).load().count)
    }

    @Test fun clearAlsoInvalidatesDroppedMarkersFromTheOldGeneration() = fixture { file, _ ->
        var reject = true
        val pending = mutableListOf<Runnable>()
        val store = DiagnosticLogStore(file, executor = java.util.concurrent.Executor {
            if (reject) throw java.util.concurrent.RejectedExecutionException()
            pending += it
        })
        store.setEnabled(true)
        store.recordAsync(DiagnosticEvent.SPEECH_HTTP_STARTED)
        store.clear()
        reject = false
        store.recordAsync(DiagnosticEvent.SPEECH_REQUEST_ACCEPTED)
        pending.single().run()
        val rows = JSONObject(file.readText()).getJSONArray("events")
        assertEquals(1, rows.length())
        assertEquals("SPEECH_REQUEST_ACCEPTED", rows.getJSONObject(0).getString("event"))
    }
    @Test fun staleWorkerCannotConsumeTheNewGenerationsDroppedMarker() = fixture { file, _ ->
        var reject = false
        val pending = mutableListOf<Runnable>()
        val store = DiagnosticLogStore(file, executor = java.util.concurrent.Executor {
            if (reject) throw java.util.concurrent.RejectedExecutionException()
            pending += it
        })
        store.setEnabled(true)
        store.recordAsync(DiagnosticEvent.SPEECH_HTTP_STARTED)
        store.clear()
        reject = true
        store.recordAsync(DiagnosticEvent.SPEECH_HTTP_STARTED)
        reject = false
        store.recordAsync(DiagnosticEvent.SPEECH_HTTP_COMPLETED)
        pending.forEach { it.run() }
        val rows = JSONObject(file.readText()).getJSONArray("events")
        assertEquals(2, rows.length())
        assertEquals("DIAGNOSTIC_EVENTS_DROPPED", rows.getJSONObject(0).getString("event"))
        assertEquals("SPEECH_HTTP_COMPLETED", rows.getJSONObject(1).getString("event"))
    }

    @Test fun diagnosticOutOfMemoryCannotBlockCallerWorkOrReplaceItsFailure() = fixture { file, _ ->
        val failure = OutOfMemoryError("private-clock-canary")
        val store = DiagnosticLogStore(file, clock = { throw failure })
        store.record(DiagnosticEvent.RUN_SLICE_STARTED)
        var work = 0
        val original = IllegalStateException("business-canary")
        val result = runCatching { work++; throw original }
        store.record(DiagnosticEvent.RUN_FAILED)
        store.recordAsync(DiagnosticEvent.RUN_FAILED)
        assertEquals(1, work)
        assertSame(original, result.exceptionOrNull())
        assertFalse(file.exists())
    }

}
