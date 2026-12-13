package app.daiyu.android

import app.daiyu.android.domain.*
import java.util.UUID
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*

/** Real Activity callbacks, Controller worker and SQLite; no provider or external tool requests. */
class MessageActionsActivityTest : WiredActivityTestCase() {
    override val requiresWindowDraw get() = name == "testStoppedAssistantSettlingRevalidatesTheUnchangedUserWithoutLosingItsEdit"
    private fun field(name: String): Any? = when (name) {
        "draft" -> call("getDraft")
        "composerShortcutPick" -> call("getComposerShortcutPick")
        "chatState" -> call("getChatState")
        "prompt" -> call("getPrompt")
        else -> MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(activity)
    }
    private fun call(name: String) = MainActivity::class.java.declaredMethods
        .single { it.name == name && it.parameterCount == 0 }.apply { isAccessible = true }.invoke(activity)
    private fun seed(customizeUser: (Message) -> Message = { it }): Pair<Conversation, Message> {
        val conversation = fixture.database.create("default")
        val suffix = UUID.randomUUID().toString()
        val user = customizeUser(Message(MessageId("user-$suffix"), conversation.id, RunId("run-$suffix"),
            Message.USER_ROLE, listOf(MessageBlock.Text("body", "original user")), RunStatus.COMPLETED))
        val assistant = user.copy(id = MessageId("assistant-$suffix"), role = Message.ASSISTANT_ROLE,
            blocks = listOf(MessageBlock.Text("answer", "original answer")), status = RunStatus.RUNNING)
        fixture.database.send(user, assistant)
        fixture.database.save(assistant.copy(status = RunStatus.COMPLETED))
        return conversation to user
    }
    private fun readySnapshot() {
        awaitControl("message snapshot complete") {
            !fixture.controller.dataBusy && field("messageActionSnapshot") != null
        }
    }

    fun testGeneratingActivityOnlyAllowsCopyAndActualBranchWithoutTheSnapshotDialog() {
        val (conversation, user) = seed()
        mainThread { activity.select(conversation) }; readySnapshot()
        val session = fixture.session("source answer", held = true, holdSeconds = 60)
        try {
            setDraft("held message")
            node("chat-send").assertIsDisplayed().assertIsEnabled()
                .performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
            awaitTextSendResult(activity)
            assertTrue(session.entered.await(15, java.util.concurrent.TimeUnit.SECONDS))
            assertDraft("")
            assertEquals("held message", fixture.database.messages(conversation.id).map { it.second }
                .last { it.role == Message.USER_ROLE }.blocks.filterIsInstance<MessageBlock.Text>().single().text)
            awaitControl("generating controls disabled") { !retainedControls(activity).messageActionsEnabled }
            val source = checkNotNull(fixture.controller.active)
            val controls = retainedControls(activity)
            assertTrue(controls.messageBranchEnabled)
            mainThread {
                controls.onDeleteTurn(user.id.value)
                controls.onEditUser(user.id.value)
                controls.onRegenerate(user.id.value)
                controls.onSpeak(user.id.value)
                controls.onCopy(user.id.value)
            }
            assertNull(field("prompt")); assertNull(call("getInlineMessageEditor"))
            var copied = ""
            mainThread {
                val clipboard = activity.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                copied = clipboard.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
                controls.onBranch(user.id.value)
            }
            assertEquals("original user", copied)
            awaitControl("branch committed while model remains held") {
                !fixture.controller.dataBusy && fixture.database.conversations().any { it.id != conversation.id }
            }
            val branchId = fixture.database.conversations().single { it.id != conversation.id }.id
            awaitControl("branch selected while model remains held") {
                val current = field("chatState") as app.daiyu.android.ui.screens.chat.conversation.ChatScreenState
                current.conversationKey == branchId.value && field("dataRevision") == fixture.controller.dataRevision
            }
            assertEquals(1L, session.release.count)
            assertEquals(source.id, fixture.controller.active?.id)
            assertEquals(1L, session.cancelled.count)
            val branches = fixture.database.conversations().filter { it.id != conversation.id }
            assertEquals(1, branches.size)
            assertEquals(listOf("original user"), fixture.database.messages(branches.single().id).map {
                it.second.blocks.filterIsInstance<MessageBlock.Text>().single().text
            })
            assertNull(field("prompt")); assertEquals(1, fixture.opens.get())
        } finally { session.release.countDown() }
        awaitControl("source run drained") { fixture.controller.active == null }
    }


