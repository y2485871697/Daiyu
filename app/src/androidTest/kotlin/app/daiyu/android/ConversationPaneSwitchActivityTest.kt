package app.daiyu.android

import android.os.Looper
import androidx.compose.runtime.MutableState
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import app.daiyu.android.assistants.AssistantReplyIdentity
import app.daiyu.android.domain.*
import app.daiyu.android.ui.screens.chat.conversation.*
import app.daiyu.android.ui.model.ConversationPaneUiState
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Job
import kotlin.math.abs

class ConversationPaneSwitchActivityTest : WiredActivityTestCase() {
    @Suppress("UNCHECKED_CAST")
    private fun paneState() = (MainActivity::class.java.getDeclaredField("paneState\$delegate")
        .apply { isAccessible = true }.get(activity) as MutableState<ConversationPaneUiState>).value

    private fun selectedConversation() = MainActivity::class.java.getDeclaredField("selected")
        .apply { isAccessible = true }.get(activity) as Conversation?

    private fun pendingSelection() = MainActivity::class.java.getDeclaredField("paneSelectionJob")
        .apply { isAccessible = true }.get(activity) as Job?

    private fun selectionJob() = checkNotNull(pendingSelection())

    private fun hostValue(name: String) = MainActivity::class.java.getDeclaredMethod(name)
        .apply { isAccessible = true }.invoke(activity)

    private fun updatePane() = MainActivity::class.java.getDeclaredMethod("updatePane")
        .apply { isAccessible = true }.invoke(activity)

    private fun readerRunning() = MainActivity::class.java.getDeclaredField("paneRefreshRunning")
        .apply { isAccessible = true }.getBoolean(activity)

    private fun prepareConversations(): List<Conversation> {
        lateinit var conversations: List<Conversation>
        mainThread {
            conversations = List(3) { index ->
                fixture.database.create("default").also {
                    fixture.database.rename(it.id, "switch-$index")
                    fixture.database.draft(it.id, "draft-$index")
                }
            }
            activity.select(conversations.first())
        }
        ui.onNodeWithContentDescription("打开侧边栏").performClick()
        conversations.forEach { awaitUniqueTag("drawer-conversation:${it.id.value}") }
        awaitControl("initial pane read drained") { !readerRunning() }
        return conversations
    }

    private fun click(conversation: Conversation) =
        node("drawer-conversation:${conversation.id.value}").assertIsDisplayed().performClick()

    private fun assertSelected(conversation: Conversation, draft: String) {
        awaitControl("last selected owner and row published") {
            selectedConversation()?.id == conversation.id && paneState().selectedConversationId == conversation.id.value
        }
        node("drawer-conversation:${conversation.id.value}").assertIsSelected()
        mainThread {
            assertEquals(true, hostValue("getSidebarVisible"))
            assertEquals("chat", hostValue("getRetainedPage"))
            assertEquals(draft, hostValue("getDraft"))
            assertEquals(conversation.id.value, fixture.controller.preferences.getString("selected", null))
        }
        assertEquals(0, fixture.opens.get())
    }

    private fun visitAndScroll() = listOf("editorGeneration", "scrollSerial").map { name ->
        MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.getLong(activity)
    }

    fun testPreparedConversationLandsWhileDrawerIsStillBeingDragged() = checkSwitchDuringMotion(closing = false)

    fun testPreparedConversationLandsBeforeDrawerFinishesClosing() = checkSwitchDuringMotion(closing = true)

    private fun checkSwitchDuringMotion(closing: Boolean) {
        val (first, second) = prepareConversations()
        seedToolHistory(second)
        val read = CountDownLatch(1)
        val release = CountDownLatch(1)
        val reader = activity.paneConversationReader
        mainThread {
            activity.paneConversationReader = { id ->
                reader(id).also {
                    if (id == second.id.value) {
                        read.countDown()
                        check(release.await(30, TimeUnit.SECONDS))
                    }
                }
            }
        }
        val drawer = node("conversation-drawer")
        fun rightEdge() = drawer.fetchSemanticsNode().boundsInRoot.right
        val auto = ui.mainClock.autoAdvance
        var held = false
        try {
            click(second)
            assertTrue(read.await(10, TimeUnit.SECONDS))
            mainThread { assertEquals(first.id, selectedConversation()?.id) }
            val open = rightEdge()
            // Freeze only the Compose clock. The real read and Activity lifecycle scope still run.
            ui.mainClock.autoAdvance = false
            drawer.performTouchInput {
                down(Offset(width * .82f, center.y))
                repeat(6) { moveBy(Offset(-width * (if (closing) .10f else .04f), 0f), delayMillis = 32L) }
                if (closing) up()
            }
            held = !closing
            ui.mainClock.advanceTimeByFrame()
            val moved = rightEdge()
            assertTrue("expected a partially open drawer: $moved / $open", moved > 0f && moved < open - 1f)
            release.countDown()
            awaitControl("publish before the drawer is at rest, closing=$closing") {
                selectedConversation()?.id == second.id && chatState().conversationKey == second.id.value
            }
            mainThread {
                assertEquals("prepared history body", chatState().turns.filterIsInstance<ChatTurnUi.Assistant>().last().finalText)
                assertEquals("draft-1", hostValue("getDraft"))
                assertEquals(true, hostValue("getSidebarVisible"))
            }
            val edge = rightEdge()
            assertTrue("drawer still in transit: $edge / $open", edge > 0f && edge < open - 1f)
        } finally {
            release.countDown()
            ui.mainClock.autoAdvance = auto
            if (held) drawer.performTouchInput { cancel() }
            mainThread { activity.paneConversationReader = reader }
        }
        if (closing) mainThread {
            assertEquals(false, hostValue("getSidebarVisible"))
            assertEquals(second.id, selectedConversation()?.id)
            assertEquals("draft-1", hostValue("getDraft"))
        }
    }

