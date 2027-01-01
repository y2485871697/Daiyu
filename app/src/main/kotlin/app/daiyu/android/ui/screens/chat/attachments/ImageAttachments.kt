package app.daiyu.android.ui.screens.chat.attachments

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import app.daiyu.android.ui.haptics.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import app.daiyu.android.diagnostics.RuntimeDiagnostics
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.ui.icons.DaiyuIcons
import app.daiyu.android.ui.screens.chat.conversation.ChatIconButton
import app.daiyu.android.ui.screens.chat.conversation.chatChromeColors
import app.daiyu.android.ui.components.DaiyuDialog as Dialog
import androidx.compose.ui.window.DialogProperties
import app.daiyu.android.R
import app.daiyu.android.media.ImageAttachment
import app.daiyu.android.ui.media.DraftThumbnailCache
import app.daiyu.android.ui.media.HoldPreviewPixels
import app.daiyu.android.media.ImageAttachmentFailure
import app.daiyu.android.ui.media.ChatMediaPreviewDialog
import app.daiyu.android.ui.media.ChatMediaPreviewItem
import app.daiyu.android.ui.media.ChatMediaPreviewOriginal
import app.daiyu.android.ui.media.chatMediaPreviewSelection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text
import app.daiyu.android.ui.haptics.miuix.TextButton
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** Host callbacks for image selection, preview and removal actions. */
data class ImageAttachmentsActions(
    val onSelect: (ImageAttachmentDraft) -> Unit,
    val onPreview: (ImageAttachmentItemKey) -> Unit,
    val onRemove: (ImageAttachmentItemKey) -> Unit,
    val onDismissPreview: (ImageAttachmentItemKey) -> Unit,
    val openOriginal: suspend (ImageAttachment) -> ChatMediaPreviewOriginal? = { null },
)

/**
 * Load app-owned image data, not the original picker URI. Called on Dispatchers.IO, with a bounded
 * edge (thumbnail sizes for inline tiles, up to 4096 for the shared viewer); may throw. The host/cache owns the ImageBitmap
 * and must not recycle it while displayed. No destructive bitmap disposal is done by this UI.
 */
typealias ImageAttachmentPreviewLoader = suspend (ImageAttachment, Int) -> ImageBitmap

// Keep the public loader type and all custom loaders unchanged. Pinning a
// displayed result is a synchronous identity check, never a second decode.
internal class DraftImageLoader(
    private val cache: DraftThumbnailCache<ImageAttachment>,
    private val load: ImageAttachmentPreviewLoader,
) : ImageAttachmentPreviewLoader {
    override suspend fun invoke(image: ImageAttachment, edge: Int) = load(image, edge)
    fun borrow(image: ImageAttachment, bitmap: ImageBitmap) = cache.borrow(image, bitmap)
}

@Composable
internal fun HoldDraftImage(load: ImageAttachmentPreviewLoader, image: ImageAttachment, bitmap: ImageBitmap) {
    HoldPreviewPixels(bitmap) { (load as? DraftImageLoader)?.borrow(image, bitmap) }
}

/**
 * Displays image attachment status, thumbnails and previews, delegating actions to the host.
 * The host collects ImageAttachmentsState.state and supplies actions.
 */
