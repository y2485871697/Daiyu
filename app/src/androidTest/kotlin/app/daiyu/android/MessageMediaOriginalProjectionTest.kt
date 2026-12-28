package app.daiyu.android

import app.daiyu.android.storage.inlineVideoInputs
import app.daiyu.android.storage.withVideoInputs
import android.test.InstrumentationTestCase
import app.daiyu.android.domain.*
import app.daiyu.android.media.video.*
import app.daiyu.android.model.videos.MessageVideoInput
import app.daiyu.android.storage.ConversationDatabase
import app.daiyu.android.ui.screens.chat.conversation.ChatTurnMapper
import app.daiyu.android.ui.screens.chat.conversation.ChatTurnUi
import app.daiyu.android.ui.screens.chat.conversation.MessageContentUi
import java.io.File
import java.util.UUID

/** 使用视频和检查器替身，检查 SQLite 视频见证、文件描述符授权及下载字节。 */
@Suppress("DEPRECATION")
class MessageMediaOriginalProjectionTest : InstrumentationTestCase() {
    private lateinit var context: android.content.Context
    private lateinit var database: ConversationDatabase
    private lateinit var root: File
    private lateinit var assets: VideoAssetStore
    private lateinit var media: ControllerMessageMedia
    private lateinit var user: Message
    private lateinit var reference: MessageVideoReference
    private val bytes = ByteArray(12000) { (it % 239).toByte() }

    override fun setUp() {
        super.setUp()
        context = testContext(instrumentation.targetContext, "media-preview-${UUID.randomUUID()}-")
        database = ConversationDatabase(context)
        root = File(context.cacheDir, "media-preview-${UUID.randomUUID()}")
        assets = VideoAssetStore(root, VideoAttachmentLimits(), VideoInspector { _, _, _ ->
            VideoMetadata("video/mp4", 1000, 32, 24)
        })
        val conversation = database.create(database.selectedAssistantId()).id
        user = Message(MessageId("user"), conversation, RunId("run"), Message.USER_ROLE,
            listOf(MessageBlock.Text("body", "video caption")), RunStatus.COMPLETED)
        val owner = MessageVideoOwner(conversation.value, user.id.value)
        val draft = assets.import(VideoAttachmentOwner(conversation.value, "draft"), bytes.inputStream())
        reference = assets.prepare(owner, draft)
        database.send(user, user.copy(id = MessageId("assistant"), role = Message.ASSISTANT_ROLE,
            blocks = emptyList(), status = RunStatus.RUNNING), videoInputs = listOf(MessageVideoInput(owner, listOf(reference))))
        media = ControllerMessageMedia(database, assets)
    }

    override fun tearDown() {
        try {
            database.close()
            context.deleteDatabase("conversations.db")
            context.getSharedPreferences("daiyu-assistants", 0).edit().clear().commit()
            root.deleteRecursively()
        } finally { super.tearDown() }
    }

