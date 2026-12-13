package app.daiyu.android.ui.screens.chat.conversation

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.text.format.Formatter
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.daiyu.android.delivery.*
import app.daiyu.android.domain.RunStatus
import app.daiyu.android.ui.components.rememberBottomSheetAction
import app.daiyu.android.ui.components.usagePalette
import app.daiyu.android.ui.haptics.combinedClickable
import app.daiyu.android.ui.icons.DaiyuFeatureColor
import app.daiyu.android.ui.icons.DaiyuIcons
import app.daiyu.android.ui.screens.assistants.AssistantPreviewDialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.io.File

// Indexed history is already complete; live rows supply their exact reveal receipt.
internal val LocalDeliveryPresentationReady = compositionLocalOf { true }

internal fun hasDeliveries(turn: ChatTurnUi.Assistant): Boolean = turn.status == RunStatus.COMPLETED &&
    turn.workProcess?.segments?.any { segment -> segment.steps.any { it.deliveryReceipt != null } } == true

private fun delivered(turn: ChatTurnUi.Assistant, owner: String): List<DeliveryFile> =
    turn.workProcess?.segments.orEmpty().asSequence().flatMap { it.steps.asSequence() }
        .filter { it.owner?.conversationId == owner && it.toolName == DELIVERY_TOOL && it.state == WorkStepState.OK }
        .mapNotNull { it.deliveryReceipt }.flatMap { DeliveryFiles.decode(it).asSequence() }
        .toList().associateBy { it.request.path }.values.toList()

private val DeliveryFile.previewable: Boolean get() = textual || extension == "pdf" || mime.startsWith("image/")
private data class Sample(val image: Bitmap? = null, val text: String? = null, val appInfo: String? = null)

private fun loadImage(path: String, edge: Int): Bitmap? {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(path, options)
    if (options.outWidth <= 0 || options.outHeight <= 0) return null
    options.inJustDecodeBounds = false
    options.inSampleSize = 1
    while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > edge) options.inSampleSize *= 2
    return BitmapFactory.decodeFile(path, options)
}

