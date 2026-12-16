package app.daiyu.android.terminal.install

import android.content.Context
import app.daiyu.android.domain.ConversationId
import app.daiyu.android.domain.tools.TaskAuthorization
import app.daiyu.android.terminal.AndroidPtyHost
import app.daiyu.android.terminal.PtyRunOwner
import app.daiyu.android.terminal.PtyStartupFailure
import app.daiyu.android.terminal.TerminalConfiguration
import java.io.File
import java.util.UUID

/** Retains the process/cleanup capability. UNKNOWN is not a cleanup or publication receipt. */
class LinuxInstallProbeUnknown internal constructor(
    internal val retainedResource: Any,
    cause: Throwable? = null,
) : IllegalStateException("linux_install_probe_unknown_retained", cause)

internal data class InstallProbeSnapshot(val waitStatus: Int?, val stdout: String,
    val totalBytes: Int, val truncated: Boolean, val unknown: Boolean, val error: String? = null,
    val adoptedScope: Boolean = false)
internal interface InstallProbeSession : AutoCloseable {
    fun snapshot(): InstallProbeSnapshot
    fun awaitTermination(timeoutMillis: Long): Boolean
}

internal fun installProbeUnknown(value: org.json.JSONObject, rootScoped: Boolean): Boolean {
    val waitingForDrain = rootScoped && value.optString("state") == "unknown" &&
        value.optBoolean("leader_exited") && value.has("wait_status") && !value.isNull("wait_status") &&
        value.has("error") && value.isNull("error")
    return !value.optBoolean("ok") || (value.optString("state") == "unknown" && !waitingForDrain)
}

/** Dedicated one-command PTY, NOT another TerminalUiOwner or a selected terminal session. */
class AndroidLinuxInstallProbeRunner internal constructor(
    private val launch: (TerminalConfiguration) -> InstallProbeSession,
    private val timeoutMillis: Long = 15_000,
) : LinuxInstallProbeRunner {
    constructor(context: Context) : this({ configuration -> openAndroid(context.applicationContext, configuration) })

    override fun run(configuration: TerminalConfiguration, command: String,
                     cancellation: LinuxInstallCancellation): LinuxProbeResult {
        require(command == "id -u" && configuration.backend == "linux" && !configuration.root)
        cancellation.check()
        val session = try { launch(configuration) }
        catch (failure: PtyStartupFailure) {
            val confirmed = runCatching { failure.cleanup.awaitTermination(1000) }.getOrDefault(false)
            if (confirmed) throw IllegalStateException("linux_install_probe_start_failed", failure)
            throw LinuxInstallProbeUnknown(failure.cleanup, failure)
        }
        val cancelHook = cancellation.register { session.close() }
        var confirmed = false
        var last: InstallProbeSnapshot? = null
        try {
            val deadline = System.nanoTime() + timeoutMillis * 1_000_000L
            while (System.nanoTime() < deadline) {
                val state = session.snapshot().also { last = it }
                cancellation.trace?.probeSnapshot(state)
                check(!state.unknown && !state.truncated && state.totalBytes <= 4096) {
                    "linux_install_probe_protocol_or_output"
                }
                if (state.waitStatus != null && session.awaitTermination(100)) {
                    confirmed = true
                    cancellation.check()
                    val status = state.waitStatus
                    // waitpid raw status, not an exit code guessed from stdout.
                    check((status and 0x7f) == 0) { "linux_install_probe_signalled" }
                    return LinuxProbeResult((status ushr 8) and 0xff, state.stdout)
                }
                cancellation.check()
                Thread.sleep(20)
            }
            error("linux_install_probe_timeout")
        } catch (failure: Exception) {
            runCatching { session.close() }
            if (!confirmed) {
                // A captured wait status AND acknowledged helper termination are both required.
                // Closing the session fences reads; never turn a missing status into exit zero.
                confirmed = last?.let { !it.unknown && it.waitStatus != null } == true &&
                    runCatching { session.awaitTermination(1000) }.getOrDefault(false)
            }
            if (!confirmed) throw LinuxInstallProbeUnknown(session, failure)
            throw failure
        } finally {
            cancelHook.close()
            if (confirmed) runCatching { session.close() }
        }
    }

    companion object {
        private fun openAndroid(context: Context, configuration: TerminalConfiguration): InstallProbeSession {
            val linux = requireNotNull(configuration.linux)
            val id = UUID.randomUUID().toString()
            val authorization = TaskAuthorization("linux-install-probe", id)
            val owner = PtyRunOwner(ConversationId("linux-install-probe"), authorization, "install-probe", id)
            val scope = linux.rootScope
            val cwd = requireNotNull(configuration.workingDirectory)
            val journal = File(context.filesDir, "linux-install-probe-journal")
            val session = if (scope == null) AndroidPtyHost.open(context, owner,
                linux.shellArgv + listOf("-c", "id -u"), linux.environment, cwd, journal, id)
            else {
                check(scope.identityProbe && linux.shellArgv == scope.guestArgv()) { "linux_install_probe_launch_mismatch" }
                app.daiyu.android.terminal.PtyRunSession.openRootScope(owner, AndroidPtyHost.helper(context),
                    scope, linux.environment, cwd, journal, id)
            }
            return object : InstallProbeSession {
                override fun snapshot(): InstallProbeSnapshot {
                    val value = session.read(authorization, 0, 4096)
                    return InstallProbeSnapshot(if (value.has("wait_status") && !value.isNull("wait_status"))
                        value.getInt("wait_status") else null, value.optString("stdout"),
                        value.optInt("total_bytes"), value.optBoolean("log_truncated"),
                        installProbeUnknown(value, rootScoped = scope != null), value.optString("error"),
                        value.optBoolean("adopted_scope"))
                }
                override fun awaitTermination(timeoutMillis: Long) = session.awaitTermination(timeoutMillis)
                override fun close() = session.close()
            }
        }
    }
}
