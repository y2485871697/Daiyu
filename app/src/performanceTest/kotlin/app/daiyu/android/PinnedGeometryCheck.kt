package app.daiyu.android

import android.content.res.Configuration
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import app.daiyu.android.ui.screens.chat.conversation.MarkdownTableColumn
import app.daiyu.android.ui.screens.chat.conversation.PinnedTableGeometry
import app.daiyu.android.ui.screens.chat.conversation.PinnedTableInput
import app.daiyu.android.ui.screens.chat.conversation.ShortTableGeometry
import app.daiyu.android.ui.screens.chat.conversation.TableEnvironment
import org.json.JSONObject

/** Untimed; include different strings with the same hash and a snapshot change while detached. */
internal object PinnedGeometryCheck {
    fun verify() {
        val density = Density(2f, 1f)
        val resolver = Any()
        val config = Configuration()
        val regular = TextStyle.Default
        val bold = regular.copy(fontWeight = FontWeight.Bold)
        fun cell(value: String) = listOf(MarkdownInline.Text(value))
        val rows = MutableList(128) { listOf(cell("Aa")) }
        fun input(title: String = "heading", width: Int = 300, inset: Int = 28, header: TextStyle = bold,
            body: TextStyle = regular, scale: Density = density, fonts: Any = resolver,
            direction: LayoutDirection = LayoutDirection.Ltr,
        ): PinnedTableInput {
            val source = MarkdownBlock.Table(listOf(cell(title)), rows, listOf(MarkdownBlock.Alignment.LEFT))
            return checkNotNull(PinnedTableInput.freeze(source, listOf(MarkdownTableColumn(Modifier, width, header, body)),
                inset, TableEnvironment(scale, fonts, direction, config)))
        }
        val slot = PinnedTableGeometry()
        val height = mutableIntStateOf(50)
        val state = derivedStateOf { intArrayOf(0, height.intValue) }
        val entry = PinnedTableGeometry.Entry(input(), state)
        var count = 0
        fun expect(ok: Boolean) { check(ok); count++ }
        expect(slot.find(input()) == null)
        slot.placed(entry, false)
        expect(slot.find(input()) === entry && state.value.last() == 50)
        height.intValue = 60
        expect(slot.find(input())?.edges?.value?.last() == 60)
        expect(slot.find(input(title = "different")) == null)
        for (i in listOf(0, 64, 127)) {
            rows[i] = listOf(cell("BB"))
            expect(slot.find(input()) == null)
            rows[i] = listOf(cell("Aa"))
        }
        expect(slot.find(input(width = 301)) == null)
        expect(slot.find(input(inset = 26)) == null)
        expect(slot.find(input(header = regular)) == null)
        expect(slot.find(input(body = bold)) == null)
        expect(slot.find(input(scale = Density(2f, 1.2f))) == null)
        expect(slot.find(input(fonts = Any())) == null)
        expect(slot.find(input(direction = LayoutDirection.Rtl)) == null)
        config.fontScale = 1.5f
        expect(slot.find(input()) == null)
        val second = PinnedTableGeometry.Entry(input(), state)
        slot.placed(second, false)
        slot.placed(entry, true)
        expect(slot.find(entry.input) == null && slot.find(input()) === second)
        slot.placed(second, true)
        expect(slot.find(input()) == null)
        fun fits(columns: Int, size: Int, length: Int): Boolean {
            val row = List(columns) { cell("x".repeat(length)) }
            val table = MarkdownBlock.Table(row, List(size - 1) { row }, List(columns) { MarkdownBlock.Alignment.LEFT })
            return PinnedTableInput.freeze(table, List(columns) { MarkdownTableColumn(Modifier, 300, bold, regular) },
                28, TableEnvironment(density, resolver, LayoutDirection.Ltr, config)) != null
        }
        expect(fits(8, 512, 16))
        expect(!fits(8, 513, 1))
        expect(!fits(8, 512, 17))
        check(count == 20)
        android.util.Log.i("DaiyuDbReplay", JSONObject().put("stage", "pinned_geometry_verified").put("count", count).toString())
        verifyShort()
    }

