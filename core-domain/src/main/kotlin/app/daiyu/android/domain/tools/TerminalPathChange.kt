package app.daiyu.android.domain.tools

/** A closed vocabulary only. Never transport path names, stat values or exception text. */
class TerminalPathChange private constructor(val label: String) {
    companion object {
        private val pattern = Regex("(reuse|before_probe|probe|dispatch):" +
            "(layout|(cwd|shell|su|chroot|env|rootfs|mount|launcher|other):" +
            "(path|realpath|key|created|kind|transport(:(component|ancestor|target):(path|owner|mode|device|inode|link))?))")

        fun parse(code: String, value: String?): TerminalPathChange? =
            if (code == "backend_path_changed_not_executed" && value != null && value.length <= 96 && pattern.matches(value))
                TerminalPathChange(value) else null
    }
}
