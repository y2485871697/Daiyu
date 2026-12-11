package app.daiyu.android.ui.screens.chat.conversation

import org.junit.Assert.*
import org.junit.Test

class MessageMediaLayoutTest {
    private fun near(expected: Float, actual: Float) = assertEquals(expected, actual, 0.01f)

    @Test fun longTextAndEveryNonMediaSourceAreHardGroupingBarriers() {
        // false may be long text, blank text, a tool, or a thought: none is filtered out.
        val media = listOf(false, true, true, false, true, false, false, true, true, false)
        val ranges = messageContentRanges(media)
        assertEquals(listOf(0..0, 1..2, 3..3, 4..4, 5..5, 6..6, 7..8, 9..9), ranges)
        assertEquals(media.indices.toList(), ranges.flatMap { it.toList() })
        val longText = "正文正常展开，不以窄图片作为气泡宽度。".repeat(500)
        val sources = listOf(longText, "image", longText, "image", "image", "tool", "thought", longText)
        val grouped = messageContentRanges(sources.map { it == "image" })
        assertEquals(sources, grouped.flatMap { range -> range.map { sources[it] } })
        assertEquals(listOf(0..0, 1..1, 2..2, 3..4, 5..5, 6..6, 7..7), grouped)
        assertTrue(messageContentRanges(emptyList()).isEmpty())
    }

    @Test fun oneToTwentyCardsKeepTheirFixedSizeAndGap() {
        assertEquals(108, MESSAGE_MEDIA_WIDTH)
        assertEquals(144, MESSAGE_MEDIA_HEIGHT)
        assertEquals(8, MESSAGE_MEDIA_GAP)
        assertEquals(0, messageMediaStripWidth(0))
        for (count in 1..20) {
            assertEquals(108 * count + 8 * (count - 1), messageMediaStripWidth(count))
        }
    }
}
