package app.daiyu.android

import app.daiyu.android.ui.screens.chat.conversation.ArchivedDetailBatch
import app.daiyu.android.ui.screens.chat.conversation.WorkStepUi
import kotlinx.coroutines.*

internal object ArchivedDetailBatchCheck {
    fun verify() = runBlocking {
        val steps = List(80) { i -> WorkStepUi("k-$i", "工具", "完成") }.associateBy { it.renderKey }
        check(steps.size == 80)
        val keys = steps.keys.toList()
        val rows = mutableListOf<Int>()
        val batch = ArchivedDetailBatch { row, requested ->
            rows.add(row)
            if (row == 2) emptyMap() else steps.filterKeys { it in requested }
        }
        val tasks = (keys + keys + "missing").map { key -> async(start = CoroutineStart.UNDISPATCHED) {
            check(batch.load(1, key) == steps[key])
        } }
        val other = async(start = CoroutineStart.UNDISPATCHED) { batch.load(2, keys.first()) }
        tasks.awaitAll()
        check(other.await() == null && rows.sorted() == listOf(1, 2))
        check(batch.load(1, keys.first()) == steps[keys.first()] && rows.size == 3)
        val entered = CompletableDeferred<Unit>()
        var calls = 0
        val interrupt = ArchivedDetailBatch { _, _ ->
            calls++
            if (calls == 1) { entered.complete(Unit); awaitCancellation() }
            if (calls == 2) steps else emptyMap()
        }
        val first = launch(start = CoroutineStart.UNDISPATCHED) { interrupt.load(3, keys[0]) }
        val second = async(start = CoroutineStart.UNDISPATCHED) { interrupt.load(3, keys[1]) }
        entered.await(); first.cancelAndJoin()
        check(second.await() == steps[keys[1]] && calls == 2)
        check(interrupt.load(3, keys[1]) == null && calls == 3)
    }
}
