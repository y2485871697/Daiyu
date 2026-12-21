package app.daiyu.android.storage

import app.daiyu.android.context.ArchiveCodec
import app.daiyu.android.context.ContextService
import app.daiyu.android.domain.*
import org.json.JSONArray
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/** Independent JVM, not added to or subtracted from the 36 measured rounds.
 * Reuse the existing synthetic generator without changing the paired workload. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [30])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class HistorySetupTraceTest {
    @Test fun isolateSetupAndCompareValueEncoding() {
        if (System.getProperty("daiyu.tail.twenty") != "true") return
        val heap = Runtime.getRuntime()
        check(heap.maxMemory() == 512L * 1024 * 1024)
        fun used() = heap.totalMemory() - heap.freeMemory()
        val factory = Class.forName("java.lang.management.ManagementFactory")
        val bean = factory.getMethod("getThreadMXBean").invoke(null)
        val api = Class.forName("com.sun.management.ThreadMXBean")
        check(api.getMethod("isThreadAllocatedMemoryEnabled").invoke(bean) == true)
        val bytes = api.getMethod("getCurrentThreadAllocatedBytes")
        fun allocated() = (bytes.invoke(bean) as Long).also { check(it >= 0L) }
        val beans = factory.getMethod("getGarbageCollectorMXBeans").invoke(null) as List<*>
        val count = Class.forName("java.lang.management.GarbageCollectorMXBean").getMethod("getCollectionCount")
        fun collections() = beans.sumOf { (count.invoke(it) as Long).also { n -> check(n >= 0L) } }
        val f = ConversationMessageDecodeReuseSQLiteTest()
        try {
            f.setUp()
            val database = f.javaClass.getDeclaredField("database").apply { isAccessible = true }.get(f) as ConversationDatabase
            val db = database.writableDatabase
            val seed = f.javaClass.getDeclaredMethod("nativeHistoryMessage", Boolean::class.javaPrimitiveType!!)
                .apply { isAccessible = true }.invoke(f, false) as Message
            val cuts = Array(22) { LongArray(4) }
            fun cut(i: Int) {
                cuts[i][0] = used(); cuts[i][1] = allocated(); cuts[i][2] = collections(); cuts[i][3] = System.nanoTime()
            }
            val building = LongArray(20)
            val inserting = LongArray(20)
            cut(0)
            val ids = List(20) { index ->
                val id = database.create("default").id
                repeat(6) { n ->
                    val mid = MessageId("history-$index-$n")
                    val row = seed.copy(id = mid, conversationId = id, runId = RunId("run-$index-$n"),
                        status = RunStatus.COMPLETED, historySegments = listOf(seed.historySegments.single().copy(messageId = mid)))
                    val start = allocated()
                    val values = ContextService.messageValues(row)
                    val middle = allocated()
                    db.insertOrThrow("messages", null, values)
                    building[index] += middle - start
                    inserting[index] += allocated() - middle
                }
                cut(index + 1)
                id
            }
            check(ids.toSet().size == 20 && ContextService.read(db, ids.first()).size == 6)
            cut(21)
            for (i in 1..21) {
                val a = cuts[i - 1]; val b = cuts[i]
                val values = building.getOrNull(i - 1) ?: 0L
                val insert = inserting.getOrNull(i - 1) ?: 0L
                check(b[1] - a[1] >= values + insert && b[2] >= a[2] && b[3] > a[3])
                println("SETUP part=$i heap=${a[0]},${b[0]} bytes=${b[1]-a[1]},$values,$insert gc=${b[2]-a[2]} ns=${b[3]-a[3]}")
            }
            // Alternate the previous and current paths, checking all three complete SQL values.
            for (random in listOf(false, true)) {
                val row = f.javaClass.getDeclaredMethod("nativeHistoryMessage", Boolean::class.javaPrimitiveType!!)
                    .apply { isAccessible = true }.invoke(f, random) as Message
                fun original(): List<String> {
                    MessageHistoryCodec.validate(row)
                    return listOf(ArchiveCodec.blocks(row.blocks).toString(), JSONArray(row.protocolItems).toString(),
                        MessageHistoryCodec.encode(row.historySegments).toString())
                }
                fun current(): List<String> {
                    val values = ContextService.messageValues(row)
                    return listOf("blocks", "protocol", "history_segments").map { checkNotNull(values.getAsString(it)) }
                }
                repeat(8) { index ->
                    val start = allocated()
                    val first = if (index % 2 == 0) original() else current()
                    val mid = allocated()
                    val second = if (index % 2 == 0) current() else original()
                    val end = allocated()
                    check(first == second && mid > start && end > mid)
                    val old = if (index % 2 == 0) mid - start else end - mid
                    val now = if (index % 2 == 0) end - mid else mid - start
                    println("VALUES random=$random index=$index old=$old now=$now")
                }
                // Even a prior positive result for the same row ID cannot authorize a different receipt.
                val segment = row.historySegments.single()
                val broken = segment.protocolItems.dropLast(1) + "x".repeat(1_100_000)
                val corrupt = row.copy(protocolItems = broken, historySegments = listOf(segment.copy(protocolItems = broken)))
                check(runCatching { ContextService.messageValues(corrupt) }.exceptionOrNull() is IllegalArgumentException)
            }
        } finally { f.tearDown() }
    }
}
