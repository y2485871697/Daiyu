package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.domain.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [30])
class ToolPresentationCacheTest {
    private fun tool(id: String, size: Int) = MessageBlock.Tool(
        ToolInvocation(ToolCallId(id), "screen", "{\"operation\":\"observe\"}"),
        "{\"ok\":true,\"data\":\"" + "x".repeat(size) + "\"}")
    private fun message(vararg blocks: MessageBlock) = Message(MessageId("m"), ConversationId("c"), RunId("r"),
        Message.ASSISTANT_ROLE, blocks.toList(), RunStatus.COMPLETED)

    @Test fun coveredTailPreservesLiveStepsWithoutPreparingForegroundDocuments() {
        val cursor = ChatTurnMapper.BackgroundTail()
        val visible = ToolPresentationCache()
        val payload = "line-".repeat(12_000) + "END"
        fun terminal(id: String, output: String?) = MessageBlock.Tool(
            ToolInvocation(ToolCallId(id), "terminal_exec", """{"environment":"linux","command":"echo ok"}"""),
            output?.let { """{"ok":true,"environment":"linux","state":"exited","execution":"executed","exit_code":0,"stdout":"$it"}""" })
        val first = terminal("one", payload)
        val waiting = terminal("two", null)
        val settled = terminal("two", "after")
        val lead = MessageBlock.Text("before", "准备")
        fun steps(value: ChatTurnUi.Assistant) = requireNotNull(value.workProcess).segments.flatMap { it.steps }
        for ((index, second) in listOf(waiting, settled, settled, waiting).withIndex()) {
            val row = message(lead, first, MessageBlock.Text("between", "继续"), second,
                MessageBlock.Text("after", "回答$index")).copy(status = RunStatus.RUNNING)
            val covered = requireNotNull(cursor.project(row))
            val cards = ChatTurnMapper.map(listOf(row), presentations = visible)
            val shown = ChatTurnMapper.withStreamingOwner(cards, row).single() as ChatTurnUi.Assistant
            assertTrue(covered.isStreaming)
            assertEquals(shown.listKey, covered.listKey)
            assertEquals(shown.finalText, covered.finalText)
            assertEquals(shown.leadingContent, covered.leadingContent)
            assertEquals(shown.finalContent, covered.finalContent)
            assertEquals(shown.content.map { it.javaClass }, covered.content.map { it.javaClass })
            fun stripped(turn: ChatTurnUi.Assistant) = steps(turn).map { it.copy(sections = emptyList(), categoryDetails = null) }
            assertEquals(stripped(shown), stripped(covered))
            assertEquals(steps(shown).map { it.isVisibleInWorkflow }, steps(covered).map { it.isVisibleInWorkflow })
            assertTrue(steps(covered).all { it.sections.isEmpty() && it.categoryDetails?.rich?.documents.isNullOrEmpty() })
            val rich = requireNotNull(steps(shown).first { it.id == "one" }.categoryDetails).rich
            assertTrue(rich.documents.any { it.text == payload })
        }
    }

    @Test fun retiringDuringBuildDoesNotInstallTheLateSourceOrSuppressTheResult() {
        var builds = 0
        val block = tool("late", 2048)
        val shown = ToolCardPresentations.presentForChat(block.invocation.name, block.invocation.arguments, block.result)
        lateinit var cache: ToolPresentationCache
        cache = ToolPresentationCache({ _, _, _ ->
            if (++builds == 1) cache.clear()
            shown
        })
        try {
            assertSame(shown, cache.present(block))
            assertEquals(0L, cache.sourceCharge())
            assertSame(shown, cache.present(block))
            assertEquals(2, builds)
            assertTrue(cache.sourceCharge() > 0L)
        } finally { cache.clear() }
    }

