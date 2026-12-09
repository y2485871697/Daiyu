package app.daiyu.android

import app.daiyu.android.storage.withVideoInputs
import app.daiyu.android.storage.inlineVideoInputs
import app.daiyu.android.domain.*
import org.junit.Assert.*
import org.junit.Test

class ControllerCompactedHistoryTest {
    @Test fun retainedSegmentsRepackWithoutRestoringArchivedPrefixOrDuplicatingVideoOwners() {
        val owner = Message(MessageId("assistant"), ConversationId("c"), RunId("r"), Message.ASSISTANT_ROLE,
            listOf(MessageBlock.Text("answer", "retained answer")), RunStatus.COMPLETED)
        val first = owner.copy(blocks = listOf(MessageBlock.Text("tool-round", "retained first segment")))
        val user = owner.copy(id = MessageId("video-user"), role = Message.USER_ROLE,
            blocks = listOf(MessageBlock.Text("question", "retained video question")))
        val logical = listOf(first, user, owner)
        val packed = retainedVideoModelRows(logical)
        assertEquals(1, packed.size)
        assertEquals(listOf(first.id, user.id, owner.id), packed.single().historySegments.map { it.messageId })
        assertEquals(logical, MessageHistory.expand(packed))
        val inputOwner = app.daiyu.android.media.video.MessageVideoOwner("c", user.id.value)
        val input = app.daiyu.android.model.videos.MessageVideoInput(inputOwner, listOf(
            app.daiyu.android.media.video.MessageVideoReference(inputOwner, "12345678-1234-1234-1234-123456789abc",
                "video/mp4", 42, "ab".repeat(32), 1000, 32, 24)))
        val expanded = MessageHistory.expand(retainedVideoModelRows(packed.map { it.withVideoInputs(listOf(input)) }))
        assertEquals(logical.map { it.withVideoInputs(listOf(input)) }, expanded)
        assertEquals(input.references, expanded.flatMap { it.inlineVideoInputs() }.flatMap { it.references })
    }
}
