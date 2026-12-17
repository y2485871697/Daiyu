package app.daiyu.android.ui.screens.settings

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import app.daiyu.android.ui.components.rememberBottomSheetAction
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.ui.app.LocalAppearanceDark
import app.daiyu.android.ui.haptics.clickable
import app.daiyu.android.ui.icons.DaiyuIcon
import app.daiyu.android.ui.icons.modelNameOpticalAlignment
import app.daiyu.android.ui.icons.DaiyuIcons
import app.daiyu.android.ui.screens.chat.conversation.ChatSelectionSheet
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal data class ProviderModelCaption(val name: String, val context: Int?, val apiId: String = name)

@Composable
internal fun ProviderMark(brand: ProviderTemplate?, size: Dp = 42.dp) {
    val dark = LocalAppearanceDark.current
    val tint = when {
        brand == null -> MiuixTheme.colorScheme.primaryContainer
        dark && brand.id !in monochrome -> Color(0xFFE9E6F1)
        dark -> Color(brand.end).copy(alpha = .23f)
        brand.id == "kimi" -> Color(0xffefeff6)
        else -> Color(brand.start)
    }
    Box(Modifier.size(size).clip(RoundedCornerShape(33)).background(tint), contentAlignment = Alignment.Center) {
        if (brand == null) DaiyuIcon(DaiyuIcons.Provider, null, size = size * .57f)
        else Image(painterResource(brand.icon), null, Modifier.size(size * .68f),
            colorFilter = if (dark && brand.id in monochrome) ColorFilter.tint(Color.White) else null)
    }
}

private val monochrome = setOf("openai", "xiaomimimo", "grok", "zai", "groq", "github", "ollama", "lmstudio", "openwebui", "yi", "kimi")

