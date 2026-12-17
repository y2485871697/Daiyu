package app.daiyu.android.terminal.install

import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.terminal.ChrootTransportTrust
import app.daiyu.android.terminal.LinuxExecutionMode
import app.daiyu.android.terminal.PtyStartupFailure
import app.daiyu.android.terminal.RootStartupStep
import org.json.JSONObject
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.CancellationException
import javax.net.ssl.SSLException

/** One admitted operation, never a registration, process or cleanup capability. */
internal class LinuxInstallTrace private constructor(
    private val epoch: Long,
    private val mode: LinuxExecutionMode,
    private val action: Step,
    distribution: String?,
) {
    enum class Step {
        SETTINGS, RECOVER, PREPARE, DISCARD, INSTALL, DOWNLOAD, DOWNLOAD_HEADERS, DOWNLOAD_BODY, DOWNLOAD_FIRST_WRITE, DOWNLOAD_SYNC,
        VERIFY, EXTRACT, SHELL, PROBE,
        PUBLISH, CONFIRM, CLEANUP, FREEZE, REGISTER, SELECT, COMPLETE
    }
    // Retain the last checkpoint in memory, without extra writes while acquiring the writer lock.
    enum class Preflight {
        REQUEST_JOURNAL, APPROVAL, CLEANUP_CHECK, PARENT_DIRECTORY, WRITER_LOCK, TARGET_CHECK, HELPERS, STAGING_DIRECTORY
    }
    var preflight: Preflight? = null
    private val distro = when (distribution) {
        "alpine" -> "ALPINE"
        "debian" -> "DEBIAN"
        else -> "UNSPECIFIED"
    }
    private val start = System.nanoTime()
    private var step = action
    private var exit: Int? = null
    private var waitSeen = false
    private var adoptedScope = false
    private var truncated = false
    private var protocolUnknown = false
    private var readFailure: String? = null
    private var revoked = false
    private var retainedUnknown: Boolean? = null
    private var diskUnknown: Boolean? = null
    private var published: Boolean? = null
    private var residue: InstallResidue? = null
    private var emptyResult: EmptyRecovery? = null
    fun emptyRecovery(result: EmptyRecovery) { emptyResult = result }

    fun recoverySnapshot(value: RecoveredLinuxInstall?, retained: Boolean) {
        retainedUnknown = retained
        diskUnknown = value?.unknown
        published = value?.published
        residue = value?.residue
    }

    fun enter(next: Step) {
        if (step == next) return
        step = next
        emit("BEGIN")
    }

    fun probeSnapshot(value: InstallProbeSnapshot) {
        adoptedScope = value.adoptedScope
        waitSeen = value.waitStatus != null
        truncated = value.truncated || value.totalBytes > 4096
        protocolUnknown = value.unknown
        if (value.unknown) readFailure = when (value.error) {
            "pty_root_scope_drain_unknown" -> "DRAIN_UNKNOWN"
            "pty_exec_failed" -> "EXEC_FAILED"
            "pty_protocol_unknown" -> "PROTOCOL"
            "pty_io_or_cleanup_unknown" -> "IO_OR_CLEANUP"
            else -> "OTHER"
        }
    }

    fun probeExit(code: Int) { exit = code }
    fun registrationRevoked() { revoked = true }
    fun queueCancelled() = emit("QUEUE_CANCELLED")

    fun finish(result: Result<LinuxInstallState>) {
        val state = result.getOrNull()
        val failure = result.exceptionOrNull()
        val outcome = when {
            failure is LinuxInstallProbeUnknown || state?.unknown == true -> "UNKNOWN"
            failure is LinuxInstallCleanupPending -> "CLEANUP_PENDING"
            failure is CancellationException -> "CANCELLED"
            failure != null -> "FAILED"
            state?.receipt?.directorySyncConfirmed == false -> "DURABILITY_PENDING"
            revoked -> "REVOKED"
            else -> "END"
        }
        emit(outcome, failure)
    }

    private fun emit(outcome: String, failure: Throwable? = null) {
        // No arbitrary exception text, PTY output, URLs, identifiers or filesystem paths.
        runCatching {
            val row = JSONObject().put("time_ms", System.currentTimeMillis()).put("attempt_ns", start)
                .put("elapsed_ms", (System.nanoTime() - start) / 1_000_000L)
                .put("mode", mode.name).put("distribution", distro).put("action", action.name)
                .put("step", step.name).put("outcome", outcome)
            emptyResult?.let { row.put("empty_recovery", it.name) }
            retainedUnknown?.let { row.put("retained_unknown", it) }
            diskUnknown?.let { row.put("disk_unknown", it) }
            published?.let { row.put("published_seen", it) }
            residue?.let {
                row.put("writer_lock", it.lock.name).put("staging", it.staging.name)
                    .put("archive_size", it.archive.name).put("other_residue", it.other)
            }
            if (step == Step.PROBE) {
                if (adoptedScope) row.put("scope_cleanup", "ADOPTED_CHILDREN")
                row.put("wait_seen", waitSeen).put("output_limit", truncated).put("protocol_unknown", protocolUnknown)
                readFailure?.let { row.put("read_failure", it) }
                exit?.let { row.put("exit_code", it) }
            }
            if (failure != null) {
                val causes = generateSequence(failure) { it.cause }.take(5).toList()
                val reason = causes.firstNotNullOfOrNull { classify(it) } ?: "OTHER"
                row.put("reason", reason)
                if (step == Step.INSTALL) preflight?.let { row.put("preflight", it.name) }
                causes.filterIsInstance<ChrootTransportTrust.Unavailable>().firstOrNull()?.let { transport ->
                    row.put("transport_component", transport.component.name)
                        .put("transport_check", transport.check.name)
                    transport.errno?.let { row.put("transport_errno", it) }
                }
                causes.filterIsInstance<PtyStartupFailure>().firstOrNull()?.diagnostics?.let { startup ->
                    for (key in listOf("session_created", "hello_seen", "scope_seen", "protocol_broken", "root_drained")) {
                        (startup.opt(key) as? Boolean)?.let { row.put(key, it) }
                    }
                    for (key in listOf("exec_errno", "launcher_exit")) {
                        (startup.opt(key) as? Int)?.let { row.put(key, it) }
                    }
                    val stepName = startup.optString("root_setup_step")
                    val setup = RootStartupStep.entries.firstOrNull { it.name == stepName }
                    val errno = startup.optInt("root_setup_errno", 0)
                    if (setup != null && errno in 1..4095) {
                        row.put("root_setup_step", setup.name).put("root_setup_errno", errno)
                    }
                    row.put("startup", when (startup.optString("failure")) {
                        "pty_root_scope_unavailable" -> "ROOT_SCOPE_UNAVAILABLE"
                        "pty_root_scope_drain_unknown" -> "DRAIN_UNKNOWN"
                        "pty_exec_failed" -> "EXEC_FAILED"
                        else -> "OTHER"
                    })
                }
            }
            RuntimeDiagnostics.retainLinuxInstall(epoch, row)
        }
    }

    enum class SettingsState {
        UNAVAILABLE, BUSY, UNKNOWN, RECOVERY_BLOCKED, CLEANUP_PENDING, REGISTRATION_PENDING,
        DURABILITY_PENDING, PREPARED, OTHER_PENDING, PAGE_BLOCKED, INSTALLED, IDLE
    }

    companion object {
        fun settings(mode: LinuxExecutionMode, distribution: String, state: SettingsState) {
            val epoch = RuntimeDiagnostics.currentEpoch()
            if (RuntimeDiagnostics.enabled) LinuxInstallTrace(epoch, mode, Step.SETTINGS, distribution).emit(state.name)
        }

        fun begin(mode: LinuxExecutionMode, action: Step, distribution: String?): LinuxInstallTrace? {
            val epoch = RuntimeDiagnostics.currentEpoch()
            if (!RuntimeDiagnostics.enabled) return null
            return LinuxInstallTrace(epoch, mode, action, distribution).also { it.emit("BEGIN") }
        }

        private val http = Regex("linux_download_http_([1-5][0-9]{2})")
        private fun classify(error: Throwable): String? = when (error) {
            is CancellationException -> "CANCELLED"
            is UnknownHostException -> "DNS"
            is SocketTimeoutException -> "NETWORK_TIMEOUT"
            is SSLException -> "TLS"
            is java.net.ConnectException -> "CONNECT"
            is SecurityException, is java.nio.file.AccessDeniedException -> "PERMISSION"
            is java.nio.file.FileAlreadyExistsException -> "ALREADY_EXISTS"
            is android.system.ErrnoException -> "ERRNO_${error.errno}"
            else -> when (val message = error.message) {
                "linux_download_size" -> "SIZE"
                "linux_download_hash" -> "HASH"
                "linux_download_encoding" -> "ENCODING"
                "linux_download_redirect_origin", "linux_download_redirect_location", "linux_download_redirect_limit" -> "REDIRECT"
                "linux_install_probe_start_failed", "pty_startup_unknown_cleanup_pending" -> "PROBE_START"
                "linux_install_probe_protocol_or_output" -> "PROBE_PROTOCOL_OR_OUTPUT"
                "linux_install_probe_signalled" -> "PROBE_SIGNAL"
                "linux_install_probe_timeout" -> "PROBE_TIMEOUT"
                "linux_install_probe_failed" -> "PROBE_EXIT_OR_UID"
                "linux_chroot_transport_unavailable" -> "CHROOT_TRANSPORT"
                "linux_install_wrong_owner" -> "WRONG_OWNER"
                "linux_install_approval_consumed" -> "APPROVAL_CONSUMED"
                "linux_install_symlink_path" -> "SYMLINK_PATH"
                "linux_install_journal_unavailable", "linux_install_journal_limit" -> "JOURNAL"
                "linux_install_helper_hash" -> "HELPER_HASH"
                "linux_install_proot_not_executable" -> "HELPER_NOT_EXECUTABLE"
                "linux_install_target_exists" -> "TARGET_EXISTS"
                "linux_install_unsupported_catalog_entry" -> "UNSUPPORTED"
                "linux_selection_admission_revoked", "linux_catalog_admission_revoked" -> "ADMISSION_REVOKED"
                else -> http.matchEntire(message.orEmpty())?.let { "HTTP_${it.groupValues[1]}" }
                    ?: if (error is IOException && error.cause == null) "IO" else null
            }
        }
    }
}
