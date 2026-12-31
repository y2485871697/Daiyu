package app.daiyu.android.terminal

import android.content.Context
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.diagnostics.RuntimeDiagnostics.Code
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** 管理终端会话、命令任务及其进程句柄；阻塞入口须在非主线程调用。
 * registry 关闭后仍保留进程句柄，应用重启后失效；路径映射由 LongShell/Linux 映射器负责。
 */
internal class LinuxTmpPngReadException(val reason: String, val guidance: String) : java.io.IOException(reason)

class TerminalRegistry(context: Context) : AutoCloseable {
    private val context=context.applicationContext
    private var configuration=TerminalConfiguration()
    private var scope:String?=null
    private var conversationOwner:String?=null
    private var journal:OperationJournal?=null
    private var selected:SelectedBackend?=null
    private var selectionError:String?=null
    private var selectedPaths: List<BackendPathIdentity>? = null
    @Volatile private var closed=false
    private val backendLock=Any()
    private val probeCleanups = mutableListOf<BackendProbeCleanup>()
    private val sessions=mutableSetOf<String>()
    private val directory=File(this.context.filesDir,"terminal-jobs").apply { TerminalDurability.ensureDirectory(this) }
    // Fault seams for deterministic tests; not schema/model configurable.
    internal var backendOverride:SelectedBackend?=null
    internal var startProcess:(ProcessBuilder)->Process={ it.start() }
    internal var startRootProcess: (SelectedBackend, String, String) -> Process = { backend, command, id ->
        RootScopeCommandProcess.open(this.context, backend, command, id)
    }
    internal var beforeJobSave:(()->Unit)?=null
    internal var processStartReader: (Long) -> String? = { processStart(it) }
    internal var processPidReader: (Process) -> Long = { processPid(it) }
    internal var processPidFailureReader: (Process) -> String = { TerminalProcessIdentity.pidFailure(it) }
    internal var processStartFailureReader: (Long) -> String = { TerminalProcessIdentity.startFailure(it) }
    internal var forceStopHostShell: (Int) -> Unit = { pid -> Os.kill(pid, OsConstants.SIGKILL) }
    internal var shellPidReader: (File) -> TerminalProcessIdentity.PidRead = {
        TerminalProcessIdentity.readShellReport(it, android.os.Process.myPid().toLong())
    }
    internal var daemonExecutable: () -> String? = {
        listOf("/system/bin/setsid", "/system/xbin/setsid").firstOrNull { File(it).canExecute() }
    }
    @Synchronized fun configure(sessionId:String, configuration:TerminalConfiguration, conversationOwnerId:String=sessionId) {
        check(scope==null) { "Registry configuration is immutable; create a new registry for a new run" }
        require(conversationOwnerId.matches(Regex("[A-Za-z0-9_-]{1,128}")))
        val frozen=configuration.copy(environment=configuration.environment.toMap(),linux=configuration.linux?.let {
            it.copy(shellArgv=it.shellArgv.toList(),identityArgv=it.identityArgv.toList(),environment=it.environment.toMap(),sharedMounts=it.sharedMounts.toMap()) })
        val boundJournal = OperationJournal(File(context.filesDir,"terminal-journal"),sessionId,
            binding = JSONObject().put("owner", conversationOwnerId).put("run", sessionId)
                .put("storage", directory.canonicalPath).put("configuration", configurationBinding(frozen)))
        val bindingResult = boundJournal.verifyBinding()
        check(bindingResult.optBoolean("ok")) { bindingResult.optString("error", "operation_binding_unavailable") }
        conversationOwner=conversationOwnerId
        journal=boundJournal
        this.configuration=frozen
        scope=sessionId
    }
    private fun configurationBinding(value: TerminalConfiguration): JSONObject = JSONObject()
        .put("backend", value.backend).put("root", value.root)
        .put("cwd", value.workingDirectory?.absolutePath ?: JSONObject.NULL)
        .put("environment", JSONObject(value.environment)).put("root_executable", value.rootExecutable)
        .put("linux", value.linux?.let { linux ->
            JSONObject().put("label", linux.label).put("environment_id", linux.environmentId)
                .put("argv", JSONArray(linux.shellArgv)).put("identity_argv", JSONArray(linux.identityArgv))
                .put("environment", JSONObject(linux.environment)).put("uid", linux.expectedUid)
                .put("daemon", linux.daemonSupported).put("cwd", linux.guestWorkingDirectory)
                .put("mounts", JSONObject(linux.sharedMounts)).put("root_scope", linux.rootScope?.binding() ?: JSONObject.NULL)
        } ?: JSONObject.NULL)

