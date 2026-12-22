package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.domain.*
import org.junit.Assert.*
import org.junit.Test

class AssistantWorkflowContentTest {
    private fun source(blocks: List<MessageBlock> = emptyList(), reasoning: List<ReportedReasoning> = emptyList(),
        status: RunStatus = RunStatus.RUNNING) = Message(MessageId("a"), ConversationId("c"), RunId("r"),
        Message.ASSISTANT_ROLE, blocks, status, reportedReasoning = reasoning)
    private fun tool(id: String) = MessageBlock.Tool(ToolInvocation(ToolCallId(id), "lookup", "{}"), null)
    private fun map(message: Message, dedicated: Boolean = false) = ChatTurnMapper.map(listOf(message),
        dedicatedTool = { _, _ -> if (dedicated) "question" else null }).single() as ChatTurnUi.Assistant
    private val thought = ReportedReasoning("r1", "first summary", 0L, 1L, blockOffset = 0)
    private fun keys(content: List<MessageContentUi>) = content.mapIndexed { index, item -> item.workflowKey(index) }

    @Test fun windowIndexPreservesRenderOrderAndOwnsTheExactPublication() {
        val a = ChatTurnUi.Assistant("a", listKey = "a:0", finalText = "seen")
        val b = a.copy(listKey = "a:1", segmentIndex = 1, status = RunStatus.RUNNING)
        val user = ChatTurnUi.User("u", "question")
        val first = ChatWindowRows(listOf(user, a, b))
        assertEquals(listOf("u", "a:0", "a:1"), first.keys)
        assertEquals(listOf("a:0", "a:1"), first.assistants.keys.toList())
        assertSame(b, first.assistants["a:1"])
        assertNull(first.assistants["u"])
        val replacement = a.copy()
        val second = ChatWindowRows(listOf(replacement, user))
        assertSame(replacement, second.assistants["a:0"])
        assertSame(a, first.assistants["a:0"])
        assertNull(second.assistants["a:1"])
        assertTrue(ChatWindowRows(emptyList()).keys.isEmpty())
    }

    @Test fun allocationFreeSourceQueriesMatchUnfilteredPartitionsOnEntryAndScroll() {
        val step = WorkStepUi("repeat", "tool", "", awaitingDispatch = true)
        val other = step.copy(renderKey = "other", awaitingDispatch = false)
        val template = WorkProcessUi(listOf(WorkSegmentUi(steps = listOf(other, step))), "running", true)
        val blank = MessageContentUi.Text("b", "  ")
        val text = MessageContentUi.Text("t", "正文")
        val sources = listOf(emptyList(), listOf(blank), listOf(text), listOf(MessageContentUi.Reasoning(thought)),
            listOf(text, MessageContentUi.Tool(step), blank, MessageContentUi.Tool(other), text),
            listOf(MessageContentUi.Tool(step), text, MessageContentUi.Tool(other), MessageContentUi.Tool(step)))
        for (status in RunStatus.entries) for (mixed in sources) {
            val row = ChatTurnUi.Assistant("a", content = mixed, status = status, finalText = "fallback")
            for (turn in listOf(row, row.copy(finalText = ""), row.copy(finalContent = listOf(blank)),
                row.copy(leadingContent = listOf(text)), row.copy(error = "error"),
                row.copy(workProcess = template), row.copy(workProcess = template.copy(segments = emptyList())),
                row.copy(workProcess = template.copy(segments = listOf(WorkSegmentUi(reasoning = thought)))),
                row.copy(reportedReasoning = listOf(thought)), row.copy(reportedReasoning = listOf(thought.copy(text = ""))))) {
                val full = turn.workflowContent()
                assertEquals(full.work != null, turn.hasSourceWork())
                assertEquals(full.steps.isNotEmpty(), turn.hasSourceSteps())
                val tools = mutableListOf<WorkStepUi>()
                turn.forEachSourceTool { tools.add(it) }
                assertEquals(full.steps.filterIsInstance<MessageContentUi.Tool>().map { it.step }, tools)
                for (allowEmpty in listOf(false, true)) {
                    val plain = turn.error.isNullOrBlank() && turn.workProcess == null && turn.reportedReasoning.isEmpty() &&
                        turn.leadingContent.isEmpty() && turn.reconnectSource == null && full.work == null &&
                        full.steps.isEmpty() && full.leading.isEmpty() && full.pending.isEmpty() &&
                        full.body.all { it is MessageContentUi.Text } &&
                        (allowEmpty || full.body.any { it is MessageContentUi.Text && it.text.isNotBlank() })
                    assertEquals(plain, turn.hasPlainTextBody(allowEmpty))
                }
            }
        }
    }

