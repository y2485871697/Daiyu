package app.daiyu.android

import android.app.Instrumentation
import android.database.sqlite.SQLiteDatabase
import android.os.Looper
import app.daiyu.android.context.ContextService
import app.daiyu.android.context.SummaryCheckpoint
import app.daiyu.android.domain.*
import app.daiyu.android.storage.ConversationDatabase
import app.daiyu.android.timeline.*
import app.daiyu.android.ui.screens.chat.conversation.TimelineBoundaryPaint
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** Display replay only. Neither a provider request nor a change to the effective model context. */
internal object ExpandedBoundaries {
    private const val APP = "app.daiyu.android.synthetic"
    private val model = SummaryModelIdentity("synthetic", "离线摘要模型", "synthetic", "仿真供应商")
    private class Lane(c: Conversation, lane: Int) {
        val run = "boundary-$lane"
        val question = TimelineAnchor(c.id.value, run, "$run-q", 0)
        val answer = question.copy(messageId = "$run-a")
        val counted = "$run-counted"
        val completion = "$run-completion"
    }

    /** Append after the regular history, inside the seed transaction. Keep all heavy rows intact. */
    fun seed(db: SQLiteDatabase, c: Conversation, lane: Int, archived: Boolean) {
        check(BuildConfig.APPLICATION_ID == APP && db.inTransaction())
        val key = Lane(c, lane)
        val q = Message(MessageId(key.question.messageId), c.id, RunId(key.run), Message.USER_ROLE,
            listOf(MessageBlock.Text("user", "核对第 $lane 组仿真记录。")), RunStatus.COMPLETED)
        val a = q.copy(id = MessageId(key.answer.messageId), role = Message.ASSISTANT_ROLE,
            blocks = listOf(MessageBlock.Text("answer", "正在核对离线样本。")), status = RunStatus.FAILED,
            error = "仿真请求在读取下一批样本时超时，未收到完整结果。")
        db.insertOrThrow("messages", null, ContextService.messageValues(q))
        db.insertOrThrow("messages", null, ContextService.messageValues(a))
        if (archived) {
            ChatTimelineStore.write(db, ChatTimelineEntry.Compression(key.counted, key.question,
                System.currentTimeMillis(), "第 $lane 路：保留原始记录和重试状态。", model, 24, null, null,
                countIsPerCompression = true))
            ChatTimelineStore.write(db, ChatTimelineEntry.Compression(key.completion, key.answer,
                System.currentTimeMillis(), summary(lane), model, 0, null, null, countIsPerCompression = false))
        }
    }

    private fun summary(lane: Int): String {
        val sections = listOf(
            "第 $lane 路离线演练：整理虚构的帧序列，区分滑动、惯性和恢复阅读三个阶段。所有数字均为合成样本。",
            "按批次与窗口序号对齐。重复帧只保留首次记录；缺失帧单列，不以相邻窗口均值填充。",
            buildString {
                appendLine("内存表按组号排序。每组保留原始顺序，另建按时长排序的副本计算分位数。")
                repeat(32) { i ->
                    val start = i * 128
                    val missing = (lane + i) % 4
                    appendLine("- 样本 $lane.$i：区间 $start 至 ${start + 127}，有效 ${128 - missing} 帧，缺失 $missing 帧。" +
                        "模拟峰值 ${32 + (i * 7 + lane) % 23} 毫秒，位于序号 ${start + 24 + i}；跨窗标记保留到下一批对账。")
                }
            }.trimEnd(),
            "上一轮把松手后的惯性误计入触摸区间，已按事件时间重新切片。读取超时的批次没有确认，不计为成功。",
            "待核对最后一个窗口与下一批首帧的顺序；没有后台作业。",
            "已整理分组索引和缺失计数，尾批结果仍为空，未据此推断整段流畅度。",
            "后续只需对照尾批边界，再单独列出无法对齐的样本。",
            "这是一份纯合成的历史摘要，不含真实会话、设备记录或外部文件。")
        return SummaryCheckpoint.sections.zip(sections).joinToString("\n\n") { (heading, body) -> "## $heading\n$body" }
            .also { check(it.length >= 2000) }
    }

    private fun method(name: String, vararg types: Class<*>) = MainActivity::class.java
        .getDeclaredMethod(name, *types).apply { isAccessible = true }
    private val select = method("selectPaneConversation", String::class.java)
    private val selected = MainActivity::class.java.getDeclaredField("selected").apply { isAccessible = true }
    private val page = method("getRetainedPage")
    private val drawer = method("getSidebarVisible")
    private val refresh = method("refreshTimeline")
    private val post = ChatController::class.java.getDeclaredMethod("postCompressionActivity", CompressionActivity::class.java)
        .apply { isAccessible = true }

