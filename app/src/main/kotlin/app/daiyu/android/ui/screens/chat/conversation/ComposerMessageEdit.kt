package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.ui.layout.ContentScale
import app.daiyu.android.ui.icons.DaiyuIcons
import app.daiyu.android.ui.screens.chat.attachments.ComposerImageAttachmentChip
import app.daiyu.android.ui.screens.chat.attachments.ComposerVideoAttachmentChip
import app.daiyu.android.ui.screens.chat.attachments.composerVideoAttachmentLabel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.ui.app.LocalAppearanceDark
import app.daiyu.android.ui.app.resolveAppearanceActions
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun ComposerCancelEdit(enabled: Boolean, onCancel: () -> Unit) =
    ComposerHeaderButton("取消编辑", "message-edit-cancel", enabled, onCancel)

@Composable
internal fun ComposerHeaderButton(label: String, tag: String, enabled: Boolean, onClick: () -> Unit) {
    val colors = resolveAppearanceActions(LocalAppearanceDark.current)
    Box(
        // Use the model chip's height so the action never changes the header's measurement.
        Modifier.widthIn(min = 72.dp).height(ComposerHeaderControlHeight)
            .testTag(tag)
            .conversationClickable(enabled = enabled, onClickLabel = label, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.widthIn(min = 72.dp).fillMaxHeight()
                .testTag("$tag-background")
                .clip(RoundedCornerShape(12.dp)).background(colors.secondaryContainer)
                .padding(horizontal = 8.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(label, color = colors.onSecondary,
                style = MiuixTheme.textStyles.footnote1.copy(fontSize = 14.sp, lineHeight = 20.sp,
                    platformStyle = androidx.compose.ui.text.PlatformTextStyle(includeFontPadding = false),
                    lineHeightStyle = androidx.compose.ui.text.style.LineHeightStyle(
                        androidx.compose.ui.text.style.LineHeightStyle.Alignment.Center,
                        androidx.compose.ui.text.style.LineHeightStyle.Trim.None)),
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** A bounded, read-only historical thumbnail, not a draft asset or a message bubble. */
@Composable
internal fun ComposerEditImageThumbnail(image: MessageImageUi, number: Int, loader: MessageImageLoader?) {
    val result by produceState<MessageImageLoadResult>(MessageImageLoadResult.Loading, image, loader) {
        value = MessageImageLoadResult.Loading
        value = withContext(Dispatchers.IO) { loadMessageImage(image, loader, 256) }
    }
    when (val current = result) {
        is MessageImageLoadResult.Ready -> Image(current.bitmap, "消息图片 $number",
            Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        MessageImageLoadResult.Loading -> Text("…", style = MiuixTheme.textStyles.footnote1,
            modifier = Modifier.testTag("message-edit-image-loading:$number").semantics { contentDescription = "图片加载中" })
        MessageImageLoadResult.Unavailable -> Text("!", style = MiuixTheme.textStyles.footnote1,
            modifier = Modifier.testTag("message-edit-image-unavailable:$number").semantics { contentDescription = "图片不可用" })
    }
}

@Composable
private fun ComposerEditVideoThumbnail(video: MessageVideoUi, number: Int, loader: MessageImageLoader?) {
    val verified = if (video.expectedOwner == video.reference.owner)
        loader?.verifiedInlineVideo(video.expectedOwner, video.reference, CHAT_INLINE_VIDEO_EDGE) else null
    val result by produceState<MessageImageLoadResult>(
        verified?.let(MessageImageLoadResult::Ready) ?: MessageImageLoadResult.Loading, video, loader,
    ) {
        value = verified?.let(MessageImageLoadResult::Ready)
            ?: withContext(Dispatchers.IO) { loadMessageVideo(video, loader, CHAT_INLINE_VIDEO_EDGE) }
    }
    ObserveComposerAttachmentVisual(result)
    when (val current = result) {
        is MessageImageLoadResult.Ready -> Image(current.bitmap, "第 $number 个视频的封面",
            Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
        else -> androidx.compose.material3.Icon(DaiyuIcons.Video,
            if (current == MessageImageLoadResult.Loading) "正在读取封面…" else "封面不可用",
            Modifier.size(18.dp).testTag("message-edit-video-cover:$number"), tint = chatChromeColors().muted)
    }
}

/** Borrow message-owned references for display only; never hand them to deletable draft hosts. */
@Composable
internal fun ComposerEditAttachments(images: List<MessageContentUi.Image>, videos: List<MessageVideoUi>,
    loader: MessageImageLoader?, enabled: Boolean = false,
    onRemoveImage: (MessageContentUi.Image) -> Unit = {},
    onRemoveVideo: (MessageVideoUi) -> Unit = {}) {
    if (images.isEmpty() && videos.isEmpty()) return
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
        .padding(horizontal = 14.dp, vertical = 8.dp).testTag("message-edit-attachments"),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        images.forEachIndexed { index, item ->
            key(item.image, loader) {
                val reference = item.image.reference
                val number = index + 1
                ComposerImageAttachmentChip(number,
                    "图片 $number · ${reference.width} × ${reference.height}",
                    removable = enabled, onRemove = { onRemoveImage(item) },
                    modifier = Modifier.testTag("message-edit-image:$index"),
                    thumbnailModifier = Modifier.testTag("message-edit-image-thumbnail:$index"),
                    removeModifier = Modifier.testTag("message-edit-image-remove:$index"),
                ) { ComposerEditImageThumbnail(item.image, number, loader) }
            }
        }
        videos.forEachIndexed { index, video ->
            key(video, loader) {
                val number = index + 1
                ComposerVideoAttachmentChip(number, composerVideoAttachmentLabel(number, video.reference.durationMs),
                    direct = video.expectedOwner == video.reference.owner && canDirectVideo(video.reference.mime, video.reference.bytes),
                    removable = enabled, onRemove = { onRemoveVideo(video) },
                    modifier = Modifier.testTag("message-edit-video:$index"),
                    thumbnailModifier = Modifier.testTag("message-edit-video-thumbnail:$index"),
                    removeModifier = Modifier.testTag("message-edit-video-remove:$index"),
                ) { ComposerEditVideoThumbnail(video, number, loader) }
            }
        }
    }
}
