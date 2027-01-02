"""Source wiring only; native validation and replay evidence require the performance APK."""
from pathlib import Path
import unittest

SRC = Path(__file__).resolve().parents[1] / 'app/src'
MAIN = SRC / 'main/kotlin/app/daiyu/android'
UI = MAIN / 'ui/screens/chat/conversation'
PERF = SRC / 'performanceTest/kotlin/app/daiyu/android'


class ShortGeometryContract(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.message = (UI / 'MessageMarkdown.kt').read_text()
        cls.viewport = (UI / 'MarkdownTableViewport.kt').read_text()
        cls.window = (UI / 'ShortRowWindow.kt').read_text()
        cls.geometry = (UI / 'PinnedTableGeometry.kt').read_text()
        cls.short = cls.geometry.split('internal class ShortTableGeometry {', 1)[1]

    def test_static_plain_admission_only_and_no_short_batch(self):
        gate = self.message.split('val canWindow =', 1)[1].split('if (table.rows.size >= 128)', 1)[0]
        for token in ('cellOffsets == null', 'table.headerVisible', 'table.widthHeader == null',
                      'plainWindowRows(table)', 'visibility.value >= end', 'val windowed = fullyShown',
                      'val stableShort = windowed && table.rows.size in 3..127 && (compact || pinned)',
                      'guard == null && playback == null && paintOffset >= 0',
                      'paintOffset.toLong() + end <= it.baselineEnd', 'it.staticBaseline(it.baselineEnd, null)',
                      '!it.hasRemaining'):
            self.assertIn(token, gate)
        self.assertIn('guard, playback, pinned, stableShort, paintOffset, horizontal, '
                      'directInk = spentRows, rowTrace = shortTrace, directStatic = stableShort && shortTrace == null, frame = frame, '
                      'directInset = if (bodyWidth != null) gridStroke else -1)', ' '.join(self.message.split()))
        self.assertIn('val batch = if (pinEndpoint && count >= 129 && guard == null && playback == null)', self.viewport)
        self.assertIn('stableShort && count in 4..128 && guard == null && playback == null', self.viewport)
        self.assertIn('if (batch != null) viewport.geometry else null, shortSlot', self.viewport)

    def test_two_bounded_viewport_publications_share_the_exact_key_not_the_long_slot(self):
        self.assertIn('val shortGeometry = ShortTableGeometry()', self.viewport)
        self.assertEqual(2, self.short.count('private var '))
        for token in ('table.rows.size !in 3..127', 'columns.size !in 1..512', 'PinnedTableInput.freeze(',
                      'input.cells.sumOf { it.length } <= 8192', 'it.entry.input.matches(input)'):
            self.assertIn(token, self.short)
        for token in ('columns == other.columns && cells == other.cells', 'inset == other.inset',
                      'TableCellMetrics(checkNotNull(it.innerPx), it.header, it.body)',
                      'density === other.density', 'resolver === other.resolver', 'direction == other.direction',
                      'scale == other.scale', 'pixels == other.pixels', 'config == other.config'):
            self.assertIn(token, self.geometry)
        for token in ('hashCode(', 'Placeable', 'LayoutCoordinates', 'TextLayoutResult', 'tableDecision('):
            self.assertNotIn(token, self.short)

    def test_font_recompute_is_not_a_hit_or_an_array_shortcut(self):
        self.assertIn('measurer: TextMeasurer) = derivedStateOf', self.viewport)
        lookup = self.viewport.split('private class ShortBoundaries', 1)[1].split('private class TableBoundaries', 1)[0]
        self.assertIn('active?.let { return it.edges.value }', lookup)
        self.assertIn('pinnedEdges(input, measurer)', lookup)
        self.assertLess(lookup.index('val edges = entry.edges.value'), lookup.index('shortGeometryLookup(old?.agrees(edges) == true)'))
        self.assertIn('generation === edges', self.short)
        self.assertNotIn('tableDecision(', lookup)

    def test_only_short_plain_heights_cross_from_live_to_static(self):
        bind = self.viewport.split('val height = if (table.rows.size in 3..127)', 1)[1].split('} else rememberTextMeasurer', 1)[0]
        self.assertIn('val bound = shortHeights.bind(environment)', bind)
        self.assertIn('remember(shortSlot, table, columns, bound, inset)', bind)
        self.assertIn('ShortBoundaries(shortSlot, input, bound)', bind)
        self.assertIn('ShortTableGeometry.freeze(table, columns, inset, environment)', bind)
        self.assertIn('frozenTableEdges(input.cells, input.columns, input.inset, measurer)', self.viewport)
        self.assertIn('if (i == 0) spec.header else spec.body, cells[i * width + j]', self.viewport)
        self.assertNotIn('TextLayoutResult', bind)

    def test_only_complete_native_placement_can_publish_and_selection_stays_eager(self):
        rows = self.viewport.split('SubcomposeLayout(state = rowLayout, modifier = display) { incoming ->', 1)[1]
        eager, window = rows.split('val edges = boundaries.edges.value', 1)
        self.assertIn('mismatch.value || selection.value', eager)
        self.assertIn('if (admitted < end) prefix(admitted) else if (batch == null) eager(count)', eager)
        self.assertIn('repeat(length) { nativeRows.admit(it, -1) { gap -> returning(gap) } }', eager)
        self.assertIn('return List(length) { native(it, group) }', eager)
        self.assertIn('subcompose(index) { content(index) }.single()', eager)
        self.assertIn('else group[nativeRows.position(index)]', eager)
        self.assertIn('child.measure(incoming)', eager)
        native = window.split('nativeRows?.begin()', 1)[1]
        place, loop = native.split('var nextRow = first', 1)
        self.assertLess(place.index('val row = native(i, group)'), place.index('row.height != h || row.width != width'))
        self.assertLess(place.index('row.height != h || row.width != width'), place.index('row.placeRelative(0, edges[i])'))
        order = ['pinEndpoint && i == count - 1',
                 'i == count - 1 && (stableShort || pinEndpoint || moving?.nativeEndpoint == true)',
                 'nativeRows.admit(i, mask)', 'else placeNative(i, emptyList())',
                 'if (mask == -1) ungroupedFull++', 'val group = composeWindow()',
                 'nativeRows.placeAdmitted { placeNative(it, group) }', 'val mounted = nativeRows?.fullCount ?: ungroupedFull',
                 'boundaries.short?.placed(edges, mounted, changed)', 'if (changed) mismatch.value = true']
        positions = [loop.index(item) for item in order]
        self.assertEqual(sorted(positions), positions)
        self.assertIn('if (mask == -1) fullCount++', self.window)
        invalid, publish = self.short.split('if (mismatch || mounted != edges.lastIndex) {', 1)[1].split('if (old != null && old.agrees(edges))', 1)
        self.assertIn('previous = null', invalid)
        self.assertIn('return', invalid)
        self.assertIn('recent = Verified(entry, edges)', publish)
        self.assertNotIn('baselineDraw(', self.viewport)
        self.assertIn('drawContent()\n                ink.baselineDraw(inkOffset, text.length)', self.message)

    def test_row_bands_only_reuse_complete_identity_and_keep_native_order(self):
        content = self.window
        window = content.split('fun window():', 1)[1]
        for token in ('if (next != null) positions[i] = n++', 'if (prior?.get(i) !== frozen[i]) unchanged = false',
                      'if (!occupied) continue', 'if (unchanged) checkNotNull(bands)[band]',
                      'else content.band(start, frozen.copyOfRange(start, stop))'):
            self.assertIn(token, window)
        for token in ('Measurable', 'Placeable', 'LayoutCoordinates'):
            self.assertNotIn(token, content)
        compose = self.viewport.split('fun composeWindow()', 1)[1].split('fun native(', 1)[0]
        for token in ('nativeRows?.window() ?: return emptyList()', 'for (band in firstBand..nativeRows.lastRow / ROW_BAND)',
                      'subcompose(nativeRows.bandKey(band), render)', 'for (i in group.indices) children.add(group[i])'):
            self.assertIn(token, compose)
        self.assertNotIn('subcompose(NativeRowContent::class', self.viewport)

    def test_short_trial_changes_only_eligible_shells_and_counts_actual_admitted_windows(self):
        gradle = (SRC.parent / 'build.gradle.kts').read_text()
        builds = gradle.split('    buildTypes {', 1)[1]
        debug, release = builds.split('        release {', 1)
        self.assertIn('buildConfigField("boolean", "PERF_TABLE_AB", "false")', debug)
        self.assertIn('"PERF_TABLE_AB", (daiyuPhysicalPerformance && daiyuSyntheticApplication).toString()', release)
        self.assertEqual(gradle.count('"PERF_TABLE_AB"'), 2)
        self.assertIn('val eligible = if (BuildConfig.PERF_TABLE_AB) '
                      'shortRowShells(count, columns.size, guard != null && !pinEndpoint, end) else 0',
                      ' '.join(self.viewport.split()))
        self.assertIn('val trial = if (eligible > 0) ShortTableTrial.current else null', self.viewport)
        self.assertIn('val shells = if (BuildConfig.PERF_TABLE_AB) trialRowShells(trial, eligible) else 0', self.viewport)
        self.assertIn('if (shells == 0) SubcomposeLayoutState()', self.viewport)
        self.assertIn('ShortRowWindow(count, seats, widen, shells > 0, NativeRowContent(fallback, moving, factory, plain, rowTrace))', ' '.join(self.viewport.split()))
        self.assertIn('trial != null && nativeRows.hasAdmissions) trial.window(separateRows)', ' '.join(self.viewport.split()))
        self.assertEqual(self.viewport.count('trial.'), 1)
        trial = (UI / 'ShortTableTrial.kt').read_text()
        self.assertIn('BuildConfig.PERF_TABLE_AB && BuildConfig.APPLICATION_ID == "app.daiyu.android.synthetic"', trial)
        self.assertIn('if (!visual && ReplayFrameProbe.sink == null) return', trial)
        self.assertIn('check(current === this)', trial)
        self.assertIn('if (trial?.bands == false) eligible else 0', trial)
        self.assertNotIn('privateShortTable', (MAIN / 'MainActivity.kt').read_text())
        runner = (PERF / 'StorageSessionPressureTest.kt').read_text()
        self.assertIn('isolation == IsolationLoad.ONE && (strategy == "row" || strategy == "band")', runner)
        entry = runner.split('val strategy = args.getString("privateShortTable")', 1)[1].split('val archiveLoad =', 1)[0]
        commands = ['main { trial.enter() }', 'try {', 'runPrivate(', 'trial.verify()', 'table_arm=',
                    'table_row_windows=', 'table_band_windows=', '} finally {', 'main { trial.leave() }']
        places = [entry.index(command) for command in commands]
        self.assertEqual(places, sorted(places))

    def test_live_row_shells_never_admit_hidden_children_or_retain_selection(self):
        self.assertIn('shortRowShells(count, columns.size, guard != null && !pinEndpoint, end)', self.viewport)
        self.assertIn('SubcomposeLayoutState(SubcomposeSlotReusePolicy(shells))', self.viewport)
        individual = self.window.split('if (rowKeys != null) {', 1)[1].split('val nextBands =', 1)[0]
        self.assertIn('if (frozen[i] != null) positions[i] = n++', individual)
        compose = self.viewport.split('val separateRows = nativeRows.separateRows', 1)[1].split('val firstBand =', 1)[0]
        self.assertIn('val render = bands[i] ?: continue', compose)
        self.assertIn('subcompose(nativeRows.rowKey(i), render).single()', compose)
        for token in ('.measure(', '.placeRelative(', '.admit(', 'setPending(', 'precompose('):
            self.assertNotIn(token, compose)
        anchor = (UI / 'RichSelectionAnchor.kt').read_text()
        self.assertIn('override fun onReset() { onUnplaced() seen = false }', ' '.join(anchor.split()))
        self.assertIn('override fun onReset() = reset()', self.message)

    def test_static_direct_slot_requires_current_grant_and_preserves_fallback(self):
        self.assertIn('directStatic: Boolean = false', self.viewport)
        self.assertIn('val plain = directStatic && stableShort && guard == null && playback == null', self.viewport)
        self.assertIn('val widen = factory != null && rowTrace == null', self.viewport)
        self.assertIn('remember(count, seats, moving, factory, plain, shells, rowTrace)', self.viewport)
        body = self.viewport.split('override fun row(index: Int, mask: Int, seat: ShortRowSeat?)', 1)[1].split('return render', 1)[0]
        checks = ['directStatic || factory != null && seat != null', 'plan.admitted(!directStatic)',
                  'plan.observedLine(index, mask)',
                  # Anchor to the rendering branches, not the earlier diagnostic `when`.
                  'if (line != null && plan != null && directStatic) {',
                  'plan.Row(index, line, Modifier, null)',
                  '} else if (line != null && plan != null && seat != null && factory != null) {',
                  'if (rowTrace != null) DisposableEffect(rowTrace)', 'rowTrace.short(ShortEvent.MOUNT)',
                  'factory.Render(plan, index, mask, seat, line)',
                  '} else androidx.compose.runtime.CompositionLocalProvider(LocalShortRowSeat provides seat,',
                  'LocalNativeColumns provides mask', 'content.value(index)']
        locations = [body.index(x) for x in checks]
        self.assertEqual(sorted(locations), locations)
        moving = (UI / 'MovingTable.kt').read_text()
        self.assertIn('i == table.rows.size && nativeEndpoint) return null', moving)
        self.assertIn('if (!header) lastBodyGrid?.let { if (it.height == height) return it.rects }', moving)
        self.assertIn('markdownTableGridRects(pixels, height, paint.stroke, !header, rtl)', moving)
        self.assertIn('MovingLine(h, cells, grid(i == 0, h)', moving)

    def test_column_carry_does_not_supply_a_height_or_bypass_font_observation(self):
        moving = (UI / 'MovingTable.kt').read_text()
        build = moving.split('private fun buildLine(', 1)[1].split('fun Row(', 1)[0]
        order = ('val priorLine = recent?.get(i)?.get()', 'priorLine.mask == mask',
                 'priorLine.cells.all { !it.layout.multiParagraph.intrinsics.hasStaleResolvedFonts }',
                 'return priorLine', 'val previous = priorLine?.cells', 'if (mask and (1 shl j) != 0)',
                 'previous[next].column < j', 'prior.column == j',
                 '!prior.layout.multiParagraph.intrinsics.hasStaleResolvedFonts',
                 'ReplayFrameProbe.sink?.event(ReplayFrameProbe.Event.CELL_CARRIED)',
                 'pool.layout(env, measurer, AnnotatedString(text)', 'tallest = maxOf(tallest, cell.layout.size.height)',
                 'cells.add(cell)', 'MovingLine(h, cells, grid(i == 0, h)', 'java.lang.ref.WeakReference(line)')
        positions = [build.index(x) for x in order]
        self.assertEqual(sorted(positions), positions)
        self.assertIn('derivedStateOf { line(i, mask) }', moving)
        self.assertNotIn('previous.height', build)
        self.assertNotIn('setPending(', build)
        self.assertNotIn('drawText(', build)

    def test_returned_outline_never_owns_a_selectable_or_draw_receipt(self):
        moving = (UI / 'MovingTable.kt').read_text()
        metadata = moving.split('internal class MovingCell(', 1)[1].split('fun MarkdownInk.staticStrip', 1)[0]
        self.assertIn('Modifier.traceSelectionLeaf(layout.layoutInput.text, offset, "row")', metadata)
        # Prohibit actual fields and calls, not comments explaining their exclusion.
        metadata = '\n'.join(line.partition('//')[0] for line in metadata.splitlines())
        for token in ('RichAnchor', 'SelectionController', 'LayoutCoordinates', 'Placeable', 'admission('):
            self.assertNotIn(token, metadata)
        self.assertIn('LayoutWindow<Long, State<MovingLine?>>(8, 32)', moving)
        self.assertIn('paintOffset + offsets[i][0], mask).also', moving)
        for token in ('key(epoch)', 'key(cell.column)', 'remember(anchors) { anchors(cell.column) }',
                      'cell.trace.then(anchor.modifier)', 'anchor.update(cell.layout)'):
            self.assertIn(token, moving)
        rich = (UI / 'RichSelectionAnchor.kt').read_text()
        self.assertIn('mutableStateOf(measured, referentialEqualityPolicy())', rich)
        self.assertIn('observed?.value = result', rich)
        self.assertIn('controller?.updateTextLayout(result)', rich)

    def test_only_direct_body_tables_share_the_parent_width(self):
        self.assertIn('inlineWidth = width, prepared = plan', self.message)
        self.assertIn('bodyWidth = inlineWidth', self.message)
        self.assertIn('MarkdownTable(group, openLink, visibility, groupOffsets[index], paintOffset)', self.message)
        table = self.message.split('private fun MarkdownTable(', 1)[1].split('internal class MarkdownTableColumn', 1)[0]
        self.assertIn('bodyWidth: Int? = null', table)
        self.assertIn('val bounds = Constraints(maxWidth = bodyWidth)', table)
        self.assertIn('val firstMeasure = if (bodyWidth != null && probe != null) probe.modifier else Modifier', table)
        self.assertLess(table.index('.then(firstMeasure)'), table.index('.border(gridWidth,'))
        direct = table.split('val bounds = Constraints(maxWidth = bodyWidth)', 1)[1].split('} else BoxWithConstraints', 1)[0]
        self.assertEqual('gridContent(bounds)', direct.strip())
        self.assertIn('BoxWithConstraints(Modifier.fillMaxWidth().then(probe?.modifier ?: Modifier))', table)
        self.assertIn('else BoxWithConstraints(Modifier.fillMaxWidth()', table)
        self.assertIn('gridContent(constraints)', table)
        self.assertEqual(1, table.count('WindowedTableRows('))

    def test_sparse_window_matches_identity_and_quantity_and_keeps_held_rows_out_of_measure(self):
        content = self.window
        self.assertIn('current(index) !== render', content)
        self.assertIn('val same = sameSlots && picked == windowSize', content)
        self.assertIn('pick(i, existing, false)', content)
        self.assertIn('full[index] && current(index) != null', content)
        self.assertIn('for (band in firstRow / ROW_BAND..lastRow / ROW_BAND)', content)
        self.assertIn('if (nativeRows.hasAdmissions) ArrayList<Measurable>(nativeRows.windowSize)', self.viewport)
        self.assertIn('nativeRows.placeAdmitted { placeNative(it, group) }', self.viewport)
        placement = content.split('inline fun placeAdmitted(', 1)[1].split('fun contiguousFrom(', 1)[0]
        self.assertIn('repeat(admittedCount)', placement)
        self.assertLess(placement.index('place(index)'), placement.index('seats?.get(index)?.placed()'))
        self.assertEqual(2, self.viewport.count('if (nativeRows?.hadWindow == true)'))

    def test_return_band_decision_precedes_age_change_and_never_admits(self):
        grant = self.viewport.split('fun keepOmitted(', 1)[1].split('// Test the last edge', 1)[0]
        self.assertIn('!selection.value && guard.detachedList(checkNotNull(list)) && ownsPrefix()', grant)
        keep = self.window.split('fun keepOmitted(', 1)[1].split('fun position(', 1)[0]
        expiry = keep.split('private fun expiringBand(', 1)[1].split('fun prepareHeldTranslation(', 1)[0]
        self.assertIn('for (i in start until minOf(start + ROW_BAND, count)) if (seats[i].expires) return true', expiry)
        steps = ['if (!allowed()) return', 'val existing = current(i) ?: return',
                 'if (rowKeys == null && checkedBands and bit == 0)', 'checkedBands = checkedBands or bit',
                 'if (expiringBand(seats, band)) expiringBands = expiringBands or bit',
                 'if (expiringBands and bit != 0 && seats[i].held) return', 'if (seats[i].keep())',
                 'pick(i, existing, false)']
        self.assertEqual([keep.index(t) for t in steps], sorted(keep.index(t) for t in steps))
        for token in ('admit(', 'select(', 'admittedCount++', 'fullCount++', '.measure(', '.placeRelative(', 'subcompose('):
            self.assertNotIn(token, keep)
        self.assertIn('internal const val ROW_BAND = 4', self.window)
        self.assertIn('count in 4..128', self.viewport)

    def test_scroll_frame_only_lends_an_exactly_aligned_origin(self):
        host = (UI / 'ShortTablePlacement.kt').read_text().split('internal fun TablePlacementHost(', 1)[1]
        self.assertIn('if (frame == null) content() else Column(frame) { content() }', host)
        parts = ['modifier = (frame ?: Modifier).then(direct)',
                 'if (frame == null) constraints else constraints.copy(minWidth = 0, minHeight = 0)',
                 'children.single().measure(inner)', 'constraints.constrainWidth(child.width)',
                 'constraints.constrainHeight(child.height)', 'child.width == width && child.height == height',
                 'if (ahead) child.placeRelative(0, 0)',
                 'placement.enter(if (aligned) coordinates else null, viewport.list(), guard, deferred, allowed)',
                 'if (aligned) child.place(0, 0) else child.placeRelative(0, 0)', 'placement.placedChild()',
                 'finally { placement.leave() }']
        indexes = [host.index(item) for item in parts]
        self.assertEqual(indexes, sorted(indexes))
        self.assertNotIn('placeRelativeWithLayer', self.viewport)

    def test_column_only_keeps_real_empty_cuts_for_one_placement(self):
        column = (UI / 'MarkdownBodyColumn.kt').read_text()
        host = (UI / 'ShortTablePlacement.kt').read_text()
        fast = host.split('fun keepEmpty(', 1)[1].split('fun enter(', 1)[0]
        order = ['val current = edges ?: return false', 'parked || rows.hadWindow', 'first != end',
                 'pending != (first == 0)', 'height != current.last() + 2 * cut.inset',
                 'cut.guard.detachedList(list)', 'cut.allowed()', 'sameTableInterval(',
                 'cut.guard.whollyAboveViewport(', 'cut.deferred.pending(pending)', 'inEmptyCut = true']
        self.assertEqual([fast.index(x) for x in order], sorted(fast.index(x) for x in order))
        for token in ('placeAdmitted', 'admit(', 'prepareHeldTranslation(', 'reportDraw(', 'baselineDraw('):
            self.assertNotIn(token, fast)
        for token in ('!constraints.hasBoundedHeight', 'directInset = if (bodyWidth != null) gridStroke else -1'):
            self.assertIn(token, self.message)
        for token in ('items[it].measure(loose)', 'list.transformFrom(here, matrix)', 'matrix[3, 1] != top',
                      'owner.viewport === cut.viewport && owner.guard === cut.guard',
                      'if (!empty && asleep && isAttached) invalidatePlacement()',
                      'finally { gate.leave() }', 'input.placement.inEmptyCut = false'):
            self.assertIn(token, column)
        self.assertIn('else if (aligned && placement.inEmptyCut) child.place(0, 0)', host)

    def test_held_translation_borrows_only_the_current_grant_and_commits_after_real_placement(self):
        host = (UI / 'ShortTablePlacement.kt').read_text()
        self.assertIn('remember(nativeRows, clock)', self.viewport)
        enter = host.split('fun enter(', 1)[1].split('fun placedChild(', 1)[0]
        order = ['guard.detachedList(list)', 'allowed()', 'sameTableInterval(', 'guard.whollyAboveViewport(',
                 'rows.prepareHeldTranslation(', 'deferred?.pending(pending)', 'node?.invalidatePlacement()']
        self.assertEqual([enter.index(x) for x in order], sorted(enter.index(x) for x in order))
        descend = host.split('placement.enter(', 1)[1]
        self.assertLess(descend.index('child.place(0, 0)'), descend.index('placement.placedChild()'))
        self.assertLess(descend.index('placement.placedChild()'), descend.index('finally { placement.leave() }'))
        self.assertIn('rows.cancelHeldTranslation()', host.split('fun leave()', 1)[1])
        prepare = self.window.split('fun prepareHeldTranslation(', 1)[1].split('fun cancelHeldTranslation()', 1)[0]
        for token in ('picked != windowSize', 'admittedCount != end - first', 'i != first + p',
                      '!seats[i].stillPlaced', '!seats[i].held', 'expiringBand(', 'seats[i].expires',
                      'top + edges[i + 1] <= -reach', 'top + edges[i] >= height + reach'):
            self.assertIn(token, prepare)
        self.assertNotIn('.keep()', prepare)
        self.assertIn('renewing = false', self.window.split('fun begin()', 1)[1].split('private fun pick(', 1)[0])

    def test_spent_plain_rows_keep_a_blocker_without_impersonating_a_draw(self):
        ink = (UI / 'MarkdownInk.kt').read_text()
        self.assertIn('end < tickFrontier && end.toDouble() < layoutPosition', ink)
        self.assertIn('val spentPrefix = fullyShown && guard != null && table.rows.size in 3..127', self.message)
        self.assertIn('restored = compact || pinned || spentPrefix', self.message)
        for token in ('count in 4..128 && !pinEndpoint && guard != null', 'onDispose { deferred.pending(false) }',
                      'y >= height.toFloat() + margin', 'val fenced = guard.protectsBelow(', 'deferred.pending(true)',
                      'if (!heldBelow && !clipped) deferred?.pending(false)', 'if (!lookaheadPass) deferred?.pending(false)'):
            self.assertIn(token, self.viewport)
        self.assertLess(self.viewport.index('row.placeRelative(0, edges[i])', self.viewport.index('var heldBelow = false')),
                        self.viewport.index('if (!heldBelow && !clipped) deferred?.pending(false)'))
        for token in ('acknowledgeDraw(', 'paintPosition(', 'reportDraw(', 'baselineDraw('):
            self.assertNotIn(token, self.viewport)

    def test_detached_cut_requires_live_owner_and_keeps_the_paint_debt(self):
        cut = self.viewport.split('val detachedInk =', 1)[1].split('if (!heldBelow && !clipped)', 1)[0]
        for token in ('deferred != null && playback != null && paintOffset >= 0',
                      'LocalReplyCursorDetached.current', 'detachedInk.detached && detachedInk.pastTable(paintOffset, end)',
                      'val detached = !fenced && spent?.value == true', '!playback.paused && !playback.control.stopped',
                      '!playback.control.finished', '!selection.value && guard.detachedList(host)'):
            self.assertIn(token, cut)
        gate = cut.split('if (fenced || detached) {', 1)[1].split('break', 1)[0]
        self.assertIn('deferred.pending(true)', gate)
        self.assertIn('heldBelow = true', gate)
        self.assertNotIn('pending(false)', gate)
        source = (UI / 'StreamingTextClearance.kt').read_text()
        guard = source.split('override fun detachedList(', 1)[1].split('override fun whollyAboveViewport', 1)[0]
        self.assertIn('hasFence = protect', source)
        self.assertIn('geometry = if (protect) placed else null', source)
        self.assertIn('positioned && !hasFence && placed.list === list && list.isAttached', guard)
        self.assertIn('placed.viewport.isAttached', guard)
        self.assertIn('placed.listHeight == list.size.height', guard)

    def test_table_bounds_are_queries_not_a_second_viewport_or_playback_writer(self):
        port = (UI / 'TableViewportBounds.kt').read_text().split('internal interface TableViewportBounds {', 1)[1]
        methods = {line.strip().split('(', 1)[0] for line in port.splitlines() if line.strip().startswith('fun ')}
        self.assertEqual({'fun tableRoot', 'fun detachedList', 'fun protectsBelow', 'fun whollyAboveViewport',
                          'fun availableHeight'}, methods)
        self.assertNotIn('var ', port)
        self.assertNotIn('StreamingTailViewport', port)
        self.assertIn('internal class StreamingTextClearance : TableViewportBounds',
                      (UI / 'StreamingTextClearance.kt').read_text())
        for name in ('MarkdownTableViewport.kt', 'ShortTablePlacement.kt', 'MovingTable.kt', 'MessageMarkdown.kt'):
            source = (UI / name).read_text()
            self.assertIn('guard: TableViewportBounds', source)
            self.assertNotIn('guard: StreamingTextClearance', source)
            self.assertNotIn('val guard = LocalStreamingTextClearance.current', source)
            self.assertNotIn('guard.update(', source)
            self.assertNotIn('guard.setTypingPending(', source)

    def test_clipped_row_still_requires_native_height_and_holds_paint_debt(self):
        window = self.viewport.split('val canClip =', 1)[1].split('boundaries.short?.placed', 1)[0]
        for check in ('!selection.value', 'stableShort && guard == null && playback == null',
                      'deferred != null && guard != null && playback != null', '&& ownsPrefix()',
                      '!playback.paused && !playback.control.stopped && !playback.control.finished',
                      'guard.detachedList(checkNotNull(list))', 'horizontal.scroll.value',
                      'nativeTableColumns(visible, checkNotNull(witnesses)[i]',
                      'if (mask == -1) ungroupedFull++', 'if (!heldBelow && !clipped) deferred?.pending(false)'):
            self.assertIn(check, window)
        self.assertIn('if (mask == -1) fullCount++', self.window)
        grant = self.viewport.split('fun ownsPrefix(): Boolean', 1)[1].split('fun keepOmitted(', 1)[0]
        for token in ('spent?.value == true ||', '(cursor?.value == true).also { cursorPresent = it } && sealedBody != null',
                      'sealedBody.permits(detachedInk, publication, paintOffset, end)'):
            self.assertIn(token, grant)
        gate = window.split('if (mask != -1 && !clipped)', 1)[1].split('nativeRows.admit(i, mask)', 1)[0]
        self.assertIn('deferred?.pending(true)', gate)
        self.assertIn('if ((mask and (1 shl column)) == 0) Spacer(Modifier.width(widths[column]))', self.message)
        self.assertIn('drawn[column] = null', self.message)
        self.assertIn('native[column] = null', self.message)

    def test_separate_measurement_and_check_groups(self):
        timing = (MAIN / 'diagnostics/ScrollTextTiming.kt').read_text()
        replay = (PERF / 'ComplexMotionReplay.kt').read_text()
        self.assertIn('private val tableWork = LongArray(38)', timing)
        self.assertIn('tableWork[5 + reason]', timing)
        self.assertIn('private val shortGeometry = LongArray(2)', timing)
        self.assertIn('tableDecision(if (old != null) 30 else 31)', self.viewport)
        self.assertEqual(2, replay.count('timing?.shortGeometrySnapshot()'))
        self.assertLess(replay.index('.put("table_decisions", decisions)'), replay.index('row.put("short_geometry"'))
        self.assertIn('.put("hit", (shortAfter[0] - shortBefore[0])', replay)
        self.assertIn('.put("miss", (shortAfter[1] - shortBefore[1])', replay)
        long, short = (PERF / 'PinnedGeometryCheck.kt').read_text().split('private fun verifyShort()', 1)
        self.assertIn('check(count == 20)', long)
        self.assertIn('"pinned_geometry_verified"', long)
        self.assertIn('verifyShort()', long)
        self.assertIn('check(count == 27)', short)
        self.assertIn('"short_geometry_verified"', short)
        self.assertIn('!hit.agrees(fresh)', short)
        self.assertIn('slot.placed(first, fresh, 1, true)', short)


if __name__ == '__main__':
    unittest.main()
