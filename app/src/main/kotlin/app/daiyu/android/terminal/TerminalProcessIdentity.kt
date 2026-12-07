package app.daiyu.android.terminal

import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.lang.reflect.InvocationTargetException

/** Fixed, non-sensitive diagnostics for process-identity reads. This never authorizes a signal. */
internal object TerminalProcessIdentity {
    internal data class StartRead(val value: String?, val failure: String?)

    fun pidFailure(process: Process): String = try {
        val value = Process::class.java.getMethod("pid").invoke(process) as? Long
        if (value != null && value > 0L) "pid_reader_inconsistent" else "pid_result_invalid"
    } catch (failure: Exception) {
        pidFailureCode(failure)
    } catch (failure: LinkageError) {
        pidFailureCode(failure)
    }

    fun pidFailureCode(failure: Throwable): String {
        val cause = unwrapInvocation(failure)
        return when (cause) {
            is NoSuchMethodException -> "pid_api_missing"
            is SecurityException, is IllegalAccessException -> "pid_api_access_denied"
            is UnsupportedOperationException -> "pid_api_unsupported"
            is LinkageError -> "pid_api_linkage_error"
            else -> "pid_api_invoke_failed"
        }
    }

    fun readStartToken(pid: Long): StartRead {
        if (pid <= 0L) return StartRead(null, "pid_invalid")
        return try {
            val token = startTokenFromStat(File("/proc/$pid/stat").readText())
                ?: return StartRead(null, "process_start_stat_malformed")
            StartRead(token, null)
        } catch (failure: SecurityException) {
            StartRead(null, "process_start_access_denied")
        } catch (failure: FileNotFoundException) {
            StartRead(null, "process_start_missing")
        } catch (failure: IOException) {
            StartRead(null, "process_start_read_failed")
        } catch (failure: Exception) {
            StartRead(null, "process_start_read_failed")
        } catch (failure: LinkageError) {
            StartRead(null, "process_start_linkage_error")
        }
    }

    fun startFailure(pid: Long): String = readStartToken(pid).failure ?: "process_start_reader_inconsistent"

    fun startFailureCode(failure: Throwable): String {
        val cause = unwrapInvocation(failure)
        return when (cause) {
            is SecurityException -> "process_start_access_denied"
            is FileNotFoundException -> "process_start_missing"
            is IndexOutOfBoundsException, is IllegalArgumentException -> "process_start_stat_malformed"
            is IOException -> "process_start_read_failed"
            is LinkageError -> "process_start_linkage_error"
            else -> "process_start_read_failed"
        }
    }

    internal fun startTokenFromStat(stat: String): String? {
        val commandEnd = stat.lastIndexOf(')')
        if (commandEnd < 0 || commandEnd + 1 >= stat.length) return null
        val fields = stat.substring(commandEnd + 1).trim().split(Regex("\\s+"))
        return fields.getOrNull(19)?.takeIf(String::isNotBlank)
    }

    private fun unwrapInvocation(failure: Throwable): Throwable {
        var current = failure
        while (current is InvocationTargetException && current.targetException != null) {
            current = current.targetException
        }
        return current
    }
}
