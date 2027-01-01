package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.MarkdownBlock
import app.daiyu.android.MarkdownBlock.Alignment.LEFT
import app.daiyu.android.MarkdownBlock.Alignment.RIGHT
import app.daiyu.android.MarkdownInline
import app.daiyu.android.diagnostics.ScrollTextTiming
import org.junit.Assert.*
import org.junit.Test

class MarkdownTableGridTest {
    @Test fun tableReadsTheLiveFenceWithoutOwningReservationsOrFollowState() {
        val viewport = StreamingTextClearance()
        val bounds: TableViewportBounds = viewport
        val text = Any()
        assertEquals(0f, bounds.availableHeight(null), 0f)
        assertFalse(bounds.whollyAboveViewport(null, 10))
        viewport.prepareLine(text, 14)
        viewport.setTypingPending(text, true)
        viewport.update(null, null, 0, 0, 30, protect = false, clampToViewport = false)
        assertEquals(Float.POSITIVE_INFINITY, bounds.availableHeight(null), 0f)
        viewport.update(null, null, 0, 0, 30, protect = true, clampToViewport = true)
        assertEquals(0f, bounds.availableHeight(null), 0f)
        assertFalse(bounds.whollyAboveViewport(null, 10))
        assertTrue(viewport.typingPending)
        assertEquals(14, viewport.reservedHeight(30, 60, following = true))
        viewport.prepareLine(text, 0)
        viewport.setTypingPending(text, false)
        assertFalse(viewport.typingPending)
        assertEquals(0, viewport.reservedHeight(30, 60, following = true))
    }

    @Test fun translationMatchesOnlyTheExactNativeRowsAtBothOpenCuts() {
        val edges = intArrayOf(0, 51, 157, 171, 350, 409, 480)
        for (height in listOf(1, 83, 800)) for (margin in listOf(0, 96)) {
            val tops = edges.flatMap { edge ->
                listOf(-margin - edge, height + margin - edge).flatMap { boundary ->
                    listOf(boundary - .25f, boundary.toFloat(), boundary + .25f)
                }
            }
            for (top in tops) {
                val rows = (0 until edges.lastIndex).filter { i ->
                    segmentNearViewport(top + edges[i], edges[i + 1] - edges[i], height, margin)
                }
                val first = rows.firstOrNull() ?: if (top >= height + margin) 0 else edges.lastIndex
                for (start in edges.indices) for (end in start..edges.lastIndex) {
                    assertEquals("top=$top height=$height margin=$margin [$start,$end)",
                        start == first && end == first + rows.size,
                        sameTableInterval(edges, start, end, top, height, margin))
                }
            }
        }
    }

    @Test fun equalRowCountCannotHideAJumpReversalOrMissingClip() {
        val edges = intArrayOf(0, 40, 80, 120, 160, 200)
        // Same two nodes across subpixel translations. Replacing even one of
        // them, including on a one-step reversal, requires native placement.
        assertTrue(sameTableInterval(edges, 1, 3, -50f, 60, 5))
        assertTrue(sameTableInterval(edges, 1, 3, -50.75f, 60, 5))
        assertFalse(sameTableInterval(edges, 1, 3, -90f, 60, 5))
        assertFalse(sameTableInterval(edges, 2, 4, -50f, 60, 5))
        assertFalse(sameTableInterval(edges, 1, 3, -50f, 66, 5))
        assertFalse(sameTableInterval(edges, 0, 0, -300f, 60, 5))
        assertFalse(sameTableInterval(edges, 5, 5, 100f, 60, 5))
        assertFalse(sameTableInterval(edges, 0, 5, 0f, 0, 5))
        for (top in listOf(Float.NaN, Float.NEGATIVE_INFINITY, Float.POSITIVE_INFINITY))
            assertFalse(sameTableInterval(edges, 0, 5, top, 60, 5))
    }