    @Test fun proseNeverEntersTheWorkflowAcrossStatesAndContentPaths() {
        for (status in RunStatus.entries) for (dedicated in listOf(false, true)) {
            for (reasoning in listOf(emptyList(), listOf(thought.copy(blockOffset = 1)))) {
                val message = source(listOf(MessageBlock.Text("intro", "正文"), tool("t1"),
                    MessageBlock.Text("middle", "流程叙述"), tool("t2"), MessageBlock.Text("answer", "结论")), reasoning, status)
                val row = app.daiyu.android.storage.MessageDisplayRow(message.id, message.conversationId, message.runId,
                    message.role, message.blocks, status, null, null, listOf(
                        app.daiyu.android.storage.MessageDisplaySegment(message.id, message.role, message.blocks, null, reasoning)))
                val display = app.daiyu.android.storage.MessageDisplayWindow(listOf(1L to row))
                val turns = listOf(map(message, dedicated), ChatTurnMapper.mapDisplay(display).single() as ChatTurnUi.Assistant)
                for (turn in turns) {
                    val ordered = turn.workflowContent()
                    assertEquals(listOf("text:intro"), keys(ordered.leading))
                    assertEquals(listOf("正文"), ordered.leading.filterIsInstance<MessageContentUi.Text>().map { it.text })
                    assertTrue(ordered.steps.none { it is MessageContentUi.Text })
                    assertTrue(turn.workProcess!!.segments.none { it.narration != null })
                    assertEquals(listOf("t1", "t2"), ordered.steps.filterIsInstance<MessageContentUi.Tool>().map { it.step.id })
                    assertEquals(listOf("流程叙述", "结论"), (ordered.body + ordered.pending).filterIsInstance<MessageContentUi.Text>().map { it.text })
                    val (first, second) = ordered.presentationSections().also { assertEquals(2, it.size) }
                    assertEquals(listOf("t1"), first.work!!.segments.flatMap { it.steps }.map { it.id })
                    assertFalse(first.work.running)
                    assertEquals(listOf("text:middle"), keys(first.body))
                    assertEquals(listOf("t2"), second.work!!.segments.flatMap { it.steps }.map { it.id })
                    assertEquals(status == RunStatus.RUNNING, second.work.running)
                    assertEquals(status == RunStatus.RUNNING, second.body.isEmpty())
                }
            }
        }
    }

    @Test fun terminalTailDiagnosticsSeparateMissingProjectionFromMissingSource() {
        val rows = mutableListOf<org.json.JSONObject>()
        val trace = app.daiyu.android.diagnostics.ChatGeometryTrace
        val terminal = WorkStepUi("private-tool-id", "private-command", "private-result", category = "terminal",
            executionTargetLabel = "private-target", activity = ToolActivityUi.RUNNING)
        trace.observe({ if (it.optString("event") == "workflow_terminal_tail") rows.add(it) }).use {
            fun record(step: WorkStepUi?) = TerminalWorkflowTail.capture(listOfNotNull(step?.let { MessageContentUi.Tool(it) }))
                .record("private-row")
            record(terminal)
            record(terminal.copy(executionTargetLabel = null))
            record(terminal.copy(awaitingDispatch = true))
            record(terminal.copy(state = WorkStepState.OK, activity = ToolActivityUi.SUCCESS))
            record(null)
        }
        assertEquals(listOf(1, 1, 1, 1, 0), rows.map { it.getInt("source_terminal_count") })
        assertEquals(listOf(1, 0, 0, 1, 0), rows.map { it.getInt("visible_terminal_count") })
        assertEquals(1, rows.take(4).map { it.getLong("terminal") }.distinct().size)
        assertFalse(rows[1].getBoolean("has_target"))
        assertTrue(rows[2].getBoolean("awaiting_dispatch"))
        assertEquals("OK", rows[3].getString("state"))
        assertTrue(rows.last().isNull("terminal"))
        assertTrue(rows.none { it.toString().contains("private-") })
    }

