package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.MarkdownBlock
import app.daiyu.android.domain.*
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// Host-side operation timings, not frame times. Output only fixed labels and integer nanoseconds.
private const val WARM_UP = 10
private const val SAMPLES = 100

private class Timings(private val label: String) {
    private val elapsed = LongArray(SAMPLES)

    inline fun <T> measure(index: Int, work: () -> T): T {
        val start = System.nanoTime()
        val result = work()
        val end = System.nanoTime()
        if (index >= WARM_UP) elapsed[index - WARM_UP] = end - start
        return result
    }

    fun report() {
        check(elapsed.all { it > 0 })
        println("CLOUD_NS $label ${elapsed.joinToString(",")}")
    }
}

class CloudProjectionStressTest {
    @Test fun markdownWithNewAndReusedCaches() = runBlocking {
        val prose = buildString {
            repeat(500) { n ->
                append("## 段落 $n\n\n**正文** `inline` ").append("用于测量长回复。".repeat(24))
                append("\n\n```text\n$n\n```\n\n")
            }
        }
        val tables = buildString {
            repeat(100) { n ->
                append("列一 | 列二 | 列三 | 列四\n--- | --- | --- | ---\n")
                repeat(12) { row -> append("$n | $row | **数据** | `xyz`\n") }
                append('\n')
            }
        }
        check(prose.length in 100_000..262_144)
        for ((label, text) in listOf("prose" to prose, "tables" to tables)) {
            val cold = Timings("${label}_cold")
            val hit = Timings("${label}_hit")
            val sources = listOf(text)
            repeat(WARM_UP + SAMPLES) { index ->
                val cache = MarkdownProjectionCache()
                val first = cold.measure(index) { projectMarkdown(sources, cache = cache) }
                val second = hit.measure(index) { projectMarkdown(sources, cache = cache) }
                check(second.blocks === first.blocks && second.displayText === first.displayText)
                val blocks = first.blocks.getValue(text)
                if (label == "tables") {
                    val parsed = blocks.filterIsInstance<MarkdownBlock.Table>()
                    check(parsed.size == 100 && parsed.all { it.rows.size == 12 && it.header.size == 4 })
                } else check(blocks.count { it is MarkdownBlock.Code } == 500)
            }
            cold.report()
            hit.report()
        }
    }

    @Test fun smallAndLargeHistoryWindows() {
        val history = List(1000) { i ->
            Message(MessageId("m$i"), ConversationId("c"), RunId("r${i / 2}"),
                if (i % 2 == 0) Message.USER_ROLE else Message.ASSISTANT_ROLE,
                listOf(MessageBlock.Text("t$i", "$i:" + "合成历史".repeat(128))), RunStatus.COMPLETED)
        }
        val small = history.takeLast(50)
        val a = Timings("history_50")
        val b = Timings("history_1000")
        val cache = ToolPresentationCache()
        fun exercise(index: Int, rows: List<Message>, times: Timings) {
            val turns = times.measure(index) { ChatTurnMapper.map(rows, presentations = cache) }
            check(turns.size == rows.size && turns.last() is ChatTurnUi.Assistant)
        }
        repeat(WARM_UP + SAMPLES) { index ->
            if (index % 2 == 0) exercise(index, small, a)
            exercise(index, history, b)
            if (index % 2 != 0) exercise(index, small, a)
        }
        a.report()
        b.report()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [30])
class CloudCardStressTest {
    private fun terminal(n: Int) = MessageBlock.Tool(ToolInvocation(ToolCallId("job$n"), "terminal_exec", "{}"),
        """{"ok":true,"stdout":"$n:${"line 01234 ".repeat(2800)}"}""")

    private fun reply(n: Int, block: MessageBlock.Tool) = Message(MessageId("m$n"), ConversationId("c$n"),
        RunId("r$n"), Message.ASSISTANT_ROLE, listOf(block), RunStatus.RUNNING)

    @Test fun pairLiveHandoffWithMismatchedControl() {
        // The control intentionally prepares an equal but distinct block; it is NOT another APK.
        // Time only the consumer, excluding preparation in both arms. Alternate order to limit bias.
        val good = Timings("card_live")
        val control = Timings("card_control")
        repeat(WARM_UP + SAMPLES) { index ->
            val stored = terminal(index)
            val durable = reply(index, stored)
            val live = reply(index, stored.copy())
            fun consume(matching: Boolean): List<ChatTurnUi> {
                var builds = 0
                val host = ToolPresentationCache({ n, a, r ->
                    builds++
                    ToolCardPresentations.presentForChat(n, a, r)
                })
                val id = live.conversationId.value
                host.scope(id)
                val row = if (matching) durable.forHistoryPresentation(live) else durable
                val page = prepareHistoryPresentations(id, listOf(row), presentations = host.copyForRefresh())
                val rows = listOf(live)
                val turns = (if (matching) good else control).measure(index) {
                    host.adoptPrepared(page)
                    ChatTurnMapper.map(rows, presentations = host)
                }
                check(builds == if (matching) 0 else 1)
                return turns
            }
            val first = consume(index % 2 == 0)
            val second = consume(index % 2 != 0)
            check(first.size == 1 && first == second)
        }
        good.report()
        control.report()
    }

    @Test fun rotateFiveLiveCaches() {
        var builds = 0
        val rows = List(5) { reply(it, terminal(it)) }
        val caches = rows.map { row ->
            ToolPresentationCache({ n, a, r ->
                builds++
                ToolCardPresentations.presentForChat(n, a, r)
            }).also { cache ->
                cache.scope(row.conversationId.value)
                ChatTurnMapper.map(listOf(row), presentations = cache)
            }
        }
        check(builds == rows.size)
        val times = Timings("card_rotate")
        repeat(WARM_UP + SAMPLES) { index ->
            val slot = index % rows.size
            val row = rows[slot]
            val input = listOf(row.copy(blocks = row.blocks + MessageBlock.Text("answer", "字".repeat(index / 5 + 1))))
            val turns = times.measure(index) { ChatTurnMapper.map(input, presentations = caches[slot]) }
            check(turns.size == 1 && builds == rows.size)
        }
        // A changed result still needs a fresh presentation on each lane.
        rows.indices.forEach { i ->
            val changed = terminal(i).copy(result = terminal(i + 5).result)
            ChatTurnMapper.map(listOf(reply(i, changed)), presentations = caches[i])
        }
        check(builds == 2 * rows.size)
        times.report()
    }
}
