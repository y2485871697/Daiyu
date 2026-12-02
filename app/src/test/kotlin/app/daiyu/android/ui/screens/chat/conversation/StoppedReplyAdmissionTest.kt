package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.mutableStateOf
import org.junit.Assert.*
import org.junit.Test

class StoppedReplyAdmissionTest {
    private val target = MarkdownTypingTarget(listOf(
        MarkdownTypingPart(MarkdownTypingSource("body", "prefix and suffix"), 17),
    ), 0, streaming = false, terminal = true)

    @Test fun stoppingWaitsForTheVisiblePublicationWithoutClaimingTheSuffixWasDrawn() {
        val publication = MarkdownPaintPublication()
        publication.active = true
        publication.start(target)
        val reveal = MarkdownReveal(target, mutableStateOf(MarkdownTypingFrame(target, 6)),
            exact = true, publication = publication)
        val owner = Any()
        assertTrue(reveal.settledAtVisibleFrontier())
        assertFalse(reveal.settled)
        publication.reserve(target, 0, 6)
        assertFalse(reveal.settledAtVisibleFrontier())
        publication.applied(target, "body", 6)
        publication.setPending(owner, true)
        assertFalse(reveal.settledAtVisibleFrontier())
        publication.setPending(owner, false)
        publication.inkPending(owner, true)
        assertFalse(reveal.settledAtVisibleFrontier())
        publication.inkPending(owner, false)
        assertTrue(reveal.settledAtVisibleFrontier())
        assertFalse("A stopped prefix is not a fully displayed source", reveal.settled)
        assertFalse(publication.settled(target))
    }

    @Test fun stoppingDoesNotAcceptAnOldProjectionOrAMissingTarget() {
        val frame = mutableStateOf(MarkdownTypingFrame(target, 6))
        assertFalse(MarkdownReveal(target, frame, exact = false).settledAtVisibleFrontier())
        assertFalse(MarkdownReveal(null, frame, exact = true).settledAtVisibleFrontier())
    }
}
