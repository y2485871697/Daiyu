package app.daiyu.android.ui.screens.settings

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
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
import app.daiyu.android.ui.icons.DaiyuIcons
import app.daiyu.android.ui.screens.chat.conversation.ChatSelectionSheet
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal data class ProviderModelCaption(val name: String, val context: Int?)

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
        else Image(painterResource(brand.icon), null, Modifier.size(size * .77f),
            colorFilter = if (dark && brand.id in monochrome) ColorFilter.tint(Color.White) else null)
    }
}

private val monochrome = setOf("openai", "xiaomimimo", "grok", "zai", "groq", "github", "ollama", "lmstudio", "openwebui", "yi", "kimi")

@Composable
internal fun ProviderHero(brand: ProviderTemplate?, name: String, model: ProviderModelCaption?, preview: Boolean = false) {
    val dark = LocalAppearanceDark.current
    val scheme = MiuixTheme.colorScheme
    val start = if (brand == null) scheme.primaryContainer else Color(if (dark) brand.night else brand.start)
    val end = if (brand == null) scheme.primaryContainer else if (dark) {
        androidx.compose.ui.graphics.lerp(start, Color(brand.end), .24f)
    } else Color(brand.end)
    val ink = when {
        brand == null -> scheme.onPrimaryContainer
        dark -> Color.White
        else -> Color(brand.ink)
    }
    Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(Brush.horizontalGradient(listOf(start, end)))
        .heightIn(min = 124.dp).testTag(if (preview) "brand-card:${brand?.id}" else "provider-current-card")) {
        if (brand != null) {
            Image(painterResource(if (dark) brand.dark else brand.light), null,
                Modifier.align(Alignment.CenterEnd).fillMaxWidth(.43f).height(126.dp), contentScale = ContentScale.Fit)
        }
        Column(Modifier.align(Alignment.CenterStart).fillMaxWidth(if (brand == null) 1f else .645f)
            .padding(start = 18.dp, top = 15.dp, bottom = 15.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (model != null) Box(Modifier.size(8.dp).background(Color(0xff35ab89), CircleShape))
                Text(if (preview) "品牌卡片" else "当前模型", fontSize = 13.sp, color = ink.copy(alpha = .83f))
            }
            Text(if (preview) name else model?.name ?: "尚未选择模型", color = ink, fontSize = 21.sp,
                fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis, lineHeight = 26.sp)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (brand != null) ProviderMark(brand, 19.dp)
                val label = when {
                    preview -> brand?.section.orEmpty() + " · " + (brand?.id ?: "")
                    model == null -> "在聊天页选择模型后显示"
                    else -> "$name · ${modelContextWindowLabel(model.context)}"
                }
                Text(label, color = ink.copy(alpha = .84f), fontSize = 12.sp, maxLines = 2,
                    lineHeight = 17.sp, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
internal fun ProviderChips(labels: List<String>, index: Int, onChange: (Int) -> Unit) {
    val c = MiuixTheme.colorScheme
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        labels.forEachIndexed { i, label ->
            val active = index == i
            Box(Modifier.clip(RoundedCornerShape(13.dp)).background(if (active) c.primaryContainer else Color.Transparent)
                .semantics { selected = active }.clickable(role = Role.Tab) { onChange(i) }
                .heightIn(min = 38.dp).padding(horizontal = 11.dp, vertical = 7.dp), contentAlignment = Alignment.Center) {
                Text(label, color = if (active) c.onPrimaryContainer else c.onSurfaceVariantSummary,
                    fontSize = 13.sp, fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal)
            }
        }
    }
}

@Composable
internal fun ProviderLibrary(preview: Boolean, onDismiss: () -> Unit, select: (ProviderTemplate) -> Unit) {
    var query by remember { mutableStateOf("") }
    var category by remember { mutableStateOf(0) }
    val labels = if (preview) listOf("全部", "国内", "海外", "聚合", "本地")
        else listOf("常用", "国内", "海外", "聚合", "本地", "全部")
    val state = rememberLazyListState()
    val colors = MiuixTheme.colorScheme
    val entries = remember(category, query, preview) {
        val key = query.lowercase().filter(Char::isLetterOrDigit)
        when {
            key.isNotBlank() -> providerTemplates.filter { it.search.contains(key) }
            labels[category] == "常用" -> popularProviders
            labels[category] == "全部" -> providerTemplates
            else -> providerTemplates.filter { it.section == labels[category] }
        }
    }
    LaunchedEffect(query, category) { state.scrollToItem(0) }
    ChatSelectionSheet(if (preview) "提供商卡片" else "添加提供商", onDismiss, height = 690.dp, showCloseButton = false) {
        SettingsSearch(query, { query = it }, "搜索 ${providerTemplates.size} 个品牌或别名", "provider-template-search")
        if (query.isBlank()) ProviderChips(labels, category) { category = it }
        Spacer(Modifier.height(8.dp))
        LazyColumn(Modifier.fillMaxWidth().weight(1f).testTag("provider-library"), state = state,
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (entries.isEmpty()) item { SettingsNote("没有匹配的品牌，请更换关键词") }
            if (preview) {
                items(entries.size, key = { entries[it].id }) { index ->
                    val brand = entries[index]
                    ProviderHero(brand, brand.name, null, preview = true)
                }
            } else {
                if (category == 0 && query.isBlank()) {
                    item {
                        SettingsRow("OpenAI 及兼容接口", { select(providerTemplates.first { it.id == "openai" }) }, "API Key 或 Codex 登录",
                            leading = { ProviderMark(providerTemplates.first { it.id == "openai" }, 36.dp) }, tag = "template-openai")
                        SettingsRow("Anthropic", { select(providerTemplates.first { it.id == "claude" }) }, "Messages API",
                            leading = { ProviderMark(providerTemplates.first { it.id == "claude" }, 36.dp) }, tag = "template-anthropic")
                        SettingsRow("豆包语音", { select(providerTemplates.first { it.id == "doubao" }) }, "语音合成与识别",
                            leading = { ProviderMark(providerTemplates.first { it.id == "doubao" }, 36.dp) }, tag = "template-speech")
                        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text("常用模板", Modifier.weight(1f), color = colors.onSurfaceVariantSummary, fontSize = 14.sp)
                            Text("全部 ${providerTemplates.size} 个  ›", Modifier.clickable { category = labels.lastIndex }
                                .padding(10.dp), color = colors.primary, fontSize = 13.sp)
                        }
                    }
                }
                items((entries.size + 3) / 4) { row ->
                    Row(Modifier.fillMaxWidth()) {
                        repeat(4) { col ->
                            val brand = entries.getOrNull(row * 4 + col)
                            if (brand == null) Spacer(Modifier.weight(1f)) else Column(Modifier.weight(1f)
                                .clip(RoundedCornerShape(15.dp)).testTag("template:${brand.id}")
                                .clickable(role = Role.Button) { select(brand) }.padding(vertical = 6.dp),
                                horizontalAlignment = Alignment.CenterHorizontally) {
                                ProviderMark(brand, 44.dp)
                                Spacer(Modifier.height(6.dp))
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
