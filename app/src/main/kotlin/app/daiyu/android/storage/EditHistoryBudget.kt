package app.daiyu.android.storage

import app.daiyu.android.context.SharedReceiptProtocol
import app.daiyu.android.domain.Message

/** Edits and ordinary sends use the same compact, validated rows. No second SQL
 * length query and no running estimate based on duplicates of the same text. */
internal class RetainedHistory(active: () -> Unit = SendHistoryRead::checkInterrupted) {
    private val scratch = ColdTextScratch(active)
    private val encoder by lazy(LazyThreadSafetyMode.NONE) { PackedSqlBytes.Encoder() }

    fun add(row: Message): Message {
        scratch.active()
        // Prefer paged leaves for single-tool rows too. The older Body.make
        // path first built an entire UTF-8 copy, then decoded it to verify the
        // spelling. It could also expand both result and wire on a cold read.
        val compact = ColdHistoryList.pack(row, encoder, scratch)
        if (compact !== row || row.protocolItems is ColdHistoryList<*>) return compact
        // Noncanonical envelopes can still share an uncompressed result via
        // the existing exact escape index. No write/receipt proof is borrowed.
        return SharedReceiptProtocol.compact(row)
    }
}
