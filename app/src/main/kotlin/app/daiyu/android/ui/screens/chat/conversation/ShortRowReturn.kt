package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.compositionLocalOf

/** No object references to rows or compositions in the list-wide budget. Charge only
 * extra slots, never the visible working set. These are counts, not a heap limit. */
internal class ShortReturnBudget {
    var held = 0
        private set
    private var cells = 0
    private var units = 0

    fun claim(width: Int, length: Int): Boolean {
        if (width !in 1..32 || length !in 1..2048 || held >= 24 ||
            cells + width > 192 || units + length > 8192) return false
        held++; cells += width; units += length
        return true
    }

    fun release(width: Int, length: Int) {
        held--; cells -= width; units -= length
    }
}

/** One seat per exact slot of a mounted short table. Only a real SpentRow may
 * occupy one. A detached layout can keep the composition briefly without
 * measuring or placing it. The normal cut and publication blocker decide FIRST.
 * No transfer between tables, no stored coordinates, no drawing on behalf of a cell. */
internal class ShortRowSeat(private val budget: ShortReturnBudget, private val width: Int, private val units: Int) {
    interface Owner {
        fun setAside(hidden: Boolean)
    }

    private var owner: Owner? = null
    private var skipped = 0
    private var placed = false

    fun bind(row: Owner) {
        if (owner !== row) {
            forget()
            owner = row
        }
    }

    fun unbind(row: Owner) {
        if (owner === row) forget()
    }

    private fun forget() {
        if (skipped > 0) budget.release(width, units)
        skipped = 0
        placed = false
        owner = null
    }

    fun placed() { placed = owner != null }
    // A rebound owner must see its own native placement before it can stay put.
    val stillPlaced: Boolean get() = placed && skipped == 0

    // A group may release unplaced seats early, never extend an individual lease.
    val expires: Boolean get() = skipped >= 8
    val held: Boolean get() = skipped > 0

    fun keep(): Boolean {
        val row = owner ?: return false
        if (!placed || expires) return false
        if (skipped == 0) {
            if (!budget.claim(width, units)) return false
            row.setAside(true)
        }
        skipped++
        return true
    }

    fun returning(): Int {
        val gap = skipped
        if (gap > 0) {
            budget.release(width, units)
            skipped = 0
            owner?.setAside(false)
        }
        placed = false
        return gap
    }
}

internal val LocalShortRowSeat = compositionLocalOf<ShortRowSeat?> { null }
