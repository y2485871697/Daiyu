package app.daiyu.android.ui.screens.chat.conversation

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.text.format.Formatter
import android.util.LruCache
import app.daiyu.android.memory.Dmr
import app.daiyu.android.memory.DmrArea
import app.daiyu.android.ui.ChatCacheTrims
import app.daiyu.android.ui.ChatTrimTarget
import app.daiyu.android.memory.DmrLease
import app.daiyu.android.ui.media.HoldPreviewPixels
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.daiyu.android.delivery.*
import app.daiyu.android.ui.app.LocalBlurEnabled
import app.daiyu.android.ui.components.rememberBottomSheetAction
import app.daiyu.android.ui.components.usagePalette
import app.daiyu.android.ui.haptics.combinedClickable
import app.daiyu.android.ui.icons.DaiyuFeatureColor
import app.daiyu.android.ui.icons.DaiyuIcons
import app.daiyu.android.ui.media.ChatMediaPreviewDialog
import app.daiyu.android.ui.media.ChatMediaPreviewSelection
import app.daiyu.android.ui.screens.assistants.AssistantPreviewDialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.blur.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.io.File

// Both live and indexed rows render the same per-section slot, never a second turn footer.
internal val LocalDeliveryCard = compositionLocalOf<@Composable (String, WorkStepUi) -> Unit> { { _, _ -> } }

internal fun hasDeliveries(turn: ChatTurnUi.Assistant): Boolean =
    turn.workProcess?.segments?.any { segment -> segment.steps.any { it.deliveryReceipt != null } } == true

private val NamedFile.isAudio: Boolean get() = deliveryFormat(extension) == DeliveryFormat.AUDIO
private val NamedFile.previewable: Boolean get() = textual || extension == "pdf" || structuredPreview ||
    isAudio || galleryMime != null
private data class Sample(val image: Bitmap? = null, val text: String? = null, val appInfo: String? = null,
    val document: FileContentPreview? = null) {
    // Cache membership and the card's held thumbnails change on the main thread.
    // Do not include the accounting handle in Sample equality or saved state.
    var cached: DmrLease? = null
}

// Display only. A previously parsed icon and label may paint during a new workspace
// check, but must never supply availability, a staged file, or permission to act.
private data class ApkDisplayKey(val owner: String, val fingerprint: String, val languageTags: String)
private val apkDisplays = object : LruCache<ApkDisplayKey, Sample>(16), ChatTrimTarget {
    init { ChatCacheTrims.watch(this) }
    override fun trimOptional() = evictAll()
    override fun entryRemoved(evicted: Boolean, key: ApkDisplayKey, oldValue: Sample, newValue: Sample?) {
        oldValue.cached?.close()
        oldValue.cached = null
    }
}

@Composable
private fun HoldFileThumbnails(samples: Map<DeliveryFile, Sample>?) {
    if (samples.isNullOrEmpty()) return
    // Collapsing the list doesn't drop the prepared extra thumbnails.
    DisposableEffect(samples) {
        val owner = Dmr.owner()
        val pins = samples.values.mapNotNull { sample ->
            val image = sample.image ?: return@mapNotNull null
            sample.cached?.share() ?: Dmr.track(DmrArea.IMAGE, image.allocationByteCount.toLong(), owner)
        }
        onDispose { for (pin in pins) pin.close() }
    }
}

private fun apkDisplayKey(context: Context, owner: String, file: DeliveryFile) =
    ApkDisplayKey(owner, file.fingerprint, context.resources.configuration.locales.toLanguageTags())

internal fun loadFileImage(path: String, edge: Int): Bitmap? {
    require(edge > 0)
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(path, options)
    if (options.outWidth <= 0 || options.outHeight <= 0) return null
    options.inJustDecodeBounds = false
    options.inSampleSize = 1
    while (maxOf(options.outWidth, options.outHeight).toLong() > edge.toLong() * options.inSampleSize) options.inSampleSize *= 2
    return BitmapFactory.decodeFile(path, options)
}