    @Test fun blankSeparatorsDoNotStartAnotherWorkflow() {
        val blocks = listOf(tool("first"), MessageBlock.Text("separator", " \n\t"), tool("second"))
        for (dedicated in listOf(false, true)) {
            val section = map(source(blocks, status = RunStatus.COMPLETED), dedicated).workflowContent()
                .presentationSections().single()
            assertEquals(listOf("first", "second"), section.steps.filterIsInstance<MessageContentUi.Tool>().map { it.step.id })
            assertTrue(section.body.filterIsInstance<MessageContentUi.Text>().all { it.text.isBlank() })
        }
    }

    @Test fun remountKeepsRunningThirdWorkflowFreeOfBlankAnswerSeparators() {
        val blocks = buildList<MessageBlock> {
            add(tool("first")); add(MessageBlock.Text("first-body", "first update"))
            add(tool("second")); add(MessageBlock.Text("second-body", "second update"))
            repeat(11) { index ->
                if (index in 1..7) add(MessageBlock.Text("blank-$index", " "))
                add(tool("active-$index"))
            }
        }
        for (dedicated in listOf(false, true)) {
            // A pending invocation alone has no dispatch receipt and is not a visible card.
            val turn = ChatTurnMapper.map(listOf(source(blocks)),
                dedicatedTool = { _, _ -> if (dedicated) "question" else null },
                toolState = { _, block -> if (block.invocation.id.value == "active-10") WorkStepState.PENDING else WorkStepState.OK },
                toolReceipt = { _, block -> if (block.invocation.id.value == "active-10")
                    ToolReceiptUi(WorkStepState.PENDING, ToolActivityUi.RUNNING) else ToolReceiptUi(WorkStepState.OK) }
            ).single() as ChatTurnUi.Assistant
            val snapshot = turn.workflowContent()
            val sections = snapshot.presentationSections().map { it.withResolvedTerminalCards() }
            assertEquals(3, sections.size)
            assertEquals(listOf("text:first-body", "text:second-body"), keys(sections.take(2).flatMap { it.body }))
            val tail = sections.last()
            val work = checkNotNull(tail.work)
            assertTrue(work.running)
            assertEquals(10, work.completedStepCount)
            assertEquals(ToolActivityUi.RUNNING, (tail.steps.last() as MessageContentUi.Tool).step.activity)
            assertEquals(11, tail.steps.size)
            assertTrue(tail.body.isEmpty())
            assertTrue(tail.pending.isEmpty())
            assertEquals(7, turn.content.filterIsInstance<MessageContentUi.Text>().count { it.text.isBlank() })
            val scope = WorkflowVisualScope(baseline = false)
            scope.restoreWorkflowSnapshot(turn.listKey, snapshot)
            sections.forEachIndexed { index, section ->
                val key = workflowSectionKey(turn.listKey, index)
                assertEquals(if (index < 2) 1 else 11, section.steps.size)
                assertEquals(index < 2, scope.backgroundClosed(key, section.steps))
                assertEquals(index < 2, scope.bodyWasReleased(key))
            }
        }
    }

    @Test fun onlyInterStepBlanksAreDiscardedNotRealProseOrUnconfirmedTail() {
        val turn = map(source(listOf(tool("a"), MessageBlock.Text("gap", " \n\t"), tool("b"),
            MessageBlock.Text("prefix", " "), MessageBlock.Text("update", "ready"), tool("c"),
            MessageBlock.Text("tail", "\n"))))
        val (first, last) = turn.workflowContent().presentationSections()
        assertEquals(listOf("text:prefix", "text:update"), keys(first.body))
        assertFalse(first.work!!.running)
        assertTrue(last.work!!.running)
        assertTrue(last.body.isEmpty())
        assertEquals(listOf("text:tail"), keys(last.pending))
        assertEquals(listOf("text:tail"), keys(last.admitAnswerTail(true).body))
    }

    @Test fun ambiguousTailRequiresRequestBoundaryAndKeepsItsIdentity() {
        val prose = MessageContentUi.Text("answer", "结论仍在逐字输出")
        val thinking = MessageContentUi.Reasoning(thought)
        val workflow = AssistantWorkflowContent(WorkProcessUi(emptyList(), "进行中", true),
            listOf(thinking.copy(reported = thought.copy(activeSinceNanos = null))), emptyList(), pending = listOf(prose))
        assertSame(workflow, workflow.admitAnswerTail(requestComplete = false))
        val admitted = workflow.admitAnswerTail(requestComplete = true)
        assertSame(prose, admitted.body.single())
        assertTrue(admitted.pending.isEmpty())
        assertSame(workflow.work, admitted.work)
    }

