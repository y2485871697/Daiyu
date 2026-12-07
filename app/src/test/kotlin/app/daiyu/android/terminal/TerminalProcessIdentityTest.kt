package app.daiyu.android.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.lang.reflect.InvocationTargetException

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
}