@Suppress("DEPRECATION")
private fun sample(context: Context, file: NamedFile, copy: File, thumbnail: Boolean): Sample {
    val path = copy.absolutePath
    return when {
        file.extension == "apk" -> {
            val pm = context.packageManager
            val info = pm.getPackageArchiveInfo(path, 0) ?: return Sample(text = "无法解析安装包")
            val app = checkNotNull(info.applicationInfo).apply { sourceDir = path; publicSourceDir = path }
            val label = app.loadLabel(pm).toString().take(64).filterNot { it.isISOControl() }
            Sample(image = runCatching {
                val icon = app.loadIcon(pm)
                Bitmap.createBitmap(112, 112, Bitmap.Config.ARGB_8888).also {
                    icon.setBounds(0, 0, 112, 112)
                    icon.draw(android.graphics.Canvas(it))
                }
            }.getOrNull(),
                appInfo = listOfNotNull(label, info.versionName?.take(40)).joinToString(" · "))
        }
        thumbnail -> Sample(image = loadFileImage(path, 160))
        file.structuredPreview -> try {
            Sample(document = readFileContentPreview(copy, file.extension))
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { Sample(text = "文件过大、加密或格式异常，请从文件菜单选择“用其他应用打开”。") }
        else -> copy.bufferedReader().use { reader ->
            val chars = CharArray(16385)
            var read = 0
            while (read < chars.size) {
                val n = reader.read(chars, read, chars.size - read)
                if (n <= 0) break
                read += n
            }
            val text = String(chars, 0, minOf(read, 16384))
            require('\u0000' !in text)
            Sample(text = if (read == chars.size) "$text\n…（仅预览前 16384 个字符）" else text.ifEmpty { "空文件" })
        }
    }
}

private suspend fun DeliveryActions.preview(context: Context, owner: String, file: DeliveryFile, thumbnail: Boolean): Sample {
    val copy = stage(owner, file)
    try { return withContext(Dispatchers.IO) { sample(context, file, copy, thumbnail) } }
    finally { withContext(NonCancellable + Dispatchers.IO) { DeliveryActions.discard(copy) } }
}

private data class DeliveryCardPresentation(val available: List<DeliveryFile>, val thumbnails: Map<DeliveryFile, Sample>)

// Indexed history and its expanded row mount separately. Carry only the footer's
// last painted count across mounts, never files, thumbnails or permission to act.
private data class DeliveryFooterKey(val owner: String, val turnKey: String, val fingerprints: List<String>)
private val deliveryFooterCounts = LruCache<DeliveryFooterKey, Int>(64)

private suspend fun DeliveryActions.cardThumbnails(context: Context, owner: String, files: List<DeliveryFile>): Map<DeliveryFile, Sample> {
    val samples = mutableMapOf<DeliveryFile, Sample>()
    for (file in files) {
        if (file.bytes > 96L * 1024 * 1024 || (file.extension != "apk" && !file.mime.startsWith("image/"))) continue
        try {
            val result = preview(context, owner, file, true)
            samples[file] = result
            if (file.extension == "apk" && result.appInfo != null) {
                val key = apkDisplayKey(context, owner, file)
                apkDisplays.remove(key)
                result.cached = Dmr.cache(DmrArea.IMAGE, 512L + (result.image?.allocationByteCount ?: 0))
                if (result.cached != null) apkDisplays.put(key, result)
                else if (Dmr.pressure() != 0) apkDisplays.evictAll()
            }
        } catch (e: CancellationException) { throw e } catch (_: Exception) { /* keep type glyph */ }
    }
    return samples
}

// Only cache the localized label, never file availability or a workspace handle.
@Composable
internal fun rememberDeliverySize(context: Context, bytes: Long): String {
    val locales = LocalConfiguration.current.locales
    return remember(context, locales, bytes) { Formatter.formatShortFileSize(context, bytes) }
}

@Composable
internal fun DeliveryCard(
    turnKey: String,
    step: WorkStepUi,
    owner: String?,
    actions: DeliveryActions,
    loadFilePresentation: Boolean,
    active: Boolean,
) {
    if (owner == null || step.owner?.conversationId != owner) return
    val files = step.deliveredFiles
    if (files.isEmpty()) return
    key(owner, turnKey, step.renderKey, files) {
        DeliveryCardContent(turnKey, owner, actions, files, loadFilePresentation, active,
            Modifier.deliveryEntrance(step.renderKey, active))
    }
}

// Animate only the layer, keeping the final list geometry throughout the workflow collapse.
@Composable
private fun Modifier.deliveryEntrance(renderKey: String, active: Boolean): Modifier {
    val scope = LocalWorkflowVisualScope.current ?: return this
    val visible = active && LocalChatPresentationActive.current
    val progress = remember(scope, renderKey) {
        if (scope.claimDelivery(renderKey) && visible) Animatable(0f) else null
    } ?: return this
    LaunchedEffect(progress, visible) {
        if (!visible) progress.snapTo(1f)
        else if (progress.value < 1f) progress.animateTo(1f, tween(340, easing = CubicBezierEasing(.2f, .65f, .25f, 1f)))
    }
    return semantics { this[ReplyEntranceProgress] = { progress.value } }.graphicsLayer {
        val fraction = if (visible) progress.value else 1f
        alpha = (fraction * 1.25f).coerceAtMost(1f)
        translationY = 12.dp.toPx() * (1f - fraction)
        scaleX = .965f + .035f * fraction
        scaleY = scaleX
    }
}

@Composable
private fun DeliveryCardContent(
    turnKey: String,
    owner: String,
    actions: DeliveryActions,
    files: List<DeliveryFile>,
    loadFilePresentation: Boolean,
    active: Boolean,
    entrance: Modifier,
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var revision by remember { mutableIntStateOf(0) }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) revision++ }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    var expanded by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf<DeliveryFile?>(null) }
    var preview by remember { mutableStateOf<DeliveryFile?>(null) }
    var presentation by remember { mutableStateOf<DeliveryCardPresentation?>(null) }
    val footerKey = remember(owner, turnKey, files) {
        DeliveryFooterKey(owner, turnKey, files.map { it.fingerprint })
    }
    val priorCount = remember(footerKey) { deliveryFooterCounts.get(footerKey) }
    val initialFiles = remember(files) { if (files.size <= 4) files else files.take(3) }
    // Prepare the first card off the UI thread, independent of the last characters being revealed.
    LaunchedEffect(loadFilePresentation, revision) {
        if (!loadFilePresentation) return@LaunchedEffect
        val checked = try {
            actions.read(owner) { source -> files.filter { runCatching { source.checkSize(it) }.getOrDefault(false) } }
        } catch (e: CancellationException) { throw e } catch (_: Exception) { emptyList() }
        deliveryFooterCounts.put(footerKey, checked.size)
        // A large APK icon must not hold up the file menu or the open action.
        presentation = DeliveryCardPresentation(checked, presentation?.thumbnails.orEmpty().filterKeys { it in checked })
        val initialThumbnails = actions.cardThumbnails(context, owner, initialFiles.filter { it in checked })
        presentation = DeliveryCardPresentation(checked, initialThumbnails)
    }
    // A saved receipt already defines the rows and their dimensions. Never make the
    // landing layout depend on workspace I/O, and never use the receipt to enable actions.
    val prepared = presentation
    val colors = conversationColors()
    val canInteract = active && prepared != null
    val ready = prepared?.available.orEmpty()
    val displayCount = prepared?.available?.size ?: priorCount ?: files.size
    val shown = if (expanded) files else initialFiles
    var extraThumbnails by remember(ready) { mutableStateOf<Map<DeliveryFile, Sample>?>(null) }
    HoldFileThumbnails(prepared?.thumbnails)
    HoldFileThumbnails(extraThumbnails)
    LaunchedEffect(loadFilePresentation, ready, expanded) {
        if (!loadFilePresentation || !expanded || extraThumbnails != null) return@LaunchedEffect
        extraThumbnails = actions.cardThumbnails(context, owner, ready.filter { it !in initialFiles })
    }
    fun open(file: DeliveryFile) {
        when {
            file.extension == "apk" -> actions.run(owner, listOf(file), DeliveryAction.INSTALL)
            file.html -> actions.run(owner, listOf(file), DeliveryAction.BROWSE_HTML)
            file.previewable -> preview = file
            else -> actions.run(owner, listOf(file), DeliveryAction.OPEN)
        }
    }
    val single = files.size == 1
    val tileSize = 38.dp
    val secondary = lerp(colors.muted, colors.text, .24f)
    DeliveryCardSurface(turnKey, colors, entrance) {
        shown.forEachIndexed { index, file -> key(file) {
            if (index > 0) {
                Box(Modifier.fillMaxWidth().padding(start = 12.dp + tileSize + 10.dp, end = 12.dp)
                    .height(1.dp).background(colors.line.copy(alpha = colors.line.alpha * .7f)))
            }
            val missing = prepared != null && file !in ready
            val ext = file.extension
            val sample = when {
                missing -> null
                prepared == null && ext == "apk" -> remember(owner, file) {
                    apkDisplays.get(apkDisplayKey(context, owner, file))
                }
                else -> prepared?.thumbnails?.get(file) ?: extraThumbnails?.get(file)
            }
            if (prepared == null && sample != null) HoldPreviewPixels(sample.image) { sample.cached?.share() }
            val format = remember(ext) { deliveryFormat(ext) }
            Row(Modifier.fillMaxWidth().padding(end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f).combinedClickable(
                    enabled = canInteract, role = Role.Button, interactionSource = null, indication = null,
                    onClickLabel = "安装应用".takeIf { ext == "apk" && !missing },
                    onLongClickLabel = "打开文件操作菜单",
                    onLongClick = { menu = file },
                    onClick = { if (missing) menu = file else open(file) },
                )
                    .padding(start = 12.dp, top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    DeliveryTile(Modifier.size(tileSize), sample, format, ext, missing, colors)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(file.name, color = if (missing) secondary else colors.text,
                            fontWeight = FontWeight.Medium, fontSize = 14.sp, lineHeight = 19.sp,
                            maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                        if (missing) {
                            Text("文件已失效或工作区已切换", color = colors.error, fontSize = 12.sp,
                                lineHeight = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        } else if (ext == "apk") {
                            // Anchor the size before any async text. A long receipt description
                            // must not push the size out to the menu for the first frame.
                            val info = sample?.appInfo ?: file.request.description.takeIf { prepared != null }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(rememberDeliverySize(context, file.bytes), color = secondary,
                                    fontSize = 12.sp, lineHeight = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (!info.isNullOrBlank()) {
                                    Text(" · $info", Modifier.weight(1f, fill = false), color = secondary,
                                        fontSize = 12.sp, lineHeight = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        } else {
                            val description = file.request.description.ifBlank { ext.uppercase().ifBlank { "文件" } }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(description, Modifier.weight(1f, fill = false), color = secondary,
                                    fontSize = 12.sp, lineHeight = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(" · ${rememberDeliverySize(context, file.bytes)}", color = secondary,
                                    fontSize = 12.sp, lineHeight = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
                ConversationIconButton(onClick = { menu = file }, enabled = canInteract, minWidth = 44.dp, minHeight = 44.dp) {
                    Icon(DaiyuIcons.ChevronDown, "展开 ${file.name} 的操作菜单", Modifier.size(20.dp), tint = secondary)
                }
            }
        } }
        if (files.size > 4) ConversationTextButton(if (expanded) "收起文件" else "展开其余 ${files.size - 3} 个文件",
            { expanded = !expanded }, Modifier.align(Alignment.CenterHorizontally), enabled = canInteract)
        Box(Modifier.fillMaxWidth().padding(horizontal = 12.dp).height(1.dp).background(colors.line))
        Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 5.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(when {
                displayCount != files.size -> "$displayCount 个可用"
                single -> deliveryFormat(files.first().extension).label
                else -> "${files.size} 个文件 · ${rememberDeliverySize(context, files.sumOf { it.bytes })}"
            }, modifier = Modifier.weight(1f), color = secondary, fontSize = 12.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            val enabled = canInteract && ready.isNotEmpty()
            // The drawer blocks input, not file availability. Keep the preview tint stable.
            val saveColor = if (displayCount == 0) colors.muted.copy(alpha = .6f) else colors.accent
            Row(Modifier.conversationClickable(enabled = enabled) { actions.run(owner, ready, DeliveryAction.SAVE) }
                .heightIn(min = 44.dp).padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Icon(DaiyuIcons.Import, null, Modifier.size(17.dp), tint = saveColor)
                Text(when {
                    files.size == 1 -> "保存到手机"
                    displayCount in 1 until files.size -> "保存可用文件"
                    else -> "全部保存"
                }, color = saveColor, fontSize = 13.sp, fontWeight = FontWeight.Medium)
            }
        }
    }
    if (canInteract) menu?.let { file ->
        fun run(action: DeliveryAction) = actions.run(owner, listOf(file), action)
        val options = fileMenuOptions(file, available = file in ready,
            onSave = { run(DeliveryAction.SAVE) }, onLocate = { run(DeliveryAction.LOCATE) },
            onRecheck = { revision++ }) { action ->
            when (action) {
                FileMenuAction.PREVIEW, FileMenuAction.BROWSE -> open(file)
                FileMenuAction.OPEN -> run(DeliveryAction.OPEN)
                FileMenuAction.SHARE -> run(DeliveryAction.SHARE)
                FileMenuAction.COPY -> run(DeliveryAction.COPY)
            }
        }
        DeliveryFileMenu(file.name, options, onDismiss = { menu = null })
    }
    if (canInteract) preview?.takeIf { it.previewable && !it.html }?.let { file ->
        key(owner, file) {
            FilePreview(file, revision, stage = { actions.stage(owner, file) },
                mediaGroup = { fileMediaSelection(file, ready) { actions.stage(owner, it) } },
                onDismiss = { preview = null })
        }
    }
}

@Composable
internal fun FilePreview(file: NamedFile, revision: Int = 0, stage: suspend () -> File,
    mediaGroup: (() -> ChatMediaPreviewSelection?)? = null, onDismiss: () -> Unit) {
    if (file.extension == "pdf") {
        DeliveryPdfPreview(file.name, stage = stage, onDismiss = onDismiss)
        return
    }
    if (file.galleryMime != null) {
        // Keep the opened pager stable across lifecycle rechecks and picker round trips.
        val selection = remember(file) {
            if (mediaGroup != null) mediaGroup() else fileMediaSelection(file, listOf(file)) { stage() }
        }
        if (selection == null) LaunchedEffect(file) { onDismiss() }
        else ChatMediaPreviewDialog(selection, onDismiss = onDismiss)
        return
    }
    if (file.isAudio) {
        AssistantPreviewDialog(show = true, title = file.name, onDismiss = onDismiss, showCloseButton = false) {
            app.daiyu.android.diagnostics.ObserveDialogFrames("dialog")
            key(file) { FileAudioPreview(stage = stage) }
        }
        return
    }
    val context = LocalContext.current
    val sample by produceState<Sample?>(null, file, revision) {
        value = try {
            withContext(Dispatchers.IO) {
                val copy = stage()
                try { sample(context, file, copy, false) } finally { DeliveryActions.discard(copy) }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { Sample(text = "文件已更改或无法预览，请检查原文件") }
    }
    AssistantPreviewDialog(show = true, title = file.name, onDismiss = onDismiss, showCloseButton = false) {
        app.daiyu.android.diagnostics.ObserveDialogFrames("dialog")
        val document = sample?.document
        var raw by remember(file) { mutableStateOf(false) }
        val markdown = file.extension == "md" || file.extension == "markdown"
        if (markdown || document?.source != null) {
            val formatted = if (markdown) "查看排版" else "查看表格"
            ConversationTextButton(if (raw) formatted else "查看原文", onClick = { raw = !raw })
        }
        if (document != null && !raw) {
            FileContentPreviewBody(document)
            return@AssistantPreviewDialog
        }
        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            if (sample == null) Text("正在核验文件…")
            (document?.source ?: sample?.text)?.let { text ->
                if (markdown && !raw) {
                    // The preview dialog has a different layout root from the chat viewport.
                    // Never reuse the chat list's segment sizes or coordinates in this window.
                    CompositionLocalProvider(LocalReplySegments provides null) {
                        MessageMarkdown(text, Modifier.fillMaxWidth())
                    }
                } else SelectionContainer {
                    Text(text, style = MiuixTheme.textStyles.footnote1.copy(fontFamily = FontFamily.Monospace))
                }
            }
        }
    }
}

/** The effect is local to the card; sampling the message layer would include the card itself. */
@Composable
private fun DeliveryCardSurface(turnKey: String, colors: ConversationColors, entrance: Modifier, content: @Composable ColumnScope.() -> Unit) {
    val clearGlass = LocalBlurEnabled.current && Build.VERSION.SDK_INT >= 33 && isRuntimeShaderSupported()
    val oldWash = remember(colors) {
        Brush.linearGradient(listOf(Color.Transparent, colors.accent.copy(alpha = if (colors.dark) .08f else .045f)))
    }
    val surface = if (clearGlass) {
        val rim = if (colors.dark) Color.White.copy(alpha = .20f) else Color.White.copy(alpha = .91f)
        Modifier.streamingWorkflowSurface(Color.Transparent, rim, 17.dp)
    } else {
        Modifier.streamingWorkflowSurface(colors.surface, colors.line, 19.dp).background(oldWash)
    }
    // Both branches share the same content and measurements. The streaming clip wraps the glass and its rim.
    Box(Modifier.fillMaxWidth().then(entrance).then(surface).testTag("delivery:$turnKey")) {
        if (clearGlass) {
            val tint = remember(colors.dark) {
                if (colors.dark) Brush.linearGradient(listOf(
                    Color(0x80504D67), Color(0x562D2C42), Color(0x80504865),
                )) else Brush.linearGradient(listOf(
                    Color(0x879FDBEE), Color(0x1DE5E9FF), Color(0x6FB9ADE4),
                ))
            }
            val glaze = if (colors.dark) Color(0x55252232) else Color(0x59FFFFFF)
            Box(Modifier.matchParentSize().blur(9.dp).background(tint))
            Box(Modifier.matchParentSize().background(glaze))
        }
        Column(Modifier.fillMaxWidth(), content = content)
    }
}

// Display only: opening and available actions still depend on the verified file above.
private enum class DeliveryFormat(val label: String, val icon: ImageVector, val tone: DaiyuFeatureColor) {
    APP("Android 安装包", DaiyuIcons.AppIcon, DaiyuFeatureColor.BLUE),
    DOCUMENT("文档", DaiyuIcons.File, DaiyuFeatureColor.BLUE),
    PDF("PDF 文档", DaiyuIcons.File, DaiyuFeatureColor.ROSE),
    SHEET("电子表格", DaiyuIcons.Chart, DaiyuFeatureColor.TEAL),
    SLIDES("演示文稿", DaiyuIcons.File, DaiyuFeatureColor.AMBER),
    PICTURE("图片", DaiyuIcons.Image, DaiyuFeatureColor.VIOLET),
    VIDEO("视频", DaiyuIcons.Video, DaiyuFeatureColor.VIOLET),
    AUDIO("音频", DaiyuIcons.Speak, DaiyuFeatureColor.ROSE),
    ARCHIVE("压缩包", DaiyuIcons.Folder, DaiyuFeatureColor.AMBER),
    WEB("网页", DaiyuIcons.Browser, DaiyuFeatureColor.AMBER),
    CODE("源代码", DaiyuIcons.Terminal, DaiyuFeatureColor.VIOLET),
    CONFIG("配置文件", DaiyuIcons.Terminal, DaiyuFeatureColor.TEAL),
    TEXT("文本文件", DaiyuIcons.File, DaiyuFeatureColor.TEAL),
    OTHER("文件", DaiyuIcons.File, DaiyuFeatureColor.VIOLET),
}

private fun deliveryFormat(ext: String): DeliveryFormat = when (ext) {
    "apk" -> DeliveryFormat.APP
    "pdf" -> DeliveryFormat.PDF
    "doc", "docx", "odt", "rtf", "epub" -> DeliveryFormat.DOCUMENT
    "xls", "xlsx", "csv", "tsv", "ods" -> DeliveryFormat.SHEET
    "ppt", "pptx", "odp" -> DeliveryFormat.SLIDES
    "png", "jpg", "jpeg", "webp", "gif", "heic", "heif", "svg", "bmp", "avif" -> DeliveryFormat.PICTURE
    "mp4", "mov", "webm", "mkv", "avi", "m4v", "3gp" -> DeliveryFormat.VIDEO
    "mp3", "m4a", "wav", "aac", "ogg", "flac", "opus" -> DeliveryFormat.AUDIO
    "zip", "7z", "rar", "tar", "gz", "xz", "bz2", "tgz" -> DeliveryFormat.ARCHIVE
    "html", "htm" -> DeliveryFormat.WEB
    "json", "jsonl", "toml", "ini", "xml", "yaml", "yml" -> DeliveryFormat.CONFIG
    "kt", "kts", "java", "js", "ts", "css", "py", "sh", "c", "cpp", "h", "go", "rs" -> DeliveryFormat.CODE
    "txt", "md", "markdown", "log" -> DeliveryFormat.TEXT
    else -> DeliveryFormat.OTHER
}

@Composable
private fun DeliveryTile(
    modifier: Modifier, sample: Sample?, format: DeliveryFormat, ext: String, missing: Boolean, colors: ConversationColors,
) {
    val tint = when {
        missing -> colors.muted
        colors.dark -> format.tone.dark
        else -> format.tone.light
    }
    val tile = modifier.clip(RoundedCornerShape(12.dp))
    if (sample?.image != null) {
        Image(sample.image.asImageBitmap(), null, tile, contentScale = ContentScale.Crop)
    } else {
        val badge = ext.takeIf { it.length in 1..5 && it.all { c -> c in 'a'..'z' || c in '0'..'9' } }
        val showBadge = badge != null && LocalDensity.current.fontScale <= 1.25f
        Column(tile.background(tint.copy(alpha = if (colors.dark) .16f else .10f)),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            Icon(format.icon, null, Modifier.size(if (showBadge) 20.dp else 24.dp), tint = tint)
            if (showBadge) {
                Text(ext.uppercase(), color = tint, fontSize = 8.sp, lineHeight = 11.sp,
                    fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
            }
        }
    }
}

internal enum class FileMenuAction { PREVIEW, BROWSE, OPEN, SHARE, COPY }

internal data class DeliveryMenuOption(val id: String, val label: String, val icon: ImageVector,
    val tint: DaiyuFeatureColor, val onSelect: () -> Unit)

/** Only the delivery card supplies save, locate and unavailable-receipt actions. */
internal fun fileMenuOptions(file: NamedFile, available: Boolean = true, onSave: (() -> Unit)? = null,
    onLocate: (() -> Unit)? = null, onRecheck: (() -> Unit)? = null,
    onAction: (FileMenuAction) -> Unit): List<DeliveryMenuOption> = buildList {
    fun option(action: FileMenuAction, label: String, icon: ImageVector, tone: DaiyuFeatureColor) {
        add(DeliveryMenuOption(action.name.lowercase(), label, icon, tone) { onAction(action) })
    }
    if (available) {
        if (file.extension != "apk") {
            if (file.html) option(FileMenuAction.BROWSE, "在浏览器中打开", DaiyuIcons.Browser, DaiyuFeatureColor.TEAL)
            else if (file.previewable) option(FileMenuAction.PREVIEW, "预览文件", DaiyuIcons.File, DaiyuFeatureColor.AMBER)
            option(FileMenuAction.OPEN, "用其他应用打开", DaiyuIcons.Export, DaiyuFeatureColor.VIOLET)
        }
        if (onSave != null) add(DeliveryMenuOption("save", "保存到手机", DaiyuIcons.Import, DaiyuFeatureColor.TEAL, onSave))
        option(FileMenuAction.SHARE, "分享文件", DaiyuIcons.Share, DaiyuFeatureColor.ROSE)
        if (onLocate != null) add(DeliveryMenuOption("locate", "在工作区中定位", DaiyuIcons.Folder, DaiyuFeatureColor.AMBER, onLocate))
    } else if (onRecheck != null) add(DeliveryMenuOption("recheck", "重新检查文件", DaiyuIcons.Refresh, DaiyuFeatureColor.TEAL, onRecheck))
    option(FileMenuAction.COPY, "复制工作区相对路径", DaiyuIcons.Copy, DaiyuFeatureColor.VIOLET)
}

@Composable
private fun DeliveryFileMenu(title: String, options: List<DeliveryMenuOption>, onDismiss: () -> Unit) {
    val colors = usagePalette()
    val dark = conversationColors().dark
    ChatSelectionSheet(title, onDismiss, showCloseButton = false, titleFontSize = 20.sp) {
        val finishSelection = rememberBottomSheetAction()
        Column(Modifier.fillMaxWidth().testTag("delivery-file-menu").verticalScroll(rememberScrollState())) {
            options.forEach { option ->
                Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).clip(RoundedCornerShape(12.dp))
                    .conversationClickable {
                        finishSelection {
                            onDismiss()
                            option.onSelect()
                        }
                    }.padding(horizontal = 12.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Icon(option.icon, null, Modifier.size(24.dp), tint = if (dark) option.tint.dark else option.tint.light)
                    Text(option.label, Modifier.weight(1f), fontSize = 16.sp, lineHeight = 24.sp, color = colors.text)
                    Icon(DaiyuIcons.ChevronRight, null, Modifier.size(18.dp).alpha(.4f), tint = colors.muted)
                }
            }
        }
    }
}