    val schemas:JSONArray get()=JSONArray().apply {
        put(schema("terminal_open","打开固定后端会话；验证身份失败不会执行命令；失效会话重放返回expired",true,fields("request_id" to "string"),listOf("request_id")))
        put(schema("terminal_exec","固定环境命令；sync限期等待；async/daemon已派发但结果unknown，凭job_id查询；不重发",true,
            fields("request_id" to "string","session_id" to "string","command" to "string","mode" to "string","timeout_ms" to "integer"),listOf("request_id","session_id","command")))
        put(schema("terminal_poll","读取有界实际日志及任务状态；不执行/重放命令",false,fields("job_id" to "string","offset" to "integer","limit" to "integer"),listOf("job_id")))
        put(schema("terminal_list","列本conversation daemon及本run普通任务；仅同app进程保留安全句柄",false,fields(),emptyList()))
        put(schema("terminal_stop","核实进程所有者后停止；丢失句柄拒绝按裸PID停止",true,fields("request_id" to "string","job_id" to "string"),listOf("request_id","job_id")))
        put(schema("terminal_close","关闭会话及普通任务；daemon仅同app进程独立于registry",true,fields("request_id" to "string","session_id" to "string"),listOf("request_id","session_id")))
    }
    private val dispatchLifecycle = Any()
    private var activeDispatches = 0
    fun execute(name:String,arguments:JSONObject):JSONObject {
        synchronized(dispatchLifecycle) {
            if (closed) return error("run_session_closed")
            activeDispatches++
        }
        return try { executeInternal(name, arguments) }
        finally { synchronized(dispatchLifecycle) { activeDispatches-- } }
    }
    /** Host-only: image bytes stay in memory, never in terminal job logs. */
    internal fun readLinuxTmpPng(path: String, cancelled: () -> Boolean): ByteArray {
        val pathBytes = path.toByteArray(Charsets.UTF_8)
        require(pathBytes.size <= 4096 && String(pathBytes, Charsets.UTF_8) == path &&
            path.startsWith("/tmp/") && '\u0000' !in path &&
            path.split('/').drop(2).none { it.isEmpty() || it == "." || it == ".." })
        synchronized(dispatchLifecycle) {
            check(!closed) { "run_session_closed" }
            activeDispatches++
        }
        var job: Job? = null
        fun checkActive() {
            if (closed || cancelled() || Thread.currentThread().isInterrupted)
                throw java.util.concurrent.CancellationException("linux_tmp_png_cancelled")
        }
        try {
            checkActive()
            check(configuration.backend == "linux" && configuration.linux != null) { "linux_backend_not_configured" }
            check(synchronized(backendLock) { selected != null || backendOverride != null }) {
                "linux_terminal_exec_required_before_read_image"
            }
            val binding = checkNotNull(journal) { "run_session_not_configured" }.verifyBinding()
            check(binding.optBoolean("ok")) { binding.optString("error", "operation_binding_unavailable") }
            val (b, dispatchPaths) = verified()
            check(b.name.startsWith("linux:")) { "linux_backend_required" }
            val session = synchronized(sessions) {
                check(!closed) { "run_session_closed" }
                checkNotNull(sessions.firstOrNull()) { "linux_terminal_exec_required_before_read_image" }
            }
            val id = UUID.randomUUID().toString()
            val current = Job(id, checkNotNull(scope), checkNotNull(conversationOwner), session,
                "sync", "", b, File(directory, "$id.log"), File(directory, "$id.script"), memoryOnly = true)
            job = current
            synchronized(jobs) {
                jobs.values.forEach(::releaseFinishedResources)
                jobs[id] = current
            }
            val encodedPath = java.util.Base64.getEncoder().encodeToString(pathBytes)
            val command = "command -v python3 >/dev/null 2>&1 || { printf 'ERR:python3_missing\\n'; exit 127; }\n" +
                "exec python3 -I -S -c '" + TMP_PNG_READER.replace("'", "'\\''") + "' '$encodedPath'"
            checkActive()
            synchronized(sessions) {
                synchronized(current) {
                    if (closed || session !in sessions || current.cancelRequested) {
                        current.state = "cancelled_before_dispatch"
                        throw java.util.concurrent.CancellationException("linux_tmp_png_cancelled")
                    }
                    current.state = "dispatching"
                }
            }
            if (backendOverride == null && BackendSelection.paths(context, configuration) != dispatchPaths)
                throw BackendUnavailable("backend_path_changed_not_executed")
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
            val process = try {
                if (b.rootScope != null) startRootProcess(b, command, id)
                else startProcess(b.builder(b.shell + listOf("-c", command)).redirectErrorStream(true))
            } catch (failure: PtyStartupFailure) {
                current.startupCleanup = failure.cleanup
                current.unknown = true
                current.state = "startup_unknown"
                throw java.io.IOException("linux_tmp_png_startup_unknown_not_replayed", failure)
            }
            val handle = captureOwnedProcess(process)
            synchronized(current) {
                current.handle = handle
                current.processIdentityFailure = handle.identityFailure
                current.state = "dispatched"
            }
            startLogPump(current, process)
            if (b.rootScope == null) runCatching { process.outputStream.close() }
            applyCancellation(current)
            while (!current.pumpFinished || process.isAlive) {
                checkActive()
                if (current.cancelRequested) throw java.util.concurrent.CancellationException("linux_tmp_png_cancelled")
                if (System.nanoTime() >= deadline) throw java.io.IOException("linux_tmp_png_timeout_not_replayed")
                process.waitFor(50, TimeUnit.MILLISECONDS)
                current.reader?.join(50)
            }
            checkActive()
            check(!current.unknown && !current.truncated && current.outputComplete) { "linux_tmp_png_output_incomplete" }
            val exit = if (process is RootScopeCommandProcess) process.exitCodeOrNull() else process.exitValue()
            return decodeLinuxTmpPng(checkNotNull(current.memoryOutput).toByteArray(), exit)
        } catch (failure: Exception) {
            if (failure is InterruptedException) Thread.currentThread().interrupt()
            job?.let {
                if (it.handle == null && it.startupCleanup == null && it.state != "cancelled_before_dispatch")
                    it.state = "start_failed"
            }
            throw failure
        } finally {
            val interrupted = Thread.interrupted()
            try {
                job?.let {
                    if (it.startupCleanup != null || (it.handle != null && (!it.pumpFinished || it.unknown))) it.cancelRequested = true
                    try { applyCancellation(it) } finally {
                        it.memoryOutput = null
                        synchronized(jobs) {
                            it.dispatchFinished = true
                            releaseFinishedResources(it)
                            forgetDrainedImageRead(it)
                        }
                    }
                }
            } finally {
                synchronized(dispatchLifecycle) { activeDispatches-- }
                if (interrupted) Thread.currentThread().interrupt()
            }
        }
    }

    private fun decodeLinuxTmpPng(wire: ByteArray, exitCode: Int?): ByteArray {
        check(wire.size <= MAX_TMP_PNG_WIRE_BYTES && wire.all { it >= 0 }) { "linux_tmp_png_invalid_ascii" }
        val text = String(wire, Charsets.US_ASCII)
        val line = when {
            text.endsWith("\r\n") -> text.dropLast(2)
            text.endsWith("\n") -> text.dropLast(1)
            else -> throw java.io.IOException("linux_tmp_png_incomplete_frame")
        }
        if (line == "ERR:python3_missing" && exitCode == 127) throw LinuxTmpPngReadException("linux_tmp_png_python3_required",
            "请用当前已授权 Linux 的 terminal_exec 和包管理器安装 python3；不要切换环境")
        if (exitCode == 1 && line in setOf("ERR:invalid_path", "ERR:not_regular", "ERR:too_large", "ERR:not_png", "ERR:open_or_read_failed"))
            throw LinuxTmpPngReadException("linux_tmp_png_" + line.removePrefix("ERR:"),
                if (line == "ERR:too_large") "单张 PNG 不能超过 128 KiB，请在当前 Linux 优先拆分拼图，必要时缩小单帧尺寸后重试"
                else "请检查当前Linux /tmp下的本次PNG文件")
        check(exitCode == 0 && line.startsWith("PNG:")) { "linux_tmp_png_reader_failed" }
        val encoded = line.substring(4)
        val bytes = try { java.util.Base64.getDecoder().decode(encoded) }
            catch (failure: IllegalArgumentException) { throw java.io.IOException("linux_tmp_png_invalid_base64", failure) }
        check(java.util.Base64.getEncoder().encodeToString(bytes) == encoded && bytes.size in 33..MAX_TMP_PNG_BYTES &&
            bytes.copyOfRange(0, 8).contentEquals(PNG_SIGNATURE)) { "linux_tmp_png_invalid_png" }
        return bytes
    }

    private fun executeInternal(name:String,arguments:JSONObject):JSONObject {
        if(name !in names) return error("unknown_tool")
        if(scope==null) return error("run_session_not_configured")
        if (closed) return error("run_session_closed")
        try {
            val binding = journal!!.verifyBinding()
            if (!binding.optBoolean("ok")) return binding
            val defs=schemas
            val definition=(0 until defs.length()).map { defs.getJSONObject(it) }.first { it.getString("name")==name }.getJSONObject("parameters")
            val props=definition.getJSONObject("properties"); val required=definition.getJSONArray("required")
            for(i in 0 until required.length()) require(arguments.has(required.getString(i)))
            arguments.keys().forEach { key ->
                require(props.has(key)); val value=arguments.get(key)
                require(if(props.getJSONObject(key).getString("type")=="integer") value is Number && value.toDouble()==value.toLong().toDouble() else value is String)
            }
            if(name=="terminal_poll") return poll(arguments)
            if(name=="terminal_list") return listJobs()
            val effective = if (name == "terminal_exec") TerminalArguments.execution(arguments) else JSONObject(arguments.toString())
            val identity = if (name == "terminal_exec") TerminalArguments.identity(effective) else effective
            val result=journal!!.once(effective.getString("request_id"),name,identity) {
                val receipt = try { when(name) {
                    "terminal_open" -> open()
                    "terminal_exec" -> exec(effective)
                    "terminal_stop" -> stop(arguments.getString("job_id"))
                    "terminal_close" -> closeSession(arguments.getString("session_id"))
                    else -> error("unknown_tool")
                } } catch(e:BackendUnavailable) { error(e.code).apply {
                    e.pathChange?.let { put("path_change", it) }
                    e.suRenewal?.let { put("su_renewal", it) }
                    if(e.code.startsWith("linux_")) put("installation_entry",configuration.linux?.installationEntry ?: "settings://terminal/linux")
                    if(e.code.startsWith("root_")) put("required_identity","root; user command not executed")
                } } catch(_:IllegalArgumentException) { error("invalid_arguments") }
                // Process snapshot only, not an input, fingerprint or authorization signal.
                if ((name == "terminal_open" || name == "terminal_exec") &&
                    (configuration.root || configuration.linux?.rootScope != null)) {
                    runCatching { receipt.put("ksu_witness", KsuWitness.diagnostic()) }
                }
                receipt
            }
            result.remove("ksu_witness") // local journal only, including on replay
            if(name=="terminal_open" && result.optBoolean("ok") && !synchronized(sessions) { result.optString("session_id") in sessions })
                return error("session_expired_not_reopened").put("state","expired").put("session_id",result.optString("session_id"))
            return result
        } catch(_:IllegalArgumentException) { return error("invalid_arguments") }
        catch(_:org.json.JSONException) { return error("invalid_arguments") }
        catch(_:Exception) { return error("operation_journal_unavailable").put("execution","unknown") }
    }
    private fun pathError(expected: List<BackendPathIdentity>?, actual: List<BackendPathIdentity>,
        phase: String): BackendUnavailable? {
        if (expected == actual) return null
        return BackendUnavailable(BACKEND_PATH_CHANGED,
            pathChange = "$phase:${BackendSelection.describeChange(configuration, expected, actual)}")
    }

