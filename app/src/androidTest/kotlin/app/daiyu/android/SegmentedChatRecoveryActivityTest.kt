package app.daiyu.android

import androidx.compose.runtime.State
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import app.daiyu.android.domain.*
import app.daiyu.android.storage.MessageHistoryCodec
import app.daiyu.android.ui.screens.chat.conversation.ChatPageHostProbe
import app.daiyu.android.ui.screens.chat.conversation.ChatScreenState
import app.daiyu.android.ui.screens.chat.conversation.ChatTurnMapper
import app.daiyu.android.ui.screens.chat.conversation.IndexedChatHistory
import app.daiyu.android.storage.ChatHistoryIndex
import app.daiyu.android.ui.screens.chat.conversation.ChatTurnUi
import java.io.File

/** Synthetic replay only. A large multi-tool reply, a later physical supplement
 * embedded in its history, and an older turn that must remain reachable. */
class SegmentedChatRecoveryActivityTest : WiredActivityTestCase() {
    override val requiresWindowDraw = true

    private fun state() = (MainActivity::class.java.getDeclaredField("chatState\$delegate")
        .apply { isAccessible = true }.get(activity) as State<*>).value as ChatScreenState

    private fun seed(): ConversationId {
        val db = fixture.database
        val id = db.create(db.selectedAssistantId()).id
        val user = Message(MessageId("question"), id, RunId("recent"), Message.USER_ROLE,
            listOf(MessageBlock.Text("u", "整理这次的检查结果")), RunStatus.COMPLETED)
        val assistant = user.copy(id = MessageId("reply"), role = Message.ASSISTANT_ROLE,
            blocks = emptyList(), status = RunStatus.RUNNING)
        // 24 question/answer pairs and 13 physical supplements. Each supplement
        // also occurs in its owner's history, but must appear only once on screen.
        for (n in 0 until 23) {
            val run = RunId("prior-$n")
            val question = user.copy(id = MessageId("q-$n"), runId = run,
                blocks = listOf(MessageBlock.Text("u-$n", if (n == 0) "先保留第一轮记录" else "核对第${n + 1}轮记录")))
            val answer = assistant.copy(id = MessageId("r-$n"), runId = run)
            db.send(question, answer)
            val text = MessageBlock.Text("a-$n", if (n == 0) "第一轮记录已保留。" else "第${n + 1}轮记录已核对。")
            if (n < 11) {
                db.save(answer.copy(blocks = listOf(text), status = RunStatus.COMPLETED))
            } else {
                val more = question.copy(id = MessageId("s-$n"), blocks = listOf(MessageBlock.Text("s-$n", "追加第${n + 1}轮检查")))
                val blocks = if (n == 22) tools("prior", 650_000) + text else listOf(text)
                stopWithSupplement(answer, more, blocks, if (n == 22) 650_000 else 0)
            }
        }
        db.send(user, assistant)
        val more = user.copy(id = MessageId("supplement"), blocks = listOf(MessageBlock.Text("s", "继续检查剩下的项目")))
        stopWithSupplement(assistant, more, tools("task", 920_000) +
            MessageBlock.Text("answer", "这一轮检查结果已整理。"), 960_000)
        return id
    }

    private fun tools(prefix: String, size: Int): List<MessageBlock> {
        val result = "a".repeat(size)
        return List(8) { MessageBlock.Tool(ToolInvocation(ToolCallId("$prefix-$it"), "inspect", "{}"), result) }
    }

    private fun stopWithSupplement(assistant: Message, more: Message, blocks: List<MessageBlock>, itemSize: Int) {
        val db = fixture.database
        val item = "p".repeat(itemSize)
        val protocol = if (itemSize == 0) emptyList() else List(10) { item }
        val segments = listOf(MessageHistorySegment(assistant.id, assistant.role, blocks, protocol),
            MessageHistorySegment(more.id, more.role, more.blocks))
        val sql = db.writableDatabase
        sql.beginTransaction()
        try {
            db.insertRuntimeSupplement(sql, assistant, more)
            sql.execSQL("UPDATE messages SET status='STOPPED',blocks=?,history_segments=? WHERE id=?",
                arrayOf(db.encodeStoredBlocks(blocks).toString(), MessageHistoryCodec.encode(segments).toString(), assistant.id.value))
            sql.setTransactionSuccessful()
        } finally { sql.endTransaction() }
    }