    @Test fun ordinaryBuildCannotInstallEitherShortTableTrial() {
        for (bands in listOf(false, true)) {
            val trial = ShortTableTrial(bands, visual = true)
            assertThrows(IllegalStateException::class.java) { trial.enter() }
            assertNull(ShortTableTrial.current)
            assertThrows(IllegalStateException::class.java) { trial.verify() }
            trial.window(!bands)
            trial.verify()
            trial.window(bands)
            assertThrows(IllegalStateException::class.java) { trial.verify() }
        }
    }

    @Test fun groupedByDefaultEvenOnEligibleShortTables() {
        val limit = shortRowShells(49, 6, true, 600)
        assertEquals(4, limit)
        assertEquals(0, trialRowShells(null, limit))
        assertEquals(0, trialRowShells(ShortTableTrial(bands = true), limit))
        assertEquals(limit, trialRowShells(ShortTableTrial(bands = false), limit))
        assertEquals(0, trialRowShells(ShortTableTrial(bands = false), 0))
    }

    @Test fun onlyGuardedShortWideRowsRecycleWithinOneBandAnd32Cells() {
        for (columns in 4..32) {
            val limit = shortRowShells(128, columns, true, 8192)
            assertTrue(limit in 1..4)
            assertTrue(limit * columns <= 32)
        }
        assertEquals(4, shortRowShells(4, 8, true, 1))
        assertEquals(0, shortRowShells(4, 8, false, 1))
        for (rows in listOf(3, 129)) assertEquals(0, shortRowShells(rows, 8, true, 50))
        for (cols in listOf(3, 33)) assertEquals(0, shortRowShells(4, cols, true, 50))
        for (units in listOf(0, 8193)) assertEquals(0, shortRowShells(4, 8, true, units))
    }

    @Test fun fixedGroupsOnlyKeepContiguousIdenticalAstAndNeverBorrowChangedOffsets() {
        fun block(i: Int) = MarkdownBlock.Paragraph(listOf(MarkdownInline.Text("p$i")))
        val blocks = List(17) { block(it) }
        val original = bodyRevealPlan(blocks, null)
        val added = bodyRevealPlan(blocks + block(17), original)
        assertSame(original.groups[0], added.groups[0])
        assertSame(original.groups[1], added.groups[1])
        assertNotSame(original.groups[2], added.groups[2])
        val changed = blocks.toMutableList().apply { this[6] = block(6) }
        val edited = bodyRevealPlan(changed, original)
        assertNotSame(original.groups[0], edited.groups[0])
        assertNotSame(original.groups[1], edited.groups[1])
        changed[9] = block(91234)
        val revised = bodyRevealPlan(changed, edited)
        assertSame(edited.groups[0], revised.groups[0])
        assertEquals(bodyRevealPlan(changed, null).slots, revised.groups.flatMap { it.slots })
        assertEquals(markdownLeafEnds(changed), revised.ends)
        assertEquals(17, original.slots.size)
        assertTrue(bodyRevealPlan(emptyList(), revised).groups.isEmpty())
    }

    // Opaque identities in place of composable lambdas. Exercise the production
    // owner and real return budget, without a composition, device or frame clock.
    private class Slot(val rows: List<Int>)
    private class WindowFixture(count: Int, individual: Boolean = false) {
        val edges = IntArray(count + 1) { it * 10 }
        val budget = ShortReturnBudget()
        val seats = Array(count) { ShortRowSeat(budget, 4, 12) }
        val events = mutableListOf<Pair<Int, Boolean>>()
        val owners = Array<ShortRowSeat.Owner>(count) { i -> object : ShortRowSeat.Owner {
            override fun setAside(hidden: Boolean) { events.add(i to hidden) }
        } }
        val window = ShortRowWindow(count, seats, true, individual, object : ShortRowSlots<Slot> {
            override fun allocate(count: Int): Array<Slot?> = arrayOfNulls(count)
            override fun row(index: Int, mask: Int, seat: ShortRowSeat?): Slot {
                assertSame(seats[index], seat)
                return Slot(listOf(index))
            }
            override fun band(start: Int, slots: Array<out Slot?>) = Slot(slots.filterNotNull().flatMap { it.rows })
        })

