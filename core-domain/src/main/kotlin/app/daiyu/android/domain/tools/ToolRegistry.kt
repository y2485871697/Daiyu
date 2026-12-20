package app.daiyu.android.domain.tools

import app.daiyu.android.domain.ToolCallId
import app.daiyu.android.domain.ToolInvocation
import app.daiyu.android.domain.runtime.RunExecutionOwner
import app.daiyu.android.domain.runtime.WaitTiming
import java.security.MessageDigest
import java.util.Collections

enum class ToolEffect { READ_ONLY, WRITE, USER_BARRIER }
data class ToolDefinition(
    val name: String,
    val version: Int,
    val description: String,
    val capability: String,
    val effect: ToolEffect,
    val schema: ToolSchema,
    // Host-only opt-in for safe observations, not exposed as a model argument or capability grant.
    val observeAfterUnconfirmedEffect: Boolean = false,
) {
    init {
        require(name.matches(Regex("[a-z][a-z0-9_]*")))
        require(version > 0 && description.isNotBlank() && capability.isNotBlank())
        require(name != "ask_user" || effect == ToolEffect.USER_BARRIER)
        require(!observeAfterUnconfirmedEffect || effect == ToolEffect.READ_ONLY)
    }
}

/** A semantic identity shared by adapters with equivalent side effects, NOT the model call ID.
 * change must encode the complete normalized desired change (amount, destination, content, etc.). */
data class WriteEffect(val namespace: String, val operation: String, val target: String, val change: String) {
    init { require(listOf(namespace, operation, target, change).all { it.isNotBlank() && wellFormedUnicode(it) }) }
    internal fun key(): String = fingerprint(namespace, operation, target, change)
}

/** Host-created at session startup. Copying prevents later settings changes from broadening access. */
class SessionCapabilities(val sessionId: String, enabled: Set<String>) {
    val enabled: Set<String> = Collections.unmodifiableSet(enabled.toSet())
    init { require(sessionId.isNotBlank()) }
}

/** Host-issued for ONE task in ONE session. Capabilities never manufacture these grants.
 * Every grant names the full effect, not merely a tool, broad domain or target wildcard. */
class TaskAuthorization(val sessionId: String, val taskId: String, allowedWrites: Set<WriteEffect> = emptySet()) {
    val allowedWrites: Set<WriteEffect> = Collections.unmodifiableSet(allowedWrites.toSet())
    init { require(sessionId.isNotBlank() && taskId.isNotBlank()) }
}

sealed interface ExecutionReceipt {
    /** Execution has definitely completed, including a confirmed negative service response. */
    data class Confirmed(val payload: String, val isError: Boolean = false) : ExecutionReceipt
    /** Adapter MUST guarantee no side effect was attempted. After sending, return Unknown instead. */
    data class NotExecuted(val code: String, val pathChange: TerminalPathChange? = null) : ExecutionReceipt
    data class Unknown(val code: String = "execution_unconfirmed") : ExecutionReceipt
}

/** Fixed, content-free reasons for invalid input detected during pure tool preparation. */
enum class ToolInputRejection(val code: String) {
    INVALID_CONTENT("invalid_content"), CONTENT_POLICY("content_policy_rejected")
}

class ToolInputRejected(val reason: ToolInputRejection) : IllegalArgumentException(reason.code)

/** prepare is validation only: no I/O, prompting, permission requests or side effects. */
interface RegisteredTool {
    val definition: ToolDefinition
    fun prepare(arguments: ToolArguments): PreparedTool
}
/** Pure lookup of a previously executed call's input snapshot. The ledger still checks
 * the task, normalized request and entire effect; a call id alone never authorizes execution. */
interface CallScopedTool : RegisteredTool {
    fun prepareForCall(arguments: ToolArguments, callId: ToolCallId?): PreparedTool
    override fun prepare(arguments: ToolArguments) = prepareForCall(arguments, null)
}
/** Dispatcher-created execution data; no model-supplied identity or reconstructed authorization. */
class ToolExecutionContext internal constructor(
    val owner: RunExecutionOwner,
    val invocation: ToolInvocation,
    val authorization: TaskAuthorization,
    val cancelled: () -> Boolean
) {
    fun reportWaitTiming(timing: WaitTiming) = owner.reportWaitTiming(invocation, timing)

    fun reportTerminalTarget(target: app.daiyu.android.domain.runtime.TerminalExecutionTarget) {
        owner.reportTerminalTarget(invocation, target)
    }
}