@Composable
fun ImageAttachments(
    state: ImageAttachmentsUiState,
    actions: ImageAttachmentsActions,
    loadPreview: ImageAttachmentPreviewLoader,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    compact: Boolean = false,
    numberOffset: Int = 0,
    trailingChips: (@Composable () -> Unit)? = null,
) {
    app.daiyu.android.ui.screens.chat.conversation.ObserveComposerAttachmentVisual(state.items)
    val published = remember { arrayOf<ImageAttachmentsUiState?>(null) }
    SideEffect {
        val previous = published[0]
        if (compact && (previous?.draft != state.draft || previous?.items != state.items)) {
            RuntimeDiagnostics.composerAttachments(RuntimeDiagnostics.AttachmentKind.IMAGE,
                RuntimeDiagnostics.AttachmentPhase.PUBLISHED, state.draft.owner.toString(), state.draft.revision,
                before = previous?.items.orEmpty().map { it.key.toString() }, after = state.items.map { it.key.toString() },
                visible = state.items.isNotEmpty())
            published[0] = state
        }
    }
    val colors = MiuixTheme.colorScheme
    if (!compact || state.items.isNotEmpty() || state.selection != null || state.submission != null || trailingChips != null) Column(
        modifier.fillMaxWidth().then(if (compact) Modifier.padding(horizontal = 13.dp, vertical = 6.dp) else Modifier)
            .testTag("image_attachments"), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (!compact) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.image_attachments_title, state.ready.size),
                modifier = Modifier.weight(1f), style = MiuixTheme.textStyles.footnote1,
                color = colors.onSurfaceVariantSummary)
            TextButton(text = stringResource(R.string.image_attachments_select),
                onClick = { actions.onSelect(state.draft) }, enabled = enabled && state.canSelect,
                modifier = Modifier.heightIn(min = 48.dp).testTag("image_attachments_select"))
        }
        val failed = state.items.filterIsInstance<ImageAttachmentItem.Failed>()
        if (failed.isNotEmpty()) {
            val reasons = failed.map { it.failure }.distinct().map { failureText(it) }.distinct()
            StatusText(stringResource(R.string.image_batch_failed, failed.size, reasons.joinToString("；")),
                "image_batch_failed")
        }
        if (state.selection != null) {
            StatusText(stringResource(R.string.image_attachments_selecting), "image_attachments_selecting")
        }
        if (!compact && state.items.isEmpty() && trailingChips == null) {
            Text(stringResource(R.string.image_attachments_empty), style = MiuixTheme.textStyles.footnote1,
                color = colors.onSurfaceVariantSummary, modifier = Modifier.padding(bottom = 4.dp))
        } else if (state.items.isNotEmpty() || trailingChips != null) {
            androidx.compose.foundation.lazy.LazyRow(Modifier.fillMaxWidth().testTag("image_attachments_strip"),
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(state.items.size, key = { index -> (state.items[index] as? ImageAttachmentItem.Ready)?.attachment?.id ?: state.items[index].key.id }) { index ->
                    val item = state.items[index]
                    AttachmentTile(item, numberOffset + index + 1, enabled && state.canRemove(item.key), actions, loadPreview, compact)
                }
                if (trailingChips != null) item { Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { trailingChips() } }
            }
        }
    }
    state.ready.firstOrNull { it.key == state.preview }?.let { item ->
        key(item.key) {
            if (compact) ComposerImageAttachmentPreview(state, item, actions, loadPreview, numberOffset)
            else ImageAttachmentPreview(item, actions, loadPreview)
        }
    }
}

/** Pure presentation shared by draft assets and borrowed historical references.
 * The thumbnail slot owns loading; this chip never imports, copies or deletes any asset. */
