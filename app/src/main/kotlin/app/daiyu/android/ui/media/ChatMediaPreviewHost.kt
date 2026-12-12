package app.daiyu.android.ui.media

import android.os.Build
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.CircularProgressIndicator
import top.yukonga.miuix.kmp.basic.Icon
import app.daiyu.android.ui.haptics.miuix.IconButton
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** 承载聊天媒体预览，原始数据通过媒体所属对象提供的授权接口读取。 */
@Composable
internal fun ChatMediaPreviewHost(
    gallery: List<ChatMediaPreviewItem>,
    previewOwner: Any? = Unit,
    pendingGalleries: List<List<ChatMediaPreviewItem>> = emptyList(),
    content: @Composable () -> Unit,
) {
    val pageActive = app.daiyu.android.ui.navigation.LocalPageContentActive.current
    val routeCurrent = app.daiyu.android.ui.navigation.LocalPageInputOwned.current
    var selection by remember(previewOwner) { mutableStateOf<ChatMediaPreviewSelection?>(null) }
    var pendingSelection by remember(previewOwner) { mutableStateOf<ChatMediaPreviewSelection?>(null) }
    val currentGallery by rememberUpdatedState(gallery)
    val currentPendingGalleries by rememberUpdatedState(pendingGalleries)
    val pendingKeys = remember(pendingGalleries) { pendingGalleries.flatten().mapTo(hashSetOf()) { it.key } }
    val availableKeys = remember(gallery, pendingKeys) { gallery.mapTo(pendingKeys.toMutableSet()) { it.key } }
    CompositionLocalProvider(LocalChatMediaPreviewKeys provides availableKeys, LocalOpenChatMediaPreview provides { requestedKey ->
        if (routeCurrent && pageActive) {
            val pending = currentPendingGalleries.firstOrNull { group -> group.any { it.key == requestedKey } }
            pendingSelection = pending?.let { chatMediaPreviewSelection(it, requestedKey) }
            selection = if (pendingSelection == null) chatMediaPreviewSelection(currentGallery, requestedKey) else null
        }
    }) {
        // Deliberately no layout wrapper: the caller retains its parent layout scope.
        content()
    }
    // Drop draft sources when the row is rejected, removed or replaced by the saved message.
    val activePending = pendingSelection?.takeIf { opened -> opened.gallery.all { it.key in pendingKeys } }
    LaunchedEffect(routeCurrent, activePending) {
        if (!routeCurrent) selection = null
        if (!routeCurrent || activePending == null) pendingSelection = null
    }
    (activePending ?: selection)?.takeIf { routeCurrent }?.let { opened ->
        key(opened) {
            ChatMediaPreviewDialog(opened) { selection = null; pendingSelection = null }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ChatMediaPreviewDialog(selection: ChatMediaPreviewSelection,
    onSaveDocument: ((ChatMediaPreviewItem) -> Boolean)? = null,
    draftPreviewKind: String? = null, onDismiss: () -> Unit) {
    val hostView = LocalView.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sources = selection.gallery
    val pagerState = rememberPagerState(initialPage = selection.initialIndex, pageCount = { sources.size })
    val currentPage = pagerState.currentPage
    val item = sources[currentPage]
    var transform by remember(currentPage) { mutableStateOf(ChatMediaPreviewTransform()) }
    var transforming by remember(currentPage) { mutableStateOf(false) }
    var landscape by remember(currentPage) { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var documentItem by remember { mutableStateOf<ChatMediaPreviewItem?>(null) }

    fun reportSaved(success: Boolean) {
        Toast.makeText(context, if (success) "已保存原件" else "保存失败，请重试", Toast.LENGTH_SHORT).show()
    }

    val documentLauncher = rememberLauncherForActivityResult(
        contract = remember(item.mimeType) { ActivityResultContracts.CreateDocument(item.mimeType) },
    ) { uri ->
        val originalItem = documentItem
        documentItem = null
        if (uri == null || originalItem == null) {
            saving = false
        } else {
            scope.launch {
                try {
                    reportSaved(saveChatMediaPreviewDocument(context, originalItem, uri))
                } finally {
                    saving = false
                }
            }
        }
    }

    val dismiss = { if (landscape) landscape = false else onDismiss() }
    BackHandler(onBack = dismiss)
    val keepHostIme = remember(hostView, draftPreviewKind) {
        draftPreviewKind != null &&
            ViewCompat.getRootWindowInsets(hostView)?.isVisible(WindowInsetsCompat.Type.ime()) == true
    }
    val hostIme = if (keepHostIme) WindowInsets.ime else null
    val viewer: @Composable () -> Unit = {
        if (draftPreviewKind != null) {
            val dialogView = LocalView.current
            DisposableEffect(hostView, dialogView, draftPreviewKind) {
                val stop = app.daiyu.android.diagnostics.DraftAttachmentImeTrace.observePreview(hostView, dialogView, draftPreviewKind)
                onDispose { stop() }
            }
        }
        if (!keepHostIme) ChatMediaPreviewHideStatusBars()
        val contentInsets = if (hostIme == null) Modifier else {
            val bottom = with(LocalDensity.current) { hostIme.getBottom(this).toDp() }
            Modifier.statusBarsPadding().padding(bottom = bottom)
        }
        BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black).then(contentInsets)
            .testTag("chat-media-preview-viewport")) {
            // Rotate only the preview viewport; keep the Activity, player and media owner intact.
            Box(Modifier.align(Alignment.Center)
                .requiredSize(if (landscape) maxHeight else maxWidth, if (landscape) maxWidth else maxHeight)
                .graphicsLayer(rotationZ = if (landscape) 90f else 0f)) {
            HorizontalPager(
                state = pagerState,
                modifier = Modifier.fillMaxSize(),
                key = { sources[it].key },
                userScrollEnabled = chatMediaPreviewPagerEnabled(transform.scale, transforming, sources.size),
            ) { page ->
                val active = page == currentPage
                ChatMediaPreviewPage(
                    item = sources[page],
                    active = active,
                    landscape = landscape,
                    onToggleOrientation = { landscape = !landscape },
                    transform = if (active) transform else ChatMediaPreviewTransform(),
                    onTransform = { if (active) transform = it },
                    onTransforming = { if (active) transforming = it },
                )
            }
            IconButton(
                enabled = !saving,
                onClick = {
                    // Capture the page before any asynchronous work or picker navigation.
                    val requested = item
                    saving = true
                    if (Build.VERSION.SDK_INT < 29 && onSaveDocument != null) {
                        if (!onSaveDocument(requested)) reportSaved(false)
                        saving = false
                    } else if (Build.VERSION.SDK_INT < 29) {
                        documentItem = requested
                        try {
                            documentLauncher.launch(chatMediaPreviewFileName(requested.displayName, requested.mimeType))
                        } catch (_: Exception) {
                            documentItem = null
                            saving = false
                            reportSaved(false)
                        }
                    } else {
                        scope.launch {
                            try {
                                reportSaved(saveChatMediaPreviewOriginal(context, requested))
                            } finally {
                                saving = false
                            }
                        }
                    }
                },
                modifier = Modifier.align(Alignment.TopEnd).padding(24.dp).testTag("chat-media-download"),
            ) {
                Icon(Icons.Rounded.Download, contentDescription = "下载原件",
                    tint = MaterialTheme.colorScheme.primary)
            }
            if (saving) {
                CircularProgressIndicator(
                    modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 24.dp),
                    size = 20.dp,
                    strokeWidth = 2.dp,
                )
            }
            }
            if (keepHostIme) {
                IconButton(onClick = onDismiss,
                    modifier = Modifier.align(Alignment.TopStart).padding(24.dp).testTag("chat-media-preview-close")) {
                    Icon(Icons.Rounded.Close, contentDescription = "关闭预览", tint = Color.White)
                }
            }
        }
    }
    if (keepHostIme) DraftMediaPreviewWindow(viewer) else Dialog(
        onDismissRequest = dismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
        content = viewer,
    )
}

@Composable
private fun ChatMediaPreviewPage(
    item: ChatMediaPreviewItem,
    active: Boolean,
    landscape: Boolean,
    onToggleOrientation: () -> Unit,
    transform: ChatMediaPreviewTransform,
    onTransform: (ChatMediaPreviewTransform) -> Unit,
    onTransforming: (Boolean) -> Unit,
) {
    val currentTransform by rememberUpdatedState(transform)
    val updateTransform by rememberUpdatedState(onTransform)
    val updateTransforming by rememberUpdatedState(onTransforming)
    var bitmap by remember(item) { mutableStateOf<ImageBitmap?>(null) }
    var failed by remember(item) { mutableStateOf(false) }
    var attempt by remember(item) { mutableIntStateOf(0) }
    val video = chatMediaPreviewIsVideo(item.mimeType)
    LaunchedEffect(item, attempt) {
        if (!video) {
            failed = false
            bitmap = try {
                withContext(Dispatchers.IO) { item.loadImage(CHAT_MEDIA_PREVIEW_DISPLAY_EDGE) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            failed = bitmap == null
        }
    }
    Box(Modifier.fillMaxSize().clipToBounds().testTag("chat-media-page:${item.key}")) {
        val image = bitmap
        when {
            video -> ChatMediaPreviewVideo(item, active, Modifier.fillMaxSize(), landscape, onToggleOrientation)
            image != null -> Image(
                bitmap = image,
                contentDescription = item.displayName,
                contentScale = ContentScale.Fit,
                filterQuality = FilterQuality.High,
                modifier = Modifier.align(Alignment.Center).fillMaxSize()
                    .pointerInput(item.key, active) {
                        if (active) detectChatMediaPreviewGestures(
                            transform = { currentTransform },
                            onTransform = { updateTransform(it) },
                            onTransforming = { updateTransforming(it) },
                        )
                    }
                    .graphicsLayer(
                        scaleX = transform.scale,
                        scaleY = transform.scale,
                        translationX = transform.offset.x,
                        translationY = transform.offset.y,
                    ),
            )
            failed -> Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("图片加载失败", color = Color.White, style = MiuixTheme.textStyles.body1)
                app.daiyu.android.ui.haptics.miuix.TextButton(text = "重试预览", onClick = { attempt++ },
                    modifier = Modifier.testTag("chat-media-preview-retry:${item.key}"))
            }
            else -> CircularProgressIndicator(
                modifier = Modifier.align(Alignment.Center), size = 28.dp, strokeWidth = 2.5.dp,
            )
        }
    }
}

private suspend fun PointerInputScope.detectChatMediaPreviewGestures(
    transform: () -> ChatMediaPreviewTransform,
    onTransform: (ChatMediaPreviewTransform) -> Unit,
    onTransforming: (Boolean) -> Unit,
) {
    try {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false)
            do {
                val event = awaitPointerEvent()
                val previous = transform()
                val pointerCount = event.changes.count { it.pressed }
                if (chatMediaPreviewConsumesGesture(previous.scale, pointerCount)) {
                    onTransforming(true)
                    event.changes.forEach { if (it.positionChanged()) it.consume() }
                    onTransform(chatMediaPreviewTransform(previous, event.calculateZoom(), event.calculatePan()))
                }
            } while (event.changes.any { it.pressed })
            onTransforming(false)
        }
    } finally {
        onTransforming(false)
    }
}
