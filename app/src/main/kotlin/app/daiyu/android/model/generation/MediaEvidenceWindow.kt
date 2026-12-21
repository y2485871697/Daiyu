package app.daiyu.android.model.generation

import java.util.BitSet
import org.json.JSONArray
import org.json.JSONObject

/** Per-lookup view over already qualified, immutable texts. Never fetches or joins documents.
 * The cursor is local: a model can name a page or a literal, never supply a byte range or URL. */
internal class MediaEvidenceWindow {
    private class Page(val text: String, var focus: Int) {
        val shown = BitSet(text.length)
        var labels = emptyList<String>()
        var start = 0
        var end = 0
    }

    private val pages = linkedMapOf<Int, Page>()
    val ids: Set<Int> get() = pages.keys
    var progress = 0
        private set

    fun add(id: Int, text: String, focus: Int) {
        require(pages.size < 8 && id !in pages && text.length in 100..24000 && focus in text.indices)
        pages[id] = Page(text,focus)
    }

    // Optional hints only, rebuilt from the current slice each time render moves it.
    fun tierLabels(id: Int): List<String> = pages.getValue(id).labels

    fun more(id: Int): String {
        val page = pages.getValue(id)
        val next = page.shown.nextClearBit(0)
        if (next >= page.text.length) return "页 $id 正文均已展示，换关键词定位或提交已核实的资料"
        page.focus = next
        progress++
        return "页 $id 已在本地翻到未展示的正文，未重新下载"
    }

    fun find(id: Int, key: String): String {
        val page = pages.getValue(id)
        var at = 0
        var previous = -1
        while (true) {
            val pos = page.text.indexOf(key,at,ignoreCase=true)
            if (pos < 0) break
            if (page.shown.nextClearBit(pos) < pos + key.length) {
                page.focus = pos
                progress++
                return "已展示新命中，页 $id 位置 $pos"
            }
            if (previous < 0 && (pos < page.start || pos + key.length > page.end)) previous = pos
            at = pos + 1
        }
        if (previous < 0) return if (at == 0) "正文未命中" else "命中均在当前段落，勿重复查找"
        // A previously displayed hit may have been displaced. Restoring it is not new evidence.
        page.focus = previous
        return "已恢复页 $id 的已读命中，未重新下载"
    }

    fun render(navigation: JSONArray): JSONArray {
        // Fill short pages first and divide the remainder among long pages. Every qualified
        // source retains an independently addressable contiguous span, even at the 8-page cap.
        var remaining = 20500
        val ordered = pages.values.sortedBy { it.text.length }
        for ((i,page) in ordered.withIndex()) {
            val text = page.text
            val length = minOf(text.length,remaining / (ordered.size - i))
            val start = (page.focus - minOf(900,length / 3)).coerceIn(0,text.length - length)
            val end = start + length
            page.start = if (start > 0 && text[start].isLowSurrogate()) start + 1 else start
            page.end = if (end < text.length && text[end - 1].isHighSurrogate()) end - 1 else end
            page.shown.set(page.start,page.end)
            remaining -= page.end - page.start
        }
        val docs = JSONArray()
        for ((id,page) in pages.entries.reversed()) {
            val slice = page.text.substring(page.start,page.end)
            navigation.getJSONObject(id).put("completeText",slice.length == page.text.length)
                .put("moreText",page.shown.nextClearBit(0) < page.text.length)
            val doc = JSONObject().put("id",id).put("offset",page.start).put("text",slice)
            // Only hint at spellings present in this exact visible window, not earlier windows.
            val tiers = MediaCapabilityRules.tierSpellings(slice, cutLeft = page.start > 0,
                cutRight = page.end < page.text.length, includeCanonical = true)
            page.labels = tiers.keys.toList()
            val spellings = tiers.filter { (display, original) -> display != original }
            if (spellings.isNotEmpty()) doc.put("tierSpellings",JSONObject(spellings))
            docs.put(doc)
        }
        return docs
    }
}
