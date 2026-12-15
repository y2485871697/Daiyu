package app.daiyu.android.ui.screens.chat.conversation

import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import app.daiyu.android.WiredActivityTestCase
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.ui.app.AgentAppTheme

class MessageRevisionExitTest : WiredActivityTestCase(object : MotionDurationScale {
    override val scaleFactor = 1f
}) {
    override val requiresWindowDraw = true

    fun testPageHandoffPreservesMarkdownFrontierAndRechecksDisplayChanges() {
        val motion = MarkdownTypingState(emptyList())
        val source = MarkdownTypingSource("part", "abcdef")
        val part = MarkdownTypingPart(source, 6)
        fun bind(value: MarkdownTypingPart, prefix: Int = 0, terminal: Boolean = false) =
            checkNotNull(motion.update(listOf(value), 0, !terminal, terminal, reopenedPrefix = prefix))
        val first = bind(part)
        motion.finish(first, 3)
        motion.detach(first)
        val resumed = bind(part.copy())
        assertEquals(3, motion.visible(resumed))
        assertEquals(3, resumed.start)
        repeat(20) { assertSame(resumed, bind(part.copy())) }
        val restored = bind(part, 5)
        assertEquals(5, motion.visible(restored))
        val parsed = bind(part.copy(displayed = "abXYef"))
        assertNotSame(restored, parsed)
        assertEquals("abXYef", parsed.parts.single().displayed)
        val done = bind(parsed.parts.single(), terminal = true)
        assertTrue(done.terminal)
        assertFalse(done.streaming)
        assertEquals(motion.visible(parsed), motion.visible(done))
        val appended = bind(MarkdownTypingPart(source.copy(text = "abcdefgh"), 8))
        assertEquals(8, appended.total)
        assertTrue(motion.visible(appended) < appended.total)
    }

    fun testReturnReceiptReusesExactComparisonAndRejectsSameKeyChanges() {
        var comparisons = 0
        fun reply(text: String): ChatTurnUi.Assistant {
            val content = object : AbstractList<MessageContentUi>() {
                override val size = 1
                override fun get(index: Int) = if (index == 0) MessageContentUi.Text("part", text)
                    else throw IndexOutOfBoundsException()
                override fun equals(other: Any?): Boolean {
                    comparisons++
                    return super.equals(other)
                }
                override fun hashCode(): Int = error("Do not hash reply payloads")
            }
            return ChatTurnUi.Assistant("same-key", content = content)
        }
        val original = reply("one")
        val copy = reply("one")
        val changed = reply("two")
        val receipt = ReplyRowReceipt().apply {
            ready = original; resumeSectionsLaidOut = original; revealed = original
        }
        val section = SectionReplies(original, copy)
        assertEquals(section, SectionReplies(original, copy))
        assertEquals(section.hashCode(), SectionReplies(original, copy).hashCode())
        assertFalse(section == SectionReplies(original, original))
        assertFalse(section == SectionReplies(copy, copy))
        assertSame(copy, section.owner)
        assertEquals(ReplySnapshotKey(original), ReplySnapshotKey(original))
        assertFalse(ReplySnapshotKey(original) == ReplySnapshotKey(copy))
        assertEquals(ReplySnapshotKey(copy).hashCode(), ReplySnapshotKey(copy).hashCode())
        assertEquals(0, comparisons)
        repeat(100) {
            receipt.ready = copy; receipt.revealed = copy; receipt.resumeSectionsLaidOut = copy
            assertTrue(receipt.readyFor(copy))
            assertTrue(receipt.laidOutFor(copy))
            assertTrue(receipt.revealedFor(copy))
        }
        assertEquals(1, comparisons)
        repeat(100) {
            assertFalse(receipt.readyFor(changed))
            assertFalse(receipt.laidOutFor(changed))
            assertFalse(receipt.revealedFor(changed))
        }
        assertEquals(2, comparisons)
        receipt.ready = changed
        assertTrue(receipt.readyFor(changed))
        assertFalse(receipt.readyFor(original))
        assertFalse(receipt.revealedFor(changed))
        assertTrue(receipt.laidOutFor(original))
        receipt.revealed = null
        assertFalse(receipt.revealedFor(copy))

        // Clearance belongs to the mounted viewport but uses its row's exact checks.
        val clearance = mutableStateOf<ChatTurnUi.Assistant?>(original, receipt.revision)
        val control = ReplyPresentationControl(original.listKey, initiallyLive = true)
        control.setSettled(original, true)
        val before = comparisons
        repeat(100) {
            assertTrue(receipt.laidOutFor(copy))
            assertTrue(receipt.revision.equivalent(clearance.value, copy))
            clearance.value = copy
            assertFalse(control.pending(copy))
            control.setSettled(copy, true)
            assertTrue(control.canReleaseDetachedControls(copy))
        }
        assertEquals(before + 2, comparisons) // One exact check per independent owner.
        assertFalse(receipt.revision.equivalent(clearance.value, changed))
        assertTrue(control.pending(changed))
        assertFalse(control.canReleaseDetachedControls(changed))
        control.confirmTerminalDraw(original)
        assertTrue(control.hasTerminalDrawReceipt(copy))
        assertFalse(control.hasTerminalDrawReceipt(changed))
        assertTrue(control.pending(changed))
        clearance.value = changed
        assertTrue(clearance.value === changed)
    }

    private fun countedRows(row: ChatTurnUi, comparisons: java.util.concurrent.atomic.AtomicInteger): List<ChatTurnUi> =
        object : AbstractList<ChatTurnUi>() {
            override val size = 1
            override fun get(index: Int) = if (index == 0) row else throw IndexOutOfBoundsException()
            override fun equals(other: Any?): Boolean {
                if (other !== this && other is List<*>) comparisons.incrementAndGet()
                return super.equals(other)
            }
            override fun hashCode(): Int { comparisons.incrementAndGet(); return super.hashCode() }
        }

    fun testReturnListEntrySkipsHistoryEqualityAndShowsSameKeyUpdate() {
        val comparisons = java.util.concurrent.atomic.AtomicInteger()
        fun snapshot(row: ChatTurnUi) = countedRows(row, comparisons)
        val first = ChatTurnUi.Assistant("same-id", finalText = "before")
        var rows by mutableStateOf(snapshot(first), androidx.compose.runtime.referentialEqualityPolicy())
        var active by mutableStateOf(true)
        val actions = ChatScreenActions()
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                androidx.compose.runtime.CompositionLocalProvider(
                    app.daiyu.android.ui.navigation.LocalPageContentActive provides active,
                ) {
                    val projected = rememberProjectedTurns(ChatScreenState("chat", turns = rows))
                    ChatMessageList(projected, actions, scrollRequest = ChatScrollRequest(1), turnExtras = { row ->
                        androidx.compose.foundation.text.BasicText("delivered:${row.finalText}",
                            Modifier.testTag("delivered:${row.finalText}"))
                    })
                }
            }
        } }
        ui.waitForIdle()
        ui.onNodeWithTag("delivered:before", useUnmergedTree = true).assertExists()
        comparisons.set(0)
        mainThread { active = false }
        ui.waitForIdle()
        mainThread { rows = snapshot(first.copy()); active = true }
        ui.waitForIdle()
        mainThread { rows = snapshot(first.copy(finalText = "after")) }
        ui.waitForIdle()
        ui.onNodeWithTag("delivered:after", useUnmergedTree = true).assertExists()
        ui.onNodeWithTag("delivered:before", useUnmergedTree = true).assertDoesNotExist()
        assertEquals(0, comparisons.get())
    }

    fun testReturnProjectionUsesNewestEqualRowsWithoutReadingToolPayloads() {
        val comparisons = java.util.concurrent.atomic.AtomicInteger()
        fun snapshot(row: ChatTurnUi) = countedRows(row, comparisons)
        val first = ChatTurnUi.Assistant("same-id", finalText = "initial")
        val initial = snapshot(first)
        var rows by mutableStateOf(initial, androidx.compose.runtime.referentialEqualityPolicy())
        var shown: List<ChatTurnUi>? = null
        mainThread { activity.setContent {
            val projection = rememberProjectedTurns(ChatScreenState("chat", turns = rows))
            SideEffect { shown = projection }
        } }
        ui.waitForIdle()
        assertSame(initial, shown)
        comparisons.set(0)
        val equalCopy = snapshot(first.copy())
        assertEquals(TurnSnapshotKey(initial), TurnSnapshotKey(initial))
        assertEquals(TurnSnapshotKey(initial).hashCode(), TurnSnapshotKey(initial).hashCode())
        assertFalse(TurnSnapshotKey(initial) == TurnSnapshotKey(equalCopy))
        mainThread { rows = equalCopy }
        ui.waitForIdle()
        assertSame(equalCopy, shown)
        val updated = snapshot(first.copy(finalText = "arrived while covered"))
        mainThread { rows = updated }
        ui.waitForIdle()
        assertSame(updated, shown)
        assertEquals(0, comparisons.get())
    }

    fun testReturnKeepsLatestCommittedHistoryWithoutDeepComparison() {
        val comparisons = java.util.concurrent.atomic.AtomicInteger()
        val first = ChatTurnUi.Assistant("answer", finalText = "already visible")
        fun history(row: ChatTurnUi): List<ChatTurnUi> = object : AbstractList<ChatTurnUi>() {
            override val size = 1
            override fun get(index: Int): ChatTurnUi = if (index == 0) row else throw IndexOutOfBoundsException()
            override fun equals(other: Any?): Boolean {
                if (other !== this && other is List<*>) comparisons.incrementAndGet()
                return super.equals(other)
            }
            override fun hashCode() = super.hashCode()
        }
        var turns by mutableStateOf(history(first), androidx.compose.runtime.referentialEqualityPolicy())
        var preview by mutableStateOf<ChatSubmissionPreview?>(null)
        var active by mutableStateOf(false)
        var exit: MessageRevisionExit? = null
        mainThread { activity.setContent {
            val revision = rememberMessageRevisionExit(turns, preview, active)
            SideEffect { exit = revision }
        } }
        ui.waitForIdle()
        val latest = first.copy()
        comparisons.set(0)
        mainThread { turns = history(latest); active = true }
        ui.waitForIdle()
        assertEquals(0, comparisons.get())
        ui.mainClock.autoAdvance = false
        try {
            mainThread {
                turns = listOf(ChatTurnUi.Assistant("replacement"))
                preview = ChatSubmissionPreview("regenerate", replaceFromKey = latest.listKey)
            }
            ui.mainClock.advanceTimeByFrame()
            assertSame(latest, checkNotNull(exit).original.single())
        } finally { ui.mainClock.autoAdvance = true }
    }

    fun testOriginalSuffixFadesTogetherBeforeEditedUserUsesSendEntrance() {
        val prefix = ChatTurnUi.User("prefix", "retained prefix")
        val original = ChatTurnUi.User("target", "original", listKey = "old:target")
        val answer = ChatTurnUi.User("answer", "old answer")
        val later = ChatTurnUi.User("later", "later message")
        val history = listOf(prefix, original, answer, later)
        var preview by mutableStateOf<ChatSubmissionPreview?>(null)
        var entrance by mutableStateOf<UserMessageEntrance?>(null)
        var exit: MessageRevisionExit? = null
        var motion: UserMessageEntranceMotion? = null
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                val revision = rememberMessageRevisionExit(history, preview, true)
                val entering = rememberUserMessageEntrance(entrance, true)
                SideEffect {
                    exit = revision; motion = entering
                    entrance?.revisionReady = revision == null
                }
                Box(Modifier.windowInsetsPadding(WindowInsets.safeDrawing)) {
                Column(Modifier.width(300.dp).background(Color.White)) {
                    val shown = revision?.original ?: submissionTurns(history, preview)
                    shown.forEach { turn ->
                        Column(Modifier.testTag("revision-row:${turn.id}").graphicsLayer {
                            alpha = if (revision != null && turn.listKey in revision.suffix) revision.alpha.value else 1f
                        }) {
                            UserTurn(turn as ChatTurnUi.User, ChatScreenActions(),
                                entrance = entering.takeUnless { revision != null })
                        }
                    }
                }
                }
            }
        } }
        ui.waitForIdle()
        ui.mainClock.autoAdvance = false
        try {
            fun ink(id: String): Float {
                val pixels = captureScreenNode(ui.onNodeWithTag("revision-row:$id"), advanceAnimationClock = false).toPixelMap()
                var total = 0f
                for (y in 0 until pixels.height) for (x in 0 until pixels.width) {
                    val color = pixels[x, y]
                    total += 3f - color.red - color.green - color.blue
                }
                return total
            }
            val before = history.associate { it.id to ink(it.id) }
            mainThread {
                preview = ChatSubmissionPreview("edited-preview", "edited", original.listKey)
                entrance = UserMessageEntrance("edited-preview").also { it.revisionReady = false }
            }
            ui.mainClock.advanceTimeByFrame()
            ui.mainClock.advanceTimeBy(80)
            val alpha = checkNotNull(exit).alpha.value
            assertTrue("exit must have intermediate opacity: $alpha", alpha in .1f.. .9f)
            assertEquals(before.getValue(prefix.id), ink(prefix.id), 2f)
            val targetRatio = ink(original.id) / before.getValue(original.id)
            assertTrue("the original bubble must visibly fade: $targetRatio", targetRatio in .05f.. .96f)
            // Screen pixels can use color-managed compositing, which is not linear in encoded RGB.
            for (turn in listOf(answer, later)) {
                val ratio = ink(turn.id) / before.getValue(turn.id)
                assertTrue("suffix ${turn.id} must visibly fade: $ratio", ratio in .05f.. .96f)
                assertEquals("suffix ${turn.id} must share exit opacity", targetRatio, ratio, .08f)
            }
            assertFalse(checkNotNull(entrance).claimed)
            ui.onNodeWithTag("revision-row:edited-preview").assertDoesNotExist()
            ui.mainClock.advanceTimeBy(160)
            ui.onNodeWithTag("revision-row:target").assertDoesNotExist()
            ui.onNodeWithTag("revision-row:answer").assertDoesNotExist()
            ui.onNodeWithTag("revision-row:later").assertDoesNotExist()
            ui.onNodeWithTag("revision-row:edited-preview").assertExists()
            ui.mainClock.advanceTimeBy(90)
            assertTrue(checkNotNull(entrance).claimed)
            assertTrue(checkNotNull(motion).progress.value in .01f.. .99f)
            ui.mainClock.advanceTimeBy(360)
            assertEquals(1f, checkNotNull(motion).progress.value, .001f)
            assertEquals(history, listOf(prefix, original, answer, later))
        } finally { ui.mainClock.autoAdvance = true }
    }

    fun testFastReceiptRetainsOriginalSuffixUntilExitFinishes() = fastReceiptRetainsOriginalSuffix(edit = true)

    fun testRegenerationFadesOriginalReplyEvenIfReceiptArrivesBeforeFade() = fastReceiptRetainsOriginalSuffix(edit = false)

    private fun fastReceiptRetainsOriginalSuffix(edit: Boolean) {
        val original = ChatTurnUi.User("user", "original", listKey = "old:user")
        val answer = ChatTurnUi.Assistant("old-answer", finalText = "old answer")
        val accepted = original.copy(text = "edited", listKey = "new:user")
        var turns by mutableStateOf<List<ChatTurnUi>>(listOf(original, answer))
        var preview by mutableStateOf<ChatSubmissionPreview?>(null)
        var displayed = emptyList<ChatTurnUi>()
        var exit: MessageRevisionExit? = null
        mainThread { activity.setContent {
            val revision = rememberMessageRevisionExit(turns, preview, true)
            SideEffect { exit = revision?.takeUnless { it.finished }; displayed = exit?.original ?: submissionTurns(turns, preview) }
        } }
        ui.waitForIdle()
        ui.mainClock.autoAdvance = false
        try {
            mainThread {
                turns = listOf(if (edit) accepted else original, ChatTurnUi.Assistant("new-answer"))
                preview = if (edit) ChatSubmissionPreview("fast", "edited", original.listKey, "new-answer", "user")
                    else ChatSubmissionPreview("fast", replaceFromKey = answer.listKey, settledAssistantId = "new-answer")
            }
            ui.mainClock.advanceTimeByFrame()
            assertEquals(listOf(original, answer), checkNotNull(exit).original)
            assertEquals(listOf(original, answer), displayed)
            mainThread { preview = null }
            ui.mainClock.advanceTimeByFrame()
            ui.mainClock.advanceTimeBy(80)
            val fading = checkNotNull(exit)
            assertEquals(edit.not(), fading.regeneration)
            assertTrue(fading.alpha.value in .1f.. .9f)
            assertEquals(if (edit) setOf(original.listKey, answer.listKey) else setOf(answer.listKey), fading.suffix)
            ui.mainClock.advanceTimeBy(240)
            assertEquals(turns, displayed)
            assertNull(exit)
        } finally { ui.mainClock.autoAdvance = true }
    }
}
