package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.domain.delegation.*
import org.junit.Assert.*
import org.junit.Test

class SubAgentStatusRowsTest {
    private fun task() = ChildTaskRecord(ChildRunOwner("conversation", "run", "group", 1, "task-id", "answer"),
        "message", "logical-owner", 0, "profile", "prompt", display = ChildTaskDisplay("审查", "frozen-model", "冻结模型"))

    @Test fun roomKeepsExactOwnerPeerMessagesAndDoesNotTurnProgressIntoAConclusion() {
        val done = task().copy(originalRole = ChildModelRole.PEER, status = ChildTaskStatus.COMPLETED, text = "answer")
        val running = task().copy(originalRole = ChildModelRole.PEER, status = ChildTaskStatus.RUNNING,
            owner = done.owner.copy(generation = 2))
        val active = RetainedChildTask(running, false, false, false)
        val rows = peerExchanges("conversation", listOf(running, done, task().copy(owner = done.owner.copy(generation = 3)),
            done.copy(owner = done.owner.copy(conversationId = "other"))), listOf(active)) { "working" }
        assertEquals(listOf(done, running), rows.map { it.task })
        assertTrue(rows.first().status.completed)
        assertFalse(rows.last().status.completed)
        assertEquals("working", rows.last().progress)
        assertTrue(rows.last().canAppend)
        assertFalse(peerExchanges("conversation", listOf(running), emptyList()) { "" }.single().canAppend)
        assertFalse(peerExchanges("conversation", listOf(done.copy(assignedProfileId = "other")), emptyList()) { "" }.single().canAppend)
    }

    @Test fun missingLiveSnapshotDoesNotClaimRunningOrCompletion() {
        val record = ChildTaskRecord(ChildRunOwner("c", "r", "g", 1, "orphan", "a"), "p", "o", 0, "one", "task",
            status = ChildTaskStatus.RUNNING)
        val row = subAgentStatusRows(listOf(record), emptyList()).single()
        assertEquals("状态未确认", row.status); assertFalse(row.completed)
    }

    @Test fun savedItemKeyPreservesAllOwnerPartsWithoutDelimiterCollisions() {
        val owner = task().owner
        val keys = listOf(owner, owner.copy(conversationId = "other"), owner.copy(parentRunId = "other"),
            owner.copy(taskGroupId = "other"), owner.copy(generation = 2), owner.copy(childRunId = "other"),
            owner.copy(assistantMessageId = "other")).map(::subAgentStatusItemKey)
        assertEquals(7, keys.toSet().size)
        assertEquals(keys.first(), subAgentStatusItemKey(owner.copy()))
        assertNotEquals(subAgentStatusItemKey(owner.copy(conversationId = "a:b", parentRunId = "c")),
            subAgentStatusItemKey(owner.copy(conversationId = "a", parentRunId = "b:c")))
    }

    @Test fun frozenDisplayAndLiveControlStateMergeOnceByExactOwner() {
        val task = task().copy(status = ChildTaskStatus.RUNNING)
        val live = RetainedChildTask(task, stopRequested = false, settled = false, journalUnconfirmed = false,
            pauseState = ChildTaskPauseState.PAUSED)
        val row = subAgentStatusRows(listOf(task), listOf(live)).single()
        assertEquals(task.owner, row.owner)
        assertEquals("", row.model)
        assertEquals("审查", row.agent)
        assertEquals("已暂停", row.status)
        assertFalse(row.completed)
        assertEquals("状态未确认", subAgentStatusRows(listOf(task), listOf(live.copy(journalUnconfirmed = true))).single().status)
        assertEquals("停止中", subAgentStatusRows(listOf(task), listOf(live.copy(stopRequested = true))).single().status)
    }
    @Test fun contextLimitIsDistinctFromOrdinaryPauseAndKeepsResumeActionIdentity() {
        val task = task().copy(status = ChildTaskStatus.RUNNING)
        val live = RetainedChildTask(task, false, false, false, ChildTaskPauseState.PAUSED, contextLimited = true)
        val row = subAgentStatusRows(listOf(task), listOf(live)).single()
        assertEquals("上下文超限", row.status)
        assertTrue(row.contextLimited)
        assertEquals(subAgentStatusItemKey(task.owner), subAgentStatusItemKey(row.owner))
        assertFalse(subAgentStatusRows(listOf(task), listOf(live.copy(contextLimited = false))).single().contextLimited)
    }
    @Test fun poolQueueIsVisibleWithoutReplacingTheUsersPauseState() {
        val task = task().copy(status = ChildTaskStatus.RUNNING)
        val live = RetainedChildTask(task, false, false, false, queueState = ChildTaskQueueState.PENDING)
        assertEquals("排队中", subAgentStatusRows(listOf(task), listOf(live)).single().status)
        assertEquals("已暂停", subAgentStatusRows(listOf(task), listOf(live.copy(pauseState = ChildTaskPauseState.PAUSED))).single().status)
    }
    @Test fun historicalUnknownNeverBecomesRunningAndMissingModelIsNotGuessed() {
        val old = task().copy(status = ChildTaskStatus.UNKNOWN, display = null)
        val row = subAgentStatusRows(listOf(old), emptyList()).single()
        assertEquals("结果未知", row.status)
        assertEquals("", row.model)
        assertEquals("profile", row.agent)
        assertFalse(row.completed)
        assertTrue(subAgentStatusRows(emptyList(), emptyList()).isEmpty())
    }

    @Test fun requestedModelsKeepFirstRequestOrderAndNeverFollowAnotherTaskOrConfiguredSnapshot() {
        val task = task()
        val other = task.copy(owner = task.owner.copy(assistantMessageId = "other"))
        val rows = subAgentStatusRows(listOf(task, other), emptyList(),
            mapOf(task.owner to listOf("first-model", "second-model", "first-model")))
        assertEquals("first-model second-model", rows.first().model)
        assertEquals("", rows.last().model)
    }

    @Test fun knownFailureIsNotUnknownRunningOrCompleted() {
        val failed = task().copy(status = ChildTaskStatus.FAILED, detail = "provider rejected")
        val row = subAgentStatusRows(listOf(failed), emptyList()).single()
        assertEquals("失败", row.status); assertFalse(row.completed)
    }

}
