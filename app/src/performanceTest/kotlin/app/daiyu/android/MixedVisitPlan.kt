package app.daiyu.android

import org.json.JSONArray
import org.json.JSONObject

/** Foreground diagnostic only. Never substitutes for the full twenty-visit replay. */
internal object MixedVisitPlan {
    const val ID = "mixed10_v1"
    private val regular = listOf(0, 2, 5, 7)
    private val extended = listOf(8, 10, 12, 14, 17, 19)
    val order = regular + extended
    fun extraRows(lane: Int) = if (lane in extended) 384 else 0

    fun select(name: String?, lanes: Int, pressure: Boolean, seconds: Int): MixedVisitPlan? {
        if (name == null) return null
        require(name == ID && lanes == 20 && pressure && seconds == 120)
        check(order.size == 10 && order.distinct().size == 10 && order.all { it in 0 until lanes })
        return this
    }

    fun evidence() = JSONObject().put("profile", ID).put("diagnostic_only", true)
        .put("order", JSONArray(order)).put("extra_rows", JSONArray(order.map { extraRows(it) }))

    fun verify(paint: JSONArray, dialogs: JSONArray, heap: JSONArray) = verifyOrder(order, paint, dialogs, heap)

    fun verifyFull(paint: JSONArray, dialogs: JSONArray, heap: JSONArray) =
        verifyOrder((0 until 20).toList(), paint, dialogs, heap)

    private fun verifyOrder(order: List<Int>, paint: JSONArray, dialogs: JSONArray, heap: JSONArray) {
        check(paint.length() == order.size && dialogs.length() == 2 * order.size && heap.length() == order.size)
        order.forEachIndexed { index, lane ->
            for (row in listOf(paint.getJSONObject(index), dialogs.getJSONObject(2 * index),
                dialogs.getJSONObject(2 * index + 1), heap.getJSONObject(index))) {
                check(row.getInt("visit") == index && row.getInt("lane") == lane) { "mixed_owner_$index" }
            }
            check(heap.getJSONObject(index).getInt("samples") > 2) { "mixed_heap_$index" }
            val sample = heap.getJSONObject(index)
            val peak = sample.getLong("max_ns")
            val firstOver = sample.getLong("first_over_ns")
            check(peak > 0 && (index == 0 || peak > heap.getJSONObject(index - 1).getLong("max_ns")))
            check(if (sample.getLong("max_bytes") > 350L * 1024 * 1024) firstOver in 1L..peak
                else firstOver == 0L) { "mixed_heap_time_$index" }
        }
    }
}
