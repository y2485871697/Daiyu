package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.diagnostics.ChatGeometryTrace
import app.daiyu.android.ui.haptics.clickable
import app.daiyu.android.ui.media.LocalChatMediaPreviewKeys
import app.daiyu.android.ui.media.HoldPreviewPixels
import app.daiyu.android.ui.media.ThumbnailPins
import app.daiyu.android.ui.media.LocalOpenChatMediaPreview
import app.daiyu.android.ui.navigation.LocalPageInputOwned
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** The list is authoritative: only adjacent media share a layout; no source crosses text/tools/thoughts. */
@Composable
internal fun MessageContent(
    content: List<MessageContentUi>,
    imageLoader: MessageImageLoader?,
    markdown: Boolean,
    dedicatedTool: @Composable (WorkStepUi) -> Boolean = { false },
    toolContent: @Composable (WorkStepUi) -> Unit = {},
    flowRunning: Boolean = false,
    workflowTimeline: Boolean = false,
    reasoningReady: (app.daiyu.android.domain.ReportedReasoning) -> Boolean = { true },
    reasoningBody: @Composable (app.daiyu.android.domain.ReportedReasoning, Boolean) -> Unit = { _, _ -> },
    imageOffset: Int = 0,
    entryBody: @Composable (String, @Composable () -> Unit) -> Unit = { _, body -> body() },
    fillWidth: Boolean = true,
    mediaInteractive: Boolean = true,
    entryVisible: (String) -> Boolean = { true },
    textBody: @Composable (MessageContentUi.Text, Modifier) -> Unit = { text, modifier -> MessageMarkdown(text.text, modifier, markdown) },
) {
    val ranges = remember(content) { messageContentRanges(content.map { it.isInlineMedia() }) }
    val imageNumbers = remember(content, imageOffset) {
        var number = imageOffset
        content.map { if (it is MessageContentUi.Image) ++number else 0 }
    }
    val visibleIndices = buildList {
        var ready = true
        ranges.forEach { range ->
            val item = content[range.first]
            val visible = ready && entryVisible(item.workflowKey(range.first))
            if (visible && (item !is MessageContentUi.Tool || item.step.isVisibleInWorkflow) &&
                (item !is MessageContentUi.Text || item.text.isNotBlank())) add(range.first)
            if (visible && item is MessageContentUi.Reasoning) ready = reasoningReady(item.reported)
        }
    }
    val timelineIndices = visibleIndices.filter { (content[it] as? MessageContentUi.Tool)?.step?.dedicatedKey == null }
    val visibleContent = timelineIndices.map { content[it] }
    val visibleConnectors = remember(visibleContent, workflowTimeline) { workflowConnectors(visibleContent, workflowTimeline) }
    // Row lambdas must not capture the whole connector map (recreated for each
    // publication), the full message or a changing last index for earlier tools.
    val connectors = remember(timelineIndices, visibleConnectors) {
        buildMap { timelineIndices.forEachIndexed { at, index -> put(index, visibleConnectors[at]) } }
    }
    val lastVisibleIndex = visibleIndices.lastOrNull() ?: -1
    val lineMotions = rememberWorkflowLineMotions(content, timelineIndices, workflowTimeline, flowRunning)
    // This column deliberately has no width derived from media. Long text measures against
    // the bubble's normal constraints, even when a narrow portrait is its only attachment.
    WorkflowTimelineColumn(workflowTimeline) {
        var precedingReady = true
        ranges.forEach { range ->
            val index = range.first
            val source = content[index]
            if (source is MessageContentUi.Tool && !source.step.isVisibleInWorkflow) return@forEach
            val block = key(source.workflowKey(index)) { rememberWorkflowItem(source) }
            val visible = precedingReady && entryVisible(block.workflowKey(index))
            val connector = connectors[index] ?: NoWorkflowConnector
            val spacingAfter = if (range.last < lastVisibleIndex) 10.dp else 0.dp
            key(block.workflowKey(index)) {
                if (block is MessageContentUi.Tool) {
                    key(block.step.renderKey) {
                        // Keep the dedicated interaction's callsite while a prior thought closes.
                        val dedicated = dedicatedTool(block.step)
                        if (visible && !dedicated) SpacedMessageEntry(index, block, connector, entryBody, fillWidth, spacingAfter, lineMotions[index]) {
                            WorkStepRow(block.step, showConnector = connector.after, toolContent = toolContent, flowRunning = flowRunning)
                        }
                    }
                } else if (visible && (block !is MessageContentUi.Text || block.text.isNotBlank())) {
                    SpacedMessageEntry(index, block, connector, entryBody, fillWidth, spacingAfter, lineMotions[index]) {
                        when (block) {
                            is MessageContentUi.Text -> {
                                val textModifier = Modifier.testTag("message-content-text:$index")
                                    .then(if (workflowTimeline) Modifier.padding(start = 18.dp) else Modifier)
                                val owner = block.replyImageOwner
                                if (owner == null) textBody(block, textModifier)
                                else androidx.compose.foundation.layout.Column {
                                    textBody(block, textModifier)
                                    GeneratedImageCard(owner, block.itemId, mediaInteractive)
                                }
                            }
                            is MessageContentUi.Reasoning -> reasoningBody(block.reported, connector.after)
                            is MessageContentUi.Image, is MessageContentUi.Video -> MessageMediaGroup(
                                content, range, imageNumbers, imageLoader, mediaInteractive,
                                Modifier.then(if (workflowTimeline) Modifier.padding(start = 18.dp) else Modifier)
                                    .testTag("message-media-group:$index"),
                            )
                            is MessageContentUi.Tool -> Unit
                        }
                    }
                }
            }
            if (visible && block is MessageContentUi.Reasoning) precedingReady = reasoningReady(block.reported)
        }
    }
}

