package app.daiyu.android

import androidx.compose.ui.test.*
import app.daiyu.android.domain.*
import app.daiyu.android.ui.screens.chat.conversation.ChatScreenState
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Hold real model preparation before SQLite acceptance; UI feedback must not wait for it. */
class ChatSubmissionActivityTest : WiredActivityTestCase() {
    override val requiresWindowDraw: Boolean = true
    private lateinit var composerBounds: androidx.compose.ui.geometry.Rect
    private fun assertStableGeometry() {
        val automatic = ui.mainClock.autoAdvance
        ui.mainClock.autoAdvance = false
        try {
            ui.mainClock.advanceTimeByFrame(); ui.waitForIdle()
            awaitNativeWindowDraw(activity.window.decorView)
            val user = ui.onNodeWithTag("chat-turn:preview-user").fetchSemanticsNode().boundsInRoot
            val composer = ui.onNodeWithTag("chat-composer-surface").fetchSemanticsNode().boundsInRoot
            val nearComposer = 140 * activity.resources.displayMetrics.density
            assertTrue("Retained question must land beside the composer, with no removed reply space: $user / $composer",
                composer.top - user.bottom in 0f..nearComposer)
            ui.onNodeWithTag("revision-tail-space").assertDoesNotExist()
            assertEquals("composer geometry must not change", composerBounds, composer)
        } finally { ui.mainClock.autoAdvance = automatic }
    }
    private val preparing = CountDownLatch(1)
    private val release = CountDownLatch(1)
    private val reject = AtomicBoolean()
    private val cancelContext = AtomicBoolean()
    private val afterSend = java.util.concurrent.atomic.AtomicReference<(() -> Unit)?>(null)
    internal override fun createFixture() = RunControlFixture(instrumentation.targetContext,
        contextPreparationFactory = { context, service ->
            if (cancelContext.get()) throw java.util.concurrent.CancellationException("fixture_context_cancelled")
            app.daiyu.android.context.ProductionContextPreparation.create(context, service)
        }, afterSendRowsWritten = { afterSend.get()?.invoke() }, beforeModel = {
        preparing.countDown()
        check(release.await(30, TimeUnit.SECONDS))
        check(!reject.get()) { "test preparation rejection" }
    })
    override fun tearDown() { release.countDown(); super.tearDown() }
    private fun state() = MainActivity::class.java.declaredMethods
        .single { it.name == "getChatState" && it.parameterCount == 0 }
        .apply { isAccessible = true }.invoke(activity) as ChatScreenState
    private fun field(name: String) = MainActivity::class.java.getDeclaredField(name)
        .apply { isAccessible = true }.get(activity)

