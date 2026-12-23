from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / "app/src/main/kotlin/app/daiyu/android"

class StreamRefreshCostContract(unittest.TestCase):
    def test_control_notifications_coalesce_without_waiting_for_display_vsync(self):
        text = (SOURCE / "ChatController.kt").read_text()
        body = text.split("private fun notifyChanged()", 1)[1].split("/** Real accepted runner events", 1)[0]
        self.assertLess(body.index("changedDispatchPending = true"), body.index("handler.postDelayed"))
        self.assertIn("}, 16L)", body)
        self.assertNotIn("Choreographer", body)
        # A queued handler still collects every owner, and a control change wins over a scoped batch.
        self.assertIn("= enqueueChange(null)", body)
        queued = body.index("if (changedDispatchPending) return")
        self.assertLess(body.index("if (stream == null) globalChange = true"), queued)
        self.assertLess(body.index("else if (!globalChange) changedStreams[stream] = ++streamVersion"), queued)
        flush = body.split("handler.postDelayed", 1)[1]
        deliver = flush.index("dispatchChanged(updates)")
        for step in ("changedDispatchPending = false", "val batch = if (globalChange) null else changedStreams",
                     "changedStreams = linkedMapOf()", "globalChange = false"):
            self.assertLess(flush.index(step), deliver)
        dispatch = text.split("private fun dispatchChanged(streams:", 1)[1].split("private var changedDispatchPending", 1)[0]
        self.assertIn("if(closed) emptyList()", dispatch)
        guard = dispatch.index("if (closed || listeners[listener] !== registration) return@forEach")
        self.assertLess(guard, dispatch.index("if (streams != null && scoped != null) scoped(streams) else listener()"))

    def test_live_owner_updates_before_history_gate(self):
        text = (SOURCE / "MainActivity.kt").read_text()
        body = text.split("private fun refresh()", 1)[1].split("private fun consumeOpenedAttachments", 1)[0]
        overlay = text.split("private fun overlayLiveRows(", 1)[1].split("return changed", 1)[0]
        for condition in ("if (active == null) return null", "message !== active", "message.conversationId == active.conversationId",
                          "message.id == active.id", "message.runId == active.runId", "changed ?: rows.toMutableList()"):
            self.assertLess(overlay.index(condition), overlay.index("result[index] = sequence to active"))
        self.assertIn("private var shown: List<Pair<Long, Message>>", text)
        self.assertIn("shownWindow?.takeIf { it.rows === shown }", text)
        self.assertIn("val messages: List<Message> = if (rows is StreamingMessageRows) rows.messages else rows.map { it.second }", text)
        physical = (SOURCE / 'ChatPhysicalRows.kt').read_text()
        self.assertIn('override fun get(index: Int) = this@StreamingMessageRows[index].second', physical)
        self.assertIn('if (slot >= 0 || row.role != Message.ASSISTANT_ROLE || row.status != RunStatus.RUNNING', physical)
        self.assertLess(body.index('shown = replacement.rows'), body.index('streamingHistoryRefresh.needsRead'))
        self.assertLess(body.index('shownWindow = replacement'), body.index('TimelinePublication(overlay)'))
        self.assertLess(body.index("overlayLiveRows(shown, active)?.let { shown = it }"), body.index("streamingHistoryRefresh.needsRead"))
        self.assertIn("controller.dataRevision, editorGeneration", body)
        self.assertIn("force = refreshHistoryTailConversation == conversation.id", body)

    def test_plain_refresh_prepares_cards_on_worker_and_only_adopts_after_admission(self):
        body = (SOURCE / "MainActivity.kt").read_text().split("private fun loadRefreshedHistory", 1)[1].split("private fun loadAcceptedHistory", 1)[0]
        setup, worker = body.split("withContext(Dispatchers.IO)", 1)
        worker, admission = worker.split("RefreshedWindow(rows, presentations, receipts, timeline)", 1)
        self.assertIn("toolPresentations.copyForRefresh()", setup)
        self.assertNotIn("capturedDisplay == null", worker)
        self.assertLess(worker.index("runInterruptible"), worker.index("val live = controller.activeFor(id)"))
        self.assertIn("val messages = rows.map { it.second.forHistoryPresentation(live) }", worker)
        self.assertIn("val workerRows = ChatTimelineRows(messages)", worker)
        self.assertIn("prepareHistoryPresentations(id.value, workerRows,", worker)
        overlay = admission.index("val overlaid = overlayLiveRows(rows, active)")
        self.assertLess(admission.index("val active = controller.activeFor(id)"), overlay)
        self.assertLess(admission.index("owner != loadedHistoryOwner(id)"), overlay)
        self.assertLess(overlay, admission.index("val refreshed = overlaid ?: rows"))
        self.assertIn("presentations = presentationSeed, checkActive = { context.ensureActive() }", worker)
        self.assertNotIn("toolPresentations.", worker)
        adopt = admission.index("toolPresentations.adoptPrepared(presentations)")
        for guard in ("owner != loadedHistoryOwner(id)", "capturedDisplay !== displayWindow", "if (changed)", "toolPresentations.scope(id.value)"):
            self.assertLess(admission.index(guard), adopt)
        self.assertLess(adopt, admission.index("if (changed) publishChat(rowsChanged = true, projection = admitted)"))

    def test_sidebar_hydration_publishes_delivery_receipts_with_the_rows(self):
        body = (SOURCE / "MainActivity.kt").read_text().split("private fun loadRefreshedHistory", 1)[1].split("private fun loadAcceptedHistory", 1)[0]
        setup, worker = body.split("withContext(Dispatchers.IO)", 1)
        worker, admission = worker.split("RefreshedWindow(rows, presentations, receipts, timeline)", 1)
        self.assertIn("val readReceipts = toolReceiptReader", setup)
        read = worker.index("ChatHistoryPayload.readOne { readReceipts(messages, null) }")
        for guard in ("if (capturedDisplay != null)", "RetainedToolOutcomes.sources(messages)",
                      "ToolReceiptKey(id, data, generation, sources, null)", "delivery.DELIVERY_TOOL",
                      "previousReceipts?.canDisplayFor(key) != true"):
            self.assertLess(worker.index(guard), read)
        self.assertIn("RefreshReceipts(key, snapshot)", worker[read:])
        self.assertIn("catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }", worker[read:])
        self.assertIn("catch (_: Exception) { null }", worker[read:])
        self.assertNotIn("readReceipts(", admission)
        install = admission.index("toolReceiptKey = receipts.key")
        for guard in ("selected?.id != id", "editorGeneration != generation", "data != controller.dataRevision",
                      "capturedDisplay !== displayWindow", "owner != loadedHistoryOwner(id)", "if (changed)",
                      "shown = overlaid ?: rows.toMutableList()", "if (receipts != null)", "toolReceiptRequest = null"):
            self.assertLess(admission.index(guard), install)
        snapshot = admission.index("toolReceiptSnapshot = receipts.snapshot")
        self.assertLess(install, snapshot)
        self.assertLess(snapshot, admission.index("if (changed) publishChat(rowsChanged = true, projection = admitted)"))

    def test_wider_sidebar_window_has_its_reconnect_and_compression_timeline_before_first_publish(self):
        source = (SOURCE / "MainActivity.kt").read_text()
        body = source.split("private fun loadRefreshedHistory", 1)[1].split("private fun loadAcceptedHistory", 1)[0]
        setup, worker = body.split("withContext(Dispatchers.IO)", 1)
        worker, admission = worker.split("RefreshedWindow(rows, presentations, receipts, timeline)", 1)
        self.assertIn("timelineReadAnchors.takeIf { timelineConversation == id }", setup)
        timeline = worker.split("val timeline = if (capturedDisplay != null)", 1)[1]
        read = timeline.index("runInterruptible { controller.timelineHistory(id, anchors) }")
        for guard in ("val revision = controller.timelineVersion", "workerRows.anchorKeys()",
                      "revision == previousTimelineRevision && anchors == previousAnchors"):
            self.assertLess(timeline.index(guard), read)
        self.assertIn("RefreshTimeline(revision, anchors, entries)", timeline[read:])
        self.assertIn("catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }", timeline[read:])
        self.assertIn("catch (_: Exception) { null }", timeline[read:])
        self.assertNotIn("controller.timelineHistory(", admission)
        restored = admission.index("shown = overlaid ?: rows.toMutableList()")
        install = admission.index("timelineEntries = timeline.entries")
        for guard in ("selected?.id != id", "editorGeneration != generation", "acceptedRequest != historyRequestSerial",
                      "capturedDisplay !== displayWindow", "data != controller.dataRevision", "owner != loadedHistoryOwner(id)"):
            self.assertLess(admission.index(guard), restored)
        for guard in ("timelineConversation == id", "timeline.revision == controller.timelineVersion",
                      "timeline.anchors == admitted.currentTimelineAnchors()", "timelineRead?.cancel()"):
            self.assertLess(restored, admission.index(guard))
            self.assertLess(admission.index(guard), install)
        publish = admission.index("if (changed) publishChat(rowsChanged = true, projection = admitted)")
        for marker in ("timelineReadRevision = timeline.revision", "timelineReadAnchors = timeline.anchors"):
            self.assertLess(install, admission.index(marker))
            self.assertLess(admission.index(marker), publish)

    def test_read_failure_and_stale_result_guards_remain(self):
        body = (SOURCE / "MainActivity.kt").read_text().split("private fun loadRefreshedHistory", 1)[1].split("private fun loadAcceptedHistory", 1)[0]
        self.assertIn("streamingHistoryRefresh.invalidate()", body)
        self.assertIn("val changed = !historyWindowReady || capturedDisplay != null || refreshed != shown || cutPreview != null", body)
        self.assertIn("val cutPreview = controller.regenerationPreview(id)?.takeIf { reloadTail && it.cutWithoutReply }", body)
        controller = (SOURCE / "ChatController.kt").read_text()
        self.assertIn("regenerationPreviews[target.conversationId] = preview", controller)
        self.assertIn("fun regenerationPreview(owner: ConversationId?): RegenerationPreview? =\n"
                      "        owner?.let { regenerationPreviews[it] }", controller)
        acknowledge = controller.split("fun acknowledgeRegenerationPreview(", 1)[1].split("\n    }", 1)[0]
        self.assertIn("val owner = preview.target.conversationId", acknowledge)
        self.assertIn("if (regenerationPreviews[owner] === preview) regenerationPreviews.remove(owner)", acknowledge)
        self.assertLess(body.index("if (prepared == null)"), body.index("cutPreview?.let(controller::acknowledgeRegenerationPreview)"))
        for guard in ("editorGeneration != generation", "acceptedRequest != historyRequestSerial", "content != chatState.contentRevision", "owner != loadedHistoryOwner(id)", "refreshHistoryPending", "Dispatchers.IO"):
            self.assertIn(guard, body)

if __name__ == "__main__":
    unittest.main()
