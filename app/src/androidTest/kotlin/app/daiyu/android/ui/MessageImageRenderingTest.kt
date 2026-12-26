package app.daiyu.android.ui

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import app.daiyu.android.WiredActivityTestCase
import app.daiyu.android.domain.*
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.media.video.MessageVideoOwner
import app.daiyu.android.media.video.MessageVideoReference
import app.daiyu.android.ui.app.AgentAppTheme
import app.daiyu.android.ui.navigation.LocalPageInputOwned
import app.daiyu.android.ui.screens.chat.conversation.*
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred

class MessageImageRenderingTest : WiredActivityTestCase() {
    private val owner = MessageImageOwner("historical-chat", "historical-user")
    private val reference = MessageImageReference(owner, "00000000-0000-0000-0000-000000000001",
        "image/png", 10, "b".repeat(64), 2, 2)
    private val image = MessageImageUi(owner, reference)
    private val videoOwner = MessageVideoOwner(owner.conversationId, owner.messageId)
    private val videoReference = MessageVideoReference(videoOwner, "00000000-0000-0000-0000-000000000002",
        "video/mp4", 24, "a".repeat(64), 1_000, 32, 24)
    private val video = MessageVideoUi(videoOwner, videoReference)

    private fun show(content: @Composable () -> Unit) {
        mainThread {
            activity.setContent {
                AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    Column(Modifier.verticalScroll(rememberScrollState())) { content() }
                }
            }
        }
        ui.waitForIdle()
    }

    fun testMissingLoaderIsExplicitAndMixedTextToolImageOrderIsPreserved() {
        val content = listOf(
            MessageContentUi.Text("before", "before image"),
            MessageContentUi.Image(image),
            MessageContentUi.Tool(WorkStepUi("call", "tool marker", "tool detail", WorkStepState.OK)),
            MessageContentUi.Text("after", "after tool"),
        )
        show { MessageContent(content, null, markdown = false) }
        ui.onNodeWithTag("message-image-unavailable:1", useUnmergedTree = true).assertTextEquals("图片不可用")
        val positions = listOf(
            ui.onNodeWithText("before image", useUnmergedTree = true),
            ui.onNodeWithTag("message-image:1", useUnmergedTree = true),
            ui.onNodeWithText("tool marker", useUnmergedTree = true),
            ui.onNodeWithText("after tool", useUnmergedTree = true),
        ).map { it.fetchSemanticsNode().boundsInRoot.top }
        assertTrue(positions.zipWithNext().all { (first, next) -> first < next })
        ui.onNodeWithContentDescription("消息图片 1").assertDoesNotExist()
        ui.onNodeWithText(reference.id, substring = true).assertDoesNotExist()
        ui.onNodeWithText(owner.conversationId, substring = true).assertDoesNotExist()
    }

    fun testMissingAssetOrResolverFailureNeverRendersDiagnosticsAsAnImage() {
        assertUnavailableImage(resolverThrows = false)
    }

    fun testResolverExceptionNeverRendersDiagnosticsAsAnImage() {
        assertUnavailableImage(resolverThrows = true)
    }

    private fun assertUnavailableImage(resolverThrows: Boolean) {
        val calls = AtomicInteger()
        val loader = MessageImageLoader { _, _, _ ->
            calls.incrementAndGet()
            if (resolverThrows) error("content://private/path")
            null
        }
        show { MessageImage(image, 1, loader) }
        ui.waitUntil(timeoutMillis = 5_000) {
            ui.onAllNodesWithTag("message-image-unavailable:1", useUnmergedTree = true)
                .fetchSemanticsNodes().size == 1
        }
        assertEquals(1, calls.get())
        ui.onNodeWithTag("message-image-unavailable:1", useUnmergedTree = true).assertTextEquals("图片不可用")
        ui.onNodeWithContentDescription("消息图片 1").assertDoesNotExist()
        ui.onNodeWithText("content://", substring = true).assertDoesNotExist()
        ui.onNodeWithText("private/path", substring = true).assertDoesNotExist()
    }

    fun testInjectedReadOnlyLoaderReceivesHistoricalOwnerAndBoundedPreviewRequest() {
        val requests = CopyOnWriteArrayList<Triple<MessageImageOwner, MessageImageReference, Int>>()
        val bitmap = ImageBitmap(2, 2)
        val loader = MessageImageLoader { expected, ref, maxEdge ->
            requests += Triple(expected, ref, maxEdge)
            bitmap
        }
        show { MessageImage(image, 1, loader) }
        ui.waitUntil(timeoutMillis = 5_000) {
            ui.onAllNodesWithContentDescription("消息图片 1").fetchSemanticsNodes().size == 1
        }
        assertEquals(listOf(Triple(owner, reference, CHAT_INLINE_IMAGE_EDGE)), requests.toList())
        ui.onNodeWithTag("message-image-unavailable:1", useUnmergedTree = true).assertDoesNotExist()
    }
    fun testWarmAcceptedThumbnailStaysReadyWhileFullValidationIsPendingAndFailureRevokesIt() {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val entered = AtomicInteger()
        val thumbnail = ImageBitmap(2, 2)
        val loader = object : MessageImageLoader {
            override fun cached(expectedOwner: MessageImageOwner, ref: MessageImageReference, maxEdge: Int) =
                thumbnail.takeIf { expectedOwner == owner && ref == reference }
            override suspend fun load(expectedOwner: MessageImageOwner, ref: MessageImageReference, maxEdge: Int): ImageBitmap? {
                entered.incrementAndGet()
                gate.await()
                return null
            }
        }
        try {
            show { MessageImage(image, 1, loader) }
            ui.waitUntil(5_000) { entered.get() == 1 }
            ui.onNodeWithContentDescription("消息图片 1").assertExists()
            ui.onNodeWithContentDescription("图片加载中").assertDoesNotExist()
            gate.complete(Unit)
            ui.waitUntil(5_000) {
                ui.onAllNodesWithTag("message-image-unavailable:1", useUnmergedTree = true).fetchSemanticsNodes().size == 1
            }
        } finally { gate.complete(Unit) }
    }

    fun testFirstChatPageCommitsWithoutWaitingForHistoricalThumbnail() {
        val entered = AtomicInteger()
        val ready = CompletableDeferred<ImageBitmap>()
        val loader = MessageImageLoader { _, _, _ -> entered.incrementAndGet(); ready.await() }
        try {
            mainThread {
                activity.setContent {
                    AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                        ChatPageHost(owner.conversationId) { presented, report ->
                            androidx.compose.runtime.SideEffect { report(true) }
                            Column {
                                if (presented) androidx.compose.foundation.text.BasicText("real chat page committed")
                                MessageContent(listOf(MessageContentUi.Image(image)), loader, markdown = false)
                            }
                        }
                    }
                }
            }
            ui.waitUntil(5_000) { entered.get() == 1 }
            ui.onNodeWithText("real chat page committed").assertIsDisplayed()
            ui.onNodeWithContentDescription("消息图片 1").assertDoesNotExist()
            ready.complete(ImageBitmap(2, 2))
            ui.waitUntil(5_000) {
                ui.onAllNodesWithContentDescription("消息图片 1", useUnmergedTree = true).fetchSemanticsNodes().size == 1
            }
            ui.onNodeWithText("real chat page committed").assertIsDisplayed()
        } finally { ready.cancel() }
    }

    fun testHistoryPageAndReaderPositionDoNotWaitForLateImageOrVideo() {
        val imageReady = CompletableDeferred<ImageBitmap>()
        val videoReady = CompletableDeferred<ImageBitmap>()
        val entered = AtomicInteger()
        val loader = object : MessageImageLoader {
            override suspend fun load(expectedOwner: MessageImageOwner, reference: MessageImageReference, maxEdge: Int): ImageBitmap {
                entered.incrementAndGet()
                return imageReady.await()
            }

            override suspend fun loadVideo(expectedOwner: MessageVideoOwner, reference: MessageVideoReference, maxEdge: Int): ImageBitmap {
                entered.incrementAndGet()
                return videoReady.await()
            }
        }
        var selected by mutableStateOf("first")
        val mediaRow = ChatTurnUi.User(owner.messageId, "", content = listOf(MessageContentUi.Image(image), MessageContentUi.Video(video)))
        val rows = List(52) { index ->
            when (index) {
                24 -> mediaRow
                else -> ChatTurnUi.User("near-$index", "history near $index")
            }
        }
        try {
            mainThread {
                activity.setContent {
                    AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                        val page = selected
                        ChatPageHost(page) { _, report ->
                            if (page == "first") {
                                androidx.compose.runtime.SideEffect { report(true) }
                                androidx.compose.foundation.text.BasicText("First conversation")
                            } else {
                                ChatMessageList(rows, ChatScreenActions(), imageLoader = loader,
                                    scrollRequest = ChatScrollRequest(1, messageId = owner.messageId, followBottom = false),
                                    onPresentationReady = report)
                            }
                        }
                    }
                }
            }
            ui.waitUntil(5_000) { ui.onNodeWithText("First conversation").isDisplayed() }
            mainThread { selected = owner.conversationId }
            val imageBox = ui.onNodeWithTag("message-image:1", useUnmergedTree = true)
            val videoBox = ui.onNodeWithTag("message-video:2", useUnmergedTree = true)
            val nextRow = ui.onNodeWithText("history near 25")
            val list = ui.onNodeWithTag("chat-messages")
            ui.waitUntil(5_000) { entered.get() >= 2 && imageBox.isDisplayed() && videoBox.isDisplayed() }
            ui.onNodeWithText("First conversation").assertDoesNotExist()
            val nodes = listOf(imageBox, videoBox, nextRow)
            fun bounds() = nodes.map { it.fetchSemanticsNode().boundsInRoot }
            fun position(): ChatListReadingPosition {
                val measure = list.fetchSemanticsNode().config[ChatListMeasurePosition]
                return ui.runOnUiThread { measure() }
            }
            val before = bounds()
            val reader = position()
            imageReady.complete(ImageBitmap(20, 40))
            ui.waitUntil(5_000) { ui.onNodeWithContentDescription("消息图片 1", useUnmergedTree = true).isDisplayed() }
            assertEquals(before, bounds())
            assertEquals(reader, position())
            videoReady.complete(ImageBitmap(40, 20))
            ui.waitUntil(5_000) { ui.onNodeWithTag("message-video-thumbnail:2", useUnmergedTree = true).isDisplayed() }
            assertEquals(before, bounds())
            assertEquals(reader, position())
        } finally {
            imageReady.cancel()
            videoReady.cancel()
        }
    }

    fun testInputReturnsBeforeLoaderKeepsBothDrawnTilesReadOnly() {
        val second = image.copy(reference = reference.copy(id = "00000000-0000-0000-0000-000000000003"))
        val content = listOf(MessageContentUi.Image(image), MessageContentUi.Image(second))
        fun fixture(base: Int, accent: Int): ImageBitmap {
            val bitmap = android.graphics.Bitmap.createBitmap(96, 128, android.graphics.Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(bitmap)
            canvas.drawColor(base)
            val paint = android.graphics.Paint().apply { color = accent }
            canvas.drawCircle(32f, 30f, 15f, paint)
            canvas.drawRect(10f, 96f, 86f, 116f, paint)
            return bitmap.asImageBitmap()
        }
        val blue = fixture(0xff2859ab.toInt(), 0xffbfe6ff.toInt())
        val orange = fixture(0xffd35725.toInt(), 0xffffe5bc.toInt())
        fun pixels(ref: MessageImageReference) = if (ref == reference) blue else orange
        val reads = AtomicInteger()
        val resume = CompletableDeferred<Unit>()
        var input by mutableStateOf(true)
        var loader by mutableStateOf<MessageImageLoader?>(MessageImageLoader { _, ref, _ ->
            reads.incrementAndGet(); pixels(ref)
        })
        val next = MessageImageLoader { _, ref, _ -> reads.incrementAndGet(); resume.await(); pixels(ref) }
        val frames = (1..2).map { ui.onNodeWithTag("message-image:$it", useUnmergedTree = true) }
        val strip = ui.onNodeWithTag("message-media-group:0", useUnmergedTree = true)
        val output = java.io.File(activity.getExternalFilesDir(null), "visual-diagnostics/thumbnail-return")
        try {
            show {
                CompositionLocalProvider(LocalPageInputOwned provides input) {
                    MessageContent(content, loader, markdown = false)
                }
            }
            ui.waitUntil(5_000) { (1..2).all { ui.onNodeWithContentDescription("消息图片 $it", useUnmergedTree = true).isDisplayed() } }
            val bounds = frames.map { it.fetchSemanticsNode().boundsInRoot }
            fun verify(stage: String, enabled: Boolean) {
                frames.forEachIndexed { i, frame ->
                    ui.onNodeWithTag("message-image-unavailable:${i + 1}", true).assertDoesNotExist()
                    ui.onNodeWithContentDescription("消息图片 ${i + 1}", useUnmergedTree = true).assertIsDisplayed()
                    if (enabled) frame.assertIsEnabled() else frame.assertIsNotEnabled()
                    assertEquals(bounds[i], frame.fetchSemanticsNode().boundsInRoot)
                }
                val shot = strip.captureToImage()
                try {
                    val map = shot.toPixelMap()
                    val left = map[map.width / 4, map.height / 2]
                    val right = map[map.width * 3 / 4, map.height / 2]
                    check(output.isDirectory || output.mkdirs())
                    java.io.File(output, "$stage.png").outputStream().use {
                        check(shot.asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
                    }
                    assertTrue("$stage: first tile lost its pixels", left.blue > left.red + .3f)
                    assertTrue("$stage: second tile lost its pixels", right.red > right.blue + .3f)
                } finally { shot.asAndroidBitmap().recycle() }
            }
            verify("1-ready", true)
            ui.runOnIdle { input = false; loader = null }
            verify("2-covered", false)
            ui.runOnIdle { input = true }
            verify("3-input-only", false)
            assertEquals(2, reads.get())
            ui.runOnIdle { loader = next }
            ui.waitUntil(5_000) { reads.get() == 4 }
            verify("4-validating", false)
            resume.complete(Unit)
            ui.waitUntil(5_000) { ui.onAllNodes(hasTestTag("message-image:1") and isEnabled(), true)
                .fetchSemanticsNodes().size == 1 && ui.onAllNodes(hasTestTag("message-image:2") and isEnabled(), true)
                .fetchSemanticsNodes().size == 1 }
            verify("5-verified", true)
            assertEquals(4, reads.get())
        } finally { resume.cancel() }
    }

    fun testSkippedCoverBridgesOnlyFirstReplacementAndNeverMasksFailure() {
        val signal = MessageImageLoader.ThumbnailCover()
        val first = object : MessageImageLoader {
            override val thumbnailCover = signal
            override suspend fun load(expectedOwner: MessageImageOwner, reference: MessageImageReference, maxEdge: Int) = ImageBitmap(2, 2)
        }
        val pending = CompletableDeferred<ImageBitmap?>()
        val other = CompletableDeferred<ImageBitmap?>()
        var loader by mutableStateOf<MessageImageLoader?>(first)
        val thumbnail = ui.onNodeWithContentDescription("消息图片 1", useUnmergedTree = true)
        val error = ui.onNodeWithTag("message-image-unavailable:1", useUnmergedTree = true)
        val frame = ui.onNodeWithTag("message-image:1", useUnmergedTree = true)
        try {
            show { MessageContent(listOf(MessageContentUi.Image(image)), loader, markdown = false) }
            ui.waitUntil(5_000) { thumbnail.isDisplayed() }
            // An unplaced LazyRow can miss every covered frame, even the null binding.
            ui.runOnIdle { signal.markCovered(); loader = MessageImageLoader { _, _, _ -> pending.await() } }
            thumbnail.assertIsDisplayed(); frame.assertIsNotEnabled(); error.assertDoesNotExist()
            ui.runOnIdle { loader = MessageImageLoader { _, _, _ -> other.await() } }
            thumbnail.assertDoesNotExist()
            other.complete(null)
            ui.waitUntil(5_000) { error.isDisplayed() }
            thumbnail.assertDoesNotExist()
        } finally { pending.cancel(); other.cancel() }
    }

    fun testAssistantMediaReadsReplacementAndRevocationWithoutChangingTheReply() = checkAssistantLease(false)

    fun testIndexedMediaReadsReplacementAndRevocationWithoutChangingTheReply() = checkAssistantLease(true)

    private fun checkAssistantLease(indexed: Boolean) {
        val turn = ChatTurnUi.Assistant("saved", content = listOf(
            MessageContentUi.Image(image), MessageContentUi.Video(video)))
        val actions = ChatScreenActions()
        val reads = CopyOnWriteArrayList<String>()
        fun pixels(id: String, photo: Boolean): ImageBitmap {
            val bitmap = android.graphics.Bitmap.createBitmap(if (photo) 2 else 32, if (photo) 2 else 24,
                android.graphics.Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(if ((id == "first") == photo) 0xff275aae.toInt() else 0xffd45725.toInt())
            return bitmap.asImageBitmap()
        }
        fun capture(phase: String) {
            val dir = java.io.File(activity.getExternalFilesDir(null), "visual-diagnostics/assistant-media")
            check(dir.isDirectory || dir.mkdirs())
            val bitmap = ui.onNodeWithTag("message-media-group:0", useUnmergedTree = true).captureToImage().asAndroidBitmap()
            try { java.io.File(dir, "$phase.png").outputStream().use {
                check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
            } } finally { bitmap.recycle() }
        }
        fun lease(id: String, available: Boolean) = object : MessageImageLoader {
            override suspend fun load(expectedOwner: MessageImageOwner, reference: MessageImageReference,
                maxEdge: Int): ImageBitmap? {
                assertEquals(owner, expectedOwner)
                assertEquals(image.reference, reference)
                reads.add("$id-image")
                return if (available) pixels(id, true) else null
            }
            override suspend fun loadVideo(expectedOwner: MessageVideoOwner, reference: MessageVideoReference,
                maxEdge: Int): ImageBitmap? {
                assertEquals(videoOwner, expectedOwner)
                assertEquals(video.reference, reference)
                reads.add("$id-video")
                return if (available) pixels(id, false) else null
            }
        }
        var current by mutableStateOf<MessageImageLoader?>(lease("first", true))
        val photo = ui.onNodeWithContentDescription("消息图片 1", useUnmergedTree = true)
        val cover = ui.onNodeWithTag("message-video-thumbnail:2", useUnmergedTree = true)
        fun ready() = photo.isDisplayed() && cover.isDisplayed()
        fun unavailable() {
            photo.assertDoesNotExist()
            cover.assertDoesNotExist()
            ui.onNodeWithTag("message-image-unavailable:1", useUnmergedTree = true).assertIsDisplayed()
            ui.onNodeWithText("视频封面不可用", useUnmergedTree = true).assertIsDisplayed()
        }
        if (indexed) {
            val row = app.daiyu.android.storage.ChatHistoryIndex.Row(1L, "saved", "run", "assistant", 0, emptyList(), "bundle")
            val index = app.daiyu.android.storage.ChatHistoryIndex(ConversationId(owner.conversationId), listOf(row))
            val history = IndexedChatHistory.prepare(index, 1, {}, load = {
                IndexedChatHistory.Content(listOf(turn), emptyList(), emptyMap(), emptyList(), 100L)
            }, detail = { _, _ -> error("unexpected detail") })
            show { IndexedHistoryRow(history, 0, actions, current, {}, null, null, null, null, {}, null) {} }
        } else show { AssistantTurn(turn, actions, imageLoader = current) }
        ui.waitUntil(5_000) { ready() }
        capture("first")
        ui.runOnIdle { current = null }
        unavailable()
        capture("revoked")
        ui.runOnIdle { current = lease("next", true) }
        ui.waitUntil(5_000) { ready() }
        capture("next")
        ui.runOnIdle { current = lease("rejected", false) }
        ui.waitUntil(5_000) { reads.size == 6 && !photo.isDisplayed() && !cover.isDisplayed() &&
            ui.onAllNodesWithText("视频封面不可用", useUnmergedTree = true).fetchSemanticsNodes().size == 1 &&
            ui.onAllNodesWithTag("message-image-unavailable:1", useUnmergedTree = true).fetchSemanticsNodes().size == 1 }
        unavailable()
        capture("rejected")
        assertEquals(listOf("first-image", "first-video", "next-image", "next-video", "rejected-image", "rejected-video"),
            reads.sorted())
    }

    fun testSettingsReturnRetainsThumbnailUntilValidationCompletes() {
        val first = MessageImageLoader { _, _, _ -> ImageBitmap(2, 2) }
        val restored = CompletableDeferred<ImageBitmap>()
        val next = MessageImageLoader { _, _, _ -> restored.await() }
        var loader by mutableStateOf<MessageImageLoader?>(first)
        val content = listOf(MessageContentUi.Image(image))
        val frame = ui.onNodeWithTag("message-image:1", useUnmergedTree = true)
        val thumbnail = ui.onNodeWithContentDescription("消息图片 1", useUnmergedTree = true)
        val error = ui.onNodeWithTag("message-image-unavailable:1", useUnmergedTree = true)
        try {
            show {
                CompositionLocalProvider(LocalPageInputOwned provides (loader != null)) {
                    MessageContent(content, loader, markdown = false)
                }
            }
            ui.waitUntil(5_000) { thumbnail.isDisplayed() }
            val bounds = frame.fetchSemanticsNode().boundsInRoot
            frame.assertIsEnabled()
            fun assertRetained() {
                error.assertDoesNotExist()
                thumbnail.assertIsDisplayed()
                frame.assertIsNotEnabled()
                assertEquals(bounds, frame.fetchSemanticsNode().boundsInRoot)
            }
            ui.runOnIdle { loader = null }
            assertRetained()
            ui.runOnIdle { loader = next }
            assertRetained()
            restored.complete(ImageBitmap(2, 2))
            ui.waitUntil(5_000) {
                ui.onAllNodes(hasTestTag("message-image:1") and isEnabled(), useUnmergedTree = true)
                    .fetchSemanticsNodes().size == 1
            }
            thumbnail.assertIsDisplayed()
            assertEquals(bounds, frame.fetchSemanticsNode().boundsInRoot)
        } finally { restored.cancel() }
    }

    fun testSettingsThumbnailCannotSurviveChangedReferenceOrFailedValidation() {
        val first = MessageImageLoader { _, _, _ -> ImageBitmap(2, 2) }
        var loader by mutableStateOf<MessageImageLoader?>(first)
        var current by mutableStateOf(image)
        val thumbnail = ui.onNodeWithContentDescription("消息图片 1", useUnmergedTree = true)
        val error = ui.onNodeWithTag("message-image-unavailable:1", useUnmergedTree = true)
        show {
            CompositionLocalProvider(LocalPageInputOwned provides (loader != null)) {
                MessageImage(current, 1, loader)
            }
        }
        ui.waitUntil(5_000) { thumbnail.isDisplayed() }
        ui.runOnIdle { loader = null }
        thumbnail.assertIsDisplayed()
        ui.runOnIdle { current = image.copy(reference = reference.copy(sha256 = "c".repeat(64))) }
        thumbnail.assertDoesNotExist()
        error.assertDoesNotExist()
        ui.runOnIdle { loader = first }
        ui.waitUntil(5_000) { thumbnail.isDisplayed() }
        ui.runOnIdle { loader = null }
        thumbnail.assertIsDisplayed()
        ui.runOnIdle { loader = MessageImageLoader { _, _, _ -> null } }
        ui.waitUntil(5_000) { error.isDisplayed() }
        thumbnail.assertDoesNotExist()
        ui.runOnIdle { loader = null }
        thumbnail.assertDoesNotExist()
    }

    fun testColdHistoryImageKeepsQuietPreviewUntilReady() {
        val entered = AtomicInteger()
        val ready = CompletableDeferred<ImageBitmap>()
        val loader = MessageImageLoader { _, _, _ -> entered.incrementAndGet(); ready.await() }
        try {
            show { MessageContent(listOf(MessageContentUi.Image(image)), loader, markdown = false) }
            ui.waitUntil(5_000) { entered.get() == 1 }
            ui.onNodeWithTag("message-image:1", useUnmergedTree = true).assertExists()
            val frame = ui.onNodeWithTag("message-image:1", useUnmergedTree = true)
            val before = frame.fetchSemanticsNode().boundsInRoot
            ui.onNodeWithText("图片加载中…", useUnmergedTree = true).assertDoesNotExist()
            ui.onNodeWithContentDescription("消息图片 1", useUnmergedTree = true).assertDoesNotExist()
            ready.complete(ImageBitmap(2, 2))
            ui.waitUntil(5_000) {
                ui.onAllNodesWithContentDescription("消息图片 1", useUnmergedTree = true).fetchSemanticsNodes().size == 1
            }
            assertEquals(before, frame.fetchSemanticsNode().boundsInRoot)
            ui.onNodeWithText("图片加载中…", useUnmergedTree = true).assertDoesNotExist()
        } finally { ready.cancel() }
    }

    fun testColdHistoryVideoKeepsPlayButtonWhileTheCoverArrives() = checkColdHistoryVideo(available = true)

    fun testColdHistoryVideoStillReportsAnUnavailableCover() = checkColdHistoryVideo(available = false)

    private fun checkColdHistoryVideo(available: Boolean) {
        val entered = AtomicInteger()
        val ready = CompletableDeferred<ImageBitmap?>()
        val loader = object : MessageImageLoader {
            override suspend fun load(expectedOwner: MessageImageOwner, reference: MessageImageReference, maxEdge: Int): ImageBitmap? =
                error("Unexpected image request")

            override suspend fun loadVideo(expectedOwner: MessageVideoOwner, reference: MessageVideoReference, maxEdge: Int): ImageBitmap? {
                entered.incrementAndGet()
                return ready.await()
            }
        }
        try {
            show { MessageContent(listOf(MessageContentUi.Video(video)), loader, markdown = false) }
            ui.waitUntil(5_000) { entered.get() == 1 }
            ui.onNodeWithTag("message-video:1", useUnmergedTree = true).assertExists().assertHasClickAction()
            ui.onNodeWithTag("message-video-play:1", useUnmergedTree = true).assertIsDisplayed()
            ui.onNodeWithText("视频封面加载中…", useUnmergedTree = true).assertDoesNotExist()
            ui.onNodeWithText("视频封面不可用", useUnmergedTree = true).assertDoesNotExist()
            ui.onNodeWithTag("message-video-thumbnail:1", useUnmergedTree = true).assertDoesNotExist()
            ready.complete(if (available) ImageBitmap(32, 24) else null)
            val terminal = if (available) ui.onAllNodesWithTag("message-video-thumbnail:1", useUnmergedTree = true)
                else ui.onAllNodesWithText("视频封面不可用", useUnmergedTree = true)
            ui.waitUntil(5_000) { terminal.fetchSemanticsNodes().size == 1 }
            val cover = ui.onNodeWithTag("message-video-thumbnail:1", useUnmergedTree = true)
            if (available) cover.assertIsDisplayed() else cover.assertDoesNotExist()
            ui.onNodeWithText("视频封面加载中…", useUnmergedTree = true).assertDoesNotExist()
        } finally { ready.cancel() }
    }

    fun testScrollingIntoPrefetchedImageUsesCachedPixelsBeforeRowReadFinishes() = checkScrollingIntoPrefetchedMedia(false)

    fun testScrollingIntoPrefetchedVideoUsesCachedCoverBeforeRowReadFinishes() = checkScrollingIntoPrefetchedMedia(true)

    private fun checkScrollingIntoPrefetchedMedia(isVideo: Boolean) {
        val bitmap = ImageBitmap(2, 2)
        val warmPixels = AtomicReference<ImageBitmap?>()
        val firstEdge = AtomicInteger()
        val rowRead = CompletableDeferred<ImageBitmap>()
        val rowReadsEntered = AtomicInteger()
        val cacheHits = AtomicInteger()
        val loader = object : MessageImageLoader {
            override fun cached(expectedOwner: MessageImageOwner, reference: MessageImageReference, maxEdge: Int) =
                warmPixels.get().takeIf { !isVideo && expectedOwner == owner && reference == image.reference }
                    ?.also { cacheHits.incrementAndGet() }

            override fun cachedVideo(expectedOwner: MessageVideoOwner, reference: MessageVideoReference, maxEdge: Int) =
                warmPixels.get().takeIf { isVideo && expectedOwner == videoOwner && reference == videoReference }
                    ?.also { cacheHits.incrementAndGet() }

            override suspend fun load(expectedOwner: MessageImageOwner, reference: MessageImageReference, maxEdge: Int): ImageBitmap {
                check(!isVideo && expectedOwner == owner && reference == image.reference)
                return read(maxEdge)
            }

            override suspend fun loadVideo(expectedOwner: MessageVideoOwner, reference: MessageVideoReference, maxEdge: Int): ImageBitmap {
                check(isVideo && expectedOwner == videoOwner && reference == videoReference)
                return read(maxEdge)
            }

            private suspend fun read(maxEdge: Int): ImageBitmap {
                if (firstEdge.compareAndSet(0, maxEdge)) {
                    warmPixels.set(bitmap)
                    return bitmap
                }
                rowReadsEntered.incrementAndGet()
                return rowRead.await()
            }
        }
        val mediaIndex = 14
        val media = if (isVideo) MessageContentUi.Video(video) else MessageContentUi.Image(image)
        val rows = List(32) { index ->
            if (index == mediaIndex) ChatTurnUi.User(owner.messageId, "", content = listOf(media))
            else ChatTurnUi.User("row-$index", "history row $index")
        }
        var scrollRequest by mutableStateOf(ChatScrollRequest(serial = 1, messageId = "row-20", followBottom = false))
        try {
            mainThread {
                activity.setContent {
                    AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                        Box(Modifier.size(320.dp, 240.dp)) {
                            ChatMessageList(rows, ChatScreenActions(), imageLoader = loader,
                                scrollRequest = scrollRequest)
                        }
                    }
                }
            }
            ui.onNodeWithText("history row 20").assertIsDisplayed()
            ui.waitUntil(5_000) { warmPixels.get() === bitmap }
            assertEquals(if (isVideo) CHAT_INLINE_VIDEO_EDGE else CHAT_INLINE_IMAGE_EDGE, firstEdge.get())
            val mediaNode = if (isVideo) ui.onNodeWithTag("message-video-thumbnail:1", useUnmergedTree = true)
                else ui.onNodeWithContentDescription("消息图片 1", useUnmergedTree = true)
            mediaNode.assertIsNotDisplayed()
            val bubble = ui.onNodeWithTag("message-user-bubble:${owner.messageId}", useUnmergedTree = true)
            val slot = ui.onNodeWithTag(if (isVideo) "message-video:1" else "message-image:1", useUnmergedTree = true)
            fun assertPrefetchedThumbnailDisplayed(stage: String) {
                try {
                    mediaNode.assertIsDisplayed()
                } catch (failure: AssertionError) {
                    val details = "$stage video=$isVideo bubbleDisplayed=${bubble.isDisplayed()} " +
                        "slotDisplayed=${slot.isDisplayed()} slotBounds=${runCatching { slot.fetchSemanticsNode().boundsInRoot }.getOrNull()} " +
                        "cacheHits=${cacheHits.get()} rowReads=${rowReadsEntered.get()} rowReadCompleted=${rowRead.isCompleted}"
                    throw AssertionError(details, failure)
                }
            }
            fun jumpTo(key: String, target: SemanticsNodeInteraction) {
                // Drive the same keyed history navigation as the screen, then require
                // that the destination was laid out before testing thumbnail readiness.
                mainThread { scrollRequest = ChatScrollRequest(scrollRequest.serial + 1, messageId = key, followBottom = false) }
                ui.waitUntil(5_000) { target.isDisplayed() }
            }
            jumpTo(owner.messageId, bubble)
            assertPrefetchedThumbnailDisplayed("first entry")
            assertFalse("Row IO must not have supplied the displayed thumbnail", rowRead.isCompleted)
            jumpTo("row-4", ui.onNodeWithText("history row 4"))
            mediaNode.assertIsNotDisplayed()
            jumpTo(owner.messageId, bubble)
            assertPrefetchedThumbnailDisplayed("return entry")
            assertTrue("The authorized thumbnail cache was never consulted successfully", cacheHits.get() > 0)
            assertFalse(rowRead.isCompleted)
            val label = if (isVideo) "视频封面加载中" else "图片加载中"
            ui.onNodeWithText(label, substring = true, useUnmergedTree = true).assertDoesNotExist()
        } finally { rowRead.complete(bitmap) }
    }
}
