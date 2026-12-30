package app.daiyu.android.ui.screens.chat.attachments

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Alignment
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasAnyAncestor
import app.daiyu.android.ui.screens.chat.conversation.ChatComposer
import app.daiyu.android.ui.screens.chat.conversation.ChatMenuLayer
import app.daiyu.android.ui.screens.chat.conversation.ChatScreenActions
import app.daiyu.android.ui.screens.chat.conversation.ComposerUi
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import app.daiyu.android.ui.screens.chat.conversation.LocalComposerAttachmentRasterProbe
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.dp
import app.daiyu.android.WiredActivityTestCase
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.media.ImageAttachment
import app.daiyu.android.media.ImageAttachmentFailure
import app.daiyu.android.media.ImageAttachmentOwner
import app.daiyu.android.ui.app.AgentAppTheme
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Component-only instrumentation. No SAF launcher, model request or production controller is used. */
class ImageAttachmentsUiTest : WiredActivityTestCase() {
    override val requiresWindowDraw: Boolean = true
    private val owner = ImageAttachmentOwner("component-conversation", "component-draft")
    private val draft = ImageAttachmentDraft(owner, 1)
    private var selection: ImageAttachmentSelection? = null

    override fun setUp() {
        super.setUp()
        mainThread { activity.currentFocus?.clearFocus() }
        dismissIme()
        selection = null
    }

    private fun image(id: String) = ImageAttachment(owner, id, "image/png", 128, "digest-$id", 32, 24)

