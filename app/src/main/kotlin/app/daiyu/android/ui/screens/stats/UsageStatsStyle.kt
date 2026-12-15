package app.daiyu.android.ui.screens.stats

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp
import app.daiyu.android.ui.app.LocalAppearanceDark
import app.daiyu.android.ui.components.UsagePalette
import app.daiyu.android.ui.components.usageCardSurface

/** Statistics only: shared usage dialogs and settings cards keep their own surfaces. */
internal class StatsColors(val dark: Boolean) {
    private val base = UsagePalette(dark)
    val text = if (dark) base.text else Color(0xFF282532)
    val muted = if (dark) base.muted else Color(0xFF585666)
    val toolbar = if (dark) base.toolbar else muted
    val accent = if (dark) base.accent else Color(0xFF6C5189)
    val total = if (dark) base.text else Color(0xFF60447D)
    val line = if (dark) base.line else Color(0xFFE5E4EC)
    val bubble = if (dark) base.bubble else Color(0xFFF6F6F9)
    val primary = if (dark) base.primary else Color(0xFFEAE3F3)
    val onPrimary = if (dark) base.onPrimary else Color(0xFF5C4178)
    val heatmapEmpty = base.heatmapEmpty
    private val modelTints = if (dark) listOf(base.accent, base.toolbar, base.muted) else listOf(
        Color(0xFF78549F), Color(0xFFB39BD3), Color(0xFFCE9253), Color(0xFF438989), Color(0xFF6486C1),
    )
    fun modelTint(index: Int) = modelTints[index % modelTints.size]
}

private val lightStatsColors = StatsColors(dark = false)
private val darkStatsColors = StatsColors(dark = true)

@Composable
internal fun statsColors() = if (LocalAppearanceDark.current) darkStatsColors else lightStatsColors

@Composable
internal fun statsInset() = if (LocalConfiguration.current.screenWidthDp <= 370) 12.dp else 16.dp

@Composable
internal fun Modifier.statsSurface(first: Boolean = true, last: Boolean = true, total: Boolean = false): Modifier {
    if (LocalAppearanceDark.current) return usageCardSurface(first = first, last = last)
    val top = if (first) 21.dp else 0.dp
    val bottom = if (last) 21.dp else 0.dp
    val shape = RoundedCornerShape(top, top, bottom, bottom)
    val edge = if (total) Color(0xFFD8CEE6) else statsColors().line
    return clip(shape).background(Color.White).border(1.dp, edge, shape)
}

@Composable
internal fun StatsUsageSurface(
    modifier: Modifier = Modifier,
    total: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(modifier.fillMaxWidth().statsSurface(total = total), content = content)
}

internal enum class StatsTone(val fill: Color, val ink: Color) {
    Purple(Color(0xFFF0EBF8), Color(0xFF715397)),
    Teal(Color(0xFFE5F4F2), Color(0xFF26726A)),
    Blue(Color(0xFFEAF0FB), Color(0xFF3A619E)),
    Amber(Color(0xFFFCF0DF), Color(0xFF975622)),
    Rose(Color(0xFFFAEBF0), Color(0xFFA64D62)),
}

@Composable
internal fun StatsTile(icon: ImageVector, tone: StatsTone) {
    val colors = statsColors()
    val compact = LocalConfiguration.current.screenWidthDp <= 370
    Box(Modifier.size(if (compact) 27.dp else 30.dp)
        .background(if (colors.dark) colors.bubble else tone.fill, RoundedCornerShape(10.dp)),
        contentAlignment = Alignment.Center) {
        Icon(icon, null, Modifier.size(18.dp), tint = if (colors.dark) colors.toolbar else tone.ink)
    }
}

@Composable
internal fun StatsDivider() {
    Box(Modifier.fillMaxWidth().height(1.dp).background(statsColors().line))
}
