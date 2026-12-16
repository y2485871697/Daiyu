package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.daiyu.android.MarkdownParser
import app.daiyu.android.WiredActivityTestCase
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.ui.app.AgentAppTheme
import app.daiyu.android.ui.components.LocalConversationDrawerGestures

class MarkdownTableDrawerTest : WiredActivityTestCase() {
    override val requiresWindowDraw = true
    private lateinit var drawer: DrawerState
    private lateinit var page: ScrollState
    private val grid get() = ui.onNodeWithTag("markdown-table", useUnmergedTree = true)
    private val axis get() = grid.fetchSemanticsNode().config[SemanticsProperties.HorizontalScrollAxisRange]
    private var closed = 0f

    private fun mount(wide: Boolean = true) {
        val header = if (wide) "| A | B | C | D |" else "| A | B |"
        val rule = if (wide) "| --- | --- | --- | --- |" else "| --- | --- |"
        val source = "$header\n$rule\n" + List(5) { header }.joinToString("\n")
        val blocks = MarkdownParser.parse(source)
        mainThread {
            activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) {
                AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    Box(Modifier.safeDrawingPadding()) {
                        CompositionLocalProvider(LocalDensity provides Density(1f), LocalConversationDrawerGestures provides true) {
                            drawer = rememberDrawerState(DrawerValue.Closed)
                            page = rememberScrollState()
                            ModalNavigationDrawer(drawerContent = { Box(Modifier.size(180.dp, 400.dp)) },
                                drawerState = drawer, modifier = Modifier.size(310.dp, 400.dp)) {
                                Column(Modifier.verticalScroll(page)) {
                                    ParsedMessageMarkdown(source, blocks)
                                    Box(Modifier.size(300.dp, 600.dp))
                                }
                            }
                        }
                    }
                }
            }
        }
        awaitNodeTouchReady(grid)
        closed = ui.runOnIdle { drawer.currentOffset }
        assertTrue(closed < 0f)
        assertEquals(wide, axis.maxValue() > 0f)
    }

    private fun assertClosed() {
        ui.runOnIdle { assertEquals("drawer moved while the finger was down", closed, drawer.currentOffset, .5f) }
    }

    private fun openFromStart() {
        assertEquals(0f, axis.value(), .01f)
        grid.performTouchInput { swipeRight() }
        ui.runOnIdle { assertTrue("new right swipe should open the drawer", drawer.isOpen) }
        assertEquals(0f, axis.value(), .01f)
    }

    fun testTableThatFitsStillOpensDrawer() {
        mount(wide = false)
        openFromStart()
    }

    fun testReverseWithoutLiftingStaysInTable() {
        mount()
        grid.performTouchInput {
            down(Offset(width * .42f, center.y))
            moveTo(Offset(width * .10f, center.y), delayMillis = 50)
        }
        assertTrue(axis.value() > 0f)
        grid.performTouchInput {
            moveTo(Offset(width * .56f, center.y), delayMillis = 50)
            moveTo(Offset(width * .96f, center.y), delayMillis = 50)
        }
        assertClosed()
        assertEquals(0f, axis.value(), .01f)
        grid.performTouchInput { up() }
        openFromStart()
    }

    private fun returnToStart(fromEnd: Boolean) {
        mount()
        // The smoke emulator is 320 px wide. Use a real drag and stop before lifting
        // so that the next DOWN sees a settled column rather than an active fling.
        grid.performTouchInput {
            val end = Offset(width * (if (fromEnd) .10f else .60f), center.y)
            down(Offset(width * .90f, center.y))
            moveTo(end, delayMillis = 60)
            moveTo(end, delayMillis = 180)
            up()
        }
        ui.waitForIdle()
        val start = axis.value()
        val max = axis.maxValue()
        if (fromEnd) assertEquals(max, start, .01f)
        else assertTrue("start=$start max=$max", start > max * .25f && start < max * .75f)
        assertClosed()
        grid.performTouchInput {
            down(Offset(width * .04f, center.y))
            moveTo(Offset(width * .70f, center.y), delayMillis = 50)
            moveTo(Offset(width * .95f, center.y), delayMillis = 50)
        }
        assertClosed()
        assertEquals(0f, axis.value(), .01f)
        grid.performTouchInput { up() }
        openFromStart()
    }

    fun testFromMiddleRequiresNewDown() { returnToStart(fromEnd = false) }
    fun testFromFarEndRequiresNewDown() { returnToStart(fromEnd = true) }

    fun testCancelReleasesTable() {
        mount()
        grid.performTouchInput {
            down(center)
            moveTo(Offset(width * .2f, center.y), delayMillis = 50)
            moveTo(Offset(width * .85f, center.y), delayMillis = 50)
            cancel()
        }
        assertClosed()
        openFromStart()
    }

    fun testVerticalSwipeScrollsPageOnly() {
        mount()
        grid.performTouchInput { swipeUp() }
        ui.runOnIdle { assertTrue(page.value > 0) }
        assertClosed()
        assertEquals(0f, axis.value(), .01f)
    }
}