    @Test fun addingStepsKeepsTheAlreadyVisibleLeadingBodyIdentity() {
        val intro = MessageBlock.Text("intro", "正文")
        val before = map(source(listOf(intro))).workflowContent()
        val after = map(source(listOf(intro, tool("t1")))).workflowContent()
        assertEquals(before.body, after.leading)
        assertTrue(after.body.isEmpty())
        assertTrue(after.pending.isEmpty())
        assertEquals(1, after.steps.size)
    }

    @Test fun everySingleThoughtAndToolStartsInTheWorkflowAcrossAllRunStates() {
        for (status in RunStatus.entries) {
            for (message in listOf(source(reasoning = listOf(thought), status = status), source(listOf(tool("t1")), status = status))) {
                val turn = map(message)
                assertNotNull(turn.workProcess)
                val ordered = turn.workflowContent()
                assertEquals(1, ordered.steps.size)
                assertEquals(status == RunStatus.RUNNING, ordered.work!!.running)
                assertTrue(ordered.body.isEmpty())
            }
        }
    }
    @Test fun addingAToolOrADedicatedProjectionKeepsTheFirstThoughtKeyAndData() {
        val first = map(source(reasoning = listOf(thought)))
        val ordinary = map(source(listOf(tool("t1")), listOf(thought)))
        val dedicated = map(source(listOf(tool("t1")), listOf(thought)), dedicated = true)
        assertEquals(first.listKey, ordinary.listKey)
        assertEquals(first.listKey, dedicated.listKey)
        assertEquals(listOf("reasoning:r1"), keys(first.workflowContent().steps))
        for (turn in listOf(ordinary, dedicated)) {
            val turnKeys = keys(turn.workflowContent().steps)
            assertEquals(listOf("reasoning:r1", turnKeys[1]), turnKeys)
            assertTrue(turnKeys[1].startsWith("tool:"))
            assertEquals(thought, (turn.workflowContent().steps.first() as MessageContentUi.Reasoning).reported)
        }
    }
    @Test fun mixedImagesAndDedicatedStepsRemainInExactSourceOrderWithoutDuplication() {
        val owner = MessageImageOwner("c", "a")
        val reference = MessageImageReference(owner, "00000000-0000-0000-0000-000000000001", "image/png", 1, "0".repeat(64), 1, 1)
        val turn = map(source(listOf(tool("t1"), MessageBlock.Image(reference), tool("t2"), MessageBlock.Text("answer", "answer")),
            listOf(thought), status = RunStatus.COMPLETED), dedicated = true)
        val ordered = turn.workflowContent()
        val expectedImageKey = "image:1:c1:a1:c1:a36:${reference.id}64:${reference.sha256}"
        val orderedKeys = keys(ordered.steps)
        assertEquals("reasoning:r1", orderedKeys[0])
        assertTrue(orderedKeys[1].startsWith("tool:"))
        assertEquals(expectedImageKey, orderedKeys[2])
        assertTrue(orderedKeys[3].startsWith("tool:"))
        assertNotEquals(orderedKeys[1], orderedKeys[3])
        assertEquals(listOf("text:answer"), keys(ordered.body))
        assertSame(reference, (ordered.steps[2] as MessageContentUi.Image).image.reference)
        assertEquals(owner, (ordered.steps[2] as MessageContentUi.Image).image.expectedOwner)
        assertEquals(2, ordered.steps.filterIsInstance<MessageContentUi.Tool>().size)
    }
    @Test fun footerAndCopyAgreeWithoutAdmittingTheTrailingAnswer() {
        val pending = map(source(listOf(tool("t1"), MessageBlock.Text("a", "answer")), listOf(thought),
            status = RunStatus.RUNNING))
        val workflow = pending.workflowContent()
        assertEquals(listOf("text:a"), keys(workflow.pending))
        assertFalse(workflow.hasMessageActionText())
        assertNull(pending.messageActionText())
        val leading = map(source(listOf(MessageBlock.Text("n", "narration"), tool("t1"),
            MessageBlock.Text("a", "answer")), listOf(thought), status = RunStatus.RUNNING))
        assertTrue(leading.workflowContent().hasMessageActionText())
        assertEquals("narration", leading.messageActionText())
        val complete = pending.copy(status = RunStatus.COMPLETED,
            workProcess = pending.workProcess?.copy(running = false))
        assertTrue(complete.workflowContent().hasMessageActionText())
        assertEquals("answer", complete.messageActionText())
    }
    @Test fun copyKeepsAllProseInSourceOrderAcrossIndependentCards() {
        val turn = map(source(listOf(MessageBlock.Text("n", "narration"), tool("t1"), MessageBlock.Text("a", "answer")), listOf(thought), status = RunStatus.COMPLETED))
        val ordered = turn.workflowContent()
        assertEquals(listOf("first summary", "t1"), ordered.steps.map {
            when (it) { is MessageContentUi.Reasoning -> it.reported.text; is MessageContentUi.Text -> it.text
                is MessageContentUi.Tool -> it.step.id; else -> "image" }
        })
        assertEquals(listOf("narration", "answer"), ordered.body.filterIsInstance<MessageContentUi.Text>().map { it.text })
        assertEquals("narration\n\nanswer", turn.messageActionText())
    }
    @Test fun plainAnswersAndImagesWithoutAnyStepsNeverCreateAnEmptyWorkflow() {
        val turn = map(source(listOf(MessageBlock.Text("a", "answer"))))
        assertNull(turn.workProcess)
        val ordered = turn.workflowContent()
        assertNull(ordered.work)
        assertTrue(ordered.steps.isEmpty())
        assertEquals(listOf("answer"), ordered.body.filterIsInstance<MessageContentUi.Text>().map { it.text })
    }
    @Test fun placeholderTailDoesNotMoveTheFinalAnswerIntoTheWorkflow() {
        val turn = map(source(listOf(tool("t1"), MessageBlock.Text("a", "answer")),
            listOf(ReportedReasoning("empty", "...", blockOffset = 2)), status = RunStatus.COMPLETED))
        assertEquals("answer", turn.finalText)
        assertEquals(1, turn.workflowContent().steps.size)
        assertTrue(keys(turn.workflowContent().steps).single().startsWith("tool:"))
    }
    @Test fun visiblePrefixIncludesTheCurrentThoughtButHoldsItsSuccessors() {
        val steps = map(source(listOf(tool("t1")), listOf(thought))).workflowContent().steps
        val handoff = ReasoningHandoff(listOf(thought))
        val toolKey = keys(steps).single { it.startsWith("tool:") }
        assertEquals(listOf("reasoning:r1"), visibleWorkflowKeys(steps, handoff))
        handoff.complete(thought.frozen())
        assertEquals(listOf("reasoning:r1", toolKey), visibleWorkflowKeys(steps, handoff))
    }
    @Test fun historicalPrefixesNeverReplayEntrancesButANewlyReleasedStepEntersOnce() {
        val entrances = WorkflowEntrances(listOf("reasoning:r1"))
        assertFalse(entrances.enter("reasoning:r1", true))
        assertTrue(entrances.enter("tool:t1", true))
        assertFalse(entrances.enter("tool:t1", true))
        assertFalse(entrances.enter("tool:history", false))
        assertFalse(entrances.enter("tool:history", true))
    }
    @Test fun hiddenItemsAreConsumedWithoutAnimationBeforeManualReopen() {
        val entrances = WorkflowEntrances()
        entrances.suppress(listOf("reasoning:r1", "tool:t1"))
        assertFalse(entrances.enter("tool:t1", true))
        assertFalse(entrances.enter("reasoning:r1", true))
        assertTrue(entrances.enter("tool:later", true))
    }
    @Test fun nextToolSealsEarlierBodyAndOpensAnIndependentWorkflowWithStableKeys() {
        for (dedicated in listOf(false, true)) {
            for (value in listOf("c", "checking", "checking now")) {
                val ordered = map(source(listOf(tool("t1"), MessageBlock.Text("n", value))), dedicated).workflowContent()
                assertTrue(ordered.body.isEmpty())
                assertTrue(ordered.steps.none { it is MessageContentUi.Text })
                assertEquals(listOf("text:n"), keys(ordered.pending))
                assertEquals(value, (ordered.pending.single() as MessageContentUi.Text).text)
            }
            val after = map(source(listOf(tool("t1"), MessageBlock.Text("n", "checking now"), tool("t2"))), dedicated).workflowContent()
            val afterKeys = keys(after.steps)
            assertEquals(2, afterKeys.size)
            assertTrue(afterKeys.all { it.startsWith("tool:") })
            assertNotEquals(afterKeys[0], afterKeys[1])
            val (first, second) = after.presentationSections().also { assertEquals(2, it.size) }
            assertEquals(listOf(afterKeys[0]), keys(first.steps))
            assertEquals(listOf("text:n"), keys(first.body))
            assertTrue(first.pending.isEmpty())
            assertFalse(first.work!!.running)
            assertEquals(listOf(afterKeys[1]), keys(second.steps))
            assertTrue(second.work!!.running)
            assertTrue(second.body.isEmpty())
        }
    }

