package app.daiyu.android.delegation

import app.daiyu.android.domain.delegation.ChildModelDefinition
import app.daiyu.android.domain.delegation.ChildModelRole

/** Keep the admission map and tool ceiling fixed. Only an explicit edit to the same
 * member's model settings can advance its selection. Never search for a substitute. */
internal class PeerRequestBindings(
    private val start: ConversationSubAgentPreferences.RuntimeStart?,
    private val admitted: ConversationSubAgentConfig,
    private val currentConfig: (() -> ConversationSubAgentConfig)?,
    private val initialCurrent: () -> Boolean,
    private val refresh: ((ConversationSubAgentConfig) -> FrozenSubAgentModels)?,
    private val profileCurrent: (String) -> Boolean,
    private val lifetime: ((String) -> Long)?,
    private val deleted: (SubAgentProfile) -> Boolean,
) {
    private val baseline = start?.config ?: admitted
    private val cursor = start?.cursor()
    private val members = if (admitted.enabled) admitted.profiles else emptyList()
    private val ids = members.map { it.id }.toSet()
    private val lifetimes = ids.associateWith { lifetime?.invoke(it) }
    private var observed = baseline
    private var revision = start?.revision ?: 0L
    private var replacement: FrozenSubAgentModels? = null
    private var revoked = false

    private fun compatible(next: ConversationSubAgentConfig): Boolean {
        if (next.copy(profiles = baseline.profiles) != baseline || next.profiles.size != baseline.profiles.size) return false
        return next.profiles.indices.all { index ->
            val old = baseline.profiles[index]
            val profile = next.profiles[index]
            old == profile || old.id in ids && old.copy(providerId = profile.providerId, modelId = profile.modelId,
                reasoning = profile.reasoning, gptSpeed = profile.gptSpeed,
                parallelLimit = old.parallelLimit ?: profile.parallelLimit) == profile
        }
    }

    private fun drain() {
        cursor?.drain { event ->
            val next = event.after
            if (event.kind != ConversationSubAgentPreferences.CommitKind.EDIT || next == null || !compatible(next))
                revoked = true
            revision = event.revision
        }
    }

    // One immutable, catalog-checked snapshot per committed revision, shared by all
    // members. A group round trip cannot escape revocation between two tool calls.
    @Synchronized fun valid(): Boolean {
        if (revoked) return false
        val accepted = runCatching {
            val before = revision
            drain()
            val next = currentConfig?.invoke() ?: baseline
            check(!revoked && compatible(next) && (!admitted.enabled || baseline.enabled))
            check(members.all { member ->
                baseline.profiles.singleOrNull { it.id == member.id } == member &&
                    profileCurrent(member.id) && lifetime?.invoke(member.id) == lifetimes[member.id] &&
                    !deleted(next.profiles.single { it.id == member.id })
            })
            val ticket = revision
            if (before != ticket || next != observed) {
                val updated = checkNotNull(refresh)(next)
                check(updated.keys == ids && updated.isCurrent() && updated.all { (id, model) ->
                    model.role == ChildModelRole.PEER && model.profileId == id && model.groupToken == next.presetApplicationToken &&
                        model.requestModel?.providerId == next.profiles.single { it.id == id }.providerId
                })
                replacement = updated
                observed = next
            }
            // The refreshed definitions are fixed, not another hot resolver. Their
            // shared guard checks the complete provider/catalog and owner snapshot.
            check(replacement?.values?.firstOrNull()?.isValid() ?: initialCurrent())
            drain()
            !revoked && ticket == revision && (currentConfig == null || currentConfig.invoke() == next)
        }.getOrDefault(false)
        if (!accepted) revoked = true
        return accepted
    }

    @Synchronized fun selection(id: String, initial: ChildModelDefinition): ChildModelDefinition {
        check(valid() && id in ids) { "child_profile_revoked" }
        return replacement?.getValue(id) ?: initial
    }
}
