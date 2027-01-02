package app.daiyu.android.domain.delegation

import app.daiyu.android.domain.tools.*
import java.util.Collections

enum class ChildModelRole(val usesTools: Boolean) { REVIEW(false), IMPLEMENTATION(true), PEER(true) }
enum class ChildBrowserAccess { FULL, READ_ONLY, DISABLED }

/** A parent-requested ceiling, frozen in the task journal; never a permission by itself. */
class ChildToolAccess private constructor(val toolNames: Set<String>?, val browser: ChildBrowserAccess) {
    fun permits(name: String): Boolean = toolNames == null || name in toolNames
    fun toJson(): String = "{\"browser_access\":" + jsonQuote(browser.name) +
        (toolNames?.sorted()?.joinToString(",", ",\"tool_names\":[", "]") { jsonQuote(it) } ?: "") + "}"

    override fun equals(other: Any?): Boolean = other is ChildToolAccess && toolNames == other.toolNames && browser == other.browser
    override fun hashCode(): Int = 31 * (toolNames?.hashCode() ?: 0) + browser.hashCode()
    companion object {
        val DEFAULT = of(null, ChildBrowserAccess.FULL)
        val NONE = of(emptySet(), ChildBrowserAccess.DISABLED)
        fun of(names: Set<String>?, browser: ChildBrowserAccess = ChildBrowserAccess.FULL): ChildToolAccess {
            require(names == null || (names.size <= 128 && names.all { it.isNotBlank() && it.length <= 200 }))
            return ChildToolAccess(names?.let { Collections.unmodifiableSet(it.toSet()) }, browser)
        }
        fun fromJson(value: String): ChildToolAccess {
            require(value.length <= 32 * 1024)
            val json = ToolSchema(listOf(
                ArgumentField("browser_access", ArgumentType.Text(20, ChildBrowserAccess.entries.map { it.name }.toSet(), 1)),
                ArgumentField("tool_names", ArgumentType.ArrayValue(ArgumentType.Text(200, minimumLength = 1), maximumItems = 128), false)
            )).parse(value)
            val names = if (json.contains("tool_names")) json.array("tool_names").map { it as String }.toSet() else null
            return of(names, ChildBrowserAccess.valueOf(json.text("browser_access")))
        }
    }
}

fun interface ChildToolAssemblyFactory {
    fun restrict(session: app.daiyu.android.domain.tools.SessionCapabilities, access: ChildToolAccess): ChildToolAccess = access
    /** Pure reference retention for an accepted queued task. */
    fun retain(): AutoCloseable = AutoCloseable {}
    /** Construction must be I/O-free. The batch retains the returned resource before prepare. */
    fun create(owner: ChildRunOwner, parentSession: app.daiyu.android.domain.tools.SessionCapabilities,
        parentAuthorization: app.daiyu.android.domain.tools.TaskAuthorization, access: ChildToolAccess): ChildToolAssembly
}

/** Rechecked through the dispatcher cancellation fence before each action and after approval.
 * A narrowed ceiling never grants a write or a tool absent from the host catalog. */
class PeerActionGuard(private val definition: ChildModelDefinition, private val profileId: String,
    private val scope: ChildRunScope, private val parentSession: SessionCapabilities,
    private val parentAuthorization: TaskAuthorization, private val access: ChildToolAccess,
    private val factory: ChildToolAssemblyFactory) {
    fun permits(name: String): Boolean = runCatching {
        definition.role == ChildModelRole.PEER && definition.profileId == profileId &&
            definition.isValid() && definition.acceptsNewTask() &&
            parentAuthorization.taskId == scope.owner.parentRunId && parentAuthorization.sessionId == parentSession.sessionId &&
            scope.session.sessionId == parentSession.sessionId && scope.authorization.taskId == scope.owner.childRunId &&
            scope.authorization.sessionId == parentSession.sessionId && scope.authorization.allowedWrites.isEmpty() &&
            parentSession.enabled.containsAll(scope.session.enabled) && name !in delegationTools &&
            access.permits(name) && factory.restrict(parentSession, access).let { current ->
                current.permits(name) && current.browser == access.browser
            } && definition.isValid()
    }.getOrDefault(false)

    private companion object {
        val delegationTools = setOf("run_child_models", "start_child_tasks", "direct_child_task", "control_child_task",
            "list_subagents", "inspect_child_tasks", "get_child_task")
    }
}
