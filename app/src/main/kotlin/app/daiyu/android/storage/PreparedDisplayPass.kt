package app.daiyu.android.storage

import android.database.sqlite.SQLiteDatabase
import app.daiyu.android.ui.screens.chat.conversation.IndexedChatHistory
import app.daiyu.android.ui.screens.chat.conversation.PreparedHistoryCodec

/** Receipts live with a complete published archive. They do not refer to a database,
 * view, previous archive, encoder, or mutable work buffer. Each byte is charged again
 * when a new archive shares an immutable receipt. No digest is used for equality. */
internal class DisplayReceipts(val variant: String) {
    private val entries = HashMap<Long, Spelling>()
    var charge = 0
        private set
    internal class Spelling private constructor(private val raw: ByteArray?, private val packed: PackedSqlBytes?) {
        val size = raw?.size ?: checkNotNull(packed).size
        val cost = 192 + (raw?.size ?: checkNotNull(packed).charge)
        fun bytes(buffer: (Int) -> ByteArray): ByteArray = raw ?: buffer(size).also { checkNotNull(packed).restorePrefix(it) }
        companion object {
            // Takes ownership of a private cursor blob; never capture a projection's
            // pre-serialization state or assume a codec round trip is lossless.
            fun take(bytes: ByteArray, available: Int, encoder: () -> PackedSqlBytes.Encoder): Spelling? {
                val limit = available - 192
                if (bytes.size < 32768) return if (bytes.size <= limit) Spelling(bytes, null) else null
                val budget = minOf(limit, bytes.size / 3, 64 * 1024)
                if (budget < 8192) return null
                return encoder().pack(bytes, budget)?.let { Spelling(null, it) }
            }
        }
    }
    fun get(seq: Long): Spelling? = entries[seq]
    fun keep(seq: Long, spelling: Spelling) {
        if (spelling.cost > LIMIT - charge || entries.size >= MAX_ROWS || seq in entries) return
        entries[seq] = spelling
        charge += spelling.cost
    }
    fun capture(seq: Long, fresh: ByteArray, encoder: () -> PackedSqlBytes.Encoder) {
        if (entries.size < MAX_ROWS) Spelling.take(fresh, LIMIT - charge, encoder)?.let { keep(seq, it) }
    }
    private companion object {
        const val LIMIT = ChatCacheBudget.RECEIPT_BYTES
        const val MAX_ROWS = 512
    }
}

/** Worker-local: only [receipts] may escape this pass. One fresh SELECT is the
 * linearization point of a hit. Misses go back to the full transactional reader,
 * which rechecks the row and its derived display after any intervening writer. */
internal class PreparedDisplayPass(val index: ChatHistoryIndex, val variant: String,
    previous: IndexedChatHistory?, val transfer: NearDisplaySegments? = null) {
    private val prior = previous?.takeIf { !it.preview && it.index.conversation == index.conversation &&
        it.displayReceipts?.variant == variant }
    val receipts = DisplayReceipts(variant)
    private val encoder by lazy(LazyThreadSafetyMode.NONE) { PackedSqlBytes.Encoder() }
    private var scratch = ByteArray(0)
    var exactHits = 0
        private set
    var provenBytes = 0L
        private set
    var decoded = 0
        private set
    var decodedBytes = 0L
        private set
    var lastBeginUs = -1L
    var transactional = 0
        private set

    private fun buffer(size: Int): ByteArray {
        if (scratch.size < size) scratch = ByteArray(Integer.highestOneBit(size - 1) shl 1)
        return scratch
    }

    fun read(db: SQLiteDatabase, row: ChatHistoryIndex.Row, checkActive: () -> Unit,
        fallback: () -> Pair<IndexedChatHistory.Content?, Boolean>): Pair<IndexedChatHistory.Content?, Boolean> {
        lastBeginUs = -1L
        checkActive()
        if (!db.inTransaction() && index.belongsTo(db)) {
            val result = try { lookup(db, row) }
                catch (cancelled: java.util.concurrent.CancellationException) { throw cancelled }
                catch (cancelled: android.os.OperationCanceledException) { throw cancelled }
                catch (_: Exception) { null } // A stale/corrupt cache never suppresses the original read.
            checkActive()
            if (result != null) return result to true
        }
        transactional++
        return fallback()
    }

    private fun lookup(db: SQLiteDatabase, row: ChatHistoryIndex.Row): IndexedChatHistory.Content? {
        val previous = prior
        val proof = previous?.displayReceipts?.get(row.seq)
        if (previous != null && proof != null && previous.index.belongsTo(db)) {
            val at = previous.index.rows.binarySearchBy(row.seq) { it.seq }
            if (at >= 0 && previous.index.rows[at] === row) {
                val content = previous.content(at)
                if (content != null && PreparedChatDisplayStore.matches(db, index, row, variant,
                        proof.bytes(::buffer), proof.size)) {
                    receipts.keep(row.seq, proof)
                    exactHits++
                    provenBytes += proof.size
                    return content
                }
            }
        }
        val bytes = PreparedChatDisplayStore.smallRecord(db, index, row, variant) ?: return null
        val content = SQLiteText.readBoundUtf8(bytes, PreparedHistoryCodec::decode)
        decoded++
        decodedBytes += bytes.size
        // The worker never publishes a preview's receipts. Don't compress a
        // private cursor blob into a new, immediately discarded witness there.
        if (transfer == null) receipts.capture(row.seq, bytes) { encoder }
        return content
    }
}
