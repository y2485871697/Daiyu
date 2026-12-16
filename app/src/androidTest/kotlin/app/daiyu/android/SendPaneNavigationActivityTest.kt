package app.daiyu.android

import androidx.compose.ui.test.*
import app.daiyu.android.domain.Conversation
import app.daiyu.android.domain.MessageBlock
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Exercise the real drawer while the sending editor still owns its SQLite receipt. */
class SendPaneNavigationActivityTest : WiredActivityTestCase() {
    private val preparing = CountDownLatch(1)
    private val releasePreparation = CountDownLatch(1)
    private var reject = false

    internal override fun createFixture() = RunControlFixture(instrumentation.targetContext, beforeModel = {
        preparing.countDown()
        check(releasePreparation.await(45, TimeUnit.SECONDS))
        check(!reject) { "fixture rejection" }
    })

    override fun tearDown() {
        releasePreparation.countDown()
        super.tearDown()
    }

    private fun conversation(draft: String) = fixture.database.create("default").also {
        fixture.database.rename(it.id, "pane-$draft")
        fixture.database.draft(it.id, draft)
    }

    private fun startSend(source: Conversation? = null, successor: String? = null) {
        if (source != null) mainThread { activity.select(source) }
        setDraft("send once")
        node("chat-send").performClick()
        assertTrue(preparing.await(5, TimeUnit.SECONDS))
        node("chat-send-preview").assertIsDisplayed()
        if (successor != null) node("chat-draft").performTextInput(successor)
        dismissIme()
        ui.onNodeWithContentDescription("打开侧边栏").performClick()
        awaitUniqueTag("drawer-new")
    }

    private fun choose(row: Conversation) {
        val tag = "drawer-conversation:${row.id.value}"
        awaitUniqueTag(tag)
        node(tag).assertIsDisplayed().performClick()
        node(tag).assertIsSelected()
    }

    private fun selected() = fixture.controller.preferences.getString("selected", null)

    private fun assertLanded(row: Conversation, draft: String) {
        awaitTextSendResult(activity)
        awaitControl("only the requested destination is mounted") {
            selected() == row.id.value && invokeHost(activity, "getDraft") == draft
        }
        node("drawer-conversation:${row.id.value}").assertIsSelected()
        assertTrue(fixture.database.messages(row.id).isEmpty())
    }

    private fun assertSingleSend(source: Conversation) {
        val user = fixture.database.messages(source.id).single { it.second.role == "user" }.second
        assertEquals(listOf(MessageBlock.Text("user", "send once")), user.blocks)
        assertEquals(source.id, fixture.controller.active?.conversationId)
        assertEquals(1, fixture.opens.get())
    }

    fun testLastDestinationWinsWithoutWaitingForTheModelOrRestoringSentText() {
        val source = conversation("original")
        val middle = conversation("second")
        val last = conversation("third")
        val session = fixture.session(holdSeconds = 120)
        try {
            startSend(source)
            val ticket = checkNotNull(fixture.controller.textSendState()).ticket
            choose(middle); choose(middle); choose(last)
            assertSame(ticket, fixture.controller.textSendState()?.ticket)
            assertEquals(source.id.value, selected())
            assertEquals(0, fixture.opens.get())
            releasePreparation.countDown()
            assertTrue(session.entered.await(5, TimeUnit.SECONDS))
            assertLanded(last, "third")
            assertSingleSend(source)
            assertEquals("", fixture.database.visibleConversation(source.id)?.draft)
            assertEquals("second", fixture.database.visibleConversation(middle.id)?.draft)
        } finally { session.release.countDown() }
    }

    fun testFirstSendMovesSuccessorBeforeSwitchEvenWithUndeliveredReceipt() {
        val target = conversation("keep target")
        val session = fixture.session(holdSeconds = 120)
        startSend(successor = "next draft")
        lateinit var gate: TextSendDeliveryGate
        mainThread { gate = TextSendDeliveryGate(fixture.controller); gate.hold() }
        try {
            releasePreparation.countDown()
            assertTrue(session.entered.await(5, TimeUnit.SECONDS))
            awaitControl("durable but not presented") {
                fixture.controller.textSendState()?.result is ChatController.TextSendResult.Accepted
            }
            choose(target)
            assertNull(selected())
            mainThread { assertTrue(gate.release() > 0) }
            assertLanded(target, "keep target")
            val saved = fixture.database.conversations().single { it.id != target.id }
            assertSingleSend(saved)
            assertEquals("next draft", saved.draft)
            assertEquals("", fixture.database.draft())
        } finally { mainThread { gate.close() }; session.release.countDown() }
    }

    fun testReturningToCurrentCancelsTheSwitchNotTheSend() {
        val source = conversation("current")
        val target = conversation("other")
        val session = fixture.session(holdSeconds = 120)
        try {
            startSend(source)
            choose(target); choose(source)
            releasePreparation.countDown()
            awaitTextSendResult(activity)
            assertTrue(session.entered.await(5, TimeUnit.SECONDS))
            assertEquals(source.id.value, selected())
            node("drawer-conversation:${source.id.value}").assertIsSelected()
            assertSingleSend(source)
        } finally { session.release.countDown() }
    }

    fun testRejectedSendPreservesTheOriginalDraftWhenSwitching() {
        val source = conversation("current")
        val target = conversation("destination")
        startSend(source)
        choose(target)
        reject = true
        releasePreparation.countDown()
        assertLanded(target, "destination")
        assertEquals("send once", fixture.database.visibleConversation(source.id)?.draft)
        assertTrue(fixture.database.messages(source.id).isEmpty())
        assertEquals(0, fixture.opens.get())
    }

    fun testNewChatSupersedesSwitchAndCreatesJustOneEmptyOwner() {
        val source = conversation("current")
        val target = conversation("other")
        val session = fixture.session(holdSeconds = 120)
        try {
            startSend(source)
            choose(target)
            node("drawer-new").performClick()
            assertEquals(2, fixture.database.conversations().size)
            assertEquals(source.id.value, selected())
            releasePreparation.countDown()
            awaitTextSendResult(activity)
            assertTrue(session.entered.await(5, TimeUnit.SECONDS))
            val created = fixture.database.conversations().single { it.id != source.id && it.id != target.id }
            assertEquals(created.id.value, selected())
            assertTrue(fixture.database.messages(created.id).isEmpty())
            assertDraft("")
            assertSingleSend(source)
        } finally { session.release.countDown() }
    }
}