    @Test fun repeatedProseBoundariesCreateAsManyCardsWithoutSplittingOnWhitespace() {
        val turn = map(source(listOf(tool("t1"), MessageBlock.Text("separator", " \n"), tool("t2"),
            MessageBlock.Text("first", "first"), tool("t3"), MessageBlock.Text("second", "second"), tool("t4"),
            MessageBlock.Text("tail", "pending tail"))))
        val sections = turn.workflowContent().presentationSections()
        assertEquals(listOf(listOf("t1", "t2"), listOf("t3"), listOf("t4")),
            sections.map { it.steps.filterIsInstance<MessageContentUi.Tool>().map { part -> part.step.id } })
        assertEquals(listOf(listOf("first"), listOf("second"), emptyList()),
            sections.map { it.body.filterIsInstance<MessageContentUi.Text>().filter { part -> part.text.isNotBlank() }.map { part -> part.itemId } })
        assertEquals(listOf("text:tail"), keys(sections.last().pending))
        assertEquals(turn.listKey, workflowSectionKey(turn.listKey, 0))
        assertEquals(3, sections.indices.map { workflowSectionKey(turn.listKey, it) }.toSet().size)
        assertEquals("first\n\nsecond", turn.messageActionText())
    }

    @Test fun terminalAnswerNeverAppearsAmongStepsEvenAsSeveralTextItems() {
        for (dedicated in listOf(false, true)) {
            val message = source(listOf(tool("t1"), MessageBlock.Text("a1", "final first"), MessageBlock.Text("a2", "final second")))
            val running = map(message, dedicated).workflowContent()
            val runningToolKeys = keys(running.steps)
            assertEquals(1, runningToolKeys.size)
            assertTrue(runningToolKeys.single().startsWith("tool:"))
            assertEquals(listOf("text:a1", "text:a2"), keys(running.pending))
            val terminal = map(message.copy(status = RunStatus.COMPLETED), dedicated).workflowContent()
            assertEquals(runningToolKeys, keys(terminal.steps))
            assertEquals(listOf("text:a1", "text:a2"), keys(terminal.body))
            assertTrue(terminal.pending.isEmpty())
        }
    }