    private fun verifyShort() {
        val density = Density(2f, 1f)
        val resolver = Any()
        val config = Configuration()
        val regular = TextStyle.Default
        val bold = regular.copy(fontWeight = FontWeight.Bold)
        fun cell(value: String) = listOf(MarkdownInline.Text(value))
        val rows = MutableList(3) { listOf(cell("Aa")) }
        fun input(title: String = "head", width: Int = 300, inset: Int = 28, header: TextStyle = bold,
            body: TextStyle = regular, scale: Density = density, fonts: Any = resolver,
            direction: LayoutDirection = LayoutDirection.Ltr,
        ) = checkNotNull(ShortTableGeometry.freeze(
            MarkdownBlock.Table(listOf(cell(title)), rows, listOf(MarkdownBlock.Alignment.LEFT)),
            listOf(MarkdownTableColumn(Modifier, width, header, body)), inset,
            TableEnvironment(scale, fonts, direction, config)))
        val slot = ShortTableGeometry()
        val height = mutableIntStateOf(50)
        val state = derivedStateOf { IntArray(5) { it * height.intValue } }
        val first = ShortTableGeometry.Entry(input(), state)
        var count = 0
        fun expect(ok: Boolean) { check(ok); count++ }
        slot.placed(first, state.value, 0, false)
        expect(slot.find(input()) == null)
        slot.placed(first, state.value, 3, false)
        expect(slot.find(input()) == null)
        slot.placed(first, state.value, 4, false)
        val hit = checkNotNull(slot.find(input()))
        expect(hit.entry === first && hit.agrees(hit.entry.edges.value))
        expect(ShortTableGeometry().find(input()) == null)
        expect(slot.find(input(title = "other")) == null)
        for (i in rows.indices) {
            rows[i] = listOf(cell("BB"))
            expect(slot.find(input()) == null)
            rows[i] = listOf(cell("Aa"))
        }
        expect(slot.find(input(width = 301)) == null)
        expect(slot.find(input(inset = 26)) == null)
        expect(slot.find(input(header = regular)) == null)
        expect(slot.find(input(body = bold)) == null)
        expect(slot.find(input(scale = Density(2f, 1f))) == null)
        expect(slot.find(input(fonts = Any())) == null)
        expect(slot.find(input(direction = LayoutDirection.Rtl)) == null)
        config.fontScale = 1.5f
        expect(slot.find(input()) == null)
        height.intValue = 60
        val fresh = hit.entry.edges.value
        expect(!hit.agrees(fresh) && fresh.last() == 240)
        slot.placed(first, fresh, 1, false)
        expect(slot.find(first.input) == null)
        val second = ShortTableGeometry.Entry(input(), state)
        val third = ShortTableGeometry.Entry(input(title = "third"), state)
        slot.placed(first, fresh, 4, false)
        slot.placed(second, fresh, 4, false)
        expect(slot.find(first.input)?.entry === first && slot.find(input())?.entry === second)
        slot.placed(first, fresh, 4, false)
        slot.placed(third, fresh, 4, false)
        expect(slot.find(input()) == null && slot.find(first.input)?.entry === first)
        slot.placed(first, fresh, 1, true)
        expect(slot.find(first.input) == null && slot.find(third.input)?.entry === third)
        slot.placed(third, fresh, 4, true)
        expect(slot.find(third.input) == null)
        fun fits(columns: Int, size: Int, length: Int): Boolean {
            val row = List(columns) { cell("x".repeat(length)) }
            val table = MarkdownBlock.Table(row, List(size - 1) { row }, List(columns) { MarkdownBlock.Alignment.LEFT })
            return ShortTableGeometry.freeze(table, List(columns) { MarkdownTableColumn(Modifier, 300, bold, regular) },
                28, TableEnvironment(density, resolver, LayoutDirection.Ltr, config)) != null
        }
        expect(fits(4, 128, 16))
        expect(!fits(4, 128, 17))
        expect(!fits(5, 128, 1))
        expect(!fits(1, 129, 1))
        expect(!fits(1, 3, 1))
        check(count == 27)
        android.util.Log.i("DaiyuDbReplay", JSONObject().put("stage", "short_geometry_verified").put("count", count).toString())
    }
}
