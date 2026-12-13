package app.daiyu.android

import android.graphics.Bitmap
import androidx.compose.ui.test.*
import app.daiyu.android.media.ImageAttachmentOwner
import app.daiyu.android.model.ProviderSnapshot
import app.daiyu.android.storage.ModelSettings
import java.io.ByteArrayOutputStream
import app.daiyu.android.domain.*

class ConversationBatchDeleteActivityTest : WiredActivityTestCase() {
    private val deleteNotice = java.util.concurrent.atomic.AtomicReference<String?>()

    internal override fun createFixture() = RunControlFixture(instrumentation.targetContext,
        acceptFixtureImages = true,
        initialSettings = ModelSettings("https://example.invalid", "run-control", "synthetic-key", false,
            visionOverride = true)).also { created ->
        created.controller.observe {
            created.controller.dataNotice?.let { deleteNotice.set(it) }
        }
    }

    private fun seed(): List<Conversation> {
        val conversations = (1..3).map { fixture.database.create("default") }
        conversations.forEachIndexed { index, conversation ->
            fixture.database.rename(conversation.id, "批量删除验证${index + 1}")
            val key = conversation.id.value
            val user = Message(MessageId("$key-user"), conversation.id, RunId("$key-run"), Message.USER_ROLE,
                listOf(MessageBlock.Text("q", "批量删除历史${index + 1}")), RunStatus.COMPLETED)
            val answer = user.copy(id = MessageId("$key-answer"), role = Message.ASSISTANT_ROLE, status = RunStatus.RUNNING)
            fixture.database.send(user, answer)
            fixture.database.save(answer.copy(status = RunStatus.COMPLETED))
        }
        dismissIme()
        mainThread { invokeHost(activity, "openSidebar") }
        awaitUniqueTag("conversation-drawer")
        awaitNodeWindowFocus(node("conversation-drawer"))
        node("drawer-manage").performClick()
        node("drawer-selection-count").assertTextEquals("已选择 0 项")
        return conversations
    }

    private fun select(conversation: Conversation) {
        node("drawer-list").performScrollToKey(conversation.id.value)
        node("drawer-conversation:${conversation.id.value}").performClick().assertIsSelected()
    }

    private fun batchMenu(conversation: Conversation) {
        node("drawer-list").performScrollToKey(conversation.id.value)
        awaitNodeWindowFocus(node("conversation-drawer"))
        node("drawer-conversation:${conversation.id.value}").performTouchInput { longClick() }
    }

    private fun openConfirmation(conversation: Conversation) {
        batchMenu(conversation)
        ui.onNodeWithText(instrumentation.targetContext.getString(R.string.conversation_batch_delete)).performClick()
        awaitUniqueTag("dialog-confirm")
        awaitNodeTouchReady(node("dialog-confirm"))
        awaitNodeWindowFocus(node("delete-confirm-dialog"))
        ui.onNodeWithText("确认删除此会话及其消息？").assertDoesNotExist()
        ui.onNodeWithText("删除选中的 2 个会话？").assertIsDisplayed()
        ui.onNodeWithContentDescription("关闭", useUnmergedTree = true).assertDoesNotExist()
    }

    fun testManagementDeletesSelectedConversationsAndMessagesNotLongPressedUnselectedRow() {
        val (first, second, survivor) = seed()
        val before = fixture.database.exportBackup()
        val ids = fixture.database.conversations().map { it.id }.toSet()
        val survivorMessages = fixture.database.messages(survivor.id)
        select(first)
        select(second)
        node("drawer-selection-count").assertTextEquals("已选择 2 项")
        openConfirmation(survivor)
        node("dialog-cancel").performClick()
        ui.waitForIdle()
        assertEquals(before, fixture.database.exportBackup())
        node("drawer-selection-count").assertTextEquals("已选择 2 项")
        openConfirmation(survivor)
        node("dialog-confirm").performClick()
        awaitControl("all selected owners deleted and data operation finished") {
            !fixture.controller.dataBusy && deleteNotice.get() != null
        }
        assertEquals("删除已完成", deleteNotice.get())
        assertEquals(ids - setOf(first.id, second.id), fixture.database.conversations().map { it.id }.toSet())
        for (conversation in listOf(first, second)) {
            fixture.database.readableDatabase.rawQuery("SELECT 1 FROM messages WHERE conversation_id=? LIMIT 1",
                arrayOf(conversation.id.value)).use { assertFalse("selected messages remain", it.moveToFirst()) }
        }
        assertEquals(survivorMessages, fixture.database.messages(survivor.id))
        ui.waitForIdle()
        node("drawer-selection-count").assertTextEquals("已选择 0 项")
        assertEquals(0, fixture.opens.get())
    }

