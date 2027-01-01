package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.diagnostics.ReplayFrameProbe
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.FirstBaseline
import androidx.compose.ui.layout.LastBaseline
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import app.daiyu.android.diagnostics.ScrollTextTiming
import app.daiyu.android.memory.DmrArea
import app.daiyu.android.ui.ChatCacheTrims
import app.daiyu.android.ui.ChatTrimTarget
import kotlin.math.roundToInt

// A bounded working set, not a message cache. A key contains no View, LinkInteractionListener,
// coordinates, presentation controller, selection id or ink cursor. Entries can survive lazy
// disposal. Only the current viewport owns the working set, not a global or saved state holder.
internal class LayoutWindow<K : Any, V : Any>(
    private val capacity: Int,
    private val budget: Int,
    // Only paragraph windows are byte weighted. Outline masks use counts and
    // hold live State objects; don't charge 16 KiB or discard those per cell.
    private val memory: ChatCacheWindow? = null,
) : ChatTrimTarget {
    private class Entry<V>(val value: V, val cost: Int)
    private val entries = LinkedHashMap<K, Entry<V>>(32, .75f, true)
    private var used = 0
    private var watching = false
    override fun trimOptional() = clear()
    fun clear() { entries.clear(); used = 0; memory?.clear() }
    operator fun get(key: K): V? = entries[key]?.value
    fun put(key: K, value: V, cost: Int) {
        used -= entries.remove(key)?.cost ?: 0
        if (capacity <= 0 || cost !in 1..budget) {
            if (memory?.cover(used.toLong()) == false) clear()
            return
        }
        while (entries.size >= capacity || used > budget - cost) {
            val it = entries.values.iterator()
            used -= it.next().cost
            it.remove()
        }
        if (memory?.cover(used.toLong() + cost) == false) {
            clear()
            return
        }
        if (memory != null && !watching) {
            ChatCacheTrims.watch(this)
            watching = true
        }
        entries[key] = Entry(value, cost)
        used += cost
    }
}

private data class ParagraphKey(val text: AnnotatedString, val style: TextStyle,
    val width: Constraints, val wrap: Boolean)

internal class MovingParagraphs {
    // Allow a couple of nearby grids plus prose, not the history. Charge a minimum per
    // paragraph, UTF-16 source + shaping buffers, span runs and per-line geometry. This
    // bounds logical payload; actual native font/graphics allocations belong to Compose.
    private val window = LayoutWindow<ParagraphKey, TextLayoutResult>(256, 1024 * 1024,
        ChatCacheWindow(DmrArea.MARKDOWN))
    private var bound: TableEnvironment? = null
    fun bind(environment: TableEnvironment): MovingParagraphs {
        if (bound?.matches(environment) != true) {
            window.clear()
            bound = environment
        }
        return this
    }
    private fun retain(key: ParagraphKey, result: TextLayoutResult) {
        val text = key.text
        if (text.length > 8192 || text.spanStyles.size > 256 || text.paragraphStyles.size > 256) return
        window.put(key, result, 3072 + text.length * 32 + result.lineCount * 128 +
            128 * (text.spanStyles.size + text.paragraphStyles.size))
    }
    // An edge miss still runs an independent font-observed measurement. Reuse the real
    // result for painting; never feed a draw cache hit back into the geometry witness.
    fun offer(env: TableEnvironment, shape: TableCellShape, layout: TextLayoutResult) {
        if (bound?.matches(env) == true) retain(ParagraphKey(layout.layoutInput.text, shape.style,
            Constraints.fixedWidth(shape.width), true), layout)
    }
    fun layout(env: TableEnvironment, measurer: TextMeasurer, text: AnnotatedString,
        style: TextStyle, constraints: Constraints, wrap: Boolean = true): TextLayoutResult {
        val key = ParagraphKey(text, style, constraints, wrap)
        val active = bound?.matches(env) == true
        if (active) window[key]?.let {
            if (!it.multiParagraph.intrinsics.hasStaleResolvedFonts) {
                ReplayFrameProbe.sink?.event(ReplayFrameProbe.Event.HIT)
                return it
            }
            ReplayFrameProbe.sink?.event(ReplayFrameProbe.Event.FONT_STALE)
        }
        if (!active) ReplayFrameProbe.sink?.event(ReplayFrameProbe.Event.POOL_UNBOUND)
        ReplayFrameProbe.sink?.event(ReplayFrameProbe.Event.MISS)
        val layout = ScrollTextTiming.timed(ScrollTextTiming.Part.PREPARE) {
            measurer.measure(text, style, softWrap = wrap, constraints = constraints)
        }
        if (active) retain(key, layout)
        return layout
    }
}

// Only whole static leaves. Links, animated prefixes, accessibility exploration and
// guarded publication keep the full BasicText implementation. Native selection consumes
// exactly the layout we paint, including BiDi, graphemes and the two baselines.
@Composable
internal fun RetainedParagraph(viewport: MarkdownTableViewport, input: AnnotatedString,
    modifier: Modifier, style: TextStyle, wrap: Boolean, reusePaint: Boolean = false) {
    val density = LocalDensity.current
    val resolver = LocalFontFamilyResolver.current
    val direction = LocalLayoutDirection.current
    val config = LocalConfiguration.current
    val env = remember(density, density.density, density.fontScale, resolver, direction, config) {
        TableEnvironment(density, resolver, direction, config)
    }
    val pool = viewport.paragraphs.bind(env)
    val measurer = rememberTextMeasurer(cacheSize = 0)
    val anchor = rememberRichAnchor()
    // Cache only the native glyph commands and selection highlight, not the
    // caller's admission, placement or draw receipts. No bitmap or extra clip.
    // Avoid allocating layers for small labels or short table cells.
    val paint = if (reusePaint && input.length >= 192) Modifier.graphicsLayer() else Modifier
    Layout(content = {}, modifier = modifier.then(paint).then(anchor.modifier).drawWithContent {
        drawContent()
        ReplayFrameProbe.timed(ReplayFrameProbe.Area.RETAINED_DRAW) { anchor.layout?.let { drawText(it) } }
    }) { _, bounds ->
        val result = pool.layout(env, measurer, input, style, bounds, wrap)
        anchor.update(result)
        layout(result.size.width, result.size.height, mapOf(
            FirstBaseline to result.firstBaseline.roundToInt(), LastBaseline to result.lastBaseline.roundToInt())) {}
    }
}
