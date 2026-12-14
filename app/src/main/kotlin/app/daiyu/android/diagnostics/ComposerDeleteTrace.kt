package app.daiyu.android.diagnostics

/** Main-thread only. A shrink is a field callback, not necessarily one hardware/IME key.
 * Keep only timing and disposition, never text, offsets, lengths or conversation keys. */
internal class ComposerDeleteTrace {
    class Edit(val start: Long, val gapUs: Long) {
        val id = ChatGeometryTrace.newId()
        var hostStart = 0L
        var hostEnd = 0L
        var accepted = false
        var writes = 0
        var writeNs = 0L
        var publishes = 0
        var publishNs = 0L
        var applied = 0L
    }

    private var lastStart = 0L
    var pending: Edit? = null
        private set

    // Inline so the disabled path never allocates a callback or reads the clock.
    inline fun observe(shrinking: Boolean, composing: Boolean, block: (Edit?) -> Unit) {
        val edit = begin(shrinking)
        val previous = replaceCurrent(edit)
        try { block(edit) } finally {
            replaceCurrent(previous)
            if (edit != null) finish(edit, composing)
        }
    }

    private fun begin(shrinking: Boolean): Edit? {
        if (!ChatGeometryTrace.active) { reset(); return null }
        if (!shrinking) return null
        val now = System.nanoTime()
        val gap = if (lastStart == 0L) -1L else (now - lastStart) / 1000
        lastStart = now
        return Edit(now, gap)
    }

    private fun finish(edit: Edit, composing: Boolean) {
        val end = System.nanoTime()
        val superseded = if (edit.accepted) pending?.id else null
        if (edit.accepted) pending = edit
        ChatGeometryTrace.sample("chat_draft_delete", "step" to "callback", "edit" to edit.id,
            "start_ns" to edit.start, "gap_us" to edit.gapUs, "composing" to composing,
            "host_called" to (edit.hostStart != 0L), "accepted" to edit.accepted, "superseded" to superseded,
            "callback_us" to (end - edit.start) / 1000,
            "host_us" to if (edit.hostEnd != 0L) (edit.hostEnd - edit.hostStart) / 1000 else -1L,
            "writes" to edit.writes, "write_us" to edit.writeNs / 1000,
            "publishes" to edit.publishes, "publish_us" to edit.publishNs / 1000)
    }

    fun applied(edit: Edit?, matches: Boolean) {
        if (edit == null || pending !== edit) return
        if (!matches || !ChatGeometryTrace.active) { pending = null; return }
        if (edit.applied == 0L) edit.applied = System.nanoTime()
    }

    // End of this field's draw, not a claim about display presentation time.
    fun drawn() {
        val edit = pending ?: return
        if (edit.applied == 0L) return
        pending = null
        if (!ChatGeometryTrace.active) return
        val now = System.nanoTime()
        ChatGeometryTrace.sample("chat_draft_delete", "step" to "draw", "edit" to edit.id,
            "to_apply_us" to (edit.applied - edit.start) / 1000,
            "to_draw_us" to (now - edit.start) / 1000)
    }

    fun reset() { pending = null; lastStart = 0L }

    companion object {
        // Scoped strictly to the synchronous onValueChange stack, including exceptional exits.
        var current: Edit? = null
            private set

        private fun replaceCurrent(edit: Edit?): Edit? {
            val previous = current
            current = edit
            return previous
        }

        inline fun <T> draftWrite(block: () -> T): T {
            val edit = current ?: return block()
            val start = System.nanoTime()
            try { return block() } finally {
                edit.writeNs += System.nanoTime() - start
                edit.writes++
            }
        }
    }
}
