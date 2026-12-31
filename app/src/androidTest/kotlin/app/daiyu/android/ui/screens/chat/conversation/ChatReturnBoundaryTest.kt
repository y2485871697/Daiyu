package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.daiyu.android.WiredActivityTestCase
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.diagnostics.ChatGeometryTrace
import app.daiyu.android.diagnostics.FramePerformanceLog
import app.daiyu.android.domain.ReportedReasoning
import app.daiyu.android.domain.RunStatus
import app.daiyu.android.ui.app.AgentAppTheme
import app.daiyu.android.ui.navigation.PageRetainedContent
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import org.json.JSONObject

class ChatReturnBoundaryTest : WiredActivityTestCase() {
    override val requiresWindowDraw: Boolean = true

    fun testReturnedTallFailureYieldsAtTheMeasuredEnd() = checkTallFailure(false)

    fun testSecondStopWithFailedWorkflowDoesNotReplayReceivedSteps() = checkTallFailure(true)

    fun testFailureReturnRequiresSameRunningOwnerAndRow() {
        val turn = ChatTurnUi.Assistant("row", ownerMessageId = "owner", status = RunStatus.RUNNING)
        val page = ChatScreenState("chat", conversationKey = "chat", turns = listOf(turn), contentRevision = 1L,
            composer = ComposerUi(phase = ComposerPhase.RUNNING, controlOwnerKey = "owner"))
        val failed = turn.copy(status = RunStatus.FAILED)
        mainThread {
            val returns = ChatActivityReturns()
            val guard = checkNotNull(returns.placementGuard(page, turn))
            fun accepted(result: ChatTurnUi.Assistant, conversation: String = "chat"): Boolean {
                returns.stop(page)
                returns.resumed(page.copy(conversationKey = conversation, turns = listOf(result),
                    composer = ComposerUi(), contentRevision = 2L))
                return guard()
            }
            assertTrue(accepted(failed))
            assertFalse(accepted(failed, "other"))
            assertFalse(accepted(failed.copy(ownerMessageId = "other")))
            assertFalse(accepted(failed.copy(listKey = "other")))
            assertFalse(accepted(failed.copy(stopRequested = true)))
            assertFalse(accepted(failed.copy(isStreaming = true)))
            assertFalse(accepted(failed.copy(workflowPrefixSealed = true)))
            assertFalse(accepted(failed.copy(status = RunStatus.STOPPED)))
        }
    }

