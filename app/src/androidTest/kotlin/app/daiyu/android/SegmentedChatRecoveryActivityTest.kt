package app.daiyu.android

import androidx.compose.runtime.State
import app.daiyu.android.domain.*
import app.daiyu.android.storage.MessageHistoryCodec
import app.daiyu.android.ui.screens.chat.conversation.ChatScreenState
import app.daiyu.android.ui.screens.chat.conversation.ChatTurnUi
import java.io.File

/** Synthetic replay only. A large multi-tool reply, a later physical supplement
 * embedded in its history, and an older turn that must remain reachable. */
class SegmentedChatRecoveryActivityTest : WiredActivityTestCase() {
    private fun state() = (MainActivity::class.java.getDeclaredField("chatState\$delegate")
        .apply { isAccessible = true }.get(activity) as State<*>).value as ChatScreenState

    private fun seed(): ConversationId {
        val db = fixture.database
        val id = db.create(db.selectedAssistantId()).id
        val user = Message(MessageId("question"), id, RunId("recent"), Message.USER_ROLE,
            listOf(MessageBlock.Text("u", "整理这次的检查结果")), RunStatus.COMPLETED)
        val assistant = user.copy(id = MessageId("reply"), role = Message.ASSISTANT_ROLE,
            blocks = emptyList(), status = RunStatus.RUNNING)
        val old = assistant.copy(id = MessageId("old-answer"), runId = RunId("old"))
        db.send(user.copy(id = MessageId("old-question"), runId = old.runId,
            blocks = listOf(MessageBlock.Text("old-u", "先保留上一轮记录"))), old)
        db.save(old.copy(blocks = listOf(MessageBlock.Text("old-a", "上一轮记录已保留。")), status = RunStatus.COMPLETED))
        db.send(user, assistant)
        val more = user.copy(id = MessageId("supplement"), blocks = listOf(MessageBlock.Text("s", "继续检查剩下的项目")))
        val result = "a".repeat(920_000)
        val protocolItem = "p".repeat(960_000)
        val blocks = List<MessageBlock>(8) { MessageBlock.Tool(ToolInvocation(ToolCallId("task-$it"), "inspect", "{}"), result) } +
            MessageBlock.Text("answer", "这一轮检查结果已整理。")
        val segments = listOf(MessageHistorySegment(assistant.id, assistant.role, blocks, List(10) { protocolItem }),
            MessageHistorySegment(more.id, more.role, more.blocks))
        val sql = db.writableDatabase
        sql.beginTransaction()
        try {
            db.insertRuntimeSupplement(sql, assistant, more)
            sql.execSQL("UPDATE messages SET status='STOPPED',blocks=?,history_segments=? WHERE id=?",
                arrayOf(db.encodeStoredBlocks(blocks).toString(), MessageHistoryCodec.encode(segments).toString(), assistant.id.value))
            sql.setTransactionSuccessful()
        } finally { sql.endTransaction() }
        return id
    }

    fun testLargeStoppedReplyDoesNotStrandIndexOrDuplicateTrailingSupplement() {
        val id = seed()
        val db = fixture.database
        val expected = listOf("question", "reply", "supplement")
        val bytes = db.readableDatabase.rawQuery("SELECT length(CAST(blocks AS BLOB))+length(CAST(history_segments AS BLOB)) FROM messages WHERE id='reply'", null)
            .use { check(it.moveToFirst()); it.getLong(0) }
        assertTrue("synthetic wire bytes=$bytes", bytes > 23L * 1024 * 1024)
        val display = db.displayMessages(id)
        assertEquals(expected, display.rows.map { it.second.id.value })
        assertEquals(2, display.deferredRows)
        val first = display.rows.first().first
        val earlier = db.chatMessages(id, before = first)
        assertEquals(listOf("old-question", "old-answer"), earlier.map { it.second.id.value })
        assertEquals(expected, db.chatMessagesAfter(id, earlier.last().first, 50).map { it.second.id.value })
        val latest = db.chatMessages(id)
        assertEquals(expected, latest.map { it.second.id.value })
        assertEquals(9_600_000, latest[1].second.historySegments.first().protocolItems.sumOf { it.length })
        assertEquals(920_000, (latest[1].second.blocks.first() as MessageBlock.Tool).result?.length)
        val index = db.chatHistoryIndex(id)
        assertEquals(2, index.prefixSize(first))
        assertEquals("reply", db.indexedHistoryDisplay(index, index.rows.single { it.id == "reply" })?.rows?.single()?.second?.id?.value)
        db.trimChatCaches()
        check(fixture.controller.preferences.edit().putString("selected", id.value).commit())
        activity = recreateActivity(activity)
        awaitControl("restored same owner with history before the large segmented reply") {
            val screen = state()
            screen.conversationKey == id.value && screen.historyReady && screen.indexedPrefixSize == 2 &&
                screen.turns.filterIsInstance<ChatTurnUi.User>().map { it.text } == listOf("整理这次的检查结果", "继续检查剩下的项目") &&
                screen.turns.filterIsInstance<ChatTurnUi.Assistant>().any { it.finalText.contains("这一轮检查结果已整理") }
        }
        awaitVisualIdle()
        val directory = File(activity.getExternalFilesDir(null), "visual-diagnostics/segmented-history").apply { mkdirs() }
        val screen = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            File(directory, "restored.png").outputStream().use { check(screen.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { screen.recycle() }
        assertEquals(0, fixture.opens.get())
    }
}
