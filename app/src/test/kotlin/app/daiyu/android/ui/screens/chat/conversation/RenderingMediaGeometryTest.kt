package app.daiyu.android.ui.screens.chat.conversation

import org.junit.Assert.*
import org.junit.Test

class RenderingMediaGeometryTest {
    @Test fun shortStripsFitWhileLongOnesLeaveTheNextCardPartlyVisible() {
        val viewport = 264
        assertEquals(108, messageMediaStripWidth(1).coerceAtMost(viewport))
        assertEquals(224, messageMediaStripWidth(2).coerceAtMost(viewport))
        assertTrue(messageMediaStripWidth(3) > viewport)
        assertEquals(32, viewport - messageMediaStripWidth(2) - MESSAGE_MEDIA_GAP)
        assertEquals(2312, messageMediaStripWidth(20))
    }
}
