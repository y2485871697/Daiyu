package app.daiyu.android

import android.content.Context
import app.daiyu.android.domain.*
import app.daiyu.android.media.video.MessageVideoOwner
import app.daiyu.android.media.video.MessageVideoReference
import app.daiyu.android.model.videos.MessageVideoInput
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class SupplementQueueStoreTest {
    private fun preferences() = RuntimeEnvironment.getApplication().getSharedPreferences("queue-${UUID.randomUUID()}", Context.MODE_PRIVATE)
    private fun entry(id: String, conversation: String = "conversation"): SupplementQueueStore.Entry {
        val row = Message(MessageId(id), ConversationId(conversation), RunId("run"), Message.USER_ROLE,
            listOf(MessageBlock.Text("user", "文件引用（未读取）：/workspace/a.txt\n目录引用（未读取）：/workspace/src")),
            RunStatus.COMPLETED, createdAt = 123)
        return SupplementQueueStore.Entry(MessageId("assistant"), row)
    }
    @Test fun durableQueueKeepsTextImagesVideosAndReferencesButReopenNeverAuthorizesReplay() {
        val preferences = preferences()
        val store = SupplementQueueStore(preferences)
        val base = entry("media")
        val image = MessageBlock.Image(MessageImageReference(MessageImageOwner("conversation", "media"),
            "00000000-0000-0000-0000-000000000001", "image/png", 4, "a".repeat(64), 1, 1))
        val owner = MessageVideoOwner("conversation", "media")
        val video = MessageVideoReference(owner, "00000000-0000-0000-0000-000000000002", "video/mp4", 12, "b".repeat(64), 1000, 2, 2)
        val full = base.copy(message = base.message.copy(blocks = base.message.blocks + image),
            videos = listOf(MessageVideoInput(owner, listOf(video))))
        store.add(full); store.add(entry("other", "other-conversation"))
        assertEquals(listOf(full), store.list(ConversationId("conversation")))
        assertEquals(full.videos, store.inputs(full.message))
        assertTrue(store.inputs(full.message.copy(runId = RunId("another"))).isEmpty())
        val restored = SupplementQueueStore(preferences)
        assertEquals(full.message, restored.list().first().message)
        assertEquals(full.videos.map { it.owner to it.references },
            restored.list().first().videos.map { it.owner to it.references })
        assertTrue(restored.list().all { it.state == SupplementQueueStore.State.INTERRUPTED })
        assertEquals(full.message, restored.remove(full.message.id)?.message)
        assertNull(restored.remove(full.message.id))
        assertEquals("other", SupplementQueueStore(preferences).list().single().message.id.value)
    }
    @Test fun queueStateDoesNotMutateContentAndRemovalDoesNotAffectOtherOwners() {
        val preferences = preferences()
        val store = SupplementQueueStore(preferences)
        val a = entry("a"); val b = entry("b")
        store.add(a); store.add(b)
        store.state(a.message.id, SupplementQueueStore.State.UNCONFIRMED)
        assertEquals(a.message, store.list().first().message)
        assertEquals(SupplementQueueStore.State.UNCONFIRMED, store.list().first().state)
        val restored = SupplementQueueStore(preferences).list()
        assertEquals(SupplementQueueStore.State.UNCONFIRMED, restored.first().state)
        assertEquals(SupplementQueueStore.State.INTERRUPTED, restored.last().state)
        assertEquals(b.message, restored.last().message)
        assertEquals(b, store.list().last())
        store.remove(a.message.id)
        assertEquals(listOf(b), store.list())
    }
    @Test fun duplicateIdentityCannotOverwriteFrozenContent() {
        val store = SupplementQueueStore(preferences()); val first = entry("one")
        store.add(first)
        try { store.add(first.copy(message = first.message.copy(blocks = listOf(MessageBlock.Text("user", "changed")))))
            fail("duplicate accepted") } catch (_: IllegalArgumentException) {}
        assertEquals(listOf(first), store.list())
    }
}