    @Test fun pausedTailAndOldReasoningFinalDoNotBecomeNarration() {
        for (dedicated in listOf(false, true)) {
            val message = source(listOf(tool("t1"), MessageBlock.Text("a", "answer")), listOf(thought))
            val initial = map(message, dedicated)
            val paused = initial.copy(isStreaming = false, workProcess = initial.workProcess!!.copy(controlActivity = ToolActivityUi.PAUSED))
            assertEquals(listOf("text:a"), keys(paused.workflowContent().pending))
            val finalizedThought = map(message.copy(reportedReasoning = listOf(thought.copy(text = "closed old summary"))), dedicated)
            assertEquals(listOf("text:a"), keys(finalizedThought.workflowContent().pending))
            assertTrue(finalizedThought.workflowContent().steps.none { it is MessageContentUi.Text })
        }
    }

    @Test fun terminalSnapshotsReleaseAllProseWithoutDroppingAny() {
        for (dedicated in listOf(false, true)) {
            val running = source(listOf(tool("t1"), MessageBlock.Text("n", "checking"), tool("t2"),
                MessageBlock.Text("a", "complete answer")))
            // The second tool confirms the first section's prose; only the open tail waits.
            val live = map(running, dedicated).workflowContent()
            assertEquals(listOf("text:n"), keys(live.body))
            assertEquals(listOf("text:a"), keys(live.pending))
            assertTrue(live.presentationSections().last().body.isEmpty())
            for (status in listOf(RunStatus.COMPLETED, RunStatus.STOPPED, RunStatus.FAILED, RunStatus.INTERRUPTED)) {
                val result = map(running.copy(status = status), dedicated).workflowContent()
                assertTrue(result.pending.isEmpty())
                assertEquals(listOf(listOf("text:n"), listOf("text:a")), result.presentationSections().map { keys(it.body) })
                assertTrue(result.steps.none { it is MessageContentUi.Text })
                assertEquals(listOf("checking", "complete answer"), result.body.filterIsInstance<MessageContentUi.Text>().map { it.text })
            }
        }
    }

