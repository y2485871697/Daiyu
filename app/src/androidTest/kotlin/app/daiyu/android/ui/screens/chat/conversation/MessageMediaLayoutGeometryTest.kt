package app.daiyu.android.ui.screens.chat.conversation

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import app.daiyu.android.WiredActivityTestCase
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.domain.MessageImageOwner
import app.daiyu.android.domain.MessageImageReference
import app.daiyu.android.ui.app.AgentAppTheme
import app.daiyu.android.ui.media.LocalOpenChatMediaPreview
import top.yukonga.miuix.kmp.basic.Text
import kotlin.math.abs

/** 检查消息媒体在设备上的布局尺寸和位置。 */
class MessageMediaLayoutGeometryTest : WiredActivityTestCase() {
    private val owner = MessageImageOwner("layout-chat", "layout-message")
    private var density = 1f
    private val opened = mutableListOf<String>()

    private fun image(number: Int, expected: MessageImageOwner = owner, width: Int = 100, height: Int = 200): MessageImageUi = MessageImageUi(expected,
        MessageImageReference(owner, "00000000-0000-0000-0000-${number.toString().padStart(12, '0')}",
            "image/png", 24, "a".repeat(64), width, height))

    private fun mount(content: @Composable () -> Unit) {
        mainThread {
            activity.setContent {
                AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    density = LocalDensity.current.density
                    CompositionLocalProvider(LocalOpenChatMediaPreview provides { key: String -> opened += key }) {
                        Column(Modifier.width(320.dp).testTag("message-layout-host").verticalScroll(rememberScrollState())) { content() }
                    }
                }
            }
        }
        ui.waitForIdle()
    }

    private fun SemanticsNodeInteraction.unclippedBounds(): Rect {
        val bounds = getUnclippedBoundsInRoot()
        return Rect(bounds.left.value * density, bounds.top.value * density,
            bounds.right.value * density, bounds.bottom.value * density)
    }

    private fun bounds(number: Int): Rect = ui.onNodeWithTag("message-image:$number", useUnmergedTree = true)
        .unclippedBounds()

    private fun waitForImages(count: Int) {
        ui.waitUntil(timeoutMillis = 5_000) {
            (1..count).all { number ->
                ui.onAllNodesWithContentDescription("消息图片 $number", useUnmergedTree = true)
                    .fetchSemanticsNodes().size == 1
            }
        }
    }

    private fun nearDp(expected: Float, actualPixels: Float) = assertTrue(
        "expected ${expected}dp, got ${actualPixels / density}dp", abs(expected * density - actualPixels) <= 2f)

    private fun mountUser(content: List<MessageContentUi>, bitmapWidth: Int = 100, bitmapHeight: Int = 200) {
        val text = content.filterIsInstance<MessageContentUi.Text>().joinToString("\n") { it.text }
        val turn = ChatTurnUi.User("layout-user", text, content = content)
        mount {
            UserTurn(turn, ChatScreenActions(), MessageImageLoader { _, _, _ -> ImageBitmap(bitmapWidth, bitmapHeight) })
        }
    }

    private fun userBubble(): Rect = ui.onNodeWithTag("message-user-bubble:layout-user", useUnmergedTree = true)
        .unclippedBounds()

    private fun assertBubbleWraps(vararg contentBounds: Rect) {
        val bubble = userBubble()
        nearDp(contentBounds.maxOf { it.width } / density + 24f, bubble.width)
        nearDp(12f, contentBounds.minOf { it.left } - bubble.left)
        nearDp(12f, bubble.right - contentBounds.maxOf { it.right })
        val host = ui.onNodeWithTag("message-layout-host", useUnmergedTree = true).unclippedBounds()
        nearDp(0f, host.right - bubble.right)
    }

    private fun video(number: Int): MessageVideoUi {
        val owner = app.daiyu.android.media.video.MessageVideoOwner("layout-chat", "layout-message")
        return MessageVideoUi(owner, app.daiyu.android.media.video.MessageVideoReference(owner,
            "00000000-0000-0000-0000-${(100 + number).toString().padStart(12, '0')}",
            "video/mp4", 24, "a".repeat(64), 14332, 1080, 2344))
    }

    private val mixedLoader = object : MessageImageLoader {
        override suspend fun load(expectedOwner: MessageImageOwner, reference: MessageImageReference, maxEdge: Int) =
            ImageBitmap(100, 200)
        override suspend fun loadVideo(expectedOwner: app.daiyu.android.media.video.MessageVideoOwner,
            reference: app.daiyu.android.media.video.MessageVideoReference, maxEdge: Int) = ImageBitmap(108, 234)
    }

    fun testPortraitVideoUsesFixedCardAndCenteredPlayOverlay() {
        val video = video(1)
        val turn = ChatTurnUi.User("layout-user", "视频", content = listOf(MessageContentUi.Text("caption", "视频"),
            MessageContentUi.Video(video)))
        mount { UserTurn(turn, ChatScreenActions(), mixedLoader) }
        ui.waitUntil(5_000) {
            ui.onAllNodesWithTag("message-video-thumbnail:2", useUnmergedTree = true).fetchSemanticsNodes().size == 1
        }
        val frame = ui.onNodeWithTag("message-video:2", useUnmergedTree = true).unclippedBounds()
        val play = ui.onNodeWithTag("message-video-play:2", useUnmergedTree = true).unclippedBounds()
        nearDp(144f, frame.height)
        nearDp(108f, frame.width)
        assertTrue(abs(frame.center.x - play.center.x) <= 2f)
        assertTrue(abs(frame.center.y - play.center.y) <= 2f)
        ui.onNodeWithText("▶ 播放视频", useUnmergedTree = true).assertDoesNotExist()
        ui.onNodeWithTag("message-video:2", useUnmergedTree = true).performClick()
        assertEquals(listOf(messageVideoPreviewKey(video)), opened)
    }

    fun testShortCaptionAndStandalonePreviewShrinkActualUserBubble() {
        mountUser(listOf(MessageContentUi.Text("short", "一张图"), MessageContentUi.Image(image(1))))
        waitForImages(1)
        val caption = ui.onNodeWithTag("message-content-text:0", useUnmergedTree = true).unclippedBounds()
        val photo = bounds(1)
        assertTrue(caption.width < photo.width)
        nearDp(108f, photo.width); nearDp(144f, photo.height)
        assertBubbleWraps(caption, photo)
        nearDp(132f, userBubble().width)
        assertTrue(photo.top >= caption.bottom)
    }

    fun testCaptionWiderThanFixedPreviewDeterminesActualUserBubbleWidth() {
        mountUser(listOf(MessageContentUi.Text("caption", "比图片更宽的说明"), MessageContentUi.Image(image(1, width = 50))),
            bitmapWidth = 50)
        waitForImages(1)
        val caption = ui.onNodeWithTag("message-content-text:0", useUnmergedTree = true).unclippedBounds()
        val photo = bounds(1)
        nearDp(108f, photo.width); nearDp(144f, photo.height)
        assertTrue(caption.width > photo.width)
        assertBubbleWraps(caption, photo)
        assertTrue(userBubble().width < 288f * density)
    }

    fun testImageOnlyShrinksActualUserBubbleWithoutFullWidthBacking() {
        mountUser(listOf(MessageContentUi.Image(image(1))))
        waitForImages(1)
        assertBubbleWraps(bounds(1))
        nearDp(132f, userBubble().width)
    }

    fun testLongCaptionUsesNormalUserBubbleLimitWithoutStretchingPortrait() {
        mountUser(listOf(MessageContentUi.Text("long",
            "长文字仍按正常气泡上限换行，不要挤成图片一样窄。".repeat(8)), MessageContentUi.Image(image(1))))
        waitForImages(1)
        val text = ui.onNodeWithTag("message-content-text:0", useUnmergedTree = true)
        val caption = text.unclippedBounds()
        val photo = bounds(1)
        nearDp(288f, userBubble().width)
        nearDp(264f, caption.width)
        nearDp(108f, photo.width); nearDp(144f, photo.height)
        assertTrue(caption.width > photo.width)
        assertBubbleWraps(caption, photo)
        val layouts = mutableListOf<TextLayoutResult>()
        text.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        assertTrue(layouts.single().lineCount > 1)
        assertFalse(layouts.single().hasVisualOverflow)
        assertTrue(photo.top >= caption.bottom)
    }

    fun testTwoCardsWithTextWrapTheBubbleAndPreserveTheGap() {
        mountUser(listOf(MessageContentUi.Text("caption", "两张图"), MessageContentUi.Image(image(1)),
            MessageContentUi.Image(image(2))))
        waitForImages(2)
        val a = bounds(1); val b = bounds(2)
        val grid = ui.onNodeWithTag("message-media-group:1", useUnmergedTree = true).unclippedBounds()
        val caption = ui.onNodeWithTag("message-content-text:0", useUnmergedTree = true).unclippedBounds()
        nearDp(108f, a.width); nearDp(144f, a.height)
        nearDp(8f, b.left - a.right)
        assertTrue(abs(a.top - b.top) <= 1f)
        assertTrue(caption.bottom <= grid.top)
        assertBubbleWraps(caption, grid)
        nearDp(248f, userBubble().width)
    }

    fun testDefaultWorkflowAndLegacyTimelineEntriesRemainFullWidth() {
        mount {
            for (workflow in listOf(false, true)) {
                Box(Modifier.testTag("default-entry:$workflow")) {
                    MessageContent(listOf(MessageContentUi.Text("short", "短")), ChatScreenActions(), null,
                        markdown = false, workflowTimeline = workflow,
                        textBody = { text, modifier -> Text(text.text, modifier) })
                }
            }
            Box(Modifier.testTag("legacy-timeline-entry")) {
                WorkTimelineEntry(leadingConnector = true) { Box(Modifier.size(8.dp)) }
            }
        }
        for (tag in listOf("default-entry:false", "default-entry:true", "legacy-timeline-entry")) {
            nearDp(320f, ui.onNodeWithTag(tag, useUnmergedTree = true).unclippedBounds().width)
        }
    }

    fun testLongTextExpandsIndependentlyOfFixedPreview() {
        val content = listOf(MessageContentUi.Text("long", "长文字保持正常宽度与完整行数，不受窄图约束。".repeat(12)),
            MessageContentUi.Image(image(1)), MessageContentUi.Text("after", "图片之后的文字"))
        mount {
            MessageContent(content, ChatScreenActions(), MessageImageLoader { _, _, _ -> ImageBitmap(100, 200) },
                markdown = false, textBody = { text, modifier -> Text(text.text, modifier) })
        }
        waitForImages(1)
        val text = ui.onNodeWithTag("message-content-text:0", useUnmergedTree = true)
        val textBounds = text.unclippedBounds()
        val photo = bounds(1)
        nearDp(108f, photo.width); nearDp(144f, photo.height)
        assertTrue(textBounds.width > photo.width)
        assertTrue(abs(textBounds.left - photo.left) <= 1f)
        assertTrue(photo.top >= textBounds.bottom)
        val layouts = mutableListOf<TextLayoutResult>()
        text.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        assertTrue(layouts.single().lineCount > 1)
        assertFalse(layouts.single().hasVisualOverflow)
        val after = ui.onNodeWithTag("message-content-text:2", useUnmergedTree = true).unclippedBounds()
        assertTrue(after.top >= photo.bottom)
    }

    fun testDelayedMediaDoesNotMoveTheStripOrFollowingText() {
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        val content = listOf(MessageContentUi.Image(image(1)), MessageContentUi.Image(image(2)),
            MessageContentUi.Image(image(3, width = 200, height = 100)), MessageContentUi.Text("after", "后文"))
        mount {
            MessageContent(content, ChatScreenActions(), MessageImageLoader { _, ref, _ ->
                release.await()
                if (ref.id.endsWith("2")) null else ImageBitmap(100, 100)
            }, markdown = false, textBody = { text, modifier -> Text(text.text, modifier) })
        }
        fun geometry() = (1..3).map(::bounds) +
            ui.onNodeWithTag("message-content-text:3", useUnmergedTree = true).unclippedBounds()
        val loading = geometry()
        release.complete(Unit)
        ui.waitUntil(5_000) {
            ui.onAllNodesWithTag("message-image-unavailable:2", useUnmergedTree = true).fetchSemanticsNodes().size == 1 &&
                ui.onAllNodesWithContentDescription("消息图片 3", useUnmergedTree = true).fetchSemanticsNodes().size == 1
        }
        assertEquals(loading, geometry())
    }

    fun testTwoPortraitsShareARowButTextSeparatesTheNextImage() {
        val content = listOf(MessageContentUi.Image(image(1)), MessageContentUi.Image(image(2)),
            MessageContentUi.Text("barrier", "不可跨越的文字"), MessageContentUi.Image(image(3)))
        mount {
            MessageContent(content, ChatScreenActions(), MessageImageLoader { _, _, _ -> ImageBitmap(100, 200) },
                markdown = false, textBody = { text, modifier -> Text(text.text, modifier) })
        }
        waitForImages(3)
        val a = bounds(1); val b = bounds(2); val c = bounds(3)
        nearDp(8f, b.left - a.right)
        assertTrue(abs(a.top - b.top) <= 1f)
        assertTrue(a.left < b.left)
        val barrier = ui.onNodeWithTag("message-content-text:2", useUnmergedTree = true).unclippedBounds()
        assertTrue(barrier.top >= maxOf(a.bottom, b.bottom))
        assertTrue(c.top >= barrier.bottom)
        assertTrue(abs(c.left - a.left) <= 1f)
        nearDp(108f, c.width); nearDp(144f, c.height)
    }

    fun testTwentyMixedCardsScrollInOneRowWithoutMovingTextOrResizing() {
        val last = video(20)
        val content = listOf(MessageContentUi.Text("caption", "图片和视频一起发")) +
            (1..20).map { index ->
                if (index % 2 == 0) MessageContentUi.Video(video(index))
                else MessageContentUi.Image(image(index, width = if (index % 3 == 0) 300 else 100))
            }
        val turn = ChatTurnUi.User("layout-user", "图片和视频一起发", content = content)
        mount { UserTurn(turn, ChatScreenActions(), mixedLoader) }
        val strip = ui.onNodeWithTag("message-media-group:1", useUnmergedTree = true)
        val caption = ui.onNodeWithTag("message-content-text:0", useUnmergedTree = true)
        val first = ui.onNodeWithTag("message-image:1", useUnmergedTree = true)
        val second = ui.onNodeWithTag("message-video:3", useUnmergedTree = true)
        val final = ui.onNodeWithTag("message-video:21", useUnmergedTree = true)
        val stripBefore = strip.unclippedBounds()
        val captionBefore = caption.unclippedBounds()
        val a = first.unclippedBounds(); val b = second.unclippedBounds()
        nearDp(144f, stripBefore.height)
        nearDp(108f, a.width); nearDp(108f, b.width)
        nearDp(144f, a.height); nearDp(144f, b.height)
        nearDp(8f, b.left - a.right); nearDp(0f, b.top - a.top)
        assertTrue(captionBefore.bottom <= stripBefore.top)
        final.assertIsNotDisplayed()

        strip.performTouchInput { swipeLeft() }
        first.assertIsNotDisplayed()
        assertEquals(captionBefore, caption.unclippedBounds())
        assertEquals(stripBefore, strip.unclippedBounds())

        strip.performScrollToNode(hasTestTag("message-video:21"))
        final.assertIsDisplayed()
        val z = final.unclippedBounds()
        nearDp(108f, z.width); nearDp(144f, z.height); nearDp(0f, z.top - a.top)
        assertTrue(z.right <= stripBefore.right + 2f)
        assertEquals(captionBefore, caption.unclippedBounds())
        final.performClick()
        ui.runOnIdle { assertEquals(listOf(messageVideoPreviewKey(last)), opened) }
    }

    fun testReadyImageEntersMixedOriginalViewerAndCompactStaysSeventyTwoDp() {
        val item = image(1)
        mount {
            Box(Modifier.width(72.dp)) {
                MessageImage(item, 1, MessageImageLoader { _, _, _ -> ImageBitmap(100, 200) }, compact = true)
            }
        }
        waitForImages(1)
        nearDp(72f, bounds(1).width); nearDp(72f, bounds(1).height)
        ui.onNodeWithTag("message-image:1", useUnmergedTree = true).performClick()
        ui.runOnIdle { assertEquals(listOf(messageImagePreviewKey(item)), opened) }
        ui.onNodeWithTag("message-image-expanded:1").assertDoesNotExist()
    }

    fun testAuthorizedImageOpensWhileInlineThumbnailIsLoading() {
        val item = image(1)
        val key = messageImagePreviewKey(item)
        mount {
            CompositionLocalProvider(app.daiyu.android.ui.media.LocalChatMediaPreviewKeys provides setOf(key)) {
                MessageImage(item, 1, MessageImageLoader { _, _, _ -> kotlinx.coroutines.awaitCancellation() })
            }
        }
        ui.onNodeWithContentDescription("消息图片 1", useUnmergedTree = true).assertDoesNotExist()
        ui.onNodeWithTag("message-image:1", useUnmergedTree = true).assertIsEnabled().performClick()
        ui.runOnIdle { assertEquals(listOf(key), opened) }
    }

    fun testOwnerMismatchAndUnavailableNeverOpenViewerOrExposeResolverDetails() {
        var calls = 0
        mount {
            Column {
                MessageImage(image(1, MessageImageOwner("forged-chat", "forged-message")), 1,
                    MessageImageLoader { _, _, _ -> calls++; ImageBitmap(2, 2) })
                MessageImage(image(2), 2, MessageImageLoader { _, _, _ -> error("content://private/path") })
            }
        }
        ui.waitUntil(timeoutMillis = 5_000) {
            ui.onAllNodesWithTag("message-image-unavailable:2", useUnmergedTree = true).fetchSemanticsNodes().size == 1
        }
        ui.onNodeWithTag("message-image:1", useUnmergedTree = true).assertIsNotEnabled()
        ui.onNodeWithTag("message-image:2", useUnmergedTree = true).assertIsNotEnabled()
        ui.onNodeWithText("private/path", substring = true).assertDoesNotExist()
        ui.onNodeWithText(owner.conversationId, substring = true).assertDoesNotExist()
        ui.runOnIdle { assertEquals(0, calls); assertTrue(opened.isEmpty()) }
    }
}
