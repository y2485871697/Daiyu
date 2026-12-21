package app.daiyu.android

import androidx.compose.ui.test.*
import app.daiyu.android.delegation.ReasoningEffort
import app.daiyu.android.domain.Conversation
import app.daiyu.android.storage.ConversationDatabase
import app.daiyu.android.ui.model.ConversationReasoningPreference
import app.daiyu.android.workspace.ConversationWorkspaceBinding
import app.daiyu.android.workspace.ConversationWorkspaceCodec
import app.daiyu.android.workspace.ConversationWorkspaces
import kotlinx.coroutines.Job

/** Explicit New chat persists an empty owner without opening a model session. */
class ImmediateConversationActivityTest : WiredActivityTestCase() {
    private fun selectedConversation() = MainActivity::class.java.getDeclaredField("selected")
        .apply { isAccessible = true }.get(activity) as Conversation?

    private fun hostDraft() = MainActivity::class.java.getDeclaredMethod("getDraft")
        .apply { isAccessible = true }.invoke(activity) as String

    private fun selectionJob() = MainActivity::class.java.getDeclaredField("paneSelectionJob")
        .apply { isAccessible = true }.get(activity) as Job?

    private fun creating() = selectionJob() != null

    private fun assertEmptySelected(): Conversation {
        awaitControl("new owner committed and selected") { !creating() && selectedConversation() != null }
        lateinit var saved: Conversation
        mainThread {
            saved = checkNotNull(selectedConversation())
            assertEquals(saved.id.value, fixture.controller.preferences.getString("selected", null))
            assertEquals("", hostDraft())
            assertEquals("", fixture.database.conversations().single { it.id == saved.id }.draft)
            assertTrue(fixture.database.messages(saved.id).isEmpty())
            assertEquals(fixture.database.selectedAssistantId(), saved.assistantId)
        }
        assertEquals(0, fixture.opens.get())
        return saved
    }

    fun testMenuAndSidebarImmediatelyPersistSeparateEmptyConversations() {
        assertTrue(fixture.database.conversations().isEmpty())
        ui.onNodeWithContentDescription("更多").performClick()
        node("chat-menu:NEW_CHAT").performClick()
        val first = assertEmptySelected()
        ui.onNodeWithContentDescription("打开侧边栏").performClick()
        node("drawer-new").performClick()
        val second = assertEmptySelected()
        assertTrue(first.id != second.id)
        assertEquals(setOf(first.id, second.id), fixture.database.conversations().map { it.id }.toSet())
        ui.onNodeWithContentDescription("打开侧边栏").performClick()
        awaitUniqueTag("drawer-conversation:${second.id.value}")
        node("drawer-conversation:${second.id.value}").assertIsDisplayed().assertIsSelected()
    }

    fun testNewOwnerPreservesSourceDraftAndCopiesReasoningOnce() {
        val reasoning = ConversationReasoningPreference(fixture.controller.preferences)
        lateinit var source: Conversation
        mainThread {
            source = fixture.database.create(fixture.database.selectedAssistantId())
            fixture.database.draft(source.id, "原会话草稿")
            reasoning.set(source.id.value, ReasoningEffort.HIGH)
            activity.select(source)
            activity.createNewConversation()
        }
        val created = assertEmptySelected()
        assertEquals("原会话草稿", fixture.database.conversations().single { it.id == source.id }.draft)
        assertEquals(ReasoningEffort.HIGH, reasoning.snapshot(created.id.value))
        reasoning.set(created.id.value, ReasoningEffort.LOW)
        assertEquals(ReasoningEffort.HIGH, reasoning.snapshot(source.id.value))
    }

    fun testNewConversationCopiesSavedWorkspaceListAndActiveChoiceWithoutSharingEdits() {
        val database = fixture.database
        val root = java.io.File(fixture.application.filesDir, "workspace")
        val choices = listOf("first", "second").map { name ->
            val directory = root.resolve(name).apply { check(mkdirs()) }
            ConversationWorkspaceBinding.Private(directory.canonicalPath)
        }
        val original = ConversationWorkspaceCodec.encode(ConversationWorkspaces(choices, 1))
        assertTrue(database.bindWorkspace(null, null, original))

        ui.onNodeWithContentDescription("更多").performClick()
        node("chat-menu:NEW_CHAT").performClick()
        val first = assertEmptySelected()
        assertEquals(original, database.workspaceBinding(first.id))
        assertEquals(original, database.workspaceBinding(null))

        val updated = ConversationWorkspaceCodec.encode(ConversationWorkspaces(choices, 0))
        assertTrue(database.bindWorkspace(first.id, original, updated))
        ui.onNodeWithContentDescription("打开侧边栏").performClick()
        node("drawer-new").performClick()
        val second = assertEmptySelected()
        assertEquals(updated, database.workspaceBinding(second.id))
        assertTrue(database.bindWorkspace(second.id, updated, null))
        assertEquals(updated, database.workspaceBinding(first.id))
        assertEquals(original, database.workspaceBinding(null))
    }