    private fun holdText(conversation: Conversation, text: String): RunControlFixture.Session {
        val model = fixture.session(text, holdSeconds = 90)
        val ticket = ChatController.TextSendTicket()
        fixture.database.draft(conversation.id, text)
        val receipt = java.util.concurrent.atomic.AtomicReference<ChatController.TextSendResult>()
        mainThread {
            assertTrue(fixture.controller.sendText(conversation, 1, 1, text, ticket) {
                fixture.controller.acknowledgeTextSend(ticket)
                receipt.set(it)
            })
        }
        awaitControl("text receipt and model open: $text") { receipt.get() != null && model.entered.count == 0L }
        assertTrue(receipt.get() is ChatController.TextSendResult.Accepted)
        return model
    }

    fun testParallelTextRunsRejectDuplicateAndStoppingOneDoesNotCancelTheOther() {
        val first = fixture.database.create("default")
        val second = fixture.database.create("default")
        val firstModel = holdText(first, "parallel first")
        val firstOwner = checkNotNull(fixture.controller.activeFor(first.id))
        mainThread {
            assertFalse(fixture.controller.sendText(first, 1, 2, "duplicate") { fail("duplicate admitted") })
        }
        val secondModel = holdText(second, "parallel second")
        val secondOwner = checkNotNull(fixture.controller.activeFor(second.id))
        assertEquals(2, fixture.opens.get())
        mainThread { fixture.controller.stop(firstOwner) }
        awaitControl("first run stopped without cancelling the second") {
            firstModel.cancelled.count == 0L && fixture.controller.activeFor(first.id) == null
        }
        assertEquals(1L, secondModel.cancelled.count)
        assertEquals(secondOwner.runId, fixture.controller.activeFor(second.id)?.runId)
        secondModel.release.countDown()
        awaitControl("second run saved independently") {
            fixture.database.messages(second.id).lastOrNull()?.second?.status == RunStatus.COMPLETED
        }
        assertEquals(RunStatus.STOPPED, fixture.database.messages(first.id).last().second.status)
    }

    fun testMixedSelectionDeletesIdleConversationWhileModelKeepsRunning() {
        val (running, idle, survivor) = seed()
        val model = holdText(running, "keep running during targeted deletion")
        assertMixedSelectionKeepsRun(running, idle, survivor, model)
    }