    @Test fun streamingUpdatesReuseHistoricalLargeToolsButReceiptsStayLive() {
        var builds = 0
        val cache = ToolPresentationCache({ name, args, result -> builds++; ToolCardPresentations.presentForChat(name, args, result) })
        val a = tool("a", 30_561); val b = tool("b", 11_387)
        var receipt = WorkStepState.OK
        val history = message(a, b)
        repeat(100) { index ->
            if (index == 50) receipt = WorkStepState.UNKNOWN
            val live = message(MessageBlock.Text("text", "short".repeat(index + 1))).copy(id = MessageId("next"), runId = RunId("next-run"), status = RunStatus.RUNNING)
            val turns = ChatTurnMapper.map(listOf(history, live), toolState = { _, _ -> receipt }, presentations = cache)
            val steps = (turns.first() as ChatTurnUi.Assistant).workProcess!!.segments.flatMap { it.steps }
            assertEquals(listOf(receipt, receipt), steps.map { it.state })
        }
        assertEquals("Unchanged results must not be reparsed on every live text update", 2, builds)
        ChatTurnMapper.map(listOf(message(a.copy(result = a.result + " "), b)), presentations = cache)
        assertEquals(3, builds)
    }

    @Test fun mountedHistoryLargerThanTheLruBudgetDoesNotReparseOnEveryStreamChunk() {
        var builds = 0
        val cache = ToolPresentationCache({ n, a, r -> builds++; ToolCardPresentations.presentForChat(n, a, r) },
            maxEntries = 2, maxSourceChars = 200, maxLargeEntries = 1)
        val blocks = (0 until 12).map { tool("tool-$it", 1_000 + it) }
        var receipt = WorkStepState.OK
        repeat(20) { index ->
            if (index == 10) receipt = WorkStepState.UNKNOWN
            val input = message(*(blocks + MessageBlock.Text("tail", "chunk-$index")).toTypedArray())
            val turn = ChatTurnMapper.map(listOf(input), toolState = { _, _ -> receipt },
                presentations = cache).single() as ChatTurnUi.Assistant
            assertEquals(List(blocks.size) { receipt }, turn.workProcess!!.segments.flatMap { it.steps }.map { it.state })
        }
        assertEquals(blocks.size, builds)
        val changed = blocks[0].copy(result = blocks[0].result + " ")
        ChatTurnMapper.map(listOf(message(*(listOf(changed) + blocks.drop(1)).toTypedArray())), presentations = cache)
        assertEquals(blocks.size + 1, builds)
        cache.retain(emptyList())
        cache.present(blocks[0])
        assertEquals("An unmounted source must not survive as an identity cache entry", blocks.size + 2, builds)
    }

    @Test fun streamingMountPrunesOnlyRemovedIdentitiesEvenWithEqualCopiesAndAnAliasedPrefix() {
        var builds = 0
        val cache = ToolPresentationCache({ n, a, r -> builds++; ToolCardPresentations.presentForChat(n, a, r) },
            maxEntries = 0)
        val earlier = tool("earlier", 512)
        val equalCopy = earlier.copy()
        val history = message(earlier)
        val live = message(earlier, equalCopy).copy(id = MessageId("tail"), runId = RunId("run-tail"),
            status = RunStatus.RUNNING)
        val prefix = checkNotNull(app.daiyu.android.timeline.TimelinePrefix.from(listOf(history, live), live))
        fun retain(row: Message) = cache.retain(app.daiyu.android.timeline.ChatTimelineRows.StreamHistory(prefix, listOf(row)))
        retain(live)
        val first = cache.present(earlier)
        cache.present(equalCopy)
        assertEquals(2, builds)
        assertEquals(2, cache.mountedCount())
        val next = live.copy(blocks = listOf(MessageBlock.Text("t", "new")))
        retain(next)
        assertEquals(1, cache.mountedCount())
        assertSame(first, cache.present(earlier))
        cache.present(equalCopy)
        assertEquals(3, builds)
        val seed = cache.copyForRefresh()
        seed.retain(emptyList())
        assertEquals(0, seed.mountedCount())
        assertSame(first, cache.present(earlier))
        assertEquals(3, builds)
        cache.retain(emptyList())
        assertEquals(0, cache.mountedCount())
    }