    fun testIdleConversationCanRegenerateWhileAnotherConversationRuns() {
        val (source, _) = seed()
        val (idle, _) = seed()
        mainThread { activity.select(source) }; readySnapshot()
        val held = fixture.session("source answer", held = true, holdSeconds = 60)
        try {
            setDraft("held in source")
            node("chat-send").assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
            awaitTextSendResult(activity)
            assertTrue(held.entered.await(15, java.util.concurrent.TimeUnit.SECONDS))
            val running = checkNotNull(fixture.controller.activeFor(source.id))
            awaitControl("source history controls disabled") { !retainedControls(activity).messageActionsEnabled }

            mainThread { activity.select(idle) }; readySnapshot()
            val state = field("chatState") as app.daiyu.android.ui.screens.chat.conversation.ChatScreenState
            assertEquals(idle.id.value, state.conversationKey)
            val answer = state.turns.filterIsInstance<app.daiyu.android.ui.screens.chat.conversation.ChatTurnUi.Assistant>().single()
            val regenerateTag = "message-regenerate:${answer.actionKey}"
            awaitUniqueTag(regenerateTag)
            val replacement = fixture.session("independent replacement", held = false)
            node(regenerateTag).assertIsEnabled().performClick()
            awaitUniqueTag("regenerate-confirm-dialog")
            node("dialog-confirm").assertIsEnabled().performClick()
            assertTrue(replacement.entered.await(15, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(running.id, fixture.controller.activeFor(source.id)?.id)
            assertEquals(1L, held.release.count)
            assertEquals(1L, held.cancelled.count)
        } finally { held.release.countDown() }
        awaitControl("both runs drained") { fixture.controller.active == null }
    }

    fun testNormalCopyProjectsTerminalOutputWithoutChangingStoredOrOtherBlocks() {
        val conversation = fixture.database.create("default")
        val user = Message(MessageId("terminal-copy-user"), conversation.id, RunId("terminal-copy-run"),
            Message.USER_ROLE, listOf(MessageBlock.Text("prompt", "run command")), RunStatus.COMPLETED)
        val raw = "\u001b[31mfirst\u001b[m\r\n" + "row\r\n".repeat(4_500) + "\u001b[32mlast\u001b[m\r\n"
        val receipt = org.json.JSONObject().put("ok", true).put("stdout", raw)
            .put("stdout_base64", java.util.Base64.getEncoder().encodeToString(raw.toByteArray())).toString()
        val otherReceipt = """{"stdout":"not terminal","other":"keep the receipt"}"""
        val assistant = user.copy(id = MessageId("terminal-copy-assistant"), role = Message.ASSISTANT_ROLE,
            blocks = listOf(
                MessageBlock.Tool(ToolInvocation(ToolCallId("terminal-copy"), "terminal_exec", "{}"), receipt),
                MessageBlock.Tool(ToolInvocation(ToolCallId("ordinary-copy"), "read_text_file", "{}"), otherReceipt),
                MessageBlock.Text("reply", "answer"),
            ), status = RunStatus.COMPLETED)
        fixture.database.send(user, assistant.copy(blocks = emptyList(), status = RunStatus.RUNNING))
        fixture.database.save(assistant)
        mainThread { activity.select(conversation) }; readySnapshot()
        mainThread {
            retainedControls(activity).onCopy(assistant.id.value)
            val clipboard = checkNotNull(activity.getSystemService(android.content.ClipboardManager::class.java))
            assertEquals("first\n" + "row\n".repeat(4_500) + "last\n\nread_text_file: $otherReceipt\nanswer",
                clipboard.primaryClip?.getItemAt(0)?.text?.toString())
        }
        val stored = fixture.database.messages(conversation.id).map { it.second }.single { it.id == assistant.id }
        assertEquals(receipt, stored.blocks.filterIsInstance<MessageBlock.Tool>().first().result)
    }

    fun testPendingPreviewCopiesOnlyItsExactTextBeforeHistoryIsAvailable() {
        val key = "pending-user-copy"
        val text = "just sent 中文 👋"
        mainThread {
            val delegate = MainActivity::class.java.getDeclaredField("chatState\$delegate").apply { isAccessible = true }
                .get(activity) as androidx.compose.runtime.MutableState<app.daiyu.android.ui.screens.chat.conversation.ChatScreenState>
            val original = delegate.value
            val clipboard = activity.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            try {
                delegate.value = original.copy(turns = emptyList(), submissionPreview =
                    app.daiyu.android.ui.screens.chat.conversation.ChatSubmissionPreview(key, text))
                clipboard.setPrimaryClip(android.content.ClipData.newPlainText("before", "unchanged"))
                retainedControls(activity).onCopy("different-preview")
                assertEquals("unchanged", clipboard.primaryClip?.getItemAt(0)?.text?.toString())
                retainedControls(activity).onCopy(key)
                assertEquals(text, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
                delegate.value = delegate.value.copy(turns = listOf(
                    app.daiyu.android.ui.screens.chat.conversation.ChatTurnUi.User("settled-user", "stored message")),
                    submissionPreview = app.daiyu.android.ui.screens.chat.conversation.ChatSubmissionPreview(key, text,
                        settledUserId = "settled-user"))
                clipboard.setPrimaryClip(android.content.ClipData.newPlainText("retired", "retired"))
                retainedControls(activity).onCopy(key)
                assertEquals("retired", clipboard.primaryClip?.getItemAt(0)?.text?.toString())
            } finally { delegate.value = original }
        }
        assertEquals(0, fixture.opens.get())
    }

    fun testActualEditCallbackFillsComposerAndCancelRestoresDraftAndHistory() {
        val (conversation, user) = seed()
        mainThread { activity.select(conversation) }; readySnapshot()
        mainThread {
            retainedControls(activity).onTextChange("saved composer draft")
            retainedControls(activity).onSelectionChange(2, 5)
        }
        val before = fixture.database.messages(conversation.id)
        mainThread { retainedControls(activity).onEditUser(user.id.value) }
        awaitControl("inline editor") { !fixture.controller.dataBusy && call("getInlineMessageEditor") != null }
        assertDraft("original user")
        assertEquals("saved composer draft", field("draft"))
        assertEquals("saved composer draft", fixture.database.conversations().single { it.id == conversation.id }.draft)
        mainThread {
            val state = field("chatState") as app.daiyu.android.ui.screens.chat.conversation.ChatScreenState
            assertEquals("original user", state.composer.text)
            assertTrue(state.composer.enabled)
            retainedControls(activity).onTextChange("cancelled edit")
            retainedControls(activity).onSelectionChange(1, 3)
            retainedControls(activity).onCancelMessageEdit()
            val restored = field("chatState") as app.daiyu.android.ui.screens.chat.conversation.ChatScreenState
            assertEquals("saved composer draft", restored.composer.text)
            assertEquals(2, restored.composer.selectionStart)
            assertEquals(5, restored.composer.selectionEnd)
        }
        assertNull(call("getInlineMessageEditor")); assertDraft("saved composer draft")
        assertEquals(before, fixture.database.messages(conversation.id))
        assertEquals(0, fixture.opens.get())
    }

    fun testUnsubmittedMessageEditSurvivesRepeatedPauseAndHomeWithOldCallbacksRevoked() {
        val (conversation, user) = seed()
        mainThread { activity.select(conversation) }; readySnapshot()
        mainThread {
            retainedControls(activity).onTextChange("ordinary draft stays separate")
            retainedControls(activity).onEditUser(user.id.value)
        }
        awaitControl("editing before background") { !fixture.controller.dataBusy && call("getInlineMessageEditor") != null }
        mainThread {
            retainedControls(activity).onTextChange("unsaved edited text")
            retainedControls(activity).onSelectionChange(2, 7)
        }
        val before = fixture.database.exportBackup()
        fun retainedEdit() {
            val state = field("chatState") as app.daiyu.android.ui.screens.chat.conversation.ChatScreenState
            assertEquals("unsaved edited text", state.composer.text)
            assertEquals(2, state.composer.selectionStart)
            assertEquals(7, state.composer.selectionEnd)
            assertEquals("ordinary draft stays separate", field("draft"))
            assertNotNull(call("getInlineMessageEditor"))
        }
        repeat(2) {
            lateinit var old: app.daiyu.android.ui.screens.chat.conversation.ChatScreenActions
            mainThread { old = retainedControls(activity) }
            realPauseResume(activity, atPause = {
                old.onTextChange("stale paused write"); old.onCancelMessageEdit(); old.onSend("unsaved edited text")
                assertNotNull(call("getInlineMessageEditor"))
            })
            readySnapshot()
            mainThread {
                old.onTextChange("stale resumed write"); old.onCancelMessageEdit(); old.onSend("unsaved edited text")
                retainedEdit()
            }
            val original = activity
            val stopped = java.util.concurrent.CountDownLatch(1)
            val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
                if (event == androidx.lifecycle.Lifecycle.Event.ON_STOP) stopped.countDown()
            }
            mainThread { old = retainedControls(activity); original.lifecycle.addObserver(observer) }
            try {
                assertTrue(instrumentation.uiAutomation.performGlobalAction(
                    android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME))
                assertTrue(stopped.await(5, java.util.concurrent.TimeUnit.SECONDS))
            } finally {
                mainThread { original.lifecycle.removeObserver(observer) }
                restoreOriginalHost(original)
            }
            awaitHostWindowFocus(original); readySnapshot()
            mainThread {
                old.onTextChange("stale stopped write"); old.onCancelMessageEdit(); old.onSend("unsaved edited text")
                retainedEdit()
            }
            assertSame(original, activity)
            assertEquals(before, fixture.database.exportBackup())
            assertEquals(0, fixture.opens.get())
        }
        fixture.session("regenerated once", held = false)
        mainThread { retainedControls(activity).onSend("unsaved edited text") }
        awaitControl("explicit save after fresh snapshot") { !fixture.controller.dataBusy && call("getInlineMessageEditor") == null && fixture.opens.get() == 1 }
        assertEquals("unsaved edited text", fixture.database.messages(conversation.id).first().second.blocks.filterIsInstance<MessageBlock.Text>().single().text)
        assertEquals("ordinary draft stays separate", fixture.database.conversations().single { it.id == conversation.id }.draft)
    }

    fun testStoppedAssistantSettlingRevalidatesTheUnchangedUserWithoutLosingItsEdit() {
        val (conversation, user) = seed()
        mainThread { activity.select(conversation) }; readySnapshot()
        mainThread {
            retainedControls(activity).onTextChange("separate ordinary draft")
            retainedControls(activity).onEditUser(user.id.value)
        }
        awaitControl("edit opened before stop receipt") { !fixture.controller.dataBusy && call("getInlineMessageEditor") != null }
        lateinit var old: app.daiyu.android.ui.screens.chat.conversation.ChatScreenActions
        mainThread {
            retainedControls(activity).onTextChange("keep my edited question")
            retainedControls(activity).onSelectionChange(2, 8)
            old = retainedControls(activity)
        }
        val editor = checkNotNull(call("getInlineMessageEditor"))
        val additions = editor.javaClass.getDeclaredMethod("getAdditions").apply { isAccessible = true }.invoke(editor)
        val beforeRevision = (field("messageActionSnapshot") as app.daiyu.android.storage.MessageActionSnapshot).revision
        val completed = java.util.concurrent.atomic.AtomicReference<Boolean?>(null)
        mainThread {
            fixture.controller.dataTask(importing = true, completed = { completed.set(it) }, work = {
                val blocks = org.json.JSONArray().put(org.json.JSONObject()
                    .put("type", "text").put("item", "answer").put("text", "settled stopped assistant"))
                check(fixture.database.writableDatabase.update("messages", android.content.ContentValues().apply {
                    put("blocks", blocks.toString()); put("status", RunStatus.STOPPED.name); put("error", "stop receipt settled")
                }, "conversation_id=? AND run_id=? AND role='assistant'",
                    arrayOf(conversation.id.value, user.runId.value)) == 1)
                "settled stop receipt"
            })
        }
        awaitControl("unchanged user revalidated after stop receipt") {
            val snapshot = field("messageActionSnapshot") as? app.daiyu.android.storage.MessageActionSnapshot
            val state = field("chatState") as app.daiyu.android.ui.screens.chat.conversation.ChatScreenState
            completed.get() == true && !fixture.controller.dataBusy && snapshot != null &&
                snapshot.revision != beforeRevision && !state.composer.editingMessageBlocked
        }
        mainThread {
            old.onTextChange("stale callback"); old.onCancelMessageEdit(); old.onSend("keep my edited question")
            val state = field("chatState") as app.daiyu.android.ui.screens.chat.conversation.ChatScreenState
            assertEquals("keep my edited question", state.composer.text)
            assertEquals(2, state.composer.selectionStart); assertEquals(8, state.composer.selectionEnd)
            assertFalse(state.composer.editingMessageBlocked)
            assertEquals("separate ordinary draft", field("draft"))
        }
        val refreshedEditor = checkNotNull(call("getInlineMessageEditor"))
        assertSame(additions, refreshedEditor.javaClass.getDeclaredMethod("getAdditions").apply { isAccessible = true }.invoke(refreshedEditor))
        assertEquals(0, fixture.opens.get())
        fixture.session("regenerated edited answer", held = false)
        val previousAutoAdvance = ui.mainClock.autoAdvance
        try {
            ui.mainClock.autoAdvance = false
            instrumentation.runOnMainSync { retainedControls(activity).onSend("keep my edited question") }
            ui.waitUntil(5_000) {
                ui.mainClock.advanceTimeByFrame()
                awaitNativeWindowDraw(activity.window.decorView)
                var saved = false
                instrumentation.runOnMainSync {
                    saved = !fixture.controller.dataBusy && call("getInlineMessageEditor") == null && fixture.opens.get() == 1
                }
                saved && ui.onAllNodesWithContentDescription("复制回答", useUnmergedTree = true).fetchSemanticsNodes().size == 1 &&
                    ui.onAllNodesWithTag("chat-draft").fetchSemanticsNodes().size == 1
            }
        } finally { ui.mainClock.autoAdvance = previousAutoAdvance }
        awaitControl("one explicit save after revalidation") {
            !fixture.controller.dataBusy && call("getInlineMessageEditor") == null && fixture.opens.get() == 1
        }
        val rewritten = fixture.database.messages(conversation.id).first().second
        assertEquals(user.id, rewritten.id)
        assertEquals("keep my edited question", rewritten.blocks.filterIsInstance<MessageBlock.Text>().single().text)
        assertEquals("separate ordinary draft", fixture.database.conversations().single { it.id == conversation.id }.draft)
    }

    fun testSnapshotWaitsForDurableHistoryDuringStoppedReplyRefresh() {
        val (conversation, user) = seed()
        mainThread { activity.select(conversation) }; readySnapshot()
        mainThread { retainedControls(activity).onEditUser(user.id.value) }
        awaitControl("edit open") { !fixture.controller.dataBusy && call("getInlineMessageEditor") != null }
        val requested = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val readerField = MainActivity::class.java.getDeclaredField("loadedWindowReader").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val original = readerField.get(activity) as (ConversationId, Long, Int) -> List<Pair<Long, Message>>
        val delayed: (ConversationId, Long, Int) -> List<Pair<Long, Message>> = { id, before, limit ->
            requested.countDown()
            check(release.await(15, java.util.concurrent.TimeUnit.SECONDS))
            original(id, before, limit)
        }
        try {
            mainThread {
                retainedControls(activity).onTextChange("keep edited text")
                readerField.set(activity, delayed)
                fixture.controller.dataTask(importing = true, work = {
                    fixture.database.writableDatabase.execSQL(
                        "UPDATE messages SET status='STOPPED',error='settled receipt' WHERE run_id=? AND role='assistant'",
                        arrayOf(user.runId.value))
                    "settled"
                })
            }
            assertTrue(requested.await(10, java.util.concurrent.TimeUnit.SECONDS))
            mainThread {
                assertNull(field("messageActionAttempted"))
                val state = field("chatState") as app.daiyu.android.ui.screens.chat.conversation.ChatScreenState
                assertEquals("keep edited text", state.composer.text)
                assertTrue(state.composer.editingMessageBlocked)
            }
        } finally {
            release.countDown()
            mainThread { readerField.set(activity, original) }
        }
        awaitControl("fresh durable snapshot revalidates edit") {
            val state = field("chatState") as app.daiyu.android.ui.screens.chat.conversation.ChatScreenState
            field("messageActionSnapshot") != null && !state.composer.editingMessageBlocked &&
                state.composer.text == "keep edited text"
        }
        assertEquals(0, fixture.opens.get())
    }

    fun testSameConversationRevisionChangeKeepsUnsavedTextAndBlocksOldTarget() {
        val (conversation, user) = seed()
        mainThread { activity.select(conversation) }; readySnapshot()
        mainThread { retainedControls(activity).onEditUser(user.id.value) }
        awaitControl("edit opened") { !fixture.controller.dataBusy && call("getInlineMessageEditor") != null }
        val beforeDataRevision = fixture.controller.dataRevision
        val beforeSnapshotRevision = (field("messageActionSnapshot") as app.daiyu.android.storage.MessageActionSnapshot).revision
        val completed = java.util.concurrent.atomic.AtomicReference<Boolean?>(null)
        mainThread {
            retainedControls(activity).onTextChange("keep this unsaved text")
            retainedControls(activity).onSelectionChange(1, 6)
            fixture.controller.dataTask(importing = true, completed = { completed.set(it) }, work = {
                val replacement = user.copy(blocks = listOf(MessageBlock.Text("body", "external revision")))
                val db = fixture.database.writableDatabase
                db.beginTransaction()
                try {
                    val blocks = org.json.JSONArray().put(org.json.JSONObject()
                        .put("type", "text").put("item", "body").put("text", "external revision"))
                    val changed = db.update("messages", android.content.ContentValues().apply {
                        put("blocks", blocks.toString())
                    }, "id=? AND conversation_id=? AND run_id=? AND role='user' AND status='COMPLETED'",
                        arrayOf(user.id.value, conversation.id.value, user.runId.value))
                    check(changed == 1)
                    check(fixture.database.storedMessage(db, conversation.id, user.id.value) == replacement)
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
                "updated fixture"
            })
        }
        awaitControl("external revision write completed") {
            !fixture.controller.dataBusy && completed.get() != null
        }
        assertEquals(true, completed.get())
        awaitControl("new message revision snapshot complete") {
            val snapshot = field("messageActionSnapshot") as? app.daiyu.android.storage.MessageActionSnapshot;
            !fixture.controller.dataBusy && fixture.controller.dataRevision > beforeDataRevision &&
                snapshot != null && snapshot.revision != beforeSnapshotRevision
        }
        mainThread {
            val state = field("chatState") as app.daiyu.android.ui.screens.chat.conversation.ChatScreenState
            assertEquals("keep this unsaved text", state.composer.text)
            assertEquals(1, state.composer.selectionStart)
            assertEquals(6, state.composer.selectionEnd)
            assertTrue(state.composer.editingMessageBlocked)
            retainedControls(activity).onSend("keep this unsaved text")
        }
        assertEquals("external revision", fixture.database.messages(conversation.id).first().second.blocks.filterIsInstance<MessageBlock.Text>().single().text)
        assertEquals(0, fixture.opens.get())
        mainThread { retainedControls(activity).onCancelMessageEdit() }
        assertNull(call("getInlineMessageEditor"))
    }

    fun testOldInlineEditorCallbacksCannotOverwriteOrCancelANewVisit() {
        val (conversation, user) = seed()
        mainThread { activity.select(conversation) }; readySnapshot()
        mainThread { retainedControls(activity).onEditUser(user.id.value) }
        awaitControl("first inline edit") { !fixture.controller.dataBusy && call("getInlineMessageEditor") != null }
        lateinit var old: app.daiyu.android.ui.screens.chat.conversation.ChatScreenActions
        mainThread { old = retainedControls(activity); old.onCancelMessageEdit() }
        mainThread { retainedControls(activity).onEditUser(user.id.value) }
        awaitControl("second inline edit") { !fixture.controller.dataBusy && call("getInlineMessageEditor") != null }
        val current = call("getInlineMessageEditor")
        mainThread { old.onTextChange("stale"); old.onCancelMessageEdit(); old.onSend("original user") }
        assertSame(current, call("getInlineMessageEditor"))
        assertDraft("original user")
        assertEquals("", field("draft"))
        assertEquals("original user", (field("chatState") as app.daiyu.android.ui.screens.chat.conversation.ChatScreenState).composer.text)
        assertEquals(0, fixture.opens.get())
    }

    fun testOldCallbackAfterNewEditorCannotBranchOrMutateDraft() {
        val (conversation, user) = seed()
        mainThread { activity.select(conversation) }; readySnapshot()
        lateinit var old: app.daiyu.android.ui.screens.chat.conversation.ChatScreenActions
        mainThread { old = retainedControls(activity); activity.select(null) }
        mainThread { old.onBranch(user.id.value); old.onEditUser(user.id.value) }
        assertEquals(1, fixture.database.conversations().size)
        assertDraft("")
        assertEquals(0, fixture.opens.get())
    }

    fun testComposerReferenceEditsStayTemporaryAndSaveUsesMessageRevision() {
        val (conversation, user) = seed()
        mainThread { activity.select(conversation) }; readySnapshot()
        mainThread { retainedControls(activity).onTextChange("unrelated draft") }
        mainThread { retainedControls(activity).onEditUser(user.id.value) }
        awaitControl("composer editing") { !fixture.controller.dataBusy && call("getInlineMessageEditor") != null }
        mainThread {
            assertTrue(retainedControls(activity).onProjectedDraftEdit!!.invoke("original user", "edited @file.txt", 6, 6))
        }
        assertDraft("edited @file.txt")
        assertEquals("unrelated draft", field("draft"))
        assertEquals("unrelated draft", fixture.database.conversations().single { it.id == conversation.id }.draft)
        assertEquals("edited @file.txt", (field("chatState") as app.daiyu.android.ui.screens.chat.conversation.ChatScreenState).composer.text)
        fixture.session("edited answer", held = false)
        mainThread { retainedControls(activity).onSend("edited @file.txt") }
        awaitControl("edit save accepted") { !fixture.controller.dataBusy && call("getInlineMessageEditor") == null && fixture.opens.get() == 1 }
        val rewritten = fixture.database.messages(conversation.id).first().second
        assertEquals(user.id, rewritten.id)
        assertEquals("edited @file.txt", rewritten.blocks.filterIsInstance<MessageBlock.Text>().single().text)
        assertEquals("unrelated draft", fixture.database.conversations().single { it.id == conversation.id }.draft)
        assertEquals(1, fixture.opens.get())
    }

    fun testOriginalImagesReturnToComposerWithoutChangingHistoryOrDraft() {
        val (conversation, user) = seed { original ->
            val images = (0..1).map { index -> MessageBlock.Image(MessageImageReference(
                MessageImageOwner(original.conversationId.value, original.id.value), UUID.randomUUID().toString(),
                "image/png", 64, (if (index == 0) "a" else "b").repeat(64), 2, 2)) }
            original.copy(blocks = original.blocks + images)
        }
        val images = user.blocks.filterIsInstance<MessageBlock.Image>()
        mainThread { activity.select(conversation) }; readySnapshot()
        val before = fixture.database.messages(conversation.id)
        mainThread { retainedControls(activity).onTextChange("kept draft"); retainedControls(activity).onEditUser(user.id.value) }
        awaitControl("image edit") { !fixture.controller.dataBusy && call("getInlineMessageEditor") != null }
        val editor = checkNotNull(call("getInlineMessageEditor"))
        val restored = editor.javaClass.getDeclaredMethod("getImages").apply { isAccessible = true }.invoke(editor) as List<*>
        assertEquals(images.map { it.reference }, restored.map {
            (it as app.daiyu.android.ui.screens.chat.conversation.MessageContentUi.Image).image.reference
        })
        mainThread { retainedControls(activity).onCancelMessageEdit() }
        assertDraft("kept draft")
        assertEquals(before, fixture.database.messages(conversation.id))
        assertEquals(0, fixture.opens.get())
    }

    fun testEditImageMovesToPendingBubbleBeforeWorkerReceiptAndRestoresOnRejection() {
        val (conversation, user) = seed { original ->
            val image = MessageImageReference(MessageImageOwner(original.conversationId.value, original.id.value),
                UUID.randomUUID().toString(), "image/png", 64, "a".repeat(64), 2, 2)
            original.copy(blocks = original.blocks + MessageBlock.Image(image))
        }
        mainThread { activity.select(conversation) }; readySnapshot()
        mainThread { retainedControls(activity).onEditUser(user.id.value) }
        awaitControl("inline image editor") { !fixture.controller.dataBusy && call("getInlineMessageEditor") != null }
        node("message-edit-cancel").assertIsDisplayed()
        // Hold only the worker, not the main thread or the controller's admission gate.
        val release = java.util.concurrent.CountDownLatch(1)
        val worker = ChatController::class.java.getDeclaredField("executor").apply { isAccessible = true }
            .get(fixture.controller) as java.util.concurrent.ExecutorService
        val preferences = fixture.application.getSharedPreferences("model-settings", 0)
        assertTrue(preferences.edit().putBoolean("credential-rebind-required", true).commit())
        worker.execute { release.await(45, java.util.concurrent.TimeUnit.SECONDS) }
        try {
            mainThread { retainedControls(activity).onSend("original user") }
            assertTrue(fixture.controller.dataBusy)
            val preview = (field("chatState") as app.daiyu.android.ui.screens.chat.conversation.ChatScreenState)
                .submissionPreview
            assertEquals(user.blocks.filterIsInstance<MessageBlock.Image>().single().reference,
                (preview?.editMedia?.originals?.single() as? app.daiyu.android.ui.screens.chat.conversation.MessageContentUi.Image)?.image?.reference)
            node("message-edit-cancel").assertDoesNotExist()
            node("message-edit-image:0").assertDoesNotExist()
            ui.onNode(hasTestTag("message-image:1") and hasAnyAncestor(hasTestTag("chat-send-preview")),
                useUnmergedTree = true).assertIsDisplayed()
            assertNotNull(call("getInlineMessageEditor"))
            assertEquals(0, fixture.opens.get())
        } finally { release.countDown() }
        try {
            awaitControl("original attachment restored after rejection") {
                !fixture.controller.dataBusy && retainedControls(activity).editingMessageKey != null
            }
        } finally { preferences.edit().remove("credential-rebind-required").commit() }
        node("message-edit-cancel").assertIsDisplayed()
        node("message-edit-image:0").assertIsDisplayed()
        assertEquals(user, fixture.database.messages(conversation.id).first().second)
        assertEquals(0, fixture.opens.get())
    }

    fun testEditingMatchingShortcutTextCannotWriteTheOrdinaryDraft() {
        val (conversation, user) = seed()
        mainThread { activity.select(conversation) }; readySnapshot()
        mainThread { retainedControls(activity).onTextChange("@"); retainedControls(activity).onEditUser(user.id.value) }
        awaitControl("shortcut edit") { !fixture.controller.dataBusy && call("getInlineMessageEditor") != null }
        mainThread {
            retainedControls(activity).onTextChange("@")
            val trigger = checkNotNull(app.daiyu.android.ui.screens.chat.conversation.ComposerShortcut.at("@", 1))
            retainedControls(activity).onReferenceShortcut(trigger, "@")
            assertEquals(false, call("composerShortcutAvailable"))
            assertNull(field("composerShortcutPick"))
            retainedControls(activity).onCancelMessageEdit()
        }
        assertDraft("@")
        assertEquals("@", fixture.database.conversations().single { it.id == conversation.id }.draft)
        assertEquals(0, fixture.opens.get())
    }

    private fun snapshotAfterTransientAdmissionRejection(holdGate: () -> (() -> Unit)) {
        val (conversation, _) = seed()
        mainThread { activity.select(conversation) }; readySnapshot()
        val before = fixture.database.messages(conversation.id)
        mainThread {
            val releaseGate = holdGate()
            try {
                call("invalidateMessageActionEditor")
                repeat(3) {
                    call("prepareMessageActionSnapshot")
                    assertNull(field("messageActionSnapshot"))
                    assertNull(field("messageActionLoading"))
                    assertNull(field("messageActionAttempted"))
                }
            } finally { releaseGate() }
            call("refresh")
        }
        readySnapshot()
        assertEquals(before, fixture.database.messages(conversation.id))
        assertEquals(0, fixture.opens.get())
        fixture.session("regenerated after gate released", held = false)
        mainThread { retainedControls(activity).onRegenerate(before.last().second.id.value) }
        awaitUniqueTag("regenerate-confirm-dialog")
        node("dialog-confirm").assertIsEnabled().performClick()
        awaitControl("regeneration accepted after transient snapshot rejection") {
            !fixture.controller.dataBusy && fixture.controller.active == null && fixture.opens.get() == 1
        }
        assertNull(field("prompt"))
        val messages = fixture.database.messages(conversation.id)
        assertEquals(before.first().second.id, messages.first().second.id)
        assertTrue(messages.last().second.blocks.filterIsInstance<MessageBlock.Text>()
            .any { it.text == "regenerated after gate released" })
    }

    fun testSnapshotRecoversAfterPreparationGateWithoutChangingHistory() {
        snapshotAfterTransientAdmissionRejection {
            val reserve = ChatController::class.java.declaredMethods.single {
                it.name.startsWith("reservePreparation") && it.parameterCount == 2
            }.apply { isAccessible = true }
            val release = ChatController::class.java.declaredMethods.single {
                it.name == "releasePreparation" && it.parameterCount == 1
            }.apply { isAccessible = true }
            val token = synchronized(fixture.controller) { reserve.invoke(fixture.controller, null, null) }
            val releaseGate: () -> Unit = { release.invoke(fixture.controller, token) }
            releaseGate
        }
    }

    fun testSnapshotRecoversAfterGenerationReaderGateWithoutChangingHistory() {
        snapshotAfterTransientAdmissionRejection {
            val readers = ChatController::class.java.getDeclaredField("generationReaders").apply { isAccessible = true }
            val previous = synchronized(fixture.controller) {
                readers.getInt(fixture.controller).also { readers.setInt(fixture.controller, it + 1) }
            }
            val releaseGate: () -> Unit = { synchronized(fixture.controller) { readers.setInt(fixture.controller, previous) } }
            releaseGate
        }
    }

    fun testLoadingSnapshotDoesNotOfferFailureRecoveryOrReplayRegeneration() {
        val (conversation, _) = seed()
        mainThread { activity.select(conversation) }; readySnapshot()
        val before = fixture.database.messages(conversation.id)
        val executor = ChatController::class.java.getDeclaredField("executor").apply { isAccessible = true }
            .get(fixture.controller) as java.util.concurrent.ExecutorService
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        executor.execute { entered.countDown(); release.await(15, java.util.concurrent.TimeUnit.SECONDS) }
        try {
            assertTrue(entered.await(15, java.util.concurrent.TimeUnit.SECONDS))
            mainThread {
                call("invalidateMessageActionEditor")
                call("prepareMessageActionSnapshot")
                assertNotNull(field("messageActionLoading"))
                retainedControls(activity).onRegenerate(before.last().second.id.value)
                assertNull(field("prompt"))
            }
            assertEquals(0, fixture.opens.get())
        } finally { release.countDown() }
        readySnapshot()
        assertNull(field("prompt"))
        assertEquals(before, fixture.database.messages(conversation.id))
        assertEquals(0, fixture.opens.get())
    }

    fun testFailedSnapshotRefreshConsumesKeyWithoutAutomaticRetry() {
        val (conversation, _) = seed()
        mainThread { activity.select(conversation) }; readySnapshot()
        val raw = fixture.database.writableDatabase
        val encoded = raw.rawQuery("SELECT blocks FROM messages WHERE conversation_id=? AND role='user'", arrayOf(conversation.id.value))
            .use { assertTrue(it.moveToFirst()); it.getString(0) }
        raw.execSQL("UPDATE messages SET blocks='invalid-json' WHERE conversation_id=? AND role='user'", arrayOf(conversation.id.value))
        mainThread { call("invalidateMessageActionEditor"); call("prepareMessageActionSnapshot") }
        awaitControl("failed snapshot drained") { !fixture.controller.dataBusy && field("messageActionLoading") == null }
        raw.execSQL("UPDATE messages SET blocks=? WHERE conversation_id=? AND role='user'", arrayOf(encoded, conversation.id.value))
        lateinit var attempted: Any
        mainThread {
            assertNull(field("messageActionSnapshot"))
            attempted = checkNotNull(field("messageActionAttempted"))
            repeat(4) { call("refresh") }
            assertSame(attempted, field("messageActionAttempted"))
            assertFalse(fixture.controller.dataBusy)
        }
        assertEquals(0, fixture.opens.get())
    }
}