    fun testMixedSelectionDeletesIdleConversationWhileParallelImageRunContinues() {
        val (running, idle, survivor) = seed()
        val imageOwner = ImageAttachmentOwner(running.id.value, "batch-delete-image")
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        val png = try {
            ByteArrayOutputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)); it.toByteArray() }
        } finally { bitmap.recycle() }
        val image = fixture.controller.imageAttachments.store.import(imageOwner, png.inputStream())
        val caption = "keep image run active during deletion"
        fixture.database.draft(running.id, caption)
        val configuration = fixture.controller.freezeConversationProvider(running.id)
        val provider = ProviderSnapshot.capture(configuration.settings)
        assertEquals(true, provider.imageInputSupported)
        val model = fixture.session("image reply stays active", holdSeconds = 90)
        val receipt = java.util.concurrent.atomic.AtomicReference<ImageSendResult>()
        mainThread {
            assertNotNull(fixture.controller.sendImages(running, imageOwner, 1,
                listOf(ImageSendPart.Text(caption), ImageSendPart.Image(image)), provider, caption,
                configuration = configuration) { receipt.set(it) })
        }
        awaitControl("image send receipt") { receipt.get() != null }
        assertTrue("image send was not accepted: ${receipt.get()} / ${fixture.controller.problem}",
            receipt.get() is ImageSendResult.Accepted)
        awaitControl("image model open") { model.entered.count == 0L }
        assertMixedSelectionKeepsRun(running, idle, survivor, model)
    }

    private fun assertMixedSelectionKeepsRun(running: Conversation, idle: Conversation, survivor: Conversation,
        model: RunControlFixture.Session) {
        val runId = checkNotNull(fixture.controller.activeFor(running.id)).runId
        select(running)
        select(idle)
        openConfirmation(survivor)
        node("dialog-confirm").performClick()
        awaitControl("only idle owner deleted") {
            !fixture.controller.dataBusy && deleteNotice.get() == "删除已完成"
        }
        val remaining = fixture.database.conversations().map { it.id }.toSet()
        assertTrue(running.id in remaining)
        assertTrue(survivor.id in remaining)
        assertFalse(idle.id in remaining)
        assertEquals(1L, model.cancelled.count)
        assertEquals(runId, fixture.controller.activeFor(running.id)?.runId)
        model.release.countDown()
        awaitControl("retained run saves its reply") {
            fixture.database.messages(running.id).lastOrNull()?.second?.status == RunStatus.COMPLETED
        }
    }

    fun testManagementBatchDeleteIsDisabledWithNoSelectedConversations() {
        val conversations = seed()
        val before = fixture.database.exportBackup()
        batchMenu(conversations.last())
        ui.onNodeWithText(instrumentation.targetContext.getString(R.string.conversation_batch_delete)).assertIsNotEnabled()
        assertEquals(before, fixture.database.exportBackup())
        assertEquals(0, fixture.opens.get())
    }

    fun testManagementFailureRollsBackEverySelectedConversationAndDoesNotReportSuccess() {
        val (first, second, survivor) = seed()
        val before = fixture.database.exportBackup()
        fixture.database.writableDatabase.execSQL("CREATE TRIGGER reject_batch_delete BEFORE DELETE ON conversations " +
            "WHEN OLD.id='${second.id.value}' BEGIN SELECT RAISE(IGNORE); END")
        try {
            select(first)
            select(second)
            openConfirmation(survivor)
            node("dialog-confirm").performClick()
            awaitControl("batch deletion failure reported") {
                !fixture.controller.dataBusy && deleteNotice.get() != null
            }
            assertTrue(deleteNotice.get().orEmpty().startsWith("删除未确认"))
            assertEquals(before, fixture.database.exportBackup())
            node("drawer-selection-count").assertTextEquals("已选择 2 项")
            assertEquals(0, fixture.opens.get())
        } finally {
            fixture.database.writableDatabase.execSQL("DROP TRIGGER reject_batch_delete")
        }
    }

    fun testBatchTransactionRollsBackWhenSelectedMessageDeleteIsIgnored() {
        val (first, second) = seed()
        val before = fixture.database.exportBackup()
        fixture.database.writableDatabase.execSQL("CREATE TRIGGER reject_batch_message BEFORE DELETE ON messages " +
            "WHEN OLD.conversation_id='${second.id.value}' BEGIN SELECT RAISE(IGNORE); END")
        try {
            var failed = false
            try { fixture.database.deleteConversations(linkedSetOf(first.id, second.id)) }
            catch (_: Exception) { failed = true }
            assertTrue("ignored message delete must fail", failed)
            assertEquals(before, fixture.database.exportBackup())
        } finally {
            fixture.database.writableDatabase.execSQL("DROP TRIGGER reject_batch_message")
        }
    }
}