        init { for (i in seats.indices) seats[i].bind(owners[i]) }

        fun mount(vararg rows: Int): Array<out Slot?> {
            window.begin()
            for (i in rows) window.admit(i, -1)
            val bands = checkNotNull(window.window())
            window.placeAdmitted { }
            return bands
        }

        fun park(first: Int, end: Int, top: Float, height: Int, margin: Int, clock: ScrollTextTiming.RowClock? = null) {
            assertTrue(sameTableInterval(edges, first, end, top, height, margin))
            window.begin()
            for (i in first until end) window.admit(i, -1)
            window.keepOmitted(first, end, edges, top, height, margin, clock) { true }
            window.window()
            window.placeAdmitted { assertTrue(it in first until end) }
        }
    }

    @Test fun heldTranslationAgesBothCutsOnceEvenWhenTheChildAlsoRuns() {
        for (individual in listOf(false, true)) {
            val grid = WindowFixture(8, individual)
            val w = grid.window
            val clock = ScrollTextTiming.RowClock()
            val bands = grid.mount(0, 1, 2, 3, 4, 5, 6, 7)
            grid.park(2, 6, -25f, 30, 0, clock)
            assertEquals(4, grid.budget.held)
            assertFalse(w.contiguousFrom(2))
            assertTrue(w.prepareHeldTranslation(2, 6, grid.edges, -25f, 30, 0))
            w.cancelHeldTranslation()
            w.finishHeldTranslation(clock)
            for (pass in 2..8) {
                val top = -25f + pass * .25f
                assertTrue(sameTableInterval(grid.edges, 2, 6, top, 30, 0))
                if (pass == 6) {
                    grid.seats[3].unbind(grid.owners[3])
                    grid.seats[3].bind(grid.owners[3])
                }
                assertEquals(pass != 6, w.prepareHeldTranslation(2, 6, grid.edges, top, 30, 0))
                // Child runs independently after a good proof (4), or must place a rebound owner (6).
                if (pass == 4 || pass == 6) grid.park(2, 6, top, 30, 0, clock)
                w.finishHeldTranslation(clock)
                w.finishHeldTranslation(clock)
                assertEquals(pass * 4L, clock.warmWindow()[0])
                assertEquals(4, grid.budget.held)
                assertEquals(listOf(1, 0, 6, 7), grid.events.map { it.first })
            }
            assertFalse(w.prepareHeldTranslation(2, 6, grid.edges, -25f, 30, 0))
            val gaps = mutableListOf<Int>()
            w.begin()
            repeat(8) { i -> w.admit(i, -1) { gaps.add(it) } }
            assertSame(bands, w.window())
            assertEquals(listOf(8, 8, 8, 8), gaps)
            assertEquals(0, grid.budget.held)
        }
    }

    @Test fun losingASeatDuringDescentCannotPartiallyRenewTheOtherCut() {
        for (lost in listOf(3, 7)) {
            val grid = WindowFixture(8)
            val clock = ScrollTextTiming.RowClock()
            val w = grid.window
            grid.mount(0, 1, 2, 3, 4, 5, 6, 7)
            grid.park(2, 6, -25f, 30, 0, clock)
            assertTrue(w.prepareHeldTranslation(2, 6, grid.edges, -24f, 30, 0))
            grid.seats[lost].unbind(grid.owners[lost])
            grid.seats[lost].bind(grid.owners[lost])
            w.finishHeldTranslation(clock)
            assertEquals(4L, clock.warmWindow()[0])
            val gaps = mutableListOf<Int>()
            w.begin()
            repeat(8) { i -> w.admit(i, -1) { gaps.add(it) } }
            assertEquals(List(if (lost == 3) 4 else 3) { 1 }, gaps)
            assertEquals(0, grid.budget.held)
        }
    }