    private fun regenerateBeforeReceipt(): Pair<Conversation, List<Pair<Long, Message>>> {
        val conversation = fixture.database.create("default")
        val earlier = Message(MessageId("earlier-user"), conversation.id, RunId("earlier-run"), Message.USER_ROLE,
            listOf(MessageBlock.Text("earlier", "earlier question")), RunStatus.COMPLETED)
        val earlierAnswer = earlier.copy(id = MessageId("earlier-answer"), role = Message.ASSISTANT_ROLE,
            blocks = listOf(MessageBlock.Text("earlier-answer", List(30) { "earlier history line $it" }.joinToString("\n"))),
            status = RunStatus.RUNNING)
        fixture.database.send(earlier, earlierAnswer, expectedAssistantId = "default",
            replyIdentity = app.daiyu.android.assistants.AssistantReplyIdentity("default", "固定历史助手"))
        fixture.database.save(earlierAnswer.copy(status = RunStatus.COMPLETED))
        val user = Message(MessageId("preview-user"), conversation.id, RunId("preview-run"), Message.USER_ROLE,
            listOf(MessageBlock.Text("body", "original question")), RunStatus.COMPLETED)
        val answer = user.copy(id = MessageId("preview-answer"), role = Message.ASSISTANT_ROLE,
            blocks = listOf(MessageBlock.Text("answer", List(6) { "original answer line $it" }.joinToString("\n"))), status = RunStatus.RUNNING)
        fixture.database.send(user, answer)
        fixture.database.save(answer.copy(status = RunStatus.COMPLETED))
        mainThread { activity.select(conversation) }
        awaitControl("message snapshot") { field("messageActionSnapshot") != null && !fixture.controller.dataBusy }
        ui.onNodeWithTag("chat-turn:preview-answer").assertExists()
        awaitControl("frozen historical identity") { state().turns.filterIsInstance<app.daiyu.android.ui.screens.chat.conversation.ChatTurnUi.Assistant>()
            .any { it.id == "earlier-answer" && it.assistantIdentity?.name == "固定历史助手" } }
        ui.waitUntil(5_000) { ui.onNodeWithTag("chat-turn:preview-user").isDisplayed() &&
            ui.onNodeWithTag("chat-turn:preview-answer").isDisplayed() }
        val automatic = ui.mainClock.autoAdvance
        ui.mainClock.autoAdvance = false
        try {
            ui.mainClock.advanceTimeByFrame(); ui.waitForIdle()
            awaitNativeWindowDraw(activity.window.decorView)
        } finally { ui.mainClock.autoAdvance = automatic }
        composerBounds = ui.onNodeWithTag("chat-composer-surface").fetchSemanticsNode().boundsInRoot
        val original = fixture.database.messages(conversation.id)
        mainThread { retainedControls(activity).onRegenerate("preview-answer") }
        awaitUniqueTag("regenerate-confirm-dialog")
        node("dialog-confirm").assertIsEnabled().performClick()
        assertTrue(preparing.await(5, TimeUnit.SECONDS))
        awaitControl("preview published during preparation") { state().submissionPreview?.replaceFromKey != null }
        ui.onNodeWithTag("chat-turn:preview-answer").assertDoesNotExist()
        ui.onNodeWithTag("chat-turn:preview-user").assertExists()
        assertEquals(original.dropLast(1), fixture.database.messages(conversation.id))
        assertNull(fixture.controller.active)
        assertEquals(0, fixture.opens.get())
        ui.onNodeWithTag("regeneration-pause").assertIsEnabled().assertContentDescriptionEquals("暂停")
        ui.onNodeWithTag("chat-send").assertDoesNotExist()
        repeat(4) { assertStableGeometry() }
        mainThread { assertNull(state().progressText) }
        ui.onNodeWithText("正在准备重新生成…").assertDoesNotExist()
        ui.onNodeWithTag("chat-status").assertDoesNotExist()
        return conversation to original
    }

    fun testContextCancellationUsesRequestFailureDividerWithoutAReplyOrReconnect() {
        cancelContext.set(true)
        val detail = "上下文准备已取消"
        val draft = "保留这条未发送草稿"
        val conversations = fixture.database.conversations()
        ui.onNodeWithTag("chat-draft").performTextInput(draft)
        ui.onNodeWithTag("chat-send").assertIsEnabled().performClick()
        awaitControl("preflight failure restored the draft") {
            state().localSendFailure?.details == detail && state().submissionPreview == null && state().composer.text == draft
        }
        ui.onNodeWithTag("chat-status").assertDoesNotExist()
        ui.onNodeWithText(detail).assertDoesNotExist()
        ui.onNodeWithText("请求失败").assertIsDisplayed().performClick()
        ui.onNodeWithText("错误详情").assertIsDisplayed()
        ui.onNodeWithText(detail).assertIsDisplayed()
        ui.onNodeWithTag("timeline-close").performClick()
        assertEquals(conversations, fixture.database.conversations())
        assertEquals(draft, fixture.database.draft())
        assertEquals(0, fixture.opens.get())
        mainThread { assertTrue(state().timeline.none { it is app.daiyu.android.timeline.ChatTimelineEntry.Reconnect }) }
        val other = fixture.database.create("default")
        mainThread { activity.select(other) }
        awaitControl("failure is not inherited by another conversation") {
            state().conversationKey == other.id.value && state().localSendFailure == null
        }
        ui.onNodeWithText("请求失败").assertDoesNotExist()
    }

    fun testRegenerationKeepsDurableCutOnRejectedSend() {
        reject.set(true)
        val (conversation, original) = regenerateBeforeReceipt()
        release.countDown()
        awaitControl("preparation rejection leaves cut in place") { !fixture.controller.dataBusy && fixture.controller.regenerationPreview(conversation.id) == null }
        ui.onNodeWithTag("chat-turn:preview-answer").assertDoesNotExist()
        assertEquals(original.dropLast(1), fixture.database.messages(conversation.id))
        assertEquals(0, fixture.opens.get())
    }

