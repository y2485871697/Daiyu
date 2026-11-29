package app.daiyu.android

import app.daiyu.android.domain.*
import app.daiyu.android.domain.runtime.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Tool fixtures must retain the real runner admission until their owned resources drain. */
internal class LiveExecutionOwnerFixtures : AutoCloseable {
    private val fixtures = mutableListOf<Fixture>()

    fun start(message: Message): RunExecutionOwner = Fixture(message).also { fixtures.add(it) }.owner

    fun complete(owner: RunExecutionOwner): Message = fixtures.single { it.owner === owner }.complete()

    override fun close() {
        var failure: Throwable? = null
        fixtures.forEach { fixture ->
            try { fixture.complete() } catch (caught: Throwable) {
                if (failure == null) failure = caught else failure!!.addSuppressed(caught)
            }
        }
        failure?.let { throw it }
    }

    private class Fixture(message: Message) {
        private val captured = AtomicReference<RunExecutionOwner>()
        private val entered = CountDownLatch(1)
        private val release = CountDownLatch(1)
        private val receiver = object : ReceiptBatchToolExecutor {
            override fun bindOwner(owner: RunExecutionOwner) { captured.set(owner) }
            override fun execute(message: Message, invocations: List<ToolInvocation>, cancelled: () -> Boolean) =
                error("No model tools expected in owner fixture")
        }
        private val runner = ChatRunner(CatalogFixturePort { object : ModelSession {
            override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                entered.countDown()
                release.await()
            }
            override fun cancel() { release.countDown() }
        } }, object : ConversationStore { override fun save(message: Message) {} },
            BatteryTool { error("No model tools expected in owner fixture") },
            RunnerOptions(receiptBatchExecutor = receiver)) {}
        private val result = FutureTask {
            runner.run(message, emptyList())
        }
        private val worker = Thread(result, "live-execution-owner-fixture")
        val owner: RunExecutionOwner

        init {
            worker.start()
            try {
                check(entered.await(5, TimeUnit.SECONDS)) { "Owner fixture did not reach model gate" }
                if (result.isDone) error("Owner fixture ended before use: ${result.get().status}")
                owner = checkNotNull(captured.get())
            } catch (failure: Throwable) {
                stopAfterFailure(failure)
                throw failure
            }
        }

        fun complete(): Message {
            release.countDown()
            try {
                val message = result.get(5, TimeUnit.SECONDS)
                worker.join(5_000)
                check(!worker.isAlive) { "Owner fixture worker did not exit" }
                check(message.status == RunStatus.COMPLETED) { "Owner fixture ended as ${message.status}" }
                return message
            } catch (failure: Throwable) {
                stopAfterFailure(failure)
                throw failure
            }
        }

        private fun stopAfterFailure(failure: Throwable) {
            try {
                runner.stop()
                release.countDown()
                worker.interrupt()
                worker.join(5_000)
                check(!worker.isAlive) { "Owner fixture worker did not stop" }
            } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
        }
    }
}