internal fun MessageContentUi.isInlineMedia() = this is MessageContentUi.Image || this is MessageContentUi.Video

private val NoWorkflowConnector = WorkflowConnector(false, false, false)

@Composable
private fun SpacedMessageEntry(
    index: Int, current: MessageContentUi, connector: WorkflowConnector,
    entryBody: @Composable (String, @Composable () -> Unit) -> Unit,
    fillWidth: Boolean,
    spacingAfter: androidx.compose.ui.unit.Dp,
    lineMotion: WorkflowLineMotion?,
    body: @Composable () -> Unit,
) {
    WorkflowTimelineItem(current, lineMotion, spacingAfter) {
        entryBody(current.workflowKey(index)) {
            WorkflowLineScope(lineMotion, spacingAfter) {
                WorkTimelineEntry(
                    leadingConnector = connector.before,
                    trailingConnector = connector.after,
                    throughConnector = connector.through,
                    spacingAfter = spacingAfter,
                    fillWidth = fillWidth,
                    content = body,
                )
            }
        }
    }
}

@Composable
private fun MessageMediaGroup(
    content: List<MessageContentUi>, range: IntRange, imageNumbers: List<Int>, loader: MessageImageLoader?, interactive: Boolean,
    modifier: Modifier,
) {
    val items = range.map { content[it] }
    MessageMediaStrip(items.mapIndexed { offset, block -> block.workflowKey(range.first + offset) }, modifier) { offset ->
        val index = range.first + offset
        MessageMediaCard(items[offset], imageNumbers[index], index + 1, loader, interactive)
    }
}

@Composable
private fun MessageMediaCard(block: MessageContentUi, imageNumber: Int, videoNumber: Int,
    loader: MessageImageLoader?, interactive: Boolean,
) {
    when (block) {
        is MessageContentUi.Image -> {
            val result by rememberMessageImageResult(block.image, loader)
            val display = inlineThumbnailFrame(block.image, loader, result)
            MessageImageThumbnail(block.image, imageNumber, display, compact = false,
                modifier = Modifier.traceInlineMediaDraw(display, result, loader != null), interactive = interactive && display === result)
        }
        is MessageContentUi.Video -> {
            val result by rememberMessageVideoResult(block.video, loader)
            val display = inlineThumbnailFrame(block.video, loader, result)
            MessageVideo(block.video, videoNumber, Modifier.traceInlineMediaDraw(display, result, loader != null), display, interactive && display === result)
        }
        else -> Unit
    }
}

