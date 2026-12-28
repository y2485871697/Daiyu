package app.daiyu.android.context

import app.daiyu.android.domain.runtime.*

/** Only the facts which a later main checkpoint must preserve, without retaining its message graph. */
internal class CheckpointPreservation private constructor(
    private val requests: List<Pair<String, String>>,
    private val summaryUsage: List<RequestUsageCheckpoint>,
    private val compactions: Int,
    private val summaries: List<RequestCheckpoint>,
) {
    fun preserve(next: RunCheckpoint) {
        // Most revisions append or keep all request identities in order.
        // A reorder still gets the original subset check, never a size verdict.
        val current = next.usageRequests
        if (requests.indices.any { i -> i >= current.size || current[i].owner != requests[i].first ||
                current[i].requestId != requests[i].second }) {
            val admitted = current.mapTo(HashSet()) { it.owner to it.requestId }
            check(admitted.containsAll(requests)) { "main_request_coverage_dropped" }
        }
        var matched = 0
        for (record in next.usage) {
            if (record.source == UsageRequestSource.SUMMARY && record.request.owner != next.owner) {
                check(summaryUsage.getOrNull(matched) == record) { "summary_usage_changed_after_handoff" }
                matched++
            }
        }
        check(matched == summaryUsage.size) { "summary_usage_changed_after_handoff" }
        check((next.context?.compactions ?: 0) >= compactions) { "runtime_compaction_dropped" }
        val offered = next.context?.summaries.orEmpty()
        val admitted = if (offered.size > 1) offered.toHashSet() else offered
        check(admitted.containsAll(summaries)) { "runtime_summary_admission_dropped" }
        for (record in next.usage) {
            if (record.source == UsageRequestSource.SUMMARY && record.request.owner == next.owner)
                check(record.request in admitted) { "runtime_summary_without_admission" }
        }
    }

    companion object {
        /** Encoding and the post-commit cache must use the same preservation snapshot. */
        fun freeze(value: RunCheckpoint) = value.copy(
            usageRequests = value.usageRequests.toList(),
            usage = value.usage.toList(),
            context = value.context?.let { it.copy(summaries = it.summaries.toList()) },
        )

        fun capture(prior: RunCheckpoint) = CheckpointPreservation(
            prior.usageRequests.map { it.owner to it.requestId },
            prior.usage.filter { it.source == UsageRequestSource.SUMMARY && it.request.owner != prior.owner },
            prior.context?.compactions ?: 0,
            prior.context?.summaries.orEmpty().toList(),
        )
    }
}
