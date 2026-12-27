package app.daiyu.android.ui.components

import app.daiyu.android.ui.model.ConversationSummaryUi
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

internal data class ConversationDrawerGroup(
    val section: ConversationDrawerSection,
    val items: List<ConversationSummaryUi>,
) {
    val key: String get() = "section-$section"
}

internal sealed interface ConversationDrawerSection {
    data object Pinned : ConversationDrawerSection
    data object Today : ConversationDrawerSection
    data object UnknownOutput : ConversationDrawerSection
    data class Dated(val date: LocalDate) : ConversationDrawerSection {
        val label: String get() = date.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.SHORT))
    }
}

internal fun List<ConversationSummaryUi>.groupForDrawer(
    zoneId: ZoneId = ZoneId.systemDefault(),
    sortByLastOutput: Boolean = false,
    reverse: Boolean = false,
): List<ConversationDrawerGroup> {
    // Date mode keeps the existing update order within each frozen day.
    val ordered = if (sortByLastOutput) sortedByDescending {
        it.lastMessageAtMillis ?: Long.MIN_VALUE
    } else this
    val groups = linkedMapOf<ConversationDrawerSection, MutableList<ConversationSummaryUi>>()
    for (conversation in ordered) {
        val outputDate = sortByLastOutput && conversation.lastMessageAtMillis != null
        val section = when {
            conversation.isPinned -> ConversationDrawerSection.Pinned
            sortByLastOutput && !outputDate -> ConversationDrawerSection.UnknownOutput
            (if (outputDate) conversation.lastMessageIsToday else conversation.isToday) -> ConversationDrawerSection.Today
            else -> ConversationDrawerSection.Dated(
                Instant.ofEpochMilli(if (outputDate) checkNotNull(conversation.lastMessageAtMillis)
                    else conversation.dateGroupMillis).atZone(zoneId).toLocalDate(),
            )
        }
        groups.getOrPut(section) { mutableListOf() } += conversation
    }
    val grouped = groups.entries.sortedWith(compareBy<Map.Entry<ConversationDrawerSection, MutableList<ConversationSummaryUi>>> {
        when (it.key) {
            ConversationDrawerSection.Pinned -> 0
            ConversationDrawerSection.Today -> 1
            is ConversationDrawerSection.Dated -> if (sortByLastOutput) 1 else 2
            ConversationDrawerSection.UnknownOutput -> 3
        }
    }.thenByDescending {
        if (sortByLastOutput) it.value.first().lastMessageAtMillis ?: Long.MIN_VALUE
        else (it.key as? ConversationDrawerSection.Dated)?.date?.toEpochDay() ?: Long.MIN_VALUE
    })
        .mapTo(ArrayList<ConversationDrawerGroup>(groups.size)) { (section, items) ->
            val rows = when {
                !reverse || section == ConversationDrawerSection.UnknownOutput -> items.toList()
                sortByLastOutput && section == ConversationDrawerSection.Pinned -> {
                    // Only pinned rows can mix known and unknown output times.
                    val (known, unknown) = items.partition { it.lastMessageAtMillis != null }
                    known.asReversed() + unknown
                }
                else -> items.reversed()
            }
            ConversationDrawerGroup(section, rows)
        }
    if (reverse) {
        val start = if (grouped.firstOrNull()?.section == ConversationDrawerSection.Pinned) 1 else 0
        val end = if (grouped.lastOrNull()?.section == ConversationDrawerSection.UnknownOutput) grouped.lastIndex else grouped.size
        if (end - start > 1) grouped.subList(start, end).reverse()
    }
    return grouped
}

internal fun List<ConversationSummaryUi>.filterDrawerStatus(
    running: Boolean,
    completed: Boolean,
): List<ConversationSummaryUi> = if (!running && !completed) this else filter {
    if (it.isActiveRun) running else completed && it.hasCompletionMarker
}
