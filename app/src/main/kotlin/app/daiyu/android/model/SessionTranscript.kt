package app.daiyu.android.model

import app.daiyu.android.domain.ToolOutput
import app.daiyu.android.model.reconnect.ModelRequestRetry
import org.json.JSONArray
import org.json.JSONObject

/** One owner per serialized model session. Constructor and append take ownership
 * of their JSON containers. The initial rows are never part of ProtocolOutput.
 * Only read-only receipt/attachment checks may borrow sourceRows. All request
 * mutations operate on detached containers with shared immutable strings. */
internal class SessionTranscript(val sourceRows: JSONArray) {
    private val initialSize = sourceRows.length()
    private val items = ArrayList<String>()

    fun requestRows(): JSONArray = RequestBodyMerge.copyArray(sourceRows)
    fun protocolItems(): List<String> = items.toList()

    fun append(row: JSONObject, raw: String = row.toString()) {
        sourceRows.put(row)
        items.add(raw)
    }

    /** Keep the original mark across repeated failures. Rewind only speculative
     * rows; emitted protocol snapshots and the runner's durable history are separate. */
    fun capture(retry: ModelRequestRetry, outputs: List<ToolOutput>, restoreState: () -> Unit) {
        val mark = items.size
        retry.capture(outputs) {
            check(sourceRows.length() == initialSize + items.size && mark <= items.size)
            while (items.size > mark) {
                sourceRows.remove(sourceRows.length() - 1)
                items.removeAt(items.lastIndex)
            }
            restoreState()
        }
    }
}
