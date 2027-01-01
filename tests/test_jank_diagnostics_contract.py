from pathlib import Path
import sys
import re
import unittest
import subprocess
import tempfile
import os
ROOT = Path(__file__).resolve().parents[1]
APP = ROOT / 'app/src/main/kotlin/app/daiyu/android'
sys.path.insert(0, str(ROOT / 'scripts'))
import verify_release_package as package
from test_release_package import APP as XML, TEST

class JankDiagnosticsContract(unittest.TestCase):
    def test_diagnostic_manifest_cannot_pass_as_ordinary_release(self):
        xml = XML.replace('</application>', '<profileable android:shell="true"/><meta-data android:name="app.daiyu.android.JANK_DIAGNOSTICS" android:value="true"/></application>')
        package.verify_manifests(xml, TEST, diagnostic=True)
        with self.assertRaises(ValueError): package.verify_manifests(xml, TEST)
        with self.assertRaises(ValueError): package.verify_manifests(XML, TEST, diagnostic=True)
        with self.assertRaises(ValueError): package.verify_manifests(xml.replace('shell="true"', 'shell="false"'), TEST, diagnostic=True)
        with self.assertRaises(ValueError): package.verify_manifests(xml.replace('value="true"', 'value="false"'), TEST, diagnostic=True)

    def test_build_is_opt_in_release_not_debug_or_synthetic(self):
        s=(ROOT/'app/build.gradle.kts').read_text()
        self.assertIn('getOrElse(false)', s.split('val daiyuJankDiagnostics',1)[1])
        self.assertIn('isDebuggable = false', s)
        self.assertIn('isProfileable = daiyuPhysicalPerformance || daiyuJankDiagnostics',s)
        self.assertIn('!daiyuJankDiagnostics || (!daiyuSyntheticApplication && !daiyuPhysicalPerformance)',s)
        workflow=(ROOT/'.github/workflows/build.yml').read_text()
        self.assertIn("test \"$JANK_DIAGNOSTICS\" != true || test \"$SMOKE_MODE\" = compile",workflow)
        self.assertIn('-PdaiyuJankDiagnostics=true :app:assembleRelease',workflow)
        self.assertIn("'代鱼诊断Release包'",workflow)
        self.assertIn('production_delivery=not diagnostic',(ROOT/'scripts/verify_release_package.py').read_text())

    def test_one_existing_window_collector_and_independent_diagnostic_gate(self):
        s=(APP/'diagnostics/WindowFramePerformance.kt').read_text()
        self.assertEqual(1,s.count('addOnFrameMetricsAvailableListener(session.listener, target)'))
        self.assertIn('if (epoch == null && !diagnostic && !automaticBack && !automaticPopup)',s)
        self.assertIn('if (diagnostic) incident.add(page, frame)',s)
        self.assertIn('if (!host.diagnostic && (!state.loaded || !state.enabled || state.unavailable))',s)
        self.assertIn('it.kind != "main"',s)
        self.assertIn('if (kind != "main" && !diagnostic && log.captureEpoch() == null &&',s)
        self.assertIn('!PopupPerformance.capture.observing(this, window)) return',s)
        self.assertIn('session.incident.flush()',s)
        self.assertIn('removeOnFrameMetricsAvailableListener',s)

    def test_scroll_probe_is_epoch_bounded_and_stacks_use_frame_clock(self):
        s = (APP/'diagnostics/WindowFramePerformance.kt').read_text()
        probe = s.split('private fun scrollProbe(active: Boolean)', 1)[1].split('internal fun requestPopup', 1)[0]
        self.assertLess(probe.index('val epoch = log.captureEpoch() ?: return'), probe.index('worker.postDelayed'))
        self.assertLess(probe.index('scrollTicket != ticket'), probe.index('main.stackTrace'))
        for token in ('var remaining = 12', 'if (--remaining > 0', 'end - start < 3_000_000L',
                      '"start_ns", start', '"end_ns", end', 'log.append(epoch', '.take(32)'):
            self.assertIn(token, probe)
        self.assertIn('host?.context(window, token, route)', s)
        self.assertIn('if (safePhase == "idle") null else "chat-scroll=$safePhase${details?.routeSuffix.orEmpty()}"', s)
        chat = (APP/'ui/screens/chat/conversation/ChatMessageList.kt').read_text()
        self.assertIn('currentNestedTail.scroller?.isScrollInProgress == true -> "inner-scroll"', chat)

    def test_document_growth_keeps_the_clip_without_snapping_the_body(self):
        src = (APP / 'ui/screens/chat/conversation/ChatMessageList.kt').read_text()
        restore = (APP / 'ui/screens/chat/conversation/ChatFollowCorrection.kt').read_text().split('fun correctFollowClearance()', 1)[1].split('fun ', 1)[0]
        self.assertIn('pacedKey != null && pacedKey == tailKey', restore)
        self.assertIn('if (!viewportCorrection && !sameFrameReasoning && !workflowTextGrowth &&', restore)
        self.assertIn('(pacedLiveBody || nestedTail.textClearance.pacedFollowing)) return', restore)
        self.assertNotIn('liveDocumentOverflow', restore)
        self.assertIn('paceDocumentFollow = turn.listKey == pacedDocumentOwner', src)
        self.assertIn('!paceDocumentFollow && follows() && !state.followCatchup', src)
        self.assertIn('val pinnedOffset = if (paceDocumentFollow) placed else maximum', src)
        self.assertIn('pacedOwner != tailKey &&', (APP / 'ui/screens/chat/conversation/ChatFollowDriver.kt').read_text().split('val documentOverflow =', 1)[1].split('var delta', 1)[0])

    def test_chat_geometry_trace_is_capture_bounded(self):
        root = __import__('pathlib').Path(__file__).resolve().parents[1]
        trace = (root / 'app/src/main/kotlin/app/daiyu/android/diagnostics/ChatGeometryTrace.kt').read_text()
        window = (root / 'app/src/main/kotlin/app/daiyu/android/diagnostics/WindowFramePerformance.kt').read_text()
        self.assertIn('MAX_ROWS_PER_SECOND = 240', trace)
        self.assertIn('if (last[event] == signature) return', trace)
        self.assertIn('ChatGeometryTrace.sink = if (log.captureEpoch() == null) null else', window)
        self.assertIn('ChatGeometryTrace.sink = null', window)

    def test_tail_edge_handoff_scroll_probe_preserves_signed_input_and_anchor(self):
        chat = (APP / 'ui/screens/chat/conversation/ChatMessageList.kt').read_text()
        probe = chat.split('private fun traceHandoffScroll', 1)[1].split('override fun onPreScroll', 1)[0]
        for token in ('ChatGeometryTrace.active', 'System.nanoTime() > handoff.edgeHandoffDrawUntilNs',
                      'handoff.edgeHandoffScrollSamples >= 24', '"available_y_px" to available.y',
                      '"consumed_y_px" to consumedY', 'handoff.edgeHandoffConsumedY += consumedY'):
            self.assertIn(token, probe)
        self.assertLess(probe.index('handoff.edgeHandoffConsumedY += consumedY'),
                        probe.index('handoff.edgeHandoffScrollSamples >= 24'))
        self.assertIn('traceHandoffScroll("pre", available, source, consumedY = null, replayY = replayY)', chat)
        self.assertIn('traceHandoffScroll("post", available, source, consumedY = consumed.y)', chat)
        draw = chat.split('sample("chat_tail_edge_handoff_draw"', 1)[1].split('userMessageEntrance?', 1)[0]
        for field in ('total_consumed_y_px', 'anchor_index', 'anchor_offset_px', 'preceding_height_px'):
            self.assertIn('"' + field + '"', draw)

    def test_tail_edge_handoff_compares_nested_scroll_with_the_original_pointer(self):
        chat = (APP / 'ui/screens/chat/conversation/ChatMessageList.kt').read_text()
        pointer = chat.split('val pointerEpoch = touchEpoch', 1)[1].split('val movement =', 1)[0]
        self.assertIn('handoffPointer.begin(pointerEpoch, down.uptimeMillis)', pointer)
        self.assertIn('change.position.y - change.previousPosition.y', pointer)
        self.assertLess(pointer.index('PointerEventPass.Initial'), pointer.index('PointerEventPass.Final'))
        self.assertNotIn('.consume(', pointer)
        probe = chat.split('private fun traceHandoffScroll', 1)[1].split('override fun onPreScroll', 1)[0]
        for token in ('handoffPointer.epoch == touchEpoch && handoff.edgeHandoffTouchEpoch == touchEpoch',
                      'handoffPointer.totalY - handoff.edgeHandoffPointerTotalY', '"pointer_last_dy_px"', '"pointer_pressed"'):
            self.assertIn(token, probe)

    def test_main_looper_probe_is_capture_bounded(self):
        s = (APP/'diagnostics/WindowFramePerformance.kt').read_text()
        self.assertIn('looperProbe.update(handler.takeIf { log.captureEpoch() != null })', s)
        self.assertLess(s.index('looperProbe.update(null)'), s.index('sessions.keys.toList().forEach(::detach)'))
        p = (APP/'diagnostics/MainLooperProbe.kt').read_text()
        for token in ('looper.setMessageLogging(null)', 'const val SLOW_MS = 8L', 'MAX_ROWS_PER_SECOND = 80',
                      'if (sequence != id || startedNs != start) return', '"main_slow_message"', '"main_slow_stack"'):
            self.assertIn(token, p)
        self.assertIn('Regex("""[@\\{][0-9a-f]{5,}\\}?""")', p)
        q = (APP/'storage/SQLiteText.kt').read_text()
        self.assertIn('RuntimeDiagnostics.slow(RuntimeDiagnostics.Stage.SQL_TEXT_READ, started, 4)', q)

    def test_large_sql_text_trace_records_only_fixed_source_and_byte_count(self):
        q = (APP/'storage/SQLiteText.kt').read_text()
        self.assertIn('if (initial.first < CHUNK_BYTES) return decode()', q)
        self.assertIn('RuntimeDiagnostics.measure(RuntimeDiagnostics.Stage.SQL_TEXT_LARGE_READ,', q)
        self.assertIn('revision = diagnosticField(table, column), size = initial.first) { decode() }', q)
        codes = q.split('internal fun diagnosticField', 1)[1].split('internal fun decodeChunks', 1)[0]
        for code in range(1, 10):
            self.assertEqual(1, codes.count(f'-> {code}L'))
        self.assertNotIn('id:', codes)
        self.assertNotIn('getBlob', codes)

    def test_interaction_observer_reads_only_discrete_phases(self):
        s=(APP/'diagnostics/WindowFramePerformance.kt').read_text().split('internal fun ObserveDiagnosticInteraction',1)[1]
        self.assertIn('val phase = current.value()', s)
        self.assertIn('phase to details', s)
        self.assertIn('val diagnostic = app.daiyu.android.BuildConfig.JANK_DIAGNOSTICS',s)
        self.assertIn('if (!diagnostic && kind != "chat-scroll") return',s)
        self.assertLess(s.index('if (!diagnostic) return@collect'), s.index('JankDiagnostics.beginPhase'))
        self.assertIn('finally',s)
        self.assertIn('JankDiagnostics.endPhase',s)
        self.assertIn('JankDiagnostics.beginPhase',s)
        self.assertIn('incident.checkpoint()', (APP/'diagnostics/WindowFramePerformance.kt').read_text())
        for path,kind in [('ui/screens/chat/conversation/ChatMenuLayer.kt','menu'),('ui/screens/chat/conversation/ChatMessageList.kt','chat-scroll'),('ui/navigation/PageBackGestures.kt','navigation'),('ui/components/DaiyuDropdownMenu.kt','popup'),('ui/components/ConversationSidePaneScaffold.kt','drawer')]:
            source=(APP/path).read_text()
            marker='ObserveDiagnosticInteraction("'+kind+'"'
            self.assertIn(marker, source)
            prefix,tail=source.split(marker,1)
            indent=re.match(r'[ \t]*',prefix.rsplit('\n',1)[-1]).group()
            block=re.split(r'(?m)^'+re.escape(indent)+r'\}',tail,maxsplit=1)[0]
            self.assertNotIn('fraction.value',block)
            self.assertNotIn('firstVisibleItemScrollOffset',block)

    def test_chat_scroll_sections_use_only_tracing_and_discrete_reply_details(self):
        helper = (APP / 'diagnostics/ChatScrollFrameContext.kt').read_text()
        # Disabled tracing must remain a direct call in production. Only an
        # installed replay probe needs a timing span without a system section.
        trace = helper.split('inline fun <T> chatScrollTrace(', 1)[1].split('\n}', 1)[0]
        self.assertIn('Build.VERSION.SDK_INT >= 29 && Trace.isEnabled()', helper)
        self.assertIn(' '.join((
            'val probe = ReplayFrameProbe.sink', 'val system = chatSystemTraceEnabled()',
            'if (!system && probe == null) return block()',
            'val start = if (probe == null) 0L else System.nanoTime()',
            'if (system) Trace.beginSection(name)',
            'return try { block() } finally {', 'if (system) Trace.endSection()',
            'if (probe != null) ReplayFrameProbe.named(probe, name, start, System.nanoTime())', '}',
        )), ' '.join(trace.split()))
        self.assertEqual(trace.count('Trace.beginSection('), 1)
        self.assertEqual(trace.count('Trace.endSection('), 1)
        self.assertNotIn('Log.', trace)
        self.assertNotIn('ChatGeometryTrace', helper)
        chat = (APP / 'ui/screens/chat/conversation/ChatMessageList.kt').read_text()
        label = chat.split('readChatScrollContext = {', 1)[1].split('}) {', 1)[0]
        for token in ('tail.isStreaming', 'PRESENTATION_PENDING', 'currentNestedTail.bounded', 'following = followBottom'):
            self.assertIn(token, label)
        for token in ('ScrollOffset', 'layoutInfo', 'contentHeight', 'listKey'):
            self.assertNotIn(token, label)
        for owner in ('list', 'tail'):
            for stage in ('measure', 'place', 'draw'):
                self.assertEqual(chat.count('chatScrollTrace("daiyu.chat.' + owner + '.' + stage + '")'), 1)
        window = (APP / 'diagnostics/WindowFramePerformance.kt').read_text().split('internal fun ObserveDiagnosticInteraction', 1)[1]
        self.assertLess(window.index('phase != "idle"'), window.index('chatContext.value?.invoke()'))
        self.assertLess(window.index('Trace.beginAsyncSection(it, cookie)'), window.index('if (!diagnostic) return@collect'))
        self.assertIn('chatSpan?.let { android.os.Trace.endAsyncSection(it, cookie) }', window.split('} finally {', 1)[1])

    def test_concrete_draw_and_freeze_spans_do_not_cross_suspension_as_sync_sections(self):
        helper = (APP/'diagnostics/JankDiagnostics.kt').read_text()
        section = helper.split('inline fun <T> section(', 1)[1].split('    fun ready()', 1)[0]
        self.assertLess(section.index('if (!BuildConfig.JANK_DIAGNOSTICS)'), section.index('Trace.beginSection'))
        self.assertIn('finally { Trace.endSection() }', section)
        menu = (APP/'ui/screens/chat/conversation/ChatMenuLayer.kt').read_text()
        for name in ('wide', 'tight'):
            self.assertIn('JankDiagnostics.section("daiyu.menu-shadow=' + name + '")', menu)
        preview = (APP/'ui/navigation/PageBackPreviewLayers.kt').read_text()
        freeze = preview.split('private fun freeze(', 1)[1].split('    private fun capture(', 1)[0]
        self.assertIn('freezeForNavigation(frame)', freeze)
        self.assertNotIn('frame.ready?.takeIf', freeze)
        self.assertNotIn('scope.launch', freeze)
        self.assertIn('private val snapshot: suspend (Frame) -> ImageBitmap = { frame -> frame.layer.toImageBitmap() }', preview)
        self.assertNotIn('snapshot(frame)', freeze)
        capture = preview.split('private fun capture(', 1)[1].split('    fun frame(', 1)[0]
        self.assertLess(capture.index('section("daiyu.back-preview=freeze-start")'), capture.index('scope.launch(start = CoroutineStart.UNDISPATCHED)'))
        self.assertLess(capture.index('beginPhase("daiyu.back-preview=freeze"'), capture.index('withContext(NonCancellable) { snapshot(frame) }'))
        self.assertRegex(capture, r'finally\s*\{\s*JankDiagnostics\.endPhase\("daiyu\.back-preview=freeze", traceCookie\)')

    def test_incident_is_bounded_and_off_callback_disk_io(self):
        s=(APP/'diagnostics/JankDiagnostics.kt').read_text()
        self.assertIn('ArrayBlockingQueue(4)',s)
        self.assertIn('sequence % 6',s)
        self.assertLess(s.index('writer.execute'),s.index('temp.writeText'))
        for token in ('saved_monotonic_ns','saved_boottime_ns','postroll_complete','stages_ns'): self.assertIn(token,s)
        for token in ('conversationId','messageId','window.title','exception.message','getStackTrace'): self.assertNotIn(token,s)
        ring=(APP/'diagnostics/JankIncidentBuffer.kt').read_text()
        for token in ('history.size > 480','rows.size >= 960','15_000_000_000L','!frame.firstDraw'): self.assertIn(token,ring)

    def test_system_trace_is_root_owned_bounded_and_triggered_after_slow_frame(self):
        shell=(ROOT/'scripts/diagnostics/record-ui-jank.sh').read_text()
        config=(ROOT/'scripts/diagnostics/ui-jank.pbtxt').read_text()
        self.assertNotIn('while ! grep -q DAIYU_JANK_READY',shell)
        self.assertIn('timeout -s TERM -k 5 900',shell)
        self.assertIn("trap 'exit 143' TERM",shell)
        self.assertIn('perfetto --background-wait',shell)
        self.assertLess(shell.index('METADATA_BASELINE=$(metadata_signature)'), shell.index('perfetto --background-wait'))
        self.assertIn('test \"$METADATA_NOW\" != \"$METADATA_BASELINE\"',shell)
        self.assertIn('PERFETTO_START_EARLY_EXIT',shell)
        self.assertIn('PERFETTO_SESSION_NOT_STARTED',shell)
        self.assertLess(shell.index('SESSION_STATE=$(perfetto --query'),shell.index('echo \"TRACE_ARMED'))
        self.assertIn('trigger_perfetto daiyu_ui_jank_v1',shell)
        self.assertLess(shell.index('trigger_perfetto daiyu_ui_jank_v1'),shell.index('copy_metadata \"trigger-$INDEX\"'))
        self.assertLess(shell.index('target-pid-start-$INDEX'),shell.index('echo \"TRACE_ARMED'))
        self.assertIn('target-pid-end-$INDEX',shell)
        self.assertIn('"$INDEX" -lt 6',shell)
        self.assertIn(' -lt 900',shell)
        self.assertNotIn('input tap',shell)
        self.assertNotIn('am start',shell)
        self.assertNotRegex(config,r'(?m)^\s*duration_ms:')
        self.assertIn('trigger_timeout_ms: 900000',config)
        self.assertIn('fill_policy: RING_BUFFER',config)
        self.assertIn('stop_delay_ms: 2000',config)
        self.assertIn('clear_period_ms: 5000',config)
        self.assertIn('scan_all_processes_on_start: true',config)

    def test_metadata_signature_detects_final_writes_without_logs_and_ignores_tmp(self):
        source=(ROOT/'scripts/diagnostics/record-ui-jank.sh').read_text()
        function=source.split('metadata_signature() {',1)[1].split('\n}',1)[0]
        with tempfile.TemporaryDirectory() as directory:
            def signature():
                return subprocess.run(['sh','-c','DIR="$1";'+function,'sh',directory],
                                      check=True,text=True,capture_output=True).stdout
            self.assertEqual('',signature())
            temporary=Path(directory)/'incident-1.tmp'
            temporary.write_text('{}')
            self.assertEqual('',signature())
            target=Path(directory)/'incident-1.json'
            temporary.replace(target)
            first=signature()
            self.assertTrue(first)
            self.assertEqual(first,signature())
            original=target.stat()
            temporary.write_text('{}')
            os.utime(temporary,ns=(original.st_atime_ns,original.st_mtime_ns))
            temporary.replace(target)
            self.assertNotEqual(first,signature())
            first=signature()
            target.write_text('{"complete":true}')
            self.assertNotEqual(first,signature())
            second=signature()
            stat=target.stat()
            os.utime(target,(stat.st_atime,stat.st_mtime+15))
            self.assertNotEqual(second,signature())

    def test_session_match_requires_exact_name_and_started_state(self):
        source=(ROOT/'scripts/diagnostics/record-ui-jank.sh').read_text()
        rule=re.search(r"awk -v name=\"\$SESSION\" '([^']+)'",source).group(1)
        for row,expected in [
            ('3 0 STARTED (2) 69632 900 4 16:31:31 daiyu-jank-10-1',True),
            ('3 0 STARTED (2) 69632 900 4 16:31:31 daiyu-jank-10-10',False),
            ('3 0 CONFIGURED (2) 69632 900 4 16:31:31 daiyu-jank-10-1',False),
            ('Tracing sessions: 1 (started: 0)',False),
            ('',False),
        ]:
            with self.subTest(row=row):
                result=subprocess.run(['awk','-v','name=daiyu-jank-10-1',rule],input=row+'\n',
                                      text=True,capture_output=True,check=True)
                self.assertEqual(expected,bool(result.stdout.strip()))