    fun testAcceptedRegenerationReplacesPreviewOnlyAfterExactNewReplyIsPublished() {
        val session = fixture.session(holdSeconds = 120)
        val (conversation, _) = regenerateBeforeReceipt()
        release.countDown()
        assertTrue(session.entered.await(5, TimeUnit.SECONDS))
        val owner = checkNotNull(fixture.controller.active)
        awaitControl("exact regenerated owner displayed") { state().turns.any { it.id == owner.id.value } }
        ui.onNodeWithTag("chat-turn:preview-answer").assertDoesNotExist()
        ui.onNodeWithTag("chat-turn:${owner.id.value}").assertExists()
        repeat(4) {
            assertStableGeometry()
            mainThread {
                val replies = state().turns.filterIsInstance<app.daiyu.android.ui.screens.chat.conversation.ChatTurnUi.Assistant>()
                assertEquals("固定历史助手", replies.single { it.id == "earlier-answer" }.assistantIdentity?.name)
                assertEquals(fixture.database.replyIdentity(owner), replies.single { it.id == owner.id.value }.assistantIdentity)
                assertNotNull(replies.single { it.id == owner.id.value }.assistantIdentity)
            }
            ui.onNodeWithTag("chat-control").assertContentDescriptionEquals("暂停").assertIsEnabled()
            ui.onNodeWithTag("chat-send").assertDoesNotExist()
        }
        assertFalse(fixture.database.messages(conversation.id).any { it.second.id.value == "preview-answer" })
        assertEquals(1, fixture.opens.get())
        session.release.countDown()
        awaitControl("regenerated run finished") { fixture.controller.active == null }
    }
    fun testPauseBeforeModelPreparationDoesNotCancelOrRestoreTheCut() {
        val session = fixture.session(holdSeconds = 120)
        val (conversation, original) = regenerateBeforeReceipt()
        val stale = checkNotNull(fixture.controller.regenerationPreview(conversation.id))
        ui.onNodeWithTag("regeneration-pause").performClick()
        awaitControl("pause recorded for exact replacement") { fixture.controller.regenerationPreview(conversation.id)?.pausing == true }
        ui.onNodeWithTag("regeneration-pause").assertIsNotEnabled()
        assertEquals(original.dropLast(1), fixture.database.messages(conversation.id))
        release.countDown()
        awaitControl("replacement pauses before first model request") {
            val owner = fixture.controller.active
            owner != null && fixture.controller.runState(owner)?.phase == app.daiyu.android.domain.runtime.ExecutionPhase.PAUSED && !fixture.controller.dataBusy
        }
        val owner = checkNotNull(fixture.controller.active)
        assertEquals(owner.id, fixture.database.messages(conversation.id).last().second.id)
        assertEquals(original.dropLast(1), fixture.database.messages(conversation.id).dropLast(1))
        assertEquals(0, fixture.opens.get())
        ui.onNodeWithTag("chat-turn:preview-answer").assertDoesNotExist()
        ui.onNodeWithTag("chat-control").assertContentDescriptionEquals("继续").performClick()
        assertTrue(session.entered.await(5, TimeUnit.SECONDS))
        assertFalse(fixture.controller.pauseRegeneration(stale))
        assertEquals(1, fixture.opens.get())
        session.release.countDown()
        awaitControl("resumed replacement completed") { fixture.controller.active == null }
    }

