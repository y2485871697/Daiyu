package app.daiyu.android.ui.media

import app.daiyu.android.media.video.MessageVideoOwner
import app.daiyu.android.media.video.MessageVideoReference
import app.daiyu.android.ui.screens.chat.conversation.MessageThumbnailPrefetch
import app.daiyu.android.ui.screens.chat.conversation.MessageVideoUi
import java.util.UUID
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChatMediaPreviewVideoPrefetchTest {
    private fun video(): MessageVideoUi {
        val owner = MessageVideoOwner("chat", "message")
        return MessageVideoUi(owner, MessageVideoReference(owner, UUID.randomUUID().toString(),
            "video/mp4", 4, "a".repeat(64), 1_000, 32, 24))
    }

    @Test fun movingWindowKeepsIntersectingLoadsAndCancelsOnlyDepartedReferences() = runTest {
        val first = video(); val retained = video(); val next = video()
        val starts = mutableMapOf<MessageVideoUi, Int>()
        val cancelled = mutableSetOf<MessageVideoUi>()
        val prefetch = MessageThumbnailPrefetch<MessageVideoUi>(backgroundScope) { item ->
            starts[item] = (starts[item] ?: 0) + 1
            try { awaitCancellation() } finally { cancelled += item }
        }
        prefetch.update(listOf(first, retained)); runCurrent()
        prefetch.update(listOf(retained, next)); runCurrent()
        assertEquals(mapOf(first to 1, retained to 1, next to 1), starts)
        assertEquals(setOf(first), cancelled)
        prefetch.update(emptyList()); runCurrent()
        assertEquals(setOf(first, retained, next), cancelled)
    }

    @Test fun workAlreadyStartedOutsideViewportIsNotCancelledWhenItsRowEnters() = runTest {
        val entering = video(); val left = video(); val ahead = video()
        val starts = mutableListOf<MessageVideoUi>()
        val cancelled = mutableListOf<MessageVideoUi>()
        val prefetch = MessageThumbnailPrefetch<MessageVideoUi>(backgroundScope) { item ->
            starts += item
            try { awaitCancellation() } finally { cancelled += item }
        }
        prefetch.update(listOf(entering, left)); runCurrent()
        prefetch.update(listOf(ahead), visible = setOf(entering)); runCurrent()
        assertEquals(listOf(entering, left, ahead), starts)
        assertEquals(listOf(left), cancelled)
        prefetch.update(emptyList()); runCurrent()
        assertEquals(setOf(left, entering, ahead), cancelled.toSet())
    }

    @Test fun exactReferenceWindowIsDeduplicatedAndBounded() = runTest {
        val cap = MessageThumbnailPrefetch.MAX_PENDING
        val videos = List(cap + 2) { video() }
        val starts = mutableListOf<MessageVideoUi>()
        val prefetch = MessageThumbnailPrefetch<MessageVideoUi>(backgroundScope) { starts += it }
        prefetch.update(listOf(videos[0], videos[0]) + videos.drop(1)); runCurrent()
        assertEquals(videos.take(cap), starts)
        prefetch.update(videos.take(cap)); runCurrent()
        assertEquals(cap, starts.size)
    }
}
