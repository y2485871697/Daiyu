package app.daiyu.android.context

import app.daiyu.android.domain.*
import app.daiyu.android.domain.context.ContextRevision
import app.daiyu.android.domain.context.isCompleteContextPrefix
import app.daiyu.android.domain.context.isHistoryClosedPrefix

/** A tagged locator in the existing archive column, never an address in the blob store. */
internal enum class SummaryReference(val locator: String) {
    PHYSICAL("history-prefix-v1:physical"),
    LOGICAL("history-prefix-v1:logical");

    data class Match(val physicalCount: Int, val logicalCount: Int, val tail: List<Message>)

    fun revision(history: List<Message>, count: Int): String = ContextRevision.digest(when (this) {
        PHYSICAL -> history.take(count)
        LOGICAL -> MessageHistory.expand(history).take(count)
    })

    fun match(history: List<Message>, count: Long, revision: String): Match? {
        if (count !in 1L..Int.MAX_VALUE.toLong()) return null
        val cut = count.toInt()
        return when (this) {
            PHYSICAL -> {
                if (cut > history.size || !isCompleteContextPrefix(history, cut) || revision(history, cut) != revision) return null
                Match(cut, MessageHistory.expand(history.take(cut)).size, history.drop(cut))
            }
            LOGICAL -> {
                val entries = MessageHistory.expandWithSources(history)
                val logical = entries.map { it.message }
                if (cut > logical.size || !TokenTailCompression.isSafeCut(logical, cut) ||
                    ContextRevision.digest(logical.take(cut)) != revision) return null
                val minimum = entries[cut - 1].sourcePhysicalIndex + 1
                val physical = (minimum..history.size).firstOrNull { isHistoryClosedPrefix(history, it) } ?: return null
                Match(physical, cut, logical.drop(cut))
            }
        }
    }

    internal fun matchesStreamed(shape: List<Message>, count: Long, revision: String,
        read: (Message) -> Message): Boolean {
        if (count !in 1L..Int.MAX_VALUE.toLong()) return false
        val cut = count.toInt()
        return when (this) {
            PHYSICAL -> cut <= shape.size && isCompleteContextPrefix(shape, cut) &&
                ContextRevision.digest(shape.asSequence().take(cut).map(read)) == revision
            LOGICAL -> {
                val entries = MessageHistory.expandWithSources(shape)
                if (cut > entries.size || !TokenTailCompression.isSafeCut(entries.map { it.message }, cut)) return false
                // The full list is always a closed physical prefix; only its existence is needed.
                val originals = sequence {
                    var emitted = 0
                    var entry = 0
                    while (emitted < cut) {
                        val index = entries[entry].sourcePhysicalIndex
                        val rows = MessageHistory.expand(listOf(read(shape[index])))
                        for (row in rows) {
                            if (emitted == cut) break
                            check(entries[entry].sourcePhysicalIndex == index)
                            check(entries[entry].message.id == row.id && entries[entry].message.role == row.role)
                            yield(row)
                            ++emitted
                            ++entry
                        }
                    }
                }
                ContextRevision.digest(originals) == revision
            }
        }
    }

    companion object {
        fun from(locator: String): SummaryReference? = entries.firstOrNull { it.locator == locator }
    }
}
