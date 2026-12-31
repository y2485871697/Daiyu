package app.daiyu.android.context

import app.daiyu.android.domain.ModelFailure
import app.daiyu.android.domain.ModelRequestException

/** Only fixed reasons and one-based positions. Never retain the model's headings or body. */
internal data class CheckpointIssue(
    val reason: Reason,
    val section: Int? = null,
    val expected: Int? = null,
    val line: Int? = null,
    val level: Int? = null,
    val expectedLevel: Int? = null,
    val headingForm: HeadingForm? = null,
) {
    enum class HeadingForm { DECORATED_ALIAS, ALIAS_WITH_SUFFIX, CONTAINS_HAN }
    enum class Reason {
        NO_HEADINGS, UNKNOWN_HEADING, DUPLICATE_SECTION, OUT_OF_ORDER, LEVEL_MISMATCH,
        MISSING_SECTION, EMPTY_SECTION, UNCLOSED_FENCE,
    }

    private fun label(number: Int?): String = if (number == null) "" else
        "第${number}节「${names[number - 1]}」"

    fun describe(): String = when (reason) {
        Reason.NO_HEADINGS -> "未识别到章节标题"
        Reason.UNKNOWN_HEADING -> "第${line}行标题无法识别" + (expected?.let { "，应为${label(it)}" } ?: "，八节后出现额外标题")
        Reason.DUPLICATE_SECTION -> "${label(section)}重复出现"
        Reason.OUT_OF_ORDER -> "应为${label(expected)}，却读到${label(section)}"
        Reason.LEVEL_MISMATCH -> "${label(section)}标题层级不一致（应为 $expectedLevel 级，实际 $level 级）"
        Reason.MISSING_SECTION -> "摘要结束时未找到${label(expected)}"
        Reason.EMPTY_SECTION -> "${label(section)}内容为空"
        Reason.UNCLOSED_FENCE -> "${label(section)}第${line}行的代码块未闭合"
    }

    private companion object {
        val names = listOf("主要请求与意图", "关键技术概念", "文件与代码", "错误与修复", "待办工作", "当前工作", "下一步", "关键上下文")
    }
}

/** One instance per checkpoint, not per batch: sequential workers can serve multiple shards. */
internal class CheckpointDiagnostics(private val worker: DaiyuSummaryRequest) {
    private var first: CheckpointIssue? = null
    private var repaired: CheckpointIssue? = null

    fun rejected(issue: CheckpointIssue) {
        if (first == null) first = issue else repaired = issue
        worker.part?.let { it.trace.formatRejected(it, worker.attempts, issue) }
    }

    // Only canonical labels and parser positions enter the instruction, never candidate text.
    fun repairHint(): String {
        val issue = checkNotNull(first)
        val target = issue.expected ?: issue.section
        return buildString {
            append("校验失败：").append(issue.describe()).append('。')
            if (target != null) append("第${target}节的标题行必须逐字写成「## ${SummaryCheckpoint.sections[target - 1]}」。")
            append("八个英文标题均须独占一行；多余标题改为正文要点，保留事实，不凭位置改写事实归属。")
        }
    }

    // Only an invalid, completed repair is a route failure. Keep the final model's safe explanation.
    fun invalidRepair(fallback: SummaryFallback?): Nothing {
        if (fallback != null) throw ModelRequestException(ModelFailure.PROTOCOL)
        throw IllegalArgumentException(message())
    }

    fun message(): String = buildString {
        append("摘要八节格式不完整")
        first?.let { append("\n首次生成：").append(it.describe()) }
        repaired?.let { append("\n自动修复后：").append(it.describe()) }
    }
}
