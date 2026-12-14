package app.daiyu.android.pet

import app.daiyu.android.CommittedPetTransitions
import app.daiyu.android.domain.ConversationId
import app.daiyu.android.domain.Message
import app.daiyu.android.domain.MessageId
import app.daiyu.android.domain.RunId
import app.daiyu.android.domain.RunStatus
import app.daiyu.android.domain.runtime.ReplyAdmissionGate
import app.daiyu.android.subscribeCompletionToasts
import org.junit.Assert.assertEquals
import org.junit.Test

class CommittedPetTransitionsTest {
    private val source = CommittedPetTransitions()
    private val gate = ReplyAdmissionGate()
    private val owner = Any()
    private val a = ConversationId("a")
    private val b = ConversationId("b")
    private val toasts = mutableListOf<String>()

    private fun finish(id: ConversationId, run: String, status: RunStatus = RunStatus.COMPLETED) {
        val before = Message(MessageId(run), id, RunId(run), Message.ASSISTANT_ROLE, emptyList(), RunStatus.RUNNING)
        source.afterCommit(before, before.copy(status = status), "新会话")
    }

    @Test fun suppressOnlyTheVisibleConversationEvenWithoutPendingDraw() {
        source.subscribeCompletionToasts(gate, { "标题${it.value}" }) { toasts.add(it) }
        gate.surface(owner, a)
        finish(a, "1")
        finish(b, "2")
        gate.surface(owner, b)
        finish(b, "3")
        finish(a, "4")
        assertEquals(listOf("标题b•已完成", "标题a•已完成"), toasts)
    }

    @Test fun backgroundAndNonChatPagesShowAllIncludingLastSelectedAndRepeatRuns() {
        source.subscribeCompletionToasts(gate, { it.value }) { toasts.add(it) }
        gate.surface(owner, a)
        gate.detach(owner)
        finish(a, "1")
        finish(b, "2")
        finish(a, "3")
        gate.surface(owner, null)
        finish(b, "4")
        assertEquals(listOf("a•已完成", "b•已完成", "a•已完成", "b•已完成"), toasts)
    }

    @Test fun noReplayStopsFailuresOrTemporaryCallsAndTitleReadFailureUsesReceipt() {
        finish(a, "past")
        val lease = source.subscribeCompletionToasts(gate, { error("unavailable") }) { toasts.add(it) }
        finish(a, "1", RunStatus.FAILED)
        finish(a, "2", RunStatus.INTERRUPTED)
        finish(a, "3", RunStatus.STOPPED)
        finish(ConversationId("voice-call-temp"), "4")
        assertEquals(emptyList<String>(), toasts)
        finish(a, "5")
        lease.cancel()
        finish(b, "6")
        assertEquals(listOf("新会话•已完成"), toasts)
    }
}