    @Test fun ownerRunningStateKeepsMixedReconnectTailUnclassified() {
        val turn = map(source(listOf(tool("t1"), MessageBlock.Text("n", "checking"))), dedicated = true)
        val displayedSlice = turn.copy(status = RunStatus.COMPLETED, isStreaming = false)
        assertTrue(displayedSlice.workProcess!!.running)
        assertTrue(displayedSlice.workflowContent().body.isEmpty())
        assertEquals("checking", displayedSlice.workflowContent().pending.filterIsInstance<MessageContentUi.Text>().single().text)
    }

    @Test fun bodyActionsRequireRealTextAcrossLegacyAndMixedProjections() {
        for (status in RunStatus.entries.filter { it != RunStatus.RUNNING }) {
            val toolOnly = map(source(listOf(tool("call")), status = status))
            assertFalse(toolOnly.hasBodyTextActions())
            assertFalse(toolOnly.copy(error = "interrupted").hasBodyTextActions())
            assertFalse(map(source(reasoning = listOf(thought), status = status)).hasBodyTextActions())
            assertFalse(toolOnly.copy(finalText = " \n ").hasBodyTextActions())
            assertTrue(toolOnly.copy(finalText = "real answer").hasBodyTextActions())
            assertFalse(toolOnly.copy(finalContent = listOf(MessageContentUi.Text("blank", " ")),
                finalText = "stale legacy fallback").hasBodyTextActions())
            assertTrue(toolOnly.copy(leadingContent = listOf(MessageContentUi.Text("intro", "before tool"))).hasBodyTextActions())
            assertTrue(toolOnly.copy(finalContent = listOf(MessageContentUi.Text("answer", "after tool"))).hasBodyTextActions())
            val mixedTool = toolOnly.copy(content = listOf(MessageContentUi.Tool(toolOnly.workProcess!!.segments.single().steps.single())))
            assertFalse(mixedTool.copy(finalText = "stale legacy fallback").hasBodyTextActions())
            assertFalse(mixedTool.copy(content = mixedTool.content + MessageContentUi.Text("blank", " ")).hasBodyTextActions())
            assertTrue(mixedTool.copy(content = mixedTool.content + MessageContentUi.Text("body", "real answer")).hasBodyTextActions())
        }
    }

    @Test fun everyReasoningSourceMustFinishTheSameOrderedHandoff() {
        val reasoning = ReportedReasoning("received", "received thought", 0L)
        val variants = listOf(
            ChatTurnUi.Assistant("a", status = RunStatus.COMPLETED, reportedReasoning = listOf(reasoning)),
            ChatTurnUi.Assistant("a", status = RunStatus.COMPLETED,
                content = listOf(MessageContentUi.Reasoning(reasoning))),
            ChatTurnUi.Assistant("a", status = RunStatus.COMPLETED,
                workProcess = WorkProcessUi(listOf(WorkSegmentUi(reasoning = reasoning)), "done", false)),
        )
        for (turn in variants) {
            val ordered = turn.workflowContent().withResolvedTerminalCards()
            val current = ordered.steps.filterIsInstance<MessageContentUi.Reasoning>().map { it.reported }
            assertEquals(listOf(reasoning), current)
            val handoff = ReasoningHandoff(emptyList())
            assertFalse(handoff.ready(current))
            handoff.complete(reasoning)
            assertTrue(handoff.ready(current))
            assertTrue(ReasoningHandoff(current).ready(current))
        }
    }

}
