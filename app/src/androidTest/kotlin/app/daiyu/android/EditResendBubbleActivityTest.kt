package app.daiyu.android

import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.test.*
import app.daiyu.android.diagnostics.ChatGeometryTrace
import app.daiyu.android.domain.*
import app.daiyu.android.ui.screens.chat.conversation.ChatScreenState
import app.daiyu.android.ui.screens.chat.conversation.ChatTurnUi
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Exercise the real editor, SQLite replacement and viewport with the new reply still empty. */
class EditResendBubbleActivityTest : WiredActivityTestCase(object : MotionDurationScale {
    override val scaleFactor = 1f
}) {
    override val requiresWindowDraw = true

    private val preparing = java.util.concurrent.CountDownLatch(1)
    private val allowCommit = java.util.concurrent.CountDownLatch(1)
    internal override fun createFixture() = RunControlFixture(instrumentation.targetContext, beforeModel = {
        preparing.countDown()
        check(allowCommit.await(30, TimeUnit.SECONDS))
    })
    override fun tearDown() { allowCommit.countDown(); super.tearDown() }

    fun testEditedLatestUserAppearsWithoutASwipe() = editAndResend(editEarlier = false)
    fun testEditedEarlierUserAppearsWithoutASwipeAfterLongSuffixIsRemoved() = editAndResend(editEarlier = true)

    fun testEditedFirstUserAppearsWithoutASwipeWhenOldTailWasTheReadingAnchor() =
        editAndResend(editEarlier = true, editFirst = true)

    private fun editAndResend(editEarlier: Boolean, editFirst: Boolean = false) {
        // The wired controller has its own guide window. Capture the focused chat, not its overlay.
        awaitUniqueTag("first-guide")
        val skip = node("guide-skip").assertIsDisplayed()
        awaitNodeWindowFocus(skip)
        skip.performClick()
        awaitVisualIdle()
        node("first-guide").assertDoesNotExist()
        awaitNodeWindowFocus(node("chat-draft").assertIsDisplayed())
        val conversation = fixture.database.create("default")
        fun append(key: String, question: String, lines: Int): Message {
            val user = Message(MessageId("$key-user"), conversation.id, RunId("$key-run"), Message.USER_ROLE,
                listOf(MessageBlock.Text("question", question)), RunStatus.COMPLETED)
            val assistant = user.copy(id = MessageId("$key-answer"), role = Message.ASSISTANT_ROLE,
                blocks = listOf(MessageBlock.Text("answer", List(lines) { "旧回复正文第 $it 行" }.joinToString("\n"))),
                status = RunStatus.RUNNING)
            fixture.database.send(user, assistant)
            fixture.database.save(assistant.copy(status = RunStatus.COMPLETED))
            return user
        }
        if (!editFirst) {
            append("history", "此前的长回复", 55)
            append("poll", "轮询", 8)
        }
        val target = append("edit-target", "再试试", if (editFirst) 105 else 26)
        if (editEarlier) append("suffix", "之后一轮", 70)

        val session = fixture.session(holdSeconds = 120)
        val method = MainActivity::class.java.declaredMethods.single { it.name == "getChatState" && it.parameterCount == 0 }
            .apply { isAccessible = true }
        fun state() = method.invoke(activity) as ChatScreenState
        mainThread { activity.select(conversation) }
        awaitControl("fixture history projected") { state().historyReady && state().turns.any { it.id == target.id.value } }
        val list = node("chat-messages")
        awaitControl("message action snapshot ready") {
            state().turns.any { it.id == target.id.value } && !fixture.controller.dataBusy &&
                MainActivity::class.java.getDeclaredField("messageActionSnapshot").apply { isAccessible = true }.get(activity) != null
        }
        list.performScrollToIndex(if (editFirst) 0 else 4)
        if (editFirst) {
            // Match a detached reader whose first visible key belongs to the removed suffix.
            list.performTouchInput { swipeDown(durationMillis = 300) }
            ui.onNodeWithText("再试试", useUnmergedTree = true).assertIsDisplayed()
        }
        ui.waitForIdle()
        // Use the same keyed edit action as the retained screen, without depending on
        // where the edit icon ends up inside the emulator's initial lazy viewport.
        mainThread { retainedControls(activity).onEditUser(target.id.value) }
        awaitControl("editor owns the selected message") { state().composer.text == "再试试" }
        val editedText = "仅查询原任务状态，不重新触发"
        val draft = node("chat-draft")
        draft.performTouchInput { click() }
        draft.performTextReplacement(editedText)
        awaitControl("edited text is ready to submit") { state().composer.text == editedText }

        val lastDraw = AtomicReference<JSONObject?>()
        val lastPlacement = AtomicReference<JSONObject?>()
        val lease = ChatGeometryTrace.observe { row ->
            when (row.optString("event")) {
                "edited_bubble_list_draw" -> lastDraw.set(row)
                "user_message_entrance" -> if (row.optString("phase") == "placement") lastPlacement.set(row)
            }
        }
        val editedRowText = ui.onNodeWithText(editedText, useUnmergedTree = true)
        fun drawn() = lastDraw.get()?.let { row ->
            row.optBoolean("row_projected") && !row.optBoolean("preview", true) &&
                row.optBoolean("visible") && row.optInt("entrance_progress_bucket") >= 5
        } == true && editedRowText.isDisplayed()
        fun checkPosition(phase: String) {
            ui.mainClock.advanceTimeBy(650)
            ui.waitForIdle()
            awaitNativeWindowDraw(activity.window.decorView)
            val text = editedRowText.fetchSemanticsNode().boundsInRoot
            val composer = node("chat-composer-surface").fetchSemanticsNode().boundsInRoot
            val viewport = list.fetchSemanticsNode().boundsInRoot
            val gap = composer.top - text.bottom
            val name = when { editFirst -> "short"; editEarlier -> "earlier"; else -> "latest" }
            val dir = java.io.File(activity.getExternalFilesDir(null), "visual-diagnostics/edit-landing").apply { mkdirs() }
            val screen = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
            try {
                java.io.File(dir, "$name-$phase.png").outputStream().use {
                    check(screen.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
                }
            } finally { screen.recycle() }
            ui.onNodeWithTag("revision-tail-space").assertDoesNotExist()
            editedRowText.assertIsDisplayed()
            val detail = "$name-$phase text=$text composer=$composer viewport=$viewport draw=${lastDraw.get()}"
            if (editFirst) {
                assertTrue(detail, text.bottom < (viewport.top + composer.top) / 2)
            } else {
                assertTrue(detail, gap in 0f..(140 * activity.resources.displayMetrics.density))
            }
        }
        val autoAdvance = ui.mainClock.autoAdvance
        try {
            node("chat-send").assertIsEnabled().performTouchInput { click() }
            assertTrue("preparation started", preparing.await(10, TimeUnit.SECONDS))
            awaitControl("pending edit projected") { state().submissionPreview?.text == editedText }
            ui.mainClock.autoAdvance = false
            try { checkPosition("preview") } finally { ui.mainClock.autoAdvance = autoAdvance }
            allowCommit.countDown()
            assertTrue("replacement request started", session.entered.await(10, TimeUnit.SECONDS))
            val persisted = fixture.database.messages(conversation.id)
            assertEquals(1, persisted.count { (_, row) -> row.role == Message.USER_ROLE &&
                row.blocks.filterIsInstance<MessageBlock.Text>().any { it.text == editedText } })
            awaitControl("durable edited row projected") { state().turns.any { it is ChatTurnUi.User && it.text == editedText } }
            assertEquals("new reply must remain held", 1L, session.release.count)

            ui.mainClock.autoAdvance = false
            // Do not perform semantics scrolling or touches while testing the no-swipe condition.
            val deadline = android.os.SystemClock.uptimeMillis() + 2_500
            while (android.os.SystemClock.uptimeMillis() < deadline && !drawn()) {
                ui.mainClock.advanceTimeByFrame()
                ui.waitForIdle()
                awaitNativeWindowDraw(activity.window.decorView)
            }
            if (!drawn()) {
                val beforeDraw = lastDraw.get().toString()
                val beforePlacement = lastPlacement.get().toString()
                list.performTouchInput { if (editEarlier) swipeDown() else swipeUp() }
                val touchDeadline = android.os.SystemClock.uptimeMillis() + 1_000
                while (android.os.SystemClock.uptimeMillis() < touchDeadline && !drawn()) {
                    ui.mainClock.advanceTimeByFrame()
                    ui.waitForIdle()
                    awaitNativeWindowDraw(activity.window.decorView)
                }
                fail("Edited bubble did not draw without a swipe; drewAfterSwipe=${drawn()}; " +
                    "beforeDraw=$beforeDraw; beforePlacement=$beforePlacement; " +
                    "afterDraw=${lastDraw.get()}; afterPlacement=${lastPlacement.get()}")
            }
            checkPosition("accepted")
            assertEquals(1, fixture.opens.get())
        } finally {
            ui.mainClock.autoAdvance = autoAdvance
            mainThread { lease.close() }
            session.release.countDown()
        }
    }
}
