package app.daiyu.android.integration.tools

import android.database.sqlite.SQLiteDatabase
import app.daiyu.android.domain.runtime.RunExecutionOwner
import app.daiyu.android.domain.tools.*
import app.daiyu.android.media.GenerationAssetFence
import app.daiyu.android.media.GenerationAssetOwner
import app.daiyu.android.media.MessageGenerationAssets
import app.daiyu.android.model.generation.*
import app.daiyu.android.storage.GenerationAttemptBinding
import app.daiyu.android.storage.GenerationOutputReference
import app.daiyu.android.storage.SQLiteGenerationAttemptStore
import app.daiyu.android.storage.SQLiteGenerationOutputStore
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.TimeUnit

/** Called on the execution worker AFTER all children passed the real client preflight.
 * Must explicitly review this original frozen config, real invocation and exact paid write.
 * There is deliberately no default approval or capability-only/READ_ONLY fallback.
 */
internal fun interface GenerationRunApproval {
    fun review(request: GenerationRunReview): GenerationRunDecision
}
internal enum class GenerationRunDecision { APPROVED, DENIED }
internal class GenerationRunReview(
    val context: ToolExecutionContext,
    val config: GenerationRunConfig,
    val batch: GenerationRunConfig.Batch,
    plans: List<GenerationRequestPlan>,
    val effect: WriteEffect,
) {
    val plans: List<GenerationRequestPlan> = Collections.unmodifiableList(plans.toList())
}

/** Must enforce host/DNS/redirect policy, including the authenticated video content URL.
 * No allow-all implementation is supplied. This grant is separate from paid generation approval.
 */
internal fun interface GenerationDownloadAuthorization {
    fun allows(owner: GenerationAssetOwner, url: String): Boolean
}

internal data class GenerationRunItemResult(
    val identity: GenerationIdentity,
    val submission: Submission,
    val references: List<GenerationOutputReference>,
    val failures: Map<Int, GenerationFailure>,
    val summary: String = "",
) {
    override fun toString() = "GenerationRunItemResult(<redacted>)"
}
internal data class GenerationRunOutcome(
    val binding: GenerationAttemptBinding,
    val items: List<GenerationRunItemResult>,
    val configurationPaused: Boolean = false,
) {
    override fun toString() = "GenerationRunOutcome(<redacted>)"
}
internal sealed interface GenerationToolsCloseResult {
    data object Drained : GenerationToolsCloseResult
    data class Unknown(val reason: String) : GenerationToolsCloseResult
}

/** Leaf only: parent registers these tools with its EXISTING dispatcher/ledger.
 * All synchronous I/O runs on the parent-owned worker. Constructor/prepare/admit do no I/O.
 * Parent must persist the original tool call before dispatch, and own this leaf until drain.
 */