    fun testRevisitingDraftOwnersSkipsJournalWritesButKeepsNewVisitsAndReadEvidence() {
        val (first, second) = prepareConversations()
        seedToolHistory(second)
        val reads = java.util.concurrent.CopyOnWriteArrayList<org.json.JSONObject>()
        val draws = java.util.concurrent.CopyOnWriteArrayList<org.json.JSONObject>()
        app.daiyu.android.diagnostics.ChatGeometryTrace.observe { row ->
            when (row.optString("event")) {
                "sidebar_switch_read" -> reads.add(row)
                "sidebar_switch_first_draw" -> draws.add(row)
            }
        }.use {
            fun visit(target: Conversation, draft: String, expectedImageWrites: Long) {
                val before = reads.size
                click(target)
                assertSelected(target, draft)
                awaitControl("published read and selection finished") { reads.size > before && pendingSelection() == null }
                val read = reads[before]
                assertEquals(expectedImageWrites, read.getLong("image_write_attempts"))
                // An empty video visit changes the live owner, never the durable quota.
                assertEquals(0L, read.getLong("video_write_attempts"))
                mainThread {
                    assertEquals(target.id.value, fixture.controller.videoHost.state.conversation)
                }
                val videos = VideoHostDraftStore(fixture.controller.preferences).read()
                assertFalse(videos.any { it.conversation == first.id.value || it.conversation == second.id.value })
                assertTrue(read.getLong("read_us") >= read.getLong("begin_us"))
                val metadata = read.getLong("metadata_us")
                val scan = read.getLong("scan_us")
                val sizes = read.getLong("sizes_us")
                assertTrue(scan >= 0L && sizes >= 0L && scan + sizes <= metadata)
                assertTrue(read.getLong("metadata_cpu_us") >= -1L)
                val rows = read.getInt("scan_rows")
                val sized = read.getInt("sizes_rows")
                assertTrue(sized in 0..rows)
                if (read.getBoolean("memory_hit")) {
                    assertEquals(0, rows)
                    assertEquals(0L, metadata)
                } else if (target == second) {
                    assertTrue(sized >= read.getInt("hit_rows") + read.getInt("rebuild_rows"))
                }
                assertFalse(read.toString().contains(target.id.value))
                assertFalse(read.toString().contains(draft))
                if (target == second) {
                    assertTrue(read.getBoolean("memory_hit") || read.getInt("hit_rows") + read.getInt("rebuild_rows") > 0)
                    awaitControl("first draw matched to switch") { draws.any { it.getLong("switch") == read.getLong("switch") } }
                }
            }
            visit(second, "draft-1", expectedImageWrites = 1L)
            lateinit var savedOwner: app.daiyu.android.media.ImageAttachmentOwner
            var oldVisit = 0L
            mainThread {
                savedOwner = (hostValue("getImageHost") as ImageChatHost).session.owner
                oldVisit = fixture.controller.videoHost.state.visit
            }
            visit(first, "draft-0", expectedImageWrites = 0L)
            visit(second, "draft-1", expectedImageWrites = 0L)
            mainThread {
                val images = hostValue("getImageHost") as ImageChatHost
                assertEquals(savedOwner, images.session.owner)
                assertTrue(fixture.controller.videoHost.state.visit > oldVisit)
                // A changed durable field must still be written when revisiting a known slot.
                images.session.generation++
                images.enter(first.id.value)
                val stored = ImageHostDraftStore(fixture.controller.preferences).read().single { it.owner == savedOwner }
                assertTrue(stored.generation > 0L)
                images.enter(second.id.value)
            }
        }
    }

    fun testRepeatedDrawerClickKeepsVisibleReplyAndCurrentVisit() {
        val (_, second) = prepareConversations()
        seedToolHistory(second)
        click(second)
        assertSelected(second, "draft-1")
        awaitControl("initial selection finished") { pendingSelection() == null }
        val reread = AtomicBoolean()
        lateinit var before: List<Long>
        mainThread {
            before = visitAndScroll()
            val reader = activity.paneConversationReader
            activity.paneConversationReader = { id -> reread.set(true); reader(id) }
        }
        repeat(2) { click(second) }
        assertSelected(second, "draft-1")
        mainThread {
            assertNull(pendingSelection())
            assertEquals(before, visitAndScroll())
            assertEquals("prepared history body", chatState().turns.filterIsInstance<ChatTurnUi.Assistant>().last().finalText)
            assertFalse(reread.get())
        }
    }

    fun testPendingRetapKeepsReadAndReturningToCurrentOnlyCancelsIt() {
        val (first, second) = prepareConversations()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val reads = java.util.concurrent.atomic.AtomicInteger()
        lateinit var before: List<Long>
        mainThread {
            before = visitAndScroll()
            val reader = activity.paneConversationReader
            activity.paneConversationReader = { id ->
                reads.incrementAndGet()
                val snapshot = reader(id)
                if (id == second.id.value) {
                    entered.countDown()
                    check(release.await(30, TimeUnit.SECONDS))
                }
                snapshot
            }
        }
        try {
            click(second)
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            lateinit var pending: Job
            mainThread { pending = selectionJob() }
            click(second)
            mainThread { assertSame(pending, selectionJob()) }
            click(first)
            mainThread { assertTrue(pending.isCancelled) }
            release.countDown()
            awaitControl("cancelled read finished") { pending.isCompleted }
            assertSelected(first, "draft-0")
            mainThread {
                assertEquals(before, visitAndScroll())
                assertEquals(1, reads.get())
            }
        } finally { release.countDown() }
    }

    fun testSelectionFeedbackPrecedesSlowHistoryAndPaneRefresh() {
        val (first, second) = prepareConversations()
        val paneEntered = CountDownLatch(1)
        val paneRelease = CountDownLatch(1)
        val historyEntered = CountDownLatch(1)
        val historyRelease = CountDownLatch(1)
        val readOnMain = AtomicBoolean()
        mainThread {
            val realPaneReader = activity.paneSnapshotReader
            activity.paneSnapshotReader = { active ->
                val snapshot = realPaneReader(active)
                paneEntered.countDown()
                check(paneRelease.await(60, TimeUnit.SECONDS))
                snapshot
            }
            val realReader = activity.paneConversationReader
            activity.paneConversationReader = { id ->
                if (Looper.myLooper() == Looper.getMainLooper()) readOnMain.set(true)
                val snapshot = realReader(id)
                historyEntered.countDown()
                check(historyRelease.await(60, TimeUnit.SECONDS))
                snapshot
            }
            updatePane()
        }
        try {
            assertTrue(paneEntered.await(5, TimeUnit.SECONDS))
            click(second)
            assertTrue(historyEntered.await(5, TimeUnit.SECONDS))
            ui.mainClock.advanceTimeByFrame()
            node("drawer-conversation:${second.id.value}").assertIsSelected()
            node("drawer-conversation:${first.id.value}").assertIsNotSelected()
            mainThread {
                assertEquals(first.id, selectedConversation()?.id)
                assertEquals("draft-0", hostValue("getDraft"))
                assertEquals(first.id.value, fixture.controller.preferences.getString("selected", null))
            }
            paneRelease.countDown()
            awaitControl("pane refresh finishes while history remains blocked") { !readerRunning() }
            node("drawer-conversation:${second.id.value}").assertIsSelected()
            mainThread { assertEquals(first.id, selectedConversation()?.id) }
            assertFalse(readOnMain.get())
            historyRelease.countDown()
            assertSelected(second, "draft-1")
        } finally {
            paneRelease.countDown()
            historyRelease.countDown()
        }
    }

