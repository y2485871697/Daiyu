"""Check that passive reply-arrival, draw and press evidence has a dedicated export."""
from pathlib import Path
import unittest

SRC = Path(__file__).resolve().parents[1] / 'app/src/main/kotlin/app/daiyu/android'


class ChatTailFollowDiagnosticsContractTest(unittest.TestCase):
    def test_reopen_probe_is_selection_bound_and_observes_only_mounted_ink(self):
        chat = SRC / 'ui/screens/chat/conversation'
        listing = (chat / 'ChatMessageList.kt').read_text()
        trace = (SRC / 'diagnostics/SidebarSwitchTrace.kt').read_text()
        gate = trace.split('fun beginReplySample()', 1)[1].split('private var drawOrdinal', 1)[0]
        self.assertIn('if (replySampleStarted || !captureGeometry) return null', gate)
        self.assertLess(gate.index('replySampleStarted = true'), gate.index('return token'))
        draw = listing.split('switchListDraw?.invoke describe@{ switchTrace ->', 1)[1].split('switchTrace.recordSwitchGeometry(', 1)[0]
        for guard in ('switchTrace?.captureGeometry == true', 'reply?.listKey == runningReply.listKey', 'last != null'):
            self.assertLess(draw.index(guard), draw.index('switchTrace.beginReplySample()'))
        self.assertLess(draw.index('switchProbe(visit, selection, started)'), draw.index('kotlinx.coroutines.delay(remaining)'))
        self.assertIn('longArrayOf(80L, 240L, 520L, 900L)', draw)
        probe = listing.split('val switchProbe by', 1)[1].split('\n    }', 1)[0]
        for check in ('visit !== switchVisit', 'runningReply == null', '!ChatGeometryTrace.active',
                      'Snapshot.withoutReadObservation', 'elapsed > 1_200L', '"snapshot_chars"', '"ui_text_chars"',
                      '"snapshot_applied"', '"cuts"', 'control?.traceSwitchBody(selection, elapsed, liveRow)'):
            self.assertIn(check, probe)
        body = (chat / 'ReplyPresentationControl.kt').read_text().split('fun traceSwitchBody(', 1)[1].split('\n    }', 1)[0]
        for field in ('lane.diagnosticOwner == null', '"earlier_cut"', '"lane_reopened_chars"', '"initial_chars"',
                      '"part_cursor"', '"last_drawn_chars"', '"lane_instance"', '"first_glyph_cursor"'):
            self.assertIn(field, body)
        for token in (' to liveRow', ' to slot', ' to reply.listKey', ' to part.source', 'inkFor(', '.advance(',
                      '.restorePrefix(', 'acknowledgeDraw(', 'scrollBy(', 'getOrPut('):
            self.assertNotIn(token, probe + body)
        events = (SRC / 'diagnostics/FramePerformanceLog.kt').read_text().split('val replyProgressEvents =', 1)[1].split('val chatTailFollowEvents', 1)[0]
        for event in ('reply_switch_entry', 'reply_switch_body'):
            self.assertIn('sample("' + event + '"', probe + body)
            self.assertIn('"' + event + '"', events)

    def test_live_progress_does_not_require_a_draw_or_restart_on_each_chunk(self):
        chat = (SRC / 'ui/screens/chat/conversation/ChatMessageList.kt').read_text()
        probe = chat.split('val runningReply =', 1)[1].split('// Native recovery frames', 1)[0]
        for token in ('RunStatus.RUNNING', 'ChatGeometryTrace.active', 'Snapshot.withoutReadObservation',
                      'rememberUpdatedState', 'delay(1_000L)', 'runningProbe("timer")',
                      'LaunchedEffect(replyPlayback?.control, runningReply.listKey, resumeFollowEpoch)',
                      '"ui_text_chars"', '"below_edge_px"', '"typing_pending"', '"clearance_held"'):
            self.assertIn(token, probe)
        for action in ('withFrame', 'scrollBy(', 'followBottom =', 'advance(', 'acknowledgeDraw(', '.consume('):
            self.assertNotIn(action, probe)
        self.assertLess(chat.index('runningProbe("before_press")'), chat.index('disclosureViewport.pointerDown(followBottom)'))
        self.assertLess(chat.index('disclosureViewport.pointerUp()'), chat.index('runningProbe("after_release")'))

    def test_publication_paint_and_press_are_separate_and_passive(self):
        chat = (SRC / 'ui/screens/chat/conversation/ChatMessageList.kt').read_text()
        source = chat.split('// Keep source publication separate', 1)[1].split('fun traceTailFollowDraw()', 1)[0]
        self.assertIn('SideEffect {', source)
        self.assertIn('ChatGeometryTrace.active && presentationActive && pageActive && scrollResumed', source)
        self.assertIn('"workflow_completed" to work?.completedStepCount', source)
        draw = chat.split('fun traceTailFollowDraw()', 1)[1].split('val viewportHeightPx', 1)[0]
        self.assertIn('if (!ChatGeometryTrace.active) return', draw)
        self.assertIn('Snapshot.withoutReadObservation', draw)
        for field in ('can_follow', 'draw_enabled', 'tail_clipped_below', 'outer_can_scroll', 'inner_at_end'):
            self.assertIn(f'"{field}"', draw)
        self.assertIn('if (!initialPositionPending) chatScrollTrace("daiyu.chat.list.draw") { drawContent() }\n                    traceTailFollowDraw()', chat)
        press = chat.split('disclosureViewport.pointerDown(followBottom)', 1)[1].split('scrollIntent.press()', 1)[0]
        self.assertIn('"follow_before" to followBottom', press)
        for block in (source, draw, press):
            self.assertIn('ChatGeometryTrace.replayOwnerId', block)
            for unrelated in ('.text', 'scrollBy(', 'requestScrollToItem(', 'consume('):
                self.assertNotIn(unrelated, block.replace('.textClearance', ''))

    def test_tail_handoff_distinguishes_missing_projection_from_offscreen_rows(self):
        chat = (SRC / 'ui/screens/chat/conversation/ChatMessageList.kt').read_text()
        source = chat.split('// Keep source publication separate', 1)[1].split('fun traceTailFollowDraw()', 1)[0]
        draw = chat.split('fun traceTailFollowDraw()', 1)[1].split('val viewportHeightPx', 1)[0]
        for field in ('row', 'user_row', 'reply_owner', 'status'):
            for block in (source, draw):
                self.assertIn(f'"{field}"', block)
        for field in ('incoming_rows', 'live_rows', 'history_rows', 'retained'):
            self.assertIn(f'"{field}"', source)
        for field in ('user_visible', 'layout_rows', 'tail_index', 'first_visible_index',
                      'last_visible_index', 'outer_scrolling', 'inner_migrating'):
            self.assertIn(f'"{field}"', draw)
        # A source rollback may temporarily leave a user row (or no rows) at the tail.
        self.assertNotIn('?: return@withoutReadObservation', draw)
        self.assertNotIn('if (tail != null)', source)
        self.assertIn('last as? ChatTurnUi.User', source)
        self.assertIn('measuredUser?.let(::inViewport)', draw)

    def test_event_allowlist_retention_export_and_clear(self):
        recorder = (SRC / 'diagnostics/FramePerformanceLog.kt').read_text()
        self.assertIn('chatTailFollowFileBytes = minOf(maxFileBytes, 64L * 1024)', recorder)
        for event in ('chat_tail_follow_source', 'chat_tail_follow_draw', 'chat_tail_follow_press', 'reply_body_blocked'):
            self.assertIn(f'"{event}"', recorder.split('private val chatTailFollowEvents', 1)[1].split('val workflowMotionEvents')[0])
        self.assertIn('writeRow(bytes, "chat-tail-follow", chatTailFollowFileBytes)', recorder)
        self.assertIn('.put("chat_tail_follow", exportRows("chat-tail-follow", chatTailFollowFileBytes))', recorder)
        self.assertIn('"chat-tail-follow"', recorder.split('fun clear() =', 1)[1].split('fun export()', 1)[0])

    def test_swipe_trace_distinguishes_edge_transfer_from_completion_and_observes_velocity(self):
        chat = (SRC / 'ui/screens/chat/conversation/ChatMessageList.kt').read_text()
        trace = chat.split('fun traceTailScrollTransfer(', 1)[1].split('val boundaryRequests', 1)[0]
        self.assertIn('if (!ChatGeometryTrace.active) return', trace)
        for field in ('available_velocity_y_px_s', 'consumed_velocity_y_px_s', 'pointer_pressed',
                      'inner_scrolling', 'outer_scrolling', 'boundary_delta_px', 'row_origin_px'):
            self.assertIn(f'"{field}"', trace)
        handoff = (SRC / 'ui/screens/chat/conversation/ChatTailHandoff.kt').read_text()
        self.assertIn('traceTailScrollTransfer(stage, viewport, key)', chat)
        self.assertIn('tailHandoff.transferEdges(boundaryRequests, handoffEpoch)', chat)
        self.assertIn('tailHandoff.settleTerminal(key, nestedTail, handoffEpoch)', chat)
        stop = handoff.split('fun stopBoth(', 1)[1].split('suspend fun transferEdges(', 1)[0]
        self.assertLess(stop.index('stopInner('), stop.index('track.stopScroll('))
        edge, settled = handoff.split('suspend fun transferEdges(', 1)[1].split('suspend fun settleTerminal(', 1)
        self.assertLess(edge.index('traceTransfer("edge_stop"'), edge.index('stopBoth('))
        self.assertLess(edge.index('track.scrollToItem('), edge.index('if (trace) traceEdge('))
        self.assertLess(settled.index('traceTransfer("settled_stop"'), settled.index('stopBoth('))
        self.assertLess(settled.index('track.scrollToItem('), settled.index('move.placed(payBoundary = false)'))
        self.assertLess(settled.index('move.placed(payBoundary = false)'), settled.index('traceTransfer("settled_placed"'))
        history_gestures = chat.split('val historyGestures = remember(listState)', 1)[1]
        for method in ('onPreFling', 'onPostFling'):
            fling = history_gestures.split(f'override suspend fun {method}(', 1)[1].split('return Velocity.Zero', 1)[0]
            self.assertIn('ChatGeometryTrace.active', fling)
            self.assertIn('tailScrollTransferTrace(', fling)
        recorder = (SRC / 'diagnostics/FramePerformanceLog.kt').read_text()
        allowlist = recorder.split('private val chatTailFollowEvents', 1)[1].split('val workflowMotionEvents', 1)[0]
        for event in ('chat_tail_scroll_transfer', 'chat_tail_edge_handoff', 'chat_tail_inner_edge'):
            self.assertIn(f'"{event}"', allowlist)

    def test_reply_top_relay_rebases_only_geometry_keeps_the_original_drag_and_fling(self):
        chat = (SRC / 'ui/screens/chat/conversation/ChatMessageList.kt').read_text()
        inner = chat.split('val innerScroll = rememberScrollableState', 1)[1].split('val relayLifetime', 1)[0]
        self.assertIn('if (!state.bounded) return@rememberScrollableState 0f', inner)
        self.assertIn('if (handoff && !relay)', inner)
        self.assertIn('} else consumed', inner)
        self.assertIn('TailFlingOwnership(state, innerScroll, follows)', inner)
        ownership = chat.split('internal fun TailFlingOwnership(', 1)[1].split('\n}', 1)[0]
        self.assertIn('LaunchedEffect(follows(), state.bounded, state.relayToList)', ownership)
        self.assertIn('if (follows() || (!state.bounded && !state.relayToList)) innerScroll.stopScroll(MutatePriority.PreventUserInput)', ownership)
        self.assertIn('tailHandoff.relayTopEdge(key, viewport, remainder)', chat)
        handoff = (SRC / 'ui/screens/chat/conversation/ChatTailHandoff.kt').read_text()
        relay = handoff.split('fun relayTopEdge(', 1)[1].split('\n    }', 1)[0]
        self.assertIn('val anchorCorrection = -viewport.viewportOffset', relay)
        self.assertIn('track.dispatchRawDelta(anchorCorrection.toFloat())', relay)
        self.assertLess(relay.index('traceTransfer("edge_relay_before"'), relay.index('viewport.startRelay()'))
        self.assertLess(relay.index('track.dispatchRawDelta('), relay.index('measure.forceRemeasure()'))
        self.assertLess(relay.index('measure.forceRemeasure()'), relay.index('if (trace) traceRelay('))
        for intervention in ('stopBoth(', 'stopInner(', 'stopScroll(', 'scrollToItem(', 'nextFrame('):
            self.assertNotIn(intervention, relay)
        self.assertIn('state.bounded || state.relayToList', chat)

    def test_send_scroll_evidence_is_bounded_passive_and_survives_an_offscreen_tail(self):
        chat = (SRC / 'ui/screens/chat/conversation/ChatMessageList.kt').read_text()
        window = chat.split('private class SendScrollTrace {', 1)[1].split('private class RegenerationPositionTrace', 1)[0]
        for token in ('request.diagnosticId == entrance', 'ChatGeometryTrace.active', 'remaining = 96',
                      'remaining--', 'started < 10_000L', 'lastDraw == flags', 'sample("chat_send_scroll"'):
            self.assertIn(token, window)
        probe = chat.split('fun traceSendScroll(', 1)[1].split('DisposableEffect(clearanceLayout)', 1)[0]
        for token in ('withoutReadObservation', 'if (!sendScroll.active()) return', 'sendScroll.changedDraw',
                      'pointer_dy_px', 'velocity_y_px_s', 'inner_remaining_px', 'first_offset_px',
                      'tail_overflow_px', 'request_pending', 'follow_sum_px', 'restore_sum_px'):
            self.assertIn(token, probe)
        for token in ('scrollToItem(', 'scrollBy(', 'requestScrollToItem(', 'followBottom =', 'withFrame',
                      'snapshotFlow', 'delay(', '.text', 'messageId', 'last == null'):
            self.assertNotIn(token, window + probe)
        driver = (SRC / 'ui/screens/chat/conversation/ChatFollowDriver.kt').read_text()
        placement = (SRC / 'ui/screens/chat/conversation/ChatRequestPlacement.kt').read_text()
        self.assertEqual(2, chat.count('override fun trace(phase: String) = traceSendScroll(phase)'))
        for phase in ('history_attach', 'before_press', 'press', 'release', 'pre_fling', 'post_fling',
                      'request_intent', 'request_bottom', 'request_retry', 'request_overflow', 'request_complete',
                      'drag_settled', 'idle_tap_resume', 'disclosure_resume', 'navigation_bottom', 'follow_missing_tail'):
            if phase.startswith('request_'):
                self.assertIn(f'trace("{phase}")', placement)
            elif phase == 'follow_missing_tail':
                self.assertIn(f'trace("{phase}")', driver)
            else:
                self.assertIn(f'"{phase}"', chat)
        gestures = chat.split('val historyGestures = remember(listState)', 1)[1]
        for method, phase in [('onPreFling', 'pre_fling'), ('onPostFling', 'post_fling')]:
            fling = gestures.split(f'override suspend fun {method}(', 1)[1].split('return Velocity.Zero', 1)[0]
            self.assertIn(f'traceSendScroll("{phase}", available.y', fling)
        recorder = (SRC / 'diagnostics/FramePerformanceLog.kt').read_text()
        self.assertIn('sendScrollFileBytes = minOf(maxFileBytes, 128L * 1024)', recorder)
        self.assertIn('row.optString("event") == "chat_send_scroll"', recorder)
        self.assertIn('writeRow(bytes, "chat-send-scroll", sendScrollFileBytes)', recorder)
        self.assertIn('.put("chat_send_scroll", exportRows("chat-send-scroll", sendScrollFileBytes))', recorder)
        self.assertIn('"chat-send-scroll"', recorder.split('fun clear() =', 1)[1].split('fun export()', 1)[0])

    def test_top_edge_separates_nested_remainder_from_first_row_translation(self):
        folder = SRC / 'ui/screens/chat/conversation'
        chat = (folder / 'ChatMessageList.kt').read_text()
        trace = (folder / 'ChatTopEdgeTrace.kt').read_text()
        for token in ('topEdge.begin()', 'topEdge.phase("pointer_end")', 'topEdge.preScroll(replayY)',
                      'topEdge.postScroll(consumed.y, available.y, source == NestedScrollSource.UserInput)',
                      'topEdge.phase("pre_fling", available.y)', 'topEdge.phase("post_fling", available.y, consumed.y)',
                      'topEdge.beforeDraw()', 'topEdge.firstRow(checkNotNull(indexedHistory.slotKey(index)))',
                      'topEdge.firstRow(turn.listKey)'):
            self.assertIn(token, chat)
        self.assertIn('Column(modifier.fillMaxWidth()', (folder / 'IndexedHistoryRow.kt').read_text())
        for token in ('if (!ChatGeometryTrace.active) return', 'budget = 20', 'budget--', 'frames >= 12',
                      'gesture != pointer.epoch', 'started > 8000L', 'item.key != placedKey',
                      'host.localPositionOf(row, Offset.Zero)', '- list.layoutInfo.beforeContentPadding - item.offset',
                      'Snapshot.withoutReadObservation', 'sample("chat_top_edge"', '"drag_remainder_px"',
                      '"fling_remainder_px"', '"row_shift_px"', '"pointer_y_px"', '"relay"'):
            self.assertIn(token, trace)
        for token in ('scrollToItem(', 'scrollBy(', 'dispatchRawDelta(', 'stopScroll(', '.consume()',
                      'mutableStateOf(', 'withFrame', 'snapshotFlow', 'messageId', '"key" to', '.text'):
            self.assertNotIn(token, trace)
        log = (SRC / 'diagnostics/FramePerformanceLog.kt').read_text()
        self.assertIn('topEdgeFileBytes = minOf(maxFileBytes, 128L * 1024)', log)
        self.assertIn('row.optString("event") == "chat_top_edge"', log)
        self.assertIn('writeRow(bytes, "chat-top-edge", topEdgeFileBytes)', log)
        self.assertIn('.put("chat_top_edge", exportRows("chat-top-edge", topEdgeFileBytes))', log)
        self.assertIn('"chat-top-edge"', log.split('fun clear() =', 1)[1].split('fun export()', 1)[0])
