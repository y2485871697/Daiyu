package app.daiyu.android.ui.screens.stats

import android.text.format.DateFormat
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.R
import app.daiyu.android.ui.components.UsageAction
import app.daiyu.android.ui.components.UsageBody as Text
import app.daiyu.android.ui.components.UsageGlassDialog
import app.daiyu.android.ui.components.usagePalette
import app.daiyu.android.ui.haptics.clickable
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle

@Composable
internal fun UsageDateRangePicker(
    start: LocalDate?,
    end: LocalDate?,
    editEnd: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (LocalDate?, LocalDate?) -> Unit,
) {
    // Draft changes stay in the sheet until confirmed, including clearing either bound.
    var from by remember { mutableStateOf(start) }
    var to by remember { mutableStateOf(end) }
    var editingEnd by remember { mutableStateOf(editEnd) }
    val today = LocalDate.now()
    var month by remember { mutableStateOf(YearMonth.from((if (editEnd) end else start) ?: end ?: start ?: today)) }
    val colors = usagePalette()
    val locale = LocalConfiguration.current.locales[0]
    val formatter = remember(locale) {
        DateTimeFormatter.ofPattern(DateFormat.getBestDateTimePattern(locale, "yMMMM"), locale)
    }
    fun pick(date: LocalDate) {
        if (editingEnd) {
            to = date
            if (from?.isAfter(date) == true) {
                from = date
                editingEnd = false
            }
        } else {
            from = date
            if (to?.isBefore(date) == true) to = date
            editingEnd = true
        }
    }
    UsageGlassDialog(title = stringResource(R.string.stats_model_filter_datetime_title), onDismiss = onDismiss) {
        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (isEnd in listOf(false, true)) {
                    val date = if (isEnd) to else from
                    val active = isEnd == editingEnd
                    val label = stringResource(if (isEnd) R.string.stats_model_filter_end else R.string.stats_model_filter_start)
                    val shape = RoundedCornerShape(14.dp)
                    Box(Modifier.weight(1f).clip(shape)
                        .background(if (active) colors.selectionContainer else colors.bubble)
                        .then(if (active) Modifier.border(1.dp, colors.accent, shape) else Modifier)
                        .semantics { selected = active }.clickable(role = Role.Button) {
                            editingEnd = isEnd
                            if (date != null) month = YearMonth.from(date)
                        }) {
                        Column(Modifier.fillMaxWidth().padding(vertical = 9.dp),
                            horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(label, fontSize = 12.sp, color = colors.toolbar)
                            Text(formatUsageDate(date) ?: stringResource(R.string.stats_model_filter_datetime_placeholder),
                                fontSize = 15.sp, fontWeight = FontWeight.Medium, textAlign = TextAlign.Center)
                        }
                        if (date != null) {
                            Icon(Icons.Rounded.Close, stringResource(R.string.action_clear) + " " + label,
                                Modifier.align(Alignment.TopEnd).size(32.dp).clip(CircleShape)
                                    .clickable(role = Role.Button) { if (isEnd) to = null else from = null }.padding(9.dp),
                                tint = colors.toolbar)
                        }
                    }
                }
            }
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(month.format(formatter), Modifier.weight(1f), fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                Text(stringResource(R.string.stats_model_filter_preset_today), color = colors.accent,
                    modifier = Modifier.clickable(role = Role.Button) { month = YearMonth.from(today); pick(today) }
                        .padding(horizontal = 10.dp, vertical = 12.dp))
                for (step in listOf(-1L, 1L)) {
                    val target = month.plusMonths(step)
                    val enabled = target.year >= minOf(2020, today.year) && target <= YearMonth.from(today)
                    Icon(Icons.Rounded.ChevronRight, target.format(formatter),
                        Modifier.size(42.dp).clip(CircleShape).clickable(enabled = enabled, role = Role.Button) {
                            month = target
                        }.padding(9.dp).rotate(if (step < 0) 180f else 0f),
                        tint = if (enabled) colors.toolbar else colors.line)
                }
            }
            Row(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                DayOfWeek.values().forEach { day ->
                    Text(day.getDisplayName(TextStyle.NARROW, locale), Modifier.weight(1f),
                        color = colors.toolbar, textAlign = TextAlign.Center, fontSize = 12.sp)
                }
            }
            val offset = month.atDay(1).dayOfWeek.value - 1
            repeat(6) { week ->
                Row(Modifier.fillMaxWidth()) {
                    repeat(7) { weekday ->
                        val day = week * 7 + weekday - offset + 1
                        val cell = Modifier.weight(1f).height(42.dp)
                        if (day in 1..month.lengthOfMonth()) {
                            CalendarDay(cell, month.atDay(day), from, to, today, ::pick)
                        } else Spacer(cell)
                    }
                }
            }
        }
        val first = from
        val last = to
        val count = if (first != null && last != null) " · " + usageDayCount(first, last) else ""
        Row(Modifier.fillMaxWidth().padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            UsageAction(stringResource(R.string.action_cancel), onDismiss, modifier = Modifier.weight(1f))
            UsageAction(stringResource(R.string.stats_model_filter_set) + count, { onConfirm(first, last) },
                modifier = Modifier.weight(1.8f), primary = true)
        }
    }
}

@Composable
private fun CalendarDay(
    modifier: Modifier,
    date: LocalDate,
    start: LocalDate?,
    end: LocalDate?,
    today: LocalDate,
    onPick: (LocalDate) -> Unit,
) {
    val colors = usagePalette()
    val edge = date == start || date == end
    val inside = start != null && end != null && date in start..end
    val shape = when {
        date == start && date == end -> CircleShape
        date == start -> RoundedCornerShape(topStart = 20.dp, bottomStart = 20.dp)
        date == end -> RoundedCornerShape(topEnd = 20.dp, bottomEnd = 20.dp)
        else -> RoundedCornerShape(0.dp)
    }
    Box(modifier.semantics { contentDescription = date.toString(); selected = edge || inside }
        .clickable(enabled = date <= today, role = Role.Button) { onPick(date) }
        .padding(vertical = 3.dp).background(if (inside && start != end) colors.selectionContainer else Color.Transparent, shape),
        contentAlignment = Alignment.Center) {
        Box(Modifier.size(36.dp).background(if (edge) colors.primary else Color.Transparent, CircleShape),
            contentAlignment = Alignment.Center) {
            Text(date.dayOfMonth.toString(), fontSize = 14.sp,
                fontWeight = if (edge || date == today) FontWeight.SemiBold else FontWeight.Normal,
                color = when {
                    edge -> colors.onPrimary
                    date > today -> colors.muted.copy(alpha = .5f)
                    date == today -> colors.accent
                    else -> colors.text
                })
        }
    }
}