@Suppress("DEPRECATION")
private fun sample(context: Context, file: DeliveryFile, copy: File, thumbnail: Boolean): Sample {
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
        file.mime.startsWith("image/") -> loadImage(path, if (thumbnail) 160 else 1600)?.let { Sample(image = it) }
            ?: Sample(text = "无法解码这张图片，请尝试使用其他应用打开")
        file.extension == "pdf" -> PdfRenderer(ParcelFileDescriptor.open(copy, ParcelFileDescriptor.MODE_READ_ONLY)).use { pdf ->
            pdf.openPage(0).use { page ->
                val ratio = 1200f / maxOf(page.width, page.height).coerceAtLeast(1)
                val image = Bitmap.createBitmap((page.width * ratio).toInt().coerceAtLeast(1),
                    (page.height * ratio).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                image.eraseColor(android.graphics.Color.WHITE)
                page.render(image, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                Sample(image, "第 1 页 · 共 ${pdf.pageCount} 页")
            }
        }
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

private suspend fun DeliveryActions.cardThumbnails(context: Context, owner: String, files: List<DeliveryFile>): Map<DeliveryFile, Sample> {
    val samples = mutableMapOf<DeliveryFile, Sample>()
    for (file in files) {
        if (file.bytes > 96L * 1024 * 1024 || (file.extension != "apk" && !file.mime.startsWith("image/"))) continue
        try { samples[file] = preview(context, owner, file, true) }
        catch (e: CancellationException) { throw e } catch (_: Exception) { /* keep type glyph */ }
    }
    return samples
}

@Composable
internal fun DeliveryCard(
    turn: ChatTurnUi.Assistant,
    owner: String?,
    actions: DeliveryActions,
    loadFilePresentation: Boolean,
    active: Boolean,
) {
    if (owner == null || !hasDeliveries(turn)) return
    val files = remember(owner, turn.workProcess) { delivered(turn, owner) }
    if (files.isEmpty()) return
    key(owner, turn.listKey, files) {
        val colors = conversationColors()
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
        val initialFiles = remember(files) { if (files.size <= 4) files else files.take(3) }
        // Prepare the first card off the UI thread, independent of the last characters being revealed.
        LaunchedEffect(loadFilePresentation, revision) {
            if (!loadFilePresentation) return@LaunchedEffect
            val checked = try {
                actions.read(owner) { source -> files.filter { runCatching { source.checkSize(it) }.getOrDefault(false) } }
            } catch (e: CancellationException) { throw e } catch (_: Exception) { emptyList() }
            val initialThumbnails = actions.cardThumbnails(context, owner, initialFiles.filter { it in checked })
            presentation = DeliveryCardPresentation(checked, initialThumbnails)
        }
        val prepared = presentation
        val cardVisible = prepared != null && LocalDeliveryPresentationReady.current
        val canInteract = active && cardVisible
        val ready = prepared?.available.orEmpty()
        val shown = if (expanded) files else initialFiles
        var extraThumbnails by remember(prepared) { mutableStateOf<Map<DeliveryFile, Sample>?>(null) }
        LaunchedEffect(loadFilePresentation, prepared, expanded) {
            if (!loadFilePresentation || prepared == null || !expanded || extraThumbnails != null) return@LaunchedEffect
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
        // Measure the real card before page handoff, even if its metadata/reply is not ready.
        // Unplaced content is not drawn or hit-tested; showing it does not add a new list height.
        Column(Modifier
            .then(if (cardVisible) Modifier else Modifier.clearAndSetSemantics {})
            .layout { measurable, constraints ->
                val slot = measurable.measure(constraints)
                layout(slot.width, slot.height) { if (cardVisible) slot.placeRelative(0, 0) }
            }.fillMaxWidth().padding(top = 8.dp)
            .streamingWorkflowSurface(colors.surface, colors.line, 12.dp,
                if (colors.dark) androidx.compose.ui.graphics.Color(0x05FFFFFF)
                else androidx.compose.ui.graphics.Color(0x40FFFFFF))
            .testTag("delivery:${turn.listKey}")) {
            Box(Modifier.fillMaxWidth().heightIn(min = 44.dp).padding(horizontal = 14.dp, vertical = 5.dp),
                contentAlignment = Alignment.CenterStart) {
                Text("交付了 ${files.size} 个文件", color = colors.text,
                    style = MiuixTheme.textStyles.footnote1.copy(fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium))
            }
            shown.forEach { file -> key(file) {
                val missing = prepared != null && file !in ready
                val sample = (prepared?.thumbnails?.get(file) ?: extraThumbnails?.get(file)).takeUnless { missing }
                val ext = file.extension
                val tint = when (ext) {
                    "xlsx", "xls", "csv", "apk" -> colors.success
                    "pdf" -> colors.error
                    "zip", "7z", "json" -> colors.warning
                    else -> colors.accent
                }
                Row(Modifier.fillMaxWidth().padding(end = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                    Row(Modifier.weight(1f).combinedClickable(
                        enabled = canInteract, role = Role.Button, interactionSource = null, indication = null,
                        onClickLabel = "安装应用".takeIf { ext == "apk" && !missing },
                        onLongClickLabel = "打开文件操作菜单",
                        onLongClick = { menu = file },
                        onClick = { if (missing) menu = file else open(file) },
                    )
                        .padding(start = 10.dp, top = 7.dp, bottom = 7.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(11.dp)) {
                        Box(Modifier.size(36.dp), contentAlignment = Alignment.Center) {
                            if (sample?.image != null) Image(sample.image.asImageBitmap(), null, Modifier.size(34.dp), contentScale = ContentScale.Crop)
                            else Icon(ToolOperationIcons.operation(when (ext) {
                                "apk" -> "install"
                                "pdf" -> "file"
                                "xlsx", "xls", "csv" -> "panel"
                                "zip", "7z", "rar" -> "folder"
                                "json", "kt", "java", "js", "py", "html" -> "generic"
                                else -> "file"
                            }), null, Modifier.size(21.dp), tint = tint)
                        }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(file.name, color = colors.text, fontWeight = FontWeight.Medium, fontSize = 14.sp,
                                maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                            val description = sample?.appInfo ?: file.request.description.ifBlank { ext.uppercase().ifBlank { "文件" } }
                            Text(if (missing) "文件已失效或工作区已切换" else "$description · ${Formatter.formatShortFileSize(context, file.bytes)}",
                                color = if (missing) colors.error else colors.muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    ConversationIconButton(onClick = { menu = file }, enabled = canInteract, minWidth = 44.dp, minHeight = 44.dp) {
                        Icon(DaiyuIcons.ChevronDown, "展开 ${file.name} 的操作菜单", Modifier.size(18.dp), tint = colors.muted)
                    }
                }
            } }
            if (files.size > 4) ConversationTextButton(if (expanded) "收起文件" else "展开其余 ${files.size - 3} 个文件",
                { expanded = !expanded }, Modifier.align(Alignment.CenterHorizontally), enabled = canInteract)
            Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 10.dp, top = 5.dp, bottom = 5.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text(when {
                    ready.size != files.size -> "${ready.size} 个可用"
                    else -> "共 ${Formatter.formatShortFileSize(context, ready.sumOf { it.bytes })}"
                }, modifier = Modifier.weight(1f), color = colors.muted, fontSize = 12.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                // A recheck keeps the last complete presentation mounted until its replacement is ready.
                ConversationTextButton(when {
                    files.size == 1 -> "保存到手机"
                    ready.isNotEmpty() && ready.size < files.size -> "保存可用文件"
                    else -> "全部保存"
                }, { actions.run(owner, ready, DeliveryAction.SAVE) }, enabled = canInteract && ready.isNotEmpty())
            }
        }
        if (canInteract) menu?.let { file ->
            fun run(action: DeliveryAction) = actions.run(owner, listOf(file), action)
            val options = buildList {
                if (file in ready) {
                    if (file.extension != "apk") {
                        if (file.html) add(DeliveryMenuOption("在浏览器中打开", DaiyuIcons.Browser, DaiyuFeatureColor.TEAL) { open(file) })
                        else if (file.previewable) add(DeliveryMenuOption("预览文件", DaiyuIcons.File, DaiyuFeatureColor.AMBER) { preview = file })
                        add(DeliveryMenuOption("用其他应用打开", DaiyuIcons.Export, DaiyuFeatureColor.VIOLET) { run(DeliveryAction.OPEN) })
                    }
                    add(DeliveryMenuOption("保存到手机", DaiyuIcons.Import, DaiyuFeatureColor.TEAL) { run(DeliveryAction.SAVE) })
                    add(DeliveryMenuOption("分享文件", DaiyuIcons.Share, DaiyuFeatureColor.ROSE) { run(DeliveryAction.SHARE) })
                    add(DeliveryMenuOption("在工作区中定位", DaiyuIcons.Folder, DaiyuFeatureColor.AMBER) { run(DeliveryAction.LOCATE) })
                } else add(DeliveryMenuOption("重新检查文件", DaiyuIcons.Refresh, DaiyuFeatureColor.TEAL) { revision++ })
                add(DeliveryMenuOption("复制工作区相对路径", DaiyuIcons.Copy, DaiyuFeatureColor.VIOLET) { run(DeliveryAction.COPY) })
            }
            DeliveryFileMenu(file.name, options, onDismiss = { menu = null })
        }
        if (canInteract) preview?.takeIf { it.previewable && !it.html }?.let { file ->
            val sample by produceState<Sample?>(null, file, revision) {
                value = try { actions.preview(context, owner, file, false) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { Sample(text = "文件已更改或无法预览，请检查原文件") }
            }
            AssistantPreviewDialog(show = true, title = file.name, onDismiss = { preview = null }, showCloseButton = false) {
                app.daiyu.android.diagnostics.ObserveDialogFrames("dialog")
                Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    if (sample == null) Text("正在核验文件…")
                    sample?.image?.let { image -> Image(image.asImageBitmap(), file.name,
                        Modifier.fillMaxWidth().heightIn(max = 350.dp), contentScale = ContentScale.Fit) }
                    sample?.text?.let { text -> SelectionContainer {
                        Text(text, style = MiuixTheme.textStyles.footnote1.copy(fontFamily = FontFamily.Monospace))
                    } }
                }
            }
        }
    }
}

private data class DeliveryMenuOption(val label: String, val icon: ImageVector, val tint: DaiyuFeatureColor, val onSelect: () -> Unit)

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
