package app.daiyu.android.domain

/** A closed vocabulary: never copy exception messages, shell output or command arguments here. */
object TerminalUnknownDiagnostic {
    private val reasons = setOf(
        "pty_startup_unknown_not_replayed", "job_metadata_commit_unknown_not_replayed",
        "session_closed_during_dispatch_unknown", "timeout_outcome_unknown_not_replayed",
        "command_delivery_unknown_not_replayed", "operation_journal_unavailable",
        "journal_commit_unknown_not_replayed", "outcome_unknown_not_replayed", "legacy_equivalence_unknown_not_replayed", "equivalent_outcome_unknown_not_replayed",
        "wait_interrupted", "output_read_failed", "process_wait_failed", "exit_receipt_missing",
        "historical_exit_receipt_missing", "status_read_failed", "status_receipt_invalid",
        "transport_receipt_lost", "cancelled_while_waiting", "scope_drain_unconfirmed",
        "output_finalization_unconfirmed", "running_identity_unconfirmed", "completion_unconfirmed",
        "receipt_persistence_failed",
    )
    private val jobId = Regex("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}")
    private val code = Regex("terminal_outcome_unknown_no_resend(?::job_id=([a-f0-9-]{36}))?(?::reason=([a-z_]+))?")

    data class Info(val jobId: String?, val reason: String?)
    fun validatedReason(value: String): String? = value.takeIf { it in reasons }
    fun encode(job: String?, reason: String): String = "terminal_outcome_unknown_no_resend" +
        (job?.takeIf(jobId::matches)?.let { ":job_id=$it" } ?: "") + ":reason=${validatedReason(reason) ?: "completion_unconfirmed"}"
    fun parse(value: String): Info? {
        val parts = code.matchEntire(value)?.groupValues ?: return null
        val job = parts[1].ifEmpty { null }
        val reason = parts[2].ifEmpty { null }
        if (job != null && !jobId.matches(job) || reason != null && validatedReason(reason) == null) return null
        return Info(job, reason)
    }
}