    @Test fun streamPrefixHashCollisionCannotPreserveAnUnrelatedLruSource() {
        var builds = 0
        val cache = ToolPresentationCache({ n, a, r -> builds++; ToolCardPresentations.presentForChat(n, a, r) })
        val fixed = tool("fixed", 0).copy(result = "Aa")
        val removed = fixed.copy(result = "BB")
        assertEquals(fixed.result.hashCode(), removed.result.hashCode())
        val history = message(fixed)
        val live = message(removed).copy(id = MessageId("tail"), runId = RunId("run-tail"), status = RunStatus.RUNNING)
        val prefix = checkNotNull(app.daiyu.android.timeline.TimelinePrefix.from(listOf(history, live), live))
        cache.retain(app.daiyu.android.timeline.ChatTimelineRows.StreamHistory(prefix, listOf(live)))
        cache.present(fixed)
        cache.present(removed)
        cache.retain(app.daiyu.android.timeline.ChatTimelineRows.StreamHistory(prefix, listOf(live.copy(blocks = emptyList()))))
        cache.present(fixed.copy())
        assertEquals(2, builds)
        cache.present(removed)
        assertEquals(3, builds)
    }

    @Test fun workerSeedDoesNotPublishAnUnpreparedSlotBackToItsHost() {
        var builds = 0
        val cache = ToolPresentationCache({ n, a, r -> builds++; ToolCardPresentations.presentForChat(n, a, r) },
            maxEntries = 0)
        val tool = tool("pending", 12)
        cache.retain(listOf(message(tool)))
        val worker = cache.copyForRefresh()
        val prepared = worker.present(tool)
        val current = cache.present(tool)
        assertEquals(1, builds)
        assertNotSame(prepared, current)
        cache.adoptPrepared(worker)
        assertSame(current, cache.present(tool))
        assertSame(prepared, worker.present(tool))
    }

    @Test fun windowPruningScopeAndBudgetsReleaseOldPresentations() {
        var builds = 0
        val cache = ToolPresentationCache({ n, a, r -> builds++; ToolCardPresentations.presentForChat(n, a, r) }, maxEntries = 2, maxSourceChars = 200)
        val a = tool("a", 10); val b = tool("b", 20); val c = tool("c", 30)
        cache.scope("c")
        cache.present(a); cache.present(b); cache.present(a); assertEquals(2, builds)
        cache.present(c); cache.present(b); assertEquals(4, builds)
        cache.retain(listOf(message(a)))
        cache.present(c); assertEquals(5, builds)
        cache.scope("other"); cache.present(c); assertEquals(6, builds)
        cache.clear(); cache.present(c); assertEquals(7, builds)
        val large = tool("large", 1_000)
        cache.present(large); cache.present(large); assertEquals(8, builds)
    }

    @Test fun aggregateSourceBudgetEvictsEvenBelowTheEntryLimit() {
        var builds = 0
        val cache = ToolPresentationCache({ n, a, r -> builds++; ToolCardPresentations.presentForChat(n, a, r) },
            maxEntries = 10, maxSourceChars = 129)
        val a = tool("a", 10); val b = tool("b", 20)
        cache.present(a); cache.present(b); cache.present(b)
        assertEquals(2, builds)
        cache.present(a)
        assertEquals("The combined source budget must evict the oldest presentation", 3, builds)
        cache.retain(emptyList()); cache.present(a)
        assertEquals(4, builds)
    }

