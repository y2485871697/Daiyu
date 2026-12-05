package app.daiyu.android.ui.screens.chat.conversation

import org.junit.Assert.*
import org.junit.Test

class RegenerationTailSpaceTest {
    private val user = ChatTurnUi.User("user", "question", listKey = "old-run:user")
    private val old = ChatTurnUi.Assistant("old", listKey = "old-run:answer")
    private val preview = ChatSubmissionPreview("attempt-1", replaceFromKey = old.listKey)
    private val heights = mutableMapOf(user.listKey to 50, old.listKey to 180)
    private val space = RegenerationTailSpace().apply { record(listOf(user, old)) }
    private fun reserve(turns: List<ChatTurnUi> = listOf(user), ticket: ChatSubmissionPreview? = preview,
        touch: Long = 0, navigation: Long? = 1, pendingGap: Int = 0) =
        space.clearance(turns, ticket, heights, 26, pendingGap, 400, touch, navigation)

    @Test fun hidingKeepsExactlyTheMeasuredReplyAndItsExistingGap() {
        assertEquals(206, reserve())
        assertTrue(space.holding)
        repeat(8) { assertEquals(206, reserve()) }
        assertEquals(180, reserve(pendingGap = 26))
        assertEquals("question", user.text)
    }

    @Test fun acceptedNewRunConsumesTheSameExtentWithoutDependingOnItsNewListKeys() {
        assertEquals(206, reserve())
        val acceptedUser = user.copy(listKey = "new-run:user")
        val accepted = ChatTurnUi.Assistant("accepted", listKey = "new-run:answer")
        val turns = listOf(acceptedUser, accepted)
        assertEquals(180, reserve(turns, preview.copy(settledAssistantId = accepted.id)))
        heights[accepted.listKey] = 70
        assertEquals(110, reserve(turns, null))
        heights[accepted.listKey] = 180
        assertEquals(0, reserve(turns, null))
        assertFalse(space.holding)
        heights[accepted.listKey] = 240
        assertEquals(0, reserve(turns, null))
    }

    @Test fun rejectionRestoresOriginalExtentAndTheSameTargetCanStartANewAttempt() {
        assertEquals(206, reserve())
        assertEquals(0, reserve(listOf(user, old), null))
        assertFalse(space.holding)
        space.record(listOf(user, old))
        assertEquals(206, reserve(ticket = preview.copy(key = "attempt-2")))
    }

    @Test fun readerGesturesAndExplicitNavigationReleaseOnlyTheHeldExtent() {
        assertEquals(206, reserve())
        space.captureAnchor(user.listKey, -7)
        assertEquals(0, reserve(touch = 1))
        assertNull(space.anchorKey)
        assertEquals(0, reserve(touch = 1))
        assertFalse(space.holding)
        val other = RegenerationTailSpace().apply { record(listOf(user, old)) }
        assertEquals(206, other.clearance(listOf(user), preview, heights, 26, 0, 400, 0, 1))
        assertEquals(0, other.clearance(listOf(user), preview, heights, 26, 0, 400, 0, 2))
    }

    @Test fun offscreenSuffixAndExactGroupedSourceKeepAViewportWithoutAnotherOwnersText() {
        val grouped = old.copy(sourceListKeys = listOf("source:0", "source:1"))
        val later = ChatTurnUi.User("later", "not displayed")
        val other = RegenerationTailSpace().apply { record(listOf(user, grouped, later)) }
        val ticket = preview.copy(replaceFromKey = "source:1")
        assertEquals(400, other.clearance(listOf(user), ticket, heights, 26, 0, 400, 0, 1))
        assertEquals(0, RegenerationTailSpace().apply { record(listOf(user, old)) }
            .clearance(listOf(user, old), preview.copy(replaceFromKey = "wrong-owner"), heights, 26, 0, 400, 0, 1))
    }

    @Test fun placeholderRetainsRemovedLazyKeyAndOriginalReadingAnchorAcrossRekey() {
        space.captureAnchor(user.listKey, -17)
        assertEquals(206, reserve())
        assertEquals(old.listKey, space.placeholderKey)
        assertEquals(user.listKey, space.anchorKey)
        assertEquals(user.id, space.anchorMessageId)
        assertEquals(-17, space.anchorOffset)
        assertEquals(206, reserve(listOf(user.copy(listKey = "new:user"))))
        assertEquals(user.id, space.anchorMessageId)
        assertEquals(0, reserve(listOf(user, old), null))
        assertNull(space.placeholderKey)
    }

    @Test fun editingFirstUserKeepsTheWholeSuffixWithoutAPrecedingMessage() {
        val edit = ChatSubmissionPreview("edit", "edited", user.listKey)
        val pending = ChatTurnUi.User("edit", "edited", pending = true)
        assertEquals(256, space.clearance(listOf(pending), edit, heights, 26, 0, 400, 0, 1))
        assertTrue(space.holding)
        assertEquals(user.listKey, space.placeholderKey)
        assertEquals(0, space.clearance(listOf(user, old), null, heights, 26, 0, 400, 0, 1))
    }

    @Test fun replacementAnchorsOnlyARetainedRowAndNeverTheRemovedTail() {
        assertEquals(listOf(user), space.retainedBefore(old.listKey))
        assertTrue(space.retainedBefore(user.listKey).isEmpty())
        assertTrue(space.retainedBefore("unknown").isEmpty())
        val grouped = old.copy(sourceListKeys = listOf("part:0", "part:1"))
        space.record(listOf(user, grouped, ChatTurnUi.User("later", "later")))
        assertEquals(listOf(user), space.retainedBefore("part:1"))
    }

}
