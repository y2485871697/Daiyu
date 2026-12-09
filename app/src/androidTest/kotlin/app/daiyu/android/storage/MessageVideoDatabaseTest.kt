package app.daiyu.android.storage

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.test.InstrumentationTestCase
import app.daiyu.android.domain.*
import app.daiyu.android.domain.runtime.ExecutionPhase
import app.daiyu.android.domain.runtime.RunCheckpoint
import app.daiyu.android.media.video.MessageVideoOwner
import app.daiyu.android.media.video.MessageVideoReference
import app.daiyu.android.model.generation.*
import app.daiyu.android.model.videos.MessageVideoInput
import app.daiyu.android.testContext
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** Real application helper/transactions; references are metadata fixtures, not playable assets. */
@Suppress("DEPRECATION")
class MessageVideoDatabaseTest : InstrumentationTestCase() {
    private lateinit var scoped: Context
    private lateinit var database: ConversationDatabase
    private var runtime: SQLiteRuntimeStore? = null

    override fun setUp() {
        super.setUp()
        scoped = testContext(instrumentation.targetContext, "message-video-${UUID.randomUUID()}-")
        database = ConversationDatabase(scoped)
    }

    override fun tearDown() {
        try {
            runtime?.close()
            database.close()
            scoped.deleteDatabase("conversations.db")
            File(scoped.getDatabasePath("conversations.db").canonicalPath + ".runtime-owner").delete()
        } finally { super.tearDown() }
    }

    private fun reopen() {
        check(runtime == null)
        database.close()
        database = ConversationDatabase(scoped)
    }

    private fun pair(id: ConversationId): Pair<Message, Message> {
        val key = UUID.randomUUID().toString()
        val user = Message(MessageId("user-$key"), id, RunId("run-$key"), Message.USER_ROLE,
            listOf(MessageBlock.Text("question", "video question")), RunStatus.COMPLETED)
        return user to user.copy(id = MessageId("assistant-$key"), role = Message.ASSISTANT_ROLE,
            blocks = emptyList(), status = RunStatus.RUNNING)
    }

    private fun input(message: Message): MessageVideoInput {
        val owner = MessageVideoOwner(message.conversationId.value, message.id.value)
        return MessageVideoInput(owner, listOf(MessageVideoReference(owner, UUID.randomUUID().toString(),
            "video/mp4", 91_234L, "0123456789abcdef".repeat(4), 12_345L, 1920, 1080)))
    }

    // MessageVideoInput intentionally has identity equality; compare every persisted value instead.
    private fun projection(inputs: List<MessageVideoInput>) = inputs.map { it.owner to it.references }

    private fun rejects(action: () -> Unit) {
        try { action() } catch (_: Exception) { return }
        fail("Expected fail-closed database rejection")
    }

