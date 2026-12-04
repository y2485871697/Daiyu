package app.daiyu.android.diagnostics

import org.junit.Assert.*
import org.junit.Test

class HapticTraceTest {
    @Test fun scopedObserverDoesNotEnablePersistentDiagnosticsOrOutliveItsLease() {
        val enabled = RuntimeDiagnostics.enabled
        RuntimeDiagnostics.enabled = false
        val rows = mutableListOf<Pair<RuntimeDiagnostics.Code, Int>>()
        val observation = HapticTrace.observe { code, amount -> rows.add(code to amount) }
        try {
            HapticTrace.mark(RuntimeDiagnostics.Code.BEGIN, 3)
            assertEquals(listOf(RuntimeDiagnostics.Code.BEGIN to 3), rows)
            assertFalse(RuntimeDiagnostics.enabled)
            observation.close()
            HapticTrace.mark(RuntimeDiagnostics.Code.END)
            assertEquals(1, rows.size)
        } finally { observation.close(); RuntimeDiagnostics.enabled = enabled }
    }
}
