package app.daiyu.android.storage

import app.daiyu.android.context.SharedReceiptProtocol
import app.daiyu.android.domain.Message

/** Edits and ordinary sends use the same compact, validated rows. No second SQL
 * length query and no running estimate based on duplicates of the same text. */
internal class RetainedHistory {
    private val scratch = ColdTextScratch()
    private val encoder by lazy(LazyThreadSafetyMode.NONE) { PackedSqlBytes.Encoder() }

    fun add(row: Message): Message {
        val candidate = SharedReceiptProtocol.compact(row)
        val shared = (candidate.protocolItems as? SharedReceiptProtocol)?.packed(candidate, encoder)
        if (shared != null) return shared
        // The specialised view can pin the ordinary body. Pack all original leaves
        // together, falling back to the view only when no leaf could be compacted.
        val compact = ColdHistoryList.pack(row, encoder, scratch)
        return if (compact === row) candidate else compact
    }
}