    fun testLastClickWinsWhenCancelledReadFailsLate() {
        val (_, second, third) = prepareConversations()
        val oldEntered = CountDownLatch(1)
        val oldRelease = CountDownLatch(1)
        val oldDrained = CountDownLatch(1)
        val latestEntered = CountDownLatch(1)
        val latestRelease = CountDownLatch(1)
        mainThread {
            val realReader = activity.paneConversationReader
            activity.paneConversationReader = { id ->
                val snapshot = realReader(id)
                if (id == second.id.value) {
                    try {
                        oldEntered.countDown()
                        check(oldRelease.await(60, TimeUnit.SECONDS))
                        error("cancelled old history read failed late")
                    } finally { oldDrained.countDown() }
                } else {
                    latestEntered.countDown()
                    check(latestRelease.await(60, TimeUnit.SECONDS))
                    snapshot
                }
            }
        }
        try {
            click(second)
            assertTrue(oldEntered.await(5, TimeUnit.SECONDS))
            lateinit var oldJob: Job
            mainThread { oldJob = selectionJob() }
            click(third)
            assertTrue(latestEntered.await(5, TimeUnit.SECONDS))
            ui.mainClock.advanceTimeByFrame()
            node("drawer-conversation:${third.id.value}").assertIsSelected()
            node("drawer-conversation:${second.id.value}").assertIsNotSelected()
            latestRelease.countDown()
            assertSelected(third, "draft-2")
            oldRelease.countDown()
            assertTrue(oldDrained.await(5, TimeUnit.SECONDS))
            awaitControl("cancelled selection coroutine including its cleanup completed") { oldJob.isCompleted }
            ui.waitForIdle()
            assertSelected(third, "draft-2")
        } finally {
            oldRelease.countDown()
            latestRelease.countDown()
        }
    }

    fun testFailedHistoryReadRestoresOriginalSelectionAndDraft() {
        val (first, second) = prepareConversations()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        mainThread {
            val realReader = activity.paneConversationReader
            activity.paneConversationReader = { id ->
                realReader(id)
                entered.countDown()
                check(release.await(60, TimeUnit.SECONDS))
                error("history read failed")
            }
        }
        try {
            click(second)
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            node("drawer-conversation:${second.id.value}").assertIsSelected()
            release.countDown()
            assertSelected(first, "draft-0")
            node("drawer-conversation:${second.id.value}").assertIsNotSelected()
        } finally { release.countDown() }
    }

    fun testDestroyedActivityRejectsLateConversationRead() {
        val (first, second) = prepareConversations()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val drained = CountDownLatch(1)
        mainThread {
            val realReader = activity.paneConversationReader
            activity.paneConversationReader = { id ->
                try {
                    val snapshot = realReader(id)
                    entered.countDown()
                    check(release.await(60, TimeUnit.SECONDS))
                    snapshot
                } finally { drained.countDown() }
            }
        }
        try {
            click(second)
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            lateinit var closingJob: Job
            mainThread { closingJob = selectionJob(); activity.finish() }
            awaitControl("Activity destroyed") { activity.isDestroyed }
            lateinit var closedPane: ConversationPaneUiState
            mainThread { closedPane = paneState() }
            release.countDown()
            assertTrue(drained.await(5, TimeUnit.SECONDS))
            awaitControl("destroyed selection coroutine including its cleanup completed") { closingJob.isCompleted }
            ui.waitForIdle()
            mainThread {
                assertEquals(first.id, selectedConversation()?.id)
                assertEquals(first.id.value, fixture.controller.preferences.getString("selected", null))
                assertEquals(closedPane, paneState())
            }
            assertEquals(0, fixture.opens.get())
        } finally { release.countDown() }
    }
    private fun seedToolHistory(conversation: Conversation,
        identity: AssistantReplyIdentity? = null): List<Pair<Long, Message>> {
        val run = RunId("switch-tool-run")
        val user = Message(MessageId("switch-tool-user"),
            conversation.id, run, Message.USER_ROLE,
            listOf(MessageBlock.Text("q", "old question")), RunStatus.COMPLETED)
        val answer = user.copy(id = MessageId("switch-tool-answer"),
            role = Message.ASSISTANT_ROLE, status = RunStatus.RUNNING,
            blocks = List(4) { index -> MessageBlock.Tool(
                ToolInvocation(ToolCallId("tool-$index"), "unknown_tool", "{}"),
                "{\"ok\":true,\"data\":\"" + "x".repeat(70_000 + index) + "\"}") } +
                MessageBlock.Text("a", "prepared history body"))
        fixture.database.send(user, answer, replyIdentity = identity)
        fixture.database.save(answer.copy(status = RunStatus.COMPLETED))
        fixture.database.draft(conversation.id, "draft-1")
        return fixture.database.messages(conversation.id)
    }

