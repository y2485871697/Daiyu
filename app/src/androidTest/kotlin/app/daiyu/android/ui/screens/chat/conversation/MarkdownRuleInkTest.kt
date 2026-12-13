package app.daiyu.android.ui.screens.chat.conversation

import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import app.daiyu.android.MarkdownBlock
import app.daiyu.android.MarkdownParser
import app.daiyu.android.WiredActivityTestCase
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.ui.app.AgentAppTheme

class MarkdownRuleInkTest : WiredActivityTestCase() {
    protected override val requiresWindowDraw = true

    fun testStreamingInkContinuesAfterRuleWithoutScrolling() {
        val preceding = "The paragraph ends now."
        val following = "下一段"
        val blocks = MarkdownParser.parse("$preceding\n\n---\n\n$following")
        assertEquals(listOf(preceding.length, preceding.length + 1, preceding.length + 1 + following.length),
            markdownLeafEnds(blocks))
        assertEquals(MarkdownBlock.Rule, blocks[1])
        val text = markdownBlocksDisplayText(blocks)
        val boundaries = MarkdownTextBoundaries(text)
        val clearance = StreamingTextClearance()
        val ink = MarkdownInk(preceding.length)
        mainThread {
            activity.setContent {
                AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    SideEffect { clearance.update(null, null, 0, 0, 0, protect = false, clampToViewport = false) }
                    CompositionLocalProvider(LocalMarkdownInk provides ink, LocalStreamingTextClearance provides clearance) {
                        ParsedMessageMarkdown(text, blocks, visibleCharacters = text.length, generationComplete = false)
                    }
                }
            }
        }
        ui.mainClock.autoAdvance = false
        repeat(12) {
            awaitNativeWindowDraw(activity.window.decorView)
            var done = false
            mainThread {
                done = ink.position >= text.length
                if (!done) ink.advance(text, boundaries, text.length, .05)
            }
            if (done) {
                ui.onNodeWithText(following).assertIsDisplayed()
                return
            }
        }
        mainThread {
            fail("Ink stalled without a gesture: cursor=${ink.position}, precedingEnd=${preceding.length}, " +
                "ruleEnd=${preceding.length + 1}, canStep=${ink.canStep(text, text.length)}, admitted=${text.length}")
        }
    }
}
