package app.daiyu.android.terminal.install

import android.content.Context
import app.daiyu.android.terminal.FrozenLinuxApproval
import app.daiyu.android.terminal.LinuxExecutionMode
import app.daiyu.android.terminal.LinuxRuntimePlatform
import app.daiyu.android.terminal.LinuxInstallation
import app.daiyu.android.terminal.LinuxSettingsCatalogAccess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID
import app.daiyu.android.terminal.install.LinuxInstallTrace.Step

/** Publication, registration and selection receipts; none opens a terminal. */
data class LinuxInstallState(
    val busy: Boolean = false,
    val unavailableReason: String? = null,
    val prepared: PreparedLinuxInstall? = null,
    val receipt: LinuxInstallReceipt? = null,
    val registration: FrozenLinuxApproval? = null,
    val registrationPending: Boolean = false,
    val registered: Boolean = false,
    val unknown: Boolean = false,
    val notice: String? = null,
    val recoveryBlocked: Boolean = false,
    val cleanupPending: Boolean = false,
    val operationFailed: Boolean = false,
    val discarding: Boolean = false,
    val canEndEmptyRequest: Boolean = false,
    val endedEmptyRequest: Boolean = false,
) {
    val canDiscard: Boolean get() = prepared != null && !busy && !unknown && !recoveryBlocked &&
        !cleanupPending && !registrationPending && !registered && receipt == null && registration == null
}

internal interface LinuxInstallTransactions {
    fun checkEmptyRecovery(prepared: PreparedLinuxInstall, retire: Boolean): EmptyRecovery = EmptyRecovery.BLOCKED
    fun prepare(artifact: LinuxRootfsArtifact, mirrorId: String, installation: LinuxInstallation): PreparedLinuxInstall
    fun install(prepared: PreparedLinuxInstall, cancellation: LinuxInstallCancellation): LinuxInstallReceipt
    fun confirmPublishedDurability(prepared: PreparedLinuxInstall): LinuxInstallReceipt
    fun retryCleanup(prepared: PreparedLinuxInstall): LinuxInstallReceipt? = error("linux_install_cleanup_not_retained")
    fun remember(prepared: PreparedLinuxInstall)
    fun rememberRegistration(prepared: PreparedLinuxInstall, approval: FrozenLinuxApproval)
    fun completeRegistration(prepared: PreparedLinuxInstall, approval: FrozenLinuxApproval)
    fun discard(prepared: PreparedLinuxInstall)
    fun recover(helpers: PackagedProotHelpers): RecoveredLinuxInstall?
    fun recoverChroot(abi: String): RecoveredLinuxInstall? = error("linux_chroot_recovery_unavailable")
}

private class RootlessInstallTransactions(private val installer: RootlessLinuxInstaller) : LinuxInstallTransactions {
    override fun prepare(artifact: LinuxRootfsArtifact, mirrorId: String, installation: LinuxInstallation) =
        installer.prepare(artifact, mirrorId, installation)
    override fun install(prepared: PreparedLinuxInstall, cancellation: LinuxInstallCancellation): LinuxInstallReceipt {
        cancellation.check()
        cancellation.trace?.preflight = LinuxInstallTrace.Preflight.REQUEST_JOURNAL
        installer.rememberRequest(prepared)
        cancellation.trace?.preflight = LinuxInstallTrace.Preflight.APPROVAL
        return installer.install(installer.approveDownloadAndInstall(prepared), cancellation)
    }
    override fun confirmPublishedDurability(prepared: PreparedLinuxInstall) = installer.confirmPublishedDurability(prepared)
    override fun retryCleanup(prepared: PreparedLinuxInstall) = installer.retryCleanup(prepared)
    override fun remember(prepared: PreparedLinuxInstall) = installer.rememberRequest(prepared)
    override fun rememberRegistration(prepared: PreparedLinuxInstall, approval: FrozenLinuxApproval) =
        installer.rememberRegistration(prepared, approval)
    override fun completeRegistration(prepared: PreparedLinuxInstall, approval: FrozenLinuxApproval) =
        installer.completeRegistration(prepared, approval)
    override fun discard(prepared: PreparedLinuxInstall) = installer.discardRequest(prepared)
    override fun recover(helpers: PackagedProotHelpers) = installer.recoverRequest(helpers)
    override fun checkEmptyRecovery(prepared: PreparedLinuxInstall, retire: Boolean) = installer.checkEmptyRecovery(prepared, retire)
    override fun recoverChroot(abi: String) = installer.recoverChrootRequest(abi)
}