    fun testPreparedDisplayDoesNotReparseToolsOrHydrateAuthorityBehindDrawer() {
        val (first, second) = prepareConversations()
        val identity = AssistantReplyIdentity("default", "代鱼")
        val original = seedToolHistory(second, identity)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val hydrationEntered = CountDownLatch(1)
        val hydrationRelease = CountDownLatch(1)
        val builds = java.util.concurrent.atomic.AtomicInteger()
        val hydrationReads = java.util.concurrent.atomic.AtomicInteger()
        val onMain = AtomicBoolean()
        val preparer = activity.panePresentationPreparer
        val readerField = MainActivity::class.java.getDeclaredField("loadedWindowReader").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val reader = readerField.get(activity) as (ConversationId, Long, Int) ->
            List<Pair<Long, Message>>
        val displayField = MainActivity::class.java.getDeclaredField("displayWindow\$delegate").apply { isAccessible = true }
        mainThread {
            activity.panePresentationPreparer = { id, snapshot, checkActive ->
                if (Looper.myLooper() == Looper.getMainLooper()) onMain.set(true)
                val cache = ToolPresentationCache({ name, args, result ->
                    if (Looper.myLooper() == Looper.getMainLooper()) onMain.set(true)
                    builds.incrementAndGet()
                    ToolCardPresentations.present(name, args, result)
                }, maxEntries = 1, maxSourceChars = 64, maxLargeEntries = 1)
                val prepared = prepareHistoryPresentations(
                    id, snapshot.messages.map { it.second }, snapshot.display, cache, checkActive)
                entered.countDown()
                check(release.await(60, TimeUnit.SECONDS))
                prepared
            }
            val blocked: (ConversationId, Long, Int) -> List<Pair<Long, Message>> = { id, before, count ->
                if (id == second.id) {
                    hydrationReads.incrementAndGet()
                    if (Looper.myLooper() == Looper.getMainLooper()) onMain.set(true)
                    hydrationEntered.countDown()
                    check(hydrationRelease.await(60, TimeUnit.SECONDS))
                }
                reader(id, before, count)
            }
            readerField.set(activity, blocked)
        }
        try {
            click(second)
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            mainThread {
                assertEquals(first.id, selectedConversation()?.id)
                assertEquals(second.id.value, paneState().selectedConversationId)
            }
            assertEquals(4, builds.get())
            release.countDown()
            assertSelected(second, "draft-1")
            mainThread {
                assertNotNull((displayField.get(activity) as MutableState<*>).value)
                assertEquals(identity, chatState().turns.filterIsInstance<ChatTurnUi.Assistant>().single().assistantIdentity)
                repeat(3) { MainActivity::class.java.getDeclaredMethod("refresh").apply { isAccessible = true }.invoke(activity) }
                assertEquals(0, hydrationReads.get())
                assertEquals(4, builds.get())
                MainActivity::class.java.getDeclaredMethod("dismissSidebar").apply { isAccessible = true }.invoke(activity)
            }
            assertTrue(hydrationEntered.await(10, TimeUnit.SECONDS))
            mainThread { assertEquals(second.id, selectedConversation()?.id) }
            assertFalse(onMain.get())
            hydrationRelease.countDown()
            awaitControl("same-owner authoritative replacement") { (displayField.get(activity) as MutableState<*>).value == null }
            awaitControl("frozen identity after drawer closes") {
                chatState().turns.filterIsInstance<ChatTurnUi.Assistant>().singleOrNull()?.assistantIdentity == identity
            }
            assertEquals(original, fixture.database.messages(second.id))
            assertEquals(0, fixture.opens.get())
        } finally {
            release.countDown(); hydrationRelease.countDown()
            mainThread { activity.panePresentationPreparer = preparer; readerField.set(activity, reader) }
        }
    }

    fun testInterruptedCheckpointNeverReopensWorkflowWhileSwitchingAndExpandingHistory() {
        val (_, second) = prepareConversations()
        seedToolHistory(second) // A large neighbor forces a separate expanded display read.
        val user = Message(MessageId("interrupted-user"), second.id, RunId("interrupted-run"),
            Message.USER_ROLE, listOf(MessageBlock.Text("q", "next question")), RunStatus.COMPLETED)
        val answer = user.copy(id = MessageId("interrupted-answer"), role = Message.ASSISTANT_ROLE,
            status = RunStatus.RUNNING, blocks = List(51) { index -> MessageBlock.Tool(
                ToolInvocation(ToolCallId("done-$index"), "unknown_tool", "{}"), "{}") })
        fixture.database.send(user, answer, preserveDraft = true)
        val failure = answer.copy(status = RunStatus.INTERRUPTED, error = "保存失败，运行已停止")
        val reader = activity.paneHistoryIndexReader
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val prepared = java.util.concurrent.CopyOnWriteArrayList<RunStatus>()
        val preparer = activity.panePresentationPreparer
        mainThread {
            fixture.controller.fixtureGatePresentation(failure)
            activity.paneHistoryIndexReader = { id, before, timestamps, preview ->
                if (id == second.id) {
                    entered.countDown()
                    check(release.await(60, TimeUnit.SECONDS))
                }
                reader(id, before, timestamps, preview)
            }
            activity.panePresentationPreparer = { id, snapshot, checkActive ->
                if (id == second.id.value) prepared.add(checkNotNull(snapshot.display).rows.last().second.status)
                preparer(id, snapshot, checkActive)
            }
        }
        fun assertInterrupted() {
            val tail = chatState().turns.last() as ChatTurnUi.Assistant
            assertEquals(answer.id.value, tail.ownerMessageId)
            assertEquals(failure.status, tail.status)
            assertEquals(failure.error, tail.error)
            assertFalse(checkNotNull(tail.workProcess).running)
            assertFalse(tail.isStreaming)
        }
        try {
            click(second)
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            assertSelected(second, "draft-1")
            mainThread {
                assertEquals(2, checkNotNull(displayWindow()).deferredRows)
                assertInterrupted() // The archive and ordinary drawer settlement are still blocked.
            }
            release.countDown()
            awaitControl("expanded inert display mounted") { pendingSelection() == null && displayWindow()?.rows?.size == 4 }
            mainThread {
                assertInterrupted()
                MainActivity::class.java.getDeclaredMethod("dismissSidebar").apply { isAccessible = true }.invoke(activity)
            }
            awaitControl("authoritative history loaded") { displayWindow() == null }
            mainThread { assertInterrupted() }
            assertEquals(listOf(RunStatus.INTERRUPTED, RunStatus.INTERRUPTED), prepared.toList())
            assertEquals(RunStatus.RUNNING, fixture.database.messages(second.id).last().second.status)
            assertEquals(0, fixture.opens.get())
        } finally {
            release.countDown()
            mainThread {
                activity.paneHistoryIndexReader = reader
                activity.panePresentationPreparer = preparer
                fixture.controller.fixtureGatePresentation(null)
            }
        }
    }