class PreparedTool private constructor(
    val writeEffect: WriteEffect?,
    val execute: () -> ExecutionReceipt,
    private val contextualExecution: ((ToolExecutionContext) -> ExecutionReceipt)?,
    internal val isUserBarrier: Boolean = false,
    private val contextAdmission: ((ToolExecutionContext) -> ExecutionReceipt.NotExecuted?)? = null,
    internal val approveWrite: ((ToolExecutionContext) -> TaskAuthorization?)? = null,
    internal val repeatConfirmed: Boolean = false,
    private val beforeReservation: (() -> PreparedTool)? = null,
    private val beforeReplay: ((String) -> ExecutionReceipt.NotExecuted?)? = null,
    internal val approvalDeniedCode: ((ToolExecutionContext) -> String)? = null
) {
    constructor(writeEffect: WriteEffect? = null, execute: () -> ExecutionReceipt) : this(writeEffect, execute, null)
    internal val requiresContext: Boolean get() = contextualExecution != null
    internal fun admit(context: ToolExecutionContext?): ExecutionReceipt.NotExecuted? =
        contextAdmission?.invoke(checkNotNull(context) { "tool_execution_context_required" })
    internal fun execute(context: ToolExecutionContext?): ExecutionReceipt =
        contextualExecution?.invoke(checkNotNull(context) { "tool_execution_context_required" }) ?: execute()

    /** Re-snapshot trusted configuration once at the request boundary, before any ledger access.
     * The resolved plan still passes the full exact-effect and admission checks. A reserved
     * request is immutable; this callback never retries execution or alters an old receipt.
     */
    fun refreshBeforeReservation(refresh: () -> PreparedTool): PreparedTool =
        PreparedTool(writeEffect, execute, contextualExecution, isUserBarrier,
            contextAdmission, approveWrite, repeatConfirmed, refresh, beforeReplay, approvalDeniedCode)

    internal fun forReservation(): PreparedTool = beforeReservation?.invoke()?.also {
        check(it.beforeReservation == null) { "recursive_preparation_refresh" }
    } ?: this

    internal fun admitReplay(payload: String): ExecutionReceipt.NotExecuted? = beforeReplay?.invoke(payload)

    companion object {
        /** Revalidate a cached read result before delivery. May perform bounded reads,
         * but must not execute the original adapter, write, or change the cached receipt. */
        fun guardedRead(checkReplay: (String) -> ExecutionReceipt.NotExecuted?, execute: () -> ExecutionReceipt): PreparedTool =
            PreparedTool(null, execute, null, beforeReplay = checkReplay)

        /** A host consent callback for one exact effect; never mutates the run's frozen grant.
         * Called only for a fresh ledger reservation, outside validation and admission. */
        fun approvedWrite(effect: WriteEffect, approve: (ToolExecutionContext) -> TaskAuthorization?,
            admit: (ToolExecutionContext) -> ExecutionReceipt.NotExecuted?,
            repeatConfirmed: Boolean = false,
            approvalDeniedCode: ((ToolExecutionContext) -> String)? = null,
            execute: (ToolExecutionContext) -> ExecutionReceipt): PreparedTool =
            PreparedTool(effect, { error("tool_execution_context_required") }, execute,
                contextAdmission = admit, approveWrite = approve, repeatConfirmed = repeatConfirmed,
                approvalDeniedCode = approvalDeniedCode)

        fun userBarrier(): PreparedTool =
            PreparedTool(null, { error("user_barrier_requires_start") }, null, isUserBarrier = true)

        /** Execution receives context only after whole-batch validation and ledger reservation. */
        fun contextual(writeEffect: WriteEffect? = null, execute: (ToolExecutionContext) -> ExecutionReceipt): PreparedTool =
            PreparedTool(writeEffect, { error("tool_execution_context_required") }, execute)

        /** Optional pure context admission, checked for the whole batch before reservation/replay.
         * Return null to admit, or a rejection guaranteed to have attempted no side effects.
         * Like prepare, admit MUST NOT perform I/O, execute the tool or mutate external state.
         * Exceptions fail closed; execution still runs only for a new ledger reservation.
         */
        fun contextual(
            writeEffect: WriteEffect? = null,
            admit: (ToolExecutionContext) -> ExecutionReceipt.NotExecuted?,
            execute: (ToolExecutionContext) -> ExecutionReceipt
        ): PreparedTool = PreparedTool(writeEffect, { error("tool_execution_context_required") }, execute,
            contextAdmission = admit)
    }
}

/** Registration is explicit; unknown modules do not receive placeholder-success implementations. */
class ToolRegistry {
    private val tools = linkedMapOf<String, Pair<ToolDefinition, RegisteredTool>>()
    @Synchronized fun register(tool: RegisteredTool): ToolRegistry {
        val definition = tool.definition
        require(definition.name !in tools) { "duplicate_tool" }
        tools[definition.name] = definition to tool
        return this
    }
    @Synchronized fun snapshot(): ToolCatalog = ToolCatalog(tools.toMap())
}
class ToolCatalog internal constructor(tools: Map<String, Pair<ToolDefinition, RegisteredTool>>) {
    // Capture definitions at registration; adapters cannot swap their getter later.
    private val tools = tools.toMap()
    val definitions: List<ToolDefinition> = Collections.unmodifiableList(this.tools.values.map { it.first })
    fun available(session: SessionCapabilities): List<ToolDefinition> = definitions.filter { it.capability in session.enabled }
    fun restrictedTo(names: Set<String>): ToolCatalog = ToolCatalog(tools.filterKeys { it in names })
    fun withAdditional(additional: List<RegisteredTool>): ToolCatalog {
        val combined = tools.toMutableMap()
        additional.forEach { tool ->
            val definition = tool.definition
            require(definition.name !in combined) { "duplicate_tool" }
            combined[definition.name] = definition to tool
        }
        return ToolCatalog(combined)
    }
    internal fun find(name: String): Pair<ToolDefinition, RegisteredTool>? = tools[name]
}

internal fun fingerprint(vararg parts: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
    for (part in parts) {
        val bytes = part.toByteArray(Charsets.UTF_8)
        digest.update("${bytes.size}:".toByteArray(Charsets.US_ASCII)); digest.update(bytes)
    }
    return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
}
internal fun invocationKey(invocation: ToolInvocation, definition: ToolDefinition, arguments: ToolArguments): String =
    fingerprint(invocation.name, definition.version.toString(), arguments.canonicalJson())