/** Composition and drawing can happen in lookahead, before the card enters the viewport. */
@Composable
private fun Modifier.traceInlineMediaDraw(display: MessageImageLoadResult, result: MessageImageLoadResult,
    bound: Boolean,
): Modifier {
    if (!ChatGeometryTrace.active) return this
    val trace = remember { InlineMediaDrawTrace(ChatGeometryTrace.newId()) }
    val state = display.traceState()
    val borrowed = display !== result
    return drawWithContent {
        drawContent()
        if (ChatGeometryTrace.active && (trace.last != state || trace.borrowed != borrowed || trace.bound != bound)) {
            trace.last = state
            trace.borrowed = borrowed
            trace.bound = bound
            ChatGeometryTrace.sample("inline_media_draw", "group" to trace.id,
                "bound" to bound, "borrowed" to borrowed, "resolved" to result.traceState(),
                "loading" to if (state == "loading") 1 else 0, "ready" to if (state == "ready") 1 else 0,
                "unavailable" to if (state == "unavailable") 1 else 0)
        }
    }
}

private class InlineMediaDrawTrace(val id: Long) {
    var last: String? = null
    var borrowed = false
    var bound = false
}

private fun MessageImageLoadResult.traceState(): String = when (this) {
    MessageImageLoadResult.Loading -> "loading"
    MessageImageLoadResult.Unavailable -> "unavailable"
    is MessageImageLoadResult.Ready -> "ready"
}

// Run and emit from the main-thread producer. Timing includes the IO dispatch and resolver work.
private suspend inline fun traceInlineMediaLoad(kind: String, initial: MessageImageLoadResult,
    load: () -> MessageImageLoadResult,
): MessageImageLoadResult {
    if (!ChatGeometryTrace.active) return load()
    val started = System.nanoTime()
    var outcome = "failed"
    try {
        return load().also { outcome = it.traceState() }
    } catch (cancelled: CancellationException) {
        outcome = "cancelled"
        throw cancelled
    } finally {
        ChatGeometryTrace.sample("inline_media_load", "media" to kind, "initial" to initial.traceState(),
            "outcome" to outcome, "elapsed_us" to (System.nanoTime() - started) / 1_000)
    }
}

// One already displayed thumbnail per composed tile, never an original or a read capability.
// The full media value includes both owners and the complete reference (including digest).
private class InlineThumbnailFrame {
    var ready: MessageImageLoadResult.Ready? = null
    var paused = false
    var cover: MessageImageLoader.ThumbnailCover? = null
}

@Composable
internal fun HoldMessagePixels(media: Any, loader: MessageImageLoader?, display: MessageImageLoadResult) {
    if (display is MessageImageLoadResult.Ready) {
        HoldPreviewPixels(display.bitmap) { (loader as? ThumbnailPins)?.borrow(media, display.bitmap) }
    }
}

@Composable
private fun inlineThumbnailFrame(media: Any, loader: MessageImageLoader?, result: MessageImageLoadResult): MessageImageLoadResult {
    val frame = remember(media) { InlineThumbnailFrame() }
    // Input can come back one lazy layout before the row receives its loader.
    // A null binding during that handoff is NOT a failed read. Unplaced rows
    // can even skip the null binding, so also observe the old lease's cover bit.
    val returning = remember(media, loader) { frame.paused || frame.cover?.covered == true }
    val paused = loader == null && (result === MessageImageLoadResult.Loading ||
        frame.ready != null && (frame.paused || returning))
    // A real resolution, including Unavailable, always wins. Borrowed pixels
    // never enable a click (the caller requires display === result).
    val display = if (paused || returning && result === MessageImageLoadResult.Loading) frame.ready ?: result else result
    // The tile can outlive the loader's cache while a covered page is retained.
    HoldMessagePixels(media, loader, display)
    SideEffect {
        frame.ready = display as? MessageImageLoadResult.Ready
        frame.paused = paused
        frame.cover = if (frame.ready == null) null else loader?.thumbnailCover
    }
    return display
}

