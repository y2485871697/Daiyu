package app.daiyu.android.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import java.io.FileNotFoundException
import java.lang.reflect.InvocationTargetException
import java.nio.file.Files

class TerminalProcessIdentityTest {
    @Test fun pidFailuresUseStableCodesWithoutExceptionText() {
        assertEquals("pid_api_missing", TerminalProcessIdentity.pidFailureCode(NoSuchMethodException("private detail")))
        assertEquals(
            "pid_api_unsupported",
            TerminalProcessIdentity.pidFailureCode(InvocationTargetException(UnsupportedOperationException("private detail")))
        )
        assertEquals("pid_api_access_denied", TerminalProcessIdentity.pidFailureCode(SecurityException("private detail")))
        assertEquals("pid_api_invoke_failed", TerminalProcessIdentity.pidFailureCode(IllegalStateException("private detail")))
    }

    @Test fun processStartTokenParserUsesField22AfterTheLastCommandParenthesis() {
        val fields = (listOf("S") + (1..18).map { "field$it" } + "start-token").joinToString(" ")
        assertEquals("start-token", TerminalProcessIdentity.startTokenFromStat("321 (name ) containing parens) $fields"))
        assertNull(TerminalProcessIdentity.startTokenFromStat("malformed stat"))
    }

    @Test fun parentPidParserUsesField4AfterTheLastCommandParenthesis() {
        assertEquals(8087L, TerminalProcessIdentity.parentPidFromStat("32207 (sh (x)) S 8087 32207 0"))
        assertNull(TerminalProcessIdentity.parentPidFromStat("malformed stat"))
    }

    @Test fun shellReportIsAcceptedOnlyForACompleteLineFromADirectChild() {
        val dir = Files.createTempDirectory("pid-report").toFile()
        try {
            val report = File(dir, "job.pid")
            val stats = mapOf(32207L to "32207 (sh) S 8087 32207 0", 41L to "41 (sh) S 1 41 0")
            val stat = { pid: Long -> stats[pid] ?: throw FileNotFoundException("gone") }
            fun read() = TerminalProcessIdentity.readShellReport(report, 8087L, stat)
            assertEquals("shell_pid_unreported", read().failure)
            report.writeText("32207")
            assertEquals("shell_pid_unreported", read().failure)
            report.writeText("32207\n")
            assertEquals(TerminalProcessIdentity.PidRead(32207L, null), read())
            report.writeText("41\n")
            assertEquals("shell_pid_not_direct_child", read().failure)
            report.writeText("99\n")
            assertEquals("shell_pid_exited", read().failure)
            report.writeText("-3\n")
            assertEquals("shell_pid_malformed", read().failure)
            report.writeText("1".repeat(40) + "\n")
            assertEquals("shell_pid_malformed", read().failure)
        } finally { dir.deleteRecursively() }
    }
}
