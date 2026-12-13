package app.daiyu.android.ui.screens.chat.conversation

import org.junit.Assert.*
import org.junit.Test

class CallCaptionRevealTest {
    @Test fun firstFinalSnapshotUsesTheConversationClockAndDrainsWithoutMoreNetworkEvents() {
        val caption = CallCaptionTypingState()
        val target = caption.update("字".repeat(500), true)
        assertEquals(0, target.start)
        val conversation = MarkdownTypingState(emptyList())
        val reference = checkNotNull(conversation.update(target.parts, 0, false, true, true, true))
        for (frame in 1..600) {
            val nanos = frame * 16_000_000L
            assertEquals(conversation.advance(reference, nanos), caption.advance(target, nanos))
            if (frame <= 64) assertEquals(frame, caption.visible(target))
        }
        assertEquals(500, caption.visible(target))
    }
    @Test fun completeDoesNotFlushAndRepeatedSnapshotDoesNotRestart() {
        val typing = CallCaptionTypingState()
        val streaming = typing.update("答".repeat(500), false)
        for (frame in 1..8) typing.advance(streaming, frame * 16_000_000L)
        val before = typing.visible(streaming)
        val final = typing.update("答".repeat(500), true)
        assertEquals(before, final.start)
        assertSame(final, typing.update("答".repeat(500), true))
        for (frame in 9..24) typing.advance(final, frame * 16_000_000L)
        assertTrue(typing.visible(final) < before + 22)
        assertTrue(typing.visible(final) < 500)
    }
    @Test fun correctionAndPauseNeverRevealTheWholeReplacementOrHiddenTime() {
        val typing = CallCaptionTypingState()
        var target = typing.update("旧".repeat(100), false)
        typing.advance(target, 1L); typing.advance(target, 16_000_001L)
        val shown = typing.visible(target)
        target = typing.update("新".repeat(100), true)
        assertEquals(shown, target.start)
        val beforePause = typing.advance(target, 32_000_001L)
        typing.pause(target)
        assertEquals(beforePause + 1, typing.advance(target, 10_000_000_001L))
        assertEquals("😀", "😀组合".take(MarkdownTextBoundaries("😀组合").end(1)))
    }
    @Test fun chineseNumberNormalizationReplacesTheExistingLineWithoutReplayingIt() {
        val caption = CallCaptionTypingState()
        val first = caption.update("讲个两千字故事", false)
        for (frame in 1..25) caption.advance(first, frame * 16_000_000L)
        assertEquals(first.total, caption.visible(first))
        val corrected = caption.update("讲个 2000 字故事。", true)
        // A normalized replacement plus punctuation is painted in place, not typed from zero.
        assertEquals("讲个 2000 字故事。".length, corrected.start)
        assertSame(corrected, caption.update("讲个 2000 字故事。", true))
        assertEquals(0, CallCaptionTypingState().update("下一轮", false).start)
    }

    @Test fun aCorrectionAfterThePaintedPrefixDoesNotRevealUnseenText() {
        val caption = CallCaptionTypingState()
        val first = caption.update("已经说过的开头，尚未显示的两千字故事", false)
        repeat(3) { caption.advance(first, (it + 1) * 16_000_000L) }
        val shown = caption.visible(first)
        assertTrue(shown in 1..5)
        val revised = caption.update("已经说过的开头，尚未显示的 2000 字故事", true)
        assertEquals(shown, revised.start)
    }

}
