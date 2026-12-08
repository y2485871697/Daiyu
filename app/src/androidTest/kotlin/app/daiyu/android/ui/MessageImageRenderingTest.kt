package app.daiyu.android.ui

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import app.daiyu.android.WiredActivityTestCase
import app.daiyu.android.domain.*
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.ui.app.AgentAppTheme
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
        show { MessageContent(content, ChatScreenActions(), null, markdown = false) }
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
        assertEquals(listOf(Triple(owner, reference, 1024)), requests.toList())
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

    fun testColdHistoryImageDoesNotShowLoadingTextAndStillRendersWhenReady() {
        val entered = AtomicInteger()
        val ready = CompletableDeferred<ImageBitmap>()
        val loader = MessageImageLoader { _, _, _ -> entered.incrementAndGet(); ready.await() }
        try {
            show { MessageContent(listOf(MessageContentUi.Image(image)), ChatScreenActions(), loader, markdown = false) }
            ui.waitUntil(5_000) { entered.get() == 1 }
            ui.onNodeWithTag("message-image:1", useUnmergedTree = true).assertExists()
            ui.onNodeWithText("图片加载中", substring = true, useUnmergedTree = true).assertDoesNotExist()
            ui.onNodeWithContentDescription("消息图片 1", useUnmergedTree = true).assertDoesNotExist()
            ready.complete(ImageBitmap(2, 2))
            ui.waitUntil(5_000) {
                ui.onAllNodesWithContentDescription("消息图片 1", useUnmergedTree = true).fetchSemanticsNodes().size == 1
            }
        } finally { ready.cancel() }
    }

    fun testScrollingIntoPrefetchedImageUsesCachedPixelsBeforeRowReadFinishes() {
        val bitmap = ImageBitmap(2, 2)
        val warmPixels = AtomicReference<ImageBitmap?>()
        val firstEdge = AtomicInteger()
        val rowRead = CompletableDeferred<ImageBitmap>()
        val loader = object : MessageImageLoader {
            override fun cached(expectedOwner: MessageImageOwner, reference: MessageImageReference, maxEdge: Int) =
                warmPixels.get()
            override suspend fun load(expectedOwner: MessageImageOwner, reference: MessageImageReference, maxEdge: Int): ImageBitmap {
                if (firstEdge.compareAndSet(0, maxEdge)) {
                    warmPixels.set(bitmap)
                    return bitmap
                }
                return rowRead.await()
            }
        }
        val imageIndex = 14
        val rows = List(32) { index ->
            if (index == imageIndex) ChatTurnUi.User(owner.messageId, "", content = listOf(MessageContentUi.Image(image)))
            else ChatTurnUi.User("row-$index", "history row $index")
        }
        try {
            mainThread {
                activity.setContent {
                    AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                        Box(Modifier.size(320.dp, 240.dp)) {
                            ChatMessageList(rows, ChatScreenActions(), imageLoader = loader,
                                scrollRequest = ChatScrollRequest(serial = 1, messageId = "row-20", followBottom = false))
                        }
                    }
                }
            }
            ui.onNodeWithText("history row 20").assertIsDisplayed()
            ui.waitUntil(5_000) { warmPixels.get() === bitmap }
            assertEquals(1024, firstEdge.get())
            val imageNode = ui.onNodeWithContentDescription("消息图片 1", useUnmergedTree = true)
            imageNode.assertIsNotDisplayed()
            val list = ui.onNodeWithTag("chat-messages", useUnmergedTree = true)
            list.performScrollToIndex(imageIndex)
            imageNode.assertIsDisplayed()
            list.performScrollToIndex(4)
            imageNode.assertIsNotDisplayed()
            list.performScrollToIndex(imageIndex)
            imageNode.assertIsDisplayed()
            ui.onNodeWithText("图片加载中", substring = true, useUnmergedTree = true).assertDoesNotExist()
        } finally { rowRead.complete(bitmap) }
    }
}