    @Test fun unchangedAdmissionsCannotHideEitherOpenReturnCut() {
        // With height 22 and margin 2 the return cuts are -24 and 46.
        // Row zero's bottom or row seven's top hits equality before a visible cut.
        for (prefix in listOf(true, false)) {
            val grid = WindowFixture(8)
            val w = grid.window
            val first = if (prefix) 3 else 2
            val end = first + 3
            val cut = if (prefix) -34f else -24f
            val inside = if (prefix) cut + .25f else cut - .25f
            grid.mount(0, 1, 2, 3, 4, 5, 6, 7)
            grid.park(first, end, inside, 22, 2)
            assertTrue(w.prepareHeldTranslation(first, end, grid.edges, inside, 22, 2))
            w.finishHeldTranslation()
            assertTrue(sameTableInterval(grid.edges, first, end, cut, 22, 2))
            assertFalse(w.prepareHeldTranslation(first, end, grid.edges, cut, 22, 2))
            w.finishHeldTranslation()
            grid.park(first, end, cut, 22, 2)
            assertEquals(7, w.windowSize)
            assertEquals(if (prefix) 1 else 0, w.firstRow)
            assertEquals(if (prefix) 7 else 6, w.lastRow)
            val retired = if (prefix) 0 else 7
            grid.seats[retired].unbind(grid.owners[retired])
            // No partial renewal of earlier picks on the failed preflight.
            val gaps = mutableListOf<Int>()
            w.begin()
            repeat(8) { i -> w.admit(i, -1) { gaps.add(it) } }
            assertEquals(listOf(3, 3, 3, 3), gaps)
        }
    }

    @Test fun parkedOnlyTranslationRejectsLostOwnersAndNeverMakesAdmissions() {
        for (above in listOf(true, false)) {
            val grid = WindowFixture(4)
            val w = grid.window
            val i = if (above) 3 else 0
            val cut = if (above) 4 else 0
            val top = if (above) -42f else 22f
            val limit = if (above) -60f else 40f
            grid.mount(i)
            grid.park(cut, cut, top, 20, 0)
            assertTrue(w.prepareHeldTranslation(cut, cut, grid.edges, top, 20, 0))
            w.finishHeldTranslation()
            assertFalse(w.hasAdmissions)
            assertEquals(1, grid.budget.held)
            assertFalse(w.prepareHeldTranslation(cut, cut, grid.edges, limit, 20, 0))
            grid.seats[i].unbind(grid.owners[i])
            grid.seats[i].bind(grid.owners[i])
            assertFalse(w.prepareHeldTranslation(cut, cut, grid.edges, top, 20, 0))
            grid.park(cut, cut, top, 20, 0)
            assertFalse(w.hadWindow)
            assertEquals(0, grid.budget.held)
        }
    }

    @Test fun changingBandsReuseOnlyPrivateVectorsAndNeverRewritePublishedSlots() {
        for ((count, separate) in listOf(128 to false, 4 to false, 12 to true)) {
            var fullVectors = 0
            val exposed = mutableListOf<Pair<Array<out Slot?>, List<Slot?>>>()
            val window = ShortRowWindow(count, null, false, separate, object : ShortRowSlots<Slot> {
                override fun allocate(count: Int): Array<Slot?> {
                    if (count == 128) fullVectors++
                    return arrayOfNulls(count)
                }
                override fun row(index: Int, mask: Int, seat: ShortRowSeat?) = Slot(listOf(index, mask))
                override fun band(start: Int, slots: Array<out Slot?>): Slot {
                    exposed.add(slots to slots.toList())
                    return Slot(slots.filterNotNull().flatMap { it.rows })
                }
            })
            repeat(32) { pass ->
                // Disappear with either one or both comparison buffers allocated.
                if (pass % 4 == 1) repeat(2) {
                    window.begin()
                    assertNull(window.window())
                    assertFalse(window.hadWindow)
                }
                val rows = listOf(pass % count, (pass + 2) % count).sorted()
                window.begin()
                for (index in rows) window.admit(index, pass)
                val result = checkNotNull(window.window())
                exposed.add(result to result.toList())
                assertEquals(rows.flatMap { listOf(it, pass) }, result.filterNotNull().flatMap { it.rows })
                assertEquals(listOf(0, 1), rows.map(window::position))
            }
            if (count == 128) assertEquals(3, fullVectors) // slots + two comparison vectors
            window.begin()
            assertNull(window.window())
            for ((slots, original) in exposed) assertEquals(original, slots.toList())
        }
    }

