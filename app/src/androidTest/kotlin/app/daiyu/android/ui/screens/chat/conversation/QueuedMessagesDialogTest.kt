package app.daiyu.android.ui.screens.chat.conversation

import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.*
import app.daiyu.android.WiredActivityTestCase
import app.daiyu.android.RunControlFixture
import app.daiyu.android.encodeOfflineBackupMp4
import app.daiyu.android.queuedSource
import app.daiyu.android.domain.MessageBlock
import app.daiyu.android.domain.MessageId
import app.daiyu.android.media.ImageAttachmentOwner
import app.daiyu.android.media.video.VideoAttachmentOwner
import app.daiyu.android.storage.ModelSettings
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.data.model.AppearanceThemeMode
import app.daiyu.android.ui.app.AgentAppTheme

class QueuedMessagesDialogTest : WiredActivityTestCase() {
    internal override fun createFixture() = RunControlFixture(instrumentation.targetContext,
        acceptFixtureImages = true,
        initialSettings = ModelSettings("https://example.invalid", "run-control", "synthetic-key", false,
            visionOverride = true))

    fun testPencilRestoresOriginalsAndReferencesThenResendsOnlyTheEditedCopy() {
        val model = fixture.session(holdSeconds = 120)
        val controller = fixture.controller
        val conversation = checkNotNull(controller.send(null, "初始请求"))
        try {
            assertTrue(model.entered.await(10, TimeUnit.SECONDS))
            mainThread { activity.select(conversation) }
            val owner = checkNotNull(controller.activeFor(conversation.id))
            val png = java.io.ByteArrayOutputStream()
            val bitmap = android.graphics.Bitmap.createBitmap(8, 8, android.graphics.Bitmap.Config.ARGB_8888)
            try { check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, png)) }
            finally { bitmap.recycle() }
            val image = controller.imageAttachments.store.import(ImageAttachmentOwner(conversation.id.value, "seed"),
                png.toByteArray().inputStream())
            val file = java.io.File(fixture.application.filesDir, "queued.mp4")
            encodeOfflineBackupMp4(file)
            val video = controller.videoAttachments.store.import(VideoAttachmentOwner(conversation.id.value, "seed"),
                file.inputStream())
            val refs = "文件引用（未读取）：/workspace/a.txt\n目录引用（未读取）：/workspace/src"
            val id = MessageId("queued-edit")
            val receipt = CountDownLatch(1)
            mainThread {
                assertTrue(controller.queueSupplement(owner, id, "原文\n$refs", listOf(image), listOf(video)) {
                    if (it) receipt.countDown()
                })
            }
            assertTrue(receipt.await(10, TimeUnit.SECONDS))
            controller.imageAttachments.store.remove(image.owner, image)
            controller.videoAttachments.store.remove(video.owner, video)
            fun rows() = controller.queuedSupplements(conversation.id)
            mainThread { retainedControls(activity).onTextChange("已有草稿") }
            node("queued-messages-open").performClick()
            node("queued-message-edit:${id.value}").assertIsEnabled().performClick()
            node("queued-messages-done").performClick()
            assertDraft("已有草稿")
            assertEquals(id, rows().single().message.id)
            mainThread { retainedControls(activity).onTextChange("") }
            node("queued-messages-open").performClick()
            node("queued-message-edit:${id.value}").performClick()
            // The copy resumes on the Compose test dispatcher. Pump its frames while waiting.
            ui.waitUntil(15_000) { rows().isEmpty() }
            node("queued-messages-list").assertDoesNotExist()
            assertDraft("原文")
            node("chat-reference:0").assertExists()
            node("chat-reference:1").assertExists()
            assertEquals("原文\n$refs", fixture.database.conversations().single { it.id == conversation.id }.draft)
            setDraft("改后")
            node("chat-send").assertIsEnabled().performClick()
            ui.waitUntil(15_000) { rows().size == 1 && controller.supplementDraft.pending == null }
            val edited = rows().single().message
            assertTrue(edited.id != id)
            assertEquals("改后\n$refs", edited.queuedSource())
            assertEquals(image.sha256, edited.blocks.filterIsInstance<MessageBlock.Image>().single().reference.sha256)
            assertEquals(video.sha256, edited.blocks.filterIsInstance<MessageBlock.Video>().single().sha256)
            assertEquals(1, fixture.opens.get())
            mainThread { assertTrue(controller.cancelQueuedSupplement(conversation.id, edited.id)) }
        } finally { model.release.countDown() }
    }

    fun testQueueEntryRequiresActualRowsAndRemainsCenteredAcrossComposerPhases() {
        var composer by mutableStateOf(ComposerUi(modelLabel = "a very long selected model label", phase = ComposerPhase.RUNNING,
            supplementAvailable = true, contextFraction = .108f))
        var sends = 0
        val cancelled = mutableListOf<String>()
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                DaiyuChatScreen(ChatScreenState("Queue", composer = composer), ChatScreenActions(
                    onSend = { sends++ }, onSupplement = { sends++; true },
                    onCancelQueuedSupplement = { id ->
                        cancelled += id
                        composer = composer.copy(queuedMessages = composer.queuedMessages.filterNot { it.id == id })
                    }))
            }
        } }
        for (phase in ComposerPhase.entries) {
            mainThread { composer = composer.copy(phase = phase) }
            ui.onNodeWithTag("queued-messages-open").assertDoesNotExist()
        }
        for (phase in ComposerPhase.entries) {
            mainThread { composer = composer.copy(phase = phase, queuedMessages = listOf(QueuedMessageUi("one", "真实追加"))) }
            val header = ui.onNodeWithTag("chat-composer-header").fetchSemanticsNode().boundsInRoot
            val button = ui.onNodeWithTag("queued-messages-open").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val background = ui.onNodeWithTag("queued-messages-open-background", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            val model = ui.onNodeWithTag("chat-model").fetchSemanticsNode().boundsInRoot
            val context = ui.onNodeWithTag("chat-context").fetchSemanticsNode().boundsInRoot
            assertEquals("queue touch slot centered", header.center.x, button.center.x, 1f)
            assertEquals("queue background centered", header.center.x, background.center.x, 1f)
            assertTrue(model.right <= button.left)
            assertTrue(button.right <= context.left)
        }
        ui.onNodeWithTag("queued-messages-open").performClick()
        val list = ui.onNodeWithTag("queued-messages-list")
        val populatedBounds = list.fetchSemanticsNode().boundsInRoot
        val emptyHint = ui.onNodeWithText("暂无排队消息")
        emptyHint.assertDoesNotExist()
        ui.onNodeWithTag("queued-message-cancel:one").performClick()
        ui.onNodeWithTag("queued-message:one").assertDoesNotExist()
        val emptyBounds = list.fetchSemanticsNode().boundsInRoot
        val hintBounds = emptyHint.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertEquals("Clearing the queue must not move or shrink the list area", populatedBounds, emptyBounds)
        assertEquals("Empty hint centered horizontally", emptyBounds.center.x, hintBounds.center.x, 1f)
        assertEquals("Empty hint centered vertically", emptyBounds.center.y, hintBounds.center.y, 1f)
        ui.onNodeWithTag("queued-messages-done").performClick()
        ui.onNodeWithTag("queued-messages-open").assertDoesNotExist()
        assertEquals(listOf("one"), cancelled)
        assertEquals(0, sends)
        assertEquals(0, fixture.opens.get())
    }

    fun testCenteredHeaderActionAnimatesAndDisablesTheOutgoingButton() {
        var rows by mutableStateOf(emptyList<QueuedMessageUi>())
        var editing by mutableStateOf(false)
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                DaiyuChatScreen(ChatScreenState("Queue", composer = ComposerUi(queuedMessages = rows)),
                    ChatScreenActions(editingMessageKey = "edit".takeIf { editing }))
            }
        } }
        val header = ui.onNodeWithTag("chat-composer-header")
        val queue = ui.onNodeWithTag("queued-messages-open")
        val edit = ui.onNodeWithTag("message-edit-cancel")
        fun assertCentered(button: SemanticsNodeInteraction) = assertEquals(
            header.fetchSemanticsNode().boundsInRoot.center.x, button.fetchSemanticsNode().boundsInRoot.center.x, 1f)
        fun composerGeometry() = listOf("chat-composer-surface", "chat-composer-header", "chat-composer-divider").map {
            ui.onNodeWithTag(it).fetchSemanticsNode().boundsInRoot
        }
        queue.assertDoesNotExist()
        edit.assertDoesNotExist()
        val originalGeometry = composerGeometry()
        fun advance(ms: Long) {
            ui.mainClock.advanceTimeBy(ms)
            ui.waitForIdle()
            assertEquals("header actions must not move the input box or divider", originalGeometry, composerGeometry())
        }
        val clock = ui.mainClock
        val automatic = clock.autoAdvance
        clock.autoAdvance = false
        try {
            mainThread { rows = listOf(QueuedMessageUi("one", "追加")) }
            advance(80)
            queue.assertIsEnabled()
            advance(260)
            assertCentered(queue)

            mainThread { editing = true }
            advance(48)
            queue.assertIsNotEnabled()
            advance(300)
            queue.assertDoesNotExist()
            edit.assertIsEnabled()
            assertCentered(edit)

            mainThread { editing = false }
            advance(48)
            edit.assertIsNotEnabled()
            advance(300)
            edit.assertDoesNotExist()
            queue.assertIsEnabled()
            assertCentered(queue)

            mainThread { rows = emptyList() }
            advance(48)
            queue.assertIsNotEnabled()
            advance(260)
            queue.assertDoesNotExist()
        } finally { clock.autoAdvance = automatic }
    }

    fun testHeaderOpensThemedQueueWithMediaAndReferencesAndCancelsOnlyChosenCard() {
        var rows by mutableStateOf(listOf(
            QueuedMessageUi("one", "追加一", listOf("图片 1 · 8 × 8", "视频 1 · 8 × 8 · 1 秒", "文件 · a.txt", "目录 · src")),
            QueuedMessageUi("two", "追加二")))
        val cancelled = mutableListOf<String>()
        var sends = 0
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                DaiyuChatScreen(ChatScreenState("Queue", composer = ComposerUi(phase = ComposerPhase.RUNNING,
                    supplementAvailable = true, queuedMessages = rows)), ChatScreenActions(
                    onSend = { sends++ }, onSupplement = { sends++; true },
                    onCancelQueuedSupplement = { id -> cancelled += id; rows = rows.filterNot { it.id == id } }))
            }
        } }
        ui.onNodeWithTag("queued-messages-open").assertIsDisplayed().performClick()
        ui.onNode(hasText("排队消息") and hasAnyAncestor(hasTestTag("assistant-sheet-heading"))).assertIsDisplayed()
        ui.onNodeWithText("追加一").assertIsDisplayed()
        ui.onNodeWithText("等待请求边界").assertDoesNotExist()
        for (label in listOf("图片 1 · 8 × 8", "视频 1 · 8 × 8 · 1 秒", "文件 · a.txt", "目录 · src"))
            ui.onNodeWithText(label).assertExists()
        ui.onNodeWithTag("queued-message-cancel:one").performClick()
        ui.onNodeWithTag("queued-message:one").assertDoesNotExist()
        ui.onNodeWithTag("queued-message:two").assertExists()
        assertEquals(listOf("one"), cancelled)
        ui.onNodeWithTag("queued-messages-done").performClick()
        ui.onNodeWithTag("queued-messages-list").assertDoesNotExist()
        ui.onNodeWithTag("queued-messages-open").performClick()
        ui.onNodeWithTag("queued-message:two").assertExists()
        assertEquals(0, sends)
        assertEquals(0, fixture.opens.get())
    }

    fun testQueueCardBackgroundStandsOutFromTheSheetInBothThemes() {
        var dark by mutableStateOf(false)
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(themeMode = if (dark) AppearanceThemeMode.DARK else AppearanceThemeMode.LIGHT,
                blurEnabled = false), applyInterfaceScale = false) {
                QueuedMessagesDialog(listOf(QueuedMessageUi("contrast", "排队内容")), onCancel = {}, onDismiss = {})
            }
        } }
        val sheet = ui.onNodeWithTag("assistant-sheet")
        val card = ui.onNodeWithTag("queued-message:contrast")
        for (isDark in listOf(false, true)) {
            mainThread { dark = isDark }
            val pixels = captureScreenNode(sheet).toPixelMap()
            val sheetBounds = sheet.fetchSemanticsNode().boundsInRoot
            val cardNode = card.fetchSemanticsNode()
            val cardBounds = cardNode.boundsInRoot
            val inset = 6f * cardNode.layoutInfo.density.density
            val x = (cardBounds.center.x - sheetBounds.left).toInt()
            val inside = pixels[x, (cardBounds.bottom - sheetBounds.top - inset).toInt()]
            val outside = pixels[x, (cardBounds.bottom - sheetBounds.top + inset).toInt()]
            val tintDifference = if (isDark) inside.green - outside.green else outside.green - inside.green
            assertTrue("Queued card and sheet blend together in dark=$isDark: $inside vs $outside", tintDifference > .04f)
        }
    }

    fun testMediaOnlyDraftDuringRunUsesAppendInsteadOfPauseAndUnknownReceiptCannotCancel() {
        var appends = 0; var controls = 0; var cancels = 0
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                DaiyuChatScreen(ChatScreenState("Queue", composer = ComposerUi(phase = ComposerPhase.RUNNING,
                    supplementAvailable = true, imageSendAvailable = true,
                    queuedMessages = listOf(QueuedMessageUi("unknown", "保留", status = "接入结果未确认", cancellable = false)))),
                    ChatScreenActions(onSupplement = { assertEquals("", it); appends++; true },
                        onPrimaryTap = { controls++ }, onCancelQueuedSupplement = { cancels++ }))
            }
        } }
        ui.onNodeWithTag("chat-send").assertIsEnabled().performClick()
        assertEquals(1, appends); assertEquals(0, controls)
        ui.onNodeWithTag("queued-messages-open").performClick()
        ui.onNodeWithText("接入结果未确认").assertIsDisplayed()
        ui.onNodeWithTag("queued-message-edit:unknown").assertIsNotEnabled()
        ui.onNodeWithTag("queued-message-cancel:unknown").assertIsNotEnabled()
        assertEquals(0, cancels); assertEquals(0, fixture.opens.get())
    }
}
