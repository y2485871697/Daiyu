"""Display timeline source/SQLite contracts; Android behavior is covered by gated device tests."""
import re
import sqlite3
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SRC = ROOT / 'app/src/main/kotlin/app/daiyu/android'

def source(path):
    return (SRC / path).read_text()

class ChatTimelineContractTest(unittest.TestCase):
    def reconnect_callback(self):
        controller = source('ChatController.kt')
        start = controller.index('reconnect=frozenReconnect.runnerPolicyWithDiagnostics')
        end = controller.index('runtimeStore=bindingStore, receiptBatchExecutor=', start)
        self.assertIn('val bindingStore = checkNotNull(runtimeStore)', controller[:start])
        self.assertTrue(controller[start:end].rstrip().endswith('},'))
        return controller[start:end]

    def test_conversation_delete_cascades_display_events(self):
        sql = re.search(r'db.execSQL\("(CREATE TABLE IF NOT EXISTS chat_timeline_events[^"\n]+)"\)', source('timeline/ChatTimelineStore.kt')).group(1)
        db = sqlite3.connect(':memory:')
        db.execute('PRAGMA foreign_keys=ON')
        db.execute('CREATE TABLE conversations(id TEXT PRIMARY KEY)')
        db.execute(sql)
        db.execute("INSERT INTO conversations VALUES('c')")
        db.execute("INSERT INTO chat_timeline_events VALUES('e','c','m','reconnect','{}',1)")
        db.execute("DELETE FROM conversations WHERE id='c'")
        self.assertEqual([], db.execute('SELECT * FROM chat_timeline_events').fetchall())
        db.close()

    def test_timeline_writer_has_a_separate_lane_and_pins_storage(self):
        controller = source('ChatController.kt')
        persist = controller.split('private fun persistReconnect(', 1)[1].split('private val contextPreparation', 1)[0]
        self.assertIn('timelineExecutor.execute', persist)
        self.assertIn('timelineWriters++', persist)
        self.assertIn('timelineWriters--', persist)
        self.assertIn('timelineWriters!=0 || contextManagementReaders!=0 || closingStorage', controller)
        self.assertIn('timelineExecutor.shutdown()', controller)
        callback = self.reconnect_callback()
        self.assertNotIn('handler.post', callback)
        self.assertIn('synchronized(this)', callback)
        self.assertIn('postReconnectNotice(', callback)

    def test_resume_does_not_hold_controller_monitor_while_entering_budget(self):
        controller = source('ChatController.kt')
        resume = controller.split(
            '    internal fun resume(owner:Message):Boolean', 1
        )[1].split('    private fun childNeedsStopChoice(', 1)[0]

        def normalized(text):
            return ' '.join(re.sub(r'//[^\n]*', '', text).split())

        self.assertEqual(normalized("""
            = resume(owner, null)
            private fun resume(owner: Message, browserPauseEpoch: Long?): Boolean {
                val (lifetime, pauseEpoch) = synchronized(this) {
                    val current = runFor(owner)?.takeIf { it.runner === ownedRunner(owner) &&
                        it.browserVisual?.automationHeld != true
                    } ?: return false
                    current to current.childPauseEpoch
                }
                if (lifetime.runner.state().contextLimited) {
                    synchronized(this) {
                        problem = "上下文超限，请先压缩后继续"; notifyChanged()
                    }
                    return false
                }
                val accepted = if (browserPauseEpoch == null) lifetime.runner.resume()
                    else lifetime.runner.resumeBrowserPause(browserPauseEpoch)
                if (accepted) synchronized(this) {
                    if (installed(lifetime) && ownedRunner(owner) === lifetime.runner) {
                        resumePausedChildren(lifetime, pauseEpoch)
                        notifyChanged()
                    }
                }
                return accepted
            }
        """), normalized(resume))
        self.assertRegex(
            controller,
            r'(?m)^    internal fun resume\(owner:Message\):Boolean'
            r' = resume\(owner, null\)$',
        )
        self.assertIn('resumeOriginal = { epoch -> resume(assistant, epoch) }', controller)

    def test_repeat_summary_is_rejected_before_full_history_expansion(self):
        publish = source('context/ContextService.kt').split('internal fun publishRunCompression(', 1)[1].split('internal fun publishRunArchive(', 1)[0]
        self.assertLess(publish.index('SELECT 1 FROM chat_timeline_events'), publish.index('val originals ='))
        self.assertIn('val text = SummaryCheckpoint.unframe(wrapped) ?: return', publish)
        unframe = source('context/SummaryCheckpoint.kt').split('fun unframe(', 1)[1].split('fun withoutLegacyMarker(', 1)[0]
        for opening, ending in [('opening', 'ending'), ('legacyOpening', 'legacyEnding')]:
            self.assertIn(f'text.startsWith({opening}) && text.endsWith({ending}) -> text.removePrefix({opening}).removeSuffix({ending})', unframe)
        self.assertIn('else -> null', unframe)
        self.assertIn('takeIf { it.isNotBlank() }', unframe)
        self.assertIn('summaryIdentity', source('context/ContextPreparationCoordinator.kt'))
        self.assertIn('configuration.apiModel', source('context/ProviderSummaryModel.kt'))

    def test_compression_timeline_diagnostic_separates_stored_and_anchor_matched_receipts(self):
        timeline = source('context/ContextService.kt').split('internal fun timeline(', 1)[1].split('fun displayHistory(', 1)[0]
        self.assertIn('RuntimeDiagnostics.enabled && includeLegacy && displayAnchors != null', timeline)
        self.assertIn('val exact = latest.anchor.listKey in displayAnchors', timeline)
        self.assertIn('exact || displayAnchors.any { it.startsWith(ownerPrefix) }', timeline)
        self.assertIn('compressionTimelineRead(receipts.size,', timeline)
        self.assertIn('receipts.count { it.anchor.listKey in displayAnchors }', timeline)
        diagnostic = source('diagnostics/RuntimeDiagnostics.kt').split('internal fun compressionTimelineRead(', 1)[1].split('/**', 1)[0]
        self.assertEqual(set(re.findall(r'\.put\("([a-z_]+)"', diagnostic)), {
            'stored', 'matched', 'anchors', 'latest_created_ms', 'latest_exact_anchor', 'latest_owner_present',
        })

    def test_compression_boundary_diagnostics_are_scoped_and_retained_without_message_data(self):
        chat = 'ui/screens/chat/conversation/'
        listing = source(chat + 'ChatMessageList.kt')
        self.assertIn('compressionBounds.isNotEmpty() && ChatGeometryTrace.active', listing)
        self.assertLess(listing.index('disclosureViewport.correctBeforeDraw()'), listing.index('boundary.sample('))
        self.assertIn('onDispose { compressionBounds.remove(boundary) }', listing)
        self.assertIn('onDispose { boundary.cards.remove(boundaryCard) }', source(chat + 'WorkProcessCard.kt'))
        probe = source(chat + 'CompressionBoundaryTrace.kt')
        event = probe.split('ChatGeometryTrace.sample("compression_boundary"', 1)[1]
        for field in ('card_gap_px', 'divider_gap_px', 'next_gap_px', 'title_width_px', 'prior_title_draws'):
            self.assertIn('"' + field + '" to ', event)
        for private in ('rowKey', '.key', '.text', '.summary', 'ownerKey'):
            self.assertNotIn(private, event)
        log = source('diagnostics/FramePerformanceLog.kt')
        self.assertIn('writeRow(bytes, "compression-boundary", compressionBoundaryBytes)', log)
        self.assertIn('exportRows("compression-boundary", compressionBoundaryBytes)', log)
        self.assertRegex(log, r'for \(prefix in listOf\([^\n]*"compression-boundary"')

    def test_compression_uses_frozen_anchor_and_only_unanchored_items_extend_tail(self):
        listing = source('ui/screens/chat/conversation/ChatMessageList.kt')
        self.assertIn('item(key = "chat-context-compressing:${activity.id}"', listing)
        self.assertIn('turns.lastIndex + tailCompressions.size', listing)
        self.assertIn('compressionAfter[turn.listKey]', listing)
        self.assertIn('tailCompressions.forEachIndexed', listing)
        self.assertIn('override val tailIndex get() = currentTailIndex', listing)
        self.assertIn('val index = tailIndex', source('ui/screens/chat/conversation/ChatFollowDriver.kt'))
        item = listing.split('item(key = "chat-context-compressing:${activity.id}"', 1)[1].split('if (turnSpacing && index < tailCompressions.lastIndex', 1)[0]
        self.assertNotIn('animateItem(', item)
        self.assertIn('remember(activity.id)', item)
        self.assertIn('entrance.animateTo(1f, androidx.compose.animation.core.tween(180))', item)
        self.assertLess(item.index('reclaimCompressionLeadGap('), item.index('.graphicsLayer { alpha = entrance.value }'))
        divider = source('ui/screens/chat/conversation/ChatTimelineDivider.kt')
        self.assertIn('!countIsPerCompression || messages > 0 || failure != null', divider)
        self.assertIn('if (!entry.showsDivider()) return', divider)
        self.assertIn('indication = null', divider)

    def test_queued_compression_updates_the_same_progress_row_without_moving_the_receipt(self):
        controller = source('ChatController.kt').split('private fun postCompressionActivity(', 1)[1].split('internal fun timelineHistory(', 1)[0]
        self.assertIn('value.withRetainedProgressPlacement(compressionActivitiesById[value.id])', controller)
        self.assertIn('val anchor = value.anchor ?: message?.let', controller)
        placement = source('timeline/CompressionPlacement.kt')
        self.assertIn('copy(anchor = previous.anchor)', placement)
        listing = source('ui/screens/chat/conversation/ChatMessageList.kt')
        self.assertIn('TurnTimelineNotices(entries, gapAfterTurn(isTailRow), activeNotices', listing)
        divider = source('ui/screens/chat/conversation/ChatTimelineDivider.kt')
        self.assertIn('key(activity.id) { CompressionProgressNotice(activity) }', divider)
        self.assertIn('val status = if (activity.waiting) "等待压缩" else "正在压缩上下文"', divider)

    def test_compression_progress_accounts_for_space_outside_the_notice(self):
        listing = source('ui/screens/chat/conversation/ChatMessageList.kt')
        self.assertIn('val composerVisualGap = tailClearance + pendingReplyGap +', listing)
        self.assertIn('if (composerBottomInset > 0.dp) ChatComposerVisualTopInset else 0.dp', listing)
        self.assertIn('!last || replacementSpace.placeholderKey != null -> ChatTurnSpacing', listing)
        self.assertIn('tailCompressions.isNotEmpty() || localSendFailureKey != null -> standaloneGap', listing)
        self.assertIn('else -> composerVisualGap', listing)
        self.assertIn('tailHasCompressionProgress -> 4.dp', listing)
        self.assertIn('else -> ChatTailClearance', listing)
        self.assertIn('if (hasPrecedingItem) Modifier.reclaimCompressionLeadGap(standaloneGap)', listing)
        self.assertIn('index == tailCompressions.lastIndex && localSendFailureKey == null', listing)
        self.assertIn('noticePadding(precedingGap, followingGap)', listing)
        self.assertIn('noticePadding(precedingGap, composerVisualGap)', listing)
        self.assertIn('val standaloneGap = TimelineNoticeGap', listing)
        self.assertIn('val turnSpacing = localSendFailureKey != null ||', listing)
        self.assertIn('if (turnSpacing && index < tailCompressions.lastIndex) ArchiveBoundaryGap()', listing)
        self.assertIn('val precedingGap = if (tailIndex > 0 || replacementSpace.placeholderKey != null) ArchiveTurnSpacing', listing)
        divider = source('ui/screens/chat/conversation/ChatTimelineDivider.kt')
        self.assertIn('maxOf(TimelineNoticeGap, leadingGap, trailingGap)', divider)
        self.assertIn('top = gap - leadingGap, bottom = if (last) gap - trailingGap else 0.dp', divider)

    def test_external_gap_belongs_to_the_visible_stack_not_the_final_compression(self):
        chat = 'ui/screens/chat/conversation/'
        listing = source(chat + 'ChatMessageList.kt')
        self.assertNotIn('entry === lastDivider', listing)
        self.assertIn('TurnTimelineNotices(entries, gapAfterTurn(isTailRow)', listing)
        self.assertIn('TurnTimelineNotices(entries, if (ordinal == content.turns.lastIndex) trailingGap else ArchiveTurnSpacing)',
                      source(chat + 'IndexedHistoryRow.kt'))
        divider = source(chat + 'ChatTimelineDivider.kt')
        group = divider.split('internal fun TurnTimelineNotices(', 1)[1].split('internal fun CompressionProgressNotice(', 1)[0]
        self.assertIn('if (active.isEmpty() && entries.none { it.showsDivider() }) return', group)
        self.assertEqual(1, group.count('noticePadding('))
        self.assertLess(group.index('noticePadding('), group.index('entries.forEach'))
        self.assertLess(group.index('entries.forEach'), group.index('active.forEach'))

    def test_timeline_lines_use_readable_theme_foreground_at_the_existing_half_dp_height(self):
        divider = source('ui/screens/chat/conversation/ChatTimelineDivider.kt')
        self.assertIn('val line = MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = .5f)', divider)
        self.assertNotIn('val line = MiuixTheme.colorScheme.outline', divider)
        self.assertEqual(2, divider.count('Modifier.weight(1f).height(.5.dp).background(line)'))
        self.assertIn('val color = MiuixTheme.colorScheme.onSurfaceVariantSummary', divider)
        status_divider = divider.split('internal fun ChatTimelineDivider(', 1)[1]
        self.assertIn('.testTag("timeline:$id").padding(padding).noticeSlot()', status_divider)
        self.assertIn('.padding(horizontal = 20.dp).noticeSlot()', divider)
        self.assertNotIn('trailingGap', status_divider)
        self.assertNotIn('.padding(horizontal = 20.dp', status_divider)
        self.assertIn('style = MiuixTheme.textStyles.footnote2, color = color', divider)

    def test_reconnect_notice_is_run_owned_and_cleared_when_that_owner_is_fenced(self):
        controller = source('ChatController.kt')
        fence = controller.split('private fun fenceRun(', 1)[1].split('compressionActivitiesById.entries', 1)[0]
        self.assertIn('if (problem == lifetime.reconnectNotice) problem = null', fence)
        self.assertIn('lifetime.reconnectNotice = null', fence)
        notice = controller.split('fun postReconnectNotice(', 1)[1].split('val observedModel', 1)[0]
        self.assertIn('problem == original.reconnectNotice', notice)
        self.assertIn('original.reconnectNotice = message', notice)
        self.assertIn('!original.fenced', notice)

    def test_reconnect_timer_only_runs_in_running_state_and_resume_reuses_the_same_segment(self):
        divider = source('ui/screens/chat/conversation/ChatTimelineDivider.kt')
        self.assertIn('LaunchedEffect(entry.id, status, supplied)', divider)
        self.assertIn('elapsed = if (status == "running") maxOf(elapsed, supplied) else supplied', divider)
        self.assertIn('if (status == "running")', divider)
        self.assertIn('delay(1000)', divider)
        self.assertIn('"running" -> "正在重连：${formatReconnectElapsed(elapsedMs)}"', divider)
        self.assertIn('"succeeded" -> "已重连"', divider)
        self.assertIn('"stopped" -> "已停止重连"', divider)
        budget = source('model/reconnect/ModelErrorReconnect.kt')
        self.assertIn('sendLocked("stopped")', budget)
        self.assertIn('private val id = UUID.randomUUID().toString()', budget)
        self.assertEqual(1, budget.count('UUID.randomUUID().toString()'))
        callback = self.reconnect_callback()
        self.assertIn('reconnectTransitionAllowed(previous.status, event.status)', callback)
        self.assertIn('reconnectTransitionAllowed(prior.status, entry.status)', source('timeline/ChatTimelineStore.kt'))
        self.assertIn('pausedDurationMs += (timing.nowMs() - pauseStart).coerceAtLeast(0)', budget)

    def test_reconnect_details_use_live_actual_errors_without_lifecycle_text(self):
        divider = source('ui/screens/chat/conversation/ChatTimelineDivider.kt')
        summary = divider.split('val summary = {', 1)[1].split('val model =', 1)[0]
        self.assertIn('?: entry.reason', summary)
        self.assertIn('reconnectErrorDetailsForDisplay(', summary)
        body = divider.split('if (showDetails && hasDetails)', 1)[1]
        self.assertNotIn('reconnectLabel(', body)
        self.assertNotIn('累计耗时', body)
        self.assertIn('TimelineDetailsSheet(summary', body)
        controller = source('ChatController.kt')
        self.assertIn('reconnectErrorDetails(event.reason, event.diagnostic)', controller)
        runner = (ROOT / 'core-domain/src/main/kotlin/app/daiyu/android/domain/ChatRunner.kt').read_text()
        self.assertIn('reconnectBudget?.updateReason(reported.failure, reported.diagnostic)', runner)
        self.assertLess(runner.index('reconnectBudget?.updateReason(reported.failure, reported.diagnostic)'),
                        runner.index('classified !in policy.failures'))
        self.assertIn('val policy = childRecovery?.policy ?: options.reconnect', runner)
        self.assertIn('if (reported != null && !controlInterruption) reconnectBudget?.updateReason(', ' '.join(runner.split()))
        self.assertIn('attemptFence != pauseEpoch', runner)

    def test_unretried_errors_share_the_notice_sheet_and_reconnect_errors_are_not_duplicated(self):
        divider = source('ui/screens/chat/conversation/ChatTimelineDivider.kt')
        self.assertIn('TimelineNotice("request-error:$id", "请求失败", "错误详情", true, false,', divider)
        self.assertIn('TimelineDetailsSheet(summary(), { showDetails = false }, title, compressorLabel, noticeId = id)', divider)
        listing = source('ui/screens/chat/conversation/ChatMessageList.kt')
        self.assertIn('ChatFailureDivider(turn.listKey, turn.error)', listing)
        self.assertNotIn('Text(turn.error', listing)
        mapper = source('ui/screens/chat/conversation/ChatTurnMapper.kt')
        index = mapper.split('for (entry in reconnects) {', 1)[1].split('val nextSegment =', 1)[0]
        self.assertIn('val anchor = entry.anchor', index)
        self.assertIn('val owner = TurnOwner(anchor.conversationId, anchor.runId, anchor.messageId)', index)
        self.assertIn('if (entry.status == "failed") failedReconnects.add(owner)', index)
        self.assertIn('error = message.error?.takeUnless { owner in failedReconnects }', mapper)

    def test_timeline_only_publication_rechecks_reconnect_error_ownership(self):
        activity = source('MainActivity.kt')
        compare = activity.split('private fun sameReconnectPositions(', 1)[1].split('return index == current.size', 1)[0]
        for token in ('entry.id != next.id', 'entry.anchor != next.anchor', 'entry.position != next.position',
                      '(entry.status == "failed") != (next.status == "failed")'):
            self.assertIn(token, compare)
        self.assertNotIn('entry.elapsedMs', compare)
        self.assertNotIn('entry.reason', compare)
        remap = activity.split('val remapTurns =', 1)[1].split('val traceProjection', 1)[0]
        self.assertIn('visibleTimeline !== chatState.timeline && !sameReconnectPositions(reconnects, chatState.timeline)', remap)

    def test_backup_v7_validates_display_payload_and_authoritative_anchor(self):
        backup = source('backup/NeutralBackupService.kt')
        self.assertIn('columnsFor(8)', backup)
        self.assertIn('validatePayload(archiveVersion, "export-validation"', backup)
        self.assertIn('spool.write(archiveVersion, payload, portable)', backup)
        self.assertIn('require(entry.anchor.listKey in anchors)', backup)
        codec = source('timeline/ChatTimelineStore.kt')
        self.assertIn('keys == common + detail', codec)
        self.assertIn('setOf("provider", "model", "protocol")', codec)
        self.assertIn('require(it in 0..50000)', codec)

    def test_async_reader_rechecks_revision_after_its_own_completion(self):
        activity = source('MainActivity.kt').split('private fun refreshTimeline(projection: TimelinePublication)', 1)[1].split('private fun publishChat()', 1)[0]
        self.assertIn('timelineRead === kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]', activity)
        self.assertIn('controller.timelineVersion(id) != revision || editorGeneration != generation', activity)
        self.assertIn('val anchors = projection.currentTimelineAnchors()', activity)
        self.assertIn('val admitted = TimelinePublication()', activity)
        self.assertEqual(2, activity.count('admitted.currentTimelineAnchors() != anchors'))
        self.assertIn('publishChat(rowsChanged = false, projection = admitted)', activity)
        self.assertLess(activity.index('timelineRead = null', activity.index('finally')), activity.index('refreshTimeline(admitted)', activity.index('finally')))
        self.assertLess(activity.index('timelineRead = task'), activity.index('task.start()'))

    def test_dialog_native_frame_reads_captured_nodes_without_main_thread_test_synchronization(self):
        test = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/ChatTimelineDividerTest.kt').read_text()
        body = test.split('val (windowBounds, cardBounds, safeBounds) = awaitStableWindowFrame(view) {', 1)[1].split('val blankBottom', 1)[0]
        self.assertNotIn('fetchSemanticsNode()', body)
        self.assertIn('viewportNode.boundsInRoot', body)
        self.assertIn('cardNode.boundsInRoot', body)
        self.assertIn('cardNode.layoutInfo.coordinates.isAttached', body)
        self.assertIn('viewport.performTouchInput { click(outside - windowBounds.topLeft) }', test)
        self.assertIn('assertEquals(1, dismissals)', test)

if __name__ == '__main__':
    unittest.main()