    fun testEditedSendClearsComposerBeforePreparationAndRestoresExactEditOnRejection() {
        reject.set(true)
        val conversation = fixture.database.create("default")
        val user = Message(MessageId("edit-user"), conversation.id, RunId("edit-run"), Message.USER_ROLE,
            listOf(MessageBlock.Text("question", "original edit question")), RunStatus.COMPLETED)
        val answer = user.copy(id = MessageId("edit-answer"), role = Message.ASSISTANT_ROLE,
            blocks = listOf(MessageBlock.Text("answer", "original edit answer")), status = RunStatus.RUNNING)
        fixture.database.send(user, answer)
        fixture.database.save(answer.copy(status = RunStatus.COMPLETED))
        val before = fixture.database.messages(conversation.id)
        mainThread { activity.select(conversation) }
        awaitControl("edit snapshot ready") { field("messageActionSnapshot") != null && !fixture.controller.dataBusy }
        mainThread { retainedControls(activity).onTextChange("independent draft"); retainedControls(activity).onEditUser(user.id.value) }
        awaitControl("inline edit ready") { state().composer.text == "original edit question" && !fixture.controller.dataBusy }
        mainThread {
            retainedControls(activity).onTextChange("edited question")
            retainedControls(activity).onSend("edited question")
        }
        assertTrue(preparing.await(5, TimeUnit.SECONDS))
        awaitControl("edit preview replaces composer immediately") {
            state().composer.text.isEmpty() && state().submissionPreview?.text == "edited question"
        }
        ui.mainClock.advanceTimeBy(300)
        ui.waitUntil(5_000) { ui.onAllNodesWithTag("chat-turn:edit-answer").fetchSemanticsNodes().isEmpty() }
        ui.onNodeWithTag("chat-send-preview").assertExists()
        assertEquals(before, fixture.database.messages(conversation.id))
        assertEquals(0, fixture.opens.get())
        release.countDown()
        awaitControl("rejection restores edited composer") {
            !fixture.controller.dataBusy && state().composer.text == "edited question" && state().submissionPreview == null
        }
        ui.onNodeWithTag("chat-turn:edit-answer").assertExists()
        assertEquals(before, fixture.database.messages(conversation.id))
        assertEquals("independent draft", fixture.database.conversations().single { it.id == conversation.id }.draft)
        assertEquals(0, fixture.opens.get())
    }

    fun testRegenerationCommitBoundaryRetainsPauseUntilRunnerPublication() {
        val (conversation, _) = regenerateBeforeReceipt()
        val tokenField = ChatController::class.java.getDeclaredField("preparation").apply { isAccessible = true }
        val token = checkNotNull(tokenField.get(fixture.controller))
        val committing = token.javaClass.getDeclaredField("committing").apply { isAccessible = true }
        val paused = token.javaClass.getDeclaredField("pauseAfterCommit").apply { isAccessible = true }
        val preview = checkNotNull(fixture.controller.regenerationPreview(conversation.id))
        val pauseRecorded = CountDownLatch(1)
        afterSend.set {
            controlMain {
                assertTrue("Pause must occur inside the real commit gate", committing.getBoolean(token))
                assertNull(fixture.controller.active)
                assertTrue(fixture.controller.pauseRegeneration(preview))
                assertTrue(paused.getBoolean(token))
                assertTrue(checkNotNull(fixture.controller.regenerationPreview(conversation.id)).pausing)
                assertEquals(0, fixture.opens.get())
            }
            pauseRecorded.countDown()
        }
        release.countDown()
        assertTrue("Real SQLite writes reach the pause boundary", pauseRecorded.await(5, TimeUnit.SECONDS))
        awaitControl("committed regeneration runner observes pause") {
            fixture.controller.active?.let { fixture.controller.runState(it)?.pauseRequested } == true
        }
        val owner = checkNotNull(fixture.controller.active)
        assertEquals(conversation.id, owner.conversationId)
        assertTrue(fixture.database.messages(conversation.id).any { it.second.id == owner.id })
        assertFalse(fixture.database.messages(conversation.id).any { it.second.id.value == "preview-answer" })
        assertEquals(0, fixture.opens.get())
        mainThread { assertTrue(fixture.controller.stop(owner)) }
        awaitControl("paused committed run drained") { fixture.controller.active == null && !fixture.controller.dataBusy }
    }

