package app.daiyu.android.domain.tools

/** A closed vocabulary only. Never transport path names, stat values or exception text. */
class TerminalPathChange private constructor(val label: String, val renewal: String?) {
    companion object {
        private val pattern = Regex("(reuse|before_probe|probe|dispatch):" +
            "(layout|(cwd|shell|su|chroot|env|rootfs|mount|launcher|other):" +
            "(path|realpath|key|created|kind|transport(:(component|ancestor|target):(path|owner|mode|device|inode|link))?))")

        private const val READ = "(ok|missing|denied|unsupported|size|unstable|io|unknown)"
        private val reason = Regex("(proof_${READ}_${READ}|different_content|different_chain|unconfirmed_exit|multiple_changes|unsupported_path)")
        fun parse(code: String, value: String?, renewal: String? = null): TerminalPathChange? =
            if (code == "backend_path_changed_not_executed" && value != null && value.length <= 96 && pattern.matches(value))
                TerminalPathChange(value, renewal?.takeIf {
                    value.startsWith("reuse:su:transport") && it.length <= 48 && reason.matches(it)
                }) else null
    }
}