    fun testGalleryAndChatWindowUseCommittedBindingsWhileWriterIsHeld() {
        if (android.os.Build.VERSION.SDK_INT < 35) return
        val db = database.writableDatabase
        val pool = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            db.beginTransactionNonExclusive()
            try {
                db.execSQL("UPDATE messages SET blocks='[]' WHERE id=?", arrayOf(user.id.value))
                assertTrue(media.capture(user.conversationId) { false }.videos(user).isEmpty())
                val committed = pool.submit<Boolean> {
                    val rows = database.chatMessages(user.conversationId)
                    val binding = media.capture(user.conversationId) { false }.videos(user).single()
                    rows.first().second.inlineVideoInputs().single().references.single() == reference &&
                        binding.reference == reference
                }
                assertTrue(committed.get(10, java.util.concurrent.TimeUnit.SECONDS))
            } finally { db.endTransaction() }
            assertEquals(reference, media.capture(user.conversationId) { false }.videos(user).single().reference)
            db.execSQL("UPDATE messages SET blocks='[]' WHERE id=?", arrayOf(user.id.value))
            assertTrue(media.capture(user.conversationId) { false }.videos(user).isEmpty())
        } finally { pool.shutdownNow() }
    }

    fun testGalleryEmptyWitnessRejectsAddedVideoAndNeverSurvivesAnOuterRollback() {
        val db = database.writableDatabase
        val key = user.id.value
        val owner = user.conversationId
        val original = db.rawQuery("SELECT blocks FROM messages WHERE id=?", arrayOf(key)).use {
            check(it.moveToFirst()); it.getString(0)
        }
        fun gallery() = app.daiyu.android.context.DatabaseTransactions { db }.displaySnapshot {
            database.galleryMessage(it, owner, key)
        }
        db.execSQL("UPDATE messages SET blocks='[]' WHERE id=?", arrayOf(key))
        database.chatMessages(owner)
        assertNull(gallery())
        db.beginTransaction()
        try {
            db.execSQL("UPDATE messages SET blocks=? WHERE id=?", arrayOf(original, key))
            assertEquals(reference, media.capture(owner) { false }.videos(user).single().reference)
        } finally { db.endTransaction() }
        assertNull(gallery())
        db.execSQL("UPDATE messages SET blocks=? WHERE id=?", arrayOf(original, key))
        assertEquals(reference, media.capture(owner) { false }.videos(user).single().reference)
        db.beginTransaction()
        try {
            db.execSQL("UPDATE messages SET blocks='[]' WHERE id=?", arrayOf(key))
            database.chatMessages(owner)
            assertTrue(media.capture(owner) { false }.videos(user).isEmpty())
        } finally { db.endTransaction() }
        // The rolled-back revision may be allocated again for unrelated content.
        db.execSQL("UPDATE messages SET blocks=blocks WHERE id=?", arrayOf(key))
        assertEquals(reference, media.capture(owner) { false }.videos(user).single().reference)
    }

    fun testColdAndExpandedDisplayWindowsKeepVerifiedVideo() {
        for (latest in listOf(true, false)) {
            val window = database.displayMessages(user.conversationId, latestRunOnly = latest)
            val turn = ChatTurnMapper.mapDisplay(window).filterIsInstance<ChatTurnUi.User>().single()
            val video = turn.content.filterIsInstance<MessageContentUi.Video>().single().video
            assertEquals(reference, video.reference)
            assertEquals(reference.owner, video.expectedOwner)
        }
    }

    fun testProjectionAndDownloadUsePhysicalSidecarOwnerAndExactOriginalBytes() {
        val snapshot = media.capture(user.conversationId) { false }
        val turn = ChatTurnMapper.map(listOf(user), messageVideos = snapshot::videos).single() as ChatTurnUi.User
        val video = turn.content.filterIsInstance<MessageContentUi.Video>().single().video
        assertEquals(reference.owner, video.expectedOwner)
        val binding = checkNotNull(snapshot.binding(video))
        assertEquals(user.id.value, binding.physicalMessageId)
        media.openOriginal(user.conversationId, binding) { false }.use { stream ->
            assertEquals(0L, stream.channel.position())
            assertTrue(bytes.contentEquals(stream.readBytes()))
        }
        rejects { media.openOriginal(ConversationId("another-conversation"), binding) { false }.close() }
    }

    fun testSaveReadsCurrentMessageAfterGalleryProjection() {
        val snapshot = media.capture(user.conversationId) { false }
        val binding = checkNotNull(snapshot.binding(snapshot.videos(user).single()))
        database.writableDatabase.execSQL("UPDATE messages SET blocks='[ ]' WHERE id=?", arrayOf(user.id.value))
        rejects { media.openOriginal(user.conversationId, binding) { false }.close() }
        assertTrue(media.capture(user.conversationId) { false }.videos(user).isEmpty())
    }

    fun testOriginalMutationAndCancellationCannotProduceAnOpenDownload() {
        val snapshot = media.capture(user.conversationId) { false }
        val binding = checkNotNull(snapshot.binding(snapshot.videos(user).single()))
        rejects { media.openOriginal(user.conversationId, binding) { true }.close() }
        val original = File(File(File(root, reference.owner.directoryName()), reference.id), "original.video")
        original.writeBytes(ByteArray(bytes.size) { 7 })
        rejects { media.openOriginal(user.conversationId, binding) { false }.close() }
    }

    fun testMissingHistoricalImageDoesNotBlockOtherMediaBindings() {
        val conversation = user.conversationId
        val imageOwner = MessageImageOwner(conversation.value, "older-image-user")
        val image = MessageImageReference(imageOwner, UUID.randomUUID().toString(),
            "image/png", 20, "b".repeat(64), 2, 2)
        val imageUser = user.copy(id = MessageId(imageOwner.messageId), runId = RunId("image-run"),
            blocks = listOf(MessageBlock.Image(image)))
        // Persist the binding but leave the original missing, as with a damaged or incomplete local asset store.
        database.send(imageUser, imageUser.copy(id = MessageId("image-assistant"), role = Message.ASSISTANT_ROLE,
            blocks = emptyList(), status = RunStatus.RUNNING))
        val snapshot = media.capture(conversation) { false }
        assertTrue(snapshot.containsImage(app.daiyu.android.ui.screens.chat.conversation.MessageImageUi(imageOwner, image)))
        val video = snapshot.videos(user).single()
        val binding = checkNotNull(snapshot.binding(video))
        media.openOriginal(conversation, binding) { false }.use { assertTrue(bytes.contentEquals(it.readBytes())) }
        val imageStore = app.daiyu.android.media.MessageImageAssetStore(File(root, "missing-image-store"))
        val mediaOwner = app.daiyu.android.media.MessageImageOwner(conversation.value, imageOwner.messageId)
        val mediaRef = app.daiyu.android.media.MessageImageReference(mediaOwner, image.id, image.mime,
            image.bytes, image.sha256, image.width, image.height)
        rejects { decodeMessageMediaDisplay(imageStore.resolver, mediaOwner, mediaRef, 1024).recycle() }
    }

    fun testViewerDisplayCanExceedThumbnailLimitWithoutChangingOriginalBytes() {
        val bitmap = android.graphics.Bitmap.createBitmap(3072, 1536, android.graphics.Bitmap.Config.ARGB_8888)
        val buffer = java.io.ByteArrayOutputStream()
        try { check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, buffer)) }
        finally { bitmap.recycle() }
        val original = buffer.toByteArray()
        val owner = app.daiyu.android.media.MessageImageOwner("conversation", "image-user")
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(original)
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        val reference = app.daiyu.android.media.MessageImageReference(owner, UUID.randomUUID().toString(),
            "image/png", original.size, digest, 3072, 1536)
        val resolver = object : app.daiyu.android.media.MessageImageResolver {
            override fun read(expected: app.daiyu.android.media.MessageImageOwner,
                ref: app.daiyu.android.media.MessageImageReference): ByteArray {
                check(expected == owner && ref == reference)
                return original.copyOf()
            }
            override fun freeze(expected: app.daiyu.android.media.MessageImageOwner,
                refs: List<app.daiyu.android.media.MessageImageReference>, imageInputSupported: Boolean,
                isCancelled: () -> Boolean): List<app.daiyu.android.media.FrozenImageAttachment> =
                error("Viewer must not acquire upload authority")
        }
        val display = decodeMessageMediaDisplay(resolver, owner, reference, 4096)
        try {
            assertEquals(3072, display.width)
            assertEquals(1536, display.height)
            assertTrue(original.contentEquals(resolver.read(owner, reference)))
        } finally { display.recycle() }
    }

    private fun rejects(action: () -> Unit) {
        try { action() } catch (_: Exception) { return }
        fail("Expected media authorization/verification rejection")
    }
}
