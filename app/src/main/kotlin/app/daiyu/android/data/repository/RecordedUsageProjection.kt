package app.daiyu.android.data.repository

import app.daiyu.android.domain.usage.RecordedUsageSummary
import app.daiyu.android.domain.usage.ReportedTokenSubtotal
import app.daiyu.android.model.usage.AttributedUsageStats

/** Read-only presentation of retained provider observations. Never promotes scan completeness
 * to accounting completeness, or resolves a historical model from today's configuration. */
internal data class RecordedUsageProjection(val attributed: AttributedUsageStats) {
    val main: RecordedUsageSummary get() = attributed.summary.main
    val child: RecordedUsageSummary get() = attributed.summary.child
    val combined: RecordedUsageSummary get() = attributed.summary.combined
    val manualSummary: RecordedUsageSummary get() = attributed.summary.conversationPreparation
    val conversationUsage: app.daiyu.android.ui.model.ConversationTokenUsageUi get() {
        // Match the original conversation menu: report recorded fields independently;
        // missing fields contribute zero here, without changing the underlying observations.
        return app.daiyu.android.ui.model.ConversationTokenUsageUi(
            combined.input.reportedTokens ?: 0, combined.output.reportedTokens ?: 0,
            combined.cached.reportedTokens ?: 0, combined.creation.reportedTokens ?: 0, combined.requestSnapshotCount)
    }
    val tokens: UsageTokenMetrics get() = UsageTokenMetrics(
        input = combined.input.reportedTokens, output = combined.output.reportedTokens,
        cached = combined.cached.reportedTokens, creation = combined.creation.reportedTokens,
        reportedCreation = combined.creation.reportedTokens ?: 0L.takeIf { combined.requestSnapshotCount > 0L },
        total = if (combined.input.unknownRequestCount == 0L && combined.output.unknownRequestCount == 0L)
            sumKnownTokens(combined.input.reportedTokens, combined.output.reportedTokens) else null,
    )
    val historicalModelAvailable: Boolean get() = attributed.requests.any { it.historicalModel != null } ||
        attributed.unreportedChildRequests.any { it.historicalModel != null }
    val historicalTimeAvailable: Boolean get() = attributed.requests.any { it.requestedAtMs != null } ||
        attributed.unreportedChildRequests.any { it.requestedAtMs != null }
    val coverageDescription: String get() {
        val p = attributed.parentCoverage
        val c = attributed.childCoverage
        return "主回复：检查 ${p.inspectedAssistantMessages}/${p.totalAssistantMessages}，" +
            "缺 checkpoint ${p.messagesWithoutCheckpoint}，无 Usage ${p.messagesWithoutUsage}，" +
            "坏行 ${p.unreadableCheckpoints}，预算延后 ${p.deferredCheckpoints}，主请求缺报 ${p.mainRequestsWithoutUsage}；" +
            "摘要准备：检查 ${p.inspectedPreparations}/${p.totalPreparations}，缺 Usage ${p.preparationsWithoutUsage}，" +
            "坏行 ${p.unreadablePreparations}，预算延后 ${p.totalPreparations - p.inspectedPreparations}；" +
            "辅助视觉：检查 ${p.inspectedAuxiliaryRequests}/${p.totalAuxiliaryRequests}，缺 Usage ${p.auxiliaryRequestsWithoutUsage}，" +
            "坏行 ${p.unreadableAuxiliaryRequests}，预算延后 ${p.totalAuxiliaryRequests - p.inspectedAuxiliaryRequests}；" +
            "标题：检查 ${p.inspectedTitleRequests}/${p.totalTitleRequests}，缺 Usage ${p.titleRequestsWithoutUsage}，" +
            "坏行 ${p.unreadableTitleRequests}，预算延后 ${p.totalTitleRequests - p.inspectedTitleRequests}；" +
            "手动摘要：检查 ${p.inspectedManualSummaryRequests}/${p.totalManualSummaryRequests}，缺 Usage ${p.manualSummaryWithoutUsage}，" +
            "坏行 ${p.unreadableManualSummaryRequests}，预算延后 ${p.totalManualSummaryRequests - p.inspectedManualSummaryRequests}；" +
            "子任务：检查 ${c.inspectedTasks}/${c.totalTasks}，无 Usage ${c.tasksWithoutReportedUsage}，" +
            "未启动 ${c.notStartedTasks}，坏行 ${c.unreadableTasks}，预算延后 ${c.deferredTasks}。" +
            if (attributed.scanComplete) "部分用量可能缺失。" else "扫描不完整；仅显示已读取的报告小计。"
    }
}

/** A reported zero is visible; no reports is unknown, never a synthetic zero. Even when a
 * subtotal is non-null it may cover only some requests; display that qualification inline. */
internal fun formatReportedUsage(value: ReportedTokenSubtotal): String {
    val tokens = value.reportedTokens?.let(::formatTokenCount) ?: "—"
    return "$tokens（已报告 ${value.reportedRequestCount}，未知 ${value.unknownRequestCount}）"
}

internal data class UsageTokenMetrics(
    val input: Long? = null, val output: Long? = null,
    val cached: Long? = null, val creation: Long? = null, val total: Long? = null,
    // For partial coverage use only reported cache reads/writes for display. Keep the
    // complete counters nullable; null subtotals (e.g. overflow) must not become zero.
    val reportedCached: Long? = cached, val reportedCreation: Long? = creation,
) {
    val freshInput: Long?
        get() {
            return uncachedInput(input ?: return null, reportedCached ?: return null, reportedCreation ?: return null)
        }

    operator fun plus(other: UsageTokenMetrics) = UsageTokenMetrics(
        sumKnownTokens(input, other.input), sumKnownTokens(output, other.output),
        sumKnownTokens(cached, other.cached), sumKnownTokens(creation, other.creation),
        sumKnownTokens(total, other.total),
        sumKnownTokens(reportedCached, other.reportedCached),
        sumKnownTokens(reportedCreation, other.reportedCreation),
    )
}

private fun sumKnownTokens(a: Long?, b: Long?): Long? =
    if (a == null || b == null || a > Long.MAX_VALUE - b) null else a + b

internal fun formatUsageTokens(value: Long?): String = value?.let(::formatTokenCount) ?: "—"
