package app.daiyu.android

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.content.ClipData
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.graphics.Bitmap
import android.net.Uri
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.test.mock.MockContentResolver
import androidx.compose.ui.test.*
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsActions
import app.daiyu.android.domain.*
import app.daiyu.android.media.ImageAttachment
import app.daiyu.android.media.ImageAttachmentOwner
import app.daiyu.android.model.images.FrozenMessageImagePlan
import app.daiyu.android.storage.ConversationDatabase
import app.daiyu.android.storage.ModelSettings
import app.daiyu.android.storage.ModelSettingsStore
import app.daiyu.android.ui.screens.chat.conversation.ChatMenuAction
import app.daiyu.android.ui.screens.chat.conversation.ChatScreenState
import app.daiyu.android.ui.screens.chat.conversation.ChatTurnMapper
import app.daiyu.android.ui.screens.chat.conversation.MessageImageUi
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Real MainActivity -> ActivityResultRegistry -> importer -> controller -> history loader.
 * The system picker alone is substituted by an Instrumentation ActivityResult, not the callback.
 */
@Suppress("DEPRECATION")
class ImageChatHostActivityTest : ComposeActivityTestCase() {
    override val requiresWindowDraw get() = name == "testCurrentPageCancelPreparationWinsBeforeCommitAndStaleAttemptCannotCancelNext"
    private class Documents(private val file: File) : ContentProvider() {
        val opens = AtomicInteger()
        var entered: CountDownLatch? = null
        var release: CountDownLatch? = null
        override fun onCreate() = true
        override fun getType(uri: Uri) = "image/png"
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            check(Looper.myLooper() != Looper.getMainLooper()) { "picker IO on main" }
            opens.incrementAndGet(); entered?.countDown()
            check(release?.await(10, TimeUnit.SECONDS) != false)
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        }
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = error("unused")
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = error("unused")
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = error("unused")
    }
    private class FixtureApplication(base: Context, private val resolver: MockContentResolver) : Application() {
        init { attachBaseContext(base) }
        override fun getContentResolver() = resolver
    }
    private val fixtureBalanceHost = fixtureProviderBalances()
    private lateinit var app: FixtureApplication
    private lateinit var controller: ChatController
    private lateinit var original: ChatController
    private lateinit var settings: ModelSettingsStore
    private lateinit var directory: File
    private lateinit var alias: String
    private lateinit var documents: Documents
    private lateinit var activity: MainActivity
    private val calls = AtomicInteger()
    private lateinit var model: ModelPort
    private var beforeFactory: () -> Unit = {}
    private var answer: ((ModelEvent) -> Unit) -> Unit = { sink -> sink(ModelEvent.TextFinal("answer", "done")) }
    private val histories = java.util.concurrent.CopyOnWriteArrayList<List<Message>>()

    override fun setUp() {
        super.setUp()
        val id = UUID.randomUUID().toString(); alias = "app.daiyu.android.test.imagehost.$id"
        directory = File(instrumentation.targetContext.cacheDir, "image-host-$id").apply { check(mkdir()) }
        val file = File(directory, "source.png")
        val bitmap = Bitmap.createBitmap(3, 2, Bitmap.Config.ARGB_8888)
        try { file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
        finally { bitmap.recycle() }
        documents = Documents(file).apply {
            attachInfo(instrumentation.targetContext, ProviderInfo().apply { authority = "image-host"; exported = false })
        }
        val resolver = MockContentResolver(instrumentation.targetContext).apply { addProvider("image-host", documents) }
        val base = object : ContextWrapper(testContext(instrumentation.targetContext, "image-host-$id-")) {
            override fun getFilesDir() = directory
        }
        app = FixtureApplication(base, resolver)
        settings = ModelSettingsStore(app, alias)
        settings.save(ModelSettings("https://example.invalid", "not-in-a-capability-catalog", "fixture-key", false))
        model = object : CatalogFixturePort {
            override fun open(history: List<Message>): ModelSession = error("lost image plan")
            override fun open(history: List<Message>, definitions: List<ToolDefinition>, images: ModelImagePlan): ModelSession {
                check(images is FrozenMessageImagePlan && images.hasImages)
                histories.add(history); calls.incrementAndGet()
                return object : ModelSession {
                    override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                        answer(sink)
                    }
                    override fun cancel() {}
                }
            }
        }
        controller = ChatController(app, ConversationDatabase(app), settings, app.getSharedPreferences("conversation-ui", 0),
            { error("text-only factory must not be used") }, { beforeFactory(); model },
            providerBalanceHost = { fixtureBalanceHost })
        awaitControl("image controller ready") { controller.ready }
        mainThread {
            val application = instrumentation.targetContext.applicationContext as ChatApplication
            original = application.controller; application.controller = controller
        }
        activity = startMain()
    }

    private fun finishHost(waitForVisualIdle: Boolean = true) {
        val finishing = activity
        if (waitForVisualIdle) mainThread { finishing.finish() } else controlMain { finishing.finish() }
        awaitControl("image Activity destroyed before replacing controller") { finishing.isDestroyed }
        if (waitForVisualIdle) ui.waitForIdle()
    }

    override fun tearDown() {
        try {
            documents.release?.countDown()
            finishHost()
            mainThread { (instrumentation.targetContext.applicationContext as ChatApplication).controller = original }
            controller.close()
            fixtureBalanceHost.close()
            app.deleteDatabase("conversations.db")
            listOf("model-settings", "conversation-ui", "image-send-identities").forEach {
                app.getSharedPreferences(it, 0).edit().clear().commit()
            }
            val keys = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            java.util.Collections.list(keys.aliases()).filter { it.startsWith(alias) }.forEach { keys.deleteEntry(it) }
            directory.deleteRecursively()
        } finally {
            super.tearDown()
        }
    }

    private fun host(): ImageChatHost = MainActivity::class.java.getDeclaredMethod("getImageHost")
        .apply { isAccessible = true }.invoke(activity) as ImageChatHost

    private fun assertSubmittedDraftStillOwned(text: String): MessageId {
        val frozen = ui.runOnUiThread {
            val session = host().session
            assertEquals(text, invokeHost(activity, "getDraft"))
            checkNotNull(session.frozen).also {
                assertEquals(text, it.text)
                assertEquals(session.owner, it.owner)
                assertNotNull(session.attempt)
            }
        }
        assertDraft("")
        node("chat-send").assertIsNotEnabled()
        val saved = controller.database.messages(ConversationId(frozen.owner.conversationId))
            .single { it.second.id == frozen.identity.userId }.second
        assertEquals(frozen.identity.runId, saved.runId)
        assertEquals(text, saved.blocks.filterIsInstance<MessageBlock.Text>().single().text)
        assertEquals(frozen.parts.filterIsInstance<ImageSendPart.Image>().map { it.attachment.id },
            saved.blocks.filterIsInstance<MessageBlock.Image>().map { it.reference.id })
        // Until the saved row is projected, the preview keeps the same message visible.
        return frozen.identity.userId
    }

    private fun pick(count: Int) {
        val clip = ClipData.newRawUri("image", Uri.parse("content://image-host/0"))
        repeat(count - 1) { clip.addItem(ClipData.Item(Uri.parse("content://image-host/${it + 1}"))) }
        val result = Intent().apply { clipData = clip }.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val monitor = instrumentation.addMonitor(IntentFilter(Intent.ACTION_GET_CONTENT).apply { addDataType("image/*"); addCategory(Intent.CATEGORY_OPENABLE) },
            Instrumentation.ActivityResult(Activity.RESULT_OK, result), true)
        try {
            mainThread { retainedControls(activity).onMenuAction(ChatMenuAction.ATTACH_IMAGE) }
            ui.waitForIdle()
        } finally { instrumentation.removeMonitor(monitor) }
    }
    private fun waitImages(count: Int) {
        ui.waitUntil(10_000) { host().session.attachments.state.value.ready.size == count }
    }
    private fun setImageCapability(supported: Boolean? = true) {
        settings.modelCatalogSnapshot()
        settings.modelCatalog.updateRegisteredModel(settings.load().model) { current ->
            val record = checkNotNull(current)
            record.copy(settings = record.settings.copy(visionOverride = supported))
        }
        assertEquals(supported, controller.providers.freezeActive().settings.visionOverride)
    }

    fun testRemovingOneImagePersistsOnlySurvivorsAcrossActivityRecreationWithoutSending() {
        setDraft("保留正文")
        pick(3); waitImages(3)
        val before = host().session.attachments.state.value.ready.toList()
        val owner = host().session.owner
        val survivors = before.drop(1).map { it.attachment }
        val removed = before.first().attachment
        ui.waitUntil(10_000) { before.all { host().cachedDraftThumbnail(it.attachment) != null } }
        val borrowed = checkNotNull(host().cachedDraftThumbnail(removed))
        node("image_attachments_remove:${before.first().key.id}").performClick()
        waitImages(2)
        assertNull(host().cachedDraftThumbnail(removed))
        assertFalse(borrowed.asAndroidBitmap().isRecycled)
        survivors.forEach { assertNotNull(host().cachedDraftThumbnail(it)) }
        assertEquals(survivors, host().session.attachments.state.value.ready.map { it.attachment })
        assertEquals(survivors, ImageHostDraftStore(controller.preferences).read().single { it.owner == owner }.images)
        node("image_attachments_item:${before.first().key.id}").assertDoesNotExist()
        node("image_attachments_item:${before[1].key.id}").assertIsDisplayed()
        assertDraft("保留正文")
        activity = recreateActivity(activity)
        waitImages(2)
        assertEquals(owner, host().session.owner)
        assertEquals(survivors, host().session.attachments.state.value.ready.map { it.attachment })
        assertDraft("保留正文")
        assertEquals(0, calls.get())
        assertTrue(controller.database.conversations().isEmpty())
    }

    fun testDraftPreviewOriginalsAreExactOwnerScopedAndRevokedWithoutSending() {
        pick(2); waitImages(2)
        val before = host().session.attachments.state.value.ready.toList()
        val expected = File(directory, "source.png").readBytes()
        val pickerOpens = documents.opens.get()
        lateinit var actions: app.daiyu.android.ui.screens.chat.attachments.ImageAttachmentsActions
        mainThread { actions = host().actions {} }
        val image = before.first().attachment
        val original = kotlinx.coroutines.runBlocking { checkNotNull(actions.openOriginal(image)) }
        original.use {
            assertEquals("image/png", it.mimeType)
            assertTrue(expected.contentEquals(it.stream.readBytes()))
        }
        assertNull(kotlinx.coroutines.runBlocking {
            actions.openOriginal(image.copy(owner = ImageAttachmentOwner("different-conversation", "different-draft")))
        })
        val opened = kotlinx.coroutines.runBlocking { checkNotNull(actions.openOriginal(image)) }
        val thumbnails = host().draftLoader
        mainThread { host().setVisible(false, null, keepThumbnails = true) }
        assertSame(thumbnails, host().draftLoader)
        try {
            opened.stream.read()
            fail("Leaving preview input ownership must revoke an already opened original")
        } catch (_: java.io.IOException) { } finally { opened.close() }
        assertNull(kotlinx.coroutines.runBlocking { actions.openOriginal(image) })
        mainThread {
            host().setVisible(true, null)
            actions = host().actions {}
        }
        kotlinx.coroutines.runBlocking { checkNotNull(actions.openOriginal(image)) }.use {
            assertTrue(expected.contentEquals(it.stream.readBytes()))
        }
        mainThread { actions.onRemove(before.first().key) }
        assertNull(kotlinx.coroutines.runBlocking { actions.openOriginal(image) })
        assertEquals(before.drop(1), host().session.attachments.state.value.ready)
        assertEquals(before.drop(1).map { it.attachment }, ImageHostDraftStore(controller.preferences).read()
            .single { it.owner == host().session.owner }.images)
        assertEquals(pickerOpens, documents.opens.get())
        assertEquals(0, calls.get())
        assertTrue(controller.database.conversations().isEmpty())
    }

    fun testSendWhileTheOriginalIsStillImportingShowsTheBubbleBeforeCommit() {
        val caption = "原图还在导入时发送"
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        documents.entered = entered; documents.release = release
        setImageCapability()
        setDraft(caption)
        try {
            pick(1)
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            node("chat-send").assertIsEnabled().performClick()
            node("chat-send-preview").assertIsDisplayed()
            node("pending-message-media:1").assertIsDisplayed().assertHasNoClickAction()
            assertDraft("")
            assertEquals(0, calls.get())
            assertTrue(controller.database.conversations().isEmpty())
            mainThread { retainedControls(activity).onSend(caption) }
        } finally { release.countDown() }
        ui.waitUntil(10_000) { calls.get() == 1 && !host().sending && controller.active == null }
        val conversation = controller.database.conversations().single()
        val user = controller.database.messages(conversation.id).map { it.second }.single { it.role == Message.USER_ROLE }
        assertEquals(caption, user.blocks.filterIsInstance<MessageBlock.Text>().single().text)
        assertEquals(1, user.blocks.filterIsInstance<MessageBlock.Image>().size)
        ui.waitUntil(5_000) { node("chat-turn:${user.id.value}").isDisplayed() }
        node("chat-send-preview").assertDoesNotExist()
    }

    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    fun testDraftImagePreviewKeepsKeyboardAndEditorFocus() {
        setDraft("预览时继续输入")
        pick(1); waitImages(1)
        val editor = node("chat-draft")
        val image = host().session.attachments.state.value.ready.single()
        val thumbnail = ui.onNodeWithTag("image_attachments_thumbnail:${image.key.id}", useUnmergedTree = true)
        editor.performTouchInput { click() }
        awaitImeFrame(editor, visible = true)
        repeat(2) {
            thumbnail.assertIsDisplayed().performTouchInput { click() }
            val viewport = node("chat-media-preview-viewport").assertIsDisplayed().fetchSemanticsNode()
            awaitImeFrame(editor, visible = true)
            editor.assertIsFocused()
            mainThread {
                val window = activity.window.decorView
                val insets = checkNotNull(androidx.core.view.ViewCompat.getRootWindowInsets(window))
                val ime = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime()).bottom
                val viewportBottom = viewport.positionOnScreen.y + viewport.size.height
                val location = IntArray(2)
                window.getLocationOnScreen(location)
                val windowBottom = location[1] + window.height
                val slack = activity.resources.displayMetrics.density * 2
                assertTrue("Preview starts at the host top, not below the status bar: ${viewport.positionOnScreen.y}",
                    kotlin.math.abs(viewport.positionOnScreen.y - location[1]) <= slack)
                assertTrue("Preview reaches the host bottom with the IME still visible: $viewportBottom / $windowBottom",
                    ime > 0 && kotlin.math.abs(viewportBottom - windowBottom) <= slack)
            }
            node("chat-media-preview-close").performTouchInput { click() }
            node("chat-media-preview-viewport").assertDoesNotExist()
            awaitImeFrame(editor, visible = true)
            editor.assertIsFocused()
        }
        assertDraft("预览时继续输入")
        assertEquals(listOf(image), host().session.attachments.state.value.ready)
    }

    fun testReadyAttachmentOpensOriginalViewerBeforeSendIsCommitted() {
        pick(1); waitImages(1); setImageCapability()
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        beforeFactory = { entered.countDown(); check(release.await(15, TimeUnit.SECONDS)) }
        val session = host().session
        try {
            node("chat-send").performClick()
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            val attempt = checkNotNull(session.attempt)
            assertTrue(controller.database.conversations().isEmpty())
            node("pending-message-media:1").assertIsDisplayed().assertIsEnabled().performClick()
            node("chat-media-preview-viewport").assertIsDisplayed()
            ui.waitUntil(5_000) { ui.onNodeWithContentDescription("image.png").isDisplayed() }
            assertEquals(0, calls.get())
            assertTrue(controller.database.conversations().isEmpty())
            mainThread { assertEquals(true, host().cancelPreparation(session, attempt)) }
        } finally { release.countDown() }
        ui.waitUntil(10_000) { !host().sending }
        node("chat-media-preview-viewport").assertDoesNotExist()
        node("pending-message-media:1").assertDoesNotExist()
        assertEquals(1, session.attachments.state.value.ready.size)
    }

    fun testPureImageMainSendUsesRealImageDraftAndAcceptsExactlyOnce() {
        assertDraft("")
        pick(1); waitImages(1); setImageCapability()
        val owner = host().session.owner
        node("chat-send").assertIsEnabled().performClick()
        // Retained callbacks cannot enqueue a second send while the original is preparing.
        mainThread { retainedControls(activity).onSend("") }
        ui.waitUntil(10_000) { !host().sending && calls.get() == 1 && controller.active == null }
        val conversation = controller.database.conversations().single()
        assertEquals(owner.conversationId, conversation.id.value)
        val rows = controller.database.messages(conversation.id).map { it.second }
        assertEquals(2, rows.size)
        val user = rows.single { it.role == Message.USER_ROLE }
        assertEquals(1, user.blocks.size)
        assertTrue(user.blocks.single() is MessageBlock.Image)
        assertTrue(host().session.attachments.state.value.items.isEmpty())
        assertDraft("")
        node("chat-send").assertIsNotEnabled()
        assertEquals(1, calls.get())
    }

    fun testCurrentPageCancelPreparationWinsBeforeCommitAndStaleAttemptCannotCancelNext() {
        setDraft("取消前的草稿")
        pick(1); waitImages(1); setImageCapability()
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        beforeFactory = { entered.countDown(); check(release.await(10, TimeUnit.SECONDS)) }
        val session = host().session
        node("chat-send").performClick()
        assertTrue(entered.await(10, TimeUnit.SECONDS))
        val oldAttempt = checkNotNull(session.attempt)
        try {
            val frozen = ui.runOnUiThread { checkNotNull(session.frozen) }
            val attachment = session.attachments.state.value.ready.single().attachment
            assertEquals(session.owner, frozen.owner)
            assertEquals("取消前的草稿", frozen.text)
            assertEquals(listOf(ImageSendPart.Text(frozen.text), ImageSendPart.Image(attachment)), frozen.parts)
            assertTrue(controller.database.conversations().isEmpty())
            node("chat-turn:${frozen.identity.userId.value}").assertDoesNotExist()
            node("chat-send-preview").assertIsDisplayed()
            // Preparation replaces Send with the pause control; a second Send is not exposed.
            node("chat-send").assertDoesNotExist()
            node("chat-control").assertContentDescriptionEquals("暂停").assertIsEnabled()
            assertDraft("")
            node("image-host-cancel").assertDoesNotExist()
            node("image_attachments_submitting").assertDoesNotExist()
            node("chat-status").assertDoesNotExist()
            mainThread { assertEquals(true, host().cancelPreparation(session, oldAttempt)) }
        } finally { release.countDown() }
        ui.waitUntil(10_000) { !host().sending }
        assertDraft("取消前的草稿")
        assertTrue(controller.database.conversations().isEmpty())
        assertEquals(0, calls.get())
        assertEquals(1, session.attachments.state.value.ready.size)
        val nextEntered = CountDownLatch(1); val nextRelease = CountDownLatch(1)
        beforeFactory = { nextEntered.countDown(); check(nextRelease.await(10, TimeUnit.SECONDS)) }
        node("chat-send").performClick()
        assertTrue(nextEntered.await(10, TimeUnit.SECONDS))
        try {
            mainThread {
                assertNull(host().cancelPreparation(session, oldAttempt))
                assertFalse(checkNotNull(session.attempt).cancelled)
            }
        } finally { nextRelease.countDown() }
        ui.waitUntil(10_000) { !host().sending && calls.get() == 1 && controller.active == null }
        val conversation = controller.database.conversations().single()
        val rows = controller.database.messages(conversation.id).map { it.second }
        assertEquals(2, rows.size)
        val replyId = rows.single { it.role == Message.ASSISTANT_ROLE }.id.value
        val replyCopy = hasContentDescription("复制回答") and hasAnyAncestor(hasTestTag("chat-turn:$replyId"))
        val previousAutoAdvance = ui.mainClock.autoAdvance
        var terminalState = "not sampled"
        try {
            ui.mainClock.autoAdvance = false
            ui.waitUntil(5_000) {
                ui.mainClock.advanceTimeByFrame()
                awaitNativeWindowDraw(activity.window.decorView)
                val copies = ui.onAllNodes(replyCopy, useUnmergedTree = true).fetchSemanticsNodes().size
                val editors = ui.onAllNodesWithTag("chat-draft").fetchSemanticsNodes().size
                terminalState = "reply=$replyId, copies=$copies, editors=$editors, clock=${ui.mainClock.currentTime}"
                copies == 1 && editors == 1
            }
            assertDraft("")
        } finally {
            ui.mainClock.autoAdvance = previousAutoAdvance
            android.util.Log.i("ImageHostReadiness", terminalState)
        }
    }

    fun testRealPickerOrderedImportUsesCatalogCapabilityAndHistoryRead() {
        setDraft("正文在图片之前")
        pick(2); waitImages(2)
        val owner = host().session.owner
        val ordered = host().session.attachments.state.value.ready.map { it.attachment.id }
        assertEquals(2, documents.opens.get())
        // An explicit unsupported override retains the draft; auto uses the default capability.
        for (supported in listOf(false)) {
            setImageCapability(supported)
            node("chat-send").performClick()
            ui.waitUntil(10_000) { !host().sending }
            assertEquals(0, calls.get()); assertEquals(2, host().session.attachments.state.value.ready.size)
            assertDraft("正文在图片之前")
        }
        setImageCapability(null)
        assertEquals(true, controller.providers.freezeActive().settings.requestSnapshot().imageInputSupported)
        node("chat-send").performClick()
        awaitControl("one image request") { calls.get() == 1 && controller.active == null }
        ui.waitUntil(10_000) { !host().sending && host().session.attachments.state.value.items.isEmpty() }
        val conversation = controller.database.conversations().single()
        assertEquals(owner.conversationId, conversation.id.value)
        val user = controller.database.messages(conversation.id).first().second
        assertEquals("正文在图片之前", (user.blocks.first() as MessageBlock.Text).text)
        assertEquals(ordered, user.blocks.filterIsInstance<MessageBlock.Image>().map { it.reference.id })
        assertEquals("", conversation.draft); assertDraft("")
        ui.waitUntil(10_000) { controller.imageAttachments.store.list(owner).isEmpty() }
        // History is decoded from the independent message asset store, not re-opened picker URIs.
        node("chat-messages").performScrollToIndex(0)
        ui.onNodeWithContentDescription("消息图片 1").assertExists()
        assertEquals(2, documents.opens.get())
        assertEquals(listOf("正文在图片之前"), histories.single().first().blocks.filterIsInstance<MessageBlock.Text>().map { it.text })
    }

    private fun sendImageToHistory(): MessageImageUi {
        setDraft("侧边栏图片回归")
        pick(1); waitImages(1)
        setImageCapability(null)
        node("chat-send").performClick()
        awaitControl("sidebar image committed") { calls.get() == 1 && controller.active == null }
        ui.waitUntil(10_000) { !host().sending && host().session.attachments.state.value.items.isEmpty() }
        val conversation = controller.database.conversations().single()
        val reference = controller.database.messages(conversation.id).first().second.blocks
            .filterIsInstance<MessageBlock.Image>().single().reference
        node("chat-messages").performScrollToIndex(0)
        ui.waitUntil(10_000) {
            ui.onAllNodesWithContentDescription("消息图片 1", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        return MessageImageUi(reference.owner, reference)
    }

    fun testAcceptedImageWarmsTheNewConversationLoaderWithoutCrossOwnerOrMetadataReuse() {
        val image = sendImageToHistory()
        val loader = checkNotNull(host().historyLoader)
        assertNotNull(loader.cached(image.expectedOwner, image.reference, 1024))
        assertNull(loader.cached(image.expectedOwner.copy(messageId = "other"), image.reference, 1024))
        assertNull(loader.cached(image.expectedOwner, image.reference.copy(sha256 = "0".repeat(64)), 1024))
        assertNull(loader.cached(image.expectedOwner, image.reference, 0))
        ui.onNode(hasContentDescription("打开侧边栏") and hasClickAction()).performClick()
        node("drawer-dock-settings").performClick()
        assertNull(loader.cached(image.expectedOwner, image.reference, 1024))
    }

    fun testSavedImageUsesVerifiedOriginalWithoutWaitingForTheGalleryIndex() {
        val image = sendImageToHistory()
        val conversation = ConversationId(image.expectedOwner.conversationId)
        val turns = ChatTurnMapper.mapDisplay(
            controller.database.initialChatDisplay(conversation))
        val lease = checkNotNull(host().mediaPreviews)
        val entry = chatMediaPreviewGallery(turns, lease, snapshot = null).single()
        kotlinx.coroutines.runBlocking {
            checkNotNull(entry.openOriginal()).use { assertTrue(it.stream.read() >= 0) }
        }
    }

    fun testRevisitingHistoryReusesVerifiedImagePixels() = checkRevisitedHistoryImage()

    private fun checkRevisitedHistoryImage() {
        val image = sendImageToHistory()
        val lease = PreviewLease(controller, image.expectedOwner.conversationId)
        try {
            kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO) {
                val loader = lease.historyLoader
                val preview = checkNotNull(loader.load(image.expectedOwner, image.reference, 384))
                assertSame(preview, loader.cached(image.expectedOwner, image.reference, 1024))
                val refined = checkNotNull(loader.load(image.expectedOwner, image.reference, 1024))
                assertSame(refined, loader.load(image.expectedOwner, image.reference, 1024))
                assertNull(loader.cached(image.expectedOwner.copy(messageId = "other"), image.reference, 1024))
            }
        } finally { lease.close() }
    }

    fun testAcceptedDraftThumbnailTransfersBeforeAnyPersistedHistoryDecode() {
        pick(1); waitImages(1)
        val attachment = host().session.attachments.state.value.ready.single().attachment
        val conversation = controller.database.create("default")
        val receipt = ImageSendResult.Accepted(attachment.owner, 0L, conversation,
            MessageId("thumbnail-user"), MessageId("thumbnail-assistant"), RunId("thumbnail-run"), listOf(attachment))
        for (newConversation in listOf(true, false)) {
            val source = PreviewLease(controller, if (newConversation) null else conversation.id.value)
            val target = if (newConversation) PreviewLease(controller, conversation.id.value) else source
            try {
                val thumbnail = kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO) {
                    source.draftLoader(attachment, 192)
                }
                val transferred = source.acceptedThumbnails(receipt)
                assertEquals(1, transferred.size)
                val reference = transferred.keys.single()
                if (newConversation) source.close()
                target.installAcceptedThumbnails(transferred)
                assertSame(thumbnail, target.historyLoader.cached(reference.owner, reference, 1024))
                // No persisted message exists: a history decode cannot be masking this handoff.
                assertTrue(controller.database.messages(conversation.id).isEmpty())
            } finally { source.close(); if (target !== source) target.close() }
        }
    }

    fun testRealAcceptedFinishTransfersThumbnailBeforeNewConversationUiConsumesReceipt() =
        realAcceptedFinishTransfersThumbnail(newConversation = true)

    fun testRealAcceptedFinishTransfersThumbnailBeforeExistingConversationUiConsumesReceipt() =
        realAcceptedFinishTransfersThumbnail(newConversation = false)

    @Suppress("UNCHECKED_CAST")
    private fun realAcceptedFinishTransfersThumbnail(newConversation: Boolean) {
        // The package mode is selected, but this fixture has fresh onboarding preferences.
        // Reach the real, focused editor before importing or testing the IME/send path.
        node("first-mode").assertDoesNotExist()
        awaitUniqueTag("first-guide")
        val skip = node("guide-skip").assertIsDisplayed()
        awaitNodeWindowFocus(skip)
        skip.performClick()
        awaitVisualIdle()
        node("first-guide").assertDoesNotExist()
        awaitNodeWindowFocus(node("chat-draft").assertIsDisplayed())
        if (!newConversation) {
            val conversation = controller.database.create("default")
            mainThread { activity.select(conversation) }
        }
        pick(1); waitImages(1); setImageCapability()
        val currentHost = host()
        val attachment = currentHost.session.attachments.state.value.ready.single().attachment
        val source = ImageChatHost::class.java.getDeclaredField("lease")
            .apply { isAccessible = true }.get(currentHost) as PreviewLease
        val sourceLoader = currentHost.historyLoader
        val draftCache = PreviewLease::class.java.getDeclaredField("draftThumbnails")
            .apply { isAccessible = true }.get(source) as android.util.LruCache<
                ImageAttachment, androidx.compose.ui.graphics.ImageBitmap>
        val queue = ReceiptQueue()
        val handlerField = ChatController::class.java.getDeclaredField("imageReceiptHandler").apply { isAccessible = true }
        val originalHandler = handlerField.get(controller)
        val settledField = ImageChatHost::class.java.getDeclaredField("settled").apply { isAccessible = true }
        val delegate = settledField.get(currentHost) as (ImageSendResult.Accepted, String) -> (() -> Unit)?
        val observed = CountDownLatch(1)
        val observations = AtomicInteger()
        val failure = java.util.concurrent.atomic.AtomicReference<Throwable>()
        handlerField.set(controller, queue)
        try {
            dismissIme()
            val send = node("chat-send")
            awaitImeFrame(send, visible = false)
            awaitNodeTouchReady(send)
            send.performClick()
            ui.waitUntil(10_000) {
                controller.database.messages(ConversationId(attachment.owner.conversationId)).size == 2 &&
                    calls.get() == 1 && controller.active == null && draftCache.get(attachment) != null
            }
            val thumbnail = checkNotNull(draftCache.get(attachment))
            mainThread {
                val observer: (ImageSendResult.Accepted, String) -> (() -> Unit)? = { receipt, text ->
                    try {
                        try {
                            assertEquals(Looper.getMainLooper(), Looper.myLooper())
                            assertEquals(1, observations.incrementAndGet())
                            assertEquals(listOf(attachment), receipt.images)
                            val owner = MessageImageOwner(receipt.conversation.id.value, receipt.userId.value)
                            val reference = MessageImageReference(owner, attachment.id, attachment.mime,
                                attachment.bytes, attachment.sha256, attachment.width, attachment.height)
                            val loader = checkNotNull(currentHost.historyLoader)
                            if (newConversation) {
                                assertNull(sourceLoader); assertFalse(source.isOpen())
                            } else {
                                assertSame(sourceLoader, loader); assertTrue(source.isOpen())
                            }
                            // Before Activity settlement: a separate persisted decode cannot supply this bitmap identity.
                            assertSame(thumbnail, loader.cached(owner, reference, 1024))
                        } catch (error: Throwable) { failure.compareAndSet(null, error) }
                        val afterPublish = delegate(receipt, text)
                        val checkAfterPublish: () -> Unit = {
                            try {
                                assertFalse(currentHost.sending)
                                assertNull(currentHost.submissionVisualKey)
                                assertFalse(currentHost.fenced)
                                val composer = (invokeHost(activity, "getChatState") as ChatScreenState).composer
                                assertTrue(composer.enabled)
                                assertNull(composer.mediaSubmissionKey)
                                assertEquals("", composer.text)
                            } catch (error: Throwable) { failure.compareAndSet(null, error) }
                            afterPublish?.invoke()
                            Unit
                        }
                        checkAfterPublish
                    } finally { observed.countDown() }
                }
                settledField.set(currentHost, observer)
                queue.release()
            }
            assertTrue("real Accepted settlement observed", observed.await(10, TimeUnit.SECONDS))
            ui.waitUntil(10_000) { !currentHost.sending && controller.active == null }
            failure.get()?.let { throw it }
            assertEquals(1, observations.get())
            controlMain { assertFalse(currentHost.fenced) }
            assertTrue(currentHost.session.attachments.state.value.items.isEmpty())
            assertDraft("")
        } finally {
            queue.release()
            handlerField.set(controller, originalHandler)
            mainThread { settledField.set(currentHost, delegate) }
        }
    }

    fun testFailedPersistedValidationRevokesTheWarmThumbnail() {
        val owner = MessageImageOwner("missing-chat", "missing-message")
        val reference = MessageImageReference(owner,
            "00000000-0000-0000-0000-000000000001", "image/png", 10, "a".repeat(64), 2, 2)
        val lease = PreviewLease(controller, owner.conversationId)
        try {
            val bitmap = androidx.compose.ui.graphics.ImageBitmap(2, 2)
            lease.installAcceptedThumbnails(mapOf(reference to bitmap))
            assertSame(bitmap, lease.historyLoader.cached(owner, reference, 1024))
            assertSame(bitmap, lease.historyLoader.cached(owner, reference, 2))
            assertNull(lease.historyLoader.cached(owner, reference, 1))
            assertNull(lease.historyLoader.cached(owner, reference, 0))
            for ((width, height) in listOf(3 to 2, 2 to 3)) {
                val largerReference = reference.copy(width = width, height = height)
                val largerBitmap = androidx.compose.ui.graphics.ImageBitmap(width, height)
                lease.installAcceptedThumbnails(mapOf(largerReference to largerBitmap))
                assertNull(lease.historyLoader.cached(owner, largerReference, 2))
                assertSame(largerBitmap, lease.historyLoader.cached(owner, largerReference, 3))
            }
            val failure = kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { lease.historyLoader.load(owner, reference, 1024) }.exceptionOrNull()
            }
            assertNotNull(failure)
            assertNull(lease.historyLoader.cached(owner, reference, 1024))
        } finally { lease.close() }
    }

    fun testSidebarKeepsHistoryImageAndLoaderAcrossRepeatedOpenAndDismiss() {
        val image = sendImageToHistory()
        val loader = checkNotNull(host().historyLoader)
        val draftLoader = host().draftLoader
        repeat(2) {
            val media = checkNotNull(host().mediaPreviews)
            ui.onNode(hasContentDescription("打开侧边栏") and hasClickAction()).performClick()
            ui.waitForIdle()
            assertSame(loader, host().historyLoader)
            assertSame(draftLoader, host().draftLoader)
            assertFalse(media.isOpen())
            assertNull(host().mediaPreviews)
            ui.onNodeWithContentDescription("消息图片 1", useUnmergedTree = true).assertExists()
            ui.onNodeWithTag("message-image-unavailable:1", useUnmergedTree = true).assertDoesNotExist()
            val bitmap = kotlinx.coroutines.runBlocking {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    loader.load(image.expectedOwner, image.reference, 128)
                }
            }
            assertNotNull(bitmap)
            // The loader owns the thumbnail; Compose may still be displaying it.
            var pickerOpened = false
            mainThread { host().requestSelection(host().session.attachments.state.value.draft) { pickerOpened = true } }
            assertFalse(pickerOpened)
            mainThread { activity.onBackPressedDispatcher.onBackPressed() }
            ui.waitForIdle()
            assertSame(loader, host().historyLoader)
            assertTrue(checkNotNull(host().mediaPreviews).isOpen())
            assertNotSame(media, host().mediaPreviews)
        }
        assertEquals(1, calls.get())
        assertEquals(1, documents.opens.get())
    }

    fun testCompressionSheetKeepsHistoryThumbnailWithoutOriginalPreviewLease() {
        assertSheetKeepsHistoryThumbnail(ChatMenuAction.COMPRESS_CONTEXT, "context-management", "context-close")
    }

    fun testHistorySearchKeepsHistoryThumbnailWithoutOriginalPreviewLease() {
        assertSheetKeepsHistoryThumbnail(ChatMenuAction.SEARCH, "search-history-dialog")
    }

    fun testBrowserSheetKeepsHistoryThumbnailWithoutOriginalPreviewLease() {
        assertSheetKeepsHistoryThumbnail(ChatMenuAction.OPEN_BROWSER, "browser-visual-page", "browser-visual-back")
    }

    private fun assertSheetKeepsHistoryThumbnail(action: ChatMenuAction, sheetTag: String, closeTag: String? = null) {
        sendImageToHistory()
        val loader = checkNotNull(host().historyLoader)
        val draftLoader = host().draftLoader
        val image = ui.onNodeWithContentDescription("消息图片 1", useUnmergedTree = true)
        val imageNode = image.fetchSemanticsNode().id
        dismissIme()
        repeat(2) { attempt ->
            val originals = checkNotNull(host().mediaPreviews)
            ui.onNodeWithContentDescription("更多").assertIsDisplayed().performClick()
            val entry = "chat-menu:${action.name}"
            awaitUniqueTag(entry)
            node(entry).scrollToVisible().assertIsEnabled().performClick()
            awaitUniqueTag(sheetTag)
            ui.waitForIdle()
            assertSame(loader, host().historyLoader)
            assertSame(draftLoader, host().draftLoader)
            assertFalse(originals.isOpen())
            assertNull(host().mediaPreviews)
            assertEquals(imageNode, image.fetchSemanticsNode().id)
            ui.onNodeWithTag("message-image-unavailable:1", useUnmergedTree = true).assertDoesNotExist()
            if (attempt == 0 && closeTag != null) node(closeTag).performClick()
            else mainThread { activity.onBackPressedDispatcher.onBackPressed() }
            node(sheetTag).assertDoesNotExist()
            assertSame(loader, host().historyLoader)
            assertSame(draftLoader, host().draftLoader)
            assertEquals(imageNode, image.fetchSemanticsNode().id)
            ui.onNodeWithTag("message-image-unavailable:1", useUnmergedTree = true).assertDoesNotExist()
            assertTrue(checkNotNull(host().mediaPreviews).isOpen())
            assertNotSame(originals, host().mediaPreviews)
        }
        assertEquals(1, calls.get())
    }

    fun testRestoredImageAcrossDrawerColdActivityAndSettings() = checkRestoredHistoryImage()

    private fun checkRestoredHistoryImage() {
        val image = sendImageToHistory()
        val other = controller.database.create()
        mainThread { activity.select(other) }
        ui.onNode(hasContentDescription("打开侧边栏") and hasClickAction()).performClick()
        val tag = "drawer-conversation:${image.expectedOwner.conversationId}"
        ui.waitUntil(10_000) { ui.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
        node(tag).performClick()
        fun ready() {
            ui.waitUntil(10_000) {
                // Settings Back can await an outgoing preview frame before it restores chat.
                ui.mainClock.advanceTimeByFrame()
                var restored = false
                controlMain {
                    val current = host()
                    restored = invokeHost(activity, "getRetainedPage") == "chat" &&
                        current.session.owner.conversationId == image.expectedOwner.conversationId && current.historyLoader != null
                }
                restored
            }
            val restoredImage = ui.onNodeWithContentDescription("消息图片 1", useUnmergedTree = true)
            ui.waitUntil(10_000) {
                ui.mainClock.advanceTimeByFrame()
                restoredImage.isDisplayed()
            }
            restoredImage.assertIsDisplayed()
        }
        ready()
        controlMain {
            if (invokeHost(activity, "getSidebarVisible") == true) activity.onBackPressedDispatcher.onBackPressed()
        }
        awaitControl("reselected history chat remains visible with drawer closed") {
            invokeHost(activity, "getRetainedPage") == "chat" && invokeHost(activity, "getSidebarVisible") == false
        }
        val previousAutoAdvance = ui.mainClock.autoAdvance
        try {
            ui.mainClock.autoAdvance = false
            finishHost(waitForVisualIdle = false)
            activity = startMain(waitForVisualIdle = false)
            ready()
            val sidebar = ui.onNode(hasContentDescription("打开侧边栏") and hasClickAction())
            ui.waitUntil(10_000) {
                ui.mainClock.advanceTimeByFrame()
                ui.onAllNodes(hasContentDescription("打开侧边栏") and hasClickAction())
                    .fetchSemanticsNodes(atLeastOneRootRequired = false).size == 1
            }
            sidebar.assertIsDisplayed().performClick()
            val drawerSettings = ui.onNodeWithTag("drawer-dock-settings")
            var previousBounds: androidx.compose.ui.geometry.Rect? = null
            var stableFrames = 0
            ui.waitUntil(10_000) {
                ui.mainClock.advanceTimeByFrame()
                if (!drawerSettings.isDisplayed()) {
                    previousBounds = null
                    stableFrames = 0
                    false
                } else {
                    val bounds = drawerSettings.fetchSemanticsNode().boundsInRoot
                    stableFrames = if (bounds == previousBounds) stableFrames + 1 else 0
                    previousBounds = bounds
                    stableFrames >= 2
                }
            }
            awaitNodeTouchReady(drawerSettings)
            drawerSettings.assertIsDisplayed().performClick()
            awaitControl("settings route revoked the history loader") {
                invokeHost(activity, "getRetainedPage") == "settings" && host().historyLoader == null
            }
            val settings = ui.onNodeWithTag("page:设置")
            ui.waitUntil(10_000) {
                ui.mainClock.advanceTimeByFrame()
                settings.isDisplayed()
            }
            settings.assertIsDisplayed()
            assertNull(host().historyLoader)
            controlMain { activity.onBackPressedDispatcher.onBackPressed() }
            ready()
            assertEquals(1, calls.get())
            assertEquals(1, documents.opens.get())
        } finally {
            try {
                finishHost(waitForVisualIdle = false)
            } finally {
                ui.mainClock.autoAdvance = previousAutoAdvance
            }
        }
    }

    fun testRealPageExitRevokesThumbnailRetainedWhileSidebarWasOpen() {
        val image = sendImageToHistory()
        val loader = checkNotNull(host().historyLoader)
        ui.onNode(hasContentDescription("打开侧边栏") and hasClickAction()).performClick()
        ui.waitForIdle()
        assertSame(loader, host().historyLoader)
        node("drawer-dock-settings").performClick()
        ui.waitForIdle()
        assertNull(host().historyLoader)
        assertNull(host().mediaPreviews)
        try {
            kotlinx.coroutines.runBlocking {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    loader.load(image.expectedOwner, image.reference, 128)
                }
            }
            fail("A retained thumbnail loader must be revoked on real page exit")
        } catch (_: kotlinx.coroutines.CancellationException) {
            // Revoked reads remain cancellation, not a persisted unavailable image.
        }
        mainThread { activity.onBackPressedDispatcher.onBackPressed() }
        ui.waitUntil(10_000) {
            ui.mainClock.advanceTimeByFrame()
            ui.runOnIdle { host().historyLoader != null }
        }
        assertNotNull(host().historyLoader)
        assertNotSame(loader, host().historyLoader)
    }

    fun testSwitchDuringImportCancelsOriginalOwnerAndCannotPopulateNewDraft() {
        documents.entered = CountDownLatch(1); documents.release = CountDownLatch(1)
        setDraft("旧草稿")
        pick(1)
        assertTrue(documents.entered!!.await(10, TimeUnit.SECONDS))
        val oldOwner = host().session.owner
        val conversation = controller.database.create()
        mainThread { activity.select(conversation) }
        setDraft("新草稿")
        documents.release!!.countDown()
        ui.waitUntil(10_000) { controller.imageAttachments.store.list(oldOwner).isEmpty() }
        assertTrue(host().session.attachments.state.value.items.isEmpty())
        assertDraft("新草稿"); assertEquals(0, calls.get())
    }

    fun testUnknownReceiptRetainsExactDraftAndDisablesResend() {
        setDraft("不能重发")
        pick(1); waitImages(1); setImageCapability()
        val owner = host().session.owner
        val before = host().session.attachments.state.value.ready.map { it.attachment }
        controller.database.writableDatabase.execSQL("CREATE TRIGGER fail_image_host BEFORE INSERT ON messages WHEN NEW.role='assistant' BEGIN SELECT RAISE(IGNORE); END")
        node("chat-send").performClick()
        ui.waitUntil(10_000) { host().session.uncertain }
        assertDraft("不能重发")
        assertEquals(before, host().session.attachments.state.value.ready.map { it.attachment })
        assertEquals(before, controller.imageAttachments.store.list(owner))
        assertEquals(0, calls.get())
        node("chat-send").assertIsNotEnabled()
        mainThread { retainedControls(activity).onSend("不能重发") }
        assertEquals(0, calls.get())
        val revision = host().session.attachments.state.value.draft.revision
        val other = controller.database.create()
        mainThread { activity.select(other); activity.select(null) }
        assertEquals(owner, host().session.owner)
        assertEquals(revision, host().session.attachments.state.value.draft.revision)
        assertTrue(host().session.uncertain)
        assertEquals(before, host().session.attachments.state.value.ready.map { it.attachment })
        activity = recreateActivity(activity)
        assertEquals(owner, host().session.owner)
        assertTrue(host().session.uncertain)
        node("chat-send").assertIsNotEnabled()
        mainThread { retainedControls(activity).onSend("不能重发") }
        assertEquals(0, calls.get())
        controller.database.writableDatabase.execSQL("DROP TRIGGER fail_image_host")
    }

    fun testChangedExactModelDoesNotReusePreviousModelCatalogCapability() {
        setDraft("保留")
        pick(1); waitImages(1); setImageCapability(false)
        val previousModel = settings.load().model
        settings.save(settings.load().copy(model = "different-exact-model"))
        val replacement = checkNotNull(controller.providers.selectedConversationModel())
        assertTrue(controller.database.bindModel(null, controller.database.modelBinding(null), replacement))
        assertEquals(false, settings.modelCatalog.readRegisteredModel(previousModel)?.settings?.visionOverride)
        val selected = controller.freezeConversationProvider(null).settings
        assertEquals("different-exact-model", selected.model)
        assertNull(selected.visionOverride)
        assertEquals(true, selected.requestSnapshot().imageInputSupported)
        node("chat-send").performClick()
        awaitControl("new exact model accepts one image request") { calls.get() == 1 && controller.active == null }
        ui.waitUntil(10_000) { !host().sending && host().session.attachments.state.value.items.isEmpty() }
        assertDraft("")
        assertEquals(1, calls.get())
    }

    fun testRecreationRestoresSameUnsentOwnerAndReferencesWithoutSending() {
        pick(1); waitImages(1)
        val oldOwner: ImageAttachmentOwner = host().session.owner
        val images = host().session.attachments.state.value.ready.map { it.attachment }
        activity = recreateActivity(activity)
        assertEquals(oldOwner, host().session.owner)
        assertEquals(images, host().session.attachments.state.value.ready.map { it.attachment })
        assertEquals(images, controller.imageAttachments.store.list(oldOwner))
        assertEquals(0, calls.get())
    }

    /** Holds only Controller -> main notifications/receipts, never the DB transaction itself. */
    private class ReceiptQueue : android.os.Handler(android.os.Looper.getMainLooper()) {
        private val queued = mutableListOf<android.os.Message>()
        private var hold = true
        override fun sendMessageAtTime(message: android.os.Message, uptimeMillis: Long): Boolean = synchronized(queued) {
            if (!hold) return super.sendMessageAtTime(message, uptimeMillis)
            queued += android.os.Message.obtain(message)
            true
        }
        fun discard() = synchronized(queued) { queued.clear(); hold = false }
        fun release() = synchronized(queued) {
            hold = false
            for (message in queued) super.sendMessageAtTime(message, android.os.SystemClock.uptimeMillis())
            queued.clear()
        }
    }

    fun testLostReceiptNewControllerAndHostRecoverWithoutRepostOrClearingNewDraft() =
        lostReceiptRecoveryPreservesNewEditor(injectDisabledSelection = false)

    fun testLostReceiptRecoveryRejectsDisabledSelectionCallbackAndReopensEditor() =
        lostReceiptRecoveryPreservesNewEditor(injectDisabledSelection = true)

    private fun lostReceiptRecoveryPreservesNewEditor(injectDisabledSelection: Boolean) {
        setDraft("原进程正文")
        pick(2); waitImages(2); setImageCapability()
        val oldHost = host()
        val owner = oldHost.session.owner
        val ordered = oldHost.session.attachments.state.value.ready.map { it.attachment.id }
        val queue = ReceiptQueue()
        val handlerField = ChatController::class.java.getDeclaredField("imageReceiptHandler").apply { isAccessible = true }
        val oldController = controller
        val originalHandler = handlerField.get(oldController)
        handlerField.set(oldController, queue)
        try {
            node("chat-send").performClick()
            val conversationId = ConversationId(owner.conversationId)
            ui.waitUntil(10_000) { oldController.database.messages(conversationId).size == 2 && calls.get() == 1 && oldController.active == null }
            val originalIdentity = checkNotNull(oldHost.session.frozen).identity
            val rows = oldController.database.messages(conversationId)
            finishHost()
            instrumentation.waitForIdleSync()
            oldController.close()
            queue.discard() // The old callback is lost, not delivered to the replacement host.
            handlerField.set(oldController, originalHandler)
            controller = ChatController(app, ConversationDatabase(app), settings,
                app.getSharedPreferences("conversation-ui", 0),
                { error("read-only recovery cannot create text models") },
                { error("read-only recovery cannot create image models") },
                providerBalanceHost = { fixtureBalanceHost })
            awaitControl("replacement controller ready") { controller.ready }
            mainThread { (instrumentation.targetContext.applicationContext as ChatApplication).controller = controller }
            activity = startMain()
            assertTrue(host() !== oldHost)
            assertEquals(owner, host().session.owner)
            assertEquals(originalIdentity, checkNotNull(host().session.frozen).identity)
            controlMain { assertTrue(host().fenced) }
            setDraft("原进程正文")
            assertTrue(host().session.editorReplaced)
            assertTrue(ImageHostDraftStore(controller.preferences).read().single { it.owner == owner }.editorReplaced)
            val firstRebuiltHost = host()
            finishHost()
            controller.close()
            controller = ChatController(app, ConversationDatabase(app), settings,
                app.getSharedPreferences("conversation-ui", 0),
                { error("second recovery cannot create text models") },
                { error("second recovery cannot create image models") },
                providerBalanceHost = { fixtureBalanceHost })
            awaitControl("second replacement controller ready") { controller.ready }
            mainThread { (instrumentation.targetContext.applicationContext as ChatApplication).controller = controller }
            activity = startMain()
            assertTrue(host() !== firstRebuiltHost)
            assertTrue(host().session.editorReplaced) // persisted across TWO real Controller/Host rebuilds
            assertTrue(ImageHostDraftStore(controller.preferences).read().single { it.owner == owner }.editorReplaced)
            val frozenRevision = checkNotNull(host().session.frozen).revision
            // Force the documented collision; do not merely assume Activity counters happen to match.
            val revisionField = MainActivity::class.java.getDeclaredField("draftRevision").apply { isAccessible = true }
            mainThread { revisionField.setLong(activity, frozenRevision) }
            assertEquals(frozenRevision, revisionField.getLong(activity))
            assertEquals(frozenRevision, host().session.attachments.state.value.draft.revision)
            assertDraft("原进程正文")
            setSelection(1, 4)
            mainThread { retainedControls(activity).onMenuAction(ChatMenuAction.ATTACH_IMAGE) }
            assertSelection(1, 4)
            if (injectDisabledSelection) {
                val editorBeforeRecovery = retainedControls(activity)
                node("image-host-recover").assertIsEnabled()
                    .performSemanticsAction(SemanticsActions.OnClick) { click ->
                        assertTrue(click())
                        assertTrue(host().sending)
                        editorBeforeRecovery.onSelectionChange(4, 4)
                    }
            } else node("image-host-recover").assertIsEnabled().performClick()
            awaitControl("image recovery clears the send fence") { !host().sending && !host().fenced }
            assertDraft("原进程正文")
            assertSelection(1, 4)
            if (injectDisabledSelection) setSelection(4, 1)
            assertEquals("原进程正文", controller.database.draft())
            assertNull(controller.preferences.getString("selected", null))
            assertTrue(host().session.attachments.state.value.items.isEmpty())
            assertEquals(rows, controller.database.messages(conversationId))
            val user = rows.single { it.second.role == Message.USER_ROLE }.second
            assertEquals(originalIdentity.userId, user.id)
            assertEquals(ordered, user.blocks.filterIsInstance<MessageBlock.Image>().map { it.reference.id })
            assertEquals(1, calls.get()); assertEquals(2, documents.opens.get())
        } finally {
            queue.discard()
            handlerField.set(oldController, originalHandler)
        }
    }

    fun testExistingConversationLostReceiptRecoveryThenUneditedPureImageUsesDurableNextOwner() {
        val conversation = controller.database.create("default")
        mainThread { activity.select(conversation) }
        setDraft("已有会话中已接受的正文")
        pick(1); waitImages(1); setImageCapability()
        val oldHost = host()
        val oldOwner = oldHost.session.owner
        val queue = ReceiptQueue()
        val handlerField = ChatController::class.java.getDeclaredField("imageReceiptHandler").apply { isAccessible = true }
        val oldController = controller
        val originalHandler = handlerField.get(oldController)
        handlerField.set(oldController, queue)
        val previousAutoAdvance = ui.mainClock.autoAdvance
        try {
            node("chat-send").performClick()
            ui.waitUntil(10_000) {
                oldController.database.messages(conversation.id).size == 2 && calls.get() == 1 && oldController.active == null
            }
            val frozen = checkNotNull(oldHost.session.frozen)
            val originalRows = oldController.database.messages(conversation.id)
            assertEquals("", oldController.database.conversations().single().draft)
            finishHost()
            oldController.close()
            queue.discard()
            handlerField.set(oldController, originalHandler)
            val recoveryFactories = AtomicInteger()
            beforeFactory = { recoveryFactories.incrementAndGet(); error("recovery must not prepare or create models") }
            controller = ChatController(app, ConversationDatabase(app), settings,
                app.getSharedPreferences("conversation-ui", 0),
                { error("image-only fixture") }, { beforeFactory(); model },
                providerBalanceHost = { fixtureBalanceHost })
            awaitControl("existing conversation replacement ready") { controller.ready }
            mainThread { (instrumentation.targetContext.applicationContext as ChatApplication).controller = controller }
            ui.mainClock.autoAdvance = false
            activity = startMain(waitForVisualIdle = false)
            awaitControl("replacement restored the exact recoverable image attempt") {
                val restored = host()
                restored !== oldHost && restored.session.owner == oldOwner &&
                    restored.session.frozen == frozen && restored.canRecover
            }
            ui.waitUntil(10_000) {
                ui.mainClock.advanceTimeByFrame()
                ui.onAllNodes(hasTestTag("image-host-recover") and isEnabled())
                    .fetchSemanticsNodes(atLeastOneRootRequired = false).size == 1
            }
            assertTrue(host() !== oldHost)
            assertEquals(conversation.id.value, controller.preferences.getString("selected", null))
            assertEquals(oldOwner, host().session.owner)
            assertEquals(frozen, host().session.frozen)
            assertDraft("") // SQLite accepted the text before its callback was lost.
            val revisionField = MainActivity::class.java.getDeclaredField("draftRevision").apply { isAccessible = true }
            assertEquals(frozen.revision, revisionField.getLong(activity))
            node("image-host-recover").assertIsDisplayed().assertIsEnabled().performClick()
            awaitControl("recovery clears the image send fence") { !host().sending && !host().fenced }
            ui.mainClock.advanceTimeByFrame()
            assertDraft("")
            assertEquals(frozen.revision, revisionField.getLong(activity)) // Main did NOT clear/increment it.
            assertEquals(conversation.id.value, controller.preferences.getString("selected", null))
            assertEquals(originalRows, controller.database.messages(conversation.id))
            assertEquals(1, calls.get()); assertEquals(0, recoveryFactories.get())
            val successor = host().session.owner
            assertEquals(oldOwner.conversationId, successor.conversationId)
            assertFalse(oldOwner.draftId == successor.draftId)
            assertEquals(1L, host().session.generation)
            val saved = ImageHostDraftStore(controller.preferences).read().single { it.conversation == conversation.id.value }
            assertEquals(successor, saved.owner); assertEquals(1L, saved.generation)
            assertFalse(saved.retired)

            // Another real process-boundary equivalent proves that the successor is durable,
            // not an Activity-only workaround. Do not edit the empty text before sending.
            finishHost(waitForVisualIdle = false)
            ui.mainClock.autoAdvance = previousAutoAdvance
            controller.close()
            beforeFactory = {}
            controller = ChatController(app, ConversationDatabase(app), settings,
                app.getSharedPreferences("conversation-ui", 0),
                { error("image-only fixture") }, { beforeFactory(); model },
                providerBalanceHost = { fixtureBalanceHost })
            awaitControl("successor controller ready") { controller.ready }
            controlMain { (instrumentation.targetContext.applicationContext as ChatApplication).controller = controller }
            ui.mainClock.autoAdvance = false
            activity = startMain(waitForVisualIdle = false)
            awaitControl("cold Activity restored the durable successor without an image-send fence") {
                host().session.owner == successor && !host().fenced
            }
            ui.waitUntil(10_000) {
                ui.mainClock.advanceTimeByFrame()
                ui.onAllNodesWithTag("chat-draft")
                    .fetchSemanticsNodes(atLeastOneRootRequired = false).size == 1
            }
            assertDraft("")
            assertEquals(successor, host().session.owner)
            assertEquals(frozen.revision, revisionField.getLong(activity))
            pick(1); waitImages(1); setImageCapability()
            val newImage = host().session.attachments.state.value.ready.single().attachment
            ui.waitUntil(10_000) {
                ui.mainClock.advanceTimeByFrame()
                ui.onAllNodes(hasTestTag("chat-send") and isEnabled())
                    .fetchSemanticsNodes(atLeastOneRootRequired = false).size == 1
            }
            node("chat-send").performClick()
            ui.waitUntil(10_000) {
                ui.mainClock.advanceTimeByFrame()
                !host().sending && controller.active == null && calls.get() == 2
            }
            ui.mainClock.advanceTimeByFrame()
            controlMain { assertFalse(host().fenced) }
            assertDraft("")
            val rows = controller.database.messages(conversation.id)
            assertEquals(4, rows.size)
            assertEquals(originalRows, rows.take(2))
            val users = rows.map { it.second }.filter { it.role == Message.USER_ROLE }
            assertEquals(2, users.size)
            assertEquals(frozen.identity.userId, users.first().id)
            assertFalse(frozen.identity.userId == users.last().id)
            assertTrue(users.last().blocks.single() is MessageBlock.Image)
            assertEquals(newImage.id, (users.last().blocks.single() as MessageBlock.Image).reference.id)
            assertEquals(2, documents.opens.get())
            assertEquals(2L, host().session.generation)
            assertEquals(conversation.id.value, controller.preferences.getString("selected", null))
        } finally {
            ui.mainClock.autoAdvance = previousAutoAdvance
            queue.discard()
            handlerField.set(oldController, originalHandler)
        }
    }

    fun testNewChatCommitThenRecreationBeforeReceiptDoesNotReuseAcceptedOwner() {
        assertNull(controller.preferences.getString("selected", null))
        assertTrue(controller.database.conversations().isEmpty())
        setDraft("新会话的非空正文")
        pick(1); waitImages(1); setImageCapability()
        val acceptedOwner = host().session.owner
        val acceptedImages = host().session.attachments.state.value.ready.map { it.attachment }
        val conversationId = ConversationId(acceptedOwner.conversationId)
        val queue = ReceiptQueue()
        val handlerField = ChatController::class.java.getDeclaredField("imageReceiptHandler").apply { isAccessible = true }
        val originalHandler = handlerField.get(controller)
        handlerField.set(controller, queue)
        try {
            node("chat-send").performClick()
            // The real transaction, including clearing the global draft, precedes recreation.
            ui.waitUntil(10_000) { controller.database.messages(conversationId).size == 2 }
            assertEquals("", controller.database.draft())
            assertTrue(host().sending)
            assertNull(controller.preferences.getString("selected", null))
            val savedUser = assertSubmittedDraftStillOwned("新会话的非空正文")
            node("chat-turn:${savedUser.value}").assertDoesNotExist()
            activity = recreateActivity(activity)
            assertTrue(host().sending)
            assertEquals(acceptedOwner, host().session.owner)
            assertDraft("")
            assertNull(controller.preferences.getString("selected", null))

            mainThread { queue.release() }
            ui.waitUntil(10_000) { !host().sending && controller.active == null && calls.get() == 1 }
            // A stale nonempty-text receipt must not navigate the recreated empty editor.
            assertNull(controller.preferences.getString("selected", null))
            assertDraft("")
            assertTrue(host().session.attachments.state.value.items.isEmpty())
            controlMain { assertFalse(host().fenced) }
            val newOwner = host().session.owner
            assertFalse(acceptedOwner.conversationId == newOwner.conversationId)
            assertFalse(acceptedOwner.draftId == newOwner.draftId)
            ui.waitUntil(10_000) { controller.imageAttachments.store.list(acceptedOwner).isEmpty() }

            // This is a new user send, not a retry of the already committed request.
            setDraft("后续新会话正文")
            pick(1); waitImages(1); setImageCapability()
            assertEquals(newOwner, host().session.owner)
            val newImages = host().session.attachments.state.value.ready.map { it.attachment }
            assertTrue(newImages.all { it.owner == newOwner })
            node("chat-send").performClick()
            ui.waitUntil(10_000) { !host().sending && controller.active == null && calls.get() == 2 }
            controlMain { assertFalse(host().fenced) }
            assertDraft("")
            assertTrue(host().session.attachments.state.value.items.isEmpty())
            assertEquals(2, controller.database.conversations().size)
            val firstUser = controller.database.messages(conversationId).single { it.second.role == Message.USER_ROLE }.second
            val secondUser = controller.database.messages(ConversationId(newOwner.conversationId))
                .single { it.second.role == Message.USER_ROLE }.second
            assertEquals("新会话的非空正文", (firstUser.blocks.first() as MessageBlock.Text).text)
            assertEquals("后续新会话正文", (secondUser.blocks.first() as MessageBlock.Text).text)
            assertEquals(acceptedImages.map { it.id }, firstUser.blocks.filterIsInstance<MessageBlock.Image>().map { it.reference.id })
            assertEquals(newImages.map { it.id }, secondUser.blocks.filterIsInstance<MessageBlock.Image>().map { it.reference.id })
            assertFalse(firstUser.id == secondUser.id)
            assertEquals(newOwner.conversationId, controller.preferences.getString("selected", null))
        } finally {
            queue.release()
            handlerField.set(controller, originalHandler)
        }
    }

    fun testCancellationLosesToCommitThenReceiptSettlesReselectedEditorBeforeGateOpens() = SnapshotWriteTraceProbe.around {
        val conversation = controller.database.create("default")
        mainThread { activity.select(conversation) }
        setDraft("仅发送一次")
        pick(1); waitImages(1); setImageCapability()
        val queue = ReceiptQueue()
        val handlerField = ChatController::class.java.getDeclaredField("imageReceiptHandler").apply { isAccessible = true }
        val originalHandler = handlerField.get(controller)
        handlerField.set(controller, queue)
        try {
            node("chat-send").performClick()
            ui.waitUntil(10_000) { controller.database.messages(conversation.id).size == 2 }
            assertTrue(host().sending)
            node("image-host-cancel").assertDoesNotExist()
            mainThread { assertEquals(false, host().cancelPreparation(host().session, checkNotNull(host().session.attempt))) }
            assertTrue(host().sending) // No fabricated Rejected/Cancelled receipt after the gate.
            assertFalse(checkNotNull(host().session.attempt).cancelled)
            val savedUser = assertSubmittedDraftStillOwned("仅发送一次")
            val savedText = ui.onNode(hasAnyAncestor(hasTestTag("chat-turn:${savedUser.value}")) and
                hasText("仅发送一次"), useUnmergedTree = true)
            ui.waitUntil(5_000) { savedText.isDisplayed() }
            val other = controller.database.create()
            val pendingAttempt = checkNotNull(host().session.attempt)
            val pendingOwner = host().session.owner
            val selectionReady = MainActivity::class.java.getDeclaredField("selectionReady").apply { isAccessible = true }
            val selected = MainActivity::class.java.getDeclaredField("selected").apply { isAccessible = true }
            controlMain {
                // Leaving cancels the handle, but DB beginCommit has already won.
                activity.select(other)
                activity.select(conversation)
            }
            awaitControl("reselected editor still holds the committed attempt pending receipt") {
                host().session.owner.conversationId == conversation.id.value &&
                    host().session.attempt === pendingAttempt && host().sending
            }
            assertTrue(host().sending)
            activity = recreateActivity(activity, waitForVisualIdle = false)
            awaitControl("recreated selected editor owns the same still-pending committed attempt") {
                selectionReady.getBoolean(activity) && (selected.get(activity) as? Conversation)?.id == conversation.id &&
                    invokeHost(activity, "getRetainedPage") == "chat" && invokeHost(activity, "getSidebarVisible") == false &&
                    host().session.owner == pendingOwner && host().session.attempt === pendingAttempt && host().sending
            }
            controlMain { queue.release() }
            awaitControl("the committed receipt settles the recreated editor") {
                !host().sending && !host().fenced && host().session.owner.conversationId == conversation.id.value &&
                    host().session.owner != pendingOwner
            }
            assertDraft("")
            assertEquals("", controller.database.conversations().single { it.id == conversation.id }.draft)
            assertEquals(1, controller.database.messages(conversation.id).count { it.second.role == Message.USER_ROLE })
            assertTrue(host().session.attachments.state.value.items.isEmpty())
            setDraft("结算后的新草稿")
            assertDraft("结算后的新草稿")
        } finally {
            queue.release()
            handlerField.set(controller, originalHandler)
        }
    }
    fun testQueuedImageStaysOutOfChatUntilRequestBoundary() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        answer = { sink ->
            entered.countDown()
            check(release.await(45, TimeUnit.SECONDS))
            sink(ModelEvent.TextFinal("answer", "completed"))
        }
        setImageCapability()
        pick(1); waitImages(1)
        mainThread { retainedControls(activity).onSend("") }
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            awaitControl("initial image is accepted while the request is held") { !host().sending && controller.active != null }
            ui.waitForIdle()
            val owner = checkNotNull(controller.active)
            pick(1); waitImages(1)
            val caption = "这张图片仍在排队"
            setDraft(caption)
            mainThread { assertTrue(retainedControls(activity).onSupplement(caption)) }
            awaitControl("the image is durably queued and its editor has settled") {
                controller.queuedSupplements(owner.conversationId).size == 1 && controller.supplementDraft.pending == null
            }
            val queued = controller.queuedSupplements(owner.conversationId).single().message
            node("queued-messages-open").assertIsDisplayed()
            node("chat-send-preview").assertDoesNotExist()
            ui.onNodeWithText(caption, useUnmergedTree = true).assertDoesNotExist()
            assertEquals(0, controller.database.messages(owner.conversationId).count { it.second.id == queued.id })
            assertEquals(1, calls.get())
            mainThread { retainedControls(activity).onCancelQueuedSupplement(queued.id.value) }
            awaitControl("cancellation removes only the queued image") { controller.queuedSupplements(owner.conversationId).isEmpty() }
        } finally { release.countDown() }
    }

    fun testStreamingAllowsNextImageDraftWithoutSendingOrLosingIt() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        answer = { sink ->
            sink(ModelEvent.TextDelta("answer", "正在输出"))
            entered.countDown()
            check(release.await(45, TimeUnit.SECONDS))
            sink(ModelEvent.TextFinal("answer", "正在输出，完成"))
        }
        setImageCapability()
        pick(1); waitImages(1)
        mainThread { retainedControls(activity).onSend("") }
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            awaitControl("first image receipt settled while model remains running") { !host().sending && controller.active != null }
            pick(1); waitImages(1)
            val next = host().session.attachments.state.value.ready.single().attachment
            assertEquals(1, calls.get())
            assertNotNull(controller.active)
            mainThread { retainedControls(activity).onSend("") }
            assertEquals(1, calls.get())
            assertEquals(next, host().session.attachments.state.value.ready.single().attachment)
            release.countDown()
            awaitControl("original model completes without consuming next attachment") { controller.active == null }
            assertEquals(1, calls.get())
            assertEquals(next, host().session.attachments.state.value.ready.single().attachment)
            assertDraft("")
            assertEquals(2, controller.database.messages(controller.database.conversations().single().id).size)
        } finally { release.countDown() }
    }

}