@Composable
internal fun ComposerImageAttachmentChip(
    number: Int,
    label: String,
    removable: Boolean,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier,
    thumbnailModifier: Modifier = Modifier,
    labelModifier: Modifier = Modifier,
    removeModifier: Modifier = Modifier,
    thumbnail: @Composable () -> Unit,
) {
    val chrome = chatChromeColors()
    Row(modifier.width(188.dp).height(44.dp).clip(RoundedCornerShape(12.dp))
        .background(chrome.accent.copy(alpha = .08f)).padding(4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(Modifier.size(36.dp).clip(RoundedCornerShape(8.dp)).then(thumbnailModifier),
            contentAlignment = Alignment.Center) { thumbnail() }
        Text(label, Modifier.weight(1f).then(labelModifier), fontSize = 10.sp, lineHeight = 14.sp,
            color = chrome.text, maxLines = 2, overflow = TextOverflow.Ellipsis)
        ChatIconButton(DaiyuIcons.Close, stringResource(R.string.image_attachments_remove_number, number),
            onRemove, Modifier.size(24.dp).then(removeModifier),
            enabled = removable, iconSize = 12.dp, tint = chrome.muted)
    }
}

@Composable
private fun AttachmentTile(
    item: ImageAttachmentItem,
    number: Int,
    removable: Boolean,
    actions: ImageAttachmentsActions,
    loadPreview: ImageAttachmentPreviewLoader,
    compact: Boolean,
) {
    val colors = MiuixTheme.colorScheme
    val previewLabel = stringResource(R.string.image_attachments_preview_number, number)
    if (compact) {
        val view = androidx.compose.ui.platform.LocalView.current
        val previewModifier = if (item is ImageAttachmentItem.Ready) Modifier.clickable(
            interactionSource = remember { MutableInteractionSource() }, indication = null,
            role = Role.Button, onClickLabel = previewLabel, onClick = {
                app.daiyu.android.diagnostics.DraftAttachmentImeTrace.record("preview_tap kind=image", view)
                actions.onPreview(item.key)
            },
        ) else Modifier
        ComposerImageAttachmentChip(
            number = number,
            label = when (item) {
                is ImageAttachmentItem.Ready -> "图片 $number · ${item.attachment.width} × ${item.attachment.height}"
                is ImageAttachmentItem.Importing -> stringResource(R.string.image_attachments_importing)
                is ImageAttachmentItem.Failed -> failureText(item.failure)
            },
            removable = removable, onRemove = { actions.onRemove(item.key) },
            modifier = Modifier.testTag("image_attachments_item:${item.key.id}").then(previewModifier),
            thumbnailModifier = previewModifier.testTag("image_attachments_thumbnail:${item.key.id}"),
            labelModifier = when (item) {
                is ImageAttachmentItem.Importing -> Modifier.testTag("image_attachments_importing:${item.key.id}")
                is ImageAttachmentItem.Failed -> Modifier.testTag("image_attachments_failed:${item.key.id}")
                else -> Modifier
            },
            removeModifier = Modifier.testTag("image_attachments_remove:${item.key.id}"),
        ) {
            if (item is ImageAttachmentItem.Ready) AttachmentImage(item, loadPreview, 256, previewLabel, ContentScale.Crop, compact = true)
            else androidx.compose.material3.Icon(DaiyuIcons.Image, null, Modifier.size(18.dp), tint = chatChromeColors().accent)
        }
        return
    }
    Column(Modifier.width(144.dp).clip(RoundedCornerShape(12.dp)).background(colors.surfaceContainerHigh)
        .testTag("image_attachments_item:${item.key.id}")) {
        val previewModifier = if (item is ImageAttachmentItem.Ready) Modifier.clickable(
            interactionSource = remember { MutableInteractionSource() }, indication = null,
            role = Role.Button, onClickLabel = previewLabel, onClick = { actions.onPreview(item.key) },
        ) else Modifier
        Box(Modifier.fillMaxWidth().height(96.dp).then(previewModifier)
            .testTag("image_attachments_thumbnail:${item.key.id}"), contentAlignment = Alignment.Center) {
            when (item) {
                is ImageAttachmentItem.Importing -> StatusText(stringResource(R.string.image_attachments_importing), "image_attachments_importing:${item.key.id}")
                is ImageAttachmentItem.Failed -> StatusText(failureText(item.failure), "image_attachments_failed:${item.key.id}")
                is ImageAttachmentItem.Ready -> AttachmentImage(item, loadPreview, 256, previewLabel, ContentScale.Crop)
            }
        }
        if (item is ImageAttachmentItem.Ready) {
            Text("${item.attachment.width} × ${item.attachment.height}", style = MiuixTheme.textStyles.footnote1,
                color = colors.onSurfaceVariantSummary, modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        TextButton(text = stringResource(R.string.image_attachments_remove_number, number),
            onClick = { actions.onRemove(item.key) }, enabled = removable,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("image_attachments_remove:${item.key.id}"))
    }
}

private sealed interface PreviewResult {
    data object Loading : PreviewResult
    data class Loaded(val bitmap: ImageBitmap) : PreviewResult
    data object Failed : PreviewResult
}

@Composable
private fun AttachmentImage(
    item: ImageAttachmentItem.Ready,
    loadPreview: ImageAttachmentPreviewLoader,
    maxEdge: Int,
    description: String,
    contentScale: ContentScale,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    val loader by rememberUpdatedState(loadPreview)
    var attempt by remember(item.attachment) { mutableStateOf(0) }
    val result by produceState<PreviewResult>(PreviewResult.Loading, item.attachment, maxEdge, attempt) {
        value = PreviewResult.Loading
        value = try {
            PreviewResult.Loaded(withContext(Dispatchers.IO) { loader(item.attachment, maxEdge) })
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            PreviewResult.Failed
        }
    }
    app.daiyu.android.ui.screens.chat.conversation.ObserveComposerAttachmentVisual(result)
    when (val current = result) {
        PreviewResult.Loading -> if (compact) androidx.compose.material3.Icon(DaiyuIcons.Image,
            stringResource(R.string.image_attachments_preview_loading),
            Modifier.size(18.dp).testTag("image_attachments_preview_loading:${item.key.id}"), tint = chatChromeColors().muted)
        else StatusText(stringResource(R.string.image_attachments_preview_loading), "image_attachments_preview_loading:${item.key.id}")
        PreviewResult.Failed -> if (compact) ChatIconButton(DaiyuIcons.Retry,
            stringResource(R.string.image_attachments_retry_preview), { attempt++ },
            Modifier.size(24.dp).testTag("image_attachments_preview_failed:${item.key.id}"),
            iconSize = 14.dp, tint = chatChromeColors().muted)
        else Column(horizontalAlignment = Alignment.CenterHorizontally) {
            StatusText(stringResource(R.string.image_attachments_preview_failed), "image_attachments_preview_failed:${item.key.id}")
            TextButton(text = stringResource(R.string.image_attachments_retry_preview),
                onClick = { attempt++ }, modifier = Modifier.heightIn(min = 48.dp))
        }
        is PreviewResult.Loaded -> {
            HoldDraftImage(loadPreview, item.attachment, current.bitmap)
            Image(current.bitmap, contentDescription = description,
                modifier = modifier.fillMaxSize().testTag("image_attachments_preview_loaded:${item.key.id}"), contentScale = contentScale)
        }
    }
}

@Composable
private fun ComposerImageAttachmentPreview(
    state: ImageAttachmentsUiState,
    opened: ImageAttachmentItem.Ready,
    actions: ImageAttachmentsActions,
    loadPreview: ImageAttachmentPreviewLoader,
    numberOffset: Int,
) {
    val selection = remember(opened.key) {
        val gallery = state.ready.mapIndexed { index, item ->
            ChatMediaPreviewItem(
                key = item.key.id, mimeType = item.attachment.mime,
                displayName = "图片 ${numberOffset + index + 1}",
                loadImage = { edge -> loadPreview(item.attachment, edge) },
                openOriginal = { actions.openOriginal(item.attachment) },
            )
        }
        checkNotNull(chatMediaPreviewSelection(gallery, opened.key.id))
    }
    ChatMediaPreviewDialog(selection, draftPreviewKind = "image") { actions.onDismissPreview(opened.key) }
}

/** Full-screen fitted preview with bounded zoom/pan. Original persisted image is never altered. */
@Composable
private fun ImageAttachmentPreview(
    item: ImageAttachmentItem.Ready,
    actions: ImageAttachmentsActions,
    loadPreview: ImageAttachmentPreviewLoader,
) {
    val colors = MiuixTheme.colorScheme
    var zoom by remember(item.key) { mutableStateOf(1f) }
    var pan by remember(item.key) { mutableStateOf(Offset.Zero) }
    Dialog(onDismissRequest = { actions.onDismissPreview(item.key) }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxSize().background(colors.background).testTag("image_attachments_preview")) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.image_attachments_preview), modifier = Modifier.weight(1f), style = MiuixTheme.textStyles.title3)
                TextButton(text = stringResource(R.string.image_attachments_close),
                    onClick = { actions.onDismissPreview(item.key) }, modifier = Modifier.heightIn(min = 48.dp)
                        .testTag("image_attachments_close_preview"))
            }
            Text(stringResource(R.string.image_attachments_preview_size, item.attachment.width, item.attachment.height),
                modifier = Modifier.padding(horizontal = 16.dp), color = colors.onSurfaceVariantSummary,
                style = MiuixTheme.textStyles.footnote1)
            Box(Modifier.weight(1f).fillMaxWidth().clip(RoundedCornerShape(12.dp))
                .pointerInput(item.key) {
                    detectTransformGestures { _, delta, scale, _ ->
                        zoom = (zoom * scale).coerceIn(1f, 5f)
                        val maxX = size.width * (zoom - 1f) / 2f
                        val maxY = size.height * (zoom - 1f) / 2f
                        pan = Offset((pan.x + delta.x).coerceIn(-maxX, maxX), (pan.y + delta.y).coerceIn(-maxY, maxY))
                    }
                }, contentAlignment = Alignment.Center) {
                AttachmentImage(item, loadPreview, 2048, stringResource(R.string.image_attachments_preview), ContentScale.Fit,
                    Modifier.graphicsLayer { scaleX = zoom; scaleY = zoom; translationX = pan.x; translationY = pan.y })
            }
            TextButton(text = stringResource(R.string.image_attachments_reset_zoom),
                onClick = { zoom = 1f; pan = Offset.Zero }, modifier = Modifier.align(Alignment.CenterHorizontally).heightIn(min = 48.dp))
        }
    }
}

