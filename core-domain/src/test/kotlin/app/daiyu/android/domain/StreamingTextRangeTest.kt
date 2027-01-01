package app.daiyu.android.domain

import org.junit.Assert.assertEquals
import org.junit.Test

class StreamingTextRangeTest {
    @Test fun correctionsUseTheSameUtf16AndWhitespaceBoundaries() {
        val values = listOf("", "a", "a \t\n", "a\uD800", "a\uD800\uDC01", "a\uD800\uDC02 ",
            "a\uDC00", "a\u2003", "a\u00a0", "a\u0000", "a文", "a".repeat(100000))
        for (before in values) for (after in values) {
            val prefix = after.commonPrefixWith(before)
            assertEquals(prefix.length, after.streamPrefixLength(before))
            assertEquals(after.substring(prefix.length).isNotBlank(), after.streamProgressSince(before))
        }
    }

    @Test fun offsetFeedsExactlyTheSameGuardIncludingRollback() {
        val original = ReasoningRepetitionGuard()
        val ranged = ReasoningRepetitionGuard()
        for (commit in listOf(false, true)) {
            original.beginBatch(); ranged.beginBatch()
            for (delta in listOf("", "  ", "xy".repeat(1000), "xy".repeat(1500), "z")) {
                assertEquals(original.append(delta), ranged.appendFrom("ignored" + delta, 7))
            }
            original.finishBatch(commit); ranged.finishBatch(commit)
        }
    }
}