    @Test fun retainKeepsCurrentEntriesAndCachedMappingMatchesLiveUncachedMapping() {
        var builds = 0
        val cache = ToolPresentationCache({ n, a, r -> builds++; ToolCardPresentations.presentForChat(n, a, r) })
        val a = tool("a", 10); val b = tool("b", 20)
        cache.present(a); cache.present(b)
        cache.retain(listOf(message(a)))
        cache.present(a); assertEquals(2, builds)
        cache.present(b); assertEquals(3, builds)
        val input = listOf(message(a, b))
        for (state in WorkStepState.entries) {
            val activity = if (state == WorkStepState.PENDING) ToolActivityUi.STOPPING else ToolActivityUi.from(state)
            val receipt: (Message, MessageBlock.Tool) -> ToolReceiptUi? = { _, _ -> ToolReceiptUi(state, activity) }
            val dedicated: (Message, MessageBlock.Tool) -> String? = { _, block -> "dedicated:" + block.invocation.id.value }
            assertEquals(ChatTurnMapper.map(input, toolReceipt = receipt, dedicatedTool = dedicated),
                ChatTurnMapper.map(input, toolReceipt = receipt, dedicatedTool = dedicated, presentations = cache))
        }
        assertEquals("Only source presentation, not live state or activity, is reused", 3, builds)
        cache.scope("c"); cache.present(a); val afterScope = builds
        cache.scope("c"); cache.present(a); assertEquals(afterScope, builds)
        cache.scope(null); cache.present(a); assertEquals(afterScope + 1, builds)
    }

    private fun visual(size: Int = 1_826_000): MessageBlock.Tool {
        val output = org.json.JSONObject().put("screen_read_mode", "visual_fallback")
            .put("node_tree_available", false).put("node_failure_code", "APPLICATION_WINDOW_NOT_ACTIVE_NOT_EXECUTED")
            .put("visual_actions_available", true).put("mime_type", "image/png").put("capture_id", "synthetic")
            .put("width", 1216).put("height", 2640).put("data_base64", "SYNTHETIC_IMAGE_SENTINEL" + "A".repeat(size)).toString()
        return tool("visual", 0).copy(result = output)
    }

    @Test fun screenshotSizedVisualReceiptIsClassifiedAndProjectedOnlyOnceWhileReceiptsStayLive() {
        var builds = 0
        val cache = ToolPresentationCache({ n, a, r -> builds++; ToolCardPresentations.presentForChat(n, a, r) })
        val block = visual()
        repeat(100) { index ->
            val input = message(block, MessageBlock.Text("tail", "stream-$index")).copy(status = RunStatus.RUNNING)
            val turn = ChatTurnMapper.map(listOf(input), presentations = cache,
                toolState = { _, _ -> if (index < 50) WorkStepState.OK else WorkStepState.UNKNOWN }).single() as ChatTurnUi.Assistant
            val step = turn.workProcess!!.segments.flatMap { it.steps }.single()
            assertTrue(step.hasScreenScreenshot)
            assertEquals(if (index < 50) WorkStepState.OK else WorkStepState.UNKNOWN, step.state)
        }
        assertEquals(1, builds)
        val projection = cache.present(block)
        val rich = projection.details.rich
        assertTrue(rich.documents.isEmpty())
        assertTrue(rich.technical.isEmpty())
        assertFalse((projection.toString() + rich.fields + rich.entries + rich.prose).contains("SYNTHETIC_IMAGE_SENTINEL"))
        val differentReference = String(block.result!!.toCharArray())
        assertNotSame(block.result, differentReference)
        cache.present(block.copy(result = differentReference)); assertEquals(2, builds)
        val ordinary = block.copy(result = "{\"nodes\":[]}")
        assertFalse(cache.present(ordinary).hasScreenScreenshot); assertEquals(3, builds)
    }

    @Test fun largeIdentityKeysRetainPruneScopeAndEvictWithoutReusingChangedArguments() {
        var builds = 0
        val cache = ToolPresentationCache({ n, a, r -> builds++; ToolCardPresentations.presentForChat(n, a, r) })
        val a = visual(262_145); val b = visual(262_146); val c = visual(262_147)
        cache.present(a); cache.present(b); cache.present(a); assertEquals(2, builds)
        cache.present(c); cache.present(a); assertEquals(3, builds)
        cache.present(b); assertEquals(4, builds)
        cache.retain(listOf(message(a)))
        cache.present(a); assertEquals(4, builds)
        val newArgs = String(a.invocation.arguments.toCharArray())
        cache.present(a.copy(invocation = a.invocation.copy(arguments = newArgs))); assertEquals(5, builds)
        cache.scope("other"); cache.present(a); assertEquals(6, builds)
        cache.clear(); cache.present(a); assertEquals(7, builds)
        cache.retain(emptyList()); cache.present(a); assertEquals(8, builds)
    }