    private fun show(holder: ImageAttachmentsState, loader: ImageAttachmentPreviewLoader = { _, _ -> ImageBitmap(8, 8) }) {
        mainThread {
            activity.setContent {
                val state by holder.state.collectAsState()
                AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    Column(Modifier.requiredWidth(320.dp)) {
                        ImageAttachments(state, ImageAttachmentsActions(
                            onSelect = { renderedDraft -> selection = holder.requestSelection(renderedDraft) },
                            onPreview = { holder.openPreview(it) },
                            onRemove = { holder.remove(it) },
                            onDismissPreview = { holder.closePreview(it) },
                        ), loader)
                    }
                }
            }
        }
        awaitVisualIdle()
    }

    private fun showComposer(
        holder: ImageAttachmentsState,
        rasterProbe: ((ImageBitmap, Int, Int) -> Unit)? = null,
        loader: ImageAttachmentPreviewLoader = { _, _ -> ImageBitmap(8, 8) },
    ) {
        mainThread { activity.setContent {
            val state by holder.state.collectAsState()
            CompositionLocalProvider(LocalComposerAttachmentRasterProbe provides rasterProbe) {
                AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    ChatMenuLayer { Box(Modifier.fillMaxSize()) {
                        ChatComposer(ComposerUi(imageSendAvailable = state.canSubmit,
                            imageSendBlocked = state.items.isNotEmpty() && !state.canSubmit), ChatScreenActions(),
                            Modifier.requiredWidth(320.dp).align(Alignment.BottomCenter), attachmentContent = {
                                ImageAttachments(state, ImageAttachmentsActions(
                                    onSelect = { selection = holder.requestSelection(it) },
                                    onPreview = { holder.openPreview(it) }, onRemove = { holder.remove(it) },
                                    onDismissPreview = { holder.closePreview(it) },
                                ), loader, compact = true)
                            })
                    } }
                }
            }
        } }
        awaitVisualIdle()
    }

    fun testCompactImagesRaiseOnlyComposerTopAndLastRemovalRestoresHeight() {
        val holder = ImageAttachmentsState(draft)
        showComposer(holder)
        node("image_attachments").assertDoesNotExist()
        val empty = node("chat-composer-surface").fetchSemanticsNode().boundsInRoot
        lateinit var key: ImageAttachmentItemKey
        mainThread {
            key = holder.beginImport(requireNotNull(holder.requestSelection()), 1).single()
            holder.importSucceeded(key, image("inline"))
        }
        val filled = node("chat-composer-surface").fetchSemanticsNode().boundsInRoot
        val item = node("image_attachments_item:${key.id}").assertIsDisplayed()
            .assertHeightIsEqualTo(44.dp).assertWidthIsEqualTo(188.dp).fetchSemanticsNode().boundsInRoot
        val input = node("chat-draft").fetchSemanticsNode().boundsInRoot
        assertTrue("Attachment adds only a compact row", filled.top < empty.top && filled.height > empty.height)
        assertTrue(kotlin.math.abs(filled.bottom - empty.bottom) <= 1f)
        assertTrue(item.top >= filled.top && item.bottom <= input.top)
        ui.onNode(hasTestTag("image_attachments") and hasAnyAncestor(hasTestTag("chat-composer-surface"))).assertExists()
        node("image_attachments_select").assertDoesNotExist()
        node("chat-send").assertIsEnabled()
        node("image_attachments_thumbnail:${key.id}").performClick()
        awaitVisualIdle()
        node("chat-media-preview-viewport").assertIsDisplayed()
        node("image_attachments_preview").assertDoesNotExist()
        instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        awaitVisualIdle()
        node("image_attachments_remove:${key.id}").performClick()
        awaitVisualIdle()
        node("image_attachments").assertDoesNotExist()
        ui.waitUntil(5_000) {
            ui.mainClock.advanceTimeByFrame()
            val restored = node("chat-composer-surface").fetchSemanticsNode().boundsInRoot
            kotlin.math.abs(restored.top - empty.top) <= 1f &&
                kotlin.math.abs(restored.bottom - empty.bottom) <= 1f
        }
        node("chat-send").assertIsNotEnabled()
    }

    private fun colorPixels(tag: String, color: androidx.compose.ui.graphics.Color): Int {
        val capture = captureScreenNode(node(tag))
        return try {
            val pixels = capture.toPixelMap()
            var count = 0
            for (y in 0 until pixels.height) for (x in 0 until pixels.width) {
                val pixel = pixels[x, y]
                if (kotlin.math.abs(pixel.red - color.red) < .04f &&
                    kotlin.math.abs(pixel.green - color.green) < .04f &&
                    kotlin.math.abs(pixel.blue - color.blue) < .04f) count++
            }
            count
        } finally { capture.asAndroidBitmap().recycle() }
    }

    fun testCompactStripScrollsRealPixelsAndCaptionClicksNeverRemoveAttachments() {
        val holder = ImageAttachmentsState(draft, listOf(image("one"), image("two"), image("three")))
        val original = holder.state.value.ready.toList()
        val cyan = android.graphics.Bitmap.createBitmap(16, 16, android.graphics.Bitmap.Config.ARGB_8888)
            .apply { eraseColor(android.graphics.Color.CYAN) }.asImageBitmap()
        val magenta = android.graphics.Bitmap.createBitmap(16, 16, android.graphics.Bitmap.Config.ARGB_8888)
            .apply { eraseColor(android.graphics.Color.MAGENTA) }.asImageBitmap()
        showComposer(holder) { attachment, _ -> if (attachment.id == "three") magenta else cyan }
        ui.waitUntil(5_000) { colorPixels("image_attachments_strip", androidx.compose.ui.graphics.Color.Cyan) > 0 }
        assertEquals(0, colorPixels("image_attachments_strip", androidx.compose.ui.graphics.Color.Magenta))
        awaitNodeTouchReady(node("image_attachments_strip"))
        node("image_attachments_strip").performTouchInput { swipeLeft() }
        awaitVisualIdle()
        node("image_attachments_item:${original.last().key.id}").assertIsDisplayed()
        assertTrue("scroll must move the actual thumbnail pixels", colorPixels("image_attachments_strip", androidx.compose.ui.graphics.Color.Magenta) > 0)
        assertNull("a swipe cannot open a preview", holder.state.value.preview)
        assertEquals(original, holder.state.value.ready)
        node("image_attachments_strip").performTouchInput { swipeRight() }
        awaitVisualIdle()
        assertEquals(0, colorPixels("image_attachments_strip", androidx.compose.ui.graphics.Color.Magenta))
        val first = original.first().key
        awaitNodeTouchReady(node("image_attachments_item:${first.id}"))
        node("image_attachments_item:${first.id}").performTouchInput { click(Offset(width * .55f, height / 2f)) }
        awaitVisualIdle()
        node("chat-media-preview-viewport").assertIsDisplayed()
        node("image_attachments_preview").assertDoesNotExist()
        assertEquals(first, holder.state.value.preview)
        assertEquals(original, holder.state.value.ready)
        instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        awaitVisualIdle()
        node("image_attachments_remove:${first.id}").performTouchInput { click() }
        awaitVisualIdle()
        assertNull("remove cannot also open the parent preview", holder.state.value.preview)
        assertEquals(original.drop(1), holder.state.value.ready)
        assertEquals(0, fixture.opens.get())
    }

    fun testCompactPreviewPagesBothWaysAndRetriesWithoutChangingTheDraft() {
        val holder = ImageAttachmentsState(draft, listOf(image("one"), image("two")))
        val original = holder.state.value.ready.toList()
        val allowDecode = AtomicBoolean(false)
        val fullEdge = AtomicInteger()
        val magenta = android.graphics.Bitmap.createBitmap(16, 16, android.graphics.Bitmap.Config.ARGB_8888)
            .apply { eraseColor(android.graphics.Color.MAGENTA) }.asImageBitmap()
        val cyan = android.graphics.Bitmap.createBitmap(16, 16, android.graphics.Bitmap.Config.ARGB_8888)
            .apply { eraseColor(android.graphics.Color.CYAN) }.asImageBitmap()
        showComposer(holder) { attachment, edge ->
            if (edge > 256) {
                fullEdge.set(edge)
                if (attachment.id == "one" && !allowDecode.get()) error("fixture full-preview decode failure")
            }
            if (attachment.id == "one") magenta else cyan
        }
        val first = original.first().key
        val second = original.last().key
        node("image_attachments_thumbnail:${first.id}").performClick()
        awaitVisualIdle()
        node("chat-media-preview-viewport").assertIsDisplayed()
        ui.waitUntil(5_000) {
            ui.onAllNodes(hasTestTag("chat-media-preview-retry:${first.id}")).fetchSemanticsNodes().isNotEmpty()
        }
        allowDecode.set(true)
        node("chat-media-preview-retry:${first.id}").performClick()
        awaitVisualIdle()
        ui.waitUntil(5_000) {
            ui.onAllNodes(hasTestTag("chat-media-preview-retry:${first.id}")).fetchSemanticsNodes().isEmpty()
        }
        assertEquals(4096, fullEdge.get())
        ui.waitUntil(5_000) { colorPixels("chat-media-preview-viewport", androidx.compose.ui.graphics.Color.Magenta) > 0 }
        awaitNodeTouchReady(node("chat-media-preview-viewport"))
        node("chat-media-preview-viewport").performTouchInput { swipeLeft() }
        awaitVisualIdle()
        node("chat-media-page:${second.id}").assertIsDisplayed()
        ui.waitUntil(5_000) { colorPixels("chat-media-preview-viewport", androidx.compose.ui.graphics.Color.Cyan) > 0 }
        node("chat-media-preview-viewport").performTouchInput { swipeRight() }
        awaitVisualIdle()
        node("chat-media-page:${first.id}").assertIsDisplayed()
        ui.waitUntil(5_000) { colorPixels("chat-media-preview-viewport", androidx.compose.ui.graphics.Color.Magenta) > 0 }
        instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        awaitVisualIdle()
        node("chat-media-preview-viewport").assertDoesNotExist()
        assertNull(holder.state.value.preview)
        assertEquals(original, holder.state.value.ready)
        assertEquals(0, fixture.opens.get())
    }

    fun testRemovingOneCompactImageKeepsOtherAssetsAndTheirRasterPixels() {
        val holder = ImageAttachmentsState(draft, listOf(image("one"), image("two"), image("three")))
        val first = holder.state.value.ready[0].key
        val survivor = holder.state.value.ready[1].key
        val cyan = android.graphics.Bitmap.createBitmap(16, 16, android.graphics.Bitmap.Config.ARGB_8888)
            .apply { eraseColor(android.graphics.Color.CYAN) }.asImageBitmap()
        val magenta = android.graphics.Bitmap.createBitmap(16, 16, android.graphics.Bitmap.Config.ARGB_8888)
            .apply { eraseColor(android.graphics.Color.MAGENTA) }.asImageBitmap()
        showComposer(holder) { attachment, _ -> if (attachment.id == "one") magenta else cyan }
        ui.waitUntil(5_000) {
            ui.onAllNodes(hasTestTag("image_attachments_preview_loading:${first.id}")).fetchSemanticsNodes().isEmpty() &&
                ui.onAllNodes(hasTestTag("image_attachments_preview_loading:${survivor.id}")).fetchSemanticsNodes().isEmpty()
        }
        node("image_attachments_remove:${first.id}").performClick()
        awaitVisualIdle()
        assertEquals(listOf("two", "three"), holder.state.value.ready.map { it.attachment.id })
        node("image_attachments_item:${first.id}").assertDoesNotExist()
        node("image_attachments_item:${survivor.id}").assertIsDisplayed()
        node("chat-send").assertIsEnabled()
        val frame = captureScreenNode(node("chat-composer-surface"))
        try {
            val pixels = frame.toPixelMap()
            var retained = 0; var removed = 0
            for (y in 0 until pixels.height) for (x in 0 until pixels.width) {
                val c = pixels[x, y]
                if (c.green > c.red + .2f && c.blue > c.red + .2f) retained++
                if (c.red > c.green + .2f && c.blue > c.green + .2f) removed++
            }
            assertTrue("surviving thumbnail must remain painted", retained > 0)
            assertEquals("removed thumbnail must not remain in the raster", 0, removed)
        } finally { frame.asAndroidBitmap().recycle() }
        mainThread { holder.activate(ImageAttachmentDraft(owner, 2), holder.state.value.ready.map { it.attachment }) }
        awaitVisualIdle()
        assertEquals(listOf("two", "three"), holder.state.value.ready.map { it.attachment.id })
        assertEquals(0, fixture.opens.get())
    }

    fun testLargeBatchShowsFailureAndBlocksPartialSend() {
        val holder = ImageAttachmentsState(draft)
        val keys = holder.beginImport(requireNotNull(holder.requestSelection()), 15)
        keys.indices.reversed().forEach { i ->
            if (i == 0) holder.importFailed(keys[i], ImageAttachmentFailure.TOO_LARGE)
            else holder.importSucceeded(keys[i], image("photo-$i"))
        }
        showComposer(holder)
        node("image_batch_failed").assertIsDisplayed()
        node("chat-send").assertIsNotEnabled()
        val bitmap = captureScreenNode(node("image_attachments")).asAndroidBitmap()
        instrumentation.targetContext.openFileOutput("image-batch.png", 0).use {
            check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
        }
        node("image_attachments_remove:${keys.first().id}").performClick()
        awaitVisualIdle()
        node("image_batch_failed").assertDoesNotExist()
        node("chat-send").assertIsEnabled()
        assertEquals((1..14).map { "photo-$it" }, holder.state.value.ready.map { it.attachment.id })
    }

    fun testCompactImportFailureRemainsRemovableAndSelectionCancelHasNoEmptyPanel() {
        val holder = ImageAttachmentsState(draft)
        showComposer(holder)
        lateinit var request: ImageAttachmentSelection
        mainThread { request = requireNotNull(holder.requestSelection()) }
        node("image_attachments_selecting").assertIsDisplayed()
        mainThread { holder.cancelSelection(request) }
        node("image_attachments").assertDoesNotExist()
        lateinit var key: ImageAttachmentItemKey
        mainThread { key = holder.beginImport(requireNotNull(holder.requestSelection()), 1).single() }
        node("image_attachments_importing:${key.id}").assertIsDisplayed()
        node("chat-send").assertIsNotEnabled()
        mainThread { holder.importFailed(key, ImageAttachmentFailure.SOURCE_UNAVAILABLE) }
        node("image_attachments_failed:${key.id}").assertIsDisplayed()
        node("image_attachments_remove:${key.id}").performClick()
        awaitVisualIdle()
        node("image_attachments").assertDoesNotExist()
    }

    fun testSelectionImportFailureAndRemovalAreRealBusinessUi() {
        val holder = ImageAttachmentsState(draft)
        show(holder)
        node("image_attachments_select").assertIsDisplayed().assertTextContains("选择图片").performClick()
        awaitVisualIdle()
        node("image_attachments_selecting").assertIsDisplayed()
        node("image_attachments_select").assertIsNotEnabled()
        lateinit var keys: List<ImageAttachmentItemKey>
        mainThread { keys = holder.beginImport(requireNotNull(selection), 2) }
        node("image_attachments_importing:${keys[0].id}").assertIsDisplayed()
        node("image_attachments_importing:${keys[1].id}").assertExists()
        mainThread {
            holder.importSucceeded(keys[0], image("success"))
            holder.importFailed(keys[1], ImageAttachmentFailure.SOURCE_UNAVAILABLE)
        }
        node("image_attachments_failed:${keys[1].id}").assertTextContains("无法读取图片，请重新选择")
        node("image_attachments_remove:${keys[1].id}").assertTextContains("移除第 2 项").performClick()
        awaitVisualIdle()
        node("image_attachments_item:${keys[1].id}").assertDoesNotExist()
        node("image_attachments_item:${keys[0].id}").assertIsDisplayed()
        assertEquals(listOf("success"), holder.state.value.ready.map { it.attachment.id })
    }

    fun testPreviewOpensAndClosesWithoutConsumingImageAndRemoveIsPerItem() {
        val holder = ImageAttachmentsState(draft, listOf(image("first"), image("second")))
        val first = holder.state.value.ready.first().key
        val second = holder.state.value.ready.last().key
        show(holder)
        node("image_attachments_thumbnail:${first.id}").performClick()
        awaitVisualIdle()
        node("image_attachments_preview").assertIsDisplayed()
        ui.onNode(androidx.compose.ui.test.hasText("重置缩放")).assertIsDisplayed().performClick()
        awaitVisualIdle()
        node("image_attachments_preview").assertIsDisplayed()
        node("image_attachments_close_preview").assertTextContains("关闭").performClick()
        awaitVisualIdle()
        node("image_attachments_preview").assertDoesNotExist()
        assertEquals(2, holder.state.value.ready.size)
        node("image_attachments_remove:${first.id}").performClick()
        awaitVisualIdle()
        node("image_attachments_item:${first.id}").assertDoesNotExist()
        node("image_attachments_item:${second.id}").assertIsDisplayed()
        assertEquals(listOf("second"), holder.state.value.ready.map { it.attachment.id })
    }

    fun testPreviewFailureIsRecoverableAndNeverDropsAttachment() {
        val holder = ImageAttachmentsState(draft, listOf(image("kept")))
        val key = holder.state.value.ready.single().key
        val allowDecode = AtomicBoolean(false)
        show(holder) { _, maxEdge ->
            if (maxEdge == 2048 && !allowDecode.get()) throw IllegalStateException("test full-preview decode failure")
            ImageBitmap(8, 8)
        }
        node("image_attachments_thumbnail:${key.id}").performClick()
        awaitVisualIdle()
        mainThread { assertEquals("thumbnail click must open the full preview", key, holder.state.value.preview) }
        node("image_attachments_preview").assertIsDisplayed()
        val inDialog = androidx.compose.ui.test.hasAnyAncestor(androidx.compose.ui.test.hasTestTag("image_attachments_preview"))
        val failed = androidx.compose.ui.test.hasTestTag("image_attachments_preview_failed:${key.id}") and inDialog
        ui.waitUntil(timeoutMillis = 5_000) { ui.onAllNodes(failed).fetchSemanticsNodes().isNotEmpty() }
        node("image_attachments_preview").assertIsDisplayed()
        allowDecode.set(true)
        ui.onNode(androidx.compose.ui.test.hasText("重试预览") and inDialog).performClick()
        awaitVisualIdle()
        ui.waitUntil(timeoutMillis = 5_000) { ui.onAllNodes(failed).fetchSemanticsNodes().isEmpty() }
        node("image_attachments_close_preview").performClick()
        awaitVisualIdle()
        assertEquals(listOf("kept"), holder.state.value.ready.map { it.attachment.id })
    }

    fun testSendReceiptLocksRemovalAndOnlyAcceptedConsumes() {
        val holder = ImageAttachmentsState(draft, listOf(image("kept")))
        val key = holder.state.value.ready.single().key
        show(holder)
        lateinit var submission: ImageAttachmentSubmission
        mainThread { submission = requireNotNull(holder.beginSubmission()) }
        node("image_attachments_submitting").assertDoesNotExist()
        node("image_attachments_remove:${key.id}").assertIsNotEnabled()
        mainThread { holder.finishSubmission(submission, ImageAttachmentAcceptance.Unknown) }
        node("image_attachments_item:${key.id}").assertIsDisplayed()
        mainThread {
            submission = requireNotNull(holder.beginSubmission())
            holder.finishSubmission(submission, ImageAttachmentAcceptance.Accepted)
        }
        node("image_attachments_item:${key.id}").assertDoesNotExist()
    }

    fun testActivityRecreationRestoresOnlyReadyImagesAndRejectsOldCallbacks() {
        val before = ImageAttachmentsState(draft, listOf(image("persisted")))
        val sent = requireNotNull(before.beginSubmission())
        val importKey = before.beginImport(requireNotNull(before.requestSelection()), 1).single()
        val picker = requireNotNull(before.requestSelection())
        val saved = before.state.value.ready.map { it.attachment }
        show(before)
        activity = recreateActivity(activity)
        val restored = ImageAttachmentsState(draft, saved)
        show(restored)
        mainThread {
            assertFalse(restored.finishSubmission(sent, ImageAttachmentAcceptance.Accepted))
            assertFalse(restored.importSucceeded(importKey, image("late")))
            assertTrue(restored.beginImport(picker, 1).isEmpty())
        }
        node("image_attachments_selecting").assertDoesNotExist()
        node("image_attachments_submitting").assertDoesNotExist()
        assertEquals(listOf("persisted"), restored.state.value.ready.map { it.attachment.id })
    }

    fun testOwnerChangeClosesOldPreviewAndOldImportCannotPopulateNewDraft() {
        val holder = ImageAttachmentsState(draft, listOf(image("old")))
        val key = holder.state.value.ready.single().key
        val oldSlot = holder.beginImport(requireNotNull(holder.requestSelection()), 1).single()
        show(holder)
        node("image_attachments_thumbnail:${key.id}").performClick()
        awaitVisualIdle()
        node("image_attachments_preview").assertIsDisplayed()
        mainThread {
            holder.activate(ImageAttachmentDraft(ImageAttachmentOwner("new-conversation", "new-draft"), 1))
            assertFalse(holder.importSucceeded(oldSlot, image("late")))
        }
        node("image_attachments_preview").assertDoesNotExist()
        node("image_attachments_item:${key.id}").assertDoesNotExist()
        node("image_attachments_item:${oldSlot.id}").assertDoesNotExist()
        assertTrue(holder.state.value.ready.isEmpty())
    }
    fun testReadyThumbnailDoesNotReloadWhenSubmissionRekeysTheSameAsset() {
        val attachment = image("stable-send-thumbnail")
        val holder = ImageAttachmentsState(draft, listOf(attachment))
        val loads = AtomicInteger()
        show(holder) { _, _ -> loads.incrementAndGet(); ImageBitmap(8, 8) }
        val before = holder.state.value.ready.single().key
        ui.waitUntil(5_000) { loads.get() == 1 }
        awaitVisualIdle()
        node("image_attachments_preview_loading:${before.id}").assertDoesNotExist()
        assertEquals(1, loads.get())
        mainThread {
            holder.activate(ImageAttachmentDraft(owner, draft.revision + 1), listOf(attachment))
            checkNotNull(holder.beginSubmission())
        }
        awaitVisualIdle()
        val after = holder.state.value.ready.single().key
        assertFalse("operation capabilities must still change", before == after)
        node("image_attachments_preview_loading:${after.id}").assertDoesNotExist()
        assertEquals("unchanged asset must retain its already displayed bitmap", 1, loads.get())
    }

    fun testAcceptedRealImageChipKeepsItsPixelsUntilItsComposerHeightRetires() {
        val holder = ImageAttachmentsState(draft, listOf(image("accepted-exit")))
        val bitmap = android.graphics.Bitmap.createBitmap(16, 16, android.graphics.Bitmap.Config.ARGB_8888)
            .apply { eraseColor(android.graphics.Color.MAGENTA) }.asImageBitmap()
        val loaded = AtomicBoolean()
        val raster = AtomicReference<String?>(null)
        val rasterSequence = AtomicInteger()
        val probeActive = AtomicBoolean(true)
        showComposer(holder, rasterProbe = { image, revision, targetHeight ->
            if (probeActive.get()) {
                val map = image.toPixelMap()
                var magenta = 0
                for (y in 0 until map.height) for (x in 0 until map.width) {
                    val c = map[x, y]
                    if (c.red > c.green + .15f && c.blue > c.green + .15f) magenta++
                }
                val native = image.asAndroidBitmap()
                raster.set("sequence=${rasterSequence.incrementAndGet()} revision=$revision target=$targetHeight " +
                    "size=${image.width}x${image.height} identity=${System.identityHashCode(native)} " +
                    "generation=${native.generationId} magenta=$magenta")
            }
        }) { _, _ -> loaded.set(true); bitmap }
        ui.waitUntil(5_000) { loaded.get() }
        awaitVisualIdle()
        fun pixels(verifyClock: Boolean = true): Int {
            val before = ui.mainClock.currentTime
            val captured = captureScreenNode(node("chat-composer-surface"), advanceAnimationClock = false)
            try {
                val image = captured.toPixelMap()
                if (verifyClock) assertEquals(before, ui.mainClock.currentTime)
                var count = 0
                for (y in 0 until image.height) for (x in 0 until image.width) {
                    val c = image[x, y]
                    if (c.red > c.green + .15f && c.blue > c.green + .15f) count++
                }
                return count
            } finally { captured.asAndroidBitmap().recycle() }
        }
        var lastPixels = -1
        try {
            ui.waitUntil(5_000) { pixels(verifyClock = false).also { lastPixels = it } > 0 }
        } catch (timeout: androidx.compose.ui.test.ComposeTimeoutException) {
            val id = holder.state.value.ready.single().key.id
            fun count(tag: String) = ui.onAllNodes(hasTestTag(tag), useUnmergedTree = true)
                .fetchSemanticsNodes(atLeastOneRootRequired = false).size
            val directory = java.io.File(activity.getExternalFilesDir(null),
                "visual-diagnostics/real-image-initial").apply { mkdirs() }
            val details = "screenMagenta=$lastPixels raster=${raster.get()} " +
                "loaded=${count("image_attachments_preview_loaded:$id")} " +
                "loading=${count("image_attachments_preview_loading:$id")} " +
                "failed=${count("image_attachments_preview_failed:$id")} " +
                "clock=${ui.mainClock.currentTime} autoAdvance=${ui.mainClock.autoAdvance} " +
                "thumbnail=${node("image_attachments_thumbnail:$id").fetchSemanticsNode().boundsInRoot} " +
                "composer=${node("chat-composer-surface").fetchSemanticsNode().boundsInRoot}"
            java.io.File(directory, "state.txt").writeText(details)
            val screen = captureScreenNode(node("chat-composer-surface"), advanceAnimationClock = false)
            try {
                java.io.File(directory, "screen.png").outputStream().use {
                    screen.asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
                }
            } finally { screen.asAndroidBitmap().recycle() }
            throw AssertionError("Initial real thumbnail missing: $details", timeout)
        } finally { probeActive.set(false) }
        ui.mainClock.autoAdvance = false
        try {
            assertTrue(pixels() > 0)
            instrumentation.runOnMainSync {
                val submission = checkNotNull(holder.beginSubmission())
                assertTrue(holder.finishSubmission(submission, ImageAttachmentAcceptance.Accepted))
            }
            ui.mainClock.advanceTimeByFrame()
            node("image_attachments").assertDoesNotExist()
            val minimumVisible = 12f * activity.resources.displayMetrics.density
            var previous = node("composer-attachment-exit").fetchSemanticsNode().boundsInRoot.height
            repeat(12) {
                val remaining = node("composer-attachment-exit").fetchSemanticsNode().boundsInRoot.height
                assertTrue("one exit cannot regrow: $remaining > $previous", remaining <= previous + 1f)
                if (remaining > minimumVisible) assertTrue("no blank frame at height=$remaining", pixels() > 0)
                previous = remaining
                ui.mainClock.advanceTimeByFrame()
            }
            ui.mainClock.advanceTimeBy(120)
            assertEquals(0f, node("composer-attachment-exit").fetchSemanticsNode().boundsInRoot.height, 1f)
            assertEquals(0, pixels())
            ui.mainClock.advanceTimeBy(240)
            assertEquals("retired attachment must not return", 0, pixels())
        } finally { ui.mainClock.autoAdvance = true }
    }

}
