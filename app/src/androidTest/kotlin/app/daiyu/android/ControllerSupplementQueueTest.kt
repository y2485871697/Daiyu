package app.daiyu.android

import android.test.InstrumentationTestCase
import app.daiyu.android.domain.MessageBlock
import app.daiyu.android.domain.MessageId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@Suppress("DEPRECATION")
class ControllerSupplementQueueTest : InstrumentationTestCase() {
    fun testQueueKeepsEveryMessageUntilBoundaryAndCancellationCannotSendIt() {
        RunControlFixture(instrumentation.targetContext).use { fixture ->
            awaitControl("controller ready") { fixture.controller.ready }
            val first = fixture.session(holdSeconds = 120)
            val second = fixture.session(held = false)
            val conversation = checkNotNull(fixture.controller.send(null, "initial"))
            assertTrue(first.entered.await(5, TimeUnit.SECONDS))
            val owner = checkNotNull(fixture.controller.active)
            val references = "文件引用（未读取）：/workspace/a.txt\n目录引用（未读取）：/workspace/src"
            fun enqueue(id: String, text: String) {
                val receipt = CountDownLatch(1)
                var accepted = false
                controlMain {
                    assertTrue(fixture.controller.queueSupplement(owner, MessageId(id), text,
                        emptyList(), emptyList()) { accepted = it; receipt.countDown() })
                }
                assertTrue("durable queue receipt", receipt.await(5, TimeUnit.SECONDS))
                assertTrue(accepted)
            }
            enqueue("queued-one", "first queued\n$references")
            enqueue("cancelled", "cancel me")
            enqueue("queued-two", "second queued")
            assertEquals(1, fixture.opens.get())
            assertEquals(2, fixture.database.messages(conversation.id).size)
            assertEquals(listOf("queued-one", "cancelled", "queued-two"),
                fixture.controller.queuedSupplements(conversation.id).map { it.message.id.value })
            controlMain { assertTrue(fixture.controller.cancelQueuedSupplement(conversation.id, MessageId("cancelled"))) }
            assertEquals(listOf("queued-one", "queued-two"),
                fixture.controller.queuedSupplements(conversation.id).map { it.message.id.value })
            assertEquals(1L, first.cancelled.count)
            first.release.countDown()
            assertTrue(second.entered.await(10, TimeUnit.SECONDS))
            awaitControl("all queued messages committed") {
                fixture.controller.active == null && fixture.controller.queuedSupplements(conversation.id).isEmpty()
            }
            assertEquals(2, fixture.opens.get())
            val physicalHistory = fixture.histories.last()
            val nextHistory = app.daiyu.android.domain.MessageHistory.expand(physicalHistory)
            assertEquals(listOf("queued-one", "queued-two"), nextHistory.filter {
                it.id.value.startsWith("queued-") }.map { it.id.value })
            assertEquals("first queued\n$references", (nextHistory.single { it.id.value == "queued-one" }
                .blocks.single() as MessageBlock.Text).text)
            assertTrue(nextHistory.none { it.id.value == "cancelled" })
            val stored = fixture.database.messages(conversation.id).map { it.second }
            assertEquals(listOf("queued-one", "queued-two"), stored.single { it.id == owner.id }.historySegments
                .filter { it.role == app.daiyu.android.domain.Message.USER_ROLE }.map { it.messageId.value })
            assertEquals(4, stored.size)
            assertTrue(stored.none { it.id.value == "cancelled" })
            controlMain { assertFalse(fixture.controller.cancelQueuedSupplement(conversation.id, MessageId("queued-one"))) }
        }
    }
}
