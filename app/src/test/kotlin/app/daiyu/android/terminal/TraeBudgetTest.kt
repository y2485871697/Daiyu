package app.daiyu.android.terminal

import com.example.traework2api.CancelSignal
import org.junit.Assert.*
import org.junit.Test

class TraeBudgetTest {
    @Test fun internalRetriesAndFallbackShareThreeSlots() {
        val waits = mutableListOf<Long>()
        val attempts = TraeBridge.Attempts(CancelSignal(), 0) { waits.add(it); false }
        assertTrue(attempts.next(null))
        assertTrue(attempts.next("agent:http:503"))
        assertTrue(attempts.next("agent:4011_denied"))
        assertFalse(attempts.next("interrupted"))
        assertTrue(attempts.denied)
        assertEquals(3, attempts.used)
        assertEquals(2, waits.size)
        assertTrue(waits[0] in 400L..600L && waits[1] in 1200L..1400L)
    }

    @Test fun accountChangeDoesNotResetBudgetAndCancelInterruptsWait() {
        val attempts = TraeBridge.Attempts(CancelSignal(), 2) { assertTrue(it in 1200L..1400L); false }
        assertTrue(attempts.next(null))
        assertFalse(attempts.next("agent:empty"))
        val cancel = CancelSignal()
        val other = TraeBridge.Attempts(cancel, 1) { true }
        assertFalse(other.next(null))
        assertTrue(cancel.isCancelled)
        assertEquals(1, other.used)
        assertFalse(other.next("agent:http:503"))
    }

    @Test fun rejectAccountIndependentErrorsAndDistinguishBusyFromRate() {
        for (error in listOf("4011", "4011_denied", "content_security", "image_invalid", "bad_model", "http:400")) {
            assertEquals("error:rejected\n", TraeBridge.terminalFrame("agent:$error"))
        }
        for (error in listOf("429", "3004", "4017")) assertEquals("error:rate\n", TraeBridge.terminalFrame("agent:$error"))
        for (error in listOf("4008", "1008")) assertEquals("error:quota\n", TraeBridge.terminalFrame("agent:$error"))
        assertEquals("error:busy\n", TraeBridge.terminalFrame("agent:queue_timeout"))
        assertEquals("error:cancelled\n", TraeBridge.terminalFrame("cancelled"))
        assertTrue(TraeBridge.transient("agent:http:507"))
        assertTrue(TraeBridge.transient("agent:exception:IOException"))
        assertFalse(TraeBridge.allowFallback(true, false, "agent:http:503"))
        assertFalse(TraeBridge.allowFallback(false, true, "agent:http:503"))
    }
}