/** Application-lived; retains the exact request and FrozenLinuxApproval across page recreation. */
class LinuxInstallCoordinator internal constructor(
    private val installer: LinuxInstallTransactions,
    private val helpers: () -> PackagedProotHelpers,
    private val privateRoot: File,
    private val catalog: LinuxSettingsCatalogAccess,
    private val worker: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    unavailableReason: String? = null,
    val executionMode: LinuxExecutionMode = LinuxExecutionMode.PROOT,
    private val chrootAbi: () -> String = { LinuxRuntimePlatform.requireSupported(LinuxExecutionMode.CHROOT) },
) : AutoCloseable {
    private val lock = Any()
    private val mutable = MutableStateFlow(LinuxInstallState(unavailableReason = unavailableReason))
    val state: StateFlow<LinuxInstallState> = mutable.asStateFlow()
    private var token: LinuxInstallCancellation? = null
    private var closed = false
    private var admissionEpoch = 0L
    private var activeOperation: Any? = null
    private var operationEpoch = 0L

    init { recoverInternal(explicit = false, end = null) }

    /** Rebuild descriptions and retire recorded requests. Probes require fresh approval. */
    internal fun recover(): Boolean = recoverInternal(explicit = true, end = null)

    internal fun endEmptyRequest(prepared: PreparedLinuxInstall): Boolean = recoverInternal(explicit = true, end = prepared)

    private fun recoverInternal(explicit: Boolean, end: PreparedLinuxInstall?): Boolean = submit(
        Step.RECOVER, recovering = true, fenceQueued = explicit, eligible = {
            if (end == null) !it.cleanupPending && (it.prepared == null || it.recoveryBlocked || it.unknown)
            else it.canEndEmptyRequest && it.unknown && it.prepared === end && executionMode == LinuxExecutionMode.CHROOT
        }, before = { it.copy(canEndEmptyRequest = false) }) { trace ->
        val original = synchronized(lock) { mutable.value }
        val recovered = if (executionMode == LinuxExecutionMode.CHROOT) installer.recoverChroot(chrootAbi())
            else installer.recover(helpers())
        trace?.recoverySnapshot(recovered, original.unknown)
        if (original.unknown) {
            val previous = checkNotNull(original.prepared)
            check(recovered != null && previous.installation == recovered.prepared.installation &&
                previous.artifact.id == recovered.prepared.artifact.id && previous.mirror == recovered.prepared.mirror) { "linux_install_unknown_request_changed" }
            // Repeat all checks on the separate, identity-bound confirmation click. A clean scan alone
            // cannot retire any request, nor can this path release a retained probe or delete its lock.
            val residue = recovered.residue
            if (explicit && executionMode == LinuxExecutionMode.CHROOT && recovered.unknown && !recovered.published &&
                recovered.registration == null && original.registration == null && original.receipt == null &&
                !original.registrationPending && residue?.lock == InstallResidue.Directory.PRESENT &&
                residue.staging == InstallResidue.Directory.PRESENT && residue.archive == InstallResidue.Archive.ABSENT &&
                !residue.other) {
                val result = installer.checkEmptyRecovery(recovered.prepared, retire = end != null)
                trace?.emptyRecovery(result)
                when (result) {
                    EmptyRecovery.REBOOT_REQUIRED -> original.copy(notice = "已记录空的安装目录。请重启手机（仅重启应用无效），再点「恢复安装」核对。")
                    EmptyRecovery.NO_BOOT_COUNT -> original.copy(notice = "无法确认手机重启记录，已保留原请求和写入锁。请导出诊断日志。")
                    EmptyRecovery.BLOCKED -> original.copy(notice = "目录不为空或无法核对原任务，已保留原请求和写入锁。请导出诊断日志。")
                    EmptyRecovery.READY -> original.copy(canEndEmptyRequest = true,
                        notice = "已确认手机重启，原请求和两个空目录均匹配。结束旧请求会保留原目录和锁，不会自动重装。")
                    EmptyRecovery.RETIRED -> {
                        check(end === previous)
                        LinuxInstallState(endedEmptyRequest = true, notice = "已结束旧请求，原目录和锁已保留。请点「安装环境」重新安装。")
                    }
                }
            } else original.copy(notice = recoveryNotice(recovered, trace != null))
        } else if (recovered == null) LinuxInstallState(notice = "未发现待恢复请求；未下载、执行或注册。")
        else if (!recovered.unknown && recovered.registration != null &&
            catalog.registrationRecorded(recovered.registration) &&
            catalog.load().none { it == recovered.registration.installation }) {
            // A previous approval (including a tombstone) completes this request. Recovery
            // never re-approves or manufactures a generation, and never clears UNKNOWN.
            installer.completeRegistration(recovered.prepared, recovered.registration)
            LinuxInstallState(registered = true, notice = "原注册请求已有持久记录，已退役；未恢复已撤销的授权或删除安装文件。")
        } else LinuxInstallState(prepared = recovered.prepared,
            receipt = if (recovered.published && !recovered.unknown)
                LinuxInstallReceipt(recovered.prepared.installation, false) else null,
            registration = recovered.registration, unknown = recovered.unknown,
            notice = if (recovered.unknown) recoveryNotice(recovered, trace != null)
                else "已只读重建原请求；未授予任何授权。请核对原路径、代次及 helper，并重新明确确认。")
    }

    private fun recoveryNotice(recovered: RecoveredLinuxInstall, tracing: Boolean): String {
        val residue = recovered.residue
        val finding = when {
            !recovered.unknown -> "本次未发现残留，但无法确认原任务已结束。"
            recovered.published -> "已发现环境文件，但仍有安装残留。"
            residue?.archive == InstallResidue.Archive.SHORT || residue?.archive == InstallResidue.Archive.EMPTY ->
                "临时下载包小于预期大小，无法确认原任务已结束。"
            residue?.lock == InstallResidue.Directory.PRESENT -> "检测到安装写入锁，无法确认原任务已结束。"
            else -> "检测到安装残留，无法确认原任务已结束。"
        }
        val next = if (tracing) "请导出诊断日志。" else "请开启诊断日志，点一次「恢复安装」后导出日志。"
        return "${finding}已保留原请求和文件。$next"
    }

    val blocksManual: Boolean get() = synchronized(lock) {
        val value = mutable.value
        value.busy || (value.prepared != null && !value.registered) || value.registrationPending || value.unknown || value.recoveryBlocked || value.cleanupPending
    }

    /** Only distribution and mirror IDs are accepted, never caller URLs, hashes, paths or ABI. */
    internal fun prepare(distribution: String, mirrorId: String): Boolean = submit(
        Step.PREPARE, distribution, eligible = { !it.unknown && !it.recoveryBlocked && !it.registrationPending && (it.prepared == null || it.registered) }
    ) {
        val packaged = if (executionMode == LinuxExecutionMode.PROOT) helpers() else null
        val abi = packaged?.abi ?: chrootAbi()
        val artifact = requireNotNull(LinuxRootfsCatalog.find(distribution, abi)) {
            "linux_install_unsupported_catalog_entry"
        }
        val generation = UUID.randomUUID().toString()
        val target = File(File(File(privateRoot, distribution), generation), "rootfs")
        val prepared = installer.prepare(artifact, mirrorId, LinuxInstallation(distribution,
            distribution, generation, target, packaged?.proot, packaged?.prootSha256.orEmpty(),
            packaged?.loader, packaged?.loaderSha256.orEmpty(), "/", emptyMap(), executionMode))
        synchronized(lock) { mutable.value = LinuxInstallState(busy = true, prepared = prepared) }
        installer.remember(prepared) // Durable description only; no download/registration capability.
        LinuxInstallState(prepared = prepared, notice = "请核对固定条目和完整目标；尚未下载或批准注册。")
    }

    internal fun discard(): Boolean = state.value.prepared?.let(::discard) ?: false

    internal fun discard(prepared: PreparedLinuxInstall): Boolean = submit(
        Step.DISCARD, eligible = { it.canDiscard && it.prepared === prepared },
        before = { it.copy(discarding = true) },
    ) {
        installer.discard(prepared)
        LinuxInstallState()
    }

    /** One install click covers publication, trusted registration and persisted selection. */
    internal fun downloadAndInstall(prepared: PreparedLinuxInstall): Boolean = submit(
        Step.INSTALL, eligible = { it.prepared === prepared && it.receipt == null && !it.unknown && !it.recoveryBlocked },
        cancellable = true,
    ) { trace ->
        val activeToken = synchronized(lock) { checkNotNull(token) }
        activeToken.trace = trace
        val epoch = synchronized(lock) { operationEpoch }
        val receipt = installer.install(prepared, activeToken)
        // Never register from a visible marker without a durable publication receipt.
        installedState(prepared, receipt, trace, epoch)
    }

    /** A click explicitly retries publication durability, not another download or registration. */
    internal fun confirmPublishedDurability(prepared: PreparedLinuxInstall): Boolean = submit(
        Step.CONFIRM, eligible = { it.prepared === prepared && it.receipt?.directorySyncConfirmed == false && !it.unknown }
    ) { trace -> installedState(prepared, installer.confirmPublishedDurability(prepared), trace) }

    internal fun retryCleanup(prepared: PreparedLinuxInstall): Boolean = submit(Step.CLEANUP, cleaning = true,
        eligible = { it.prepared === prepared && it.cleanupPending && !it.unknown }) { trace ->
        val returnedReceipt = installer.retryCleanup(prepared)
        val receipt = synchronized(lock) {
            mutable.value = mutable.value.copy(cleanupPending = false)
            returnedReceipt ?: mutable.value.receipt
        }
        if (receipt == null) LinuxInstallState(prepared = prepared,
            notice = "原任务资源已释放，请核对并重新批准原请求。")
        else installedState(prepared, receipt, trace)
    }

    private suspend fun installedState(prepared: PreparedLinuxInstall, receipt: LinuxInstallReceipt,
        trace: LinuxInstallTrace?, epoch: Long = synchronized(lock) { operationEpoch }): LinuxInstallState {
        val retainedRegistration = synchronized(lock) { mutable.value.registration }
        val published = LinuxInstallState(prepared = prepared, receipt = receipt, registration = retainedRegistration,
            notice = if (receipt.directorySyncConfirmed) "文件已持久化，正在启用环境。"
                else "文件已可见，发布状态待确认。请再次确认同一请求。")
        // Even a later freeze failure must not erase a publication receipt or enable re-download.
        synchronized(lock) { mutable.value = published.copy(busy = true) }
        if (!receipt.directorySyncConfirmed) return published
        trace?.enter(Step.FREEZE)
        val approval = retainedRegistration ?: catalog.freeze(receipt.installation)
        val frozen = published.copy(registration = approval)
        // Retain the original registration identity across persistence failures and restart.
        synchronized(lock) { mutable.value = frozen.copy(busy = true) }
        return registerAndSelect(prepared, approval, epoch, trace)
    }

    internal fun prepareRegistration(): Boolean = submit(Step.FREEZE, eligible = {
        it.receipt?.directorySyncConfirmed == true && it.registration == null && !it.unknown
    }) { trace ->
        val current = synchronized(lock) { mutable.value }
        val approval = catalog.freeze(checkNotNull(current.receipt).installation)
        val frozen = current.copy(registration = approval,
            notice = "正在完成环境设置。")
        synchronized(lock) { mutable.value = frozen.copy(busy = true) }
        registerAndSelect(checkNotNull(current.prepared), approval, synchronized(lock) { operationEpoch }, trace)
    }

    /** Explicit retry retains the exact frozen object after registration or selection failure. */
    internal fun approveRegistration(approval: FrozenLinuxApproval): Boolean = synchronized(lock) {
        val epoch = admissionEpoch
        submit(
            Step.REGISTER, eligible = { it.registration === approval && it.receipt?.directorySyncConfirmed == true && !it.registered },
            before = { it.copy(registrationPending = true) },
            fenceQueued = true,
        ) { trace ->
            val prepared = checkNotNull(synchronized(lock) { mutable.value.prepared })
            registerAndSelect(prepared, approval, epoch, trace)
        }
    }

    private suspend fun registerAndSelect(prepared: PreparedLinuxInstall, approval: FrozenLinuxApproval,
        epoch: Long, trace: LinuxInstallTrace?): LinuxInstallState {
        trace?.enter(Step.REGISTER)
        synchronized(lock) { mutable.value = mutable.value.copy(registrationPending = true) }
        installer.rememberRegistration(prepared, approval)
        val entries = catalog.approveInstallation(approval) {
            synchronized(lock) {
                !closed && admissionEpoch == epoch && mutable.value.registration === approval
            }
        }
        val active = entries.any { it == approval.installation }
        if (active) {
            // A completed catalog write is retained, but leaving the page must not start a new selection write.
            trace?.enter(Step.SELECT)
            catalog.select(approval.installation) {
                synchronized(lock) { !closed && admissionEpoch == epoch && mutable.value.registration === approval }
            }
        } else trace?.registrationRevoked()
        trace?.enter(Step.COMPLETE)
        installer.completeRegistration(prepared, approval)
        return synchronized(lock) { mutable.value }.copy(registrationPending = false, registered = true,
            notice = if (active) "环境已启用，重启应用后可用。"
                else "环境授权已撤销；未重新启用或改变当前选择。")
    }

    /** Direct token cancellation, also called on page revocation. Not just coroutine cancellation. */
    fun cancel() {
        val activeToken = synchronized(lock) { admissionEpoch++; token }
        activeToken?.cancel()
    }

    private fun submit(
        action: Step,
        distribution: String? = null,
        eligible: (LinuxInstallState) -> Boolean,
        cancellable: Boolean = false,
        fenceQueued: Boolean = false,
        recovering: Boolean = false,
        cleaning: Boolean = false,
        before: (LinuxInstallState) -> LinuxInstallState = { it },
        operation: suspend (LinuxInstallTrace?) -> LinuxInstallState,
    ): Boolean = synchronized(lock) {
        val original = mutable.value
        if (closed || original.unavailableReason != null || original.busy ||
            (original.cleanupPending && !cleaning) || (original.unknown && !recovering) || !eligible(original)) return@synchronized false
        token = if (cancellable) LinuxInstallCancellation() else null
        val epoch = admissionEpoch
        operationEpoch = epoch
        val identity = Any().also { activeOperation = it }
        mutable.value = before(original).copy(busy = true, notice = null, operationFailed = false)
        worker.launch {
            val trace = LinuxInstallTrace.begin(executionMode, action, distribution ?: original.prepared?.artifact?.distribution)
            // Linearize admission against page revocation/close, before the FIRST IO.
            // Once admitted, cancellation cannot discard a save's durability receipt.
            if (fenceQueued && !synchronized(lock) {
                val admitted = !closed && admissionEpoch == epoch && activeOperation === identity
                if (!admitted && activeOperation === identity) {
                    activeOperation = null
                    mutable.value = mutable.value.copy(busy = false,
                        notice = if (recovering) "已取消检查，请重新点击恢复安装。" else "已取消排队注册，请在本页重新提交原配置。")
                }
                admitted
            }) {
                trace?.queueCancelled()
                return@launch
            }
            val result = runCatching { operation(trace) }
            trace?.finish(result)
            synchronized(lock) {
                activeOperation = null
                token = null
                mutable.value = result.fold({ it.copy(busy = false, operationFailed = false, discarding = false) }, { failure ->
                    mutable.value.copy(busy = false, operationFailed = true, discarding = false,
                        receipt = (failure as? LinuxInstallCleanupPending)?.receipt ?: mutable.value.receipt,
                        cleanupPending = mutable.value.cleanupPending || failure is LinuxInstallCleanupPending,
                        unknown = mutable.value.unknown || failure is LinuxInstallProbeUnknown,
                        recoveryBlocked = mutable.value.recoveryBlocked || recovering,
                        notice = when {
                            failure is LinuxInstallCleanupPending -> "原任务清理未完成，暂时无法安装或注册。请重新清理原任务，保留状态为 UNKNOWN 的探针。"
                            recovering -> "未能确认恢复结果，已暂停安装。请保留原文件并导出诊断日志。"
                            failure is LinuxInstallProbeUnknown -> "探测终止结果 UNKNOWN：保留 staging、进程清理句柄及 writer 租约。禁止重试安装或清理锁。"
                            mutable.value.registrationPending -> "注册状态未知，请用同一配置重新确认。"
                            else -> "操作未确认成功：${failure.message?.take(160) ?: "linux_install_failed"}"
                        })
                })
            }
        }
        true
    }

    override fun close() {
        synchronized(lock) { closed = true }
        cancel()
        // Do not cancel a running IO coroutine: it owns the receipt/UNKNOWN cleanup decision.
        // The supervisor has no work once the current operation is done.
    }

    companion object {
        internal fun android(context: Context, catalog: LinuxSettingsCatalogAccess,
            mode: LinuxExecutionMode = LinuxExecutionMode.PROOT): LinuxInstallCoordinator {
            val application = context.applicationContext
            val runner = AndroidLinuxInstallProbeRunner(application)
            val installer = if (mode == LinuxExecutionMode.CHROOT) RootlessLinuxInstaller.forChroot(application, runner)
                else RootlessLinuxInstaller.forApp(application, runner)
            return LinuxInstallCoordinator(
                RootlessInstallTransactions(installer),
                PackagedProotHelperProvider(application)::resolve,
                File(application.filesDir.canonicalFile, if (mode == LinuxExecutionMode.CHROOT) "linux-chroot-installations" else "linux-installations"), catalog,
                unavailableReason = LinuxRuntimePlatform.unavailableReason(mode), executionMode = mode)
        }
    }
}