    fun testRegenerationFirstDrawAfterCutLandsOnRetainedQuestionAndDoesNotHop() {
        val session = fixture.session(holdSeconds = 120)
        val conversation = fixture.database.create("default")
        fun append(id: String, question: String, lines: Int): Message {
            val user = Message(MessageId("$id-user"), conversation.id, RunId("$id-run"), Message.USER_ROLE,
                listOf(MessageBlock.Text("question", question)), RunStatus.COMPLETED)
            val answer = user.copy(id = MessageId("$id-answer"), role = Message.ASSISTANT_ROLE,
                blocks = listOf(MessageBlock.Text("answer", List(lines) { "$id reply line $it" }.joinToString("\n"))),
                status = RunStatus.RUNNING)
            fixture.database.send(user, answer)
            fixture.database.save(answer.copy(status = RunStatus.COMPLETED))
            return user
        }
        append("previous", "上一轮问题", 90)
        val retained = append("selected", "再来一个", 100)
        val original = fixture.database.messages(conversation.id)
        mainThread { activity.select(conversation) }
        awaitControl("regeneration history ready") {
            field("messageActionSnapshot") != null && !fixture.controller.dataBusy && state().turns.size == 4
        }
        val question = ui.onNodeWithTag("chat-turn:${retained.id.value}")
        val oldReplyTag = "chat-turn:selected-answer"
        val oldReply = ui.onNodeWithTag(oldReplyTag)
        val list = ui.onNodeWithTag("chat-messages")
        val composer = ui.onNodeWithTag("chat-composer-surface")
        val selected = ui.runOnIdle {
            state().turns.filterIsInstance<app.daiyu.android.ui.screens.chat.conversation.ChatTurnUi.Assistant>()
                .single { it.id == "selected-answer" }
        }
        val regenerate = ui.onNodeWithTag("message-regenerate:${selected.actionKey}")
        list.performScrollToIndex(3)
        regenerate.scrollToVisible().assertIsDisplayed().assertIsEnabled()
        val automatic = ui.mainClock.autoAdvance
        ui.mainClock.autoAdvance = false
        try {
            fun drawNextFrame() {
                ui.mainClock.advanceTimeByFrame()
                ui.waitForIdle()
                awaitNativeWindowDraw(activity.window.decorView)
            }
            drawNextFrame()
            oldReply.assertIsDisplayed()
            question.assertIsNotDisplayed()
            val oldReplyTop = oldReply.fetchSemanticsNode().positionInRoot.y
            val fadeTolerance = 8 * activity.resources.displayMetrics.density
            val composerBefore = composer.fetchSemanticsNode().boundsInRoot
            val tolerance = 140 * activity.resources.displayMetrics.density
            fun assertLanded(phase: String) {
                assertTrue("$phase: retained question must be visible without waiting for another scroll", question.isDisplayed())
                val questionBounds = question.fetchSemanticsNode().boundsInRoot
                val viewport = list.fetchSemanticsNode().boundsInRoot
                val composerBounds = composer.fetchSemanticsNode().boundsInRoot
                assertTrue("$phase: retained question must be in front of the composer: $questionBounds / $viewport / $composerBounds",
                    questionBounds.bottom > viewport.top && questionBounds.top < viewport.bottom &&
                        composerBounds.top - questionBounds.bottom in 0f..tolerance)
                assertEquals("$phase: the composer must not move", composerBefore, composerBounds)
            }
            regenerate.performClick()
            awaitUniqueTag("regenerate-confirm-dialog")
            node("dialog-confirm").assertIsEnabled().performClick()
            ui.waitUntil(5_000) {
                drawNextFrame()
                val fadingReply = ui.onAllNodesWithTag(oldReplyTag).fetchSemanticsNodes().singleOrNull()
                if (fadingReply != null) {
                    assertEquals("The fading old reply must not be scrolled into alignment", oldReplyTop,
                        fadingReply.positionInRoot.y, fadeTolerance)
                }
                // The preview projects the cut before MainActivity reloads its raw rows. Verify
                // the real SQLite cut separately while the model request is still held below.
                var replacementProjected = false
                controlMain { replacementProjected = state().submissionPreview?.replaceFromKey == selected.listKey }
                val firstAfterCut = replacementProjected && fadingReply == null
                // Do not wait for the question to become visible: that would accept a late correction.
                if (firstAfterCut) assertLanded("first frame after the old reply exits")
                firstAfterCut
            }
            assertTrue("Preparation is held before the model request", preparing.await(5, TimeUnit.SECONDS))
            assertEquals(0, fixture.opens.get())
            assertEquals(original.dropLast(1), fixture.database.messages(conversation.id))
            repeat(5) { drawNextFrame(); assertLanded("waiting for replacement frame $it") }

            release.countDown()
            val open = ui.onNodeWithTag("chat-control")
            ui.waitUntil(5_000) {
                drawNextFrame()
                assertLanded("handoff before any reply text")
                session.entered.count == 0L && open.isDisplayed()
            }
            repeat(5) { drawNextFrame(); assertLanded("accepted replacement frame $it") }
            oldReply.assertDoesNotExist()
            assertEquals(1, fixture.opens.get())
        } finally {
            ui.mainClock.autoAdvance = automatic
            release.countDown()
            session.release.countDown()
        }
        awaitControl("regenerated run finishes") { fixture.controller.active == null }
    }

