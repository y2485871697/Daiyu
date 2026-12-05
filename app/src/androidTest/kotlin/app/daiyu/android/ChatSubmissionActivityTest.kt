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
    private lateinit var userBounds: androidx.compose.ui.geometry.Rect
    private lateinit var composerBounds: androidx.compose.ui.geometry.Rect
    private fun assertStableGeometry() {
        val automatic = ui.mainClock.autoAdvance
        ui.mainClock.autoAdvance = false
        try {
            ui.mainClock.advanceTimeByFrame(); ui.waitForIdle()
            awaitNativeWindowDraw(activity.window.decorView)
            val user = ui.onNodeWithTag("chat-turn:preview-user").fetchSemanticsNode().boundsInRoot
            val composer = ui.onNodeWithTag("chat-composer-surface").fetchSemanticsNode().boundsInRoot
            assertEquals("retained user must not jump", userBounds.top, user.top, 1f)
            assertEquals("retained user height must not change", userBounds.bottom, user.bottom, 1f)
            assertEquals("composer geometry must not change", composerBounds, composer)
        } finally { ui.mainClock.autoAdvance = automatic }
    }
    private val preparing = CountDownLatch(1)
    private val release = CountDownLatch(1)
    private val reject = AtomicBoolean()
    internal override fun createFixture() = RunControlFixture(instrumentation.targetContext, beforeModel = {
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
        userBounds = ui.onNodeWithTag("chat-turn:preview-user").fetchSemanticsNode().boundsInRoot
        composerBounds = ui.onNodeWithTag("chat-composer-surface").fetchSemanticsNode().boundsInRoot
        val original = fixture.database.messages(conversation.id)
        mainThread { retainedControls(activity).onRegenerate("preview-answer") }
        assertTrue(preparing.await(5, TimeUnit.SECONDS))
        awaitControl("preview published during preparation") { state().submissionPreview?.replaceFromKey != null }
        ui.onNodeWithTag("chat-turn:preview-answer").assertDoesNotExist()
        ui.onNodeWithTag("chat-turn:preview-user").assertExists()
        assertEquals(original, fixture.database.messages(conversation.id))
        assertNull(fixture.controller.active)
        assertEquals(0, fixture.opens.get())
        ui.onNodeWithTag("regeneration-send-cancel").assertIsEnabled().assertContentDescriptionEquals("取消重新生成")
        ui.onNodeWithTag("chat-send").assertDoesNotExist()
        repeat(4) { assertStableGeometry() }
        mainThread { assertNull(state().statusText) }
        ui.onNodeWithText("正在准备重新生成…").assertDoesNotExist()
        ui.onNodeWithTag("chat-status").assertDoesNotExist()
        return conversation to original
    }

    fun testRegenerationHidesReplyWhilePreparingAndRestoresItOnRejection() {
        reject.set(true)
        val (conversation, original) = regenerateBeforeReceipt()
        release.countDown()
        awaitControl("preparation rejection") { !fixture.controller.dataBusy && fixture.controller.regenerationPreview() == null }
        ui.waitUntil(5_000) { ui.onAllNodesWithTag("chat-turn:preview-answer").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(original, fixture.database.messages(conversation.id))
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
    fun testRegenerationCancelPreservesHistoryAndRejectsControlsFromThePreviousAttempt() {
        val (conversation, original) = regenerateBeforeReceipt()
        val stale = checkNotNull(fixture.controller.regenerationPreview())
        ui.onNodeWithTag("regeneration-send-cancel").performClick()
        awaitControl("cancellation fenced") { fixture.controller.regenerationPreview()?.cancelling == true }
        ui.onNodeWithTag("regeneration-send-cancel").assertIsNotEnabled()
        release.countDown()
        awaitControl("cancel drained") { !fixture.controller.dataBusy && fixture.controller.regenerationPreview() == null }
        assertEquals(original, fixture.database.messages(conversation.id))
        assertEquals(0, fixture.opens.get())
        assertFalse(fixture.controller.cancelRegeneration(stale))
        ui.onNodeWithTag("chat-turn:preview-answer").assertExists()
        assertStableGeometry()
    }

}
