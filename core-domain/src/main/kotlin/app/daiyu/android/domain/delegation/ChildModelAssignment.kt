package app.daiyu.android.domain.delegation

/** A task-local binding: replacing it never mutates a sibling's saved definition. */
internal class ChildModelAssignment(profileId: String, initial: ChildModelDefinition) {
    // Keep the provider IDs, not credentials or model handles, through physical drain.
    private val used = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private fun remember(model: ChildModelDefinition) { model.requestModel?.let { used.add(it.providerId) } }
    fun providerIds(): Set<String> = used.toSet()
    @Volatile private var target = initial.forTask().also(::remember)
    @Volatile var profileId: String = profileId
        private set
    val role: ChildModelRole = initial.role
    val definition = ChildModelDefinition(initial.poolKey, initial.parallelLimit, initial.display,
        latest = { target.current().also(::remember) }, selection = Any(), valid = { target.isValid() },
        admissionAllowed = { target.acceptsNewTask() }, role = role) { target.create() }
        .apply { if (initial.hasContext) withContext { target.current().contextFor(it) } }
        .identified(profileId, initial.modelIdentity.orEmpty(), initial.groupToken)
        .scheduling(candidates = { target.currentCandidates() }, select = { target.select(it) })

    fun reassign(profileId: String, next: ChildModelDefinition) {
        require(role != ChildModelRole.PEER && next.role == role) { "child_role_mismatch" }
        check(next.isValid() && next.acceptsNewTask()) { "child_profile_unavailable" }
        target = next.forTask().also(::remember)
        this.profileId = profileId
    }
}