    private fun checkTallFailure(failedAway: Boolean) {
        val conversation = "return-boundary"
        val key = "return-reply"
        val returns = ChatActivityReturns()
        val control = ReplyPresentationControl(key, initiallyLive = true)
        val retention = ChatReplyPresentationRetention().apply { retain(conversation, key, control) }
        val history = List(32) { ChatTurnUi.User("history-$it", "核对记录 ${it + 1}") }
        // Same input shape as the incident: no body parts, nine workflow segments,
        // fifteen completed tools. The folded row is shorter than the available viewport.
        var step = 0
        val segments = List(9) { index ->
            WorkSegmentUi(reasoning = ReportedReasoning("thought-$index", "第 ${index + 1} 组核对完成。"),
                steps = List(if (index < 6) 2 else 1) {
                    step++
                    WorkStepUi("record-$step", "读取记录 $step", "", WorkStepState.OK)
                })
        }
        // Four sections; the second stop has no background composition. The
        // retained tail grows from 54 to 82 parts before IDLE releases control.
        fun pair(n: Int) = listOf(MessageContentUi.Reasoning(ReportedReasoning("thought-$n", "已核对第 $n 组。")),
            MessageContentUi.Tool(WorkStepUi("record-$n", "读取记录 $n", "", WorkStepState.OK)))
        val parts = (1..4).flatMap(::pair) + MessageContentUi.Text("a", "首批核对完成。") +
            (5..6).flatMap(::pair) + MessageContentUi.Text("b", "继续核对。") +
            (7..14).flatMap(::pair) + MessageContentUi.Text("c", "最后一批。") +
            MessageContentUi.Tool(WorkStepUi("extra", "准备核对", "", WorkStepState.OK)) + (15..39).flatMap(::pair)
        val received = if (failedAway) ChatTurnUi.Assistant(key, status = RunStatus.RUNNING, content = parts.take(54))
            else ChatTurnUi.Assistant(key, status = RunStatus.RUNNING,
                workProcess = WorkProcessUi(segments, "核对中", running = true))
        val initial = if (failedAway) received.copy(content = parts.take(4))
            else received.copy(workProcess = WorkProcessUi(segments.take(1), "核对中", running = true))
        val failed = received.copy(status = RunStatus.FAILED, error = "连接中断",
            workProcess = WorkProcessUi(segments, "已结束", running = false))
        var page by mutableStateOf(ChatScreenState("核对进度", conversationKey = conversation,
            turns = history + initial, contentRevision = 1L, scrollRequest = ChatScrollRequest(1),
            composer = ComposerUi(phase = ComposerPhase.RUNNING, controlOwnerKey = key)))
        val owner = object : LifecycleOwner {
            val registry = LifecycleRegistry(this)
            override val lifecycle: Lifecycle get() = registry
        }
        val folder = File(activity.getExternalFilesDir(null), if (failedAway) "visual-diagnostics/return-failed-away"
            else "visual-diagnostics/return-boundary")
        check(folder.isDirectory || folder.mkdirs())
        val rows = CopyOnWriteArrayList<JSONObject>()
        val watched = setOf("workflow_reopen_snapshot", "workflow_reopen_section", "workflow_node_animation_start",
            "reply_activity_return", "resume_follow_end", "disclosure_toggle", "disclosure_finish",
            "list_anchor_correction", "chat_tail_follow_draw")
        val lease = ChatGeometryTrace.observe { if (it.optString("event") in watched) rows += it }
        fun events(name: String) = rows.filter { it.optString("event") == name }
        fun frames(count: Int) = repeat(count) {
            ui.mainClock.advanceTimeByFrame()
            awaitNativeWindowDraw(activity.window.decorView)
        }
        fun capture(name: String) {
            val image = ui.onNodeWithTag("chat-messages", useUnmergedTree = true).captureToImage()
            File(folder, "$name.png").outputStream().use {
                check(image.asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
            }
        }
        fun awaitStep(n: Int) {
            repeat(100) {
                frames(1)
                if (ui.onNodeWithTag("tool-step:record-$n").isDisplayed()) return
            }
            throw ComposeTimeoutException("Missing step $n: ${rows.takeLast(4)}")
        }
        ui.mainClock.autoAdvance = false
        try {
            mainThread {
                owner.registry.currentState = Lifecycle.State.RESUMED
                activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) {
                    AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                        CompositionLocalProvider(LocalLifecycleOwner provides owner, LocalDensity provides Density(1f)) {
                            PageRetainedContent(true, true) { _ ->
                                val bound = page
                                Box(Modifier.size(360.dp, 680.dp)) {
                                    ChatPageHost(owner = conversation) { _, ready ->
                                        DaiyuChatScreen(bound, ChatScreenActions(), onPresentationReady = ready,
                                            presentationRetention = retention, activityReturns = returns)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            awaitStep(2)
            frames(6)
            rows.clear()
            mainThread {
                owner.registry.currentState = Lifecycle.State.CREATED
                returns.stop(page)
                page = page.copy(turns = history + received, contentRevision = 2L)
                returns.resumed(page)
                owner.registry.currentState = Lifecycle.State.RESUMED
            }
            if (failedAway) {
                awaitStep(25)
                frames(8)
                capture("01-running")
                assertEquals(51, events("workflow_reopen_snapshot").single().getInt("steps"))
                rows.clear()
                mainThread {
                    owner.registry.currentState = Lifecycle.State.CREATED
                    returns.stop(page)
                    val terminal = received.copy(content = parts, status = RunStatus.FAILED, error = "连接中断")
                    page = page.copy(turns = history + terminal, composer = ComposerUi(), contentRevision = 3L)
                    returns.resumed(page)
                    page = page.copy(contentRevision = 4L)
                    owner.registry.currentState = Lifecycle.State.RESUMED
                }
                frames(6)
                capture("02-failed")
                val snapshot = events("workflow_reopen_snapshot").single()
                assertEquals(79, snapshot.getInt("steps"))
                assertEquals(4, snapshot.getInt("sections"))
                assertEquals(listOf(8, 4, 16, 51), events("workflow_reopen_section").map { it.getInt("admitted_entries") })
                frames(65)
                capture("03-settled")
                assertEquals(1, events("workflow_reopen_snapshot").size)
                assertTrue(events("workflow_node_animation_start").toString(), events("workflow_node_animation_start").isEmpty())
                val last = events("chat_tail_follow_draw").last()
                assertTrue(last.toString(), last.optString("status") == "FAILED" && last.optBoolean("visible") &&
                    last.optBoolean("draw_enabled") && !last.optBoolean("resume_pending") && !last.optBoolean("outer_can_scroll"))
                assertFalse(control.hasTerminalDrawReceipt(page.turns.last() as ChatTurnUi.Assistant))
                return
            }
            awaitStep(15)
            frames(8)
            capture("01-return")
            assertEquals(15, events("workflow_reopen_section").sumOf { it.getInt("completed_tools") })
            assertTrue(events("workflow_node_animation_start").toString(), events("workflow_node_animation_start").isEmpty())
            mainThread { page = page.copy(turns = history + failed, contentRevision = 3L, composer = ComposerUi()) }
            frames(65)
            capture("02-folded")
            val captured = events("disclosure_toggle").single { it.optString("phase") == "begin" &&
                it.optBoolean("automatic") && !it.optBoolean("opening") }
            assertTrue(captured.toString(), captured.getDouble("container_top_px") < 0.0)
            val edge = events("disclosure_finish").filter { it.optString("phase") == "tail_edge" }
            assertEquals("Expected a single edge release: ${rows.takeLast(3)}", 1, edge.size)
            assertEquals(captured.getLong("owner"), edge.single().getLong("owner"))
            assertTrue(edge.single().getDouble("requested_scroll_px") > 0.5)
            assertEquals(0.0, edge.single().getDouble("consumed_scroll_px"), 0.0)
            // Wake the measured page with additional publications, but no touch or new scroll request.
            repeat(4) {
                mainThread { page = page.copy(contentRevision = page.contentRevision + 1L) }
                frames(4)
            }
            capture("03-still")
            val after = rows.filter { it.getLong("seq") > edge.single().getLong("seq") }
            assertFalse("Unreachable title is still scrolling", after.any { it.optString("event") == "list_anchor_correction" })
            val last = after.last { it.optString("event") == "chat_tail_follow_draw" }
            assertTrue(last.toString(), last.optString("status") == "FAILED" && last.optBoolean("follow") &&
                last.optBoolean("can_follow") && !last.optBoolean("disclosure_owns_anchor") &&
                last.optBoolean("visible") && !last.optBoolean("outer_can_scroll"))
        } finally {
            lease.close()
            ui.mainClock.autoAdvance = true
            File(folder, "boundary.jsonl").bufferedWriter().use { out -> rows.forEach { out.appendLine(it.toString()) } }
        }
    }

    fun testPacedActivityReturnPlacesNinetyStepsOnceThenFollowsLive() {
        val conversation = "paced-stop"
        val key = "paced-reply"
        val returns = ChatActivityReturns()
        val control = ReplyPresentationControl(key, initiallyLive = true)
        val retention = ChatReplyPresentationRetention().apply { retain(conversation, key, control) }
        fun tool(n: Int) = MessageContentUi.Tool(WorkStepUi("card-$n", "核对记录 $n", "", WorkStepState.OK))
        fun pair(n: Int) = listOf(MessageContentUi.Reasoning(ReportedReasoning("part-$n", "已核对第 $n 组。")), tool(n))
        // Two sections as in the return trace: 28 tools + 11 thoughts, prose, 27 tools + 24 thoughts.
        // Between text streams there is no document-overflow snap to conceal a paced follower.
        val history = List(32) { ChatTurnUi.User("prior-$it", "核对第 $it 批记录。") }
        val received = ChatTurnUi.Assistant(key, status = RunStatus.RUNNING, isStreaming = false,
            content = (1..17).map(::tool) + (18..28).flatMap(::pair) +
                MessageContentUi.Text("between", "已核对第一批记录。".repeat(12)) +
                (29..31).map(::tool) + (32..55).flatMap(::pair))
        val initial = received.copy(content = received.content.dropLast(34))
        var page by mutableStateOf(ChatScreenState("核对进度", conversationKey = conversation,
            turns = history + initial, contentRevision = 1L, scrollRequest = ChatScrollRequest(1),
            composer = ComposerUi(phase = ComposerPhase.RUNNING, controlOwnerKey = key)))
        val owner = object : LifecycleOwner {
            val registry = LifecycleRegistry(this)
            override val lifecycle: Lifecycle get() = registry
        }
        val feedback = CopyOnWriteArrayList<String>()
        val actions = ChatScreenActions(onVisibleToolCard = { _, id -> feedback += id; true })
        val folder = File(activity.getExternalFilesDir(null), "visual-diagnostics/paced-return")
        check(folder.isDirectory || folder.mkdirs())
        val rows = CopyOnWriteArrayList<JSONObject>()
        val watched = setOf("workflow_reopen_snapshot", "workflow_reopen_section", "workflow_node_animation_start",
            "reply_activity_return", "resume_follow_end", "follow", "restore", "reply_presentation_state")
        val lease = ChatGeometryTrace.observe { if (it.optString("event") in watched) rows += it }
        fun events(name: String) = rows.filter { it.optString("event") == name }
        fun moves() = events("follow").filter { it.getDouble("consumed") > 0.0 }
        fun frames(count: Int) = repeat(count) {
            ui.mainClock.advanceTimeByFrame()
            awaitNativeWindowDraw(activity.window.decorView)
        }
        fun awaitStep(n: Int, limit: Int = 80) {
            repeat(limit) {
                frames(1)
                if (ui.onNodeWithTag("tool-step:card-$n").isDisplayed()) return
            }
            throw ComposeTimeoutException("Missing step $n: ${rows.takeLast(5)}")
        }
        fun capture(name: String) {
            val image = ui.onNodeWithTag("chat-messages", useUnmergedTree = true).captureToImage()
            File(folder, "$name.png").outputStream().use {
                check(image.asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
            }
        }
        var clearance: StreamingTextClearance? = null
        val typing = Any()
        var rootActive by mutableStateOf(true)
        ui.mainClock.autoAdvance = false
        try {
            mainThread {
                owner.registry.currentState = Lifecycle.State.RESUMED
                activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) {
                    AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                        CompositionLocalProvider(LocalLifecycleOwner provides owner, LocalDensity provides Density(1f)) {
                            PageRetainedContent(true, rootActive, inputOwned = true) { _ ->
                                val bound = page
                                Box(Modifier.size(360.dp, 680.dp)) {
                                    ChatPageHost(owner = conversation) { _, ready ->
                                        DaiyuChatScreen(bound, actions, onPresentationReady = ready,
                                            presentationRetention = retention, activityReturns = returns,
                                            turnExtras = {
                                                val current = LocalStreamingTextClearance.current
                                                androidx.compose.runtime.SideEffect { clearance = current }
                                            })
                                    }
                                }
                            }
                        }
                    }
                }
            }
            awaitStep(38)
            frames(6)
            capture("01-before")
            rows.clear()
            feedback.clear()
            mainThread {
                // Hold the same registration as a still-painting ink across stop, independent
                // of emulator font speed. Do not drive scrolling or fake layout receipts.
                checkNotNull(clearance).setTypingPending(typing, true)
                owner.registry.currentState = Lifecycle.State.CREATED
                returns.stop(page)
                page = page.copy(turns = history + received, contentRevision = 2L)
                returns.resumed(page)
                page = page.copy(contentRevision = 3L)
                owner.registry.currentState = Lifecycle.State.RESUMED
            }
            awaitStep(55, 24)
            frames(6)
            capture("02-received")
            val snapshot = events("workflow_reopen_snapshot").single()
            assertEquals(90, snapshot.getInt("steps"))
            assertEquals(listOf(39, 51), events("workflow_reopen_section").map { it.getInt("admitted_entries") })
            val end = events("resume_follow_end").single()
            assertTrue(end.toString(), end.getBoolean("received_layout") && end.getBoolean("paced_following"))
            assertTrue(end.toString(), end.getBoolean("resume_sections_laid_out"))
            assertEquals(end.toString(), end.getInt("tail_measured_px"), end.getInt("tail_content_px"))
            assertEquals("alignment_scroll", end.getString("reason"))
            assertEquals(moves().toString(), 1, moves().size)
            val move = moves().single()
            assertTrue(move.toString(), move.getBoolean("alignment") && !move.getBoolean("overflow"))
            assertTrue(move.toString(), move.getDouble("distance") > 680.0)
            assertEquals(move.getDouble("distance"), move.getDouble("delta"), 0.0)
            assertEquals(move.getDouble("distance"), move.getDouble("consumed"), 1.0)
            assertTrue(feedback.toString(), feedback.isEmpty())
            assertTrue(events("workflow_node_animation_start").toString(), events("workflow_node_animation_start").isEmpty())
            mainThread {
                val current = checkNotNull(clearance)
                assertTrue(current.typingPending)
                current.setTypingPending(typing, false)
            }
            frames(4)
            mainThread {
                page = page.copy(turns = history + received.copy(content = received.content + tool(56)), contentRevision = 4L)
            }
            awaitStep(56)
            for (frame in 1..80) { frames(1); if (feedback.isNotEmpty()) break }
            frames(6)
            capture("03-live")
            assertEquals(listOf(tool(56).step.toolCallId), feedback.toList())
            assertEquals(1, events("workflow_reopen_snapshot").size)
            assertEquals(1, events("resume_follow_end").size)
            val live = moves().drop(1)
            assertTrue(live.toString(), live.isNotEmpty() && live.none { it.getBoolean("alignment") } &&
                live.any { it.getDouble("delta") < it.getDouble("distance") })

            // The production root becomes inactive on pause but keeps input ownership.
            // Commit that edge before publishing another background prefix. The child
            // now resumes in the same commit as the bind, not before composition.
            val next = received.copy(content = received.content + tool(56) + (57..72).flatMap(::pair))
            mainThread {
                owner.registry.currentState = Lifecycle.State.CREATED
                rootActive = false
                returns.stop(page)
            }
            frames(3)
            val start = rows.size
            feedback.clear()
            mainThread {
                val current = checkNotNull(clearance)
                current.setTypingPending(typing, true)
                current.setTypingPending(typing, false) // pacing can outlast the last glyph
                check(current.pacedFollowing)
                page = page.copy(turns = history + next, contentRevision = 5L)
                returns.resumed(page)
                page = page.copy(contentRevision = 6L)
                owner.registry.currentState = Lifecycle.State.RESUMED
                rootActive = true
            }
            awaitStep(72, 24)
            frames(6)
            capture("04-second-return")
            fun second(name: String) = rows.drop(start).filter { it.optString("event") == name }
            val bound = second("workflow_reopen_snapshot").single()
            assertEquals(bound.toString(), end.getLong("epoch"), bound.getLong("visit_epoch"))
            assertEquals(bound.toString(), end.getLong("epoch") + 1L, bound.getLong("commit_epoch"))
            assertTrue(bound.toString(), bound.getBoolean("layout_armed"))
            val aligned = second("resume_follow_end").single()
            assertEquals(bound.getLong("commit_epoch"), aligned.getLong("epoch"))
            assertTrue(aligned.toString(), aligned.getBoolean("received_layout") && aligned.getBoolean("paced_following"))
            assertTrue(aligned.toString(), aligned.getBoolean("resume_sections_laid_out"))
            assertEquals(aligned.getInt("tail_content_px"), aligned.getInt("tail_measured_px"))
            assertEquals("alignment_scroll", aligned.getString("reason"))
            val jump = second("follow").filter { it.getDouble("consumed") > 0.0 }.single()
            assertTrue(jump.toString(), jump.getBoolean("alignment") && !jump.getBoolean("overflow"))
            assertTrue(jump.toString(), jump.getDouble("distance") > 680.0)
            assertEquals(jump.getDouble("distance"), jump.getDouble("delta"), 0.0)
            assertEquals(jump.getDouble("distance"), jump.getDouble("consumed"), 1.0)
            assertTrue(feedback.toString(), feedback.isEmpty())
            assertTrue(second("workflow_node_animation_start").isEmpty())
        } finally {
            lease.close()
            ui.mainClock.autoAdvance = true
            File(folder, "movement.jsonl").writeText(rows.joinToString("\n"))
        }
    }

    fun testReturnEvidenceSurvivesFrameRotationAndResetsOnClear() {
        val dir = java.nio.file.Files.createTempDirectory(activity.cacheDir.toPath(), "return-log").toFile()
        val log = FramePerformanceLog(dir, 2048L)
        fun row(name: String) = JSONObject().put("kind", "chat_geometry").put("event", name)
        fun ink(n: Int) = row("reply_text_draw").put("draw_source", 101L).put("visible_chars", n)
        try {
            log.setEnabled(true)
            val epoch = checkNotNull(log.captureEpoch())
            log.appendRows(epoch, listOf(row("reply_activity_return"), row("workflow_reopen_snapshot"),
                row("workflow_reopen_section"), ink(14), ink(15), ink(15), ink(0),
                row("workflow_node_animation_start").put("repeat", true),
                row("disclosure_finish").put("phase", "tail_edge")) + List(160) { row("reply_running_body") })
            val exported = log.export()
            val events = exported.getJSONArray("reply_return")
            assertEquals(events.toString(), 7, events.length())
            assertEquals("reply_activity_return", events.getJSONObject(0).getString("event"))
            assertEquals(14, events.getJSONObject(3).getInt("visible_chars"))
            assertEquals(0, events.getJSONObject(4).getInt("visible_chars"))
            assertTrue(events.getJSONObject(5).getBoolean("repeat"))
            assertEquals("tail_edge", events.getJSONObject(6).getString("phase"))
            log.clear()
            log.append(epoch, row("workflow_reopen_snapshot"))
            log.append(checkNotNull(log.captureEpoch()), ink(1))
            assertEquals(0, log.export().getJSONArray("reply_return").length())
        } finally {
            log.setEnabled(false)
            dir.deleteRecursively()
        }
    }
}
