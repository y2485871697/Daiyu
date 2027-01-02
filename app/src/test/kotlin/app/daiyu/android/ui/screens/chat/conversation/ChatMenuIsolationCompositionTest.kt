package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import app.daiyu.android.domain.ConversationId
import app.daiyu.android.domain.Message
import app.daiyu.android.storage.ChatHistoryIndex
import app.daiyu.android.ui.media.ChatMediaPreviewHost
import app.daiyu.android.ui.media.LocalOpenChatMediaPreview
import app.daiyu.android.ui.navigation.LocalPageContentActive
import app.daiyu.android.ui.navigation.LocalPageInputOwned
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composition
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.snapshots.SnapshotStateObserver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import top.yukonga.miuix.kmp.blur.LayerBackdrop

/** 在主机 Compose 运行时检查菜单重组隔离。 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [30])
class ChatMenuIsolationCompositionTest {
    @Test fun completionWriteNeverBlocksCallerAndSharesOnlyTheExactToken() = runBlocking {
        val writes = CompletionReadWrites()
        val old = app.daiyu.android.storage.ConversationCompletionMarkers.Receipt("conversation", "message", "run", "old")
        val caller = Thread.currentThread()
        val entered = kotlinx.coroutines.CompletableDeferred<Thread>()
        val release = java.util.concurrent.CountDownLatch(1)
        val refreshed = mutableListOf<Thread>()
        val failures = mutableListOf<Exception>()
        fun submit(receipt: app.daiyu.android.storage.ConversationCompletionMarkers.Receipt, task: () -> Boolean) =
            writes.submit(this, receipt, task, { refreshed.add(Thread.currentThread()) }, { failures.add(it) })
        val first = submit(old) {
            entered.complete(Thread.currentThread())
            check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
            true
        }
        try {
            assertNotSame(caller, withTimeout(3000) { entered.await() })
            assertSame(first, submit(old.copy()) { error("duplicate") })
            val fresh = submit(old.copy(token = "new")) { false }
            assertNotSame(first, fresh)
            assertFalse(fresh.await())
            assertTrue(refreshed.isEmpty())
        } finally { release.countDown() }
        assertTrue(first.await())
        assertEquals(listOf(caller), refreshed)
        assertFalse(submit(old) { error("failed") }.await())
        assertEquals(1, failures.size)
        assertEquals(1, refreshed.size)
        assertTrue(submit(old) { true }.await())
        assertEquals(2, refreshed.size)
    }

    private class NoNodes : AbstractApplier<Unit>(Unit) {
        override fun insertBottomUp(index: Int, instance: Unit) = Unit
        override fun insertTopDown(index: Int, instance: Unit) = Unit
        override fun move(from: Int, to: Int, count: Int) = Unit
        override fun remove(index: Int, count: Int) = Unit
        override fun onClear() = Unit
    }

    private class Host(scope: CoroutineScope) {
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(scope.coroutineContext + clock)
        val runner = scope.launch(clock, start = CoroutineStart.UNDISPATCHED) {
            recomposer.runRecomposeAndApplyChanges()
        }
        val composition = Composition(NoNodes(), recomposer)

        suspend fun settle() = withTimeout(5_000) {
            Snapshot.sendApplyNotifications()
            do {
                yield()
                if (clock.hasAwaiters) clock.sendFrame(System.nanoTime())
                yield()
            } while (recomposer.hasPendingWork || clock.hasAwaiters)
        }

        suspend fun close() {
            composition.dispose()
            recomposer.close()
            runner.cancelAndJoin()
        }
    }

    @Test fun absentCallDoesNotRebindEditorButLiveCallUsesOnlyItsOwnActions() = runBlocking {
        val host = Host(this)
        val revision = mutableStateOf(0)
        val active = mutableStateOf(true)
        val ui = mutableStateOf<DoubaoCallUi?>(null)
        val invoked = mutableListOf<Int>()
        var bindings = 0
        var shown = -1
        lateinit var applied: DoubaoCallActions
        try {
            host.composition.setContent {
                val version = revision.value
                // Force different function identities on the JVM as well as on Android.
                val supplied = DoubaoCallActions(onMinimize = { invoked.add(version) })
                val actions = chatCallActions(active.value, ui.value, supplied)
                val editor: @Composable () -> Unit = remember(actions) {
                    { SideEffect { bindings++; applied = actions } }
                }
                SideEffect { shown = version }
                rememberChatSlot(editor)()
            }
            host.settle()
            val idle = applied
            revision.value = 1
            host.settle()
            assertEquals(1, shown)
            assertEquals(1, bindings)
            assertSame(idle, applied)
            applied.onMinimize()
            assertTrue(invoked.isEmpty())
            ui.value = DoubaoCallUi(sessionKey = 1L, conversationKey = "first", startedAtMillis = 0L)
            host.settle()
            val first = applied
            first.onMinimize()
            active.value = false
            revision.value = 2
            host.settle()
            assertSame(idle, applied)
            applied.onMinimize()
            active.value = true
            ui.value = DoubaoCallUi(sessionKey = 2L, conversationKey = "second", startedAtMillis = 1L)
            host.settle()
            applied.onMinimize()
            first.onMinimize()
            assertEquals(listOf(1, 2, 1), invoked)
            assertEquals(4, bindings)
        } finally { host.close() }
    }

    @Test fun chatSlotsRetainTheirIdentityAndUpdateOnlyTheirOwnReader() = runBlocking {
        val host = Host(this)
        val executions = IntArray(3)
        val seen = IntArray(3)
        fun content(index: Int, version: Int): @Composable () -> Unit = {
            SideEffect { executions[index]++; seen[index] = version }
        }
        val header = mutableStateOf(content(0, 1))
        val editor = mutableStateOf(content(1, 1))
        val attachments = mutableStateOf(content(2, 1))
        val slots = arrayOfNulls<Any>(3)
        var messages = 0
        val publication = mutableStateOf(0)
        try {
            host.composition.setContent {
                val revision = publication.value
                val h = rememberChatSlot(header.value)
                val e = rememberChatSlot(editor.value)
                val a = rememberChatSlot(attachments.value)
                SideEffect {
                    slots[0] = h; slots[1] = e; slots[2] = a
                    messages = revision
                }
                h(); e(); a()
            }
            host.settle()
            val initial = slots.copyOf()
            assertArrayEquals(intArrayOf(1, 1, 1), executions)
            publication.value = 1
            host.settle()
            assertEquals(1, messages)
            assertArrayEquals(intArrayOf(1, 1, 1), executions)
            attachments.value = content(2, 4)
            host.settle()
            assertArrayEquals(intArrayOf(1, 1, 4), seen)
            assertArrayEquals(intArrayOf(1, 1, 2), executions)
            editor.value = content(1, 3)
            header.value = content(0, 2)
            host.settle()
            assertArrayEquals(intArrayOf(2, 3, 4), seen)
            assertArrayEquals(intArrayOf(2, 2, 2), executions)
            for (index in slots.indices) assertSame(initial[index], slots[index])
        } finally { host.close() }
    }

    @Test fun barBindingsSeparateMessageFlagsHeaderDraftAndAttachmentPublications() = runBlocking {
        val host = Host(this)
        val page = mutableStateOf(ChatScreenState("first", conversationKey = "chat"))
        val revision = mutableStateOf(0)
        val editing = mutableStateOf<String?>(null)
        val attachment = mutableStateOf(1)
        val commits = IntArray(3)
        val slots = arrayOfNulls<Any>(3)
        val calls = mutableListOf<String>()
        val playback = ReplyPlayback(ReplyPresentationControl("reply", true), false)
        val idle = chatCallActions(true, null, DoubaoCallActions())
        lateinit var header: ChatHeaderBinding
        lateinit var editor: ChatEditorBinding
        lateinit var pageActions: ChatScreenActions
        var shownAttachment = 0
        fun panel(version: Int): @Composable () -> Unit = {
            SideEffect { commits[2]++; shownAttachment = version }
        }
        val showHeader: @Composable (ChatHeaderBinding, LayerBackdrop?) -> Unit = { value, _ ->
            SideEffect { commits[0]++; header = value }
        }
        val showEditor: @Composable (ChatEditorBinding, LayerBackdrop?) -> Unit = { value, _ ->
            SideEffect { commits[1]++; editor = value }
            value.attachmentSlot()
        }
        try {
            host.composition.setContent {
                val model = page.value
                val version = revision.value
                val raw = ChatScreenActions(
                    messageActionsEnabled = version == 0, replyAdmissionRevision = version.toLong(),
                    workflowClosingKeys = setOf("reply:$version"), editingMessageKey = editing.value,
                    onOpenSidebar = { calls.add("sidebar:$version") }, onSend = { calls.add("send:$it:$version") },
                    onMenuAction = { calls.add("menu:$version") }, onCopy = { calls.add("copy:$version") },
                )
                val actions = rememberRetainedPageActions(true, model.conversationKey, 1L, raw)
                val top = chatHeaderBinding(model, actions.headerWrites(), null, menuAvailable = true)
                val panelVersion = attachment.value
                val attachmentSlot = rememberChatSlot(remember(panelVersion) { panel(panelVersion) })
                val bottom = ChatEditorBinding(
                    composer = model.composer, editingMessageKey = actions.editingMessageKey,
                    writes = rememberChatEditorControls(actions.editorWrites(), model.composer.phase, playback),
                    balance = model.balanceState, assistant = null, floatingPanel = null, mediaLayer = null,
                    callUi = null, callMotion = null, callEntryMotion = null, callInProgress = false,
                    presentationActive = true, onMinimize = idle.onMinimize, submittedEdit = false, imageLoader = null,
                    quoteLookup = rememberChatQuoteLookup(model.turns, model.indexedHistory), attachmentSlot = attachmentSlot,
                )
                val h = rememberChatBarSlot(top, showHeader)
                val e = rememberChatBarSlot(bottom, showEditor)
                SideEffect { slots[0] = h; slots[1] = e; slots[2] = attachmentSlot; pageActions = actions }
                h(null); e(null)
            }
            host.settle()
            val initial = slots.copyOf()
            val originalPage = pageActions
            val h = header.writes.asActions()
            val e = editor.writes.asActions(editor.editingMessageKey)
            revision.value++
            page.value = page.value.copy(turns = listOf(ChatTurnUi.Assistant("reply", finalText = "new")))
            host.settle()
            assertNotSame(originalPage, pageActions)
            assertFalse(pageActions.messageActionsEnabled)
            assertArrayEquals(intArrayOf(1, 1, 1), commits)
            h.onOpenSidebar(); e.onSend("draft"); h.onMenuAction(ChatMenuAction.COLLABORATION)
            e.onMenuAction(ChatMenuAction.COLLABORATION); h.onSend("blocked"); e.onOpenSidebar()
            h.onCopy("blocked"); e.onCopy("blocked"); pageActions.onCopy("reply")
            assertEquals(listOf("sidebar:1", "send:draft:1", "menu:1", "menu:1", "copy:1"), calls)
            attachment.value++
            host.settle()
            assertEquals(2, shownAttachment)
            assertArrayEquals(intArrayOf(1, 1, 2), commits)
            page.value = page.value.copy(title = "second", progressText = "working", automaticCompressionPending = true)
            host.settle()
            assertEquals("second", header.title)
            assertEquals("working", header.progressText)
            assertTrue(header.automaticCompressionPending)
            assertArrayEquals(intArrayOf(2, 1, 2), commits)
            page.value = page.value.copy(composer = ComposerUi(text = "draft"))
            host.settle()
            assertEquals("draft", editor.composer.text)
            assertArrayEquals(intArrayOf(2, 2, 2), commits)
            editing.value = "edit"
            host.settle()
            assertEquals("edit", editor.editingMessageKey)
            assertArrayEquals(intArrayOf(2, 3, 2), commits)
            for (index in slots.indices) assertSame(initial[index], slots[index])
        } finally { host.close() }
    }

    @Test fun rowRelayFollowsCurrentReceiptsWithoutBindingEitherBarOrTheNextVisit() = runBlocking {
        val host = Host(this)
        val version = mutableStateOf(0)
        val generation = mutableStateOf(1L)
        val calls = mutableListOf<String>()
        lateinit var page: ChatScreenActions
        lateinit var rows: ChatScreenActions
        try {
            host.composition.setContent {
                val n = version.value
                val visit = "${generation.value}:$n"
                val supplied = ChatScreenActions(
                    onSend = { calls.add("send:$visit") }, onMore = { calls.add("more:$visit") },
                    onProjectedDraftEdit = if (n == 0) null else { _, _, _, _ -> true },
                    onCopy = { calls.add("copy:$visit") },
                    onVisibleCompleted = CompletionReadAction { calls.add("visible:$visit") },
                    onVisibleToolCard = { _, _ -> n != 0 },
                )
                val bars = rememberRetainedPageActions(true, "chat", generation.value, supplied)
                androidx.compose.runtime.key(generation.value) {
                    val bound = rememberStableChatActions(bars, rowsOnly = true)
                    SideEffect { page = bars; rows = bound }
                }
            }
            host.settle()
            val initial = rows
            assertFalse(initial.onVisibleToolCard("row", "call"))
            version.value = 1
            host.settle()
            assertSame(initial, rows)
            assertTrue(initial.onVisibleToolCard("row", "call"))
            assertNull(rows.onProjectedDraftEdit)
            rows.onMore(); rows.onSend("ignored")
            assertTrue(calls.isEmpty())
            page.onMore(); page.onSend("send")
            assertTrue(checkNotNull(page.onProjectedDraftEdit)("a", "b", 0, 1))
            initial.onVisibleCompleted(setOf("row"))
            generation.value = 2L
            host.settle()
            assertNotSame(initial, rows)
            initial.onCopy("row"); rows.onCopy("row")
            assertEquals(listOf("more:1:1", "send:1:1", "visible:1:1", "copy:1:1", "copy:2:1"), calls)
        } finally { host.close() }
    }

    @Test fun barWritesKeepVisitAndPressedPlaybackButFollowLiveCallbacksAndDraftCapability() = runBlocking {
        val host = Host(this)
        val generation = mutableStateOf(1L)
        val version = mutableStateOf(0)
        val active = mutableStateOf(true)
        val first = ReplyPresentationControl("first", true)
        val second = ReplyPresentationControl("second", true)
        val control = mutableStateOf(first)
        val phase = mutableStateOf(ComposerPhase.IDLE)
        val calls = mutableListOf<String>()
        lateinit var header: ChatScreenActions
        lateinit var editor: ChatScreenActions
        try {
            host.composition.setContent {
                val visit = "${generation.value}:${version.value}"
                val raw = ChatScreenActions(
                    onMore = { calls.add("more:$visit") }, onPrimaryTap = { calls.add("tap:$visit") },
                    onPrimaryLongPress = { calls.add("stop:$visit") }, onControlRelease = { calls.add("up:$visit") },
                    onEditQueuedSupplement = { calls.add("edit:$it:$visit"); true },
                    onProjectedDraftEdit = if (version.value == 0) null else { _, text, _, _ ->
                        calls.add("draft:$text:$visit"); true
                    },
                )
                val actions = rememberRetainedPageActions(active.value, "chat", generation.value, raw)
                val writes = rememberChatEditorControls(actions.editorWrites(), phase.value, ReplyPlayback(control.value, false))
                SideEffect {
                    header = actions.headerWrites().asActions()
                    editor = writes.asActions(actions.editingMessageKey)
                }
            }
            host.settle()
            val pressed = editor
            val oldHeader = header
            assertNull(pressed.onProjectedDraftEdit)
            control.value = second; phase.value = ComposerPhase.RUNNING; version.value++
            host.settle()
            pressed.onPrimaryTap()
            assertTrue(first.pauseRequested)
            assertFalse(second.pauseRequested)
            pressed.onPrimaryLongPress()
            assertTrue(first.stopped)
            assertFalse(second.stopped)
            assertTrue(editor.onProjectedDraftEdit!!.invoke("", "x", 1, 1))
            val live = editor
            generation.value++; version.value++
            host.settle()
            oldHeader.onMore(); pressed.onControlRelease(); live.onPrimaryTap(); live.onPrimaryLongPress()
            assertTrue(live.onEditQueuedSupplement("q"))
            header.onMore(); editor.onPrimaryTap()
            active.value = false
            host.settle()
            header.onMore(); editor.onPrimaryTap(); editor.onControlRelease()
            assertNull(editor.onProjectedDraftEdit)
            assertEquals(listOf("draft:x:1:1", "more:1:1", "up:1:1", "tap:1:1", "stop:1:1", "edit:q:1:1",
                "more:2:2", "tap:2:2"), calls)
        } finally { host.close() }
    }

    // Like ComposerReferenceChips, read the lookup in a restartable child, not
    // while constructing its parent. The editor has no dependency on the result.
    @Composable
    private fun QuoteChipReader(locator: String, read: (String) -> MessageImageUi?, record: (MessageImageUi?) -> Unit) {
        val value = read(locator)
        SideEffect { record(value) }
    }

    @Test fun quoteChipAloneReadsEvenAnEqualReplacementPublication() = runBlocking {
        val host = Host(this)
        val owner = app.daiyu.android.domain.MessageImageOwner("conversation", "reply")
        val image = MessageImageUi(owner, app.daiyu.android.domain.MessageImageReference(owner,
            "00000000-0000-0000-0000-000000000001", "image/png", 1, "a".repeat(64), 1, 1))
        fun row(value: MessageImageUi) = ChatTurnUi.User("reply", "", content = listOf(MessageContentUi.Image(value)))
        val locator = row(image).messageQuoteLocator()
        val rows = mutableStateOf<List<ChatTurnUi>>(listOf(row(image)), androidx.compose.runtime.referentialEqualityPolicy())
        val archive = mutableStateOf<IndexedChatHistory?>(null)
        val seen = mutableListOf<MessageImageUi?>()
        val readers = mutableListOf<Any>()
        val slots = mutableListOf<Any>()
        var editorCommits = 0
        // Keep the renderer fixed while varying only the data. Capturing a mutable
        // counter in a fresh renderer also tests a change of editor content.
        val record: (MessageImageUi?) -> Unit = { seen.add(it) }
        val showEditor: @Composable ((String) -> MessageImageUi?, LayerBackdrop?) -> Unit = { read, _ ->
            SideEffect { editorCommits++ }
            QuoteChipReader(locator, read, record)
        }
        try {
            host.composition.setContent {
                val lookup = rememberChatQuoteLookup(rows.value, archive.value)
                val editor = rememberChatBarSlot(lookup, showEditor)
                SideEffect { readers.add(lookup); slots.add(editor) }
                editor(null)
            }
            host.settle()
            val replacement = image.copy()
            rows.value = listOf(row(replacement))
            host.settle()
            assertSame(image, seen.first())
            assertSame(replacement, seen.last())
            rows.value = emptyList()
            host.settle()
            assertNull(seen.last())
            assertEquals(3, seen.size)
            assertEquals(1, editorCommits)
            // The same locator can move to the archive, back to the live window,
            // and out of both. No archive subscription when the live row wins.
            val archived = image.copy()
            val index = ChatHistoryIndex(ConversationId("conversation"), listOf(
                ChatHistoryIndex.Row(1L, "reply", "run", Message.USER_ROLE, 1L, emptyList(), "reply")))
            archive.value = IndexedChatHistory.prepare(index, 1, {}, load = {
                IndexedChatHistory.Content(listOf(row(archived)), emptyList(), emptyMap(), emptyList(), 1L)
            }, detail = { _, _ -> null })
            host.settle()
            assertSame(archived, seen.last())
            rows.value = listOf(row(image))
            host.settle()
            assertSame(image, seen.last())
            archive.value = null
            host.settle()
            assertEquals(5, seen.size)
            rows.value = emptyList()
            host.settle()
            assertNull(seen.last())
            assertEquals(6, seen.size)
            assertEquals(7, readers.size)
            readers.forEach { assertSame(readers.first(), it) }
            slots.forEach { assertSame(slots.first(), it) }
            assertEquals(1, editorCommits)
        } finally { host.close() }
    }

    @Composable
    private fun SectionCommit(replies: SectionReplies, binding: Any, record: (String, Any) -> Unit) {
        SideEffect { record(replies.section.finalText, binding) }
    }

    // Do not read the changing predicate in the scope that publishes it. A Boolean-
    // returning composable has no restart scope of its own. Exercise the real consumer
    // relationship, including the case where only the tool reader restarts.
    @Composable
    private fun ToolReader(bindings: ReplySectionBindings, step: WorkStepUi, record: (Boolean) -> Unit) {
        val admitted = bindings.dedicatedTool(step)
        bindings.toolContent(step)
        SideEffect { record(admitted) }
    }

    @Test fun navigationActionHandoffIsolatesSevenSectionsButUpdatesTheRealFooterAndToolReaders() = runBlocking {
        val host = Host(this)
        val version = mutableStateOf(0)
        val sections = List(7) { ChatTurnUi.Assistant("s$it", finalText = "text$it") }
        val owners = List(3) { ChatTurnUi.Assistant("r$it") }
        val step = WorkStepUi("call", "tool", "result")
        var wide = 0
        var narrow = 0
        val record: (String, Any) -> Unit = { _, input ->
            if (input is ChatScreenActions) wide++ else narrow++
        }
        val clicks = mutableListOf<Int>()
        val advances = mutableListOf<Int>()
        var footer: ChatScreenActions? = null
        var live: ReplySectionBindings? = null
        var toolVersion = -1
        var dedicated = false
        try {
            host.composition.setContent {
                val n = version.value
                val active = n % 2 == 0
                val raw = ChatScreenActions(onCopy = { clicks.add(n) }, onVisibleTextAdvance = { advances.add(n) })
                val actions = rememberRetainedPageActions(active, "chat", 1L, raw)
                val stable = rememberStableChatActions(actions, rowsOnly = true)
                for (index in sections.indices) {
                    val reply = SectionReplies(sections[index], owners[index % owners.size])
                    val bindings = rememberReplySectionBindings(reply, stable,
                        onVisibleAdvance = { stable.onVisibleTextAdvance("s$index") },
                        dedicatedTool = { active }, toolContent = { SideEffect { toolVersion = n } })
                    // Same runtime, same snapshots and restart boundary. Only vary the action input.
                    SectionCommit(reply, stable, record)
                    SectionCommit(reply, bindings, record)
                    if (index == 0) {
                        ReplyActionSlot(bindings) { current -> SideEffect { footer = current } }
                        ToolReader(bindings, step) { dedicated = it }
                        SideEffect { live = bindings }
                    }
                }
            }
            host.settle()
            val first = checkNotNull(live)
            for (n in 0..24) {
                version.value = n
                host.settle()
                assertSame(first, live)
                assertEquals(n, toolVersion)
                assertEquals(n % 2 == 0, dedicated)
                val current = checkNotNull(footer)
                assertEquals(n % 2 != 0, current.messageActionsCovered)
                current.onCopy("s0")
                first.onVisibleAdvance()
            }
            assertEquals((0..24 step 2).toList(), clicks)
            assertEquals(clicks, advances)
            assertEquals(7 * 25, wide)
            assertEquals(7, narrow)
        } finally { host.close() }
    }

    @Composable
    private fun ReceiptBody(replies: SectionReplies, actions: ReplySectionBindings,
        callbacks: State<ReplyReceiptCallbacks>, record: (String, Any) -> Unit) {
        SideEffect { record(replies.section.finalText, actions) }
        ReplyReceiptSlot(callbacks, allReady = true, allDisplayed = false, allSettled = true,
            allDrawn = false, allBackgroundSectionsLaidOut = true)
    }

    @Test fun handoffRebindsFiveReceiptsWithoutReenteringUnchangedReplyBodies() = runBlocking {
        val host = Host(this)
        val tick = mutableStateOf(0)
        val rows = List(2) { ChatTurnUi.Assistant("r$it", finalText = "body$it") }
        val publication = mutableStateOf(rows, androidx.compose.runtime.referentialEqualityPolicy())
        var before = 0
        val after = mutableListOf<String>()
        val reports = mutableListOf<String>()
        val record: (String, Any) -> Unit = { text, key -> if (key is ReplyReceiptCallbacks) before++ else after.add(text) }
        try {
            host.composition.setContent {
                val frame = tick.value
                val actions = rememberStableChatActions(ChatScreenActions(messageActionsCovered = frame % 3 == 1))
                for (turn in publication.value) {
                    val input = SectionReplies(turn, turn)
                    val bindings = rememberReplySectionBindings(input, actions, {}, { false }, {})
                    val output = ReplyReceiptCallbacks({ reports.add("$frame:${turn.id}:ready:$it") },
                        { reports.add("$frame:${turn.id}:display:$it") }, { reports.add("$frame:${turn.id}:settled:$it") },
                        { reports.add("$frame:${turn.id}:draw:$it") }, { reports.add("$frame:${turn.id}:layout:$it") })
                    SectionCommit(input, output, record)
                    ReceiptBody(input, bindings, rememberUpdatedState(output), record)
                }
            }
            for (frame in 0..24) {
                tick.value = frame
                host.settle()
                assertEquals((frame + 1) * 10, reports.size)
                for (turn in rows) {
                    val prefix = "$frame:${turn.id}:"
                    assertEquals(listOf("ready:true", "display:false", "settled:true", "draw:false", "layout:true"),
                        reports.filter { it.startsWith(prefix) }.map { it.removePrefix(prefix) })
                }
            }
            assertEquals(50, before)
            assertEquals(listOf("body0", "body1"), after)
            publication.value = listOf(rows.first(), rows.last().copy(finalText = "live"))
            host.settle()
            assertEquals(listOf("body0", "body1", "live"), after)
            reports.clear()
            publication.value = emptyList(); host.settle()
            assertEquals(10, reports.size)
            assertTrue(reports.all { it.startsWith("24:") && it.endsWith(":false") })
        } finally { host.close() }
    }

    @Test fun sameWorkflowPublicationDoesNotRecompareAnEqualToolTreeOnEachBind() = runBlocking {
        val host = Host(this)
        val tick = mutableStateOf(0)
        var oldChecks = 0
        var newChecks = 0
        fun snapshot(legacy: Boolean, body: String, detail: String): ChatTurnUi.Assistant {
            val part = WorkSegmentUi(steps = listOf(WorkStepUi("call", "tool", detail)))
            val segments = object : AbstractList<WorkSegmentUi>() {
                override val size = 64
                override fun get(index: Int) = part
                override fun equals(other: Any?): Boolean {
                    if (legacy) oldChecks++ else newChecks++
                    return super.equals(other)
                }
            }
            return ChatTurnUi.Assistant("r", finalText = body, workProcess = WorkProcessUi(segments, "done"))
        }
        val old = mutableStateOf(snapshot(true, "a", "ok"), androidx.compose.runtime.referentialEqualityPolicy())
        val fresh = mutableStateOf(snapshot(false, "a", "ok"), androidx.compose.runtime.referentialEqualityPolicy())
        val baseline = fresh.value.workProcess
        var rendered: AssistantWorkflowContent? = null
        var seen = -1
        try {
            host.composition.setContent {
                val frame = tick.value
                val legacy = old.value
                val ordered = remember(ReplySnapshotKey(legacy)) { legacy.workflowContent() }
                val retained = remember(ordered.work) { ordered.work }
                val current = rememberAssistantWorkflowContent(fresh.value)
                SideEffect { seen = frame; rendered = current; check(retained != null) }
            }
            host.settle()
            old.value = snapshot(true, "b", "ok"); fresh.value = snapshot(false, "b", "ok"); host.settle()
            repeat(24) { tick.value++; host.settle() }
            assertEquals(24, seen)
            assertEquals(25, oldChecks)
            assertEquals(1, newChecks)
            assertSame(baseline, rendered!!.work)
            assertEquals("b", (rendered!!.body.single() as MessageContentUi.Text).text)
            fresh.value = snapshot(false, "c", "changed"); host.settle()
            assertSame(fresh.value.workProcess, rendered!!.work)
            assertEquals(2, newChecks)
            assertEquals("c", (rendered!!.body.single() as MessageContentUi.Text).text)
            fresh.value = ChatTurnUi.Assistant("r", finalText = "plain"); host.settle()
            assertNull(rendered!!.work)
        } finally { host.close() }
    }

    @Test fun threeIndependentReceiptRevisionsDoNotEvictEachOtherOrAdmitChangedDetails() {
        var checks = 0
        fun row(detail: String): ChatTurnUi.Assistant {
            val segments = object : AbstractList<WorkSegmentUi>() {
                override val size = 32
                override fun get(index: Int) = WorkSegmentUi(steps = listOf(WorkStepUi("call", "tool",
                    if (index == lastIndex) detail else "same")))
                override fun equals(other: Any?): Boolean { checks++; return super.equals(other) }
            }
            return ChatTurnUi.Assistant("r", workProcess = WorkProcessUi(segments, "done"))
        }
        val receipts = ReplyRowReceipt().apply {
            ready = row("old"); revealed = row("old"); resumeSectionsLaidOut = row("old")
        }
        val published = row("old")
        repeat(24) {
            assertTrue(receipts.readyFor(published))
            assertTrue(receipts.laidOutFor(published))
            assertTrue(receipts.revealedFor(published))
        }
        assertEquals(3, checks)
        val changed = row("new")
        repeat(24) {
            assertFalse(receipts.readyFor(changed))
            assertFalse(receipts.laidOutFor(changed))
            assertFalse(receipts.revealedFor(changed))
        }
        assertEquals(6, checks)
        assertTrue(receipts.readyFor(published))
        assertEquals(7, checks)
    }

    @Test fun sectionBindingsKeepTheExactSnapshotsAdmissionClosingAndVisitBoundaries() = runBlocking {
        val host = Host(this)
        val first = ChatTurnUi.Assistant("same", finalText = "old")
        val section = mutableStateOf(first, androidx.compose.runtime.referentialEqualityPolicy())
        val owner = mutableStateOf(first, androidx.compose.runtime.referentialEqualityPolicy())
        val actions = mutableStateOf(ChatScreenActions())
        val commits = mutableListOf<String>()
        val record: (String, Any) -> Unit = { body, _ -> commits.add(body) }
        val events = mutableListOf<String>()
        var live: ReplySectionBindings? = null
        try {
            host.composition.setContent {
                val pair = SectionReplies(section.value, owner.value)
                val current = pair.owner.listKey
                val input = rememberReplySectionBindings(pair, actions.value, { events.add(current) }, { false }, {})
                SectionCommit(pair, input, record)
                SideEffect { live = input }
            }
            host.settle()
            actions.value = ChatScreenActions(messageActionsCovered = true, messageSpeechEnabled = false)
            host.settle()
            assertEquals(listOf("old"), commits)
            section.value = first.copy(finalText = "new"); host.settle()
            owner.value = first.copy(); host.settle()
            assertEquals(listOf("old", "new", "new"), commits)
            actions.value = actions.value.copy(replyAdmissionKeys = setOf(first.listKey)); host.settle()
            assertTrue(first.listKey in checkNotNull(live).replyAdmissionKeys)
            actions.value = actions.value.copy(workflowClosingKeys = setOf(first.listKey)); host.settle()
            assertTrue(first.listKey in checkNotNull(live).workflowClosingKeys)
            assertEquals(5, commits.size)
            val previous = checkNotNull(live)
            owner.value = ChatTurnUi.Assistant("other"); host.settle()
            assertNotSame(previous, live)
            previous.onVisibleAdvance(); checkNotNull(live).onVisibleAdvance()
            assertEquals(listOf(first.listKey, owner.value.listKey), events)
        } finally { host.close() }
    }

    @Test fun reconnectHandoffSharesOneExactCheckAcrossFiveReceiptsButUsesCurrentContent() = runBlocking {
        val host = Host(this)
        var comparisons = 0
        fun prefix(detail: String): ReconnectPart {
            val steps = object : AbstractList<MessageContentUi>() {
                override val size = 256
                override fun get(index: Int) = MessageContentUi.Tool(WorkStepUi("tool:$index", "test",
                    if (index == lastIndex) detail else "common"))
                override fun equals(other: Any?): Boolean { comparisons++; return super.equals(other) }
            }
            val workflow = AssistantWorkflowContent(null, steps, emptyList())
            return ReconnectPart(ChatTurnUi.Assistant("owner", listKey = "prefix"), emptyList(), workflow)
        }
        fun parts(part: ReconnectPart, text: String) = ReconnectParts(listOf(part, ReconnectPart(
            ChatTurnUi.Assistant("owner", listKey = "tail", finalText = text), emptyList(),
            AssistantWorkflowContent(null, emptyList(), emptyList()))), emptySet())
        val original = prefix("old")
        val equal = prefix("old")
        val changed = prefix("new")
        val source = mutableStateOf(parts(original, "a"), androidx.compose.runtime.referentialEqualityPolicy())
        val frame = mutableStateOf(0)
        val receipts = List(5) { androidx.compose.runtime.mutableStateMapOf<String, ReconnectPart>() }
        var rendered = source.value
        var selected = source.value
        var tick = -1
        fun checkAndReport() {
            receipts.forEach { channel ->
                assertTrue(selected.parts.all { channel[it.turn.listKey] == it })
                selected.parts.forEach { channel.recordReconnectReceipt(it, true) }
            }
        }
        try {
            host.composition.setContent {
                val current = source.value
                val keys = rememberReconnectReceiptSources(NavigationInput(current))
                val index = frame.value
                SideEffect { rendered = current; selected = keys; tick = index }
            }
            host.settle()
            receipts.forEach { channel -> selected.parts.forEach { channel.recordReconnectReceipt(it, true) } }
            source.value = parts(equal, "b"); host.settle()
            assertSame(equal, rendered.parts.first())
            assertSame(original, selected.parts.first())
            assertSame(rendered.parts.last(), selected.parts.last())
            receipts.forEach { channel ->
                assertNotEquals(channel["tail"], selected.parts.last())
                channel.recordReconnectReceipt(selected.parts.last(), true)
            }
            repeat(12) { frame.value++; host.settle(); checkAndReport() }
            assertEquals(12, tick)
            assertEquals("compare the fully equal prefix once, not per gate/read/write/frame", 1, comparisons)
            val optimized = comparisons
            repeat(12) {
                receipts.forEach { channel ->
                    assertEquals(channel["prefix"], equal)
                    channel["prefix"] = equal
                }
            }
            assertTrue("same workload without shared sources must traverse at least once per read",
                comparisons - optimized >= 12 * receipts.size)
            println("RECONNECT_NAVIGATION comparison_count old=${comparisons - optimized} shared=$optimized frames=12 gates=5 tools=256")
            source.value = parts(changed, "b"); host.settle()
            assertSame(changed, selected.parts.first())
            receipts.forEach { assertNotEquals(it["prefix"], selected.parts.first()) }
            receipts.first().recordReconnectReceipt(changed, true)
            assertSame(changed, receipts.first()["prefix"])
            assertTrue(receipts.drop(1).all { it["prefix"] === original })
            receipts.first().recordReconnectReceipt(changed, false)
            assertFalse(receipts.first().containsKey("prefix"))
            val cut = app.daiyu.android.timeline.ChatTimelineEntry.Reconnect("cut",
                app.daiyu.android.timeline.TimelineAnchor("c", "r", "a", 0), 1L, "running", 10L,
                "network", 0, "model", app.daiyu.android.timeline.ReconnectPosition(2L))
            val moved = changed.copy(after = listOf(cut))
            source.value = parts(moved, "b"); host.settle()
            assertSame(moved, selected.parts.first())
        } finally { host.close() }
    }

    @Test fun sectionAppendKeepsOnlyEqualCardInputsAndNeverTheOldAnswer() = runBlocking {
        val host = Host(this)
        val step = WorkStepUi("call", "tool", "first")
        val card = WorkProcessUi(listOf(WorkSegmentUi(steps = listOf(step))), "live", running = true)
        val first = AssistantWorkflowContent(card, listOf(MessageContentUi.Tool(step)), emptyList(),
            plainNarration = setOf("n"), pending = listOf(MessageContentUi.Text("p", "first")))
        val source = mutableStateOf(first, androidx.compose.runtime.referentialEqualityPolicy())
        lateinit var rendered: AssistantWorkflowContent
        try {
            host.composition.setContent {
                val section = source.value.withRetainedSteps()
                SideEffect { rendered = section }
            }
            host.settle()
            val appended = first.copy(work = card.copy(segments = listOf(card.segments.single().copy())),
                steps = listOf(MessageContentUi.Tool(step.copy())), plainNarration = mutableSetOf("n"),
                body = listOf(MessageContentUi.Text("p", "first + second")), pending = emptyList())
            source.value = appended
            host.settle()
            assertSame(card, rendered.work)
            assertSame(first.plainNarration, rendered.plainNarration)
            assertSame(first.steps, rendered.steps)
            assertSame(appended.body, rendered.body)
            assertTrue(rendered.pending.isEmpty())
            val stopped = appended.copy(work = card.copy(running = false, summary = "done"), plainNarration = emptySet())
            source.value = stopped
            host.settle()
            assertSame(stopped.work, rendered.work)
            assertSame(stopped.plainNarration, rendered.plainNarration)
            val changed = stopped.copy(work = card.copy(segments = listOf(WorkSegmentUi(steps = listOf(
                step.copy(renderKey = "new occurrence"))))))
            source.value = changed
            host.settle()
            assertSame(changed.work, rendered.work)
        } finally { host.close() }
    }

    @Test fun navigationChecksEqualStepsOnceButAlwaysUsesTheNewBodyAndChangedTools() = runBlocking {
        val host = Host(this)
        var comparisons = 0
        fun steps(detail: String): List<MessageContentUi> = object : AbstractList<MessageContentUi>() {
            override val size = 1
            override fun get(index: Int) = MessageContentUi.Tool(WorkStepUi("id", "tool", detail))
            override fun equals(other: Any?): Boolean { comparisons++; return super.equals(other) }
        }
        val original = AssistantWorkflowContent(null, steps("old"), emptyList())
        val same = original.copy(steps = steps("old"), body = listOf(MessageContentUi.Text("id", "new")))
        val changed = same.copy(steps = steps("new"))
        val source = mutableStateOf(original, androidx.compose.runtime.referentialEqualityPolicy())
        val tick = mutableStateOf(0)
        var rendered = original
        var observed = -1
        try {
            host.composition.setContent {
                val frame = tick.value
                val result = source.value.withRetainedSteps()
                SideEffect { rendered = result; observed = frame }
            }
            host.settle()
            source.value = same
            host.settle()
            assertSame(original.steps, rendered.steps)
            assertSame(same.body, rendered.body)
            assertEquals(1, comparisons)
            repeat(12) { tick.value++; host.settle() }
            assertEquals(12, observed)
            assertEquals(1, comparisons)
            source.value = changed
            host.settle()
            assertSame(changed.steps, rendered.steps)
            assertEquals(2, comparisons)
            source.value = original
            host.settle()
            assertSame(original.steps, rendered.steps)
            assertTrue(rendered.body.isEmpty())
        } finally { host.close() }
    }

    @Test fun migrationKeyPreservesExactEqualityAndNullWithoutSwappingTheLiveTail() = runBlocking {
        val host = Host(this)
        val original = ChatTurnUi.Assistant("same", finalText = "a")
        val source = mutableStateOf<ChatTurnUi.Assistant?>(original, androidx.compose.runtime.referentialEqualityPolicy())
        var key: ChatTurnUi.Assistant? = null
        var live: ChatTurnUi.Assistant? = null
        try {
            host.composition.setContent {
                val tail = source.value
                val current = rememberEqualNavigationInput(NavigationInput(tail))
                SideEffect { key = current; live = tail }
            }
            host.settle()
            source.value = original.copy(); host.settle()
            assertSame(original, key); assertSame(source.value, live)
            source.value = original.copy(finalText = "b"); host.settle()
            assertSame(source.value, key)
            source.value = null; host.settle()
            assertNull(key)
            source.value = original; host.settle()
            assertSame(original, key)
        } finally { host.close() }
    }

    @Test fun coveredPageKeepsContentAcrossRoutesButForwardsOnlyCurrentBackgroundWork() = runBlocking {
        val host = Host(this)
        val route = mutableStateOf("settings")
        val generation = mutableStateOf(1L)
        val owner = mutableStateOf("A")
        val enabled = mutableStateOf(true)
        val revision = mutableStateOf("")
        val sent = mutableListOf<String>()
        val progress = mutableListOf<String>()
        val pages = mutableListOf<Any>()
        val bindings = mutableListOf<ChatScreenActions>()
        val rows = listOf(ChatTurnUi.Assistant("reply"))
        try {
            host.composition.setContent {
                val name = route.value
                val visit = "${owner.value}:${generation.value}:$name${revision.value}"
                val state = ChatScreenState("title", conversationKey = owner.value, turns = rows)
                val raw = ChatScreenActions(messageQuoteEnabled = enabled.value,
                    onSend = { sent.add(visit) }, onVisibleCompleted = { sent.add(visit) },
                    readBackgroundReply = { ChatTurnUi.Assistant(it, finalText = visit) },
                    onBackgroundTextAdvance = { _, _ -> progress.add(visit) })
                val actions = rememberRetainedPageActions(name == "chat", owner.value, generation.value, raw)
                val page = remember(ChatPageSnapshotKey(state), actions) { Any() }
                SideEffect {
                    pages.add(page)
                    bindings.add(actions)
                }
            }
            host.settle()
            val first = bindings.last()
            route.value = "vision-settings"; host.settle()
            assertSame(pages.first(), pages.last())
            assertSame(first, bindings.last())
            first.onSend("blocked"); first.onVisibleCompleted(setOf("reply"))
            assertTrue(sent.isEmpty())
            assertEquals("A:1:vision-settings", first.readBackgroundReply("reply")?.finalText)
            first.onBackgroundTextAdvance("reply", false)
            assertEquals(listOf("A:1:vision-settings"), progress)
            route.value = "settings"; host.settle()
            assertSame(pages.first(), pages.last())
            enabled.value = false; host.settle()
            assertNotSame(pages.first(), pages.last())
            assertFalse(bindings.last().messageQuoteEnabled)
            val older = bindings.last()
            generation.value++; host.settle()
            assertNotSame(older, bindings.last())
            assertEquals("A:1:settings", older.readBackgroundReply("reply")?.finalText)
            val second = bindings.last()
            owner.value = "B"; host.settle()
            assertNotSame(second, bindings.last())
            assertEquals("A:2:settings", second.readBackgroundReply("reply")?.finalText)
            route.value = "chat"; host.settle()
            val active = bindings.last()
            val activePage = pages.last()
            assertNotSame(second, active)
            active.onSend("allowed")
            first.onSend("blocked")
            assertEquals(listOf("B:2:chat"), sent)
            // The live page owns a stable relay, not the raw actions bundle.
            // Rebinding callbacks must not rebuild it or redirect an outgoing visit.
            revision.value = ":edited"; host.settle()
            assertSame(activePage, pages.last())
            assertSame(active, bindings.last())
            active.onSend("again")
            active.onVisibleCompleted(setOf("reply"))
            assertEquals(listOf("B:2:chat", "B:2:chat:edited", "B:2:chat:edited"), sent)
            assertEquals("B:2:chat:edited", active.readBackgroundReply("reply")?.finalText)
            generation.value++; host.settle()
            assertNotSame(active, bindings.last())
            assertEquals("B:2:chat:edited", active.readBackgroundReply("reply")?.finalText)
            assertEquals("B:3:chat:edited", bindings.last().readBackgroundReply("reply")?.finalText)
            first.onSend("still blocked")
            assertEquals(3, sent.size)
        } finally { host.close() }
    }

    @Composable
    private fun PublicationReader(page: State<ChatScreenState>, report: (ChatScreenState) -> Unit) {
        val value = page.value
        SideEffect { report(value) }
    }

    @Test fun liveNoticeUsesCurrentAliasesAndTailWithoutRevisitingUnchangedHistory() = runBlocking {
        val host = Host(this)
        val owner = WorkStepOwnerUi("A", "run", "answer")
        val anchor = app.daiyu.android.timeline.TimelineAnchor("A", "old", "joined", 0)
        val pinned = app.daiyu.android.timeline.CompressionActivity("p", "A", 3, null, anchor = anchor)
        val loose = pinned.copy(id = "l", anchor = null)
        val notices = mutableStateOf(listOf(pinned, loose))
        var scans = 0
        val aliases = object : AbstractList<String>() {
            override val size = 1
            override fun get(index: Int): String { require(index == 0); scans++; return anchor.listKey }
        }
        val earlier = ChatTurnUi.Assistant("earlier", sourceListKeys = aliases)
        val tail = ChatTurnUi.Assistant("answer", finalText = "a", status = app.daiyu.android.domain.RunStatus.RUNNING)
        val first = StreamingTurns.join(listOf(earlier), 1, listOf(tail), owner)
        val rows = mutableStateOf(first, androidx.compose.runtime.referentialEqualityPolicy())
        lateinit var shown: ChatFeedTimeline
        var commits = 0
        try {
            host.composition.setContent {
                val content = rememberChatFeedTimeline(TurnSnapshotKey(rows.value), emptyList(), null, notices.value)
                SideEffect { shown = content; commits++ }
            }
            host.settle()
            assertEquals(mapOf("earlier" to listOf(pinned), "answer" to listOf(loose)), shown.compressionAfter)
            val initial = shown
            val initialScans = scans
            assertTrue(initialScans > 0)
            val previousCommits = commits
            rows.value = StreamingTurns.join(first, 1, listOf(tail.copy(finalText = "ab")), owner)
            host.settle()
            assertTrue(commits > previousCommits)
            assertEquals(initialScans, scans)
            assertSame(initial, shown)
            rows.value = StreamingTurns.join(first, 1, listOf(tail, ChatTurnUi.User("draft", "d", pending = true)), owner)
            host.settle()
            assertEquals(initialScans, scans)
            assertSame(initial, shown)
            rows.value = StreamingTurns.join(first, 1, listOf(tail.copy(workflowPrefixSealed = true)), owner)
            host.settle()
            assertEquals(listOf(loose), shown.compressionAfter[null])
            // A joined alias in the run supersedes the prefix, even at identical row count.
            rows.value = StreamingTurns.join(first, 1, listOf(tail.copy(sourceListKeys = listOf(anchor.listKey))), owner)
            host.settle()
            assertEquals(mapOf("answer" to listOf(pinned, loose)), shown.compressionAfter)
            rows.value = StreamingTurns.join(first, 1, listOf(tail.copy(status = app.daiyu.android.domain.RunStatus.COMPLETED)), owner)
            host.settle()
            assertEquals(mapOf("earlier" to listOf(pinned), null to listOf(loose)), shown.compressionAfter)
            rows.value = StreamingTurns.join(listOf(earlier.copy(listKey = "replacement")), 1,
                listOf(tail.copy(status = app.daiyu.android.domain.RunStatus.COMPLETED)), owner)
            host.settle()
            assertEquals(listOf(pinned), shown.compressionAfter["replacement"])
            notices.value = listOf(pinned.copy(running = false), loose)
            host.settle()
            assertEquals(mapOf(null to listOf(loose)), shown.compressionAfter)
        } finally { host.close() }
    }

    @Test fun archiveRefreshRequiresTheEntireOrderedIndexAndEveryCurrentDerivedRow() = runBlocking {
        val conversation = ConversationId("conversation")
        val meta = ChatHistoryIndex.Row(1L, "reply", "run", Message.USER_ROLE, 1L, emptyList(), "reply")
        val owner = app.daiyu.android.domain.MessageImageOwner("conversation", "reply")
        val image = MessageImageUi(owner, app.daiyu.android.domain.MessageImageReference(owner,
            "00000000-0000-0000-0000-000000000001", "image/png", 1, "a".repeat(64), 1, 1))
        val original = ChatTurnUi.User("reply", "", content = listOf(MessageContentUi.Image(image)))
        val supplement = ChatTurnUi.User("s", "more", ownerMessageId = "reply")
        val loaded = mutableListOf<String>()
        val media = mutableListOf<String>()
        val details = mutableListOf<String>()
        fun refresh(id: String, prior: IndexedChatHistory? = null, turn: ChatTurnUi.User = original,
            metadata: List<ChatHistoryIndex.Row> = listOf(meta.copy())) =
            IndexedChatHistory.prepare(ChatHistoryIndex(conversation, metadata), 1, {}, previous = prior, load = {
                loaded.add(id)
                IndexedChatHistory.Content(listOf(turn, supplement), emptyList(), emptyMap(), emptyList(), 1L)
            }, prepareMedia = { media.add(id); null }, detail = { _, _ -> details.add(id); null })
        val before = refresh("first")
        val after = refresh("same", before, original.copy())
        assertNotSame(before.footprint, after.footprint)
        assertSame(before.mediaTurns(1), after.mediaTurns(1))
        assertEquals(listOf("first", "same"), loaded)
        assertEquals(loaded, media)
        after.loadToolDetail(0, "step"); before.loadToolDetail(0, "step")
        assertEquals(listOf("same", "first"), details)
        val row = ChatTurnUi.User("s", "joined")
        val pending = row.copy(pending = true)
        val recent = listOf(original, row, pending, supplement, row)
        assertEquals(listOf(original, pending, supplement), after.recentTurns(1, recent))
        assertSame(recent, after.recentTurns(0, recent))
        val edited = original.copy(text = "edit")
        val changed = refresh("edit", after, edited)
        assertSame(edited, changed.mediaTurns(1).single())
        assertNotSame(after.mediaTurns(1), refresh("rev", after, metadata = listOf(meta.copy(revision = 2L))).mediaTurns(1))
        val longer = refresh("suffix", after, metadata = listOf(meta, meta.copy(seq = 2L, key = "other")))
        assertNotSame(after.mediaTurns(1), longer.mediaTurns(1))
        assertSame(original, before.mediaTurns(1).single())
    }

    @Test fun feedRetainsOnlyUnconfirmedRowsAndReleasesOnConfirmedEmpty() = runBlocking {
        val host = Host(this)
        val first = listOf(ChatTurnUi.User("q", "same"))
        val rows = mutableStateOf<List<ChatTurnUi>>(first, androidx.compose.runtime.referentialEqualityPolicy())
        val waiting = mutableStateOf(false)
        lateinit var shown: ChatFeed
        try {
            host.composition.setContent {
                val feed = rememberChatFeed(TurnSnapshotKey(rows.value), null, 0, waiting.value)
                SideEffect { shown = feed }
            }
            host.settle()
            assertSame(first, shown.turns)
            val fresh = listOf(ChatTurnUi.User("q", "same"))
            rows.value = fresh; host.settle()
            assertSame(fresh, shown.turns)
            waiting.value = true; rows.value = emptyList(); host.settle()
            assertTrue(shown.retaining)
            assertTrue(shown.incoming.isEmpty())
            assertSame(fresh, shown.snapshot.turns)
            waiting.value = false; host.settle()
            assertFalse(shown.retaining)
            assertTrue(shown.turns.isEmpty())
            waiting.value = true; host.settle()
            assertFalse(shown.retaining)
            assertTrue(shown.turns.isEmpty())
        } finally { host.close() }
    }

    @Test fun newWindowRequiresBothFreshSignalsAndChromeCannotSwitchPages() = runBlocking {
        val host = Host(this)
        val request = ChatScrollRequest(1L, allowPendingProjection = true)
        fun model(id: String) = ChatScreenState("Chat", conversationKey = id, scrollRequest = request,
            turns = listOf(ChatTurnUi.User("q", "same text")))
        val state = mutableStateOf(model("A"), androidx.compose.runtime.referentialEqualityPolicy())
        val speech = mutableStateOf("quiet")
        val resumed = mutableStateOf(true)
        lateinit var last: ChatHandoff
        val cuts = mutableListOf<String>()
        try {
            host.composition.setContent {
                val value = state.value
                val display = rememberChatDisplay(ChatPageSnapshotKey(value), 1L, true)
                val step = rememberChatHandoff(value.conversationKey, display.window,
                    display.window.completeSidebarWindow, true, resumed)
                val audio = speech.value
                val reader = display.publication
                // Exercise the production read boundary. Reading back the renderer in its
                // writer would subscribe the parent to every newly allocated SAM.
                val content = remember(reader, audio) {
                    ChatPageContent { _, _ -> SideEffect { cuts.add("${reader.value.conversationKey}:$audio") } }
                }
                step.wanted.publish(content, step.retained)
                val front = step.front
                if (front != null) {
                    val requested = front === step.wanted
                    ChatVisitBody(front, requested, true,
                        (if (requested) step.receipt else checkNotNull(front.applied)).report)
                }
                SideEffect { last = step }
            }
            host.settle()
            val original = last.wanted
            val first = last.receipt
            first.report(true); first.placedAt(0, 400); host.settle()
            assertNull(last.front)
            first.placedAt(300, 400); host.settle()
            assertSame(original, last.front)
            assertEquals("A:quiet", cuts.last())
            state.value = model("B"); host.settle()
            val next = last.wanted
            val stale = last.receipt
            stale.placedAt(300, 400); host.settle()
            assertSame(original, last.front)
            state.value = model("B"); host.settle() // Equal, different immutable rows.
            val fresh = last.receipt
            assertSame(next, last.wanted)
            assertNotSame(stale, fresh)
            stale.report(true); stale.placedAt(300, 400); host.settle()
            assertFalse(fresh.ready); assertFalse(fresh.placed)
            fresh.report(true); host.settle()
            assertSame(original, last.front)
            assertEquals("A:quiet", cuts.last())
            assertTrue(cuts.all { it == "A:quiet" })
            speech.value = "playing"; host.settle()
            assertTrue(cuts.all { it == "A:quiet" })
            assertSame(fresh, last.receipt)
            assertSame(original, last.front)
            fresh.placedAt(300, 400); host.settle()
            assertSame(next, last.front)
            assertEquals("B:playing", cuts.last())
            speech.value = "stopped"; host.settle()
            assertEquals("B:stopped", cuts.last())
            assertSame(fresh, last.receipt)
            stale.report(false); first.report(false); host.settle()
            assertTrue(last.receipt.complete)
        } finally { host.close() }
    }

    @Test fun retainedVisitKeepsItsReaderNotOldPlacementAfterCoverEditSeekOrCancellation() = runBlocking {
        val host = Host(this)
        val owner = mutableStateOf("A")
        val live = mutableStateOf(true)
        val generation = mutableStateOf(1L)
        val seek = mutableStateOf(ChatScrollRequest(8L, allowPendingProjection = true))
        val resumed = mutableStateOf(true)
        lateinit var step: ChatHandoff
        var immediate = false
        try {
            host.composition.setContent {
                val state = ChatScreenState("title", conversationKey = owner.value, scrollRequest = seek.value)
                val frame = rememberChatDisplay(ChatPageSnapshotKey(state), generation.value, live.value)
                val current = rememberChatHandoff(owner.value, frame.window,
                    frame.window.completeSidebarWindow, live.value, resumed)
                SideEffect { step = current; immediate = frame.window.completeSidebarWindow }
            }
            host.settle()
            val original = step.wanted
            assertTrue(immediate)
            step.receipt.report(true); step.receipt.placedAt(1, 1); host.settle()
            assertSame(original, step.front)
            suspend fun invalidate(change: () -> Unit) {
                val previous = step.receipt
                change(); host.settle()
                assertNotSame(previous, step.receipt)
                previous.report(true); previous.placedAt(1, 1); host.settle()
                assertFalse(step.receipt.complete)
                assertSame(original, step.front)
            }
            invalidate { live.value = false }
            invalidate { live.value = true }
            assertSame(original, step.wanted)
            invalidate { generation.value++ }
            invalidate { seek.value = seek.value.copy(serial = 9L) }
            invalidate { seek.value = seek.value.copy(viewportOffsetPx = 12) }
            assertFalse(immediate)
            invalidate { owner.value = "B" }
            val abandoned = step.wanted
            invalidate { resumed.value = false }
            invalidate { resumed.value = true }
            invalidate { owner.value = "A" }
            assertSame(original, step.wanted)
            invalidate { owner.value = "B" }
            assertNotSame(abandoned, step.wanted)
            val final = step.wanted
            step.receipt.report(true); step.receipt.placedAt(10, 10); host.settle()
            assertSame(final, step.front)
        } finally { host.close() }
    }

    @Test fun streamingPageKeepsItsShellButNeverRedirectsACoveredOrOutgoingReader() = runBlocking {
        val host = Host(this)
        val owner = WorkStepOwnerUi("A", "run", "answer")
        val earlier = listOf(ChatTurnUi.User("u", "question"))
        val answer = ChatTurnUi.Assistant("answer", finalText = "first")
        fun append(last: List<ChatTurnUi>, text: String) =
            StreamingTurns.join(last, 1, listOf(answer.copy(finalText = text)), owner)
        val first = append(earlier, "first")
        val state = mutableStateOf(ChatScreenState("title", conversationKey = "A", turns = first),
            androidx.compose.runtime.referentialEqualityPolicy())
        val live = mutableStateOf(true)
        val generation = mutableStateOf(1L)
        val frames = mutableListOf<State<ChatScreenState>>()
        val shown = mutableListOf<ChatScreenState>()
        val report: (ChatScreenState) -> Unit = { shown.add(it) }
        try {
            host.composition.setContent {
                val frame = rememberChatPagePublication(ChatPageSnapshotKey(state.value), generation.value, live.value)
                SideEffect { frames.add(frame) }
                PublicationReader(frame, report)
            }
            host.settle()
            val original = frames.last()
            val equal = append(first, "first")
            state.value = state.value.copy(turns = equal); host.settle()
            assertSame(original, frames.last())
            assertSame(equal, shown.last().turns)
            val next = append(equal, "second")
            state.value = state.value.copy(turns = next, contentRevision = 3L, title = "changed"); host.settle()
            assertSame(original, frames.last())
            assertSame(next, shown.last().turns)
            assertEquals("changed", shown.last().title)
            live.value = false; host.settle()
            val covered = frames.last()
            assertNotSame(original, covered)
            val later = append(next, "third")
            state.value = state.value.copy(turns = later); host.settle()
            assertNotSame(covered, frames.last())
            assertSame(next, covered.value.turns)
            live.value = true; host.settle()
            val resumed = frames.last()
            assertNotSame(original, resumed)
            generation.value++; host.settle()
            assertNotSame(resumed, frames.last())
            val previous = frames.last()
            state.value = state.value.copy(turns = append(earlier, "fresh")); host.settle()
            assertNotSame(previous, frames.last())
            val landing = ChatScrollRequest(8L, allowPendingProjection = true)
            state.value = state.value.copy(scrollRequest = landing); host.settle()
            val candidate = frames.last()
            state.value = state.value.copy(turns = append(state.value.turns, "candidate")); host.settle()
            assertNotSame(candidate, frames.last())
            state.value = state.value.copy(conversationKey = "B", scrollRequest = null); host.settle()
            assertEquals("B", shown.last().conversationKey)
            assertEquals("A", original.value.conversationKey)
            assertSame(next, original.value.turns)
        } finally { host.close() }
    }

    @Composable private fun SpeechReader(id: String, playing: State<String?>, preparing: State<String?>,
        writes: MutableList<ChatRowSpeech>) {
        val flags = rowSpeech(playing, preparing, "key:$id", id, "action:$id")
        SideEffect { writes.add(flags) }
    }

    @Test fun followOwnershipDoesNotRestartTheTailContainer() = runBlocking {
        val host = Host(this)
        val viewport = StreamingTailViewport(true)
        val scroller = androidx.compose.foundation.gestures.ScrollableState { it }
        val following = mutableStateOf(false)
        val reads = mutableListOf<Boolean>()
        var bodies = 0
        try {
            host.composition.setContent {
                TailFlingOwnership(viewport, scroller) { following.value.also { reads.add(it) } }
                SideEffect { bodies++ }
            }
            host.settle()
            assertFalse(reads.last())
            following.value = true; host.settle()
            assertTrue(reads.last())
            following.value = false; host.settle()
            assertFalse(reads.last())
            val before = reads.size
            viewport.scrollOffset = 13.5f; host.settle()
            assertEquals(before, reads.size)
            viewport.startRelay(); host.settle()
            assertTrue(reads.size > before)
            val during = reads.size
            viewport.endRelay(); host.settle()
            assertTrue(reads.size > during)
            assertEquals(1, bodies)
        } finally { host.close() }
    }

    @Test fun selectedListOnlyInvalidatesChangedSpeechAndInlineMediaReaders() = runBlocking {
        val host = Host(this)
        val owner = app.daiyu.android.domain.MessageImageOwner("chat", "user")
        val item = MessageContentUi.Image(MessageImageUi(owner, app.daiyu.android.domain.MessageImageReference(owner,
            "00000000-0000-0000-0000-000000000001", "image/png", 1, "a".repeat(64), 1, 1)))
        val media = listOf(item)
        val text = listOf(MessageContentUi.Text("a", "same"))
        val first = MessageImageLoader { _, _, _ -> null }
        val other = MessageImageLoader { _, _, _ -> null }
        val loader = mutableStateOf<MessageImageLoader?>(first)
        val request = mutableStateOf(ChatPageRequest(null))
        val id = mutableStateOf<String?>(null)
        val active = mutableStateOf(true)
        val spoken = mutableListOf<ChatRowSpeech>()
        val inline = mutableListOf<MessageImageLoader?>()
        val prose = mutableListOf<MessageImageLoader?>()
        val actions = ChatScreenActions()
        val seen = mutableListOf<State<String?>>()
        try {
            host.composition.setContent {
                val original = rememberChatSpeechKey(request.value, active.value, id.value)
                val speech = rememberListSpeechSource(original)
                val images = rememberListImages(NavigationInput(loader.value))
                val bindings = rememberSectionDispatchers(actions, {}, { false }, {})
                BindReplyImages(bindings, images)
                SpeechReader("a", speech, speech, spoken)
                ReadInlineMedia(bindings, media, inline)
                ReadInlineMedia(bindings, text, prose)
                SideEffect { seen.add(original) }
            }
            host.settle()
            val live = seen.single()
            assertEquals(ChatRowSpeech(false, false), spoken.single())
            active.value = false; loader.value = null; host.settle()
            assertEquals("covered with the same null key", 1, spoken.size)
            val frozen = seen.last()
            assertNotSame(live, frozen)
            assertNull(inline.last())
            active.value = true; request.value = ChatPageRequest(null); loader.value = other; host.settle()
            assertEquals(ChatRowSpeech(false, false), spoken.single())
            assertEquals(listOf(first, null, other), inline)
            assertNull(prose.single())
            id.value = "key:a"; host.settle()
            assertEquals(ChatRowSpeech(true, true), spoken.last())
            assertEquals(2, spoken.size)
            val previous = seen.last()
            request.value = ChatPageRequest(null); host.settle()
            assertNotSame(previous, seen.last())
            assertEquals("new request with the same non-null key", 2, spoken.size)
            id.value = null; host.settle()
            assertEquals(3, spoken.size)
            assertEquals(ChatRowSpeech(false, false), spoken.last())
            assertEquals("key:a", previous.value)
            assertNull(live.value); assertNull(frozen.value)
            assertEquals(3, inline.size)
            assertNull(prose.single())
        } finally { host.close() }
    }

    @Composable private fun ReadInlineMedia(bindings: ReplySectionBindings, items: List<MessageContentUi>,
        seen: MutableList<MessageImageLoader?>) {
        val image = bindings.images.forInlineMedia(items)
        SideEffect { seen.add(image) }
    }

    @Test fun galleryReusesOnlyTheExactMediaSequenceWithinAnOpenLease() = runBlocking {
        val host = Host(this)
        val owner = app.daiyu.android.domain.MessageImageOwner("chat", "user")
        val image = MessageImageUi(owner, app.daiyu.android.domain.MessageImageReference(owner,
            "00000000-0000-0000-0000-000000000001", "image/png", 1, "a".repeat(64), 1, 1))
        val item = MessageContentUi.Image(image)
        fun row(text: String, vararg media: MessageContentUi): List<ChatTurnUi> = listOf(
            ChatTurnUi.User("user", text, content = listOf(MessageContentUi.Text("a", text)) + media.toList()))
        val rows = mutableStateOf(row("first", item))
        val open = mutableStateOf(true)
        val lease = mutableStateOf(Any())
        val readers = mutableListOf<Any>()
        var count = -1
        try {
            host.composition.setContent {
                val candidates = app.daiyu.android.rememberGalleryCandidates(rows.value, open.value)
                val reader = remember(candidates, lease.value, open.value) { Any() }
                SideEffect { readers.add(reader); count = candidates.size }
            }
            host.settle()
            val first = readers.single()
            rows.value = row("new text", item.copy()); host.settle()
            assertSame(first, readers.last())
            lease.value = Any(); host.settle()
            val second = readers.last(); assertNotSame(first, second)
            rows.value = row("new text", item, item); host.settle()
            val pair = readers.last(); assertNotSame(second, pair); assertEquals(2, count)
            rows.value = row("new text", item, item.copy(image = image.copy(expectedOwner = owner.copy(messageId = "other"))))
            host.settle(); assertNotSame(pair, readers.last())
            open.value = false; host.settle(); assertEquals(0, count)
            rows.value = row("covered", item); host.settle(); assertEquals(0, count)
            open.value = true; host.settle(); assertEquals(1, count); assertNotSame(first, readers.last())
        } finally { host.close() }
    }

    @Test fun speechChangesInvalidateMatchingRowsNotTheVisitOrTheNextRequest() = runBlocking {
        val host = Host(this)
        val owner = mutableStateOf(ChatPageRequest(null))
        val active = mutableStateOf(true)
        val playing = mutableStateOf<String?>(null)
        val preparing = mutableStateOf<String?>(null)
        val bodies = mutableListOf<State<String?>>()
        val first = mutableListOf<ChatRowSpeech>()
        val second = mutableListOf<ChatRowSpeech>()
        val visit = ChatPageVisit("A")
        val report: (Boolean) -> Unit = {}
        try {
            host.composition.setContent {
                val a = rememberChatSpeechKey(owner.value, active.value, playing.value)
                val b = rememberChatSpeechKey(owner.value, active.value, preparing.value)
                val body = remember(a, b) {
                    ChatPageContent { _, _ ->
                        SideEffect { bodies.add(a) }
                        SpeechReader("a", a, b, first)
                        SpeechReader("b", a, b, second)
                    }
                }
                visit.publish(body, true)
                ChatVisitBody(visit, true, true, report)
            }
            host.settle()
            val old = bodies.single()
            preparing.value = "key:a"; host.settle()
            assertEquals(ChatRowSpeech(false, true), first.last())
            preparing.value = null; playing.value = "action:a"; host.settle()
            assertEquals(ChatRowSpeech(true, false), first.last())
            assertEquals(ChatRowSpeech(false, false), second.single())
            playing.value = "b"; host.settle()
            assertEquals(ChatRowSpeech(false, false), first.last())
            assertEquals(ChatRowSpeech(true, false), second.last())
            assertSame(old, bodies.single())
            active.value = false; host.settle()
            val covered = bodies.last()
            assertNotSame(old, covered)
            playing.value = "a"; host.settle()
            assertEquals("b", covered.value)
            active.value = true; host.settle()
            val returned = bodies.last()
            assertNotSame(covered, returned)
            assertEquals("a", returned.value)
            owner.value = ChatPageRequest(null); playing.value = null; host.settle()
            assertNotSame(returned, bodies.last())
            assertNull(bodies.last().value)
            assertEquals("a", returned.value)
            assertEquals("b", old.value)
        } finally { host.close() }
    }

    @Composable private fun LandingList(read: (State<ChatPageLanding?>?) -> Unit) {
        val landing = LocalChatPageLanding.current
        SideEffect { read(landing) }
    }

    @Test fun retainedLandingApprovalInvalidatesDrawOnlyAndCannotRetargetTheOldList() = runBlocking {
        val host = Host(this)
        val first = ChatPageLanding("A", 1L, 8L)
        val request = mutableStateOf<ChatPageLanding?>(first)
        val original = ChatLayoutReceipt(Any())
        val receipt = mutableStateOf(original)
        val lists = mutableListOf<State<ChatPageLanding?>?>()
        val record: (State<ChatPageLanding?>?) -> Unit = { lists.add(it) }
        val observer = SnapshotStateObserver { it() }
        val redraws = mutableListOf<String>()
        val invalidate: (String) -> Unit = { redraws.add(it) }
        observer.start()
        try {
            host.composition.setContent {
                val draw = rememberChatDrawLanding(receipt.value, request.value)
                CompositionLocalProvider(LocalChatPageLanding provides draw) { LandingList(record) }
            }
            host.settle()
            val reader = checkNotNull(lists.single())
            observer.observeReads("list", invalidate) { assertNull(reader.value) }
            original.report(true); original.placedAt(0, 20); host.settle()
            assertNull(reader.value)
            assertTrue(redraws.isEmpty())
            original.placedAt(10, 20); host.settle()
            assertSame(first, reader.value)
            assertTrue(redraws.contains("list"))
            assertFalse(first.drawn)
            original.report(false); host.settle()
            assertNull(reader.value)
            assertEquals(1, lists.size)

            val next = ChatLayoutReceipt(Any())
            receipt.value = next; host.settle()
            val changed = checkNotNull(lists.last())
            assertNotSame(reader, changed)
            original.report(true); next.placedAt(10, 20); host.settle()
            assertNull(changed.value)
            next.report(true); host.settle()
            assertSame(first, changed.value)
            assertNull(reader.value)
            request.value = null; host.settle()
            assertNull(lists.last())
            assertNull(changed.value)
            val replacement = ChatPageLanding("B", 2L, 8L)
            request.value = replacement; host.settle()
            assertNotSame(changed, lists.last())
            assertSame(replacement, lists.last()?.value)
            changed.value?.confirm(8L, 8L)
            assertFalse(replacement.drawn)
        } finally { observer.stop(); host.close() }
    }

    @Test fun sidebarStreamReusesOnlyAfterItsOwnConsumedListDraw() = runBlocking {
        val host = Host(this)
        val owner = WorkStepOwnerUi("A", "run", "answer")
        val answer = ChatTurnUi.Assistant("answer", finalText = "one")
        fun append(rows: List<ChatTurnUi>, text: String) =
            StreamingTurns.join(rows, 1, listOf(answer.copy(finalText = text)), owner)
        val first = append(listOf(ChatTurnUi.User("u", "question")), "one")
        val request = ChatScrollRequest(8L, allowPendingProjection = true)
        val state = mutableStateOf(ChatScreenState("title", conversationKey = "A", turns = first, scrollRequest = request),
            androidx.compose.runtime.referentialEqualityPolicy())
        val live = mutableStateOf(true)
        val generation = mutableStateOf(1L)
        val receipts = mutableListOf<ChatPageLanding?>()
        val cells = mutableListOf<State<ChatScreenState>>()
        val shown = mutableListOf<ChatScreenState>()
        val report: (ChatScreenState) -> Unit = { shown.add(it) }
        try {
            host.composition.setContent {
                val value = state.value
                val proof = rememberChatPageLanding(value, generation.value, live.value)
                val cell = rememberChatPagePublication(ChatPageSnapshotKey(value), generation.value, live.value, proof)
                SideEffect { receipts.add(proof); cells.add(cell) }
                PublicationReader(cell, report)
            }
            host.settle()
            val old = cells.last()
            val proof = checkNotNull(receipts.last())
            proof.confirm(8L, 7L); proof.confirm(9L, 9L)
            assertFalse(proof.drawn)
            val before = append(first, "two")
            state.value = state.value.copy(turns = before); host.settle()
            val frozen = cells.last()
            assertNotSame(old, frozen)
            assertSame(first, old.value.turns)
            proof.confirm(8L, 8L)
            assertTrue(proof.drawn)
            assertFalse(proof.matches(state.value, 2L))
            assertFalse(proof.matches(state.value.copy(conversationKey = "B"), 1L))
            val after = append(before, "three")
            state.value = state.value.copy(turns = after); host.settle()
            val landed = cells.last()
            assertNotSame(frozen, landed)
            val equal = append(after, "three")
            state.value = state.value.copy(turns = equal); host.settle()
            assertSame(landed, cells.last())
            assertSame(equal, shown.last().turns)
            assertSame(before, frozen.value.turns)
            state.value = state.value.copy(scrollRequest = request.copy(serial = 9L)); host.settle()
            assertNotSame(landed, cells.last())
            val next = checkNotNull(receipts.last())
            assertNotSame(proof, next)
            assertFalse(next.drawn)
            next.confirm(9L, 9L)
            live.value = false; host.settle()
            assertTrue(receipts.last() == null)
            live.value = true; host.settle()
            assertFalse(checkNotNull(receipts.last()).drawn)
            val resumed = receipts.last()
            generation.value++; host.settle()
            assertNotSame(resumed, receipts.last())
            assertSame(equal, landed.value.turns)
        } finally { host.close() }
    }

    @Test fun frozenPublicationBelongsToOneSnapshotAndEditor() = runBlocking {
        val host = Host(this)
        val row = ChatTurnUi.Assistant("reply", finalText = "one")
        val first = ChatScreenState("title", conversationKey = "A", turns = listOf(row))
        val state = mutableStateOf(first, androidx.compose.runtime.referentialEqualityPolicy())
        val editor = mutableStateOf(1L)
        lateinit var cell: State<ChatScreenState>
        try {
            host.composition.setContent {
                val current = rememberChatPagePublication(ChatPageSnapshotKey(state.value), editor.value, true)
                SideEffect { cell = current }
            }
            host.settle()
            val original = cell
            state.value = first.copy(); host.settle()
            assertSame(original, cell)
            assertSame(first, original.value)
            val equal = first.copy(turns = listOf(row.copy()))
            state.value = equal; host.settle()
            assertNotSame(original, cell)
            assertSame(equal, cell.value)
            val previous = cell
            val replacement = equal.copy()
            editor.value++; state.value = replacement; host.settle()
            assertNotSame(previous, cell)
            assertSame(replacement, cell.value)
            state.value = replacement.copy(turns = listOf(row.copy(finalText = "two"))); host.settle()
            assertSame(state.value, cell.value)
            assertSame(equal, previous.value)
            assertSame(first, original.value)
        } finally { host.close() }
    }

    @Test fun landedFullMapsRefreshScreenWithoutRebindingOrRedirectingOldReaders() = runBlocking {
        val host = Host(this)
        val question = ChatTurnUi.User("q", "question")
        val row = ChatTurnUi.Assistant("a", finalText = "one")
        val request = ChatScrollRequest(3L, allowPendingProjection = true)
        fun model(text: String) = ChatScreenState("title", conversationKey = "A", scrollRequest = request,
            turns = listOf(question, row.copy(finalText = text)))
        val state = mutableStateOf(model("one"), androidx.compose.runtime.referentialEqualityPolicy())
        val editor = mutableStateOf(1L)
        val live = mutableStateOf(true)
        val seen = mutableListOf<ChatScreenState>()
        val report: (ChatScreenState) -> Unit = { seen.add(it) }
        lateinit var display: ChatDisplay
        lateinit var shell: Any
        try {
            host.composition.setContent {
                val next = rememberChatDisplay(ChatPageSnapshotKey(state.value), editor.value, live.value)
                val binding = remember(next.publication) { Any() }
                SideEffect { display = next; shell = binding }
                PublicationReader(next.publication, report)
            }
            host.settle()
            val provisional = display
            state.value = model("two"); host.settle()
            assertNotSame(provisional.publication, display.publication)
            val frozen = display
            checkNotNull(frozen.window.request.landing).confirm(3L, 3L)
            state.value = state.value.copy(); host.settle()
            assertSame(frozen, display)
            state.value = model("three"); host.settle()
            val presented = display
            val binding = shell
            assertNotSame(frozen.publication, presented.publication)
            val equal = model("three")
            state.value = equal; host.settle()
            assertSame(binding, shell)
            assertNotSame(presented.window, display.window)
            assertSame(equal.turns, seen.last().turns)
            val edited = model("four").copy(title = "changed", contentRevision = 4L)
            state.value = edited; host.settle()
            assertSame(binding, shell)
            assertSame(edited, seen.last())
            assertEquals("two", (frozen.publication.value.turns.last() as ChatTurnUi.Assistant).finalText)
            state.value = edited.copy(turns = listOf(question, row.copy(ownerMessageId = "new")))
            host.settle(); assertNotSame(binding, shell)
            val beforeCover = display.publication
            live.value = false; state.value = model("covered"); host.settle()
            assertNotSame(beforeCover, display.publication)
            live.value = true; state.value = model("return"); host.settle()
            assertFalse(checkNotNull(display.window.request.landing).drawn)
            assertSame(edited, presented.publication.value)
            val resumed = display
            editor.value++; state.value = model("new editor"); host.settle()
            assertNotSame(resumed.window.request, display.window.request)
            assertEquals("return", (resumed.publication.value.turns.last() as ChatTurnUi.Assistant).finalText)
            state.value = state.value.copy(scrollRequest = request.copy(serial = 4L)); host.settle()
            assertFalse(checkNotNull(display.window.request.landing).drawn)
        } finally { host.close() }
    }

    @Test fun pageSnapshotChecksRowsByReferenceAndStillTracksOtherScreenState() {
        val turn = ChatTurnUi.Assistant("same", finalText = "before")
        val state = ChatScreenState("title", turns = listOf(turn))
        val key = ChatPageSnapshotKey(state)
        assertEquals(key, ChatPageSnapshotKey(state.copy()))
        assertNotEquals(key, ChatPageSnapshotKey(state.copy(turns = listOf(turn.copy()))))
        assertNotEquals(key, ChatPageSnapshotKey(state.copy(turns = listOf(turn.copy(finalText = "after")))))
        assertNotEquals(key, ChatPageSnapshotKey(state.copy(historyReady = false)))
        assertNotEquals(key, ChatPageSnapshotKey(state.copy(scrollRequest = ChatScrollRequest(2L))))
    }

    @Test fun coveredSettingsPushAndPopDoNotInvalidateChatActionsOrReuseAnEntryEpoch() = runBlocking {
        val host = Host(this)
        val page = mutableStateOf("chat")
        val epoch = mutableStateOf(1L)
        val route = retainedChatActionRoute({ page.value }, { epoch.value })
        val commits = mutableListOf<RetainedChatActionRoute>()
        suspend fun navigate(to: String) {
            epoch.value++
            page.value = to
            host.settle()
        }
        try {
            host.composition.setContent {
                val snapshot = route.value
                SideEffect { commits.add(snapshot) }
            }
            host.settle()
            navigate("settings")
            navigate("providers")
            navigate("settings")
            assertEquals(listOf(RetainedChatActionRoute(1L, false), RetainedChatActionRoute(null, false)), commits)
            navigate("chat")
            assertEquals(RetainedChatActionRoute(5L, false), commits.last())
            epoch.value++
            host.settle()
            assertEquals(RetainedChatActionRoute(6L, false), commits.last())
            navigate("context-management")
            assertEquals(RetainedChatActionRoute(null, true), commits.last())
            navigate("settings")
            assertEquals(RetainedChatActionRoute(null, false), commits.last())
            assertEquals(6, commits.size)
        } finally { host.close() }
    }

    @Composable private fun UnrelatedBody(onCommit: () -> Unit) {
        SideEffect(onCommit)
    }

    @Test fun identicalRouteChangesInvalidateUnrelatedBodyWithFormerStaticProviderOnly() = runBlocking {
        val host = Host(this)
        val oldProvider = androidx.compose.runtime.staticCompositionLocalOf<(String) -> Unit> { {} }
        val active = mutableStateOf(true)
        var oldCommits = 0
        var currentCommits = 0
        val oldRecord: () -> Unit = { oldCommits++ }
        val currentRecord: () -> Unit = { currentCommits++ }
        val oldBody: @Composable () -> Unit = { UnrelatedBody(oldRecord) }
        val currentBody: @Composable () -> Unit = { UnrelatedBody(currentRecord) }
        val open: (String) -> Unit = { check(it.isNotEmpty()) }
        val covered: (String) -> Unit = {}
        try {
            host.composition.setContent {
                val opener = if (active.value) open else covered
                CompositionLocalProvider(oldProvider provides opener, content = oldBody)
                CompositionLocalProvider(LocalOpenChatMediaPreview provides opener, content = currentBody)
            }
            host.settle()
            repeat(3) {
                active.value = false
                host.settle()
                active.value = true
                host.settle()
            }
            assertEquals(7, oldCommits)
            assertEquals(1, currentCommits)
        } finally { host.close() }
    }

    @Test fun mediaRouteHandoffUpdatesPreviewConsumerWithoutInvalidatingUnrelatedBody() = runBlocking {
        val host = Host(this)
        val active = mutableStateOf(true)
        var bodyCommits = 0
        val recordBody: () -> Unit = { bodyCommits++ }
        val callbacks = mutableListOf<(String) -> Unit>()
        val body: @Composable () -> Unit = {
            UnrelatedBody(recordBody)
            val open = LocalOpenChatMediaPreview.current
            SideEffect { callbacks.add(open) }
        }
        try {
            host.composition.setContent {
                CompositionLocalProvider(LocalPageContentActive provides active.value,
                    LocalPageInputOwned provides active.value) {
                    ChatMediaPreviewHost(gallery = emptyList(), content = body)
                }
            }
            host.settle()
            val original = callbacks.last()
            active.value = false
            host.settle()
            val covered = callbacks.last()
            assertNotSame(original, covered)
            active.value = true
            host.settle()
            assertNotSame(covered, callbacks.last())
            assertEquals(1, bodyCommits)
        } finally { host.close() }
    }

    @Test fun tailAndPaintCallbacksReachReadersWithoutInvalidatingSiblingText() = runBlocking {
        val host = Host(this)
        val visit = mutableStateOf(0)
        var bodyCommits = 0
        var arrival = -1
        val recordBody: () -> Unit = { bodyCommits++ }
        val paintVisits = mutableListOf<Any>()
        val body: @Composable () -> Unit = {
            UnrelatedBody(recordBody)
            val question = LocalQuestionCardArrival.current
            val paint = checkNotNull(LocalToolCardPaintFeedback.current)
            SideEffect { question("row"); paintVisits.add(paint) }
        }
        try {
            host.composition.setContent {
                val current = visit.value
                CompositionLocalProvider(LocalQuestionCardArrival provides { arrival = current },
                    LocalToolCardPaintFeedback provides { _, _ -> current == 2 }, content = body)
            }
            host.settle()
            assertEquals(0, arrival)
            for (i in 1..2) {
                val previous = paintVisits.last()
                visit.value = i
                host.settle()
                assertEquals(i, arrival)
                assertNotSame(previous, paintVisits.last())
            }
            assertEquals(1, bodyCommits)
        } finally { host.close() }
    }

    private class Menu(val readState: () -> ChatAutomaticCompressionState)

    @Test fun pendingAndReadbackRecomposeOnlyTheProductionMenuLeaf() = runBlocking {
        val host = Host(this)
        val enabled = mutableStateOf<Boolean?>(false)
        val pending = mutableStateOf(false)
        val layer = ChatMenuLayerState<Menu>()
        layer.active = Menu { ChatAutomaticCompressionState(enabled.value, pending.value) }
        var pages = 0
        var leafCommits = 0
        var displayed: ChatAutomaticCompressionState? = null
        try {
            host.composition.setContent {
                // This is the same production boundary used below ChatMenuLayer's captured page.
                SideEffect { pages++ }
                ChatMenuOverlayContent(layer) { menu ->
                    ChatAutomaticCompressionContent(menu.readState) { value ->
                        SideEffect { leafCommits++; displayed = value }
                    }
                }
            }
            host.settle()
            assertEquals(1, pages)
            assertEquals(1, leafCommits)
            assertEquals(ChatAutomaticCompressionState(false, false), displayed)

            pending.value = true // onMore -> refreshAutomaticCompression, before IO returns
            host.settle()
            assertEquals(ChatAutomaticCompressionState(false, true), displayed)
            assertEquals(2, leafCommits)
            assertEquals("Pending must not rebuild the captured chat page", 1, pages)

            enabled.value = true
            pending.value = false // authoritative readback
            host.settle()
            assertEquals(ChatAutomaticCompressionState(true, false), displayed)
            assertEquals(3, leafCommits)
            assertEquals("Readback must not rebuild the captured chat page", 1, pages)

            pending.value = true
            host.settle()
            enabled.value = null // failed configuration read must still disable the toggle
            pending.value = false
            host.settle()
            assertEquals(ChatAutomaticCompressionState(null, false), displayed)
            assertEquals(5, leafCommits)
            assertEquals(1, pages)
        } finally { host.close() }
    }

    @Test fun activeOpenReplacementExitAndReopenDoNotRecomposeCapturedContent() = runBlocking {
        val host = Host(this)
        val layer = ChatMenuLayerState<Menu>()
        val first = Menu { ChatAutomaticCompressionState(false, false) }
        val second = Menu { ChatAutomaticCompressionState(true, false) }
        var pages = 0
        var mounted = 0
        var disposed = 0
        var identity: Any? = null
        try {
            host.composition.setContent {
                SideEffect { pages++ }
                ChatMenuOverlayContent(layer) { menu ->
                    val instance = remember { Any() }
                    SideEffect { identity = instance }
                    DisposableEffect(menu) {
                        mounted++
                        onDispose { disposed++ }
                    }
                }
            }
            host.settle()
            assertEquals(1, pages)
            assertEquals(0, mounted)
            layer.active = first
            host.settle()
            val firstIdentity = identity
            assertNotNull(firstIdentity)
            assertEquals(1, mounted)
            assertEquals(1, pages)

            layer.active = first // same owner does not restart its motion/content
            host.settle()
            assertSame(firstIdentity, identity)
            assertEquals(1, mounted)
            layer.active = second
            host.settle()
            assertNotSame("Replacement keeps the production owner key", firstIdentity, identity)
            assertEquals(2, mounted)
            assertEquals(1, disposed)
            assertEquals(1, pages)

            layer.active = null // disposal after the unchanged exit retention
            host.settle()
            assertEquals(2, disposed)
            layer.active = first
            host.settle()
            assertNotSame("Reopening starts a fresh entry", firstIdentity, identity)
            assertEquals(3, mounted)
            assertEquals("Opening/closing may not recompose captured content", 1, pages)
        } finally { host.close() }
    }

    @Test fun scrollSamplingInvalidatesOnlyItsObserverWhileConfigurationStaysLive() = runBlocking {
        val host = Host(this)
        val offset = mutableStateOf(0)
        val pending = mutableStateOf(false)
        val layer = ChatMenuLayerState<Menu>()
        layer.active = Menu { ChatAutomaticCompressionState(true, pending.value) }
        val observer = SnapshotStateObserver { it() }
        var sampleInvalidations = 0
        var sampled = -1
        var pages = 0
        var leaves = 0
        var displayed: ChatAutomaticCompressionState? = null
        val onSampleChanged: (String) -> Unit = { sampleInvalidations++ }
        fun sample() = observer.observeReads("scroll-draw", onSampleChanged) { sampled = offset.value }
        observer.start()
        try {
            host.composition.setContent {
                SideEffect { pages++ }
                ChatMenuOverlayContent(layer) { menu ->
                    ChatAutomaticCompressionContent(menu.readState) { value ->
                        SideEffect { leaves++; displayed = value }
                    }
                }
            }
            host.settle()
            sample()
            repeat(120) { frame ->
                offset.value = frame + 1
                host.settle()
                assertEquals(frame + 1, sampleInvalidations)
                sample()
                if (frame == 20 || frame == 80) {
                    val invalidationsBeforeConfig = sampleInvalidations
                    pending.value = frame == 20
                    host.settle()
                    assertEquals("Menu config must not invalidate scroll sampling",
                        invalidationsBeforeConfig, sampleInvalidations)
                    assertEquals(pending.value, displayed!!.pending)
                }
                assertEquals("Per-pixel sampling must not recompose the page", 1, pages)
            }
            assertEquals(120, sampled)
            assertEquals("Only initial composition and two config changes reach the leaf", 3, leaves)
            assertEquals(ChatAutomaticCompressionState(true, false), displayed)
        } finally { observer.stop(); observer.clear(); host.close() }
    }

    @Test fun closedMenuDoesNotReadConfigurationAndReopenReadsTheLatestValue() = runBlocking {
        val host = Host(this)
        val enabled = mutableStateOf<Boolean?>(false)
        val layer = ChatMenuLayerState<Menu>()
        var reads = 0
        var pages = 0
        var displayed: ChatAutomaticCompressionState? = null
        val menu = Menu { reads++; ChatAutomaticCompressionState(enabled.value, false) }
        try {
            host.composition.setContent {
                SideEffect { pages++ }
                ChatMenuOverlayContent(layer) { active ->
                    ChatAutomaticCompressionContent(active.readState) { value ->
                        SideEffect { displayed = value }
                    }
                }
            }
            host.settle()
            enabled.value = true
            host.settle()
            assertEquals(0, reads)
            layer.active = menu
            host.settle()
            assertEquals(ChatAutomaticCompressionState(true, false), displayed)
            assertEquals(1, reads)
            layer.active = null
            host.settle()
            enabled.value = null
            host.settle()
            assertEquals("Unmounted menu must unsubscribe from configuration", 1, reads)
            layer.active = menu
            host.settle()
            assertEquals(ChatAutomaticCompressionState(null, false), displayed)
            assertEquals(2, reads)
            assertEquals(1, pages)
        } finally { host.close() }
    }

    private class CaptureOwner {
        val expanded = mutableStateOf(true)
    }

    @Test fun captureFollowsMountedOwnerThroughExitReplacementAndRapidReopen() = runBlocking {
        val host = Host(this)
        val layer = ChatMenuLayerState<CaptureOwner>()
        val first = CaptureOwner()
        val second = CaptureOwner()
        var capture = false
        var expanded: Boolean? = null
        var pageCommits = 0
        var pageMounts = 0
        var pageDisposals = 0
        var pageIdentity: Any? = null
        val page: @Composable () -> Unit = {
            val identity = remember { Any() }
            SideEffect { pageCommits++; pageIdentity = identity }
            DisposableEffect(Unit) {
                pageMounts++
                onDispose { pageDisposals++ }
            }
        }
        try {
            host.composition.setContent {
                ChatMenuCaptureContent(layer) { enabled ->
                    SideEffect { capture = enabled }
                    page()
                }
                ChatMenuOverlayContent(layer) { owner ->
                    val value = owner.expanded.value
                    SideEffect { expanded = value }
                }
            }
            host.settle()
            val originalPage = pageIdentity
            assertFalse("A closed menu has no capture consumer", capture)
            assertEquals(1, pageCommits)

            layer.active = first
            host.settle()
            assertTrue(capture)
            assertEquals(true, expanded)
            first.expanded.value = false
            host.settle()
            assertEquals(false, expanded)
            assertTrue("The mounted exit still needs its background", capture)

            first.expanded.value = true // cancel exit before the owner is disposed
            host.settle()
            assertTrue(capture)
            layer.active = second // replacement is still a live consumer
            host.settle()
            assertTrue(capture)
            second.expanded.value = false
            host.settle()
            assertTrue("Replacement exit keeps capture until disposal", capture)
            layer.active = null // ChatAnchoredMenu clears ownership after exit retention
            host.settle()
            assertFalse(capture)
            layer.active = first
            host.settle()
            assertTrue("A fresh entry starts capture again", capture)
            layer.active = null
            host.settle()
            assertFalse(capture)

            assertSame("Capture changes must preserve page identity", originalPage, pageIdentity)
            assertEquals("Only the capture wrapper recomposes", 1, pageCommits)
            assertEquals(1, pageMounts)
            assertEquals(0, pageDisposals)
        } finally { host.close() }
        assertEquals(1, pageDisposals)
    }

    @Test fun nestedMenuCapturesSubscribeOnlyToTheirOwnMountedConsumer() = runBlocking {
        val host = Host(this)
        val outer = ChatMenuLayerState<CaptureOwner>()
        val inner = ChatMenuLayerState<CaptureOwner>()
        val outerOwner = CaptureOwner()
        val innerOwner = CaptureOwner()
        var outerCapture = false
        var innerCapture = false
        var pages = 0
        var identity: Any? = null
        val page: @Composable () -> Unit = {
            val instance = remember { Any() }
            SideEffect { pages++; identity = instance }
        }
        try {
            host.composition.setContent {
                ChatMenuCaptureContent(outer) { capturingOuter ->
                    SideEffect { outerCapture = capturingOuter }
                    ChatMenuCaptureContent(inner) { capturingInner ->
                        SideEffect { innerCapture = capturingInner }
                        page()
                    }
                }
            }
            host.settle()
            val originalPage = identity
            assertFalse(outerCapture)
            assertFalse(innerCapture)
            inner.active = innerOwner
            host.settle()
            assertTrue(innerCapture)
            assertFalse("Opening a chat menu must not capture the outer drawer host", outerCapture)
            outer.active = outerOwner
            host.settle()
            assertTrue(innerCapture)
            assertTrue(outerCapture)
            inner.active = null
            host.settle()
            assertFalse(innerCapture)
            assertTrue("Closing the inner menu must not stop the outer consumer", outerCapture)
            outer.active = null
            host.settle()
            assertFalse(innerCapture)
            assertFalse(outerCapture)
            assertSame(originalPage, identity)
            assertEquals("Nested capture switches must not rebuild the page", 1, pages)
        } finally { host.close() }
    }
}