internal class RunGenerationTools(
    private val config: GenerationRunConfig?,
    private val owner: RunExecutionOwner,
    private val authorization: TaskAuthorization,
    private val accountScope: String,
    private val database: () -> SQLiteDatabase,
    private val assetsFactory: (GenerationAssetFence) -> MessageGenerationAssets,
    private val validateOwner: (GenerationAssetOwner) -> Boolean,
    private val approval: GenerationRunApproval,
    private val downloadAuthorization: GenerationDownloadAuthorization,
    private val http: GenerationHttp = UrlConnectionGenerationHttp(),
    // Exact-type test seam; production uses the same application DB for BOTH stores.
    private val attemptStoreFactory: (GenerationAttemptBinding) -> GenerationAttemptStore = {
        SQLiteGenerationAttemptStore(database, it)
    },
    // Production parent supplies Resources::createFence so readers share the owner gate.
    private val fenceFactory: (GenerationAssetOwner, (GenerationAssetOwner) -> Boolean) -> GenerationAssetFence =
        { assetOwner, validator -> GenerationAssetFence(assetOwner, validator) },
    private val configurationCurrent: () -> Boolean = { true },
) : AutoCloseable {
    init {
        require(accountScope.isNotBlank() && accountScope.length <= 200)
        require(authorization.taskId == owner.runId.value)
    }
    private val lock = Object()
    private var closed = false
    private var configurationPaused = false
    private var closeStarted = false
    private var closing = false
    private var closeFailed = false
    private var workers = 0
    private val fences = mutableListOf<GenerationAssetFence>()
    private val outcomes = linkedMapOf<String, GenerationRunOutcome>()
    private val cancellation = GenerationCancellation()

    internal val isConfigurationPaused: Boolean get() = synchronized(lock) { configurationPaused }

    internal fun pauseForConfiguration() {
        synchronized(lock) {
            if (closed || (workers == 0 && outcomes.isNotEmpty())) return
            configurationPaused = true
            outcomes.keys.toList().forEach { key -> outcomes[key] = outcomes.getValue(key).copy(configurationPaused = true) }
            lock.notifyAll()
        }
    }

    private fun canStartRequest(): Boolean {
        if (!runCatching(configurationCurrent).getOrDefault(false)) pauseForConfiguration()
        return synchronized(lock) { !closed && !configurationPaused }
    }

    val registeredTools: List<RegisteredTool> = config?.let { frozen ->
        listOf(false, true).mapNotNull { video ->
            val batches = frozen.batches.filter {
                (it.protocol.isVideo) == video
            }.associateBy { it.id }
            if (batches.isEmpty()) null else object : RegisteredTool {
                override val definition = ToolDefinition(
                    if (video) VIDEO_TOOL else IMAGE_TOOL, 1,
                    "Execute one parent-frozen, explicitly approved paid generation batch. " +
                        "Pending/unknown is not permission to resubmit under a new call ID.",
                    CAPABILITY, ToolEffect.WRITE,
                    ToolSchema(listOf(ArgumentField("batch_id", ArgumentType.Text(128, batches.keys))))
                )
                override fun prepare(arguments: ToolArguments): PreparedTool {
                    val batch = batches.getValue(arguments.text("batch_id"))
                    val canonical = arguments.canonicalJson()
                    val effect = writeEffect(accountScope, owner, frozen, batch)
                    require(effect in authorization.allowedWrites) { "generation_write_not_authorized" }
                    return PreparedTool.contextual(effect, admit = { context ->
                        admit(context, definition, canonical, effect)
                    }) { context ->
                        admit(context, definition, canonical, effect) ?: execute(context, frozen, batch, effect)
                    }
                }
            }
        }
    } ?: emptyList() // Unconfigured generation is never advertised.

    private fun admit(context: ToolExecutionContext, definition: ToolDefinition,
        arguments: String, effect: WriteEffect): ExecutionReceipt.NotExecuted? = when {
        context.owner !== owner -> ExecutionReceipt.NotExecuted("generation_owner_mismatch")
        context.authorization !== authorization -> ExecutionReceipt.NotExecuted("generation_authorization_mismatch")
        context.invocation.name != definition.name -> ExecutionReceipt.NotExecuted("generation_invocation_mismatch")
        runCatching { definition.schema.parse(context.invocation.arguments).canonicalJson() }.getOrNull() != arguments ->
            ExecutionReceipt.NotExecuted("generation_invocation_mismatch")
        effect !in context.authorization.allowedWrites -> ExecutionReceipt.NotExecuted("generation_write_not_authorized")
        synchronized(lock) { closed } -> ExecutionReceipt.NotExecuted("generation_closed")
        else -> null
    }

    /** Ordinary dynamic facade keeps the original call and the same exact invocation grant. */
    internal fun executeApproved(context: ToolExecutionContext, batch: GenerationRunConfig.Batch, station: AgentStation? = null): ExecutionReceipt {
        val frozen = config ?: return ExecutionReceipt.NotExecuted("generation_unconfigured")
        val effect = writeEffect(accountScope, owner, frozen, batch)
        if (context.owner !== owner || context.authorization !== authorization ||
            context.authorization.allowedWrites != setOf(effect) ||
            context.invocation.name != if (batch.protocol.isVideo) VIDEO_TOOL else IMAGE_TOOL)
            return ExecutionReceipt.NotExecuted("generation_invocation_mismatch")
        return execute(context, frozen, batch, effect, station)
    }

    private fun execute(context: ToolExecutionContext, frozen: GenerationRunConfig,
        batch: GenerationRunConfig.Batch, effect: WriteEffect, station: AgentStation? = null): ExecutionReceipt {
        // Never use synthetic/default owner or a random operation/call ID.
        val binding = GenerationAttemptBinding(context.owner.conversationId.value,
            context.owner.assistantMessageId.value, context.owner.runId.value,
            context.invocation.id.value, context.invocation.name)
        val assetOwner = GenerationAssetOwner(accountScope, binding)
        val fence = fenceFactory(assetOwner, validateOwner)
        require(fence.owner.fields() == assetOwner.fields()) { "generation_fence_owner_mismatch" }
        synchronized(lock) {
            if (closed) return ExecutionReceipt.NotExecuted("generation_closed")
            if (configurationPaused) return ExecutionReceipt.NotExecuted("generation_configuration_paused_redispatch_required")
            fences.add(fence)
            workers++
        }
        try {
            if (context.cancelled()) return ExecutionReceipt.NotExecuted("generation_cancelled")
            if (!validateOwner(assetOwner)) return ExecutionReceipt.NotExecuted("generation_owner_rejected")
            val assets = assetsFactory(fence)
            val io = GenerationIo(assets, attemptStoreFactory(binding),
                { url -> downloadAuthorization.allows(assetOwner, url) }, http,
                { context.cancelled() || synchronized(lock) { closed } }, cancellation, ::canStartRequest)
            val images = ImageGenerationClient(io)
            val videos = VideoGenerationClient(io)
            val isVideo = batch.protocol.isVideo
            val requests = batch.requests(binding::identity)
            // No approval and no POST if even the last sibling fails media/protocol preflight.
            val plans = try {
                requests.map { if (station != null) GenerationRequestPlan.station(it, station.settings, station.option, assets)
                    else if (isVideo) videos.prepare(it) else images.prepare(it) }
            } catch (failure: GenerationPreflightException) {
                return ExecutionReceipt.NotExecuted("generation_preflight_${failure.failure.name.lowercase()}")
            }
            if (context.cancelled() || cancellation.isCancellationRequested)
                return ExecutionReceipt.NotExecuted("generation_cancelled")
            if (approval.review(GenerationRunReview(context, frozen, batch, plans, effect)) != GenerationRunDecision.APPROVED)
                return ExecutionReceipt.NotExecuted("generation_approval_denied")
            if (context.cancelled() || cancellation.isCancellationRequested)
                return ExecutionReceipt.NotExecuted("generation_cancelled")
            // The original client also re-preflights the COMPLETE batch before its first POST.
            val progress = arrayOfNulls<GenerationRunItemResult>(plans.size)
            fun remember(index: Int, result: GenerationRunItemResult) = synchronized(lock) {
                progress[index] = result
                outcomes[binding.operationId] = GenerationRunOutcome(binding, progress.filterNotNull(), configurationPaused)
            }
            synchronized(lock) { outcomes[binding.operationId] = GenerationRunOutcome(binding, emptyList(), configurationPaused) }
            val submitted = io.submitPlans(plans) { plan ->
                (if (isVideo) videos.submit(plan) else images.submit(plan)).also { result ->
                    remember(plans.indexOf(plan), GenerationRunItemResult(plan.identity, result, emptyList(), emptyMap()))
                }
            }
            val outputStore = SQLiteGenerationOutputStore(database, assetOwner, assets)
            val items = submitted.mapIndexed { index, item ->
                val plan = plans[index]
                var result = item.submission
                var polls = 0
                val refs = mutableListOf<GenerationOutputReference>()
                val failures = linkedMapOf<Int, GenerationFailure>()
                val original = (result as? Submission.Pending)?.handle
                val reads = original?.let(::OriginalVideoReads)
                while (isVideo && original != null && reads != null && polls < frozen.maxPolls &&
                    !context.cancelled() && !cancellation.isCancellationRequested && canStartRequest()) {
                    if ((polls > 0 || station != null) && (!awaitPoll(context, if (station != null) 15L else 4L) || !canStartRequest())) break
                    result = videos.poll(plan, original)
                    polls++
                    remember(index, GenerationRunItemResult(item.identity, result, refs.toList(), failures.toMap()))
                    if (!reads.continueAfter(result)) break
                }
                if (result is Submission.Completed) result.outputs.forEach { output ->
                    if (output.failure != null) failures[output.index] = output.failure
                    else when (val committed = readGenerationAsset({ awaitPoll(context) && canStartRequest() }) {
                        io.downloadAndCommit(plan, output)
                    }) {
                        is GenerationAssetResult.Failed -> failures[output.index] = committed.reason
                        is GenerationAssetResult.Committed -> try {
                            // A local file receipt is NOT a registered reference. Only this successful
                            // same-DB read-back permits the asset ID to reach a tool payload.
                            val pending = assets.pending(committed.receipt)
                            refs.add(outputStore.register(GenerationAttempt(plan.identity, plan.fingerprint, plan.protocol), pending))
                        } catch (_: Exception) {
                            failures[output.index] = GenerationFailure.ASSET_REJECTED
                        }
                    }
                    remember(index, GenerationRunItemResult(item.identity, result, refs.toList(), failures.toMap()))
                }
                val summary = if (isVideo) refs.joinToString("\n") { reference ->
                    "视频:${reference.width}x${reference.height} 时长:${reference.durationMs / 1000.0}秒"
                } else refs.joinToString("\n") { reference ->
                    val options = plan.imageOptions
                    val dimension = options?.dimensionReport(reference.width, reference.height, plan.expectedSize).orEmpty()
                    val ratio = options?.aspectRatio?.takeUnless { it == "auto" } ?: reducedRatio(reference.width, reference.height)
                    "分辨率:${reference.width}x${reference.height} 比例:$ratio" + when {
                        "IMAGE_DIMENSIONS_UNVERIFIED" in dimension -> " IMAGE_DIMENSIONS_UNVERIFIED"
                        "IMAGE_DIMENSIONS_MISMATCH" in dimension -> " IMAGE_DIMENSIONS_MISMATCH"
                        "IMAGE_RESOLUTION_UNVERIFIED" in dimension -> " IMAGE_RESOLUTION_UNVERIFIED"
                        else -> ""
                    }
                }
                val countMismatch = if (!isVideo && result is Submission.Completed &&
                    refs.size != (plan.imageOptions?.count ?: 1)) "\nIMAGE_COUNT_MISMATCH" else ""
                GenerationRunItemResult(item.identity, result, refs.toList(), failures.toMap(), summary + countMismatch)
                    .also { remember(index, it) }
            }
            val outcome = synchronized(lock) {
                GenerationRunOutcome(binding, items, configurationPaused).also { outcomes[binding.operationId] = it }
            }
            if (outcome.configurationPaused) {
                if (items.all { it.submission is Submission.NotExecuted })
                    return ExecutionReceipt.NotExecuted("generation_configuration_paused_redispatch_required")
                if (items.any { (it.submission as? Submission.Unknown)?.reason?.let {
                        reason -> reason != GenerationFailure.CONFIGURATION_PAUSED } == true })
                    return ExecutionReceipt.Unknown("generation_pending_or_unconfirmed")
                return ExecutionReceipt.Confirmed(payload(outcome))
            }
            if (items.all { (it.submission as? Submission.Unknown)?.reason == GenerationFailure.REMOTE_FAILED })
                return ExecutionReceipt.Confirmed(payload(outcome), isError = true)
            // Keep partial references in the DB and host outcome snapshot, even on UNKNOWN.
            if (items.all { it.submission is Submission.Pending }) return ExecutionReceipt.Unknown("generation_pending_original_task")
            if (items.any { it.submission is Submission.Pending || it.submission is Submission.Unknown || it.failures.isNotEmpty() })
                return ExecutionReceipt.Unknown("generation_pending_or_unconfirmed")
            if (items.all { it.submission is Submission.NotExecuted })
                return ExecutionReceipt.NotExecuted("generation_not_executed")
            return ExecutionReceipt.Confirmed(payload(outcome))
        } catch (_: Exception) {
            // Conservative: after worker admission a store/approval/host error is not retry permission.
            return ExecutionReceipt.Unknown("generation_execution_unconfirmed")
        } finally {
            synchronized(lock) { workers--; lock.notifyAll() }
        }
    }

    /** Private host state: may contain signed provider URLs in Submission. Never log/export raw. */
    fun outcomes(): List<GenerationRunOutcome> = synchronized(lock) { outcomes.values.toList() }

    /** Synchronous local admission seal: no validator, transport, SQL or publication wait.
     * Never revokes the persisted owner's shared gate or accepted history readers.
     * Parent MUST then schedule close() on its cleanup worker and observe awaitClose().
     */
    fun revokeAdmission() {
        val captured = synchronized(lock) { closed = true; fences.toList() }
        captured.forEach { it.revokeAdmission() }
    }

    /** Seal admission, revoke EVERY publication fence, THEN abort transport; no external call under lock.
     * May wait for a publication/validator already inside a fence. Invoke off UI/controller locks.
     * Admission sealing is NOT cleanup: a preceding revokeAdmission() must not skip this work.
     */
    override fun close() {
        revokeAdmission()
        val captured = synchronized(lock) {
            closed = true
            if (closeStarted) return
            closeStarted = true
            closing = true
            fences.toList()
        }
        try {
            captured.forEach { it.revoke() }
            cancellation.cancel()
        } catch (_: Exception) {
            synchronized(lock) { closeFailed = true }
        } finally {
            synchronized(lock) { closing = false; lock.notifyAll() }
        }
    }

    /** Physical worker/registration exit AND HTTP cleanup; a cancel request alone is never drain.
     * Parent must separately wait for its dispatcher receipt persistence to finish.
     */
    fun awaitClose(timeoutMillis: Long): GenerationToolsCloseResult {
        require(timeoutMillis >= 0)
        val budget = TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        val start = System.nanoTime()
        synchronized(lock) {
            if (!closed) return GenerationToolsCloseResult.Unknown("generation_not_closed")
            if (!closeStarted) return GenerationToolsCloseResult.Unknown("generation_cleanup_not_started")
            while (closing || workers != 0) {
                val left = budget - (System.nanoTime() - start)
                if (left <= 0) return GenerationToolsCloseResult.Unknown("generation_worker_not_drained")
                TimeUnit.NANOSECONDS.timedWait(lock, left)
            }
            if (closeFailed) return GenerationToolsCloseResult.Unknown("generation_close_failed")
        }
        val remaining = (budget - (System.nanoTime() - start)).coerceAtLeast(0)
        val state = cancellation.awaitDrained(TimeUnit.NANOSECONDS.toMillis(remaining))
        return if (state.isDrained && state.cleanupFailures == 0) GenerationToolsCloseResult.Drained
        else GenerationToolsCloseResult.Unknown("generation_http_not_drained")
    }

    private fun awaitPoll(context: ToolExecutionContext, seconds: Long = 4L): Boolean {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
        synchronized(lock) {
            while (!closed && !configurationPaused && !context.cancelled() && !cancellation.isCancellationRequested) {
                val left = end - System.nanoTime()
                if (left <= 0) return true
                TimeUnit.NANOSECONDS.timedWait(lock, minOf(left, TimeUnit.MILLISECONDS.toNanos(100)))
            }
        }
        return false
    }
    private fun reducedRatio(width: Int, height: Int): String {
        if (width <= 0 || height <= 0) return "未知"
        fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)
        val divisor = gcd(width, height)
        return "${width / divisor}:${height / divisor}"
    }

    private fun payload(outcome: GenerationRunOutcome): String = JSONObject()
        .put("configuration_paused", outcome.configurationPaused)
        .put("items", JSONArray().also { array ->
        outcome.items.forEach { item ->
            array.put(JSONObject().put("item_id", item.identity.itemId)
                .put("status", when (item.submission) {
                    is Submission.Completed -> "completed"
                    is Submission.Pending -> "pending"
                    is Submission.Unknown -> "unknown"
                    is Submission.NotExecuted -> "not_executed"
                })
                .put("summary", item.summary)
                .put("assets", JSONArray().also { assets -> item.references.forEach {
                    assets.put(JSONObject().put("asset_id", it.receipt.assetId).put("output_index", it.outputIndex)
                        .put("kind", it.kind.name.lowercase()).put("mime_type", it.mimeType))
                } }))
        }
    }).toString()

    companion object {
        const val IMAGE_TOOL = "generate_images"
        const val VIDEO_TOOL = "generate_videos"
        const val CAPABILITY = "generation.paid"
        /** Pure: obtain permission for this EXACT effect after the runner supplies its real owner.
         * Stable persisted scope, not owner object identity, authorization/session ID or model call ID:
         * the central ledger matches semantic effects across sessions/tasks. Never replay another
         * owner's asset IDs or UNKNOWN, but keep same-owner new-call retries protected.
         */
        fun writeEffect(accountScope: String, owner: RunExecutionOwner,
            config: GenerationRunConfig, batch: GenerationRunConfig.Batch): WriteEffect {
            require(accountScope.isNotBlank() && accountScope.length <= 200)
            require(config.batches.any { it === batch })
            val scope = MessageDigest.getInstance("SHA-256").run {
                listOf("generation-owner-scope-v2", accountScope, owner.conversationId.value,
                    owner.runId.value, owner.assistantMessageId.value, batch.id).forEach { value ->
                    val bytes = value.toByteArray(Charsets.UTF_8)
                    update(java.nio.ByteBuffer.allocate(4).putInt(bytes.size).array())
                    update(bytes)
                }
                digest().joinToString("") { "%02x".format(it.toInt() and 255) }
            }
            return WriteEffect("generation", "submit_batch", scope, config.fingerprint)
        }
    }
}

/** Only a previously accepted handle may be read; this policy has no submit operation. */
internal class OriginalVideoReads(private val original: GenerationHandle) {
    private var remaining = 2
    fun continueAfter(result: Submission): Boolean = when (result) {
        is Submission.Pending -> result.handle == original
        is Submission.Unknown -> result.handle == original && remaining > 0 &&
            (result.reason == GenerationFailure.TRANSPORT || result.reason == GenerationFailure.HTTP &&
                result.statusCode in setOf(408, 429, 500, 502, 503, 504)) && consumeRetry()
        else -> false
    }
    private fun consumeRetry(): Boolean { remaining--; return true }
}

internal fun readGenerationAsset(allowRetry: () -> Boolean, read: () -> GenerationAssetResult): GenerationAssetResult {
    val first = read()
    return if (first is GenerationAssetResult.Failed && first.reason == GenerationFailure.TRANSPORT && allowRetry()) read() else first
}