    @Test fun sparseWindowKeepsNativeOrderButOnlyPlacesAdmissionsAndRearmsBeforeReturn() {
        val grid = WindowFixture(8)
        val w = grid.window
        val initial = grid.mount(0, 1, 2, 5, 6, 7)
        val left = checkNotNull(initial[0])
        val right = checkNotNull(initial[1])
        assertEquals(listOf(0, 1, 2), left.rows)
        assertEquals(listOf(5, 6, 7), right.rows)
        assertFalse(w.contiguousFrom(0))

        w.begin()
        w.admit(2, -1)
        w.admit(5, -1)
        w.keepOmitted(2, 6, grid.edges, -25f, 30, 0) { true }
        val retained = checkNotNull(w.window())
        assertSame(initial, retained)
        assertEquals(6, w.windowSize)
        assertEquals(2, w.admittedCount)
        assertEquals(2, w.fullCount)
        assertFalse(w.contiguousFrom(2))
        assertEquals(listOf(1, 0, 6, 7), grid.events.map { it.first })
        val placed = mutableListOf<Pair<Int, Int>>()
        w.placeAdmitted { placed.add(it to w.position(it)) }
        assertEquals(listOf(2 to 2, 5 to 3), placed)
        // Two parked sides cannot turn non-contiguous admissions [2, 5] into [2, 4).
        assertFalse(w.prepareHeldTranslation(2, 4, grid.edges, -20f, 20, 0))

        w.begin()
        assertEquals(3, w.cover(1, 3)) // held: not continuously placed
        assertEquals(-1, w.cover(2, 3))
        val gaps = mutableListOf<Int>()
        for (i in listOf(0, 1, 2, 5, 6, 7)) w.admit(i, if (i == 1) 3 else -1) {
            assertEquals(i to false, grid.events.last())
            gaps.add(it)
        }
        val returned = checkNotNull(w.window())
        assertEquals(listOf(1, 1, 1, 1), gaps)
        assertEquals(0, grid.budget.held)
        assertEquals(5, w.fullCount)
        assertNotSame(left, returned[0])
        assertSame(right, returned[1])
    }

    @Test fun returnBandCannotCreateAdmissionsOrResurrectDisposedSlots() {
        val grid = WindowFixture(4)
        val w = grid.window
        grid.mount(0, 2)
        w.begin()
        w.keepOmitted(0, 0, grid.edges, 20f, 20, 0) { true }
        val retained = checkNotNull(w.window())
        // Row two starts exactly at the open return boundary. Missing row one
        // is not created even though it would have been inside that boundary.
        assertEquals(listOf(0), checkNotNull(retained[0]).rows)
        assertEquals(1, grid.budget.held)
        assertFalse(w.hasAdmissions)
        assertEquals(0, w.fullCount)
        assertFalse(w.contiguousFrom(0))
        w.placeAdmitted { fail("held row reached placement") }

        w.begin()
        w.keepOmitted(0, 0, grid.edges, 20f, 20, 0) { false }
        assertNull(w.window())
        assertFalse(w.hadWindow)
        grid.seats[0].unbind(grid.owners[0])
        assertEquals(0, grid.budget.held)
        w.begin()
        w.keepOmitted(0, 0, grid.edges, 20f, 20, 0) { error("no previous owner") }
        assertNull(w.window())
        assertEquals(3, w.cover(2, 3))
    }