    fun testRunningReplyShowsCenteredRequestFailureBeforeSidebarCloses() {
        val (_, second) = prepareConversations()
        val failure = ModelFailure.AUTHENTICATION
        val session = fixture.session(text = "partial answer", holdSeconds = 120, failure = failure)
        try {
            assertEquals(second.id, fixture.controller.send(second, "fail while the sidebar is open")?.id)
            assertTrue(session.entered.await(10, TimeUnit.SECONDS))
            val owner = checkNotNull(fixture.controller.activeFor(second.id))
            click(second)
            awaitControl("drawer published an inert running row") {
                selectedConversation()?.id == second.id && hostValue("getSidebarVisible") == true &&
                    displayWindow()?.rows?.any { (_, row) -> row.id == owner.id && row.status == RunStatus.RUNNING } == true
            }
            ui.onNodeWithText("请求失败").assertDoesNotExist()
            session.release.countDown()
            awaitControl("snapshot shows the terminal error without authority hydration") {
                hostValue("getSidebarVisible") == true && displayWindow() != null &&
                    chatState().turns.filterIsInstance<ChatTurnUi.Assistant>().any {
                        it.ownerMessageId == owner.id.value && it.status == RunStatus.FAILED &&
                            it.error == ModelRequestException(failure).detailedMessage
                    }
            }
            lateinit var key: String
            mainThread {
                key = chatState().turns.filterIsInstance<ChatTurnUi.Assistant>().last { it.ownerMessageId == owner.id.value }.listKey
            }
            val labelNode = ui.onNodeWithText("请求失败")
            val rowNode = node("timeline:request-error:$key")
            // The drawer can cover the label; the underlying chat must already render it at its usual x.
            val openCenter = labelNode.assertExists().fetchSemanticsNode().boundsInRoot.center.x
            val openRowCenter = rowNode.fetchSemanticsNode().boundsInRoot.center.x
            assertTrue("open drawer: center the label in the whole divider", abs(openCenter - openRowCenter) <= 2f)
            node("drawer-conversation:${second.id.value}").assertIsDisplayed().assertIsSelected()
            ui.onNodeWithTag("chat-status").assertDoesNotExist()

            mainThread { hostValue("dismissSidebar") }
            ui.waitForIdle()
            val closedLabel = labelNode.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val closedRow = rowNode.fetchSemanticsNode().boundsInRoot
            assertTrue("closed drawer: center the label in the whole divider", abs(closedLabel.center.x - closedRow.center.x) <= 2f)
            assertTrue("closing the drawer must not move the label horizontally", abs(openCenter - closedLabel.center.x) <= 2f)
        } finally { session.release.countDown() }
    }

    fun testCancelledPresentationPreparationCannotInstallItsCacheIntoLastSelection() {
        val (_, second, third) = prepareConversations()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val preparer = activity.panePresentationPreparer
        val acceptedCache = java.util.concurrent.atomic.AtomicReference<ToolPresentationCache>()
        val cacheField = MainActivity::class.java.getDeclaredField("toolPresentations").apply { isAccessible = true }
        mainThread {
            activity.panePresentationPreparer = { id, snapshot, checkActive ->
                val prepared = preparer(id, snapshot, checkActive)
                if (id == third.id.value) acceptedCache.set(prepared)
                if (id == second.id.value) {
                    entered.countDown()
                    check(release.await(60, TimeUnit.SECONDS))
                }
                prepared
            }
        }
        try {
            click(second)
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            lateinit var old: Job
            mainThread { old = selectionJob() }
            click(third)
            assertSelected(third, "draft-2")
            release.countDown()
            awaitControl("cancelled preparation has returned") { old.isCompleted }
            assertSelected(third, "draft-2")
            mainThread { assertSame(acceptedCache.get(), cacheField.get(activity)) }
        } finally {
            release.countDown()
            mainThread { activity.panePresentationPreparer = preparer }
        }
    }

    fun testOptionalPresentationPreparationFailureStillPublishesIntactHistory() {
        val (_, second) = prepareConversations()
        val original = seedToolHistory(second)
        val preparer = activity.panePresentationPreparer
        mainThread { activity.panePresentationPreparer = { _, _, _ -> error("optional preparation failure") } }
        try {
            click(second)
            assertSelected(second, "draft-1")
            assertEquals(original, fixture.database.messages(second.id))
            val stateField = MainActivity::class.java.getDeclaredField("chatState\$delegate").apply { isAccessible = true }
            mainThread {
                val state = (stateField.get(activity) as MutableState<*>).value as
                    ChatScreenState
                assertEquals(second.id.value, state.conversationKey)
                assertTrue(state.turns.isNotEmpty())
            }
        } finally { mainThread { activity.panePresentationPreparer = preparer } }
    }

    @Suppress("UNCHECKED_CAST")
    private fun chatState() = (MainActivity::class.java.getDeclaredField("chatState\$delegate")
        .apply { isAccessible = true }.get(activity) as MutableState<ChatScreenState>).value

    private fun displayWindow() = (MainActivity::class.java.getDeclaredField("displayWindow\$delegate")
        .apply { isAccessible = true }.get(activity) as MutableState<*>).value as
        app.daiyu.android.storage.MessageDisplayWindow?

    private fun seedOlderHistory(conversation: Conversation, index: Int = 0) {
        val user = Message(MessageId("older-user-$index"), conversation.id, RunId("older-run-$index"), Message.USER_ROLE,
            listOf(MessageBlock.Text("q", "older question")), RunStatus.COMPLETED)
        val answer = user.copy(id = MessageId("older-answer-$index"), role = Message.ASSISTANT_ROLE,
            blocks = listOf(MessageBlock.Text("a", "older answer")), status = RunStatus.RUNNING)
        fixture.database.send(user, answer)
        fixture.database.save(answer.copy(status = RunStatus.COMPLETED))
    }

    fun testLargeNeighborDefersWholeTurnWithoutSkippingToEarlierSmallRows() {
        val (_, second) = prepareConversations()
        seedOlderHistory(second, 0)
        seedToolHistory(second)
        seedOlderHistory(second, 1)
        seedOlderHistory(second, 2)
        val db = fixture.database
        val first = db.initialChatDisplay(second.id)
        assertEquals(listOf("older-user-1", "older-answer-1", "older-user-2", "older-answer-2"),
            first.rows.map { it.second.id.value })
        assertEquals(4, first.deferredRows)
        assertEquals(db.messages(second.id).map { it.second.id }, db.displayMessages(second.id).rows.map { it.second.id })
    }