    fun testIndependentComposerIsNotMovedIntoExplicitNewConversation() {
        setDraft("独立草稿")
        mainThread { activity.createNewConversation() }
        val created = assertEmptySelected()
        assertEquals("独立草稿", fixture.database.draft())
        assertNull(fixture.database.workspaceBinding(created.id))
        mainThread { activity.select(null) }
        mainThread { assertEquals("独立草稿", hostDraft()) }
        assertEquals(1, fixture.database.conversations().size)
    }

    fun testEmptyConversationSurvivesDatabaseReopenAndActivityRecreation() {
        mainThread { activity.createNewConversation() }
        val created = assertEmptySelected()
        val reopened = ConversationDatabase(fixture.application)
        try {
            assertEquals(created.id, reopened.conversations().single().id)
            assertTrue(reopened.messages(created.id).isEmpty())
        } finally {
            reopened.close()
        }
        activity = recreateActivity(activity)
        awaitControl("empty owner restored") { selectedConversation()?.id == created.id }
        assertEquals(created.id, assertEmptySelected().id)
    }

    fun testInlinePaneCompletionCannotRepublishFinishedJob() {
        mainThread {
            var running: Job? = null
            var registered: Job? = null
            // No suspension: force completion within the same main-thread call instead
            // of relying on the emulator to win a race between IO and Main.
            activity.launchPaneSelection {
                running = coroutineContext[Job]
                registered = selectionJob()
            }
            assertNotNull(running)
            assertSame(running, registered)
            assertTrue(checkNotNull(running).isCompleted)
            assertNull(selectionJob())
        }
    }

    fun testIgnoredCreateDoesNotPublishOwnerOrLoseOriginalDraft() {
        lateinit var source: Conversation
        mainThread {
            source = fixture.database.create(fixture.database.selectedAssistantId())
            fixture.database.draft(source.id, "保存的草稿")
            activity.select(source)
            fixture.database.writableDatabase.execSQL(
                "CREATE TEMP TRIGGER ignore_new_conversation BEFORE INSERT ON conversations BEGIN SELECT RAISE(IGNORE); END")
        }
        try {
            mainThread { activity.createNewConversation() }
            awaitControl("rejected insert settled") { !creating() }
        } finally {
            fixture.database.writableDatabase.execSQL("DROP TRIGGER ignore_new_conversation")
        }
        mainThread {
            assertEquals(source.id, selectedConversation()?.id)
            assertEquals("保存的草稿", hostDraft())
        }
        assertEquals(source.id, fixture.database.conversations().single().id)
        assertEquals(0, fixture.opens.get())

        // After the rejection the very next explicit tap must work with that draft.
        mainThread { activity.createNewConversation() }
        val retry = assertEmptySelected()
        assertTrue(retry.id != source.id)
        val saved = fixture.database.conversations()
        assertEquals(2, saved.size)
        assertEquals("保存的草稿", saved.single { it.id == source.id }.draft)
    }

    fun testNewChatReturnsToMainWhileWriterHeldAndCoalescesRepeatTap() {
        val writer = fixture.database.writableDatabase
        val ping = java.util.concurrent.CountDownLatch(1)
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        val error = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        writer.beginTransactionNonExclusive()
        try {
            main.post {
                try {
                    activity.createNewConversation()
                    activity.createNewConversation()
                    assertTrue(creating())
                    assertNull(selectedConversation())
                } catch (failure: Throwable) { error.set(failure) }
                main.post { ping.countDown() }
            }
            assertTrue("main stalled behind SQLite writer", ping.await(3, java.util.concurrent.TimeUnit.SECONDS))
            error.get()?.let { throw it }
        } finally { writer.endTransaction() }
        val created = assertEmptySelected()
        assertEquals(created.id, fixture.database.conversations().single().id)
    }

    fun testFallbackSelectionDoesNotCreateAConversation() {
        mainThread { repeat(2) { activity.select(null) } }
        assertTrue(fixture.database.conversations().isEmpty())
        assertNull(fixture.controller.preferences.getString("selected", null))
        assertEquals(0, fixture.opens.get())
    }
}