    @Test fun eagerContentWithoutNativePlacementCannotSupplyAReturnSeat() {
        val grid = WindowFixture(4)
        val w = grid.window
        w.begin()
        repeat(4) { w.admit(it, -1) }
        w.window()
        assertTrue(w.contiguousFrom(0))
        w.begin()
        w.keepOmitted(4, 4, grid.edges, -40f, 40, 0) { true }
        assertNull(w.window())
        assertTrue(grid.events.isEmpty())
        grid.mount(0, 1, 2, 3)
        w.begin()
        w.keepOmitted(4, 4, grid.edges, -80f, 40, 0) { error("outside return reach") }
        assertNull(w.window())
        assertTrue(grid.events.isEmpty())
    }

    @Test fun sharedLastBandFreezesExpiryAcrossBothCutsButIndividualSeatsExpireAlone() {
        for (individual in listOf(false, true)) {
            val grid = WindowFixture(128, individual)
            val w = grid.window
            grid.mount(124, 125, 126, 127)
            for (pass in 1..9) {
                w.begin()
                val suffix = if (pass <= 6) 128 else 127
                for (i in 125 until suffix) w.admit(i, -1)
                w.keepOmitted(125, suffix, grid.edges, -1250f, 20, 0) { true }
                w.window()
                w.placeAdmitted { assertTrue(it in 125 until suffix) }
                if (pass == 8) {
                    assertTrue(grid.seats[124].expires)
                    assertFalse(grid.seats[127].expires)
                    assertEquals(4, w.windowSize)
                }
            }
            assertEquals(125, w.firstRow)
            assertEquals(if (individual) 127 else 126, w.lastRow)
            assertEquals(!individual, w.contiguousFrom(125))
            // The native disposal, not window retirement, releases the budget.
            assertEquals(2, grid.budget.held)
            for (i in listOf(124, 127)) grid.seats[i].unbind(grid.owners[i])
            assertEquals(0, grid.budget.held)
        }
    }

    @Test fun parkedSeatsExpireOnlyAfterEightSkipsAndCannotTransferADebt() {
        val budget = ShortReturnBudget()
        val calls = mutableListOf<Boolean>()
        val owner = object : ShortRowSeat.Owner {
            override fun setAside(hidden: Boolean) { calls.add(hidden) }
        }
        val first = ShortRowSeat(budget, 2, 6)
        val sibling = ShortRowSeat(budget, 2, 5)
        first.bind(owner)
        assertFalse(first.keep())
        first.placed()
        repeat(8) {
            assertFalse(first.expires)
            assertTrue(first.keep())
            assertTrue(first.held)
            assertEquals(1, budget.held)
        }
        assertTrue(first.expires)
        assertFalse(first.keep())
        sibling.bind(owner)
        sibling.placed()
        assertTrue(sibling.keep())
        assertFalse(sibling.expires)
        assertEquals(2, budget.held)
        sibling.unbind(owner)
        sibling.unbind(owner)
        assertFalse(sibling.held)
        assertEquals(1, budget.held)
        assertEquals(8, first.returning())
        assertFalse(first.expires)
        assertFalse(first.held)
        assertFalse(first.keep())
        assertEquals(0, budget.held)
        assertEquals(listOf(true, true, false), calls)
    }

    @Test fun layoutWindowEnforcesBothBudgetsAndRecency() {
        val pool = LayoutWindow<String, Int>(2, 9)
        pool.put("a", 1, 3); pool.put("b", 2, 3)
        assertEquals(1, pool["a"])
        pool.put("c", 3, 3)
        assertNull(pool["b"])
        pool.put("a", 4, 7)
        assertNull(pool["c"])
        assertEquals(4, pool["a"])
        pool.put("a", 5, 10)
        assertNull(pool["a"])
        pool.put("d", 6, 9)
        pool.clear()
        assertNull(pool["d"])
    }

    @Test fun narrowMotionSeparatesPaintFromNativeHeightEvidence() {
        val widths = intArrayOf(110, 90, 150)
        assertEquals(-1, visibleTableColumns(widths, 110, 90))
        assertEquals(2, movingColumnMask(widths, 110, 90))
        assertEquals(3, movingColumnMask(widths, 109, 91))
        assertEquals(6, movingColumnMask(widths, 110, 91))
        assertEquals(-1, movingColumnMask(widths, 0, 350))
        assertEquals(-1, nativeTableColumns(2, 0, widths.size))
        assertEquals(1, movingColumnMask(intArrayOf(96, 96), 0, 96))
        assertEquals(2, movingColumnMask(intArrayOf(96, 96), 96, 96))
    }

