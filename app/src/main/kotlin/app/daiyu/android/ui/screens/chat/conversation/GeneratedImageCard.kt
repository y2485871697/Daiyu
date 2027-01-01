package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.ui.media.HoldPreviewPixels
import android.graphics.BitmapFactory
import android.media.ExifInterface
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.daiyu.android.domain.MessageImageOwner
import app.daiyu.android.media.AndroidImageInspector
import app.daiyu.android.media.ReplyImageCache
import app.daiyu.android.model.generation.ImageGenerationParser
import app.daiyu.android.model.generation.resultWarning
import app.daiyu.android.ui.media.*
import app.daiyu.android.ui.navigation.LocalPageContentActive
import app.daiyu.android.ui.navigation.LocalPageInputOwned
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text

private fun imageRotation(bytes: ByteArray): Int? = try {
    when (ExifInterface(bytes.inputStream()).getAttributeInt(ExifInterface.TAG_ORIENTATION, 0)) {
        1, 2, 3, 4 -> 0 // Normal, mirrored or 180°: the axes are unchanged.
        5, 6, 7, 8 -> 90
        else -> null
    }
} catch (_: Exception) { null }

private fun preview(bytes: ByteArray, edge: Int): ImageBitmap {
    val info = AndroidImageInspector().inspect(bytes)
    val limit = edge.coerceIn(1, CHAT_MEDIA_PREVIEW_DISPLAY_EDGE)
    val options = BitmapFactory.Options().apply {
        inSampleSize = 1
        while (maxOf(info.width, info.height).toLong() > limit.toLong() * inSampleSize) inSampleSize *= 2
    }
    return checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)).asImageBitmap()
}

@Composable
internal fun GeneratedImageCard(owner: MessageImageOwner, id: String, interactive: Boolean) = key(owner, id) {
    val context = LocalContext.current
    val active = interactive && LocalPageContentActive.current && LocalPageInputOwned.current && LocalChatPresentationActive.current
    val option = generatedReplyOption(video = false)
    var opened by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var loaded by remember { mutableStateOf<Triple<ChatMediaPreviewItem, ImageBitmap, String?>?>(null) }
    LaunchedEffect(owner, id) {
        loaded = withContext(Dispatchers.IO) {
            try {
                val cache = ReplyImageCache(context.cacheDir)
                val bytes = cache.read(owner, id)
                val info = AndroidImageInspector().inspect(bytes)
                val mime = info.mime
                val name = "代鱼图片.${ImageGenerationParser.extensionForMime(mime)}"
                val item = ChatMediaPreviewItem(id, mime, name,
                    loadImage = { edge -> withContext(Dispatchers.IO) { preview(cache.read(owner, id), edge) } },
                    openOriginal = { withContext(Dispatchers.IO) {
                        ChatMediaPreviewOriginal(cache.read(owner, id).inputStream(), mime, name)
                    } })
                Triple(item, preview(bytes, 1024), option?.resultWarning(info.width, info.height, imageRotation(bytes)))
            } catch (_: Exception) { null }
        }
        failed = loaded == null
    }
    if (!active) LaunchedEffect(Unit) { opened = false }
    val result = loaded
    if (result == null) Text(if (failed) "图片缓存已不可用" else "正在加载图片…")
    else {
        val (item, bitmap, warning) = result
        HoldPreviewPixels(bitmap)
        Image(bitmap, "生成的图片，点按查看或保存", Modifier.padding(top = 6.dp)
            .widthIn(max = 360.dp).heightIn(max = 460.dp).aspectRatio(bitmap.width.toFloat() / bitmap.height)
            .clip(RoundedCornerShape(16.dp)).conversationClickable(enabled = active) { opened = true })
        warning?.let { GeneratedResultWarning(it) }
        if (opened && active) {
            val selection = remember(item) { checkNotNull(chatMediaPreviewSelection(listOf(item), item.key)) }
            ChatMediaPreviewDialog(selection) { opened = false }
        }
    }
}
