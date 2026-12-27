package app.daiyu.android.context

import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.domain.Message
import app.daiyu.android.domain.MessageBlock

/** Owner-block text/tool UTF-16 lengths, NOT heap bytes or unique allocations.
 * No ids, text logging, JSON, extra SQL, or lazy protocol/body expansion.
 * Exclude alternate encodings and embedded segments to avoid double counting. */
internal object HistoryShape {
    fun record(rows: List<Message>, code: RuntimeDiagnostics.Code) {
        var units = 0L
        for (row in rows) {
            val blocks = row.blocks
            if (blocks is SharedReceiptProtocol.ToolList) {
                units += blocks.bodyUnits
                continue
            }
            if (blocks is app.daiyu.android.storage.ColdHistoryList<*>) {
                units += blocks.bodyUnits
                continue
            }
            for (block in blocks) units += when (block) {
                is MessageBlock.Text -> block.text.length
                is MessageBlock.Tool -> block.result?.length ?: 0
                else -> 0
            }
        }
        RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.CONTEXT_READ, code, size = units, count = rows.size.toLong())
    }
}