    private fun plain(text: String) = listOf(MarkdownInline.Text(text))

    @Test fun batchesTablesAndDeduplicatesOnlyEqualPlainCellInputs() {
        val header = listOf(plain("重复内容"), plain("重复内容"))
        val row = listOf(plain("重复内容"), plain("重复内容"))
        val rich = listOf(listOf(MarkdownInline.Link(plain("链接文字"), "https://example.org")), emptyList())
        val table = MarkdownBlock.Table(header, listOf(row, rich, row), listOf(LEFT, RIGHT))
        val second = table.copy(header = listOf(plain("Next head"), plain("x")))
        assertEquals(listOf(
            MarkdownTableWarmCell("重复内容", LEFT, true), MarkdownTableWarmCell("重复内容", RIGHT, true),
            MarkdownTableWarmCell("重复内容", LEFT, false), MarkdownTableWarmCell("重复内容", RIGHT, false),
            MarkdownTableWarmCell("Next head", LEFT, true),
        ), markdownTableWarmCells(listOf(table, second)).toList())
    }

    @Test fun skipsGroupedSmallAndContinuationTablesAndBoundsLargeBursts() {
        val header = listOf(plain("first column"))
        val rows = (1..400).map { listOf(plain("row $it")) }
        val table = MarkdownBlock.Table(header, rows, listOf(LEFT))
        assertTrue(markdownTableWarmCells(listOf(table.copy(headerVisible = false), table.copy(widthHeader = header),
            table.copy(rows = rows.take(2)), table.copy(header = List(33) { header.single() }))).isEmpty())
        val cells = markdownTableWarmCells(listOf(table)).toList()
        assertEquals(128, cells.size)
        assertEquals("first column", cells.first().text)
        assertEquals("row 127", cells.last().text)
        val longRows = (1..400).map { listOf(plain("a".repeat(248) + " $it")) }
        val bounded = markdownTableWarmCells(listOf(table.copy(rows = longRows)))
        assertTrue(bounded.size < 128 && bounded.sumOf { it.text.length } <= 4096)
    }

    @Test fun sameBudgetsDriveHiddenHeaderRichAndEmptyCellOffsets() {
        val row = listOf(listOf(MarkdownInline.Emphasis(plain("abc"), true, false)), emptyList())
        val table = MarkdownBlock.Table(listOf(plain("A"), plain("B")), listOf(row, row), listOf(LEFT, RIGHT), headerVisible = false)
        val lengths = markdownTableCellLengths(table)
        assertEquals(listOf(listOf(1, 1), listOf(3, 1), listOf(3, 1)), lengths)
        assertEquals(listOf(listOf(0, 0), listOf(0, 3), listOf(4, 7)), markdownTableCellOffsets(table, lengths))
    }

    @Test fun strokeUsesTheSameWholePixelCeilingAsTheFixedBorder() {
        for ((density, pixels) in listOf(1f to 1, 1.25f to 2, 1.5f to 2, 2f to 2, 2.625f to 3, 3.5f to 4)) {
            assertEquals(pixels, markdownTableGridStrokePx(density))
        }
    }

    @Test fun halfDpGridKeepsAtLeastOnePhysicalPixelAcrossDensities() {
        for ((density, pixels) in listOf(1f to 1, 1.25f to 1, 1.5f to 1, 2f to 1, 2.625f to 2, 3.5f to 2)) {
            assertEquals(pixels, markdownTableGridStrokePx(0.5f * density))
        }
    }

