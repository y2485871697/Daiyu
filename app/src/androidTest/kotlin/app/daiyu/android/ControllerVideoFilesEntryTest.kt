package app.daiyu.android

import app.daiyu.android.storage.inlineVideoInputs
import app.daiyu.android.storage.withVideoInputs
import android.test.InstrumentationTestCase
import app.daiyu.android.delegation.ReasoningEffort
import app.daiyu.android.domain.*
import app.daiyu.android.media.video.VideoAttachmentOwner
import org.json.JSONTokener
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Real controller, importer, acceptance and ordinary model boundary; no paid provider or phone GUI. */
@Suppress("DEPRECATION")
class ControllerVideoFilesEntryTest : InstrumentationTestCase() {
    fun testMixedComposerSendKeepsBothOriginalsOnRejectAndCommitsOneUserWithBoth() {
        val modelHistory = AtomicReference<List<Message>>()
        val fixtures = RunControlFixture(instrumentation.targetContext, onSession = { _, _, _ -> },
            modelFactory = { object : ModelPort {
                override fun open(history: List<Message>): ModelSession = error("mixed image plan was dropped")
                override fun open(history: List<Message>, definitions: List<ToolDefinition>,
                    images: ModelImagePlan): ModelSession {
                    check((images as app.daiyu.android.model.images.FrozenMessageImagePlan).hasImages)
                    modelHistory.set(history)
                    return object : ModelSession {
                        override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                            sink(ModelEvent.TextDelta("body", "mixed"))
                        }
                        override fun cancel() = Unit
                    }
                }
            } })
        val text = "一条消息里的图片和视频"
        val editor = ControllerVideoEditor(null, 1, 1, text, true)
        val ui = object : ControllerVideoUi { override fun editor() = editor }
        try {
            awaitControl("controller ready") { fixtures.controller.ready }
            val clip = File(fixtures.application.filesDir, "mixed-video.mp4")
            encodeOfflineBackupMp4(clip)
            val videoOwner = VideoAttachmentOwner(UUID.randomUUID().toString(), "video-draft")
            val video = fixtures.controller.videoAttachments.store.import(videoOwner, clip.inputStream())
            val imageOwner = app.daiyu.android.media.ImageAttachmentOwner(UUID.randomUUID().toString(), "image-draft")
            val output = java.io.ByteArrayOutputStream()
            val bitmap = android.graphics.Bitmap.createBitmap(3, 2, android.graphics.Bitmap.Config.ARGB_8888)
            try { assertTrue(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, output)) }
            finally { bitmap.recycle() }
            val original = output.toByteArray()
            val image = fixtures.controller.imageAttachments.store.import(imageOwner, original.inputStream())
            val images = MixedVideoImages(null, imageOwner, 1, listOf(image))
            val prefs = fixtures.application.getSharedPreferences("video-send-identities", 0)
            fixtures.database.draft(text)
            controlMain { fixtures.controller.attachVideoUi(ui) }
            fun send(revision: Long, supported: Boolean): Pair<VideoDraftRequest, VideoDraftReceipt> {
                fixtures.settings.modelCatalogSnapshot()
                fixtures.settings.modelCatalog.updateRegisteredModel(fixtures.settings.load().model) {
                    val row = checkNotNull(it)
                    row.copy(settings = row.settings.copy(visionOverride = supported))
                }
                val request = VideoDraftRequest(null, videoOwner, revision, text, listOf(video), images)
                val receipt = AtomicReference<VideoDraftReceipt>()
                controlMain { assertTrue(fixtures.controller.sendVideos(null, request, editor) { result, _ -> receipt.set(result) }) }
                awaitControl("mixed send receipt") { receipt.get() != null }
                controlMain { fixtures.controller.acknowledgeVideoSend(request) }
                return request to checkNotNull(receipt.get())
            }
            val (_, rejected) = send(7, supported = false)
            assertEquals(VideoDraftOutcome.REJECTED, rejected.outcome)
            assertTrue(fixtures.database.conversations().isEmpty())
            assertEquals(listOf(image), fixtures.controller.imageAttachments.store.list(imageOwner))
            assertEquals(listOf(video), fixtures.controller.videoAttachments.store.list(videoOwner))
            val (request, accepted) = send(8, supported = true)
            assertEquals(VideoDraftOutcome.ACCEPTED, accepted.outcome)
            awaitControl("mixed model open") { modelHistory.get() != null }
            val history = checkNotNull(modelHistory.get())
            val user = history.single { it.role == Message.USER_ROLE }
            assertEquals(1, user.blocks.filterIsInstance<MessageBlock.Image>().size)
            assertTrue(user.blocks.filterIsInstance<MessageBlock.Text>().any { it.text.contains("Linux 路径:") })
            val stored = ControllerVideoHistory(fixtures.database).capture(ConversationId(videoOwner.conversationId))
            assertEquals(1, stored.rows.count { it.role == Message.USER_ROLE })
            assertEquals(1, stored.inputs.single().references.size)
            val ref = stored.rows.first().blocks.filterIsInstance<MessageBlock.Image>().single().reference
            val owner = app.daiyu.android.media.MessageImageOwner(ref.owner.conversationId, ref.owner.messageId)
            val input = app.daiyu.android.media.MessageImageReference(owner, ref.id, ref.mime, ref.bytes, ref.sha256,
                ref.width, ref.height)
            assertTrue(original.contentEquals(fixtures.controller.messageImageResolver(ConversationId(owner.conversationId)).read(owner, input)))
            val journal = ControllerVideoJournal(prefs)
            assertEquals(VideoDraftOutcome.ACCEPTED, journal.recover(request, fixtures.database).outcome)
            val mismatched = VideoHostDraftStore.Draft(null, videoOwner, request.revision, listOf(video),
                fenced = true, mixedImageKey = "0".repeat(64))
            assertEquals(VideoDraftOutcome.UNKNOWN, journal.recover(mismatched, fixtures.database).outcome)
            awaitControl("mixed answer complete") { fixtures.controller.active == null }
        } finally {
            controlMain { fixtures.controller.detachVideoUi(ui) }
            fixtures.close()
        }
    }

    fun testDraftVideoAndHistoricalContinuationReachCurrentThinkingModelWithLinuxFilePaths() {
        val frozen = java.util.concurrent.CopyOnWriteArrayList<app.daiyu.android.model.ProviderSnapshot>()
        val fixture = RunControlFixture(instrumentation.targetContext, onSession = { provider, _, _ -> frozen += provider })
        val clip = File(fixture.application.filesDir, "fixture-video.mp4")
        var ui: ControllerVideoUi? = null
        try {
            awaitControl("controller ready") { fixture.controller.ready }
            fixture.controller.reasoningPreference.set(null, ReasoningEffort.HIGH)
            encodeOfflineBackupMp4(clip)
            val owner = VideoAttachmentOwner(UUID.randomUUID().toString(), UUID.randomUUID().toString())
            val video = fixture.controller.videoAttachments.store.import(owner, clip.inputStream())
            val text = "请用当前Linux工具读取视频"
            fixture.database.draft(text)
            val request = VideoDraftRequest(null, owner, 7, text, listOf(video))
            val editor = ControllerVideoEditor(null, 1, 1, text, true)
            val receipt = AtomicReference<VideoDraftReceipt?>()
            ui = object : ControllerVideoUi { override fun editor() = editor }
            val session = fixture.session(holdSeconds = 60)
            controlMain {
                fixture.controller.attachVideoUi(checkNotNull(ui))
                assertTrue(fixture.controller.sendVideos(null, request, editor) { result, _ -> receipt.set(result) })
            }
            assertTrue(session.entered.await(20, TimeUnit.SECONDS))
            awaitControl("video receipt") { receipt.get() != null }
            assertEquals(VideoDraftOutcome.ACCEPTED, receipt.get()?.outcome)
            assertEquals(1, fixture.opens.get())
            assertEquals(ReasoningEffort.HIGH, fixture.controller.reasoningPreference.snapshot(owner.conversationId))
            fun manifestPath(text: String, prefix: String): String {
                val encoded = text.lineSequence().single { it.startsWith(prefix) }.removePrefix(prefix)
                return JSONTokener(encoded).nextValue() as String
            }
            val manifest = fixture.histories.single().first().blocks.filterIsInstance<MessageBlock.Text>().last().text
            val linuxPath = manifestPath(manifest, "Linux 路径: ")
            assertTrue(linuxPath.startsWith("/workspace/.daiyu-video-inputs/"))
            assertFalse(manifest.contains("data:video/"))
            val hostPath = manifestPath(manifest, "Android 路径: ")
            assertTrue(clip.readBytes().contentEquals(File(hostPath).readBytes()))
            assertEquals("high", org.json.JSONObject(frozen.single().requestOptions.customBody).getJSONObject("reasoning").getString("effort"))
            val conversation = fixture.database.conversations().single()
            val stored = ControllerVideoHistory(fixture.database).capture(conversation.id)
            assertEquals(1, stored.inputs.size)
            assertFalse(stored.rows.first().blocks.filterIsInstance<MessageBlock.Text>().any { it.text.contains("Linux 路径:") })
            controlMain { fixture.controller.acknowledgeVideoSend(request) }
            session.release.countDown()
            awaitControl("video complete") { fixture.controller.active == null }
            fixture.controller.videoAttachments.store.remove(owner, video)
            val follow = fixture.session(holdSeconds = 60)
            fixture.database.draft(conversation.id, "继续读取原视频")
            assertNotNull(fixture.controller.send(conversation, "继续读取原视频"))
            assertTrue(follow.entered.await(20, TimeUnit.SECONDS))
            assertEquals(2, fixture.opens.get())
            val followManifest = fixture.histories.last().first().blocks.filterIsInstance<MessageBlock.Text>().last().text
            assertEquals(linuxPath, manifestPath(followManifest, "Linux 路径: "))
            assertEquals(hostPath, manifestPath(followManifest, "Android 路径: "))
            assertEquals("high", org.json.JSONObject(frozen.last().requestOptions.customBody).getJSONObject("reasoning").getString("effort"))
            assertTrue(clip.readBytes().contentEquals(File(hostPath).readBytes()))
            follow.release.countDown()
            awaitControl("continuation complete") { fixture.controller.active == null }
        } finally {
            controlMain { ui?.let(fixture.controller::detachVideoUi) }
            fixture.close()
        }
    }
    fun testVideoSendExportsNewOriginalWithoutReopeningArchivedOriginal() {
        val fixture = RunControlFixture(instrumentation.targetContext)
        val clip = File(fixture.application.filesDir, "after-archive.mp4")
        var ui: ControllerVideoUi? = null
        try {
            awaitControl("controller ready") { fixture.controller.ready }
            val db = fixture.database
            val conversation = db.create(db.selectedAssistantId())
            val oldUser = Message(MessageId("archived-user"), conversation.id, RunId("archived-run"),
                Message.USER_ROLE, listOf(MessageBlock.Text("text", "archived video")), RunStatus.COMPLETED)
            val oldAssistant = oldUser.copy(id = MessageId("archived-assistant"), role = Message.ASSISTANT_ROLE,
                blocks = emptyList(), status = RunStatus.RUNNING)
            val oldOwner = app.daiyu.android.media.video.MessageVideoOwner(conversation.id.value, oldUser.id.value)
            val missing = app.daiyu.android.media.video.MessageVideoReference(oldOwner, UUID.randomUUID().toString(),
                "video/mp4", 3, "a".repeat(64), 1000, 32, 24)
            val oldInputs = listOf(app.daiyu.android.model.videos.MessageVideoInput(oldOwner, listOf(missing)))
            db.send(oldUser, oldAssistant, videoInputs = oldInputs)
            db.save(oldAssistant.copy(status = RunStatus.COMPLETED))
            val archived = ControllerVideoHistory(db).capture(conversation.id).rows
            val sidecars = mapOf(oldUser.id.value to app.daiyu.android.storage.MessageVideoInputCodec.encode(oldUser, oldInputs))
            val hash = app.daiyu.android.context.PrivateBlobs(fixture.application).put(
                app.daiyu.android.context.ArchiveCodec.encodeDocument(archived, 2, sidecars))
            db.writableDatabase.insertOrThrow("context_archives", null, android.content.ContentValues().apply {
                put("id", "video-send-archive"); put("conversation_id", conversation.id.value); put("prefix_count", 2)
                put("revision", app.daiyu.android.domain.context.ContextRevision.digest(archived))
                put("summary", "old video already summarized"); put("blob_hash", hash); put("created", 1); put("active", 1)
            })
            encodeOfflineBackupMp4(clip)
            val owner = VideoAttachmentOwner(conversation.id.value, UUID.randomUUID().toString())
            val video = fixture.controller.videoAttachments.store.import(owner, clip.inputStream())
            val text = "读取新视频"
            db.draft(conversation.id, text)
            val request = VideoDraftRequest(conversation.id.value, owner, 1, text, listOf(video))
            val editor = ControllerVideoEditor(conversation.id.value, 1, 1, text, true)
            ui = object : ControllerVideoUi { override fun editor() = editor }
            val receipt = AtomicReference<VideoDraftReceipt?>()
            val session = fixture.session(held = false)
            controlMain {
                fixture.controller.attachVideoUi(checkNotNull(ui))
                assertTrue(fixture.controller.sendVideos(conversation, request, editor) { value, _ -> receipt.set(value) })
            }
            awaitControl("video accepted") { receipt.get() != null }
            assertEquals(fixture.controller.problem, VideoDraftOutcome.ACCEPTED, receipt.get()?.outcome)
            assertTrue("accepted video must reach the model", session.entered.await(20, TimeUnit.SECONDS))
            assertEquals(1, fixture.opens.get())
            val history = fixture.histories.single()
            assertEquals(MessageId("summary-video-send-archive"), history.first().id)
            assertFalse(history.any { it.id == oldUser.id || it.id == oldAssistant.id })
            val manifest = history.last().blocks.filterIsInstance<MessageBlock.Text>().single { it.itemId == "local-video-files" }
            val hostPath = manifest.text.lineSequence().single { it.startsWith("Android 路径: ") }.removePrefix("Android 路径: ")
            assertTrue(clip.readBytes().contentEquals(File(JSONTokener(hostPath).nextValue() as String).readBytes()))
            val stored = ControllerVideoHistory(db).capture(conversation.id)
            assertEquals(archived, stored.rows.take(2))
            assertEquals(listOf(missing.id, video.id), stored.inputs.flatMap { it.references }.map { it.id })
        } finally {
            controlMain { ui?.let(fixture.controller::detachVideoUi) }
            fixture.close()
        }
    }

    fun testVideoSendsInDifferentConversationsRunAndStopIndependently() {
        val fixture = RunControlFixture(instrumentation.targetContext)
        val controller = fixture.controller
        val editor = AtomicReference<ControllerVideoEditor>()
        val ui = object : ControllerVideoUi { override fun editor() = checkNotNull(editor.get()) }
        try {
            awaitControl("controller ready") { controller.ready }
            val clip = File(fixture.application.filesDir, "parallel-video-fixture.mp4")
            encodeOfflineBackupMp4(clip)
            val first = fixture.database.create("default")
            val second = fixture.database.create("default")
            controlMain { controller.attachVideoUi(ui) }
            fun start(conversation: Conversation, revision: Long): RunControlFixture.Session {
                val owner = VideoAttachmentOwner(conversation.id.value, UUID.randomUUID().toString())
                val video = controller.videoAttachments.store.import(owner, clip.inputStream())
                val text = "video $revision"
                fixture.database.draft(conversation.id, text)
                val request = VideoDraftRequest(conversation.id.value, owner, revision, text, listOf(video))
                val visit = ControllerVideoEditor(conversation.id.value, revision, revision, text, true)
                val receipt = AtomicReference<VideoDraftReceipt>()
                val model = fixture.session(holdSeconds = 60)
                controlMain {
                    controller.invalidateVideo(ui)
                    editor.set(visit)
                    assertTrue(controller.sendVideos(conversation, request, visit) { result, _ ->
                        controller.acknowledgeVideoSend(request)
                        receipt.set(result)
                    })
                }
                awaitControl("video $revision committed and model entered") {
                    receipt.get() != null && model.entered.count == 0L
                }
                assertEquals(VideoDraftOutcome.ACCEPTED, receipt.get().outcome)
                return model
            }
            val firstModel = start(first, 1)
            val firstRun = checkNotNull(controller.activeFor(first.id))
            val secondModel = start(second, 2)
            val secondRun = checkNotNull(controller.activeFor(second.id))
            assertEquals(firstRun.runId, controller.activeFor(first.id)?.runId)
            assertFalse(controller.parallelTextAvailable(second.id))
            controlMain { assertTrue(controller.stop(firstRun)) }
            awaitControl("first video stops, second remains") {
                firstModel.cancelled.count == 0L && controller.activeFor(first.id) == null
            }
            assertEquals(1L, secondModel.cancelled.count)
            assertEquals(secondRun.runId, controller.activeFor(second.id)?.runId)
            secondModel.release.countDown()
            awaitControl("second video drains") { controller.activeFor(second.id) == null }
        } finally {
            controlMain { controller.detachVideoUi(ui) }
            fixture.close()
        }
    }

    fun testQueuedTextOnVideoRunReopensOnlyAtBoundaryAndKeepsOriginalPaths() {
        val fixture = RunControlFixture(instrumentation.targetContext)
        val clip = File(fixture.application.filesDir, "queued-video-fixture.mp4")
        var ui: ControllerVideoUi? = null
        try {
            awaitControl("controller ready") { fixture.controller.ready }
            encodeOfflineBackupMp4(clip)
            val draftOwner = VideoAttachmentOwner(UUID.randomUUID().toString(), UUID.randomUUID().toString())
            val video = fixture.controller.videoAttachments.store.import(draftOwner, clip.inputStream())
            val text = "initial video"
            fixture.database.draft(text)
            val request = VideoDraftRequest(null, draftOwner, 7, text, listOf(video))
            val editor = ControllerVideoEditor(null, 1, 1, text, true)
            ui = object : ControllerVideoUi { override fun editor() = editor }
            val first = fixture.session(text = "first answer", holdSeconds = 120)
            val second = fixture.session(text = "second answer", holdSeconds = 120)
            val third = fixture.session(text = "third answer", held = false)
            controlMain {
                fixture.controller.attachVideoUi(checkNotNull(ui))
                assertTrue(fixture.controller.sendVideos(null, request, editor) { _, _ -> })
            }
            assertTrue(first.entered.await(20, TimeUnit.SECONDS))
            val owner = checkNotNull(fixture.controller.active)
            fun enqueue(id: String) {
                val receipt = java.util.concurrent.CountDownLatch(1)
                var accepted = false
                controlMain {
                    assertTrue(fixture.controller.queueSupplement(owner, MessageId(id), id,
                        emptyList(), emptyList()) { accepted = it; receipt.countDown() })
                }
                assertTrue(receipt.await(5, TimeUnit.SECONDS))
                assertTrue(accepted)
            }
            enqueue("queued-first")
            assertEquals(1, fixture.opens.get())
            assertEquals(1L, first.cancelled.count)
            first.release.countDown()
            assertTrue(second.entered.await(20, TimeUnit.SECONDS))
            enqueue("queued-second")
            assertEquals(2, fixture.opens.get())
            assertEquals(1L, second.cancelled.count)
            second.release.countDown()
            assertTrue(third.entered.await(20, TimeUnit.SECONDS))
            awaitControl("video queue completed") { fixture.controller.active == null }
            assertEquals(3, fixture.opens.get())
            val histories = fixture.histories.map(MessageHistory::expand)
            assertEquals(listOf("queued-first", "queued-second"), histories.last().filter {
                it.id.value.startsWith("queued-") }.map { it.id.value })
            assertTrue(histories.last().count { it.id == owner.id } >= 2)
            val manifests = histories.map { history -> history.first().blocks.filterIsInstance<MessageBlock.Text>().last().text }
            assertEquals(1, manifests.distinct().size)
            val hostPath = JSONTokener(manifests.first().lineSequence().single { it.startsWith("Android 路径: ") }
                .removePrefix("Android 路径: ")).nextValue() as String
            assertTrue(clip.readBytes().contentEquals(File(hostPath).readBytes()))
            assertTrue(fixture.controller.queuedSupplements(owner.conversationId).isEmpty())
            val stored = ControllerVideoHistory(fixture.database).capture(owner.conversationId)
            assertEquals(1, stored.inputs.size)
            assertEquals(listOf("queued-first", "queued-second"), stored.rows.single { it.id == owner.id }
                .historySegments.filter { it.role == Message.USER_ROLE }.map { it.messageId.value })
        } finally {
            controlMain { ui?.let(fixture.controller::detachVideoUi) }
            fixture.close()
        }
    }

    fun testVideoThumbnailResolvesLogicalOwnerThroughPhysicalHistorySidecar() {
        val fixture = RunControlFixture(instrumentation.targetContext)
        val clip = File(fixture.application.filesDir, "history-thumbnail-fixture.mp4")
        try {
            awaitControl("controller ready") { fixture.controller.ready }
            encodeOfflineBackupMp4(clip)
            val conversation = fixture.database.create("default")
            val run = RunId(UUID.randomUUID().toString())
            val user = Message(MessageId(UUID.randomUUID().toString()), conversation.id, run, Message.USER_ROLE,
                listOf(MessageBlock.Text("initial", "initial question")), RunStatus.COMPLETED)
            val logicalId = MessageId(UUID.randomUUID().toString())
            val assistantId = MessageId(UUID.randomUUID().toString())
            val assistant = user.copy(id = assistantId, role = Message.ASSISTANT_ROLE,
                blocks = emptyList(), status = RunStatus.RUNNING, historySegments = listOf(
                    MessageHistorySegment(assistantId, Message.ASSISTANT_ROLE, emptyList()),
                    MessageHistorySegment(logicalId, Message.USER_ROLE, listOf(MessageBlock.Text("caption", "video")))))
            val draftOwner = VideoAttachmentOwner(conversation.id.value, UUID.randomUUID().toString())
            val draft = fixture.controller.videoAttachments.store.import(draftOwner, clip.inputStream())
            val owner = app.daiyu.android.media.video.MessageVideoOwner(conversation.id.value, logicalId.value)
            val reference = fixture.controller.videoAttachments.store.prepare(owner, draft)
            val inline = assistant.withVideoInputs(listOf(app.daiyu.android.model.videos.MessageVideoInput(owner, listOf(reference))))
            fixture.database.send(user, inline)
            fixture.database.readableDatabase.rawQuery("SELECT 1 FROM messages WHERE id=?", arrayOf(logicalId.value)).use {
                assertFalse(it.moveToFirst())
            }
            val video = app.daiyu.android.ui.screens.chat.conversation.MessageVideoUi(owner, reference)
            val bitmap = fixture.controller.messageVideoThumbnail(conversation.id, video, 1024) { false }
            try {
                assertTrue(bitmap.width > 0 && bitmap.height > 0)
                assertEquals(reference.width.toFloat() / reference.height, bitmap.width.toFloat() / bitmap.height, 0.02f)
            } finally { bitmap.recycle() }
            assertEquals(0, fixture.opens.get())
        } finally { fixture.close() }
    }

    fun testVideoPreparationUsesProductionTokensForRetainedHistory() {
        // Harness surface estimation replaces the legacy byte-count send gate.
        verifyRetainedHistoryBudget(windowTokens = 22000)
    }

    fun testVideoRetainedHistoryWithFullToolCatalogDoesNotPauseOnLocalBudget() {
        verifyRetainedHistoryBudget(windowTokens = 20000)
    }

    private fun verifyRetainedHistoryBudget(windowTokens: Long) {
        val fixture = RunControlFixture(instrumentation.targetContext, onSession = { _, _, _ -> })
        val clip = File(fixture.application.filesDir, "budget-fixture-video.mp4")
        var ui: ControllerVideoUi? = null
        try {
            awaitControl("controller ready") { fixture.controller.ready }
            app.daiyu.android.context.ProductionCompressionSettingsStore(fixture.application).save(
                app.daiyu.android.context.ProductionCompressionSettings(contextWindowTokens = windowTokens))
            val conversation = fixture.database.create("default")
            val run = RunId(UUID.randomUUID().toString())
            val oldUser = Message(MessageId(UUID.randomUUID().toString()), conversation.id, run, "user",
                listOf(MessageBlock.Text("history", "历史记录".repeat(1600))), RunStatus.COMPLETED)
            val oldAssistant = Message(MessageId(UUID.randomUUID().toString()), conversation.id, run, "assistant",
                emptyList(), RunStatus.RUNNING)
            fixture.database.send(oldUser, oldAssistant)
            fixture.database.save(oldAssistant.copy(status = RunStatus.COMPLETED))
            assertTrue(app.daiyu.android.domain.context.estimateTokens(listOf(oldUser)) > windowTokens - 4096)
            fixture.controller.reasoningPreference.set(conversation.id.value, ReasoningEffort.HIGH)
            encodeOfflineBackupMp4(clip)
            val owner = VideoAttachmentOwner(conversation.id.value, UUID.randomUUID().toString())
            val video = fixture.controller.videoAttachments.store.import(owner, clip.inputStream())
            val text = "能看到视频吗"
            fixture.database.draft(conversation.id, text)
            val request = VideoDraftRequest(conversation.id.value, owner, 1, text, listOf(video))
            val editor = ControllerVideoEditor(conversation.id.value, 1, 1, text, true)
            val receipt = AtomicReference<VideoDraftReceipt?>()
            ui = object : ControllerVideoUi { override fun editor() = editor }
            val session = fixture.session(holdSeconds = 60)
            controlMain {
                fixture.controller.attachVideoUi(checkNotNull(ui))
                assertTrue(fixture.controller.sendVideos(conversation, request, editor) { result, _ -> receipt.set(result) })
            }
            awaitControl("video receipt") { receipt.get() != null }
            assertEquals(fixture.controller.problem, VideoDraftOutcome.ACCEPTED, receipt.get()?.outcome)
            val acceptedAssistant = fixture.database.messages(conversation.id).map { it.second }
                .last { it.role == Message.ASSISTANT_ROLE }
            fun checkpoint() = app.daiyu.android.storage.SQLiteRuntimeStore.readCheckpointSnapshot(
                fixture.database.readableDatabase, acceptedAssistant.id.value)
                if (!session.entered.await(20, TimeUnit.SECONDS)) {
                    val storedAssistant = fixture.database.messages(conversation.id).map { it.second }
                        .lastOrNull { it.role == Message.ASSISTANT_ROLE }
                    val checkpoint = storedAssistant?.let {
                        app.daiyu.android.storage.SQLiteRuntimeStore.readCheckpointSnapshot(
                            fixture.database.readableDatabase, it.id.value)
                    }
                    val state = AtomicReference<String>()
                    controlMain { state.set("active=${fixture.controller.active?.status}; problem=${fixture.controller.problem}") }
                    fail("video model did not enter: opens=${fixture.opens.get()}; ${state.get()}; " +
                        "storedStatus=${storedAssistant?.status}; storedError=${storedAssistant?.error}; " +
                        "phase=${checkpoint?.phase}; capacity=${checkpoint?.context?.capacity}; " +
                        "checkpointError=${checkpoint?.message?.error}")
                }
                assertEquals(1, fixture.opens.get())
                val projected = fixture.histories.single()
                assertEquals(oldUser, projected.first())
                assertTrue(projected.last().blocks.filterIsInstance<MessageBlock.Text>().last().text.contains("Linux 路径:"))
            assertEquals(ReasoningEffort.HIGH, fixture.controller.reasoningPreference.snapshot(owner.conversationId))
            val stored = ControllerVideoHistory(fixture.database).capture(conversation.id)
            assertEquals(4, stored.rows.size)
            assertFalse(stored.rows.any { row -> row.blocks.filterIsInstance<MessageBlock.Text>().any {
                it.text.contains("Linux 路径:") } })
            controlMain { fixture.controller.acknowledgeVideoSend(request) }
            assertNull(checkpoint()?.context?.capacity)
            session.release.countDown()
            awaitControl("video complete") { fixture.controller.active == null }
        } finally {
            controlMain { ui?.let(fixture.controller::detachVideoUi) }
            fixture.close()
        }
    }

}
