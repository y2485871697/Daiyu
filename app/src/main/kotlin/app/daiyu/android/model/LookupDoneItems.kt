package app.daiyu.android.model

import app.daiyu.android.domain.ModelFailure
import app.daiyu.android.domain.ModelRequestException
import app.daiyu.android.model.LookupSearchTrace.Terminal
import org.json.JSONArray
import org.json.JSONObject

/** One isolated, non-resumable parameter request. No partial records enter the answer or history. */
internal class LookupDoneItems(private val trace: LookupSearchTrace?) {
    private val partial = mutableListOf<Pair<Int?, JSONObject>>()
    private var ambiguous = false
    private var count = 0
    private var chars = 0L

    fun track(entry: Pair<Int?, String>, previous: Pair<Int?, String>?) {
        if (previous != null && previous != entry) ambiguous = true
        if (previous == null) {
            count++
            trace?.doneCount = count
            chars += entry.second.length
            if (count > 128 || chars > 512 * 1024) ambiguous = true
        }
    }

    /** An incomplete done frame cannot assert success. Wait for the complete record in response.completed. */
    fun deferPartial(item: JSONObject, slot: Int?): Boolean {
        val missing = ResponsesSearchProtocol.missingCallField(item) ?: return false
        trace?.missingCallField = missing
        if ((item.has("status") && item.opt("status") != "completed") || !item.isNull("error")) return false
        if (slot == null && (item.opt("id") as? String).isNullOrBlank()) return false
        if (partial.size >= 64 || chars + item.toString().length > 512 * 1024) unconfirmed()
        partial.add(slot to item)
        return true
    }

    private fun unconfirmed(): Nothing {
        trace?.terminal = Terminal.UNCONFIRMED
        trace?.check = LookupSearchTrace.Check.CALL_FIELDS
        throw ModelRequestException(ModelFailure.PROTOCOL)
    }

    /** Keep original slots through all identity checks. A missing action is never synthesized;
     * even a completed record with a page cannot count as proof or contribute its page. */
    fun excludeUnusableCalls(items: JSONArray, searchIds: Map<Int, String>): Set<Int> {
        val excluded = mutableSetOf<Int>()
        var complete = false
        for (i in 0 until items.length()) {
            val item = items.getJSONObject(i)
            if (item.opt("type") != "web_search_call") continue
            ResponsesSearchProtocol.projectLookupCall(item, trace)
            if (item.has("action")) {
                if (item.opt("status") == "completed") complete = true
                continue
            }
            ResponsesSearchProtocol.checkExcludedCall(item, trace)
            val id = item.getString("id")
            if (items.length() > 128 || searchIds[i]?.let { it != id } == true ||
                searchIds.any { (slot, known) -> known == id && slot != i } ||
                (0 until items.length()).any { it != i && items.optJSONObject(it)?.opt("id") == id }) unconfirmed()
            excluded.add(i)
        }
        trace?.excludedCalls = excluded.size
        if (excluded.isNotEmpty() && !complete) unconfirmed()
        return excluded
    }

    fun confirm(reported: JSONArray, searchIds: Map<Int, String>, same: (Any?, Any?) -> Boolean) {
        if (partial.isEmpty()) return
        if (ambiguous || reported.length() !in 1..128) unconfirmed()
        val used = mutableSetOf<Int>()
        for ((slot, pending) in partial) {
            val id = pending.opt("id") as? String ?: slot?.let(searchIds::get) ?: unconfirmed()
            val index = (0 until reported.length()).singleOrNull { reported.optJSONObject(it)?.opt("id") == id }
                ?: unconfirmed()
            val full = reported.getJSONObject(index)
            if (!used.add(index) || (slot != null && slot != index) || full.opt("type") != "web_search_call" ||
                full.opt("status") != "completed" || searchIds[index]?.let { it != id } == true ||
                searchIds.any { (i, known) -> i != index && known == id } ||
                pending.keys().asSequence().any { !full.has(it) || !same(pending.get(it), full.get(it)) }) unconfirmed()
        }
    }

    /** Never merge competing answers. Rebuild only a complete, unambiguous stream, then apply all
     * normal terminal checks, including URL evidence, completion and lookup payload limits. */
    fun recover(reported: JSONArray, entries: Collection<Pair<Int?, String>>, noTools: Boolean,
        splits: Map<Int, String> = emptyMap()): List<String>? {
        fun skip(reason: Terminal): List<String>? { trace?.terminal = reason; return null }
        if (reported.length() != 0) return skip(Terminal.REPORTED)
        // A record without action can only be discarded, never used to reconstruct a search.
        if (partial.any { it.second.has("action") }) unconfirmed()
        if (entries.isEmpty()) return skip(Terminal.NO_ITEMS)
        if (!noTools || ambiguous) return skip(Terminal.AMBIGUOUS)
        val ordered = if (entries.all { it.first == null }) entries.toList() else {
            val sorted = entries.sortedBy { it.first }
            if (sorted.withIndex().any { (index, entry) -> entry.first != index }) return skip(Terminal.AMBIGUOUS)
            sorted
        }
        var messages = 0
        var searches = 0
        val ids = mutableMapOf<String, String>()
        for ((slot, raw) in ordered) {
            val item = JSONObject(raw)
            val id = item.opt("id") as? String
            if (id.isNullOrBlank()) return skip(Terminal.AMBIGUOUS)
            val type = item.optString("type")
            val prior = ids.put(id, type)
            // Only a previously confirmed split may repeat. Keep slots for terminal checks.
            if (prior != null && (prior != "reasoning" || type != prior || slot == null || splits[slot] != id))
                return skip(Terminal.AMBIGUOUS)
            when (item.opt("type")) {
                "message" -> {
                    if (item.opt("role") != "assistant" || item.opt("status") != "completed") return skip(Terminal.NO_MESSAGE)
                    messages++
                }
                "web_search_call" -> {
                    if (item.opt("status") != "completed") return skip(Terminal.NO_SEARCH)
                    searches++
                }
                "reasoning" -> Unit
                else -> return skip(Terminal.AMBIGUOUS)
            }
        }
        if (messages != 1) return skip(Terminal.NO_MESSAGE)
        if (searches == 0) return skip(Terminal.NO_SEARCH)
        trace?.terminal = Terminal.RECOVERED
        return ordered.map { it.second }
    }
}