    @Test fun everyIntersectionAndOrdinaryGridPixelIsPaintedExactlyOnce() {
        val widths = listOf(20, 25, 30)
        for (stroke in 1..4) for (top in listOf(false, true)) for (rtl in listOf(false, true)) {
            val height = 17
            val rectangles = markdownTableGridRects(widths, height, stroke, top, rtl)
            for (y in 0 until height) for (x in 0 until widths.sum()) {
                val painted = rectangles.count { x in it.left until it.right && y in it.top until it.bottom }
                val logicalX = if (rtl) widths.sum() - 1 - x else x
                val expected = (top && y < stroke) || listOf(20, 45).any { logicalX in it - stroke / 2 until it - stroke / 2 + stroke }
                assertEquals("stroke=$stroke top=$top rtl=$rtl ($x,$y)", if (expected) 1 else 0, painted)
            }
        }
    }

    @Test fun oddAndEvenStrokesReflectExactlyInRtl() {
        val widths = listOf(21, 26, 32)
        for (stroke in 1..4) {
            val ltr = markdownTableGridRects(widths, 23, stroke, true, false)
            val rtl = markdownTableGridRects(widths, 23, stroke, true, true)
            assertEquals(ltr.map { it.copy(left = widths.sum() - it.right, right = widths.sum() - it.left) }, rtl)
        }
    }

    @Test fun headerHasNoTopSeparatorAndSingleColumnsHaveNoVerticalSeparator() {
        assertTrue(markdownTableGridRects(listOf(40), 20, 3, false, false).isEmpty())
        assertEquals(listOf(MarkdownTableGridRect(0, 0, 40, 3)), markdownTableGridRects(listOf(40), 20, 3, true, false))
        val header = markdownTableGridRects(listOf(20, 20), 20, 3, false, false)
        assertEquals(listOf(MarkdownTableGridRect(19, 0, 22, 20)), header)
    }

    @Test fun shortRowsNeverProduceNegativeOrOverlappingRectangles() {
        for (height in 0..4) {
            val rectangles = markdownTableGridRects(listOf(20, 20), height, 3, true, false)
            assertTrue(rectangles.all { it.top >= 0 && it.bottom <= height && it.top < it.bottom })
            for (y in 0 until height) for (x in 0 until 40) {
                val expected = y < minOf(3, height) || x in 19..21
                val count = rectangles.count { x in it.left until it.right && y in it.top until it.bottom }
                assertEquals("short row height=$height ($x,$y)", if (expected) 1 else 0, count)
            }
        }
    }

    @Test fun adjacentRowsMeetWithoutAnAlphaOverlapOrAGap() {
        val widths = listOf(20, 25)
        for (stroke in 1..4) {
            val rows = markdownTableGridRects(widths, 13, stroke, false, false) +
                markdownTableGridRects(widths, 19, stroke, true, false).map { it.copy(top = it.top + 13, bottom = it.bottom + 13) }
            for (y in 0 until 32) {
                assertEquals(1, rows.count { 20 in it.left until it.right && y in it.top until it.bottom })
            }
        }
    }

    @Test fun scrolledGridStaysInsideTheWholePixelFrameInset() {
        val widths = listOf(20, 25, 30)
        for (stroke in 1..4) for (scroll in listOf(0, 1, 7, 23)) for (rtl in listOf(false, true)) {
            val viewport = 40
            val height = 17
            val grid = markdownTableGridRects(widths, height, stroke, true, rtl)
            for (y in 0 until height + stroke * 2) for (x in 0 until viewport) {
                val frame = x < stroke || x >= viewport - stroke || y < stroke || y >= height + stroke
                val interior = x in stroke until viewport - stroke && y in stroke until height + stroke
                val contentX = x - stroke + scroll
                val contentY = y - stroke
                val paints = (if (frame) 1 else 0) + if (interior) grid.count {
                    contentX in it.left until it.right && contentY in it.top until it.bottom
                } else 0
                assertTrue("frame/grid overlap: stroke=$stroke scroll=$scroll rtl=$rtl ($x,$y)", paints <= 1)
                if (interior && contentY < stroke) assertEquals(1, paints)
            }
        }
    }

}