    fun testTimelineOnlyRetryKeepsPreparedSidebarMessagesAndReceipts() {
        val (_, second) = prepareConversations()
        seedOlderHistory(second)
        fixture.database.draft(second.id, "draft-1") // Sending the seeded turn clears the previous draft.
        val reads = java.util.concurrent.atomic.AtomicInteger()
        val receipts = java.util.concurrent.atomic.AtomicInteger()
        val reader = activity.paneConversationReader
        val receiptReader = activity.toolReceiptReader
        mainThread {
            activity.paneConversationReader = { id -> reads.incrementAndGet(); reader(id) }
            activity.toolReceiptReader = { messages, window ->
                val result = receiptReader(messages, window)
                // Force a version change after timelineHistory, before first publication.
                if (window?.rows?.lastOrNull()?.second?.conversationId == second.id && receipts.incrementAndGet() == 1)
                    app.daiyu.android.timeline.ChatTimelineStore.revision.incrementAndGet()
                result
            }
        }
        try {
            click(second)
            assertSelected(second, "draft-1")
            awaitControl("timeline retry drained") { pendingSelection() == null }
            assertEquals(1, reads.get())
            assertEquals(1, receipts.get())
            mainThread {
                assertEquals("older answer", chatState().turns.filterIsInstance<ChatTurnUi.Assistant>().single().finalText)
            }
        } finally {
            mainThread { activity.paneConversationReader = reader; activity.toolReceiptReader = receiptReader }
        }
    }

    fun testShortTailDrawsWithNearRowsWhileOlderArchiveIsBlocked() {
        val (_, second) = prepareConversations()
        repeat(26) { seedOlderHistory(second, it) }
        seedToolHistory(second) // above the neighbour budget: only the final turn is live
        seedOlderHistory(second, 26)
        val reader = activity.paneHistoryMetadataReader
        val probe = ChatPageHostProbe.observer
        val fullScanEntered = CountDownLatch(1)
        val releaseOlder = CountDownLatch(1)
        val drawn = AtomicBoolean()
        mainThread {
            activity.paneHistoryMetadataReader = { id, previous, stats ->
                if (id == second.id) {
                    fullScanEntered.countDown()
                    check(releaseOlder.await(30, TimeUnit.SECONDS))
                }
                reader(id, previous, stats)
            }
            ChatPageHostProbe.observer = ChatPageHostProbe.Observer(onDraw = { owner, _, _ ->
                if (owner == second.id.value) drawn.set(true)
            })
        }
        try {
            click(second)
            assertTrue(fullScanEntered.await(10, TimeUnit.SECONDS))
            ui.waitUntil(10_000) { drawn.get() }
            awaitControl("all adjacent pages visible with full metadata scan blocked") {
                chatState().indexedHistory?.preview == true && chatState().indexedPrefixSize == 54
            }
            lateinit var near: IndexedChatHistory
            mainThread {
                near = checkNotNull(chatState().indexedHistory)
                assertTrue(near.preview)
                assertEquals(54, chatState().indexedPrefixSize)
                assertEquals("switch-tool-answer", near.index.rows[53].id)
                assertNotNull(near.content(0)) // Past the former twelve-row barrier.
                assertEquals("older-answer-26", chatState().turns.last().id)
                assertNotNull(pendingSelection())
            }
            assertEquals(1L, releaseOlder.count)
            releaseOlder.countDown()
            awaitControl("entire archive installed after nearby rows") {
                pendingSelection() == null && chatState().indexedHistory?.preview == false
            }
            mainThread {
                val full = checkNotNull(chatState().indexedHistory)
                assertEquals(54, chatState().indexedPrefixSize)
                for (i in 0 until 54) assertSame(near.content(i), full.content(i))
                assertEquals("older-answer-26", chatState().turns.last().id)
            }
        } finally {
            releaseOlder.countDown()
            mainThread {
                activity.paneHistoryMetadataReader = reader
                ChatPageHostProbe.observer = probe
            }
        }
    }

    fun testSidebarSwitchDrawsRecentPageWhileArchiveIndexIsBlocked() {
        val (_, second, third) = prepareConversations()
        repeat(6) { seedOlderHistory(second, it) }
        seedToolHistory(second)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val owners = java.util.concurrent.CopyOnWriteArrayList<Any?>()
        val reader = activity.paneHistoryIndexReader
        val probe = ChatPageHostProbe.observer
        mainThread {
            activity.paneHistoryIndexReader = { id, before, timestamps, preview ->
                if (id == second.id) {
                    entered.countDown()
                    check(release.await(30, TimeUnit.SECONDS))
                }
                reader(id, before, timestamps, preview)
            }
            ChatPageHostProbe.observer = ChatPageHostProbe.Observer(onDraw = { owner, _, _ -> owners += owner })
        }
        try {
            click(second)
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            assertSelected(second, "draft-1")
            ui.waitUntil(10_000) { second.id.value in owners }
            mainThread {
                assertNull(chatState().indexedHistory)
                assertEquals("prepared history body", chatState().turns.filterIsInstance<ChatTurnUi.Assistant>().last().finalText)
            }
            assertEquals(1L, release.count)
            lateinit var archiveRead: Job
            mainThread { archiveRead = selectionJob() }
            click(second)
            mainThread { assertSame(archiveRead, selectionJob()) }
            click(third)
            assertSelected(third, "draft-2")
            ui.waitUntil(10_000) { third.id.value in owners }
            release.countDown()
            mainThread { assertEquals(third.id.value, chatState().conversationKey) }
        } finally {
            release.countDown()
            mainThread {
                activity.paneHistoryIndexReader = reader
                ChatPageHostProbe.observer = probe
            }
        }
    }

    fun testLatestBodyIsVisibleBeforeOlderDisplayReadCompletes() {
        assertLatestBodyVisibleBeforeOlderRead(unansweredTail = false)
    }

    fun testUnansweredTailShowsLatestAnswerAndUserBeforeOlderDisplayReadCompletes() {
        assertLatestBodyVisibleBeforeOlderRead(unansweredTail = true)
    }

