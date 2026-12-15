package app.daiyu.android.ui.screens.settings

import androidx.compose.runtime.Composable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.ui.components.imeCursorBrush
import app.daiyu.android.ui.components.managedInput
import app.daiyu.android.ui.haptics.miuix.IconButton
import app.daiyu.android.ui.icons.DaiyuIcon
import app.daiyu.android.ui.icons.DaiyuIcons
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun CurrentBadge(modifier: Modifier = Modifier) {
    val colors = MiuixTheme.colorScheme
    Text("当前", modifier.background(colors.primaryContainer, RoundedCornerShape(7.dp))
        .padding(horizontal = 6.dp, vertical = 2.dp), fontSize = 11.sp, lineHeight = 16.sp,
        fontWeight = FontWeight.Medium, color = colors.onPrimaryContainer)
}

@Composable
internal fun ProviderSearch(query: String, onQuery: (String) -> Unit, placeholder: String, tag: String,
    inset: Dp = 16.dp, inSheet: Boolean = false, sort: (() -> Unit)? = null, sorted: Boolean = false) {
    val c = MiuixTheme.colorScheme
    val size = if (inSheet) 13.sp else 14.sp
    Row(Modifier.padding(horizontal = inset).fillMaxWidth()
        .background(if (inSheet) c.surfaceContainerHighest else settingsCardColor(), RoundedCornerShape(15.dp))
        .heightIn(min = if (inSheet) 43.dp else 47.dp).padding(start = 14.dp, end = 3.dp),
        verticalAlignment = Alignment.CenterVertically) {
        DaiyuIcon(DaiyuIcons.Search, null, tint = c.onSurfaceVariantSummary, size = 19.dp)
        BasicTextField(value = query, onValueChange = onQuery, singleLine = true,
            textStyle = MiuixTheme.textStyles.body1.copy(color = c.onSurface, fontSize = size),
            cursorBrush = imeCursorBrush(c.primary),
            modifier = Modifier.managedInput().weight(1f).padding(horizontal = 9.dp, vertical = 11.dp)
                .testTag(tag).semantics { contentDescription = placeholder },
            decorationBox = { input -> Box {
                if (query.isEmpty()) Text(placeholder, color = c.onSurfaceVariantSummary,
                    style = MiuixTheme.textStyles.body1.copy(fontSize = size))
                input()
            } })
        if (query.isNotEmpty()) IconButton(onClick = { onQuery("") }, modifier = Modifier.size(42.dp).testTag("$tag-clear")) {
            DaiyuIcon(DaiyuIcons.Close, "清除搜索", tint = c.onSurfaceVariantSummary, size = 17.dp)
        }
        if (sort != null) {
            Spacer(Modifier.size(1.dp, 18.dp).background(c.onSurface.copy(alpha = .10f)))
            IconButton(onClick = sort, modifier = Modifier.testTag("provider-sort").semantics { contentDescription = "排序方式" }) {
                DaiyuIcon(Icons.Rounded.Tune, null, size = 20.dp, tint = if (sorted) c.primary else c.onSurfaceVariantSummary)
            }
        }
    }
}

@Composable
internal fun ProviderValue(text: String) {
    val color = MiuixTheme.colorScheme.onSurfaceVariantSummary
    Text(text, fontSize = 13.sp, color = color, modifier = Modifier.padding(end = 5.dp))
    DaiyuIcon(DaiyuIcons.ChevronRight, null, size = 17.dp, tint = color)
}