// A covered page cannot start another read. A mismatched owner is never a pause.
@Composable
private fun missingInlineMedia(ownerMatches: Boolean): State<MessageImageLoadResult> =
    rememberUpdatedState(if (ownerMatches && !LocalPageInputOwned.current) MessageImageLoadResult.Loading
        else MessageImageLoadResult.Unavailable)

@Composable
private fun rememberMessageImageResult(image: MessageImageUi, loader: MessageImageLoader?): State<MessageImageLoadResult> {
    val ownerMatches = image.expectedOwner == image.reference.owner
    if (loader == null || !ownerMatches) return missingInlineMedia(ownerMatches)
    val initial = loader.cached(image.expectedOwner, image.reference, CHAT_INLINE_IMAGE_EDGE)
        ?.let(MessageImageLoadResult::Ready) ?: MessageImageLoadResult.Loading
    // Key the producer itself: replacing an image must never briefly reuse the old ready bitmap
    // (and accidentally enable a click for an asset which has not yet passed validation).
    return key(image, loader) {
        produceState<MessageImageLoadResult>(initialValue = initial, image, loader) {
            // Lazy lookahead can compose the row before a shared prefetch completes.
            loader.cached(image.expectedOwner, image.reference, CHAT_INLINE_IMAGE_EDGE)?.let {
                value = MessageImageLoadResult.Ready(it)
            }
            val resolved = traceInlineMediaLoad("image", initial) {
                loader.verifiedInlineImage(image.expectedOwner, image.reference, CHAT_INLINE_IMAGE_EDGE)
                    ?.let(MessageImageLoadResult::Ready) ?: withContext(Dispatchers.IO) { loadMessageImage(image, loader, CHAT_INLINE_IMAGE_EDGE) }
            }
            if (!loader.keepPreparedPreviewOnUnavailable || resolved is MessageImageLoadResult.Ready ||
                value !is MessageImageLoadResult.Ready) value = resolved
        }
    }
}

@Composable
private fun rememberMessageVideoResult(video: MessageVideoUi, loader: MessageImageLoader?): State<MessageImageLoadResult> {
    val ownerMatches = video.expectedOwner == video.reference.owner
    if (loader == null || !ownerMatches) return missingInlineMedia(ownerMatches)
    val initial = loader.cachedVideo(video.expectedOwner, video.reference, CHAT_INLINE_VIDEO_EDGE)
        ?.let(MessageImageLoadResult::Ready) ?: MessageImageLoadResult.Loading
    return key(video, loader) {
        produceState<MessageImageLoadResult>(initialValue = initial, video, loader) {
            loader.cachedVideo(video.expectedOwner, video.reference, CHAT_INLINE_VIDEO_EDGE)?.let {
                value = MessageImageLoadResult.Ready(it)
            }
            val resolved = traceInlineMediaLoad("video", initial) {
                loader.verifiedInlineVideo(video.expectedOwner, video.reference, CHAT_INLINE_VIDEO_EDGE)
                    ?.let(MessageImageLoadResult::Ready) ?: withContext(Dispatchers.IO) { loadMessageVideo(video, loader, CHAT_INLINE_VIDEO_EDGE) }
            }
            if (!loader.keepPreparedPreviewOnUnavailable || resolved is MessageImageLoadResult.Ready ||
                value !is MessageImageLoadResult.Ready) value = resolved
        }
    }
}

/** The editor's compact 72dp call remains independent from message media geometry. */
@Composable
internal fun MessageImage(image: MessageImageUi, number: Int, loader: MessageImageLoader?, compact: Boolean = false) {
    val result by rememberMessageImageResult(image, loader)
    val display = inlineThumbnailFrame(image, loader, result)
    MessageImageThumbnail(image, number, display, compact, interactive = display === result,
        modifier = if (compact) Modifier.fillMaxWidth().height(72.dp) else Modifier.messageMediaFrame())
}

