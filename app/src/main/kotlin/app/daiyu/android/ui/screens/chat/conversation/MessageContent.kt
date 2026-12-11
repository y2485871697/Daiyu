package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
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
import app.daiyu.android.ui.media.LocalOpenChatMediaPreview
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** The list is authoritative: only adjacent media share a layout; no source crosses text/tools/thoughts. */
@Composable
internal fun MessageContent(
    content: List<MessageContentUi>,
    actions: ChatScreenActions,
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
    val singleImage = remember(content) { content.count { it is MessageContentUi.Image } == 1 }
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
    val connectors = timelineIndices.zip(visibleConnectors).toMap()
    val lineMotions = rememberWorkflowLineMotions(content, timelineIndices, workflowTimeline)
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
            key(block.workflowKey(index)) {
                if (block is MessageContentUi.Tool) {
                    key(block.step.renderKey) {
                        // Keep the dedicated interaction's callsite while a prior thought closes.
                        val dedicated = dedicatedTool(block.step)
                        if (visible && !dedicated) SpacedMessageEntry(index, content, (connectors[index] ?: WorkflowConnector(false, false, false)), entryBody, fillWidth, lastVisibleIndex = visibleIndices.lastOrNull() ?: -1, lineMotion = lineMotions[index]) {
                            WorkStepRow(block.step, showConnector = (connectors[index] ?: WorkflowConnector(false, false, false)).after, toolContent = toolContent, flowRunning = flowRunning)
                        }
                    }
                } else if (visible && (block !is MessageContentUi.Text || block.text.isNotBlank())) {
                    SpacedMessageEntry(index, content, (connectors[index] ?: WorkflowConnector(false, false, false)), entryBody, fillWidth, lastIndex = range.last, lastVisibleIndex = visibleIndices.lastOrNull() ?: -1, lineMotion = lineMotions[index]) {
                        when (block) {
                            is MessageContentUi.Text -> textBody(block, Modifier.testTag("message-content-text:$index")
                                .then(if (workflowTimeline) Modifier.padding(start = 18.dp) else Modifier))
                            is MessageContentUi.Reasoning -> reasoningBody(block.reported, (connectors[index] ?: WorkflowConnector(false, false, false)).after)
                            is MessageContentUi.Image, is MessageContentUi.Video -> MessageMediaGroup(
                                content, range, imageNumbers, imageLoader, mediaInteractive, singleImage,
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

@Composable
private fun SpacedMessageEntry(
    index: Int, content: List<MessageContentUi>, connector: WorkflowConnector,
    entryBody: @Composable (String, @Composable () -> Unit) -> Unit,
    fillWidth: Boolean,
    lastIndex: Int = index,
    lastVisibleIndex: Int = content.lastIndex,
    lineMotion: WorkflowLineMotion? = null,
    body: @Composable () -> Unit,
) {
    val current = content[index]
    val spacingAfter = if (lastIndex < lastVisibleIndex) 10.dp else 0.dp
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
    singleImage: Boolean, modifier: Modifier,
) {
    val items = range.map { content[it] }
    // The load state lives under the same source key as the thumbnail, not its grid position.
    val results = items.mapIndexed { offset, block ->
        key(block.workflowKey(range.first + offset)) {
            when (block) {
                is MessageContentUi.Image -> rememberMessageImageResult(block.image, loader).value
                is MessageContentUi.Video -> rememberMessageVideoResult(block.video, loader).value
                else -> null
            }
        }
    }
    val standalone = if (singleImage) items.singleOrNull() as? MessageContentUi.Image else null
    if (standalone != null) {
        Box(modifier.traceInlineMediaDraw(results)) {
            MessageImageThumbnail(standalone.image, imageNumbers[range.first], checkNotNull(results.single()),
                compact = false, modifier = Modifier.standaloneImageSize(), interactive = interactive, thumbnailCard = true)
        }
        return
    }
    val aspects = items.map {
        when (it) {
            is MessageContentUi.Image -> imageAspect(it.image, loader)
            is MessageContentUi.Video -> referenceAspectRatio(it.video.reference.width, it.video.reference.height)
            else -> null
        }
    }
    MessageMediaGrid(aspects, items.mapIndexed { offset, block -> block.workflowKey(range.first + offset) },
        modifier.traceInlineMediaDraw(results)) { offset ->
        when (val block = items[offset]) {
            is MessageContentUi.Image -> MessageImageThumbnail(block.image, imageNumbers[range.first + offset],
                results[offset] ?: MessageImageLoadResult.Unavailable, compact = false, interactive = interactive)
            is MessageContentUi.Video -> MessageVideo(block.video, range.first + offset + 1,
                result = results[offset] ?: MessageImageLoadResult.Unavailable, interactive = interactive)
            else -> Unit
        }
    }
}

/** A draw receipt is not a viewport receipt: lazy-layout lookahead may draw offscreen. */
@Composable
private fun Modifier.traceInlineMediaDraw(results: List<MessageImageLoadResult?>): Modifier {
    if (!ChatGeometryTrace.active) return this
    val trace = remember { InlineMediaDrawTrace(ChatGeometryTrace.newId()) }
    val states = results.map { it?.traceState() }
    return drawWithContent {
        drawContent()
        if (ChatGeometryTrace.active && trace.last != states) {
            trace.last = states
            ChatGeometryTrace.sample("inline_media_draw", "group" to trace.id,
                "loading" to states.count { it == "loading" }, "ready" to states.count { it == "ready" },
                "unavailable" to states.count { it == "unavailable" })
        }
    }
}

private class InlineMediaDrawTrace(val id: Long) {
    var last: List<String?>? = null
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

@Composable
private fun rememberMessageImageResult(image: MessageImageUi, loader: MessageImageLoader?): State<MessageImageLoadResult> {
    val initial = if (loader == null || image.expectedOwner != image.reference.owner)
        MessageImageLoadResult.Unavailable else loader.cached(image.expectedOwner, image.reference, CHAT_INLINE_IMAGE_EDGE)
            ?.let(MessageImageLoadResult::Ready) ?: MessageImageLoadResult.Loading
    // Key the producer itself: replacing an image must never briefly reuse the old ready bitmap
    // (and accidentally enable a click for an asset which has not yet passed validation).
    return key(image, loader) {
        produceState<MessageImageLoadResult>(initialValue = initial, image, loader) {
            // Lazy lookahead can compose the row before a shared prefetch completes.
            loader?.cached(image.expectedOwner, image.reference, CHAT_INLINE_IMAGE_EDGE)?.let {
                value = MessageImageLoadResult.Ready(it)
            }
            value = traceInlineMediaLoad("image", initial) {
                loader?.verifiedInlineImage(image.expectedOwner, image.reference, CHAT_INLINE_IMAGE_EDGE)
                    ?.let(MessageImageLoadResult::Ready) ?: withContext(Dispatchers.IO) { loadMessageImage(image, loader, CHAT_INLINE_IMAGE_EDGE) }
            }
        }
    }
}

@Composable
private fun rememberMessageVideoResult(video: MessageVideoUi, loader: MessageImageLoader?): State<MessageImageLoadResult> {
    val initial = if (loader == null || video.expectedOwner != video.reference.owner)
        MessageImageLoadResult.Unavailable else loader.cachedVideo(video.expectedOwner, video.reference, 1024)
            ?.let(MessageImageLoadResult::Ready) ?: MessageImageLoadResult.Loading
    return key(video, loader) {
        produceState<MessageImageLoadResult>(initialValue = initial, video, loader) {
            loader?.cachedVideo(video.expectedOwner, video.reference, 1024)?.let {
                value = MessageImageLoadResult.Ready(it)
            }
            value = traceInlineMediaLoad("video", initial) {
                loader?.verifiedInlineVideo(video.expectedOwner, video.reference, 1024)
                    ?.let(MessageImageLoadResult::Ready) ?: withContext(Dispatchers.IO) { loadMessageVideo(video, loader, 1024) }
            }
        }
    }
}

internal fun referenceAspectRatio(width: Int, height: Int): Float? =
    if (width > 0 && height > 0) width.toFloat() / height else null

private fun imageAspect(image: MessageImageUi, loader: MessageImageLoader?): Float? =
    loader?.imageAspect(image) ?: referenceAspectRatio(image.reference.width, image.reference.height)

private fun Modifier.standaloneImageSize() = width(108.dp).aspectRatio(3f / 4f)

/** The editor's compact 72dp call remains independent from message media geometry. */
@Composable
internal fun MessageImage(image: MessageImageUi, number: Int, loader: MessageImageLoader?, compact: Boolean = false) {
    val result by rememberMessageImageResult(image, loader)
    if (compact) {
        MessageImageThumbnail(image, number, result, compact = true,
            modifier = Modifier.fillMaxWidth().height(72.dp))
    } else {
        MessageImageThumbnail(image, number, result, compact = false,
            modifier = Modifier.standaloneImageSize(), thumbnailCard = true)
    }
}

@Composable
private fun MessageImageThumbnail(
    image: MessageImageUi, number: Int, result: MessageImageLoadResult, compact: Boolean, modifier: Modifier = Modifier,
    interactive: Boolean = true, thumbnailCard: Boolean = false,
) {
    val openPreview = LocalOpenChatMediaPreview.current
    val ready = result is MessageImageLoadResult.Ready && image.expectedOwner == image.reference.owner
    Box(modifier.clip(RoundedCornerShape(8.dp))
        .then(if (ready && !thumbnailCard) Modifier else Modifier.background(MiuixTheme.colorScheme.surfaceVariant))
        .testTag("message-image:$number")
        .clickable(enabled = interactive && ready, role = Role.Button, onClickLabel = "查看原始媒体") {
            if (interactive && ready) openPreview(messageImagePreviewKey(image))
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

@Composable
internal fun MessageVideo(video: MessageVideoUi, number: Int, modifier: Modifier = Modifier,
    result: MessageImageLoadResult = MessageImageLoadResult.Unavailable, interactive: Boolean = true) {
    val openPreview = LocalOpenChatMediaPreview.current
    val ownerMatches = video.expectedOwner == video.reference.owner
    val ready = ownerMatches && result is MessageImageLoadResult.Ready
    Box(modifier.clip(RoundedCornerShape(8.dp))
        .then(if (ready) Modifier else Modifier.background(MiuixTheme.colorScheme.surfaceVariant))
        .testTag("message-video:$number")
        .clickable(enabled = interactive && ownerMatches, role = Role.Button, onClickLabel = "播放视频") {
            if (interactive && ownerMatches) openPreview(messageVideoPreviewKey(video))
        }, contentAlignment = Alignment.Center) {
        if (ready) Image((result as MessageImageLoadResult.Ready).bitmap, contentDescription = "消息视频缩略图 $number",
            modifier = Modifier.fillMaxSize().testTag("message-video-thumbnail:$number"), contentScale = ContentScale.Fit)
        if (ready) Icon(Icons.Filled.PlayArrow, contentDescription = "消息视频 $number，播放视频",
            modifier = Modifier.size(44.dp).background(Color.Black.copy(alpha = 0.45f), RoundedCornerShape(50))
                .padding(7.dp).testTag("message-video-play:$number"), tint = Color.White)
        else if (!ownerMatches || result === MessageImageLoadResult.Unavailable) {
            MessageImageStatus("视频封面不可用", "视频封面不可用", false)
        } else {
            MessageImageStatus("视频封面加载中…", "视频封面加载中", false)
        }
    }
}

/** Mapper snapshots may allocate equal historical rows while only the active thought grows. */
@Composable
internal fun rememberWorkflowItem(item: MessageContentUi): MessageContentUi = remember(item) { item }

/** Borrow the admitted edit's exact sources. Rejection leaves these draft assets with the editor. */
@Composable
internal fun PendingEditMedia(text: String, media: ChatEditPreviewMedia, actions: ChatScreenActions, loader: MessageImageLoader?) {
    val content = remember(text, media.originals) {
        listOfNotNull(text.takeIf { it.isNotBlank() }?.let { MessageContentUi.Text("edited-user", it) }) + media.originals
    }
    if (content.isNotEmpty()) MessageContent(content, actions, loader, markdown = false, fillWidth = false,
        mediaInteractive = false, textBody = { item, modifier -> UserMessageText(item.text, modifier) })
    val previews = media.addedImages.map { image ->
        val prepared = media.preparedAddedImages[image]
        if (prepared != null) MessageImageLoadResult.Ready(prepared)
        else key(image, media.loadAddedImage) {
            produceState<MessageImageLoadResult>(MessageImageLoadResult.Loading) {
                value = try { MessageImageLoadResult.Ready(media.loadAddedImage(image, 384)) }
                catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (_: Exception) { MessageImageLoadResult.Unavailable }
            }.value
        }
    }
    if (previews.isNotEmpty()) MessageMediaGrid(media.addedImages.map { referenceAspectRatio(it.width, it.height) }, media.addedImages.map { it.id },
        Modifier.padding(top = if (content.isEmpty()) 0.dp else 10.dp).testTag("pending-edit-added-images")) { index ->
        Box(Modifier.clip(RoundedCornerShape(8.dp)), contentAlignment = Alignment.Center) {
            when (val result = previews[index]) {
                MessageImageLoadResult.Loading -> MessageImageStatus("图片加载中…", "图片加载中", false)
                MessageImageLoadResult.Unavailable -> MessageImageStatus("图片不可用", "图片不可用", false)
                is MessageImageLoadResult.Ready -> Image(result.bitmap, "待发送图片 ${index + 1}",
                    Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
            }
        }
    }
}