    @Test fun argumentsNamesAndNullResultsArePartOfTheExactPresentationKey() {
        var builds = 0
        val cache = ToolPresentationCache({ n, a, r -> builds++; ToolCardPresentations.presentForChat(n, a, r) })
        val original = tool("a", 1)
        cache.present(original); cache.present(original.copy(result = null))
        cache.present(original.copy(invocation = original.invocation.copy(name = "screen_action")))
        cache.present(original.copy(invocation = original.invocation.copy(arguments = "{}")))
        assertEquals(4, builds)
        cache.present(original); assertEquals(4, builds)
        cache.present(original.copy(invocation = original.invocation.copy(id = ToolCallId("other"))))
        assertEquals(4, builds)
        cache.present(original.copy(result = "")); assertEquals(5, builds)
        val aa = original.copy(result = "Aa"); val bb = original.copy(result = "BB")
        assertEquals(aa.result.hashCode(), bb.result.hashCode())
        cache.present(aa); cache.present(bb); assertEquals(7, builds)
    }
    private fun display(vararg blocks: MessageBlock) = app.daiyu.android.storage.MessageDisplayWindow(listOf(
        1L to app.daiyu.android.storage.MessageDisplayRow(MessageId("m"), ConversationId("c"), RunId("r"),
            Message.ASSISTANT_ROLE, blocks.toList(), RunStatus.COMPLETED, null, null, emptyList())))

    @Test fun interruptedPreviewChangesOnlyTheMatchingRunningRowAndKeepsItsToolSources() {
        val blocks = List(51) { tool("step-$it", 8) }
        val original = display(*blocks.toTypedArray())
        val row = original.rows.single().second.copy(status = RunStatus.RUNNING)
        val stored = original.copy(rows = listOf(9L to row), deferredRows = 48)
        val interrupted = message(MessageBlock.Text("unsaved", "not in the checkpoint"))
            .copy(status = RunStatus.INTERRUPTED, error = "保存失败，运行已停止")
        val preview = stored.withTerminalPresentation(interrupted)
        assertEquals(48, preview.deferredRows)
        assertEquals(9L, preview.rows.single().first)
        assertSame(row.blocks, preview.rows.single().second.blocks)
        assertEquals(RunStatus.RUNNING, stored.rows.single().second.status)
        assertSame(preview, preview.withTerminalPresentation(interrupted))
        val turn = ChatTurnMapper.mapDisplay(preview).single() as ChatTurnUi.Assistant
        assertEquals(RunStatus.INTERRUPTED, turn.status)
        assertEquals(interrupted.error, turn.error)
        val workflow = requireNotNull(turn.workProcess)
        assertFalse(workflow.running)
        assertEquals(51, workflow.segments.sumOf { it.steps.size })
        assertSame(original, original.withTerminalPresentation(interrupted))
        for (other in listOf(null, interrupted.copy(status = RunStatus.RUNNING), interrupted.copy(error = null),
            interrupted.copy(role = Message.USER_ROLE), interrupted.copy(id = MessageId("other")),
            interrupted.copy(runId = RunId("other")), interrupted.copy(conversationId = ConversationId("other")))) {
            assertSame(stored, stored.withTerminalPresentation(other))
        }
        val live = ChatTurnMapper.mapDisplay(stored).single() as ChatTurnUi.Assistant
        assertTrue(requireNotNull(live.workProcess).running)
    }

