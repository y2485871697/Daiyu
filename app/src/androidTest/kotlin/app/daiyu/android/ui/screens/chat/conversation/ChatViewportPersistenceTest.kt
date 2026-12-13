package app.daiyu.android.ui.screens.chat.conversation

import android.os.Bundle
import android.os.Parcel
import androidx.activity.compose.setContent
import androidx.compose.material3.Text
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import app.daiyu.android.WiredActivityTestCase
import app.daiyu.android.awaitControl
import app.daiyu.android.domain.ConversationId
import app.daiyu.android.domain.Message
import app.daiyu.android.domain.MessageBlock
import app.daiyu.android.domain.MessageId
import app.daiyu.android.domain.RunId
import app.daiyu.android.domain.RunStatus
import app.daiyu.android.timeline.TimelineAnchor
import java.io.File

class ChatViewportPersistenceTest : WiredActivityTestCase() {
    fun testWarmVisitsKeepLargeStateOutsideTheActivityBundle() {
        val visit = mutableStateOf("first")
        val restoreProbe = mutableStateOf("large")
        val text = "x".repeat(783_500)
        lateinit var outerRegistry: SaveableStateRegistry
        mainThread {
            activity.setContent {
                InMemoryChatVisitState { holder ->
                    val registry = checkNotNull(LocalSaveableStateRegistry.current)
                    SideEffect { outerRegistry = registry }
                    val sibling = rememberSaveable { "small-sibling" }
                    holder.SaveableStateProvider(visit.value) {
                        val value = rememberSaveable { if (restoreProbe.value == "large") text else "new" }
                        Text("${visit.value}:${value.length}:$sibling")
                    }
                }
            }
        }
        ui.onNodeWithText("first:${text.length}:small-sibling").assertIsDisplayed()
        mainThread { visit.value = "second"; restoreProbe.value = "small" }
        ui.onNodeWithText("second:3:small-sibling").assertIsDisplayed()
        mainThread { visit.value = "first" }
        ui.onNodeWithText("first:${text.length}:small-sibling").assertIsDisplayed()
        mainThread {
            assertEquals(listOf("small-sibling"), outerRegistry.performSave().values.flatten())
            val state = Bundle()
            instrumentation.callActivityOnSaveInstanceState(activity, state)
            val parcel = Parcel.obtain()
            try {
                parcel.writeBundle(state)
                assertTrue("chat state went into Binder: ${parcel.dataSize()} bytes", parcel.dataSize() < 64 * 1024)
            } finally { parcel.recycle() }
        }
    }

    fun testJournalReopensAtLatestOwnerAndClearsFollowBottomBookmark() {
        val file = File(fixture.application.filesDir, "viewport-test")
        val first = ChatViewportAnchor("message-a", "key-a", 17)
        val latest = ChatViewportAnchor("message-a", "updated-key-a", 59)
        val other = ChatViewportAnchor("message-b", "key-b", 12)
        val journal = ChatViewportJournal(file)
        try {
            journal.offer("conversation-a", first)
            journal.offer("conversation-b", other)
            journal.offer("conversation-a", latest)
            awaitControl("latest anchors committed to the private file") {
                runCatching { file.readBytes().decodeToString().contains("updated-key-a") }.getOrDefault(false)
            }
        } finally { journal.close() }
        val reopened = ChatViewportJournal(file)
        try {
            assertEquals(latest, reopened.read("conversation-a"))
            assertEquals(other, reopened.read("conversation-b"))
            val originalLength = file.length()
            reopened.offer("conversation-a", null)
            awaitControl("follow-bottom removal committed") { file.length() in 1L until originalLength }
        } finally { reopened.close() }
        val cleared = ChatViewportJournal(file)
        try {
            assertNull(cleared.read("conversation-a"))
            assertEquals(other, cleared.read("conversation-b"))
        } finally { cleared.close() }
    }

    fun testFreshActivityRestoresSavedMessageInsteadOfReturningToTail() {
        val conversation = fixture.database.create("default")
        fun row(id: String, run: RunId, role: String) = Message(MessageId(id), conversation.id, run, role,
            listOf(MessageBlock.Text("body", "$id\n".repeat(10))), RunStatus.COMPLETED)
        repeat(8) { n ->
            val run = RunId("viewport-run-$n")
            val answer = row("viewport-answer-$n", run, Message.ASSISTANT_ROLE)
            fixture.database.send(row("viewport-user-$n", run, Message.USER_ROLE), answer.copy(status = RunStatus.RUNNING))
            fixture.database.save(answer)
        }
        val before = "viewport-user-2"
        val key = TimelineAnchor(conversation.id.value, "viewport-run-2", before, 0).listKey
        // The selected owner is durable, just as it would be after a normal visit.
        val selected = fixture.controller.preferences.edit().putString("selected", conversation.id.value).commit()
        assertTrue(selected)
        mainThread { activity.finish() }
        awaitControl("old Activity gone") { activity.isDestroyed }
        fixture.controller.viewportJournal.offer(conversation.id.value, ChatViewportAnchor(before, key, 21))
        activity = startMain()
        awaitUniqueTag("chat-turn:$before")
        ui.onNodeWithTag("chat-turn:$before").assertIsDisplayed()
        assertEquals(conversation.id, ConversationId(fixture.controller.preferences.getString("selected", null)!!))
    }
}
