package app.daiyu.android.ui.components

import app.daiyu.android.ui.model.ConversationModeUi
import app.daiyu.android.ui.model.ConversationPaneUiState
import app.daiyu.android.ui.model.ConversationSummaryUi
import app.daiyu.android.ui.model.filterForFolder
import app.daiyu.android.ui.model.searchResults
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class ConversationDrawerGroupsTest {
    private val utc = ZoneId.of("UTC")

    private fun row(id: String, instant: String, label: String = instant) = ConversationSummaryUi(
        id, id, "", label, updatedAtMillis = Instant.parse(instant).toEpochMilli(), mode = ConversationModeUi.Chat,
    )

    private fun dated(date: String) = ConversationDrawerSection.Dated(LocalDate.parse(date))

    @Test fun sameDayUsesOneHeadingDespiteDifferentExactTimeLabels() {
        val rows = listOf(row("new", "2026-10-26T20:34:00Z", "2026/10/26 20:34"),
            row("old", "2026-10-26T08:14:00Z", "2026/10/26 08:14"))
        val groups = rows.groupForDrawer(utc)
        assertEquals(listOf(dated("2026-10-26")), groups.map { it.section })
        assertEquals(rows, groups.single().items)
        assertFalse((groups.single().section as ConversationDrawerSection.Dated).label.contains(":"))
        assertEquals("2026/10/26 20:34", rows.first().timeLabel)
    }

    @Test fun midnightSeparatesDaysWhileKeepingNewestFirstAndStableTies() {
        val rows = listOf(row("new", "2026-10-27T00:00:00Z"),
            row("tie-a", "2026-10-26T23:59:59Z"), row("tie-b", "2026-10-26T23:59:59Z"))
        val groups = rows.groupForDrawer(utc)
        assertEquals(listOf(dated("2026-10-27"), dated("2026-10-26")), groups.map { it.section })
        assertEquals(listOf("tie-a", "tie-b"), groups.last().items.map { it.id })
    }

    @Test fun localDateRatherThanUtcDateControlsTheBucket() {
        val rows = listOf(row("new", "2026-10-26T16:00:00Z"), row("old", "2026-10-26T15:59:59Z"))
        assertEquals(1, rows.groupForDrawer(utc).size)
        assertEquals(listOf(dated("2026-10-27"), dated("2026-10-26")),
            rows.groupForDrawer(ZoneId.of("Asia/Shanghai")).map { it.section })
    }

    @Test fun utcMidnightDoesNotSplitOneLocalDay() {
        val rows = listOf(row("new", "2026-10-27T01:00:00Z"), row("old", "2026-10-26T23:00:00Z"))
        assertEquals(listOf(dated("2026-10-26")),
            rows.groupForDrawer(ZoneId.of("America/Los_Angeles")).map { it.section })
    }

    @Test fun daylightSavingRepeatedHourAndLongDayStayInOneBucket() {
        val rows = listOf(row("late", "2026-11-02T04:59:00Z"), row("second-hour", "2026-11-01T06:30:00Z"),
            row("first-hour", "2026-11-01T05:30:00Z"), row("early", "2026-11-01T04:00:00Z"))
        val groups = rows.groupForDrawer(ZoneId.of("America/New_York"))
        assertEquals(listOf(dated("2026-11-01")), groups.map { it.section })
        assertEquals(rows, groups.single().items)
    }

    @Test fun identicalDisplayLabelsCannotMergeDifferentMonthsOrYears() {
        val rows = listOf(row("new-year", "2027-01-01T12:00:00Z", "same label"),
            row("previous-year", "2026-12-31T12:00:00Z", "same label"),
            row("previous-month", "2026-11-30T12:00:00Z", "same label"))
        assertEquals(listOf(dated("2027-01-01"), dated("2026-12-31"), dated("2026-11-30")),
            rows.groupForDrawer(utc).map { it.section })
    }

    @Test fun pinnedAndCapturedTodayRemainSeparateWithoutDuplicatingRows() {
        val rows = listOf(row("pin", "2026-10-26T12:00:00Z").copy(isPinned = true, isToday = true),
            row("today", "2026-10-26T11:00:00Z").copy(isToday = true), row("dated", "2026-10-25T12:00:00Z"))
        val groups = rows.groupForDrawer(utc)
        assertEquals(listOf(ConversationDrawerSection.Pinned, ConversationDrawerSection.Today, dated("2026-10-25")),
            groups.map { it.section })
        assertEquals(rows, groups.flatMap { it.items })
    }

    @Test fun disjointRunsMergeWithoutReorderingTheirRows() {
        val rows = listOf(row("first", "2026-10-26T12:00:00Z"), row("middle", "2026-10-25T12:00:00Z"),
            row("last", "2026-10-26T11:00:00Z"))
        val groups = rows.groupForDrawer(utc)
        assertEquals(listOf(dated("2026-10-26"), dated("2026-10-25")), groups.map { it.section })
        assertEquals(listOf("first", "last"), groups.first().items.map { it.id })
    }

    @Test fun folderAndSearchFilteringDoNotLeaveEmptyDateHeadings() {
        val rows = listOf(row("match-new", "2026-10-26T12:00:00Z").copy(folderId = "folder"),
            row("match-old", "2026-10-26T08:00:00Z").copy(folderId = "folder"),
            row("other", "2026-10-25T12:00:00Z").copy(folderId = "folder"),
            row("match-unfiled", "2026-10-24T12:00:00Z"))
        val state = ConversationPaneUiState(rows.filterForFolder("folder"), null, "match")
        val groups = state.searchResults().groupForDrawer(utc)
        assertEquals(listOf(dated("2026-10-26")), groups.map { it.section })
        assertEquals(listOf("match-new", "match-old"), groups.single().items.map { it.id })
        assertEquals(2, state.copy(searchQuery = "").searchResults().groupForDrawer(utc).size)
        assertEquals(0, state.copy(searchQuery = "missing").searchResults().groupForDrawer(utc).size)
    }

    @Test fun updatingAnOldConversationDoesNotMoveItsDayAheadOfNewerDays() {
        val old = row("old", "2026-11-15T12:00:00Z").copy(
            dateGroupMillis = Instant.parse("2026-10-29T08:00:00Z").toEpochMilli())
        val recent = row("recent", "2026-11-14T08:00:00Z")
        val today = row("today", "2026-11-15T10:00:00Z").copy(isToday = true)
        val groups = listOf(old, today, recent).groupForDrawer(utc)
        assertEquals(listOf(ConversationDrawerSection.Today, dated("2026-11-14"), dated("2026-10-29")),
            groups.map { it.section })
        assertEquals(listOf(old), groups.last().items)
        assertEquals(groups.map { it.section }, listOf(old.copy(updatedAtMillis = old.updatedAtMillis + 1000),
            today, recent).groupForDrawer(utc).map { it.section })
    }

    @Test fun groupingDateControlsLocalMidnightEvenWhenBothWereUpdatedToday() {
        val updated = Instant.parse("2026-11-15T12:00:00Z").toEpochMilli()
        val rows = listOf(row("earlier", "2026-10-29T15:59:59Z").let {
            it.copy(dateGroupMillis = it.updatedAtMillis, updatedAtMillis = updated)
        }, row("later", "2026-10-29T16:00:00Z").let {
            it.copy(dateGroupMillis = it.updatedAtMillis, updatedAtMillis = updated)
        })
        assertEquals(listOf(dated("2026-10-30"), dated("2026-10-29")),
            rows.groupForDrawer(ZoneId.of("Asia/Shanghai")).map { it.section })
    }

    @Test fun unpinningReturnsToTheStableDayWithoutDuplicatingTheConversation() {
        val old = row("old", "2026-11-15T12:00:00Z").copy(
            dateGroupMillis = Instant.parse("2026-10-29T08:00:00Z").toEpochMilli())
        assertEquals(ConversationDrawerSection.Pinned, listOf(old.copy(isPinned = true)).groupForDrawer(utc).single().section)
        assertEquals(dated("2026-10-29"), listOf(old).groupForDrawer(utc).single().section)
        assertEquals(listOf("old"), listOf(old).groupForDrawer(utc).flatMap { it.items }.map { it.id })
    }

    @Test fun emptyInputHasNoGroups() {
        assertEquals(emptyList<ConversationDrawerGroup>(), emptyList<ConversationSummaryUi>().groupForDrawer(utc))
    }
    @Test fun statusFiltersFollowTheVisibleIndicatorAndActiveWinsOverCompletion() {
        val base = row("ordinary", "2026-11-14T12:00:00Z")
        val rows = listOf(base, base.copy(id = "running", isActiveRun = true),
            base.copy(id = "done", hasCompletionMarker = true),
            base.copy(id = "both", isActiveRun = true, hasCompletionMarker = true))
        assertEquals(rows, rows.filterDrawerStatus(false, false))
        assertEquals(listOf("running", "both"), rows.filterDrawerStatus(true, false).map { it.id })
        assertEquals(listOf("done"), rows.filterDrawerStatus(false, true).map { it.id })
        assertEquals(listOf("running", "done", "both"), rows.filterDrawerStatus(true, true).map { it.id })
        assertEquals(4, rows.size)
    }

    @Test fun explicitDefaultIsIdenticalAndReverseReversesDaysAndRowsButKeepsPins() {
        val rows = listOf(row("pin", "2026-11-14T12:00:00Z").copy(isPinned = true),
            row("today-a", "2026-11-15T12:00:00Z").copy(isToday = true),
            row("today-b", "2026-11-15T11:00:00Z").copy(isToday = true),
            row("older", "2026-11-14T11:00:00Z"))
        assertEquals(rows.groupForDrawer(utc), rows.groupForDrawer(utc, sortByLastOutput = false, reverse = false))
        assertEquals(listOf("pin", "older", "today-b", "today-a"),
            rows.groupForDrawer(utc, reverse = true).flatMap { it.items }.map { it.id })
    }

    @Test fun lastOutputSortUsesMessageTimeAcrossFrozenDaysAndStableEqualTimes() {
        fun output(id: String, frozen: String, sent: String) = row(id, frozen).copy(
            lastMessageAtMillis = Instant.parse(sent).toEpochMilli())
        val rows = listOf(output("old-day", "2026-10-01T12:00:00Z", "2026-11-14T12:00:00Z"),
            output("new-day", "2026-11-14T12:00:00Z", "2026-11-13T12:00:00Z"),
            output("tie", "2026-11-14T13:00:00Z", "2026-11-13T12:00:00Z"))
        val groups = rows.groupForDrawer(utc, sortByLastOutput = true)
        assertEquals(listOf(dated("2026-11-14"), dated("2026-11-13")), groups.map { it.section })
        assertEquals(listOf("old-day", "new-day", "tie"), groups.flatMap { it.items }.map { it.id })
        assertEquals(listOf("tie", "new-day", "old-day"),
            rows.groupForDrawer(utc, sortByLastOutput = true, reverse = true).flatMap { it.items }.map { it.id })
    }

    @Test fun unknownOutputTimesStayLastInBothDirectionsAndEpochZeroRemainsValid() {
        val base = row("unknown", "2026-11-15T12:00:00Z")
        val rows = listOf(base, base.copy(id = "zero", lastMessageAtMillis = 0L),
            base.copy(id = "known", lastMessageAtMillis = 1000L))
        assertEquals(listOf("known", "zero", "unknown"),
            rows.groupForDrawer(utc, sortByLastOutput = true).flatMap { it.items }.map { it.id })
        assertEquals(listOf("zero", "known", "unknown"),
            rows.groupForDrawer(utc, sortByLastOutput = true, reverse = true).flatMap { it.items }.map { it.id })
        assertEquals(ConversationDrawerSection.UnknownOutput,
            rows.groupForDrawer(utc, sortByLastOutput = true).last().section)
    }

    @Test fun reverseOutputKeepsUnknownRowsStableInsidePinsAndAtTheEnd() {
        val base = row("base", "2026-11-15T12:00:00Z")
        fun item(id: String, time: Long? = null, pinned: Boolean = false) =
            base.copy(id = id, lastMessageAtMillis = time, isPinned = pinned)
        val rows = listOf(item("p1", pinned = true), item("new", 86_400_000L), item("u1"),
            item("p-new", 1000L, true), item("old", 0L), item("p2", pinned = true),
            item("u2"), item("p-old", 0L, true))
        val groups = rows.groupForDrawer(utc, sortByLastOutput = true, reverse = true)
        assertEquals(listOf(ConversationDrawerSection.Pinned, dated("1970-01-01"), dated("1970-01-02"),
            ConversationDrawerSection.UnknownOutput), groups.map { it.section })
        assertEquals(listOf("p-old", "p-new", "p1", "p2", "old", "new", "u1", "u2"),
            groups.flatMap { it.items }.map { it.id })
    }

    @Test fun lastOutputTodayClassificationUsesCapturedMessageDateInsteadOfCreationDate() {
        val row = row("continued", "2026-10-01T12:00:00Z").copy(lastMessageAtMillis = 1000L,
            lastMessageIsToday = true)
        assertEquals(ConversationDrawerSection.Today,
            listOf(row).groupForDrawer(utc, sortByLastOutput = true).single().section)
        assertEquals(dated("2026-10-01"), listOf(row).groupForDrawer(utc).single().section)
    }

}
