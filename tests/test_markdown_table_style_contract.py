"""Table appearance wiring only; actual pixel regressions run in the Android batch."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
BASE = "app/src/main/kotlin/app/daiyu/android/ui/screens/chat/conversation/"


class MarkdownTableStyleContract(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.table = (ROOT / (BASE + "MessageMarkdown.kt")).read_text().split(
            "private fun MarkdownTable(", 1)[1].split("private fun headingSize", 1)[0]

    def test_grid_has_soft_theme_content_contrast_and_half_dp_strokes(self):
        self.assertIn("val gridColor = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.12f)", self.table)
        self.assertIn("val gridWidth = 0.5.dp", self.table)
        self.assertIn("markdownTableGridStrokePx(gridWidth.toPx())", self.table)
        self.assertIn("gridStroke.toDp()", self.table)
        self.assertNotIn("outline.copy(alpha = 0.35f)", self.table)
        self.assertNotIn("val gridWidth = 1.dp", self.table)

    def test_same_rounded_frame_clips_before_horizontal_scroll(self):
        self.assertIn("val tableShape = RoundedCornerShape(8.dp)", self.table)
        border = self.table.index(".border(gridWidth, gridColor, tableShape)")
        clip = self.table.index(".clip(tableShape)")
        self.assertIn("val tableScroll = rememberScrollState()", self.table)
        self.assertIn("remember(tableScroll, outerWidth, gridStroke, gridColor, headerBackground)", self.table)
        self.assertIn("ShortTableColumns(tableScroll, outerWidth, TablePaint(gridStroke, gridColor, headerBackground))", self.table)
        moving = (ROOT / (BASE + "MovingTable.kt")).read_text()
        self.assertIn("MovingLine(h, cells, grid(i == 0, h)", moving)
        geometry = moving.split('private fun grid(header: Boolean, height: Int)', 1)[1].split('return rects', 1)[0]
        self.assertIn("if (!header) lastBodyGrid?.let { if (it.height == height) return it.rects }", geometry)
        self.assertIn("markdownTableGridRects(pixels, height, paint.stroke, !header, rtl)", geometry)
        self.assertIn("if (!header) lastBodyGrid = BodyGrid(height, rects)", geometry)
        self.assertIn("drawRect(paint.header,", moving)
        self.assertIn("drawRect(paint.grid,", moving)
        self.assertEqual(2, moving.count("drawText(result, topLeft = cell.origin)"))
        self.assertIn("spent.paint(this, cell.column", moving)
        self.assertIn("placed[j].place(point.x.toInt(), point.y.toInt())", moving)
        self.assertNotIn("MovingStrip", moving)
        scroll = self.table.index(".markdownTableScroll(tableScroll)")
        self.assertLess(self.table.index('.then(firstMeasure)'), border)
        self.assertLess(border, clip)
        inset = self.table.index(".padding(gridInset)")
        inner = self.table.index(".clip(innerShape)")
        self.assertLess(clip, inset)
        self.assertLess(inset, inner)
        self.assertLess(inner, scroll)
        self.assertNotIn("clipToBounds()", self.table)
        self.assertIn("BoxWithConstraints(Modifier.fillMaxWidth().then(probe?.modifier ?: Modifier))", self.table)
        self.assertIn('val frame = Modifier.fillMaxWidth().testTag("markdown-table")', self.table)
        self.assertIn('} else Column(frame) {', self.table)
        window = self.table.split('WindowedTableRows(grid,', 1)[1].split('} else Column(frame)', 1)[0]
        self.assertIn('frame = frame, directInset = if (bodyWidth != null) '
                      'gridStroke else -1) { rowIndex ->', ' '.join(window.split()))
        self.assertIn("minimumWidths.fold(0.dp)", self.table)
        self.assertIn("(maxWidth - gridInset * 2 - minimumWidth).coerceAtLeast(0.dp) / minimumWidths.size", self.table)
        self.assertIn("minimumWidths.map { it + extra }", self.table)
        self.assertIn(".coerceIn(120.dp, 248.dp)", self.table)
        self.assertIn("if (constraints.hasBoundedWidth)", self.table)

    def test_grid_uses_cached_disjoint_pixel_fills_not_crossing_strokes(self):
        self.assertIn("Row(modifier.drawWithCache", self.table)
        self.assertIn("if (!isLookingAhead) session.sizes.record(segment, incoming,", self.table)
        self.assertIn("visibility.value - offsets[column] >= lengths[column]", self.table)
        self.assertIn("cell.singleOrNull() as? MarkdownInline.Text", self.table)
        self.assertIn("markdownTableGridRects(widths.map { it.roundToPx() }", self.table)
        self.assertIn("drawTop = !firstVisibleRow", self.table)
        self.assertIn("layoutDirection == LayoutDirection.Rtl", self.table)
        self.assertIn("drawRect(gridColor,", self.table)
        self.assertNotIn("drawLine(gridColor,", self.table)
        grid = (ROOT / (BASE + "MarkdownTableGrid.kt")).read_text()
        for token in ["ceil(widthPx)", "val top = if (drawTop)", "left, top, left + stroke, height", "width - start - stroke"]:
            self.assertIn(token, grid)

    def test_complete_restored_plain_cells_share_column_geometry_without_a_box(self):
        columns = self.table.split('val columns = remember(widths, style, table.alignment, density.density, shareWidth)', 1)[1].split('val outerWidth', 1)[0]
        self.assertIn('val padding = 10.dp', columns)
        self.assertIn('Modifier.width(width).padding(horizontal = padding, vertical = 7.dp)', columns)
        self.assertIn('width.roundToPx() - 2 * padding.roundToPx()', columns)
        self.assertIn('inlineWidth = spec.innerPx', self.table)
        self.assertIn('markdownTableCellStyle(style, alignment, header = true)', columns)
        self.assertIn('markdownTableCellStyle(style, alignment, header = false)', columns)
        warmup = (ROOT / (BASE + "MarkdownTableTextWarmup.kt")).read_text()
        self.assertIn('fontWeight = if (header) FontWeight.Bold else FontWeight.Normal', warmup)
        row = self.table.split('private fun MarkdownTableRow(', 1)[1]
        self.assertIn('val cellStyle = if (rowIndex == 0) spec.header else spec.body', row)
        self.assertNotIn('style.copy(', row)
        plain, other = row.split('val plain = if (restored)', 1)[1].split('} else {', 1)
        self.assertIn('plain.text.isNotEmpty() && visibility.value - offsets[column] >= lengths[column]', plain)
        self.assertIn('ClearanceText(remember(plain.text)', plain)
        self.assertIn('paintOffset + offsets[column],', plain)
        self.assertIn('spec.modifier, cellStyle)', plain)
        self.assertNotIn('Box(', plain)
        self.assertNotIn('Modifier.fillMaxWidth()', plain)
        self.assertIn('Box(spec.modifier)', other)
        self.assertIn('MarkdownInlineText(cell, openLink, Modifier.fillMaxWidth(), cellStyle,', other)
        self.assertIn('visibility = budget, paintOffset = paintOffset + offsets[column]', other)

    def test_existing_width_reveal_and_grouping_stay_in_place(self):
        for token in ["table.header.size > 32", "indices.chunked(32)", "MarkdownText.tableColumnWidthEms(table.widthHeader ?: table.header)",
                      "style.fontSize.toDp()", "derivedStateOf { visibility.value > offsets[0] }", "rememberMarkdownVisibility(visibility, offsets[column], lengths[column])",
                      "MarkdownInlineText(cell, openLink", "TracedMarkdownSelection"]:
            source = self.table if token != "TracedMarkdownSelection" else (ROOT / (BASE + "MessageMarkdown.kt")).read_text()
            self.assertIn(token, source)

    def test_window_continuations_hide_only_the_header_and_keep_width_context(self):
        self.assertIn('widthHeader = table.widthHeader?.let', self.table)
        self.assertIn('if (table.headerVisible) 0 else 1', self.table)
        self.assertIn('firstVisibleRow = rowIndex == if (table.headerVisible) 0 else 1', self.table)

    def test_android_pixel_regressions_cover_theme_corners_grid_and_scrolling(self):
        test = (ROOT / "app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/MarkdownTableStyleTest.kt").read_text()
        for token in ["testGridAndFourRoundedCornersInLightDarkAndRtl", "testRoundedFrameStaysFixedWhenWideContentScrolls",
                      "AppearanceThemeMode.DARK", "AppearanceThemeMode.LIGHT", "LayoutDirection.Rtl", "captureToImage()",
                      "rounded corner", "horizontal separator", "vertical separator", "actually scrolled", "assertEquals(before",
                      "testSinglePaintAndEqualPixelWidthsSurviveDensityRtlScrollAndAppend", "intersection", "frame joint",
                      "vertical physical width", "horizontal physical width", "middle scroll", "appended",
                      "ceil(0.5f * density)", "foreground.copy(alpha = .12f).compositeOver(base)",
                      "testNarrowTableUsesAvailableWidthAndKeepsColumnsStableWhenRowsAppend",
                      "HorizontalScrollAxisRange].maxValue()", "assertEquals(header", "assertEquals(result"]:
            self.assertIn(token, test)


if __name__ == "__main__":
    unittest.main()