class DisclosureEvidenceContract(unittest.TestCase):
    def test_foreground_ink_wait_trace_distinguishes_frame_gap_and_unadvanced_cursor(self):
        ink = (ROOT / 'app/src/main/kotlin/app/daiyu/android/ui/screens/chat/conversation/MarkdownInk.kt').read_text()
        trace = ink.split('fun traceForegroundWait', 1)[1].split('fun canStep', 1)[0]
        for field in ('last_drawn_chars', 'admitted_chars', 'can_step', 'clearance_held', 'publication_ready',
                      'receipt_start_chars', 'receipt_length_chars', 'previous_leaf_end_chars', 'next_leaf_end_chars',
                      'before_cursor_kind', 'at_cursor_kind'):
            self.assertIn(f'"{field}"', trace)
        self.assertNotRegex(trace, r'to displayText(?!\.length)')
        self.assertIn('inkWaitSlotKind(displayText.getOrNull(cursor - 1))', trace)
        self.assertIn('inkWaitSlotKind(displayText.getOrNull(cursor))', trace)
        labels = ink.split('private fun inkWaitSlotKind', 1)[1].split('internal val LocalMarkdownInk', 1)[0]
        self.assertEqual({'outside', 'object_placeholder', 'line_break', 'whitespace', 'text'},
                         set(re.findall(r'-> "([a-z_]+)"', labels)))
        receipts = ink.split('fun acknowledgeDraw', 1)[1].split('fun paintPositionForWrap', 1)[0]
        self.assertIn('if (app.daiyu.android.diagnostics.ChatGeometryTrace.active)', receipts)
        self.assertIn('lastReceiptStart = offset', receipts)
        self.assertIn('lastReceiptLength = length', receipts)
        retained = (ROOT / 'app/src/main/kotlin/app/daiyu/android/diagnostics/FramePerformanceLog.kt').read_text()
        self.assertIn('"reply_ink_wait", "reply_body_blocked"', retained.split('val workflowMotionEvents = setOf(', 1)[1])
        for phase in ('frame_gap', 'stationary', 'resumed'):
            self.assertIn(f'"{phase}"', ink)
        self.assertIn('now - stationarySince >= 750_000_000L', ink)
        self.assertIn('!stationaryReported && cursorBefore == ink.position', ink)

    def test_reply_first_glyph_trace_reports_cursor_and_fixed_route(self):
        base = ROOT / 'app/src/main/kotlin/app/daiyu/android/ui/screens/chat/conversation'
        ink = (base / 'MarkdownInk.kt').read_text()
        chat = (base / 'ChatMessageList.kt').read_text()
        for route in ('foreground', 'offscreen', 'background', 'initial'):
            self.assertIn(f'"{route}"', ink)
        self.assertIn('if (normalized > position) lastAdvanceRoute = route', ink)
        self.assertIn('whole > 0 && firstGlyphCursor == null', ink)
        self.assertIn('"first_glyph_cursor_chars" to ink?.firstGlyphCursor', chat)
        self.assertIn('"first_glyph_route" to ink?.firstGlyphRoute', chat)

    def test_reveal_and_geometry_share_bounded_metadata_without_text_payloads(self):
        root = Path(__file__).resolve().parents[1]
        base = root / 'app/src/main/kotlin/app/daiyu/android/ui/screens/chat/conversation'
        trace = (root / 'app/src/main/kotlin/app/daiyu/android/diagnostics/ChatGeometryTrace.kt').read_text()
        self.assertIn('.put("at_ns", now).put("time_ms", System.currentTimeMillis())', trace)
        self.assertIn('MAX_ROWS_PER_SECOND = 240', trace)
        self.assertIn('MAX_DETAIL_ROWS_PER_SECOND = 1500', trace)
        typing = (base / 'MarkdownTyping.kt').read_text()
        self.assertIn('"reply_reveal_source"', typing)
        self.assertIn('"baseline_origin"', typing)
        chat = (base / 'ChatMessageList.kt').read_text()
        for event in ('reply_text_draw', 'reply_body_state', 'tail_clip_draw'):
            self.assertIn('"' + event + '"', chat)
        self.assertIn('ChatGeometryTrace.sample("reply_text_draw"', chat)
        self.assertIn('ChatGeometryTrace.sample("tail_clip_draw"', chat)
        for value in ('"source_chars" to text.text.length', '"visible_chars" to current.limit(text.itemId)',
                      '"owner" to current.diagnosticOwner', '"clip_top_px" to clipTop',
                      '"clip_bottom_px" to clipBottom', '"body_visible" to bodyVisible'):
            self.assertIn(value, chat)
        for forbidden in ('"source_text" to', '"body_text" to', '"conversation_id" to'):
            self.assertNotIn(forbidden, chat)
        detail = (base / 'WorkflowExpandableContent.kt').read_text()
        self.assertIn('motion.trace("disclosure_detail_draw"', detail)
        self.assertIn('"fraction" to fraction.value', detail)
        header = (base / 'ChatScreen.kt').read_text()
        self.assertIn('"messages_top_clip_px" to listBounds.top - listTop', header)