    private fun previousDispatchSettled(): Boolean = synchronized(jobs) {
        jobs.values.filter { it.scope == scope && it.owner == conversationOwner }.all { job ->
            releaseFinishedResources(job)
            synchronized(job) {
                val done = job.completion
                job.dispatchFinished && job.startupCleanup == null && !job.unknown &&
                    (job.state in setOf("start_failed", "cancelled_before_dispatch") ||
                        (done?.execution == "executed" && done.exitCode != null &&
                            (job.backend.rootScope == null || done.scopeDrained)))
            }
        }
    }

    private data class Verified(val backend: SelectedBackend, val paths: List<BackendPathIdentity>?)
    private fun verified(): Verified = synchronized(backendLock) { Verified(backend(), selectedPaths) }

    private fun backend():SelectedBackend {
        return synchronized(backendLock) {
            backendOverride?.let { return@synchronized it }
            selectionError?.let { throw BackendUnavailable(it) }
            try {
                // Revalidate only between requests. From this first observation until dispatch the
                // actual inode is strict, even when a second replacement contains identical bytes.
                val candidate = selectedPaths?.let { pin ->
                    val current = BackendSelection.paths(context, configuration)
                    if (current != pin) {
                        val eligible = SuTransportRenewal.canReuse(pin, current)
                        if (!eligible || !previousDispatchSettled()) {
                            val failure = checkNotNull(pathError(pin, current, "reuse"))
                            if (failure.pathChange?.startsWith("reuse:su:transport") != true) throw failure
                            throw BackendUnavailable(failure.code, pathChange = failure.pathChange,
                                suRenewal = SuTransportRenewal.rejection(pin, current, eligible))
                        }
                    }
                    current
                }
                if (configuration.backend == "linux" && configuration.linux == null) throw BackendUnavailable("linux_backend_not_configured")
                if (configuration.backend == "android" && configuration.root)
                    BackendSelection.requireRootExecutable(configuration.rootExecutable)
                val before = BackendSelection.paths(context, configuration)
                candidate?.let { pin -> pathError(pin, before, "before_probe")?.let { throw it } }
                val fresh = BackendSelection.select(context, configuration)
                val paths = BackendSelection.paths(context, configuration)
                pathError(before, paths, "probe")?.let { throw it }
                selected?.let { if (fresh != it || paths != candidate) throw BackendUnavailable("backend_identity_changed_not_executed") }
                if (selected == null) selected = fresh
                selectedPaths = paths
                fresh
            } catch(e:BackendUnavailable) {
                e.cleanup?.let { synchronized(probeCleanups) { probeCleanups.add(it) } }
                // A failed probe never changes the pin or retries the request.
                if (!e.canRecheckPaths(selected != null && selectedPaths != null)) selectionError = e.code
                throw e
            }
        }
    }
    private fun open():JSONObject {
        val b=backend(); val id=UUID.randomUUID().toString()
        synchronized(sessions) { if (closed) return error("run_session_closed"); sessions.add(id) }
        return identity(b).put("session_id",id).put("session_semantics","fixed_environment_command_shell; no persistent shell variables or cwd")
    }
    private fun exec(args:JSONObject):JSONObject {
        val session=args.getString("session_id")
        if(!synchronized(sessions) { session in sessions }) return error("session_closed_or_unknown")
        val command=args.getString("command"); require(command.isNotBlank() && command.length<=32768 && !command.contains('\u0000'))
        val mode=args.optString("mode","sync"); require(mode in setOf("sync","async","daemon"))
        val timeout=args.optLong("timeout_ms",30000); require(timeout in 1..120000)
        val (b, dispatchPaths) = verified()
        val argv=if(mode=="daemon" && b.rootScope == null) {
            if(!b.daemonSupported) return error("daemon_not_supported_by_backend")
            val executable=daemonExecutable() ?: return error("daemon_detach_unavailable")
            if(b.name!="android" || b.root) return error("daemon_detach_not_supported_for_selected_identity")
            listOf(executable,"-w","--")+b.shell
        } else b.shell
        val id=UUID.randomUUID().toString()
        val job=Job(id,scope!!,conversationOwner!!,session,mode,command,b,File(directory,"$id.log"),File(directory,"$id.script"))
        try {
            synchronized(jobs) {
                jobs.values.forEach(::releaseFinishedResources)
                // Durable pending metadata must precede process launch and command dispatch.
                jobs[id]=job // Even reservation persistence failure remains inspectable in this process.
                saveJob(job)
            }
            if (closed || !synchronized(sessions) { session in sessions }) job.cancelRequested=true
            val prefix=b.guestCwd?.let { "cd -- '"+it.replace("'","'\\''")+"' || exit 125\n" }.orEmpty()
            // Host shells report their own PID through a private, pre-created file; guest paths and
            // owned root scopes never use it.
            val pidReport=if (b.rootScope == null && b.guestCwd == null) File(directory,"$id.pid") else null
            val pidReportLine=pidReport?.let {
                it.createNewFile(); android.system.Os.chmod(it.path,384)
                job.pidReport=it
                "{ printf '%s\\n' \"\$\$\" > '"+it.path.replace("'","'\\''")+"'; } 2>/dev/null\n"
            }.orEmpty()
            val bytes=(pidReportLine+prefix+COMMAND_PAGER_SETUP+command+"\n").toByteArray(Charsets.UTF_8)
            require(bytes.size<=MAX_SCRIPT_BYTES)
            java.io.FileOutputStream(job.script).use { it.write(bytes); it.fd.sync() }
            android.system.Os.chmod(job.script.path,384) // 0600, private bounded stdin, no blocking pipe write.
            job.log.createNewFile()
            synchronized(sessions) {
                synchronized(job) {
                    if (closed || session !in sessions || job.cancelRequested) {
                        job.state = "cancelled_before_dispatch"
                        return error("session_closed_before_dispatch").put("job_id", id)
                    }
                    // A short claim is the dispatch linearization point; no process I/O under this lock.
                    job.state = "dispatching"
                }
            }
            if (backendOverride == null) {
                pathError(dispatchPaths, BackendSelection.paths(context, configuration), "dispatch")?.let { failure ->
                    job.state = "start_failed"
                    return error(failure.code).put("job_id", id).put("path_change", failure.pathChange)
                }
            }
            val startedAt=System.nanoTime()
            val process=try {
                if (b.rootScope != null) startRootProcess(b, command, id)
                else startProcess(b.builder(argv).redirectErrorStream(true).redirectInput(job.script))
            } catch (failure: PtyStartupFailure) {
                job.startupCleanup = failure.cleanup
                job.markUnknown("pty_startup_unknown_not_replayed"); job.state = "startup_unknown"
                saveJob(job)
                return dispatchedError(job, "pty_startup_unknown_not_replayed")
            }
            catch(_:Exception) { job.state="start_failed"; saveJob(job); return error("process_start_failed").put("job_id",id) }
            val handle = captureOwnedProcess(process, job.pidReport)
            synchronized(job) {
                job.handle = handle
                job.processIdentityFailure = handle.identityFailure
                job.state = "dispatched"
            }
            startLogPump(job,process)
            applyCancellation(job)
            try { saveJob(job) } catch(_:Exception) { job.unknown=true; return dispatchedError(job,"job_metadata_commit_unknown_not_replayed") }
            if(job.cancelRequested) return dispatchedError(job,"session_closed_during_dispatch_unknown")
            if(mode!="sync") return identity(b).put("execution","unknown").put("job_id",id).put("state","dispatched")
                .put("lifetime",if(mode=="daemon") "independent_of_registry_only_while_same_app_process_lives" else "session")
            val remaining=timeout-TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-startedAt)
            val completed=try { remaining>0 && process.waitFor(remaining,TimeUnit.MILLISECONDS) }
                catch(_:InterruptedException) { Thread.currentThread().interrupt(); false }
            if(!completed && Thread.currentThread().isInterrupted) job.markUnknown("wait_interrupted")
            if(completed) job.reader?.join(200)
            try { saveJob(job) } catch(_:Exception) { job.unknown=true; return dispatchedError(job,"job_metadata_commit_unknown_not_replayed") }
            val result = page(job,0,16384)
            return result.put("ok", completed || result.optBoolean("wait_pending") || result.optString("execution") == "executed").apply {
                if(!completed && optString("execution") == "unknown" && !optBoolean("wait_pending"))
                    put("error","timeout_outcome_unknown_not_replayed").put("unknown_reason",
                        optString("unknown_reason").ifBlank { "timeout_outcome_unknown_not_replayed" })
            }
        } catch(_:Exception) {
            if(job.handle!=null || job.startupCleanup!=null) { job.unknown=true; return dispatchedError(job,"command_delivery_unknown_not_replayed") }
            // No Process was returned: retain the journal, but allow this original registry to drain.
            job.state = "start_failed"
            return error("job_preparation_failed_not_dispatched").put("job_id",id)
        } finally {
            applyCancellation(job)
            if (job.handle == null) { job.script.delete(); job.pidReport?.delete() }
            synchronized(jobs) {
                job.dispatchFinished = true
                releaseFinishedResources(job)
            }
        }
    }
    private fun dispatchedError(job: Job, code: String): JSONObject {
        job.markUnknown(code)
        // Preserve the reason even when the initial metadata commit failed. Never redispatch.
        runCatching { saveJob(job) }
        return identity(job.backend).put("ok", false).put("error", code).put("unknown_reason", job.unknownReason)
            .put("execution", "unknown").put("job_id", job.id).put("state", job.state)
    }
    private fun startLogPump(job:Job,process:Process) {
        val memory = job.memoryOutput
        check(!job.memoryOnly || memory != null)
        val quota = if (memory == null) MAX_LOG_BYTES else MAX_TMP_PNG_WIRE_BYTES
        job.reader=Thread {
            try {
                process.inputStream.use { input -> (memory ?: java.io.FileOutputStream(job.log)).use { output ->
                    val bytes=ByteArray(8192); var retained=0; var n=input.read(bytes)
                    while(n>=0) {
                        val keep=minOf(n,quota-retained)
                        if(keep>0) { output.write(bytes,0,keep); output.flush(); retained+=keep }
                        if(keep<n) job.truncated=true
                        n=input.read(bytes) // drain/discard beyond quota, never accumulate unbounded output
                    }
                } }
            } catch(_:Exception) { job.markUnknown("output_read_failed") }
            finally {
                if (process is RootScopeCommandProcess && process.outputTruncated) job.truncated = true
                job.script.delete(); job.pidReport?.delete(); job.outputComplete=true
            }
            try {
                // Drain ownership without demanding an exit code: a root scope may close without X.
                while (!process.waitFor(30_000, TimeUnit.MILLISECONDS)) { }
            } catch (_: InterruptedException) { job.markUnknown("wait_interrupted"); Thread.currentThread().interrupt() }
            catch (_: Exception) { job.markUnknown("process_wait_failed") }
            finally {
                job.pumpFinished = true
                try { synchronized(jobs) { releaseFinishedResources(job); forgetDrainedImageRead(job) } }
                catch (_: InterruptedException) { job.unknown = true; Thread.currentThread().interrupt() }
                catch (_: Exception) { job.unknown = true }
                // Never run catalog callbacks while holding the registry or job monitor.
                job.rootDrain?.complete(job.outputComplete && job.completion?.exitCode != null)
            }
        }.apply { isDaemon=true; name="terminal-log-${job.id}"; start() }
    }
    private fun poll(args:JSONObject):JSONObject = synchronized(jobs) { pollLocked(args) }
    private fun pollLocked(args:JSONObject):JSONObject {
        val id=args.getString("job_id"); require(id.matches(Regex("[a-f0-9-]{36}")))
        val offset=args.optLong("offset",0); val limit=args.optInt("limit",16384); require(offset>=0 && limit in 1..65536)
        val job=synchronized(jobs) { jobs[id] }
        if(job!=null) {
            if(!owns(job)) return error("job_not_owned_by_conversation_or_run")
            return page(job,offset,limit).also { releaseFinishedResources(job) }
        }
        val meta=File(directory,"$id.json")
        if(!meta.isFile) return error("job_not_found")
        val record=readRecord(meta); if(!owns(record)) return error("job_not_owned_by_conversation_or_run")
        return readLog(File(directory,"$id.log"),offset,limit).put("job_id",id).put("backend",record.getString("backend"))
            .apply { if (record.opt("job_id") == id) putRecordedIdentity(record) }
            .put("state","unknown_after_process_restart").put("exit_code",JSONObject.NULL).put("execution","unknown")
            .put("unknown_reason", app.daiyu.android.domain.TerminalUnknownDiagnostic.validatedReason(record.optString("unknown_reason"))
                ?: "historical_exit_receipt_missing").put("live_handle_available", false)
    }
    private fun page(job:Job,offset:Long,limit:Int):JSONObject = synchronized(job) {
        if (job.memoryOnly) return@synchronized error("job_output_not_terminal_log").put("job_id", job.id)
        val outputComplete = job.outputComplete
        val completion = job.completion
        val process=job.handle?.process; val running=process?.isAlive ?: false
        val exitCode = if (completion != null) completion.exitCode else if (process == null || running) null else if (process is RootScopeCommandProcess)
            process.exitCodeOrNull() else process.exitValue()
        readLog(job.log,offset,limit).put("job_id",job.id).put("backend",job.backend.name).put("uid",job.backend.uid).put("root",job.backend.root)
            .put("host_uid",android.os.Process.myUid()).put("host_root",job.backend.root)
            .put("guest_uid",if(job.backend.name.startsWith("linux:")) job.backend.uid else JSONObject.NULL)
            .put("environment_id",job.backend.environmentId).put("mode",job.mode)
            .put("owner",job.owner).put("scope",job.scope).put("session_id",job.session)
            .put("lifetime",if(job.mode=="daemon") "independent_of_registry_only_while_same_app_process_lives" else "session")
            .put("state",completion?.state ?: if(process==null) job.state else if(running) "running" else "exited")
            .put("process_identity_failure", job.processIdentityFailure ?: job.handle?.identityFailure ?: JSONObject.NULL)
            .put("live_handle_available", process != null && running)
            .put("exit_code",exitCode ?: JSONObject.NULL)
            .put("scope_drain_required", job.backend.rootScope != null)
            .put("unknown_reason", job.unknownReason ?: when {
                job.cancelRequested -> "session_closed_during_dispatch_unknown"
                !running && outputComplete && exitCode == null && job.state == "dispatched" -> "exit_receipt_missing"
                else -> null
            })
            .put("scope_drain_confirmed", completion?.scopeDrained ?: (process is RootScopeCommandProcess && !running))
            .put("execution",completion?.execution ?: if(process==null) (if(job.state in setOf("start_failed", "cancelled_before_dispatch")) "not_executed" else "unknown") else if(running || exitCode == null || job.unknown || !outputComplete) "unknown" else "executed")
            .put("wait_pending", job.mode == "sync" && process != null && !job.unknown && !job.cancelRequested &&
                (running || (exitCode != null && !outputComplete)))
            .put("stderr_merged",true).put("log_truncated",job.truncated).put("output_complete",outputComplete)
    }
    private fun readLog(file:File,offset:Long,limit:Int):JSONObject {
        if(!file.exists()) return JSONObject().put("ok",true).put("stdout","").put("stdout_base64","").put("total_bytes",0).put("log_available",false)
        return RandomAccessFile(file,"r").use { input ->
            val size=minOf(input.length(),MAX_LOG_BYTES.toLong()); require(offset<=size); input.seek(offset)
            val bytes=ByteArray(minOf(limit.toLong(),size-offset).toInt()); input.readFully(bytes)
            JSONObject().put("ok",true).put("stdout",String(bytes,Charsets.UTF_8)).put("stdout_base64",android.util.Base64.encodeToString(bytes,android.util.Base64.NO_WRAP))
                .put("offset",offset).put("next_offset",offset+bytes.size).put("has_more",offset+bytes.size<size).put("total_bytes",size)
        }
    }
    private fun captureOwnedProcess(process: Process, pidReport: File? = null): OwnedProcess {
        // This transport owns a native cgroup. The launcher PID is not the guest's identity.
        if (process is RootScopeCommandProcess) return OwnedProcess(process, -1L, null, null)
        var pidFailure: String? = null
        var pid = try { processPidReader(process) }
        catch (failure: Exception) {
            pidFailure = TerminalProcessIdentity.pidFailureCode(failure)
            -1L
        } catch (failure: LinkageError) {
            pidFailure = TerminalProcessIdentity.pidFailureCode(failure)
            -1L
        }
        if (pid <= 0L && pidFailure == null) {
            pidFailure = try { processPidFailureReader(process) }
            catch (failure: Exception) { TerminalProcessIdentity.pidFailureCode(failure) }
            catch (failure: LinkageError) { TerminalProcessIdentity.pidFailureCode(failure) }
        }
        if (pid <= 0L && pidReport != null) {
            val reported = awaitShellPid(process, pidReport)
            pid = reported.pid
            pidFailure = reported.failure
            if (pid > 0L) pidReport.delete()
        }
        var startFailure: String? = null
        val start = if (pid > 0L) {
            try { processStartReader(pid)?.takeIf(String::isNotBlank) }
            catch (failure: Exception) {
                startFailure = TerminalProcessIdentity.startFailureCode(failure)
                null
            } catch (failure: LinkageError) {
                startFailure = TerminalProcessIdentity.startFailureCode(failure)
                null
            }
        } else null
        if (pid > 0L && start == null && startFailure == null) {
            startFailure = try { processStartFailureReader(pid) }
            catch (failure: Exception) { TerminalProcessIdentity.startFailureCode(failure) }
            catch (failure: LinkageError) { TerminalProcessIdentity.startFailureCode(failure) }
        }
        val identityFailure = pidFailure ?: startFailure
        return OwnedProcess(process, pid, start, identityFailure)
    }

    private fun stop(id:String):JSONObject {
        val job=synchronized(jobs) { jobs[id] } ?: return error("owner_process_handle_unavailable_not_stopped")
        if(!owns(job)) return error("job_not_owned_by_conversation_or_run")
        job.startupCleanup?.let { cleanup ->
            job.cancelRequested = true
            cleanup.requestClose()
            val stopped = cleanup.awaitTermination(1500)
            if (stopped) releaseStartupCleanup(job, cleanup)
            return page(job, 0, 16384).put("stopped", stopped).put("stop_scope", "owned_root_scope")
        }
        val handle=synchronized(job) {
            job.cancelRequested = true
            if (job.completion != null) return page(job, 0, 16384)
                .put("stopped", true).put("stop_scope", "already_exited")
            job.handle
        } ?: return JSONObject().put("ok", true).put("execution", if(job.state=="dispatching") "unknown" else "not_executed")
            .put("job_id",id).put("state",job.state).put("stop_requested",true).put("stopped",false)
        if (!signalOwned(job, handle)) return stopIdentityError(job, handle)
        var exited = handle.process.waitFor(1500, TimeUnit.MILLISECONDS)
        if (!exited && job.backend.name == "android" && !job.backend.root && job.backend.guestCwd == null &&
            handle.process !is RootScopeCommandProcess) {
            // Android's normal destroy can leave a shell running. Force only this original,
            // revalidated ordinary Android child; never signal its group, guests, or root launchers.
            try {
                if (!signalOwned(job, handle, force = true)) return stopIdentityError(job, handle)
            } catch (failure: ErrnoException) {
                if (failure.errno != OsConstants.ESRCH) {
                    return page(job, 0, 16384).put("stopped", false).put("execution", "unknown")
                        .put("error", "process_force_signal_failed")
                }
                // The kernel no longer sees that PID; only the original handle can confirm exit.
            }
            exited = handle.process.waitFor(1500, TimeUnit.MILLISECONDS)
        }
        return page(job,0,16384).put("stopped",exited).put("stop_scope", if(handle.process is RootScopeCommandProcess) "owned_root_scope" else "owned_shell_only; descendants not claimed stopped")
    }

    private fun stopIdentityError(job: Job, handle: OwnedProcess): JSONObject {
        runCatching { saveJob(job) }
        return error("process_owner_unverified_not_stopped")
            .put("execution", "unknown").put("job_id", job.id)
            .put("process_identity_failure", job.processIdentityFailure ?: handle.identityFailure ?: "process_identity_unverified")
    }
    /** Bounded wait for the shell's first line; the command itself runs only after it. */
    private fun awaitShellPid(process: Process, report: File): TerminalProcessIdentity.PidRead {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(SHELL_PID_REPORT_WAIT_MS)
        while (true) {
            val read = try { shellPidReader(report) }
            catch (failure: Exception) { TerminalProcessIdentity.PidRead(-1L, "shell_pid_report_unreadable") }
            if (read.pid > 0L || read.failure != "shell_pid_unreported" || !process.isAlive ||
                System.nanoTime() >= deadline) return read
            try { Thread.sleep(5) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); return read }
        }
    }
    /** A shell slower than the capture window can still be identified once, before any signal. */
    private fun lateShellIdentity(job: Job, handle: OwnedProcess): OwnedProcess {
        if (handle.pid > 0L) return handle
        val report = job.pidReport ?: return handle
        val read = try { shellPidReader(report) }
        catch (failure: Exception) { TerminalProcessIdentity.PidRead(-1L, "shell_pid_report_unreadable") }
        if (read.pid <= 0L) {
            job.processIdentityFailure = read.failure ?: handle.identityFailure
            return handle
        }
        val start = try { processStartReader(read.pid)?.takeIf(String::isNotBlank) }
        catch (_: Exception) { null } catch (_: LinkageError) { null }
        val resolved = OwnedProcess(handle.process, read.pid, start, if (start == null) "process_start_missing" else null)
        synchronized(job) { if (job.handle === handle) job.handle = resolved }
        job.processIdentityFailure = resolved.identityFailure
        report.delete()
        return resolved
    }
    private fun signalOwned(job: Job, original: OwnedProcess, force: Boolean = false): Boolean {
        if (!original.process.isAlive) return true
        if (original.process is RootScopeCommandProcess) { original.process.destroy(); return true }
        val handle = lateShellIdentity(job, original)
        if (handle.pid <= 0L) {
            job.processIdentityFailure = handle.identityFailure ?: "pid_invalid"
            job.unknown = true
            return false
        }
        if (handle.start.isNullOrBlank()) {
            job.processIdentityFailure = handle.identityFailure ?: "process_start_missing"
            job.unknown = true
            return false
        }
        val currentStart = try { processStartReader(handle.pid)?.takeIf(String::isNotBlank) }
        catch (failure: Exception) {
            job.processIdentityFailure = TerminalProcessIdentity.startFailureCode(failure)
            job.unknown = true
            return false
        } catch (failure: LinkageError) {
            job.processIdentityFailure = TerminalProcessIdentity.startFailureCode(failure)
            job.unknown = true
            return false
        }
        if (currentStart == null) {
            job.processIdentityFailure = runCatching { processStartFailureReader(handle.pid) }
                .getOrElse { TerminalProcessIdentity.startFailureCode(it) }
            job.unknown = true
            return false
        }
        if (currentStart != handle.start) {
            job.processIdentityFailure = "process_start_mismatch"
            job.unknown = true
            return false
        }
        if (force) {
            if (handle.pid !in 2L..Int.MAX_VALUE.toLong()) {
                job.processIdentityFailure = "pid_invalid"
                job.unknown = true
                return false
            }
            // Do not signal by PID if the original Process exited during identity verification.
            if (handle.process.isAlive) forceStopHostShell(handle.pid.toInt())
        } else {
            handle.process.destroy()
        }
        return true
    }
    private fun applyCancellation(job: Job) {
        if (job.cancelRequested) job.startupCleanup?.let { runCatching { it.requestClose() } }
        val handle=synchronized(job) { if (job.cancelRequested) job.handle else null } ?: return
        job.markUnknown("session_closed_during_dispatch_unknown")
        if (!signalOwned(job, handle)) runCatching { saveJob(job) }
    }

    private fun closeSession(id:String):JSONObject {
        val owned=synchronized(sessions) {
            if(!sessions.remove(id)) return error("session_closed_or_unknown")
            synchronized(jobs) {
                jobs.values.filter { owns(it) && it.scope==scope && it.session==id && it.mode!="daemon" }.onEach {
                    synchronized(it) { it.cancelRequested=true }
                }.map { it.id }
            }
        }
        val results=owned.map { stop(it) }
        return JSONObject().put("ok",true).put("session_id",id).put("jobs",JSONArray(results))
            .put("cancellation_complete", results.all { it.optBoolean("stopped") || it.optString("state")=="exited" })
            .put("daemons_preserved",true)
    }
    override fun close() {
        synchronized(sessions) {
            closed = true
            sessions.clear()
        }
        val ordinary=synchronized(jobs) { jobs.values.filter { owns(it) && it.scope==scope && it.mode!="daemon" } }
        ordinary.forEach { synchronized(it) { it.cancelRequested=true } }
        ordinary.forEach { applyCancellation(it) }
    }
    /** Host-only observation after close. Never starts/replays a command or reconstructs a handle.
     * The retaining controller/session must check its ORIGINAL owner before invoking these APIs. */
    internal fun inspectJob(id: String, offset: Long = 0, limit: Int = 16384): JSONObject =
        poll(JSONObject().put("job_id", id).put("offset", offset).put("limit", limit))
    internal fun inspectJobs(): JSONObject = listJobs()
    internal fun stopOwnedJob(id: String): JSONObject = stop(id)

    // Only the fixed-command close worker may follow a late Android Root wrapper. Keep
    // the original close observation pending: a published Unknown is never reversed.
    internal fun awaitCommandTermination(timeoutMillis: Long, graceMillis: Long = 600_000L): Boolean {
        require(graceMillis in 1..600_000L)
        return awaitOrdinaryTermination(timeoutMillis, graceMillis)
    }

    /** Worker-only physical drain of run-scoped jobs, not daemon lifetime or command success.
     * Check active dispatches FIRST: a pending/late start must never be mistaken for no process.
     * Output pumps are also resources; EOF/exit code alone does not prove their completion. */
    internal fun awaitOrdinaryTermination(timeoutMillis: Long): Boolean = awaitOrdinaryTermination(timeoutMillis, 0L)

    // A timeout is not a terminal Unknown while the original pump can still provide evidence.
    // Hand off to that pump without keeping a waiting thread, retrying close or signalling a PID.
    internal fun observeRootDrain(timeoutMillis: Long, graceMillis: Long = 600_000L): CompletableFuture<Boolean> {
        require(graceMillis in 1..600_000L)
        val deferred = mutableListOf<CompletableFuture<Boolean>>()
        if (!awaitOrdinaryTermination(timeoutMillis, graceMillis, deferred)) return CompletableFuture.completedFuture(false)
        return CompletableFuture.allOf(*deferred.toTypedArray()).thenApply { deferred.all { it.getNow(false) } }
    }

    private fun awaitOrdinaryTermination(timeoutMillis: Long, rootGraceMillis: Long,
        deferred: MutableList<CompletableFuture<Boolean>>? = null): Boolean {
        require(timeoutMillis in 1..30000)
        if (synchronized(dispatchLifecycle) { !closed || activeDispatches != 0 })
            return ordinaryDrainUnconfirmed(Code.TERMINAL_DRAIN_DISPATCH_PENDING)
        val ordinary = synchronized(jobs) { jobs.values.filter { owns(it) && it.scope == scope && it.mode != "daemon" } }
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        val rootDeadline = deadline + TimeUnit.MILLISECONDS.toNanos(rootGraceMillis)
        for (cleanup in synchronized(probeCleanups) { probeCleanups.toList() }) {
            val remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            if (remaining <= 0 || !cleanup.awaitTermination(remaining))
                return ordinaryDrainUnconfirmed(Code.TERMINAL_DRAIN_STARTUP_PENDING)
        }
        for (job in ordinary) {
            val (completion, handle, reader) = synchronized(job) { Triple(job.completion, job.handle, job.reader) }
            if (completion != null) continue
            if (handle == null) {
                val cleanup = job.startupCleanup
                if (cleanup != null) {
                    val remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                    if (remaining <= 0 || !cleanup.awaitTermination(remaining.coerceAtMost(30_000)))
                        return ordinaryDrainUnconfirmed(Code.TERMINAL_DRAIN_STARTUP_PENDING, job)
                    releaseStartupCleanup(job, cleanup)
                } else if (job.state !in setOf("start_failed", "cancelled_before_dispatch"))
                    return ordinaryDrainUnconfirmed(Code.TERMINAL_DRAIN_HANDLE_MISSING, job)
                continue
            }
            // The pump retains the original Process through EOF and waitFor. Never reconstruct
            // it from a PID, re-signal it, or treat the shell's disappearance as completion.
            val followRoot = rootGraceMillis > 0 && job.mode == "sync" && job.backend.name == "android" &&
                job.backend.root && handle.process !is RootScopeCommandProcess && reader != null && job.dispatchFinished
            val waitStarted = System.nanoTime()
            val remaining = deadline - waitStarted
            if (handle.process.isAlive && (remaining <= 0 || !handle.process.waitFor(remaining, TimeUnit.NANOSECONDS))) {
                if (handle.process is RootScopeCommandProcess) handle.process.recordUnconfirmedDrain()
                else if (job.backend.name == "android" && job.backend.root) {
                    // The Root launcher and the command shell have separate lifetimes.
                    RuntimeDiagnostics.androidRootWrapperDrainWait(
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - waitStarted), job.outputComplete)
                }
                if (!followRoot) return ordinaryDrainUnconfirmed(Code.TERMINAL_DRAIN_PROCESS_WAIT, job)
            }
            if (reader == null) return ordinaryDrainUnconfirmed(Code.TERMINAL_DRAIN_OUTPUT_WAIT, job)
            val left = deadline - System.nanoTime()
            if (reader.isAlive && left > 0) TimeUnit.NANOSECONDS.timedJoin(reader, left)
            val late = followRoot && reader.isAlive
            if (late) {
                val grace = rootDeadline - System.nanoTime()
                if (grace > 0) TimeUnit.NANOSECONDS.timedJoin(reader, grace)
            }
            if (followRoot && reader.isAlive && deferred != null && job.rootDrain != null) {
                deferred.add(job.rootDrain)
                continue
            }
            if (followRoot && handle.process.isAlive)
                return ordinaryDrainUnconfirmed(Code.TERMINAL_DRAIN_PROCESS_WAIT, job)
            if (reader.isAlive || !job.outputComplete)
                return ordinaryDrainUnconfirmed(Code.TERMINAL_DRAIN_OUTPUT_WAIT, job)
            releaseFinishedResources(job)
            if (followRoot && job.completion?.exitCode == null)
                return ordinaryDrainUnconfirmed(Code.TERMINAL_DRAIN_HANDLE_MISSING, job)
            if (late) RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.RUN_CLEANUP,
                Code.TERMINAL_DRAIN_ANDROID_ROOT_LATE_EXIT, count = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - waitStarted))
        }
        return synchronized(dispatchLifecycle) { activeDispatches == 0 } ||
            ordinaryDrainUnconfirmed(Code.TERMINAL_DRAIN_DISPATCH_PENDING)
    }

    private fun ordinaryDrainUnconfirmed(code: Code, job: Job? = null): Boolean {
        // Count: -1 = no job, 0 = other/no PID error, 1 = shell PID already absent at identity capture.
        // Do not report commands, paths, raw PIDs, or job identifiers.
        val shellPidExited = job?.let {
            synchronized(it) { if (it.processIdentityFailure == "shell_pid_exited") 1L else 0L }
        } ?: -1L
        RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.RUN_CLEANUP, code, count = shellPidExited)
        return false
    }

    /** A conversation-owned async has an exact existing registry and handle. Observe, never signal. */
    internal fun awaitManagedAsyncTermination(id: String, timeoutMillis: Long): Boolean =
        awaitOwnedJobTermination(id, timeoutMillis, managedAsync = true)

    /** Original daemon wait, only after its catalog has closed the transport. */
    internal fun awaitJobTermination(id: String, timeoutMillis: Long): Boolean =
        awaitOwnedJobTermination(id, timeoutMillis, managedAsync = false)

    private fun awaitOwnedJobTermination(id: String, timeoutMillis: Long, managedAsync: Boolean): Boolean {
        require(timeoutMillis in 1..30000)
        if (synchronized(dispatchLifecycle) { activeDispatches != 0 || (!managedAsync && !closed) }) return false
        val job = synchronized(jobs) { jobs[id]?.takeIf {
            owns(it) && it.scope == scope && (!managedAsync || it.mode == "async")
        } } ?: return false
        val (completion, handle, reader) = synchronized(job) { Triple(job.completion, job.handle, job.reader) }
        if (completion != null) return true
        if (handle == null) {
            val cleanup = job.startupCleanup ?: return job.state in setOf("start_failed", "cancelled_before_dispatch")
            val complete = cleanup.awaitTermination(timeoutMillis)
            if (complete) releaseStartupCleanup(job, cleanup)
            return complete
        }
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        if (handle.process.isAlive && !handle.process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS)) return false
        if (reader == null) return false
        val remaining = deadline - System.nanoTime()
        if (reader.isAlive && remaining > 0) TimeUnit.NANOSECONDS.timedJoin(reader, remaining)
        val complete = !reader.isAlive && job.outputComplete
        if (complete) releaseFinishedResources(job)
        return complete
    }

    /** Explicit trusted-host cleanup after run closure; unresolved journals remain intact. */
    fun retireCompletedScope(): JSONObject {
        if (!closed) return error("run_must_close_before_retirement")
        return journal?.retireScope() ?: error("run_session_not_configured")
    }
    private fun owns(job:Job)=job.log.parentFile.canonicalPath==directory.canonicalPath && job.owner==conversationOwner && (job.mode=="daemon" || job.scope==scope)
    private fun owns(record:JSONObject)=record.optString("owner")==conversationOwner && (record.optString("mode")=="daemon" || record.optString("scope")==scope)
    private fun listJobs():JSONObject {
        val records=linkedMapOf<String,JSONObject>()
        Files.newDirectoryStream(directory.toPath()).use { stream ->
            for(entry in stream) {
                val file=entry.toFile()
                if(file.extension!="json") continue
                try { val record=readRecord(file); if(owns(record)) records[file.nameWithoutExtension]=record.put("job_id",file.nameWithoutExtension).put("state","unknown_without_live_handle").put("execution","unknown") }
                catch(_:Exception) { }
            }
        }
        synchronized(jobs) { jobs.values.filter { owns(it) && !it.memoryOnly }.forEach { job ->
            records[job.id]=page(job,0,1)
            releaseFinishedResources(job)
        } }
        return JSONObject().put("ok",true).put("jobs",JSONArray(records.values.toList()))
    }
    // Runtime resources can end without expiring their historical records or logs.
    private fun releaseFinishedResources(job: Job) = synchronized(job) {
        if (!job.dispatchFinished || job.completion != null || job.startupCleanup != null ||
            !job.outputComplete || !job.pumpFinished) return@synchronized
        val process = job.handle?.process ?: return@synchronized
        if (process.isAlive) return@synchronized
        val exitCode = if (process is RootScopeCommandProcess) process.exitCodeOrNull() else process.exitValue()
        job.completion = JobCompletion("exited", exitCode,
            if (exitCode == null || job.unknown) "unknown" else "executed", process is RootScopeCommandProcess)
        job.handle = null
        job.reader = null
        // Completion is a read-only historical fact, not a restorable process handle.
        try { saveJob(job) } catch (_: Exception) { job.noteUnknownReason("job_metadata_commit_unknown_not_replayed") }
    }
    // Image reads have neither a public job identity nor a historical receipt.
    // Called with the registry map locked; never discard a late process or cleanup handle.
    private fun forgetDrainedImageRead(job: Job) {
        if (job.memoryOnly && job.dispatchFinished && job.handle == null && job.startupCleanup == null &&
            (job.completion != null || job.state in setOf("start_failed", "cancelled_before_dispatch"))) {
            jobs.remove(job.id, job)
        }
    }
    private fun releaseStartupCleanup(job: Job, cleanup: PtyStartupCleanup) = synchronized(jobs) {
        synchronized(job) {
            if (job.startupCleanup === cleanup) {
                job.completion = JobCompletion(job.state, null, "unknown", true)
                job.startupCleanup = null
                forgetDrainedImageRead(job)
            }
        }
    }
    private fun readRecord(file:File):JSONObject { check(file.length()<=16384); return JSONObject(file.readText()) }
    private fun saveJob(job:Job) {
        if (job.memoryOnly) return
        beforeJobSave?.invoke()
        val file=File(directory,"${job.id}.json")
        val handle=job.handle
        val value=identity(job.backend).put("scope",job.scope).put("owner",job.owner).put("session_id",job.session).put("mode",job.mode)
            .put("pid",handle?.pid ?: -1L).put("process_start",handle?.start)
            .put("process_identity_failure", job.processIdentityFailure ?: handle?.identityFailure ?: JSONObject.NULL)
            .put("state",job.state).put("job_id",job.id).put("unknown_reason", job.unknownReason ?:
                if (job.completion?.execution == "unknown" && job.completion?.exitCode == null) "exit_receipt_missing" else null)
            .put("execution",if(job.state in setOf("start_failed", "cancelled_before_dispatch")) "not_executed" else "unknown")
        job.completion?.takeIf { it.execution == "executed" && it.exitCode != null }?.let { completion ->
            value.put("completion", JSONObject().put("format", 1).put("ok", true)
                .put("job_id", job.id).put("owner", job.owner).put("scope", job.scope)
                .put("session_id", job.session).put("backend", job.backend.name).put("mode", job.mode)
                .put("state", completion.state).put("execution", completion.execution)
                .put("exit_code", completion.exitCode).put("output_complete", job.outputComplete)
                .put("log_truncated", job.truncated).put("scope_drain_confirmed", completion.scopeDrained))
        }
        value.put("command", job.command.trim().take(2048))
        var bytes=value.toString().toByteArray(Charsets.UTF_8)
        if (bytes.size > 16384) { value.remove("command"); bytes=value.toString().toByteArray(Charsets.UTF_8) }
        check(bytes.size<=16384)
        TerminalDurability.replace(file, bytes)
        TerminalJobHints.saved(job.owner, job.id)
    }
    private fun identity(b:SelectedBackend)=JSONObject().put("ok",true).put("backend",b.name).put("uid",b.uid).put("root",b.root).put("working_directory",b.guestCwd ?: b.cwd.absolutePath)
        .put("guest_uid", if(b.name.startsWith("linux:")) b.uid else JSONObject.NULL).put("host_root",b.root).put("host_uid",android.os.Process.myUid())
        .put("environment_id",b.environmentId).put("scope_drain_required", b.rootScope != null).put("shared_mounts",JSONObject(b.sharedMounts)).put("execution","not_executed")
    companion object {
        val names=setOf("terminal_open","terminal_exec","terminal_poll","terminal_stop","terminal_close","terminal_list")
        private const val MAX_SCRIPT_BYTES=131072
        private const val SHELL_PID_REPORT_WAIT_MS=500L
        private const val MAX_LOG_BYTES=262144
        private const val MAX_TMP_PNG_BYTES = 128 * 1024
        private const val MAX_TMP_PNG_WIRE_BYTES = 4 * ((MAX_TMP_PNG_BYTES + 2) / 3) + 6
        private val PNG_SIGNATURE = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)
        private val TMP_PNG_READER = """
            import os, sys, stat, base64
            CAP = 128 * 1024
            def fail(reason):
                sys.stdout.write("ERR:" + reason + "\n")
                raise SystemExit(1)
            directory = fd = -1
            try:
                path = base64.b64decode(sys.argv[1], validate=True).decode("utf-8")
                parts = path.split("/")
                if len(parts) < 3 or parts[:2] != ["", "tmp"] or any(p in ("", ".", "..") for p in parts[2:]) or "\0" in path:
                    fail("invalid_path")
                flags = os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW | os.O_CLOEXEC
                directory = os.open("/", flags)
                for part in parts[1:-1]:
                    child = os.open(part, flags, dir_fd=directory)
                    os.close(directory)
                    directory = child
                fd = os.open(parts[-1], os.O_RDONLY | os.O_NOFOLLOW | os.O_CLOEXEC | os.O_NONBLOCK, dir_fd=directory)
                info = os.fstat(fd)
                if not stat.S_ISREG(info.st_mode):
                    fail("not_regular")
                if info.st_size > CAP:
                    fail("too_large")
                with os.fdopen(fd, "rb") as image:
                    fd = -1
                    data = image.read(CAP + 1)
                if len(data) > CAP:
                    fail("too_large")
                if not data.startswith(b"\x89PNG\r\n\x1a\n"):
                    fail("not_png")
            except (OSError, ValueError, UnicodeError):
                fail("open_or_read_failed")
            finally:
                if fd >= 0:
                    os.close(fd)
                if directory >= 0:
                    os.close(directory)
            sys.stdout.buffer.write(b"PNG:" + base64.b64encode(data) + b"\n")
        """.trimIndent()
        // Labels for read-only historical pages only. No handles, PIDs, output or command
        // results cross runs; an on-disk record cannot create or release a live fence.
        internal fun retainedCommandState(files: File, record: TerminalJobHistoryReader.Record): String? {
            if (record.mode != "sync" || record.backend != "android" || record.exitCode != null) return null
            val job = synchronized(jobs) { jobs[record.jobId] } ?: return null
            if (job.owner != record.owner || job.scope != record.scope || job.session != record.sessionId ||
                job.mode != record.mode || job.backend.name != record.backend || job.rootDrain == null ||
                job.log.parentFile?.parentFile?.canonicalFile != files) return null
            return synchronized(job) {
                when {
                    job.completion?.exitCode != null && job.outputComplete -> "exited"
                    job.handle != null && job.reader != null && !job.pumpFinished -> "pending"
                    else -> "unknown"
                }
            }
        }

        private val jobs=mutableMapOf<String,Job>() // Completed history holds no Process or Thread.
        private fun processPid(process: Process): Long = try {
            (Process::class.java.getMethod("pid").invoke(process) as? Long)?.takeIf { it > 0L } ?: -1L
        } catch (_: Exception) { -1L } catch (_: LinkageError) { -1L }
        private fun processStart(pid:Long):String? = TerminalProcessIdentity.readStartToken(pid).value
        private fun error(code:String)=OperationJournal.failure(code)
        private fun fields(vararg fields:Pair<String,String>)=JSONObject().apply { fields.forEach { (name,type) -> put(name,JSONObject().put("type",type)) } }
        private fun schema(name:String,description:String,effect:Boolean,fields:JSONObject,required:List<String>)=JSONObject().put("name",name).put("description",description).put("sideEffect",effect)
            .put("parameters",JSONObject().put("type","object").put("properties",fields).put("required",JSONArray(required)).put("additionalProperties",false))
    }
    private data class JobCompletion(val state: String, val exitCode: Int?, val execution: String, val scopeDrained: Boolean)
    private data class OwnedProcess(
        val process: Process,
        val pid: Long,
        val start: String?,
        val identityFailure: String?
    )
    private class Job(val id:String,val scope:String,val owner:String,val session:String,val mode:String,val command:String,
        val backend:SelectedBackend,val log:File,val script:File,val memoryOnly:Boolean=false) {
        val rootDrain = if (mode == "sync" && backend.name == "android" && backend.root && !memoryOnly)
            CompletableFuture<Boolean>() else null
        @Volatile var memoryOutput: java.io.ByteArrayOutputStream? =
            if (memoryOnly) java.io.ByteArrayOutputStream(MAX_TMP_PNG_WIRE_BYTES) else null
        @Volatile var dispatchFinished=false
        @Volatile var pumpFinished=false
        @Volatile var completion: JobCompletion? = null
        @Volatile var cancelRequested=false
        @Volatile var handle:OwnedProcess?=null
        @Volatile var processIdentityFailure: String? = null
        @Volatile var pidReport: File? = null
        @Volatile var startupCleanup:PtyStartupCleanup?=null
        @Volatile var state="pending"
        @Volatile var unknown=false
        @Volatile var unknownReason: String? = null
            private set
        @Synchronized fun noteUnknownReason(reason: String) { if (unknownReason == null) unknownReason = reason }
        fun markUnknown(reason: String) { noteUnknownReason(reason); unknown = true }
        @Volatile var truncated=false
        @Volatile var outputComplete=false
        @Volatile var reader:Thread?=null
    }
}