    fun testRegeneratingTallAnswerRestoresARetainedQuestionInsteadOfAnEmptyPlaceholderViewport() {
        fun phase(name: String) { android.util.Log.i("DaiyuFormalPhase", "retained-tall-question:$name") }
        phase("seed")
        val conversation = fixture.database.create("default")
        val user = Message(MessageId("tall-user"), conversation.id, RunId("tall-run"), Message.USER_ROLE,
            listOf(MessageBlock.Text("question", "保留的问题不能变成白屏")), RunStatus.COMPLETED)
        val answer = user.copy(id = MessageId("tall-answer"), role = Message.ASSISTANT_ROLE,
            blocks = listOf(MessageBlock.Text("answer", List(140) { "旧回复长正文第$it 行" }.joinToString("\n"))),
            status = RunStatus.RUNNING)
        fixture.database.send(user, answer)
        fixture.database.save(answer.copy(status = RunStatus.COMPLETED))
        val original = fixture.database.messages(conversation.id)
        phase("select")
        mainThread { activity.select(conversation) }
        awaitControl("tall history ready") {
            field("messageActionSnapshot") != null && !fixture.controller.dataBusy &&
                state().turns.map { it.id } == listOf(user.id.value, answer.id.value)
        }
        val automatic = ui.mainClock.autoAdvance
        ui.mainClock.autoAdvance = false
        try {
            phase("position-old-answer")
            ui.onNodeWithTag("chat-messages").performScrollToIndex(1)
            ui.mainClock.advanceTimeByFrame()
            ui.onNodeWithTag("chat-turn:tall-answer").assertIsDisplayed()
            ui.onNodeWithTag("chat-turn:tall-user").assertIsNotDisplayed()
            phase("regenerate")
            controlMain { retainedControls(activity).onRegenerate("tall-answer") }
            awaitUniqueTag("regenerate-confirm-dialog")
            node("dialog-confirm").assertIsEnabled().performClick()
            assertTrue("Tall regeneration reached model preparation", preparing.await(5, TimeUnit.SECONDS))
            phase("preview-viewport")
            val oldReply = ui.onNodeWithTag("chat-turn:tall-answer")
            val retained = ui.onNodeWithTag("chat-turn:tall-user")
            ui.waitUntil(5_000) {
                ui.mainClock.advanceTimeByFrame()
                !oldReply.isDisplayed() && retained.isDisplayed()
            }
            val firstLanding = retained.fetchSemanticsNode().boundsInRoot
            repeat(5) {
                ui.mainClock.advanceTimeByFrame(); ui.waitForIdle()
                awaitNativeWindowDraw(activity.window.decorView)
                assertEquals("Retained question must not hop after the first landing", firstLanding,
                    retained.fetchSemanticsNode().boundsInRoot)
            }
            oldReply.assertDoesNotExist()
            ui.onNodeWithTag("regeneration-pause").assertIsEnabled()
            phase("native-draw")
            ui.mainClock.advanceTimeByFrame()
            ui.waitForIdle()
            awaitNativeWindowDraw(activity.window.decorView)
            val list = ui.onNodeWithTag("chat-messages").fetchSemanticsNode().boundsInRoot
            val question = ui.onNodeWithTag("chat-turn:tall-user").fetchSemanticsNode().boundsInRoot
            assertTrue("A retained question must intersect the actual viewport", question.bottom > list.top && question.top < list.bottom)
            // The lazy list extends behind the floating header and composer.
            val header = ui.onNodeWithTag("chat-top-bar").fetchSemanticsNode().boundsInRoot
            val composer = ui.onNodeWithTag("chat-composer-surface").fetchSemanticsNode().boundsInRoot
            val visibleTop = maxOf(list.top, header.bottom)
            assertTrue("A short history starts below the header: $question / $header / $list",
                question.top - visibleTop in 0f..(32 * activity.resources.displayMetrics.density))
            assertTrue("The retained question must clear the composer: $question / $composer",
                question.bottom <= minOf(list.bottom, composer.top))
            ui.onNodeWithTag("revision-tail-space").assertDoesNotExist()
        } finally { ui.mainClock.autoAdvance = automatic }
        assertEquals(original.dropLast(1), fixture.database.messages(conversation.id))
        assertEquals(0, fixture.opens.get())
        phase("reject")
        reject.set(true)
        release.countDown()
        awaitControl("rejected tall regeneration retains committed cut") { !fixture.controller.dataBusy && state().submissionPreview == null }
        assertEquals(original.dropLast(1), fixture.database.messages(conversation.id))
        assertEquals(0, fixture.opens.get())
        phase("complete")
    }

}
