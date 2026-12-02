package app.daiyu.android.domain

import app.daiyu.android.domain.runtime.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

class RunnerSupplementAdmissionTest {
    private val initial = Message(MessageId("answer"), ConversationId("conversation"), RunId("run"), Message.ASSISTANT_ROLE, emptyList(), RunStatus.RUNNING)
    private fun user(id: String) = initial.copy(id = MessageId(id), role = Message.USER_ROLE,
        blocks = listOf(MessageBlock.Text("user", id)), status = RunStatus.COMPLETED)
    private class Runtime : AtomicSupplementRuntimeStore {
        @Volatile var latest: RunCheckpoint? = null
        val admissions = CopyOnWriteArrayList<RunCheckpoint>()
        var before: () -> Unit = {}
        override fun commitCheckpoint(checkpoint: RunCheckpoint) { latest = checkpoint }
        override fun commitSupplement(checkpoint: RunCheckpoint, supplement: Message) {
            before(); admissions.add(checkpoint); latest = checkpoint
        }
        override fun reconcileCheckpoint(checkpoint: RunCheckpoint): RunCheckpoint = error("no recovery")
        override fun readCommittedCheckpoint(checkpoint: RunCheckpoint) = latest
    }
    private inner class Fixture(val runtime: Runtime = Runtime(), val answer: Message = initial,
        val pauseOnFirst: Boolean = true, val gate: ReplyAdmissionGate? = null) : AutoCloseable {
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val opens = AtomicInteger()
        val cancels = AtomicInteger()
        val results = LinkedBlockingQueue<SupplementAdmission>()
        val histories = CopyOnWriteArrayList<List<Message>>()
        val runner: ChatRunner
        val task: FutureTask<Message>
        init {
            runner = ChatRunner(ModelPort { history ->
                histories.add(MessageHistory.expand(history)); val first = opens.incrementAndGet() == 1
                object : ModelSession {
                    override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                        if (first) {
                            if (pauseOnFirst) runner.pause()
                            else {
                                firstStarted.countDown()
                                check(releaseFirst.await(5, TimeUnit.SECONDS))
                                sink(ModelEvent.TextFinal("body", "before steering"))
                            }
                        } else sink(ModelEvent.TextFinal("body", "done"))
                    }
                    override fun cancel() { cancels.incrementAndGet(); releaseFirst.countDown() }
                }
            }, object : ConversationStore { override fun save(message: Message) {} }, BatteryTool { "ok" }, RunnerOptions(runtimeStore = runtime, replyAdmission = gate)) {}
            task = FutureTask { runner.run(answer, listOf(user("original"))) }
            Thread(task).apply { isDaemon = true; start() }
            if (pauseOnFirst) {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while ((runtime.latest?.phase != ExecutionPhase.PAUSED || runner.state().phase != ExecutionPhase.PAUSED) && System.nanoTime() < deadline) Thread.yield()
                assertEquals(ExecutionPhase.PAUSED, runtime.latest?.phase)
            } else assertTrue(firstStarted.await(5, TimeUnit.SECONDS))
        }
        fun offer(id: String) = runner.admitSupplement(user(id), results::add)
        fun result() = checkNotNull(results.poll(5, TimeUnit.SECONDS))
        override fun close() { runner.stop(); task.get(5, TimeUnit.SECONDS) }
    }
    @Test fun cancellationRemovesOnlyWaitingMessageWithoutCancellingTransportOrOpeningAnotherRun() {
        Fixture(pauseOnFirst = false).use { f ->
            assertTrue(f.offer("one")); assertTrue(f.offer("cancelled")); assertTrue(f.offer("two"))
            assertTrue(f.runner.cancelSupplement(MessageId("cancelled")))
            assertEquals(SupplementAdmission.Rejected(MessageId("cancelled")), f.result())
            assertFalse(f.runner.cancelSupplement(MessageId("cancelled")))
            assertEquals(0, f.cancels.get()); assertEquals(1, f.opens.get())
            f.releaseFirst.countDown()
            assertEquals(SupplementAdmission.Accepted(MessageId("one")), f.result())
            assertEquals(SupplementAdmission.Accepted(MessageId("two")), f.result())
            assertEquals(RunStatus.COMPLETED, f.task.get(5, TimeUnit.SECONDS).status)
            assertEquals(2, f.opens.get())
            assertEquals(listOf("original", "one", "two"), f.histories.last().filter { it.role == Message.USER_ROLE }.map { it.id.value })
            assertFalse(f.runner.cancelSupplement(MessageId("one")))
            assertEquals(initial.runId, f.histories.last().last().runId)
        }
    }

    @Test fun queuedUserWaitsForExactDisplayReceiptBeforeCommitOrNextOpen() {
        val gate = ReplyAdmissionGate().apply { surface(Any(), initial.conversationId) }
        Fixture(pauseOnFirst = false, gate = gate).use { f ->
            assertTrue(f.offer("queued"))
            f.releaseFirst.countDown()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (gate.target() == null && System.nanoTime() < deadline) Thread.yield()
            val target = checkNotNull(gate.target())
            assertEquals(1, f.opens.get())
            assertTrue(f.runtime.admissions.isEmpty())
            assertTrue(f.results.isEmpty())
            assertFalse(f.task.isDone)
            assertFalse(gate.complete(target.revision - 1))
            assertTrue(gate.complete(target.revision))
            assertEquals(SupplementAdmission.Accepted(MessageId("queued")), f.result())
            assertEquals(RunStatus.COMPLETED, f.task.get(5, TimeUnit.SECONDS).status)
            assertEquals(2, f.opens.get())
            assertEquals(1, f.runtime.admissions.size)
        }
    }

    @Test fun cancellingLastQueuedUserWhileDisplayWaitsDoesNotHoldTheRun() {
        val gate = ReplyAdmissionGate().apply { surface(Any(), initial.conversationId) }
        Fixture(pauseOnFirst = false, gate = gate).use { f ->
            assertTrue(f.offer("withdrawn"))
            f.releaseFirst.countDown()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (gate.target() == null && System.nanoTime() < deadline) Thread.yield()
            assertNotNull(gate.target())
            assertTrue(f.runner.cancelSupplement(MessageId("withdrawn")))
            assertEquals(SupplementAdmission.Rejected(MessageId("withdrawn")), f.result())
            assertEquals(RunStatus.COMPLETED, f.task.get(5, TimeUnit.SECONDS).status)
            assertTrue(f.runtime.admissions.isEmpty())
            assertEquals(1, f.opens.get())
        }
    }

    @Test fun imageOnlySupplementKeepsOwnedReferenceAndForeignImageIsRejected() {
        Fixture(pauseOnFirst = false).use { f ->
            val image = MessageImageReference(MessageImageOwner(initial.conversationId.value, "image"),
                "00000000-0000-0000-0000-000000000001", "image/png", 4, "a".repeat(64), 1, 1)
            val message = user("image").copy(blocks = listOf(MessageBlock.Image(image)))
            assertFalse(f.runner.admitSupplement(message.copy(id = MessageId("foreign")), f.results::add))
            assertEquals(SupplementAdmission.Rejected(MessageId("foreign")), f.result())
            assertTrue(f.runner.admitSupplement(message, f.results::add))
            f.releaseFirst.countDown()
            assertEquals(SupplementAdmission.Accepted(message.id), f.result())
            assertEquals(RunStatus.COMPLETED, f.task.get(5, TimeUnit.SECONDS).status)
            assertEquals(listOf(MessageBlock.Image(image)), f.histories.last().single { it.id == message.id }.blocks)
            assertEquals(listOf(message), f.runtime.admissions.single().supplements)
        }
    }

    @Test fun cancellationCannotWithdrawMessageAlreadyInsideAtomicCommit() {
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val runtime = Runtime().apply { before = { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) } }
        Fixture(runtime).use { f ->
            try {
                assertTrue(f.offer("committing")); assertTrue(entered.await(5, TimeUnit.SECONDS))
                assertFalse(f.runner.cancelSupplement(MessageId("committing")))
                release.countDown()
                assertEquals(SupplementAdmission.Accepted(MessageId("committing")), f.result())
                assertEquals(1, runtime.admissions.size)
            } finally { release.countDown() }
        }
    }

    @Test fun pausedCommitPrecedesAcceptanceAndAutomaticResumeConsumesOnce() {
        Fixture().use { f ->
            assertTrue(f.offer("added")); assertEquals(SupplementAdmission.Accepted(MessageId("added")), f.result())
            assertEquals(listOf(user("added")), f.runtime.admissions.single().supplements)
            assertEquals(RunStatus.COMPLETED, f.task.get(5, TimeUnit.SECONDS).status)
            assertFalse(f.runner.resume()); assertEquals(2, f.opens.get())
            assertEquals(listOf("original", "added"), f.histories.last().filter { it.role == Message.USER_ROLE }.map { it.id.value })
        }
    }
    @Test fun steeringWaitsForCurrentSampleAndKeepsOriginalRun() {
        Fixture(pauseOnFirst = false).use { f ->
            assertEquals(ExecutionPhase.STREAMING, f.runner.state().phase)
            assertTrue(f.offer("added"))
            assertEquals(0, f.cancels.get())
            assertTrue(f.results.isEmpty()); assertEquals(1, f.opens.get())
            f.releaseFirst.countDown()
            assertEquals(SupplementAdmission.Accepted(MessageId("added")), f.result())
            val completed = f.task.get(5, TimeUnit.SECONDS)
            assertEquals(initial.id, completed.id); assertEquals(initial.runId, completed.runId)
            assertEquals(RunStatus.COMPLETED, completed.status); assertEquals(2, f.opens.get())
            assertEquals(listOf("before steering", "done"), completed.blocks.filterIsInstance<MessageBlock.Text>().map { it.text })
            assertEquals(listOf("original", "answer", "added"), f.histories.last().map { it.id.value })
            assertEquals(listOf("original", "added"), f.histories.last().filter { it.role == Message.USER_ROLE }.map { it.id.value })
            assertEquals(1, f.runtime.admissions.size); assertTrue(f.results.isEmpty())
        }
    }
    @Test fun steeringDuringToolsCommitsOnlyAfterEveryReceiptAndDoesNotReplayTools() {
        val runtime = Runtime()
        val admissions = mutableListOf<SupplementAdmission>()
        val calls = listOf("a", "b").map { ToolInvocation(ToolCallId(it), "read", "{}") }
        var opens = 0
        var batches = 0
        lateinit var runner: ChatRunner
        val model = ModelPort { history ->
            val first = ++opens == 1
            if (!first) {
                assertEquals(listOf(SupplementAdmission.Accepted(MessageId("added"))), admissions)
                val rows = MessageHistory.expand(history)
                assertEquals(listOf("original", "answer", "added"), rows.map { it.id.value })
                val tools = rows[1].blocks.filterIsInstance<MessageBlock.Tool>()
                assertEquals(calls, tools.map { it.invocation })
                assertEquals(listOf("a", "b"), tools.map { it.result })
            }
            object : ModelSession {
                override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                    assertTrue(outputs.isEmpty())
                    if (first) calls.forEach { sink(ModelEvent.ToolReady(it)) }
                    else sink(ModelEvent.TextFinal("answer", "done"))
                }
                override fun cancel() = Unit
            }
        }
        runner = ChatRunner(model, object : ConversationStore { override fun save(message: Message) {} },
            BatteryTool { error("batch only") }, RunnerOptions(runtimeStore = runtime,
                batchExecutor = BatchToolExecutor { _, invocations, _ ->
                    batches++
                    assertEquals(calls, invocations)
                    assertTrue(runner.admitSupplement(user("added"), admissions::add))
                    assertTrue(admissions.isEmpty()); assertTrue(runtime.admissions.isEmpty())
                    assertEquals(1, opens)
                    invocations.map { ToolOutput(it.id, it.id.value) }
                })) {}
        val result = runner.run(initial, listOf(user("original")))
        assertEquals(RunStatus.COMPLETED, result.status)
        assertEquals(1, batches); assertEquals(2, opens)
        assertEquals(1, runtime.admissions.size)
    }
    @Test fun blockedCommitDoesNotAcceptEarlyOrBlockStop() {
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val runtime = Runtime().apply { before = { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) } }
        Fixture(runtime).use { f ->
            try {
                assertTrue(f.offer("added")); assertTrue(entered.await(5, TimeUnit.SECONDS)); assertTrue(f.results.isEmpty())
                val stopped = FutureTask { f.runner.stop() }; Thread(stopped).start(); stopped.get(1, TimeUnit.SECONDS)
                assertTrue(f.results.isEmpty()); release.countDown()
                assertEquals(SupplementAdmission.Accepted(MessageId("added")), f.result())
                assertEquals(RunStatus.STOPPED, f.task.get(5, TimeUnit.SECONDS).status); assertEquals(1, f.opens.get())
            } finally { release.countDown() }
        }
    }
    @Test fun failureIsUnconfirmedWithoutResumeOrRecovery() {
        val runtime = Runtime().apply { before = { throw IllegalStateException("write failed") } }
        Fixture(runtime).use { f ->
            assertTrue(f.offer("added")); assertEquals(SupplementAdmission.Unconfirmed(MessageId("added")), f.result())
            assertEquals(RunStatus.FAILED, f.task.get(5, TimeUnit.SECONDS).status)
            assertEquals(1, f.opens.get()); assertTrue(runtime.admissions.isEmpty()); assertTrue(f.results.isEmpty())
        }
    }
    @Test fun secondProposalDuringWriteHasItsOwnCommitAndReceipt() {
        val entered = CountDownLatch(1); val release = CountDownLatch(1); val writes = AtomicInteger()
        val runtime = Runtime().apply { before = { if (writes.incrementAndGet() == 1) { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) } } }
        Fixture(runtime).use { f ->
            try {
                assertTrue(f.offer("one")); assertTrue(entered.await(5, TimeUnit.SECONDS)); assertTrue(f.offer("two"))
                assertTrue(f.results.isEmpty()); release.countDown()
                assertEquals(SupplementAdmission.Accepted(MessageId("one")), f.result())
                assertEquals(SupplementAdmission.Accepted(MessageId("two")), f.result())
                assertEquals(listOf("one"), runtime.admissions[0].supplements.map { it.id.value })
                assertEquals(listOf("one", "two"), runtime.admissions[1].supplements.map { it.id.value })
            } finally { release.countDown() }
        }
    }
    @Test fun stopRejectsUncapturedProposalAndDoesNotReopen() {
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val runtime = Runtime().apply { before = { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) } }
        Fixture(runtime).use { f ->
            try {
                assertTrue(f.offer("one")); assertTrue(entered.await(5, TimeUnit.SECONDS)); assertTrue(f.offer("two"))
                f.runner.stop(); release.countDown()
                assertEquals(SupplementAdmission.Accepted(MessageId("one")), f.result())
                assertEquals(SupplementAdmission.Rejected(MessageId("two")), f.result())
                assertEquals(RunStatus.STOPPED, f.task.get(5, TimeUnit.SECONDS).status); assertEquals(1, runtime.admissions.size)
            } finally { release.countDown() }
        }
    }
    @Test fun wrongIdentityDuplicateAndOriginalUserAreRejectedWithoutExtraWrites() {
        Fixture().use { f ->
            val bad = listOf(user("wrong").copy(runId = RunId("other")), user("wrong").copy(conversationId = ConversationId("other")),
                user("wrong").copy(role = Message.ASSISTANT_ROLE), user("wrong").copy(status = RunStatus.RUNNING), user("original"))
            bad.forEach { assertFalse(f.runner.admitSupplement(it, f.results::add)); assertTrue(f.result() is SupplementAdmission.Rejected) }
            assertTrue(f.offer("one")); assertTrue(f.result() is SupplementAdmission.Accepted)
            assertFalse(f.offer("one")); assertTrue(f.result() is SupplementAdmission.Rejected)
            assertEquals(1, f.runtime.admissions.size)
        }
    }
    @Test fun observerExceptionCannotUndoCommittedAdmission() {
        Fixture().use { f ->
            val delivered = CountDownLatch(1)
            assertTrue(f.runner.admitSupplement(user("added")) { delivered.countDown(); throw IllegalStateException("observer") })
            assertTrue(delivered.await(5, TimeUnit.SECONDS)); assertEquals(1, f.runtime.admissions.size)
            assertEquals(RunStatus.COMPLETED, f.task.get(5, TimeUnit.SECONDS).status)
        }
    }

    @Test fun initialEmbeddedUserIdIsRejectedBeforePersistence() {
        val answer = initial.copy(historySegments = listOf(MessageHistorySegment(MessageId("embedded"), Message.USER_ROLE,
            listOf(MessageBlock.Text("user", "embedded")))))
        Fixture(answer = answer).use { f ->
            assertFalse(f.offer("embedded")); assertTrue(f.result() is SupplementAdmission.Rejected)
            assertTrue(f.runtime.admissions.isEmpty())
        }
    }
    @Test fun automaticResumeCannotOvertakeAlreadyQueuedProposals() {
        val entered = CountDownLatch(1); val release = CountDownLatch(1); val writes = AtomicInteger()
        val runtime = Runtime().apply { before = { if (writes.incrementAndGet() == 1) { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) } } }
        Fixture(runtime).use { f ->
            try {
                assertTrue(f.offer("one")); assertTrue(entered.await(5, TimeUnit.SECONDS)); assertTrue(f.offer("two"))
                assertFalse(f.runner.resume()); release.countDown()
                assertEquals(SupplementAdmission.Accepted(MessageId("one")), f.result())
                assertEquals(SupplementAdmission.Accepted(MessageId("two")), f.result())
                assertEquals(RunStatus.COMPLETED, f.task.get(5, TimeUnit.SECONDS).status)
                assertEquals(listOf("original", "one", "two"), f.histories.last().filter { it.role == Message.USER_ROLE }.map { it.id.value })
            } finally { release.countDown() }
        }
    }
}
