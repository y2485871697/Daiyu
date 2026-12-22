package app.daiyu.android.domain

import org.junit.Assert.*
import org.junit.Test

class ReasoningRepetitionGuardTest {
    @Test fun catchesPeriodicReasoningRegardlessOfChunkBoundaries() {
        val text = "OK.\nWrite.\nNow.\nWriting.\nDONE.\n".repeat(800)
        for (chunkSize in listOf(1, 7, 511, 2048, text.length)) {
            val guard = ReasoningRepetitionGuard()
            assertTrue("chunk=$chunkSize", text.chunked(chunkSize).any { guard.append(it) })
        }
    }

    @Test fun catchesNonPeriodicMixturesOfTheSameShortLines() {
        val guard = ReasoningRepetitionGuard()
        val phrases = listOf("OK.", "Write.", "Writing.", "Now.", "DONE.")
        val random = java.util.Random(17)
        val text = (1..3000).joinToString("\n") { phrases[random.nextInt(phrases.size)] }
        assertTrue(guard.append(text))
    }

    @Test fun permitsLongDistinctReasoningAndOccasionalRepeatedHeadings() {
        val guard = ReasoningRepetitionGuard()
        repeat(5000) { index ->
            assertFalse(guard.append("Check.\nStep $index: new evidence ${index * 31} changes the result.\n"))
        }
    }

    @Test fun permitsShortRepetitionsAndWhitespaceOnly() {
        assertFalse(ReasoningRepetitionGuard().append("OK.\n".repeat(100)))
        assertFalse(ReasoningRepetitionGuard().append(" \n\t".repeat(4000)))
    }

    @Test fun resetRepresentsRealProgressAndRejectionIsStickyOtherwise() {
        val guard = ReasoningRepetitionGuard()
        repeat(10) {
            assertFalse(guard.append("OK.\n".repeat(800)))
            guard.reset()
        }
        assertTrue(guard.append("OK.\n".repeat(2000)))
        assertTrue(guard.append("new words"))
        guard.reset()
        assertFalse(guard.append("new evidence"))
    }

    @Test fun normalPrefixDoesNotTurnTinyRepetitiveSuffixIntoDegeneration() {
        val prefix = (1..1000).joinToString(" ") { "evidence-$it" }
        assertFalse(ReasoningRepetitionGuard().append(prefix + "\n" + "0\n".repeat(128)))
    }

    @Test fun rollbackRestoresPartialStrideAfterEvictionAndMultipleResets() {
        val guard = ReasoningRepetitionGuard()
        val prefix = (0..3000).joinToString(" ") { "item-$it" }.take(8192 + 137)
        assertFalse(guard.append(prefix))
        guard.beginBatch()
        assertFalse(guard.append("n")) // slides an already full window
        assertEquals(8192, guard.rollbackChars)
        repeat(3) {
            guard.reset()
            assertFalse(guard.append("correction-$it"))
        }
        assertTrue(guard.append("X".repeat(5000)))
        guard.finishBatch(committed = false)
        assertEquals(0, guard.rollbackChars)
        // First stride with a fully repetitive tail is 12800, not 8192+137+4096.
        assertFalse(guard.append("X".repeat(12800 - prefix.length - 1)))
        assertTrue(guard.append("X"))
        guard.beginBatch()
        guard.reset()
        guard.finishBatch(committed = false)
        assertTrue(guard.append("still rejected"))
    }

    @Test fun appendOnlyBatchTruncatesWithoutCopyAndCommitDoesNotKeepRollbackText() {
        val guard = ReasoningRepetitionGuard()
        guard.beginBatch()
        assertFalse(guard.append("a".repeat(4095)))
        guard.finishBatch(committed = true)
        guard.beginBatch()
        assertFalse(guard.append("different"))
        assertEquals(0, guard.rollbackChars)
        guard.finishBatch(committed = false)
        assertTrue(guard.append("a"))
        guard.beginBatch()
        guard.reset()
        assertEquals(4096, guard.rollbackChars)
        guard.finishBatch(committed = true)
        assertEquals(0, guard.rollbackChars)
        assertFalse(guard.append("fresh"))
    }

    @Test fun longStreamAndCumulativeCorrectionsKeepOnlyOneBoundedPreimage() {
        val guard = ReasoningRepetitionGuard()
        val source = (0..3000).joinToString(" ") { "step-$it" }
        assertFalse(guard.append(source))
        repeat(512) { batch ->
            guard.beginBatch()
            assertEquals(0, guard.rollbackChars)
            repeat(32) { assertFalse(guard.append("$batch/$it ")) }
            guard.reset()
            assertFalse(guard.append("$batch:$source"))
            assertEquals(8192, guard.rollbackChars)
            guard.finishBatch(committed = batch % 7 != 0)
            assertEquals(0, guard.rollbackChars)
        }
    }

    @Test fun giantDeltaIsCheckedBeforeItsWholeContentsAreRetained() {
        assertTrue(ReasoningRepetitionGuard().append("Write. ".repeat(150000)))
    }
}