    /** Instrumentation thread, on the dedicated idle timeline with the other lanes active. Returns only numeric draw evidence. */
    fun replay(driver: Instrumentation, host: MainActivity, controller: ChatController,
        database: ConversationDatabase, c: Conversation, lane: Int): JSONObject {
        check(Looper.myLooper() != Looper.getMainLooper())
        check(BuildConfig.APPLICATION_ID == APP && driver.targetContext.packageName == APP &&
            driver.context.packageName == "$APP.test" && host.packageName == APP && controller.database === database)
        check(controller.activeFor(c.id) == null && !controller.isMainContextCompressing(c.id))
        val key = Lane(c, lane)
        val body = summary(lane)
        val db = database.writableDatabase
        check(ChatTimelineStore.read(db, c.id.value).none { it.id == key.counted || it.id == key.completion })
        val progress = CompressionActivity(key.completion, c.id.value, 0, model, anchor = key.answer)
        val row = JSONObject().put("stage", "boundary_paint").put("lane", lane).put("summary_chars", body.length)
        fun <T> main(action: () -> T) = syntheticMain(driver, action)
        fun current() = !host.isFinishing && host.window.decorView.isShown && page.invoke(host) == "chat" &&
            drawer.invoke(host) == false && (selected.get(host) as? Conversation)?.id == c.id
        fun await(stage: String, condition: () -> Boolean) {
            val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
            while (!main(condition)) {
                check(System.nanoTime() < limit) { "boundary_${stage}_timeout_$lane" }
                Thread.sleep(24)
            }
        }
        var last = 0L
        fun painted(stage: String, id: String, text: String, sheet: Boolean = false): TimelineBoundaryPaint {
            val target = TimelineBoundaryPaint(id, text, sheet)
            main { TimelineBoundaryPaint.pending = target }
            await(stage) { target.atNs != 0L && current() && (sheet || host.hasWindowFocus()) }
            check(target.atNs > last && target.visiblePx > 0)
            last = target.atNs
            row.put("${stage}_ns", last).put("${stage}_px", target.visiblePx)
            return target
        }
        main {
            check(TimelineBoundaryPaint.pending == null)
            select.invoke(host, c.id.value)
        }
        var live = false
        try {
            await("selection") { current() && host.hasWindowFocus() }
            painted("failure", "request-error:${key.answer.listKey}", "请求失败")

            // Replay a separate, counted receipt. Do not mutate it into the next compression.
            ChatTimelineStore.write(db, ChatTimelineEntry.Compression(key.counted, key.question,
                System.currentTimeMillis(), "第 $lane 路仿真前缀：已整理前十二组问答，保留未确认的尾批。",
                model, 24, null, null, countIsPerCompression = true))
            main { refresh.invoke(host) }
            painted("counted", key.counted, "主代理 · 已压缩 24 条消息")

            // Same controller notification and anchor through running -> committed. A receipt
            // without a per-attempt count uses the historical completion label, not a zero count.
            live = true
            post.invoke(controller, progress)
            painted("running", progress.id, "主代理 • 正在压缩上下文")
            Thread.sleep(350)
            check(controller.compressionActivities.any { it == progress })
            ChatTimelineStore.write(db, ChatTimelineEntry.Compression(progress.id, key.answer,
                System.currentTimeMillis(), body, model, 0, null, null, countIsPerCompression = false))
            post.invoke(controller, progress.copy(running = false, succeeded = true))
            live = false
            check(!controller.isMainContextCompressing(c.id) && controller.completedMainCompression(c.id) == progress.id)
            val completed = painted("completed", progress.id, "主代理 · 压缩完成")
            // Invoke the exact click lambda from the visible notice, not a standalone sheet.
            main { check(current() && host.hasWindowFocus()); checkNotNull(completed.action).invoke() }
            val details = painted("summary", progress.id, body, sheet = true)
            Thread.sleep(400)
            main { checkNotNull(details.action).invoke() }
            await("dismiss") { current() && host.hasWindowFocus() }
            row.put("dismiss_ns", System.nanoTime())
            android.util.Log.i("DaiyuDbReplay", row.toString())
            return row
        } finally {
            main { TimelineBoundaryPaint.pending = null }
            if (live) post.invoke(controller, progress.copy(running = false))
        }
    }
}