@Composable
internal fun ProviderHero(brand: ProviderTemplate?, name: String, model: ProviderModelCaption?) {
    val dark = LocalAppearanceDark.current
    val scheme = MiuixTheme.colorScheme
    val start = if (brand == null) scheme.primaryContainer else Color(if (dark) brand.night else brand.start)
    val end = if (brand == null) scheme.primary.copy(alpha = .28f).compositeOver(start) else if (dark) {
        androidx.compose.ui.graphics.lerp(start, Color(brand.end), .24f)
    } else Color(brand.end)
    val gradient = if (dark) listOf(start, end) else listOf(
        androidx.compose.ui.graphics.lerp(start, Color.White, .80f),
        androidx.compose.ui.graphics.lerp(end, Color.White, .43f),
    )
    val ink = when {
        brand == null -> scheme.onSurface
        dark -> Color.White
        else -> Color(0xff282831)
    }
    Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(Brush.horizontalGradient(gradient))
        .heightIn(min = 124.dp).testTag("provider-current-card")) {
        if (brand != null) {
            Image(painterResource(if (dark) brand.dark else brand.light), null,
                Modifier.align(Alignment.CenterEnd).testTag("provider-art:${brand.id}").fillMaxWidth(.43f).height(126.dp), contentScale = ContentScale.Fit)
        } else if (model != null) {
            app.daiyu.android.ui.icons.ModelBrandIcon(model.apiId,
                Modifier.align(Alignment.CenterEnd).padding(end = 22.dp).size(74.dp), model.name, scheme.primary)
        }
        Column(Modifier.align(Alignment.CenterStart).fillMaxWidth(if (model == null) 1f else .66f)
            .padding(start = 18.dp, top = 15.dp, bottom = 15.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (model != null) Box(Modifier.size(8.dp).background(Color(0xff35ab89), CircleShape))
                Text("当前模型", fontSize = 13.sp, color = ink.copy(alpha = .83f))
            }
            Text(model?.name ?: "尚未选择模型", modifier = Modifier.modelNameOpticalAlignment(), color = ink, fontSize = 22.sp,
                fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis, lineHeight = 26.sp)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (dark && brand != null) ProviderMark(brand, 19.dp)
                if (model == null) Text("在提供商的「模型管理」中选择模型", color = ink, fontSize = 12.sp)
                else {
                    Text(name, Modifier.weight(1f, fill = false), color = ink.copy(alpha = .86f), fontSize = 12.sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("· ${modelContextWindowLabel(model.context)}", color = ink.copy(alpha = .86f),
                        fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

internal fun ProviderCardSummary.brandFor(name: String): ProviderTemplate? {
    providerBrand(name, endpoint)?.let { return it }
    fun infer(id: String, label: String): ProviderTemplate? {
        val key = when (val mark = app.daiyu.android.ui.icons.modelMark(id, label)) {
            is app.daiyu.android.ui.icons.ModelBrand -> mark.name.lowercase()
            is app.daiyu.android.ui.icons.BitmapBrand -> mark.name.lowercase()
            null -> return null
        }
        return providerTemplates.firstOrNull { it.id == key }
    }
    current?.let { return infer(it.apiId, it.name) }
    val first = models.entries.firstOrNull() ?: return null
    val brand = infer(first.key, first.value) ?: return null
    return brand.takeIf { models.all { (id, label) -> infer(id, label) == brand } }
}

@Composable
internal fun ProviderChips(labels: List<String>, index: Int, even: Boolean = false, onChange: (Int) -> Unit) {
    val c = MiuixTheme.colorScheme
    val lightTab = !even && !LocalAppearanceDark.current
    val selectedFill = if (lightTab) Color(0xffeae5f3) else c.primaryContainer
    val selectedText = if (lightTab) Color(0xff685480) else c.onPrimaryContainer
    Row(if (even) Modifier.fillMaxWidth() else Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        labels.forEachIndexed { i, label ->
            val active = index == i
            Box((if (even) Modifier.weight(1f) else Modifier).clip(if (even) RoundedCornerShape(12.dp) else CircleShape)
                .background(if (active) selectedFill else Color.Transparent)
                .semantics { selected = active }.clickable(role = Role.Tab) { onChange(i) }
                .heightIn(min = 34.dp).padding(horizontal = if (even) 1.dp else 9.dp, vertical = 5.dp),
                contentAlignment = Alignment.Center) {
                Text(label, color = if (active) selectedText else if (lightTab) Color(0xff666773) else c.onSurfaceVariantSummary,
                    fontSize = 13.sp, fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal)
            }
        }
    }
}

internal class ProviderLibraryState {
    val text = mutableStateOf("")
    val tab = mutableIntStateOf(0)
    val position = LazyListState()
}

@Composable
internal fun ProviderLibrary(library: ProviderLibraryState, onDismiss: () -> Unit, select: (ProviderTemplate) -> Unit) {
    var query by library.text
    var category by library.tab
    val labels = listOf("常用", "国内", "海外", "聚合", "本地", "全部")
    val state = library.position
    val latestSelection by rememberUpdatedState(select)
    var previousFilter by remember(library) { mutableStateOf(query to category) }
    val colors = MiuixTheme.colorScheme
    val popular = category == 0 && query.isBlank()
    val entries = remember(category, query) {
        val key = query.lowercase().filter(Char::isLetterOrDigit)
        if (popular) popularProviders else providerTemplates.filter {
            val inGroup = labels[category] == "全部" || it.section == labels[category]
            it.search.contains(key) && (inGroup || query.isNotBlank())
        }
    }
    LaunchedEffect(query, category) {
        if (previousFilter != (query to category)) {
            state.scrollToItem(0)
            previousFilter = query to category
        }
    }
    ChatSelectionSheet("添加提供商", onDismiss, height = 755.dp, showCloseButton = false) {
        val finishLibrary = rememberBottomSheetAction()
        ProviderSearch(query, { query = it }, "搜索 ${providerTemplates.size} 个模板，如 GLM、MiMo",
            "provider-template-search", inset = 0.dp, inSheet = true)
        if (query.isBlank()) Box(Modifier.padding(vertical = 9.dp)) {
            ProviderChips(labels, category, even = true) { category = it }
        }
        LazyColumn(Modifier.fillMaxWidth().weight(1f).testTag("provider-library"), state = state,
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (entries.isEmpty()) item {
                SettingsNote("未找到匹配的模板，试试其他名称，或使用兼容接口。")
                ProviderActionButton("配置兼容接口", { select(providerTemplates.first { it.id == "openai" }) })
            }
            if (popular) item {
                TemplateEntrance("openai", "OpenAI 及兼容接口", "API Key 或 Codex 登录", "provider-add", select)
                TemplateEntrance("claude", "Anthropic", "Messages API", "provider-add-anthropic", select)
                TemplateEntrance("doubao", "豆包语音", "语音合成与识别", "provider-add-speech", select)
                Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("常用模板", Modifier.weight(1f), color = colors.onSurfaceVariantSummary, fontSize = 14.sp)
                    Text("全部 ${providerTemplates.size} 个  ›", Modifier.clickable { category = labels.lastIndex }
                        .padding(vertical = 9.dp), color = colors.primary, fontSize = 13.sp)
                }
            }
            val groups = when {
                popular -> mapOf("" to entries)
                query.isNotBlank() -> mapOf("匹配模板" to entries)
                else -> entries.groupBy { when (it.section) {
                    "本地" -> "本地服务"
                    "聚合" -> "聚合平台"
                    else -> "${it.section}提供商"
                } }
            }
            groups.forEach { (label, brands) ->
                if (label.isNotEmpty() && brands.isNotEmpty()) item {
                    Text("$label · ${brands.size}", Modifier.padding(vertical = 8.dp), fontSize = 14.sp,
                        color = colors.onSurfaceVariantSummary)
                }
                items((brands.size + 3) / 4) { row ->
                    Row(Modifier.fillMaxWidth()) {
                        repeat(4) { col ->
                            val brand = brands.getOrNull(row * 4 + col)
                            if (brand == null) Spacer(Modifier.weight(1f)) else Column(Modifier.weight(1f)
                                .clip(RoundedCornerShape(15.dp)).testTag("template:${brand.id}")
                                .clickable(role = Role.Button) {
                                    if (brand.id == "st") finishLibrary { latestSelection(brand) }
                                    else select(brand)
                                }.padding(vertical = 5.dp),
                                horizontalAlignment = Alignment.CenterHorizontally) {
                                ProviderMark(brand, 46.dp)
                                Spacer(Modifier.height(7.dp))
                                Text(brand.name, color = colors.onSurface, textAlign = TextAlign.Center,
                                    fontSize = 12.sp, lineHeight = 16.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TemplateEntrance(id: String, title: String, subtitle: String, tag: String, select: (ProviderTemplate) -> Unit) {
    val brand = providerTemplates.first { it.id == id }
    val c = MiuixTheme.colorScheme
    if (id != "openai") androidx.compose.material3.HorizontalDivider(Modifier.padding(start = 53.dp),
        color = c.onSurface.copy(alpha = .08f), thickness = Dp.Hairline)
    Row(Modifier.fillMaxWidth().testTag(tag).clickable(role = Role.Button) { select(brand) }
        .heightIn(min = 62.dp).padding(horizontal = 3.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(Modifier.testTag("$tag-icon")) { ProviderMark(brand, 38.dp) }
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 15.sp, color = c.onSurface, fontWeight = FontWeight.Medium)
            Text(subtitle, fontSize = 12.sp, color = c.onSurfaceVariantSummary, lineHeight = 18.sp)
        }
        DaiyuIcon(DaiyuIcons.ChevronRight, null, size = 17.dp, tint = c.onSurfaceVariantSummary)
    }
}