@Composable
private fun StatusText(text: String, tag: String) {
    Text(text, modifier = Modifier.padding(8.dp).testTag(tag).semantics { liveRegion = LiveRegionMode.Polite },
        style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
}

@Composable
private fun failureText(failure: ImageAttachmentFailure): String = stringResource(when (failure) {
    ImageAttachmentFailure.SOURCE_UNAVAILABLE -> R.string.image_attachments_error_source
    ImageAttachmentFailure.UNSUPPORTED_IMAGE -> R.string.image_attachments_error_type
    ImageAttachmentFailure.INVALID_IMAGE, ImageAttachmentFailure.CORRUPT -> R.string.image_attachments_error_invalid
    ImageAttachmentFailure.TOO_LARGE -> R.string.image_attachments_error_size
    ImageAttachmentFailure.TOO_MANY -> R.string.image_attachments_error_count
    ImageAttachmentFailure.MODEL_UNSUPPORTED -> R.string.image_attachments_error_model
    ImageAttachmentFailure.CANCELLED -> R.string.image_attachments_error_cancelled
    ImageAttachmentFailure.MISSING -> R.string.image_attachments_error_missing
    ImageAttachmentFailure.OWNER_MISMATCH, ImageAttachmentFailure.STORAGE -> R.string.image_attachments_error_storage
})