    private fun table(name: String): List<List<String?>> = database.readableDatabase
        .rawQuery("SELECT * FROM $name ORDER BY rowid", null).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add((0 until cursor.columnCount).map { column ->
                    when (cursor.getType(column)) {
                        Cursor.FIELD_TYPE_NULL -> null
                        Cursor.FIELD_TYPE_BLOB -> "blob:" + cursor.getBlob(column).joinToString("") {
                            "%02x".format(it.toInt() and 255)
                        }
                        else -> cursor.getType(column).toString() + ":" + cursor.getString(column)
                    }
                })
            }
        }

    private fun snapshot() = listOf("conversations", "composer", "messages", "runtime_checkpoints", "generation_attempts", "generation_outputs").associateWith(::table)

    private fun assertUnchanged(before: Map<String, List<List<String?>>>) {
        assertEquals(before, snapshot())
        reopen()
        assertEquals(before, snapshot())
    }

    private fun payload(message: Message): String = database.readableDatabase.rawQuery(
        "SELECT blocks FROM messages WHERE id=?", arrayOf(message.id.value)).use {
        assertTrue(it.moveToFirst()); it.getString(0)
    }

    private fun replacePayload(message: Message, encoded: String) {
        assertEquals(1, database.writableDatabase.update("messages", ContentValues().apply {
            put("blocks", encoded)
        }, "id=?", arrayOf(message.id.value)))
    }

    private fun physicalHistory(id: ConversationId): List<Message> {
        var before = Long.MAX_VALUE
        var result = emptyList<Message>()
        while (true) {
            val page = database.messages(id, before = before, limit = 17)
            if (page.isEmpty()) return result
            result = page.map { it.second } + result
            before = page.first().first
        }
    }

    fun testVersion35MigratesOrderedVideosAndCheckpointBeforeRemovingSideTables() {
        val id = database.create(database.selectedAssistantId()).id
        val (user, reply) = pair(id)
        val supplement = user.copy(id = MessageId("legacy-supplement"))
        val assistant = reply.copy(historySegments = listOf(
            MessageHistorySegment(reply.id, Message.ASSISTANT_ROLE, emptyList()),
            MessageHistorySegment(supplement.id, Message.USER_ROLE, supplement.blocks)))
        val first = input(user)
        val userInputs = listOf(MessageVideoInput(first.owner, first.references + input(user).references))
        val segmentInputs = listOf(input(supplement))
        database.send(user, assistant)
        // Seed the checkpoint written by the old app, before a video block existed.
        val checkpoint = RunCheckpoint(assistant, listOf(user), ExecutionPhase.BOUNDARY,
            owner = "legacy").copy(revision = 1)
        val db = database.writableDatabase
        db.execSQL("INSERT INTO runtime_checkpoints(message_id,conversation_id,run_id,owner,revision,phase,process_owner,payload) VALUES(?,?,?,?,?,?,?,?)",
            arrayOf<Any>(assistant.id.value, id.value, assistant.runId.value, checkpoint.owner, 1, checkpoint.phase.name,
                "old-process", RunCheckpointCodec.encode(checkpoint)))
        db.execSQL("CREATE TABLE message_video_inputs(message_id TEXT PRIMARY KEY, payload TEXT NOT NULL)")
        db.execSQL("CREATE TABLE message_video_witnesses(message_id TEXT PRIMARY KEY)")
        listOf(user to userInputs, assistant to segmentInputs).forEach { (row, inputs) ->
            db.execSQL("INSERT INTO message_video_inputs VALUES(?,?)", arrayOf(row.id.value, MessageVideoInputCodec.encode(row, inputs)))
        }
        db.version = 35
        reopen()
        val rows = physicalHistory(id)
        assertEquals(listOf(user.withVideoInputs(userInputs), assistant.withVideoInputs(segmentInputs)), rows)
        assertEquals(36, database.readableDatabase.version)
        database.readableDatabase.rawQuery("SELECT name FROM sqlite_master WHERE name IN ('message_video_inputs','message_video_witnesses')", null).use {
            assertFalse(it.moveToFirst())
        }
        val updated = checkNotNull(SQLiteRuntimeStore.readCheckpointSnapshot(database.readableDatabase, assistant.id.value))
        assertEquals(checkpoint.copy(message = rows.last(), history = listOf(rows.first())), updated)
        SQLiteRuntimeStore.acquire(database).use { it.recoverPending() }
        assertEquals(rows.last().historySegments, physicalHistory(id).last().historySegments)
    }

    fun testCompactedHistoryRequiresExactLiveCheckpointAndTrustedSummaryWithoutWriting() {
        val conversation = database.create(database.selectedAssistantId()).id
        val (plain, assistant) = pair(conversation)
        val user = plain.withVideoInputs(listOf(input(plain)))
        database.send(user, assistant)
        val summaryId = "summary-fixture"
        val summary = user.copy(id = MessageId(summaryId), runId = RunId(summaryId),
            blocks = listOf(MessageBlock.Text("summary", app.daiyu.android.context.SummaryCheckpoint.frame("retained evidence"))))
        val history = listOf(summary, user)
        val checkpoint = RunCheckpoint(assistant, history, ExecutionPhase.BOUNDARY,
            owner = "compaction-fixture", revision = 1,
            context = app.daiyu.android.domain.runtime.RunContextCheckpoint(compactions = 1, summaries = listOf(
                app.daiyu.android.domain.runtime.RequestCheckpoint("summary-request", "summary-attempt",
                    "compaction-fixture", app.daiyu.android.domain.runtime.RequestOperation.NEXT))))
        val sql = database.writableDatabase
        fun persist(value: RunCheckpoint) {
            sql.delete("runtime_checkpoints", "message_id=?", arrayOf(assistant.id.value))
            sql.insertOrThrow("runtime_checkpoints", null, ContentValues().apply {
                put("message_id", value.message.id.value); put("conversation_id", conversation.value)
                put("run_id", value.message.runId.value); put("owner", value.owner)
                put("revision", value.revision); put("phase", value.phase.name)
                put("process_owner", "compaction-fixture")
                put("payload", app.daiyu.android.storage.RunCheckpointCodec.encode(value))
            })
        }
        fun matches(parent: Message, raw: List<Message>) = app.daiyu.android.context.DatabaseTransactions { sql }.run {
            app.daiyu.android.matchesCompactedRunHistory(it, parent, raw)
        }
        assertFalse(matches(assistant, history))
        persist(checkpoint)
        val before = snapshot()
        assertTrue(matches(assistant, history))
        assertTrue(matches(assistant, history + assistant.copy(status = RunStatus.COMPLETED)))
        assertFalse(matches(assistant, history.reversed()))
        assertFalse(matches(assistant, history.dropLast(1)))
        assertFalse(matches(assistant, listOf(summary.copy(blocks = listOf(MessageBlock.Text("summary",
            app.daiyu.android.context.SummaryCheckpoint.frame("forged evidence")))), user)))
        assertFalse(matches(assistant.copy(runId = RunId("different-run")), history))
        assertEquals(before, snapshot())
        // An already verified archive is usable even when the current model has no window metadata.
        persist(checkpoint.copy(context = null))
        assertTrue(matches(assistant, history))
        assertFalse(matches(assistant, history.reversed()))
        val invalidSummaries = listOf(
            summary.copy(runId = RunId("unrelated")),
            summary.copy(status = RunStatus.STOPPED),
            summary.copy(error = "failure"),
            summary.copy(role = Message.ASSISTANT_ROLE),
            summary.copy(blocks = listOf(MessageBlock.Text("summary", "unframed"))),
            summary.copy(blocks = listOf(MessageBlock.Text("other-item", (summary.blocks.single() as MessageBlock.Text).text))))
        invalidSummaries.forEach { invalid ->
            val raw = listOf(invalid, user)
            persist(checkpoint.copy(history = raw))
            assertFalse(matches(assistant, raw))
        }
        persist(checkpoint.copy(message = assistant.copy(status = RunStatus.COMPLETED), phase = ExecutionPhase.TERMINAL))
        assertFalse(matches(assistant, history))
        persist(checkpoint)
        // Fault injection: a stale RUNNING checkpoint cannot authorize a terminal physical row.
        sql.execSQL("UPDATE messages SET status='COMPLETED' WHERE id=?", arrayOf(assistant.id.value))
        assertFalse(matches(assistant, history))
    }

    fun testVersionElevenUpgradePreservesGenerationRowsMessagesAndDrafts() {
        val id = database.create(assistantId = database.selectedAssistantId()).id
        val (user, plain) = pair(id)
        val call = ToolInvocation(ToolCallId("generation-call"), "generate_media", "{}")
        val assistant = plain.copy(blocks = listOf(MessageBlock.Tool(call)))
        database.send(user, assistant)
        database.draft(id, "retained conversation draft")
        database.draft("retained composer draft")
        val binding = GenerationAttemptBinding(id.value, assistant.id.value, assistant.runId.value,
            call.id.value, call.name)
        val attempt = GenerationAttempt(binding.identity("item1"), "a".repeat(64), GenerationProtocol.OPENAI_IMAGES_JSON)
        val attempts = SQLiteGenerationAttemptStore({ database.writableDatabase }, binding)
        assertSame(GenerationReservation.Started, attempts.reserve(attempt))
        attempts.finish(attempt, Submission.Unknown(GenerationFailure.TRANSPORT))
        // A constrained metadata row tests migration retention, not original-file authorization.
        val hash = "b".repeat(64)
        database.writableDatabase.insertOrThrow("generation_outputs", null, ContentValues().apply {
            put("operation_id", attempt.identity.operationId); put("item_id", attempt.identity.itemId)
            put("output_index", 0); put("fingerprint", attempt.fingerprint); put("protocol", attempt.protocol.name)
            put("account_scope", "offline-test"); put("conversation_id", id.value)
            put("assistant_id", assistant.id.value); put("run_id", assistant.runId.value)
            put("tool_call_id", call.id.value); put("tool_name", call.name)
            put("receipt", "genasset-v1-${"c".repeat(64)}-$hash"); put("kind", "IMAGE")
            put("mime_type", "image/png"); put("byte_count", 123L); put("sha256", hash)
            put("width", 1); put("height", 1); put("duration_ms", 0L)
        })
        val retained = snapshot()
        database.writableDatabase.version = 11
        reopen()
        assertEquals(36, database.readableDatabase.version)
        assertEquals(retained, snapshot())
        val existing = attempts.reserve(attempt) as GenerationReservation.Existing
        assertEquals(attempt.fingerprint, existing.fingerprint)
        assertEquals(Submission.Unknown(GenerationFailure.TRANSPORT), existing.submission)
        val before = snapshot()
        reopen()
        assertEquals(before, snapshot())
        assertEquals(listOf(user, assistant), physicalHistory(id))
        assertEquals("retained composer draft", database.draft())
        assertEquals("retained conversation draft", database.conversations().single().draft)
    }

    fun testSendVideoCommitsBothMessagesMetadataAndDraftReceiptAcrossReopen() {
        for (newConversation in listOf(false, true)) {
            val id = if (newConversation) ConversationId(UUID.randomUUID().toString()) else database.create(database.selectedAssistantId()).id
            val (user, assistant) = pair(id)
            val videos = listOf(input(user))
            database.draft("composer survives existing send")
            if (!newConversation) database.draft(id, "conversation draft")
            val accepted = database.send(user, assistant, newConversation, videoInputs = videos)
            assertEquals(id, accepted.id); assertEquals("", accepted.draft)
            assertEquals(if (newConversation) "" else "composer survives existing send", database.draft())
            val wire = payload(user)
            reopen()
            assertEquals(36, database.readableDatabase.version)
            assertEquals(listOf(user.withVideoInputs(videos), assistant), physicalHistory(id))
            assertEquals(projection(videos), projection(database.videoInputs(physicalHistory(id))))
            assertEquals(wire, payload(user))
        }
    }

    fun testRegenerationReusesExactVideoBlockAndRejectsChangedVideoMetadata() {
        val id = database.create(database.selectedAssistantId()).id
        val (user, assistant) = pair(id)
        val original = input(user)
        database.send(user, assistant, videoInputs = listOf(original))
        database.save(assistant.copy(status = RunStatus.COMPLETED))
        database.draft(id, "independent draft")
        val actions = MessageActionStore(database, app.daiyu.android.context.ContextService(scoped, database),
            app.daiyu.android.media.MessageImageAssetStore(File(scoped.filesDir, "video-regeneration-images")))
        val revision = actions.prepareRegeneration(actions.snapshot(id).targets.getValue(assistant.id.value))
        actions.commitRegenerationCut(revision)
        val afterCut = snapshot()
        val (_, replacement) = pair(id)
        val changed = MessageVideoInput(original.owner, original.references.map { it.copy(sha256 = "a".repeat(64)) })
        rejects { database.send(user, replacement, videoInputs = listOf(changed), preserveDraft = true, reuseStoredUser = true) }
        assertUnchanged(afterCut)
        val reloaded = database.videoInputs(listOf(revision.user)).single()
        assertNotSame(original, reloaded)
        assertEquals(projection(listOf(original)), projection(listOf(reloaded)))
        database.send(user, replacement, videoInputs = listOf(reloaded), preserveDraft = true, reuseStoredUser = true)
        assertEquals(listOf(revision.user, replacement), physicalHistory(id))
        assertEquals(projection(listOf(original)), projection(database.videoInputs(listOf(revision.user))))
        assertEquals("independent draft", database.conversations().single().draft)
    }

    fun testIgnoredAbortedAndTamperedVideoMessageInsertRollsBackEntireSend() {
        val retained = database.create(database.selectedAssistantId()).id
        database.draft(retained, "keep conversation draft"); database.draft("keep composer")
        val before = snapshot()
        for (newConversation in listOf(false, true)) {
            for (fault in listOf("IGNORE", "ABORT", "invalid-payload", "changed-reference")) {
                val id = if (newConversation) ConversationId(UUID.randomUUID().toString()) else retained
                val (user, assistant) = pair(id)
                val videos = listOf(input(user))
                val sql = when (fault) {
                    "IGNORE" -> "BEFORE INSERT ON messages WHEN NEW.role='user' BEGIN SELECT RAISE(IGNORE); END"
                    "ABORT" -> "BEFORE INSERT ON messages WHEN NEW.role='user' BEGIN SELECT RAISE(ABORT,'test failure'); END"
                    else -> {
                        val changed = if (fault == "invalid-payload") "[{}]" else
                            app.daiyu.android.context.ArchiveCodec.blocks(user.withVideoInputs(videos).blocks).toString().replace("91234", "91235")
                        "AFTER INSERT ON messages WHEN NEW.role='user' BEGIN UPDATE messages SET blocks='" +
                            changed.replace("'", "''") + "' WHERE id=NEW.id; END"
                    }
                }
                database.writableDatabase.execSQL("CREATE TRIGGER video_insert_fault $sql")
                try {
                    rejects { database.send(user, assistant, newConversation, videoInputs = videos) }
                    assertUnchanged(before)
                } finally { database.writableDatabase.execSQL("DROP TRIGGER video_insert_fault") }
            }
        }
    }

    fun testCorruptRetainedPayloadFailsClosedOnMessageAndVideoReadsAfterReopen() {
        val id = database.create(database.selectedAssistantId()).id
        val (user, assistant) = pair(id)
        val input = input(user)
        database.send(user, assistant, videoInputs = listOf(input))
        val original = payload(user)
        replacePayload(user, "[{}]") // Invalid mixed-content JSON; reads must not discard or repair it.
        val corrupted = snapshot()
        rejects { database.messages(id) }
        rejects { database.videoInputs(listOf(user, assistant)) }
        assertUnchanged(corrupted)
        rejects { database.messages(id) }
        rejects { database.videoInputs(listOf(user, assistant)) }
        assertEquals("[{}]", payload(user))
        replacePayload(user, original)
        assertEquals(listOf(user.withVideoInputs(listOf(input)), assistant), physicalHistory(id))
    }

    private data class SegmentFixture(val user: Message, val assistant: Message,
        val userVideo: MessageVideoInput, val segmentVideo: MessageVideoInput)

    private fun segmentFixture(): SegmentFixture {
        val id = database.create(database.selectedAssistantId()).id
        val (user, plain) = pair(id)
        val supplement = user.copy(id = MessageId("segment-${UUID.randomUUID()}"))
        val assistant = plain.copy(historySegments = listOf(
            MessageHistorySegment(plain.id, Message.ASSISTANT_ROLE, emptyList()),
            MessageHistorySegment(supplement.id, Message.USER_ROLE, supplement.blocks)))
        val userVideo = input(user)
        val segmentVideo = input(supplement)
        val inline = assistant.withVideoInputs(listOf(segmentVideo))
        database.send(user, inline, videoInputs = listOf(userVideo))
        return SegmentFixture(user.withVideoInputs(listOf(userVideo)), inline, userVideo, segmentVideo)
    }

    private fun withAnswer(message: Message) = message.copy(
        blocks = listOf(MessageBlock.Text("answer", "accepted answer")),
        historySegments = message.historySegments.map {
            if (it.role == Message.ASSISTANT_ROLE) it.copy(blocks = listOf(MessageBlock.Text("answer", "accepted answer"))) else it
        })

    fun testSavePreservesUserAndExpandedUserVideo() {
        val fixture = segmentFixture()
        val completed = withAnswer(fixture.assistant).copy(status = RunStatus.COMPLETED)
        database.save(completed)
        val wire = payload(fixture.assistant)
        reopen()
        assertEquals(listOf(fixture.user, completed), physicalHistory(fixture.user.conversationId))
        assertEquals(projection(listOf(fixture.userVideo, fixture.segmentVideo)),
            projection(database.videoInputs(physicalHistory(fixture.user.conversationId))))
        assertEquals(wire, payload(completed))
    }

    fun testRuntimeCheckpointPreservesVideoInHistoryThroughRecovery() {
        val store = SQLiteRuntimeStore.acquire(database).also { runtime = it; it.recoverPending() }
        val fixture = segmentFixture()
        val first = RunCheckpoint(fixture.assistant, listOf(fixture.user), ExecutionPhase.BOUNDARY,
            owner = "video-runtime-owner", revision = 1)
        store.commitCheckpoint(first)
        val accepted = first.copy(message = withAnswer(first.message), revision = 2)
        store.commitCheckpoint(accepted)
        assertEquals(accepted, store.readCommittedCheckpoint(accepted))
        assertEquals(projection(listOf(fixture.userVideo, fixture.segmentVideo)),
            projection(database.videoInputs(physicalHistory(fixture.user.conversationId))))
        val before = snapshot()
        store.close(); runtime = null
        reopen()
        assertEquals(before, snapshot()) // Reopen without recovery cannot rewrite the checkpoint.
        val recoveredStore = SQLiteRuntimeStore.acquire(database).also { runtime = it }
        val recovered = recoveredStore.reconcileCheckpoint(first)
        assertEquals(RunStatus.INTERRUPTED, recovered.message.status)
        assertEquals(accepted.message.historySegments, recovered.message.historySegments)
        assertEquals(projection(listOf(fixture.userVideo, fixture.segmentVideo)),
            projection(database.videoInputs(physicalHistory(fixture.user.conversationId))))
        assertEquals(recovered, recoveredStore.reconcileCheckpoint(first))
        recoveredStore.close(); runtime = null
        reopen()
        assertEquals(recovered.message, physicalHistory(fixture.user.conversationId).last())
        assertEquals(projection(listOf(fixture.userVideo, fixture.segmentVideo)),
            projection(database.videoInputs(physicalHistory(fixture.user.conversationId))))
    }

    fun testDeleteIgnoreAndAbortRollBackThenSuccessfulDeleteRemovesOnlyOwnedMetadata() {
        val id = database.create(database.selectedAssistantId()).id
        val (user, assistant) = pair(id)
        database.send(user, assistant, videoInputs = listOf(input(user)))
        database.draft(id, "retained draft"); database.draft("retained composer")
        val other = database.create(database.selectedAssistantId()).id
        val (otherUser, otherAssistant) = pair(other)
        val otherVideos = listOf(input(otherUser))
        database.send(otherUser, otherAssistant, videoInputs = otherVideos)
        val before = snapshot()
        for (fault in listOf("IGNORE", "ABORT")) {
            val raise = if (fault == "IGNORE") "RAISE(IGNORE)" else "RAISE(ABORT,'test failure')"
            database.writableDatabase.execSQL("CREATE TRIGGER video_delete_fault BEFORE DELETE ON messages " +
                "BEGIN SELECT $raise; END")
            try {
                rejects { database.delete(id) }
                assertUnchanged(before)
            } finally { database.writableDatabase.execSQL("DROP TRIGGER video_delete_fault") }
        }
        database.delete(id)
        reopen()
        assertTrue(database.messages(id).isEmpty())
        assertTrue(database.conversations().none { it.id == id })
        assertEquals(2, table("messages").size)
        assertEquals(projection(otherVideos), projection(database.videoInputs(physicalHistory(other))))
        assertEquals("retained composer", database.draft())
        database.readableDatabase.rawQuery("PRAGMA foreign_key_check", null).use { assertFalse(it.moveToFirst()) }
    }

    fun testTextBackupRejectsVideoGloballyAndPerConversationButAllowsTextOnlySelection() {
        val textId = database.create(database.selectedAssistantId()).id
        val (textUser, textAssistant) = pair(textId)
        database.send(textUser, textAssistant)
        database.save(textAssistant.copy(status = RunStatus.COMPLETED))
        val videoId = database.create(database.selectedAssistantId()).id
        val (videoUser, videoAssistant) = pair(videoId)
        database.send(videoUser, videoAssistant, videoInputs = listOf(input(videoUser)))
        database.draft(videoId, "keep video draft"); database.draft("keep composer")
        val before = snapshot()
        rejects { database.exportBackup() }
        rejects { database.exportConversationBackup(videoId) }
        val textBackup = database.exportConversationBackup(textId)
        val body = JSONObject(JSONObject(textBackup).getString("payload"))
        assertEquals(1, body.getJSONArray("conversations").length())
        assertEquals(2, body.getJSONArray("messages").length())
        assertEquals(textId.value, body.getJSONArray("conversations").getJSONObject(0).getString("id"))
        assertUnchanged(before)
        rejects { database.exportBackup() }
        rejects { database.exportConversationBackup(videoId) }
        assertEquals(textBackup, database.exportConversationBackup(textId))
        database.delete(videoId)
        assertTrue(database.exportBackup().isNotEmpty())
    }

    fun testAllPhysicalHistoryFindsVideoOlderThanUiPageAndRejectsStaleSnapshots() {
        val id = database.create(database.selectedAssistantId()).id
        val expected = mutableListOf<Message>()
        var firstVideo: MessageVideoInput? = null
        repeat(31) { index ->
            val (user, assistant) = pair(id)
            val videos = if (index == 0) listOf(input(user).also { firstVideo = it }) else emptyList()
            database.send(user, assistant, videoInputs = videos)
            val completed = assistant.copy(status = RunStatus.COMPLETED)
            // Leave the last owner running so a real accepted save can invalidate our snapshot.
            if (index < 30) database.save(completed)
            expected += user.withVideoInputs(videos); expected += if (index < 30) completed else assistant
        }
        reopen()
        val uiPage = database.messages(id).map { it.second }
        val physical = physicalHistory(id)
        assertEquals(50, uiPage.size); assertEquals(62, physical.size)
        assertEquals(expected, physical)
        assertFalse(uiPage.any { it.id == physical.first().id })
        // The reader cannot infer completeness. The caller must pass all physical pages.
        assertTrue(database.videoInputs(uiPage).isEmpty())
        assertEquals(projection(listOf(checkNotNull(firstVideo))), projection(database.videoInputs(physical)))
        val changed = physical.last().copy(blocks = listOf(MessageBlock.Text("late", "new accepted text")),
            status = RunStatus.COMPLETED)
        database.save(changed)
        val beforeRead = snapshot()
        rejects { database.videoInputs(physical) }
        assertUnchanged(beforeRead)
        rejects { database.videoInputs(physical) }
        val fresh = physicalHistory(id)
        assertEquals(changed, fresh.last())
        assertEquals(projection(listOf(checkNotNull(firstVideo))), projection(database.videoInputs(fresh)))
    }
}