    private fun assertLatestBodyVisibleBeforeOlderRead(unansweredTail: Boolean) {
        val (_, second) = prepareConversations()
        repeat(6) { seedOlderHistory(second, it) }
        seedToolHistory(second)
        if (unansweredTail) fixture.database.writableDatabase.insertOrThrow("messages", null,
            android.content.ContentValues().apply {
                put("id", "unanswered-user"); put("conversation_id", second.id.value)
                put("run_id", "unanswered-run"); put("role", Message.USER_ROLE)
                put("blocks", """[{"type":"text","item":"q","text":"unanswered tail"}]""")
                put("status", RunStatus.COMPLETED.name); put("protocol", "[]"); put("history_segments", "[]")
            })
        val original = fixture.database.messages(second.id)
        val firstRows = if (unansweredTail) 13 else 12
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val reader = activity.paneDisplayWindowReader
        val onMain = AtomicBoolean()
        mainThread { activity.paneDisplayWindowReader = { id ->
            onMain.set(Looper.myLooper() == Looper.getMainLooper())
            entered.countDown()
            check(release.await(60, TimeUnit.SECONDS))
            reader(id)
        } }
        try {
            click(second)
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            assertSelected(second, "draft-1")
            var scroll = 0L
            var keys = emptyList<String>()
            mainThread {
                assertEquals(firstRows, displayWindow()!!.rows.size)
                assertEquals(2, displayWindow()!!.deferredRows)
                assertEquals("prepared history body", chatState().turns.filterIsInstance<ChatTurnUi.Assistant>().last().finalText)
                assertEquals("older answer", chatState().turns.filterIsInstance<ChatTurnUi.Assistant>().dropLast(1).last().finalText)
                keys = chatState().turns.map { it.listKey }
                scroll = chatState().scrollRequest!!.serial
                MainActivity::class.java.getDeclaredMethod("dismissSidebar").apply { isAccessible = true }.invoke(activity)
            }
            ui.onNodeWithText("prepared history body", useUnmergedTree = true).assertIsDisplayed()
            if (unansweredTail) ui.onNodeWithText("unanswered tail", useUnmergedTree = true).assertIsDisplayed()
            mainThread { assertNotNull(displayWindow()); assertEquals(scroll, chatState().scrollRequest!!.serial) }
            assertFalse(onMain.get())
            release.countDown()
            awaitControl("full same-owner authority after staged display") { displayWindow() == null }
            mainThread {
                assertEquals(firstRows + 2, chatState().turns.size)
                assertEquals(keys, chatState().turns.takeLast(firstRows).map { it.listKey })
                assertEquals(scroll, chatState().scrollRequest!!.serial)
                assertEquals("draft-1", hostValue("getDraft"))
            }
            assertEquals(original, fixture.database.messages(second.id))
            assertEquals(0, fixture.opens.get())
        } finally { release.countDown(); mainThread { activity.paneDisplayWindowReader = reader } }
    }

    fun testEqualExpansionKeepsMountedToolPresentations() {
        val (_, second) = prepareConversations()
        repeat(6) { seedOlderHistory(second, it) }
        seedToolHistory(second)
        val reader = activity.paneDisplayWindowReader
        val preparer = activity.panePresentationPreparer
        val reread = java.util.concurrent.atomic.AtomicReference<app.daiyu.android.storage.MessageDisplayWindow>()
        val builds = java.util.concurrent.atomic.AtomicInteger()
        val builtOnMain = AtomicBoolean()
        mainThread {
            activity.paneDisplayWindowReader = { id ->
                // Simulate a byte-limited second read: equal rows, independently decoded blocks.
                val full = reader(id)
                full.copy(rows = full.rows.takeLast(12), deferredRows = 2).also { reread.set(it) }
            }
            activity.panePresentationPreparer = { id, snapshot, checkActive ->
                val cache = ToolPresentationCache({ name, args, result ->
                    if (Looper.myLooper() == Looper.getMainLooper()) builtOnMain.set(true)
                    builds.incrementAndGet()
                    ToolCardPresentations.present(name, args, result)
                }, maxEntries = 1)
                prepareHistoryPresentations(id, emptyList(), snapshot.display, cache, checkActive)
            }
        }
        try {
            click(second)
            assertSelected(second, "draft-1")
            awaitControl("equal expansion drained") { pendingSelection() == null }
            mainThread {
                val mounted = checkNotNull(displayWindow())
                val decoded = checkNotNull(reread.get())
                assertEquals(mounted, decoded)
                assertNotSame(mounted.rows.last().second.blocks.first(), decoded.rows.last().second.blocks.first())
                assertEquals("prepared history body", chatState().turns.filterIsInstance<ChatTurnUi.Assistant>().last().finalText)
                assertFalse(builtOnMain.get())
                assertEquals(4, builds.get())
                MainActivity::class.java.getDeclaredMethod("dismissSidebar").apply { isAccessible = true }.invoke(activity)
            }
            awaitControl("authority after equal expansion") { displayWindow() == null }
            mainThread { assertEquals(14, chatState().turns.size) }
        } finally {
            mainThread {
                activity.paneDisplayWindowReader = reader
                activity.panePresentationPreparer = preparer
            }
        }
    }

    fun testCancelledOlderPreparationCannotReplaceNewSelection() {
        val (_, second, third) = prepareConversations()
        repeat(6) { seedOlderHistory(second, it) }
        seedToolHistory(second)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val preparer = activity.panePresentationPreparer
        mainThread { activity.panePresentationPreparer = { id, snapshot, checkActive ->
            val prepared = preparer(id, snapshot, checkActive)
            if (id == second.id.value && snapshot.display?.deferredRows == 0) {
                entered.countDown()
                check(release.await(60, TimeUnit.SECONDS))
            }
            prepared
        } }
        try {
            click(second)
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            assertSelected(second, "draft-1")
            lateinit var oldJob: Job
            mainThread { oldJob = selectionJob(); assertEquals(12, chatState().turns.size) }
            click(third)
            assertSelected(third, "draft-2")
            val cacheField = MainActivity::class.java.getDeclaredField("toolPresentations").apply { isAccessible = true }
            lateinit var accepted: Any
            mainThread { accepted = cacheField.get(activity) }
            release.countDown()
            awaitControl("cancelled older preparation drained") { oldJob.isCompleted }
            assertSelected(third, "draft-2")
            mainThread {
                assertSame(accepted, cacheField.get(activity))
                assertEquals(third.id.value, chatState().conversationKey)
                assertTrue(chatState().turns.isEmpty())
            }
        } finally { release.countDown(); mainThread { activity.panePresentationPreparer = preparer } }
    }

    fun testArchiveFailureStillExpandsRecentMessagesBeforeDrawerCloses() {
        val (_, second) = prepareConversations()
        repeat(6) { seedOlderHistory(second, it) }
        val original = seedToolHistory(second)
        val reader = activity.paneHistoryIndexReader
        mainThread { activity.paneHistoryIndexReader = { _, _, _, _ -> error("archive unavailable") } }
        try {
            click(second)
            awaitControl("recent messages visible without prepared index") {
                pendingSelection() == null && chatState().conversationKey == second.id.value &&
                    displayWindow()?.rows?.size == 14
            }
            mainThread {
                assertEquals(14, chatState().turns.size)
                assertEquals("draft-1", hostValue("getDraft"))
            }
            assertEquals(original, fixture.database.messages(second.id))
            assertEquals(0, fixture.opens.get())
        } finally { mainThread { activity.paneHistoryIndexReader = reader } }
    }