    @Test fun displayHistoryPreparationTransfersWorkerCacheWithoutReparsingMountedTools() {
        val caller = Thread.currentThread()
        val buildThreads = mutableListOf<Thread>()
        val cache = ToolPresentationCache({ name, args, result ->
            buildThreads += Thread.currentThread()
            ToolCardPresentations.presentForChat(name, args, result)
        }, maxEntries = 2, maxSourceChars = 64, maxLargeEntries = 1)
        val blocks = List(12) { tool("duplicate", 30_000 + it) }
        val window = display(*blocks.toTypedArray())
        val worker = java.util.concurrent.Executors.newSingleThreadExecutor()
        val prepared = try {
            worker.submit<ToolPresentationCache> {
                prepareHistoryPresentations("c", emptyList(), window, cache)
            }.get(30, java.util.concurrent.TimeUnit.SECONDS)
        } finally { worker.shutdownNow() }
        assertSame(cache, prepared)
        assertEquals(12, buildThreads.size)
        assertTrue(buildThreads.all { it !== caller })
        prepared.scope("c")
        val expected = ChatTurnMapper.mapDisplay(window)
        repeat(15) {
            assertEquals(expected, ChatTurnMapper.mapDisplay(window, presentations = prepared))
        }
        assertEquals("The display mapper must retain every mounted projection, not just the small LRU", 12, buildThreads.size)
        val changed = display(*(blocks.dropLast(1) + blocks.last().copy(result = "{\"ok\":false}")).toTypedArray())
        ChatTurnMapper.mapDisplay(changed, presentations = prepared)
        assertEquals(13, buildThreads.size)
        assertSame(caller, buildThreads.last())
    }

    @Test fun hydrationReusesOnlyExactScopedCardsWithoutChangingLargeIdentityKeys() {
        val original = tool("same", 2_000)
        val full = ToolPresentationCache()
        prepareHistoryPresentations("c", listOf(message(original)), presentations = full)
        val card = full.present(original)
        fun refresh(block: MessageBlock.Tool, scope: String = "c"): ToolCardPresentations.Presentation {
            val seed = full.copyForRefresh()
            prepareHistoryPresentations(scope, listOf(message(block)), presentations = seed)
            return seed.present(block)
        }
        val equal = tool("same", 2_000)
        assertNotSame(original.result, equal.result)
        val once = full.copyForRefresh()
        assertEquals(1, once.matchRefresh(listOf(equal, equal), {}))
        assertEquals(0, once.matchRefresh(listOf(equal.copy()), {}))
        assertSame(card, once.present(equal))
        assertSame(card, refresh(equal))
        assertNotSame(card, refresh(equal, "other"))
        assertNotSame(card, refresh(equal.copy(result = null)))
        assertNotSame(card, refresh(equal.copy(invocation = equal.invocation.copy(arguments = "{}"))))
        assertNotSame(card, refresh(equal.copy(invocation = equal.invocation.copy(name = "terminal_read"))))
        val large = tool("large", 300_000)
        prepareHistoryPresentations("c", listOf(message(large)), presentations = full)
        assertNotSame(full.present(large), refresh(tool("large", 300_000)))
        assertSame(full.present(large), refresh(large.copy()))
        val headers = ToolPresentationCache(ToolCardPresentations::presentArchiveHeader)
        prepareHistoryPresentations("c", listOf(message(original)), presentations = headers)
        val worker = headers.copyForRefresh().copyForRefresh()
        assertEquals(0, worker.matchRefresh(listOf(equal), {}))
        prepareHistoryPresentations("c", listOf(message(equal)), presentations = worker)
        assertNotSame(headers.present(original), worker.present(equal))
    }