    private fun captureList(label: String, expectedId: String) {
        val tag = "chat-turn:$expectedId"
        ui.waitUntil(15_000) { ui.onNodeWithTag(tag).isDisplayed() }
        node("first-guide").assertDoesNotExist()
        val screen = captureScreenNode(node("chat-messages")).asAndroidBitmap()
        try {
            node(tag).assertIsDisplayed()
            val dir = File(activity.getExternalFilesDir(null), "visual-diagnostics/segmented-history")
            check(dir.isDirectory || dir.mkdirs())
            File(dir, "$label.png").outputStream().use { check(screen.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { screen.recycle() }
    }

    fun testSplitSupplementsWaitForTheirOwnerOnFirstDisplay() {
        awaitUniqueTag("first-guide")
        val skip = node("guide-skip").assertIsDisplayed()
        awaitNodeWindowFocus(skip)
        skip.performClick()
        awaitVisualIdle()
        awaitNodeWindowFocus(node("chat-draft").assertIsDisplayed())
        val db = fixture.database
        val conversation = db.create(db.selectedAssistantId())
        val id = conversation.id
        val question = Message(MessageId("start"), id, RunId("split"), Message.USER_ROLE,
            listOf(MessageBlock.Text("q", "安排周末行程")), RunStatus.COMPLETED)
        val reply = question.copy(id = MessageId("plan"), role = Message.ASSISTANT_ROLE,
            blocks = emptyList(), status = RunStatus.RUNNING)
        val first = question.copy(id = MessageId("first"), blocks = listOf(MessageBlock.Text("one", "下午呢？")))
        val second = question.copy(id = MessageId("second"), blocks = listOf(MessageBlock.Text("two", "晚上呢？")))
        val a = MessageBlock.Text("a", "早上去公园。")
        val b = MessageBlock.Text("b", "下午逛美术馆。")
        val c = MessageBlock.Text("c", "晚上看夜景。")
        val parts = listOf(MessageHistorySegment(reply.id, reply.role, listOf(a)),
            MessageHistorySegment(first.id, first.role, first.blocks), MessageHistorySegment(reply.id, reply.role, listOf(b)),
            MessageHistorySegment(second.id, second.role, second.blocks), MessageHistorySegment(reply.id, reply.role, listOf(c)))
        db.send(question, reply)
        val sql = db.writableDatabase
        sql.beginTransaction()
        try {
            db.insertRuntimeSupplement(sql, reply, first)
            db.insertRuntimeSupplement(sql, reply, second)
            sql.execSQL("UPDATE messages SET status='COMPLETED',blocks=?,history_segments=? WHERE id=?",
                arrayOf(db.encodeStoredBlocks(listOf(a, b, c)).toString(), MessageHistoryCodec.encode(parts).toString(), reply.id.value))
            sql.setTransactionSuccessful()
        } finally { sql.endTransaction() }
        val follow = question.copy(id = MessageId("next"), runId = RunId("later"),
            blocks = listOf(MessageBlock.Text("q2", "怎么出行？")))
        val tail = reply.copy(id = MessageId("tail"), runId = follow.runId)
        db.send(follow, tail)
        db.save(tail.copy(status = RunStatus.COMPLETED, blocks = listOf(MessageBlock.Text("d", "全程可以坐地铁。"))))
        val page = db.displayMessages(id, limit = 4, latestRunOnly = true, minimumTailRows = 4)
        assertEquals(listOf("first", "second", "next", "tail"), page.rows.map { it.second.id.value })
        assertEquals(2, page.earlierSupplementKeys.size)
        val hydrated = db.chatMessages(id, limit = 4) as app.daiyu.android.storage.RecentSupplementOrder
        assertEquals(page.earlierSupplementKeys, hydrated.deferred)
        val other = db.create(db.selectedAssistantId())
        mainThread { activity.select(other) }
        ui.onNodeWithContentDescription("打开侧边栏").performClick()
        val tag = "drawer-conversation:${id.value}"
        awaitUniqueTag(tag)
        val read = activity.paneConversationReader
        val index = activity.paneHistoryIndexReader
        val probe = ChatPageHostProbe.observer
        val drawn = java.util.concurrent.CountDownLatch(1)
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        mainThread {
            ChatPageHostProbe.observer = ChatPageHostProbe.Observer(onDraw = { owner, _, _ ->
                if (owner == id.value) drawn.countDown()
            })
            activity.paneConversationReader = { key -> read(key)?.let { if (key == id.value) it.copy(display = page) else it } }
            activity.paneHistoryIndexReader = { key, before, timestamps, preview ->
                if (key == id) {
                    entered.countDown()
                    check(release.await(60, java.util.concurrent.TimeUnit.SECONDS))
                }
                index(key, before, timestamps, preview)
            }
        }
        try {
            node(tag).assertIsDisplayed().performClick()
            assertTrue(entered.await(20, java.util.concurrent.TimeUnit.SECONDS))
            ui.waitUntil(15_000) { drawn.count == 0L }
            assertEquals(1L, release.count)
            mainThread {
                assertEquals(id.value, state().conversationKey)
                assertEquals(listOf("next", "tail"), state().turns.map { it.id })
            }
            node("chat-turn:first").assertDoesNotExist()
            node("chat-turn:second").assertDoesNotExist()
            release.countDown()
            awaitControl("indexed answer and both supplements") { state().indexedPrefixSize == 2 }
            mainThread {
                val archive = checkNotNull(state().indexedHistory)
                val all = (0 until 2).flatMap { checkNotNull(archive.content(it)).turns } + state().turns
                assertEquals(listOf("start", "plan", "first", "plan", "second", "plan", "next", "tail"), all.map { it.id })
                MainActivity::class.java.getDeclaredMethod("dismissSidebar").apply { isAccessible = true }.invoke(activity)
            }
            awaitVisualIdle()
            val list = node("chat-messages").assertIsDisplayed()
            awaitNodeWindowFocus(list)
            // Release bottom-follow before seeking, as in the long-history replay.
            // A supplement can be nested inside a single indexed item or expanded
            // into a separate item after the drawer closes. Seek the bubble itself.
            list.performTouchInput { swipeDown() }
            awaitVisualIdle()
            list.performScrollToNode(hasTestTag("chat-turn:first"))
            captureList("split-ordered", "first")
            list.performScrollToNode(hasTestTag("chat-turn:second"))
            captureList("split-continuation", "second")
        } finally {
            release.countDown()
            mainThread {
                ChatPageHostProbe.observer = probe
                activity.paneConversationReader = read
                activity.paneHistoryIndexReader = index
            }
        }
    }

    fun testCompletedToolReplyOver32MiBAtTailOpensWithoutDroppingHistory() {
        val db = fixture.database
        val id = db.create(db.selectedAssistantId()).id
        val question = Message(MessageId("large-question"), id, RunId("large-run"), Message.USER_ROLE,
            listOf(MessageBlock.Text("ask", "保留全部工具结果")), RunStatus.COMPLETED)
        val reply = question.copy(id = MessageId("large-reply"), role = Message.ASSISTANT_ROLE,
            blocks = emptyList(), status = RunStatus.RUNNING)
        db.send(question, reply)
        val result = "x".repeat(24_500)
        val blocks = List(444) { MessageBlock.Tool(ToolInvocation(ToolCallId("tool-$it"), "inspect", "{}"), result) } +
            MessageBlock.Text("done", "检查完成。")
        val protocol = "p".repeat(960_000)
        val segments = blocks.chunked(89).map { MessageHistorySegment(reply.id, reply.role, it, List(3) { protocol }) }
        val sql = db.writableDatabase
        sql.execSQL("UPDATE messages SET status='COMPLETED',blocks=?,history_segments=?,protocol=? WHERE id=?",
            arrayOf(db.encodeStoredBlocks(blocks).toString(), MessageHistoryCodec.encode(segments).toString(),
                org.json.JSONArray(listOf(protocol)).toString(), reply.id.value))
        fun sizes() = sql.rawQuery("SELECT length(CAST(blocks AS BLOB)),length(CAST(history_segments AS BLOB))," +
            "length(CAST(protocol AS BLOB)) FROM messages WHERE id=?", arrayOf(reply.id.value)).use {
            check(it.moveToFirst()); List(3) { column -> it.getLong(column) }
        }
        val before = sizes()
        assertTrue("encoded sizes=$before", before[0] + before[1] > 34L * 1024 * 1024)
        val expected = listOf(question.id, reply.id)
        val page = db.initialChatDisplay(id)
        assertEquals(expected, page.rows.map { it.second.id })
        val visible = page.rows.last().second
        assertEquals(blocks, visible.blocks)
        assertEquals(blocks, visible.segments.flatMap { it.blocks })
        assertSame(visible.coordinateBlocks.first(), visible.segments.first().coordinateBlocks.first())
        val raw = db.chatMessages(id)
        assertEquals(expected, raw.map { it.second.id })
        assertEquals(segments, raw.last().second.historySegments)
        assertEquals(listOf(protocol), raw.last().second.protocolItems)
        assertEquals(before, sizes())
        sql.rawQuery("SELECT count(*) FROM message_display WHERE message_id=?", arrayOf(reply.id.value)).use {
            check(it.moveToFirst()); assertEquals(0, it.getInt(0))
        }
        // The streamed allowance must not admit an oversized non-streamed column.
        sql.execSQL("UPDATE messages SET error=zeroblob(6291456) WHERE id=?", arrayOf(reply.id.value))
        val failure = runCatching { db.initialChatDisplay(id) }.exceptionOrNull()
        assertTrue(failure is IllegalStateException && failure.message == "单条消息超出历史页面读取上限")
    }

    private fun checkSplitAtSupplement(id: ConversationId, index: ChatHistoryIndex) {
        // Force an actual SQL page cut immediately after the oversized owner.
        val db = fixture.database
        val tail = db.displayMessages(id, limit = 1)
        val recent = ChatTurnMapper.mapDisplay(tail)
        assertEquals("supplement", recent.single().id)
        val before = tail.rows.single().first
        val row = index.rows.single { it.id == "reply" }
        val display = checkNotNull(db.indexedHistoryDisplay(index, row))
        val archive = IndexedChatHistory.prepare(ChatHistoryIndex(id, listOf(row)), 1, {}, load = {
            IndexedChatHistory.Content(ChatTurnMapper.mapDisplay(display), emptyList(), emptyMap(), emptyList(), 1L)
        }, detail = { _, _ -> null })
        val prefix = archive.prefixSize(before)
        assertEquals(1, prefix)
        assertEquals(recent, archive.recentTurns(0, recent))
        val mounted = checkNotNull(archive.content(0)).turns
        assertEquals(2, (mounted + recent).count { it.id == "supplement" })
        assertEquals(listOf("reply", "supplement"), (mounted + archive.recentTurns(prefix, recent)).map { it.id })
    }

    fun testLargeStoppedReplyDoesNotStrandIndexOrDuplicateTrailingSupplement() {
        // This fixture has its own onboarding preferences. A chat state behind
        // the guide is not proof that the user can see or scroll that chat.
        awaitUniqueTag("first-guide")
        val skip = node("guide-skip").assertIsDisplayed()
        awaitNodeWindowFocus(skip)
        skip.performClick()
        awaitVisualIdle()
        node("first-guide").assertDoesNotExist()
        awaitNodeWindowFocus(node("chat-draft").assertIsDisplayed())
        val id = seed()
        val db = fixture.database
        val expected = listOf("question", "reply", "supplement")
        val bytes = db.readableDatabase.rawQuery("SELECT length(CAST(blocks AS BLOB))+length(CAST(history_segments AS BLOB)) FROM messages WHERE id='reply'", null)
            .use { check(it.moveToFirst()); it.getLong(0) }
        assertTrue("synthetic wire bytes=$bytes", bytes > 23L * 1024 * 1024)
        val display = db.displayMessages(id, limit = 200)
        assertEquals(expected, display.rows.map { it.second.id.value })
        assertEquals(58, display.deferredRows)
        val first = display.rows.first().first
        val earlier = db.chatMessages(id, before = first)
        assertEquals(listOf("q-22", "r-22", "s-22"), earlier.map { it.second.id.value })
        val oldest = db.chatMessages(id, before = earlier.first().first, limit = 200)
        assertEquals(55, oldest.size)
        assertEquals(listOf("q-0", "r-0"), oldest.take(2).map { it.second.id.value })
        assertEquals(earlier.map { it.first }, db.chatMessagesAfter(id, oldest.last().first, 50).map { it.first })
        assertEquals(expected, db.chatMessagesAfter(id, earlier.last().first, 50).map { it.second.id.value })
        val latest = db.chatMessages(id)
        assertEquals(expected, latest.map { it.second.id.value })
        assertEquals(9_600_000, latest[1].second.historySegments.first().protocolItems.sumOf { it.length })
        assertEquals(920_000, (latest[1].second.blocks.first() as MessageBlock.Tool).result?.length)
        val index = db.chatHistoryIndex(id)
        assertEquals(48, index.rows.size)
        assertEquals(46, index.prefixSize(first))
        checkSplitAtSupplement(id, index)
        db.trimChatCaches()
        check(fixture.controller.preferences.edit().putString("selected", id.value).commit())
        activity = recreateActivity(activity)
        awaitControl("restored same owner with history before the large segmented reply") {
            val screen = state()
            screen.conversationKey == id.value && screen.historyReady && screen.indexedPrefixSize == 46 &&
                screen.turns.filterIsInstance<ChatTurnUi.User>().map { it.text } == listOf("整理这次的检查结果", "继续检查剩下的项目") &&
                screen.turns.filterIsInstance<ChatTurnUi.Assistant>().any { it.finalText.contains("这一轮检查结果已整理") }
        }
        awaitVisualIdle()
        val list = node("chat-messages").assertIsDisplayed()
        awaitNodeWindowFocus(list)
        captureList("restored", "supplement")
        // A real drag releases the initial bottom-follow intent before jumps.
        list.performTouchInput { swipeDown() }
        awaitVisualIdle()
        list.performScrollToIndex(0)
        captureList("oldest", "q-0")
        node("chat-turn:r-0").assertIsDisplayed()
        list.performScrollToIndex(45)
        captureList("prior", "r-22")
        list.performScrollToIndex(46)
        captureList("reply", "reply")
        list.performScrollToIndex(48)
        captureList("returned", "supplement")
        mainThread {
            assertEquals(id.value, state().conversationKey)
            assertEquals(listOf("question", "reply", "supplement"), state().turns.map { it.id })
        }
        assertEquals(0, fixture.opens.get())
    }
}