    fun testFailedOlderReadKeepsLatestBodyAndHydratesFullTailAfterClose() {
        val (_, second) = prepareConversations()
        repeat(6) { seedOlderHistory(second, it) }
        val original = seedToolHistory(second)
        val reader = activity.paneDisplayWindowReader
        mainThread { activity.paneDisplayWindowReader = { error("older display unavailable") } }
        try {
            click(second)
            assertSelected(second, "draft-1")
            awaitControl("failed expansion released its request") {
                MainActivity::class.java.getDeclaredField("paneSelectionRequest").apply { isAccessible = true }.get(activity) == null
            }
            mainThread {
                assertEquals(2, displayWindow()!!.deferredRows)
                assertEquals("prepared history body", chatState().turns.filterIsInstance<ChatTurnUi.Assistant>().last().finalText)
                hostValue("onDrawerDismissed")
            }
            awaitControl("fallback authority includes deferred rows") { displayWindow() == null }
            mainThread { assertEquals(14, chatState().turns.size); assertEquals("draft-1", hostValue("getDraft")) }
            assertEquals(original, fixture.database.messages(second.id))
            assertEquals(0, fixture.opens.get())
        } finally { mainThread { activity.paneDisplayWindowReader = reader } }
    }

    fun testWholePageKeepsCommittedVisitUntilLatestCandidateIsReady() {
        val conversations = prepareConversations()
        val (first, second, third) = conversations
        mainThread {
            conversations.forEachIndexed { index, conversation ->
                val user = Message(MessageId("atomic-user-$index"), conversation.id, RunId("atomic-run-$index"),
                    Message.USER_ROLE, listOf(MessageBlock.Text("q", "atomic question $index")), RunStatus.COMPLETED)
                val answer = user.copy(id = MessageId("atomic-answer-$index"), role = Message.ASSISTANT_ROLE,
                    status = RunStatus.RUNNING, blocks = listOf(MessageBlock.Text("a",
                        "# Atomic page $index\n\nDistinct formatted body.\n\n| left | right |\n|---|---|\n| $index | ready |")))
                fixture.database.send(user, answer)
                fixture.database.save(answer.copy(status = RunStatus.COMPLETED))
                fixture.database.draft(conversation.id, "draft-$index")
            }
            activity.select(first)
        }
        val blocked = androidx.compose.runtime.mutableStateMapOf(second.id.value to true)
        data class Draw(val owner: Any?, val root: Any, val visit: Any)
        val draws = java.util.concurrent.CopyOnWriteArrayList<Draw>()
        val disposed = java.util.concurrent.CopyOnWriteArrayList<Any>()
        val placed = java.util.concurrent.CopyOnWriteArrayList<Pair<Any?, androidx.compose.ui.unit.IntSize>>()
        val ready = CountDownLatch(1)
        val previous = ChatPageHostProbe.observer
        mainThread {
            ChatPageHostProbe.observer = ChatPageHostProbe.Observer(
                allowReady = { owner ->
                    if (owner == second.id.value) ready.countDown()
                    blocked[owner] != true
                },
                onDraw = { owner, root, visit -> draws += Draw(owner, root, visit) },
                onPlaced = { owner, size -> placed += owner to size },
                onDisposed = { disposed += it },
            )
        }
        fun sample(owner: String): Draw {
            val before = draws.size
            mainThread { ChatPageHostProbe.drawEpoch++; activity.window.decorView.invalidate() }
            ui.waitUntil(5_000) { draws.size > before }
            val frames = draws.drop(before)
            assertTrue(frames.isNotEmpty())
            frames.forEach { assertEquals(owner, it.owner) }
            return frames.last()
        }
        try {
            val initial = sample(first.id.value)
            click(second)
            assertSelected(second, "draft-1")
            ui.waitUntil(10_000) { ready.count == 0L }
            repeat(4) {
                val kept = sample(first.id.value)
                assertSame(initial.root, kept.root)
                assertSame(initial.visit, kept.visit)
                assertFalse(initial.visit in disposed)
            }
            assertTrue(placed.any { it.first == second.id.value && it.second.width > 0 && it.second.height > 0 })
            click(third)
            assertSelected(third, "draft-2")
            ui.waitUntil(10_000) { draws.any { it.owner == third.id.value } }
            val latest = sample(third.id.value)
            assertSame(initial.root, latest.root)
            assertNotSame(initial.visit, latest.visit)
            mainThread { blocked.clear() }
            repeat(4) { assertSame(latest.visit, sample(third.id.value).visit) }
            assertTrue(draws.none { it.owner == second.id.value })
            awaitControl("old whole-page visit disposed after replacement") { initial.visit in disposed }
            assertEquals(0, fixture.opens.get())
        } finally {
            mainThread { blocked.clear(); ChatPageHostProbe.observer = previous }
        }
    }

    fun testFirstDisplayWaitsForSameSourceToolReceiptBaselineWithoutInventingRunning() {
        val (first, second) = prepareConversations()
        seedToolHistory(second)
        val read = activity.toolReceiptReader
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val onMain = AtomicBoolean()
        mainThread {
            activity.toolReceiptReader = { rows, display ->
                if (app.daiyu.android.ui.RetainedToolOutcomes.sources(rows, display).any { it.conversation == second.id.value }) {
                    if (Looper.myLooper() == Looper.getMainLooper()) onMain.set(true)
                    entered.countDown()
                    check(release.await(60, TimeUnit.SECONDS))
                }
                read(rows, display)
            }
        }
        try {
            click(second)
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            mainThread { assertEquals(first.id, selectedConversation()?.id) }
            release.countDown()
            assertSelected(second, "draft-1")
            mainThread {
                val steps = chatState().turns.filterIsInstance<ChatTurnUi.Assistant>()
                    .flatMap { it.workProcess?.segments.orEmpty() }.flatMap { it.steps }
                assertEquals(4, steps.size)
                assertTrue(steps.none { it.activity == ToolActivityUi.RUNNING || it.state == WorkStepState.PENDING })
                // Arbitrary result JSON isn't evidence that a tool succeeded.
                assertTrue(steps.all { it.state == WorkStepState.UNKNOWN })
            }
            assertFalse(onMain.get())
        } finally { release.countDown(); mainThread { activity.toolReceiptReader = read } }
    }

}
