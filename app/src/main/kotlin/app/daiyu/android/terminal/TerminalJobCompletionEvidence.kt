package app.daiyu.android.terminal

import org.json.JSONObject

/** Validated exit facts only. Never restores a Process, a session or permission to control it. */
internal object TerminalJobCompletionEvidence {
    // Older receipts had only `root`, which identifies privilege, not the drain protocol.
    fun scopeDrainRequired(value: JSONObject, backend: String): Boolean =
        value.opt("scope_drain_required") == true || (backend.startsWith("linux:") && value.opt("root") == true)

    enum class WaitState(val wire: String) { RUNNING("running"), FINALIZING_OUTPUT("finalizing_output") }

    fun matchesLive(value: JSONObject, record: TerminalJobHistoryReader.Record): Boolean =
        value.opt("owner") == record.owner && value.opt("scope") == record.scope &&
            value.opt("session_id") == record.sessionId && value.opt("job_id") == record.jobId &&
            value.opt("backend") == record.backend && value.opt("mode") == record.mode && !value.has("error")

    // A PID report is for signalling, not waiting. Only the original Android Root transport
    // can attest to its live launcher; a missing shell PID alone proves neither exit nor success.
    private fun waitingForRootLauncher(value: JSONObject) = value.opt("backend") == "android" &&
        value.opt("root") == true && value.opt("uid") == 0 && value.opt("scope_drain_required") == false &&
        value.opt("process_identity_failure") == "shell_pid_exited" && value.opt("state") == "running" &&
        value.opt("live_handle_available") == true && !value.has("unknown_reason") && !value.has("history_read_only")

    fun pending(value: JSONObject, record: TerminalJobHistoryReader.Record): WaitState? {
        if (!matchesLive(value, record) || record.mode != "sync" || value.opt("ok") != true ||
            value.opt("execution") != "unknown" || value.opt("wait_pending") != true) return null
        return when (value.opt("state")) {
            "running" -> WaitState.RUNNING.takeIf { value.opt("exit_code") == JSONObject.NULL &&
                (value.isNull("process_identity_failure") || !record.scopeDrainRequired && waitingForRootLauncher(value)) }
            // A short-lived shell can be gone before PID probing. Its exit value is still
            // available from the existing Process; no PID-based control is inferred here.
            "exited" -> WaitState.FINALIZING_OUTPUT.takeIf { value.opt("output_complete") == false &&
                (value.isNull("process_identity_failure") || value.opt("process_identity_failure") == "shell_pid_exited") }
            else -> null
        }
    }

    fun pendingSnapshot(value: JSONObject, wait: WaitState): JSONObject = JSONObject(value.toString())
        .put("outcome", "PENDING").put("execution", "in_progress").put("completed", false)
        .put("wait_state", wait.wire).put("exit_code", JSONObject.NULL).put("replay_allowed", false)
        .put("snapshot_only", true)
        .put("message", if (waitingForRootLauncher(value)) "仍在等待原 Root 启动进程退出；无法核实 shell PID，不代表命令已结束。不要重发，请用 terminal_read 按原 job_id 查询。"
            else if (wait == WaitState.RUNNING) "命令在取样时仍在运行；不要重发，请用 terminal_read 按原 job_id 查询。"
            else "进程已退出，输出仍在收尾；不要重发，请用 terminal_read 按原 job_id 查询。")

    /** Only the already-retained transport may supply live evidence; all locator fields are mandatory. */
    fun observed(value: JSONObject, record: TerminalJobHistoryReader.Record): Int? = runCatching {
        require(value.opt("owner") == record.owner && value.opt("scope") == record.scope &&
            value.opt("session_id") == record.sessionId && !value.has("error"))
        exit(value, record)
    }.getOrNull()

    fun persisted(value: JSONObject?, record: TerminalJobHistoryReader.Record): Int? = runCatching {
        requireNotNull(value)
        require(value.opt("format") == 1)
        require(value.opt("owner") == record.owner && value.opt("scope") == record.scope &&
            value.opt("session_id") == record.sessionId)
        exit(value, record)
    }.getOrNull()

    fun committed(journal: JSONObject?, record: TerminalJobHistoryReader.Record): Int? = runCatching {
        requireNotNull(journal)
        require(journal.opt("format") == 4 && journal.opt("lifecycle") == "active")
        require((journal.opt("binding") as? String)?.matches(Regex("[a-f0-9]{64}")) == true)
        val entries = journal.getJSONObject("entries")
        val matches = entries.keys().asSequence().mapNotNull { key ->
            entries.optJSONObject(key)?.takeIf { it.opt("state") == "committed" }
                ?.optJSONObject("result")?.takeIf { it.opt("job_id") == record.jobId }
        }.toList()
        // A reservation, an accepted dispatch and conflicting/duplicate receipts are not a final exit.
        require(matches.size == 1)
        exit(matches.single(), record)
    }.getOrNull()

    private fun exit(value: JSONObject, record: TerminalJobHistoryReader.Record): Int {
        require(value.opt("job_id") == record.jobId && value.opt("backend") == record.backend &&
            value.opt("mode") == record.mode)
        require(value.opt("ok") == true && value.opt("state") == "exited" &&
            value.opt("execution") == "executed" && value.opt("output_complete") == true)
        for ((key, expected) in listOf("owner" to record.owner, "scope" to record.scope, "session_id" to record.sessionId)) {
            require(!value.has(key) || value.opt(key) == expected)
        }
        require(!record.scopeDrainRequired || value.opt("scope_drain_confirmed") == true)
        val code = value.get("exit_code")
        require(code is Int || code is Long)
        val number = (code as Number).toLong()
        require(number in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong())
        return number.toInt()
    }
}
