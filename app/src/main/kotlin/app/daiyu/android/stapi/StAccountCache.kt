package app.daiyu.android.stapi

import app.daiyu.android.balance.BalancePersistence
import app.daiyu.android.balance.ProviderBalanceStore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray

internal data class StCacheRecord(
    val info: StAccountInfo? = null,
    val groupAt: Long = 0,
    val tokenDueAt: Long = 0,
    val retryAt: Long = 0,
    val limitedUntil: Long = 0,
)

/** One bounded encrypted, no-backup record. Keys are never serialized, only their digests. */
internal class StAccountCache {
    private val io = Mutex()
    @Volatile private var store: BalancePersistence? = null
    @Volatile private var restored = false

    @Synchronized fun attach(persistence: BalancePersistence) {
        if (store == null) store = persistence
    }

    suspend fun restore(accept: (Map<String, StCacheRecord>) -> Unit) {
        if (!restored && store != null) io.withLock { restoreLocked(accept) }
    }

    private fun restoreLocked(accept: (Map<String, StCacheRecord>) -> Unit) {
        val persistence = store ?: return
        if (restored) return
        try {
            val rows = JSONArray(persistence.read()?.decodeToString() ?: return)
            val saved = linkedMapOf<String, StCacheRecord>()
            for (i in 0 until rows.length()) {
                val row = rows.getJSONArray(i)
                val info = if (row.length() == 5) null else StAccountInfo(row.getString(5), row.getString(6),
                    row.getString(7), row.getString(8).ifEmpty { null }, row.getString(9),
                    StBalanceIssue.entries.firstOrNull { it.name == row.optString(10, "") })
                saved[row.getString(0)] = StCacheRecord(info, row.getLong(1), row.getLong(2), row.getLong(3), row.getLong(4))
            }
            accept(saved)
        } catch (_: Exception) { /* An unavailable cache is a cold start. */ }
        finally { restored = true }
    }

    suspend fun save(snapshot: () -> Map<String, StCacheRecord>) = io.withLock {
        val persistence = store ?: return@withLock
        try {
            val rows = ArrayDeque<String>()
            var remaining = ProviderBalanceStore.MAX_RECORD_BYTES - 2
            for ((id, record) in snapshot().entries.toList().asReversed()) {
                val row = JSONArray().put(id).put(record.groupAt).put(record.tokenDueAt)
                    .put(record.retryAt).put(record.limitedUntil)
                record.info?.let {
                    row.put(it.group).put(it.ratio).put(it.desc).put(it.balance.orEmpty()).put(it.quota)
                    it.balanceIssue?.let { issue -> row.put(issue.name) }
                }
                val encoded = row.toString()
                remaining -= encoded.toByteArray().size + 1
                if (remaining < 0) break
                rows.addFirst(encoded)
            }
            persistence.write(rows.joinToString(",", "[", "]").toByteArray())
        } catch (_: Exception) { /* Best effort only: persistence cannot veto a valid group. */ }
    }
}