    @Test fun ordinaryRefreshPreparesNewBlocksOffMainWithoutReplacingLiveProjections() {
        var hostBuilds = 0
        val host = ToolPresentationCache({ name, args, result ->
            hostBuilds++
            ToolCardPresentations.presentForChat(name, args, result)
        }, maxEntries = 0)
        val original = tool("old", 500)
        val added = tool("new", 30_000)
        val live = tool("live", 100)
        prepareHistoryPresentations("c", listOf(message(original)), presentations = host)
        val first = host.present(original)
        val seed = host.copyForRefresh()
        val worker = java.util.concurrent.Executors.newSingleThreadExecutor()
        val prepared = try {
            worker.submit<ToolPresentationCache> {
                prepareHistoryPresentations("c", listOf(message(original, added)), presentations = seed)
            }.get(30, java.util.concurrent.TimeUnit.SECONDS)
        } finally { worker.shutdownNow() }
        assertSame(first, prepared.present(original))
        ChatTurnMapper.map(listOf(message(original, live)), presentations = host)
        assertEquals(2, hostBuilds)
        host.adoptPrepared(prepared)
        val rows = listOf(message(original, added, live))
        assertEquals(ChatTurnMapper.map(rows), ChatTurnMapper.map(rows, presentations = host))
        assertEquals(2, hostBuilds)
        host.scope("other")
        host.adoptPrepared(prepared)
        host.present(added)
        assertEquals(3, hostBuilds)
    }

    @Test fun refreshPreparesLiveTerminalBlocksBeforeExpansionAndNeverPinsStaleResults() {
        val stored = MessageBlock.Tool(ToolInvocation(ToolCallId("job"), "terminal_exec", "{}"),
            """{"ok":true,"stdout":"${"x".repeat(30_000)}"}""")
        val live = stored.copy()
        assertNotSame(stored, live)
        fun row(block: MessageBlock.Tool) = message().copy(status = RunStatus.RUNNING,
            historySegments = listOf(MessageHistorySegment(MessageId("m"), Message.ASSISTANT_ROLE, listOf(block))))
        val durable = row(stored)
        val snapshot = row(live)
        assertSame(durable, durable.forHistoryPresentation(null))
        for (other in listOf(snapshot.copy(id = MessageId("other")), snapshot.copy(runId = RunId("other")),
            snapshot.copy(conversationId = ConversationId("other")))) {
            assertSame(durable, durable.forHistoryPresentation(other))
        }
        var hostBuilds = 0
        val host = ToolPresentationCache({ name, args, result ->
            hostBuilds++
            ToolCardPresentations.presentForChat(name, args, result)
        }, maxEntries = 0)
        host.scope("c")
        val seed = host.copyForRefresh()
        val worker = java.util.concurrent.Executors.newSingleThreadExecutor()
        val prepared = try {
            worker.submit<ToolPresentationCache> {
                prepareHistoryPresentations("c", listOf(durable.forHistoryPresentation(snapshot)), presentations = seed)
            }.get(30, java.util.concurrent.TimeUnit.SECONDS)
        } finally { worker.shutdownNow() }
        host.adoptPrepared(prepared)
        val current = listOf(snapshot)
        assertEquals(ChatTurnMapper.map(current), ChatTurnMapper.map(current, presentations = host))
        assertEquals(0, hostBuilds)
        val newer = listOf(row(live.copy(result = """{"ok":true,"stdout":"updated"}""")))
        assertEquals(ChatTurnMapper.map(newer), ChatTurnMapper.map(newer, presentations = host))
        assertEquals(1, hostBuilds)
    }

    @Test fun presentationPreparationChecksCancellationAndNeverChangesAnotherOwnerCache() {
        val old = ToolPresentationCache()
        val block = tool("same", 128)
        prepareHistoryPresentations("old", listOf(message(block)), presentations = old)
        val before = ChatTurnMapper.map(listOf(message(block)), presentations = old)
        var checks = 0
        try {
            prepareHistoryPresentations("new", listOf(message(block, block.copy(result = "{}"))),
                checkActive = { if (++checks == 2) throw java.util.concurrent.CancellationException("cancel") })
            fail("Cancelled preparation must not publish a cache")
        } catch (_: java.util.concurrent.CancellationException) { }
        assertEquals(2, checks)
        assertEquals(before, ChatTurnMapper.map(listOf(message(block)), presentations = old))
    }

}