@Composable
private fun MessageImageThumbnail(
    image: MessageImageUi, number: Int, result: MessageImageLoadResult, compact: Boolean, modifier: Modifier = Modifier,
    interactive: Boolean = true,
) {
    val openPreview = LocalOpenChatMediaPreview.current
    val previewKey = messageImagePreviewKey(image)
    val ready = image.expectedOwner == image.reference.owner && (result is MessageImageLoadResult.Ready ||
        result === MessageImageLoadResult.Loading && previewKey in LocalChatMediaPreviewKeys.current)
    Box(modifier.clip(RoundedCornerShape(8.dp))
        .background(MiuixTheme.colorScheme.surfaceVariant)
        .testTag("message-image:$number")
        .clickable(enabled = interactive && ready, role = Role.Button, onClickLabel = "查看原始媒体") {
            if (interactive && ready) openPreview(previewKey)
        }, contentAlignment = Alignment.Center) {
        when (result) {
            MessageImageLoadResult.Loading -> if (compact) MessageImageStatus("…", "图片加载中", true) else Unit
            MessageImageLoadResult.Unavailable -> MessageImageStatus(if (compact) "!" else "图片不可用", "图片不可用", compact,
                Modifier.testTag("message-image-unavailable:$number"))
            is MessageImageLoadResult.Ready -> Image(result.bitmap, contentDescription = "消息图片 $number",
                modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
        }
    }
}

@Composable
private fun MessageImageStatus(label: String, description: String, compact: Boolean, modifier: Modifier = Modifier) {
    Text(label, modifier = modifier.padding(if (compact) 4.dp else 12.dp)
        .semantics { contentDescription = description },
        style = if (compact) MiuixTheme.textStyles.footnote1.copy(fontSize = 11.sp, lineHeight = 16.sp) else MiuixTheme.textStyles.body1,
        color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
}

// A square cover can fill the tile, so tint the existing play background as well.
@Composable
private fun videoPlayBackground(progress: Float = 0f): Color {
    val ordinary = Color.Black.copy(alpha = .45f)
    if (progress == 0f) return ordinary
    val accent = lerp(Color.Black, chatChromeColors().accent, .72f).copy(alpha = .78f)
    return lerp(ordinary, accent, progress)
}

@Composable
internal fun MessageVideo(video: MessageVideoUi, number: Int, modifier: Modifier = Modifier,
    result: MessageImageLoadResult = MessageImageLoadResult.Unavailable, interactive: Boolean = true) {
    val openPreview = LocalOpenChatMediaPreview.current
    val ownerMatches = video.expectedOwner == video.reference.owner
    val ready = ownerMatches && result is MessageImageLoadResult.Ready
    val appearance = videoAppearance(video)
    Box(modifier.clip(RoundedCornerShape(8.dp))
        .mediaAttachmentBackground(appearance, MiuixTheme.colorScheme.surfaceVariant)
        .testTag("message-video:$number")
        .clickable(enabled = interactive && ownerMatches, role = Role.Button, onClickLabel = "播放视频") {
            if (interactive && ownerMatches) openPreview(messageVideoPreviewKey(video))
        }, contentAlignment = Alignment.Center) {
        if (ready) Image((result as MessageImageLoadResult.Ready).bitmap, contentDescription = "消息视频缩略图 $number",
            modifier = Modifier.fillMaxSize().testTag("message-video-thumbnail:$number"), contentScale = ContentScale.Fit)
        if (ownerMatches && result !== MessageImageLoadResult.Unavailable) Icon(Icons.Filled.PlayArrow, contentDescription = "消息视频 $number，播放视频",
            modifier = Modifier.size(44.dp).background(videoPlayBackground(appearance.progress), RoundedCornerShape(50))
                .padding(7.dp).testTag("message-video-play:$number"), tint = Color.White)
        else if (!ownerMatches || result === MessageImageLoadResult.Unavailable) {
            MessageImageStatus("视频封面不可用", "视频封面不可用", false)
        }
    }
}

/** Mapper snapshots may allocate equal historical rows while only the active thought grows. */
@Composable
internal fun rememberWorkflowItem(item: MessageContentUi): MessageContentUi = remember(item) { item }

/** Borrow the admitted edit's exact sources. Rejection leaves these draft assets with the editor. */
@Composable
internal fun PendingEditMedia(text: String, media: ChatEditPreviewMedia, loader: MessageImageLoader?) {
    if (text.isNotBlank()) MessageContent(listOf(MessageContentUi.Text("edited-user", text)), loader,
        markdown = false, fillWidth = false, mediaInteractive = false,
        textBody = { item, modifier -> UserMessageText(item.text, modifier) })
    val keys = remember(media.originals, media.addedImages) {
        media.originals.mapIndexed { index, item -> item.workflowKey(index) } + media.addedImages.map { "draft:${it.id}" }
    }
    MessageMediaStrip(keys,
        Modifier.padding(top = if (text.isBlank()) 0.dp else 10.dp).testTag("pending-edit-added-images")) { index ->
        val original = media.originals.getOrNull(index)
        if (original != null) {
            val imageNumber = media.originals.take(index + 1).count { it is MessageContentUi.Image }
            MessageMediaCard(original, imageNumber, index + (if (text.isBlank()) 1 else 2), loader, interactive = false)
        } else {
            val offset = index - media.originals.size
            val image = media.addedImages[offset]
            val prepared = media.preparedAddedImages[image]
            val result = if (prepared != null) MessageImageLoadResult.Ready(prepared)
            else key(image, media.loadAddedImage) {
                produceState<MessageImageLoadResult>(MessageImageLoadResult.Loading) {
                    value = try { MessageImageLoadResult.Ready(media.loadAddedImage(image, CHAT_INLINE_IMAGE_EDGE)) }
                    catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                    catch (_: Exception) { MessageImageLoadResult.Unavailable }
                }.value
            }
            Box(Modifier.clip(RoundedCornerShape(8.dp)).background(MiuixTheme.colorScheme.surfaceVariant),
                contentAlignment = Alignment.Center) {
                when (result) {
                    MessageImageLoadResult.Loading -> Unit
                    MessageImageLoadResult.Unavailable -> MessageImageStatus("图片不可用", "图片不可用", false)
                    is MessageImageLoadResult.Ready -> Image(result.bitmap, "待发送图片 ${offset + 1}",
                        Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                }
            }
        }
    }
}

/** Match the settled bubble geometry; an unread thumbnail is only a theme-colored tile. */
@Composable
internal fun PendingDraftMedia(text: String, media: List<ChatDraftMediaTile>) {
    if (text.isNotEmpty()) UserMessageText(text)
    MessageMediaStrip(media.map { it.slotKey }, Modifier.padding(top = if (text.isEmpty()) 0.dp else 10.dp)) { index ->
        val tile = media[index]
        val bitmap = tile.cached ?: key(tile.sourceKey) {
            produceState<androidx.compose.ui.graphics.ImageBitmap?>(null) {
                if (tile.sourceKey != null) value = try { tile.load() }
                catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (_: Exception) { null }
            }.value
        }
        HoldPreviewPixels(bitmap)
        val previewKey = tile.preview?.item?.key
        val openPreview = LocalOpenChatMediaPreview.current
        val available = previewKey != null && previewKey in LocalChatMediaPreviewKeys.current
        Box(Modifier.fillMaxSize().clip(RoundedCornerShape(8.dp))
            .background(MiuixTheme.colorScheme.surfaceVariant)
            .testTag("pending-message-media:${index + 1}")
            .then(if (available && previewKey != null) Modifier.clickable(role = Role.Button,
                onClickLabel = if (tile.video) "播放视频" else "查看原始媒体") { openPreview(previewKey) }
                else Modifier), contentAlignment = Alignment.Center) {
            if (bitmap != null) {
                Image(bitmap, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                if (tile.video) Icon(Icons.Filled.PlayArrow, null,
                    Modifier.size(44.dp).background(videoPlayBackground(), RoundedCornerShape(50))
                        .padding(7.dp), tint = Color.White)
            }
        }
    }
}
