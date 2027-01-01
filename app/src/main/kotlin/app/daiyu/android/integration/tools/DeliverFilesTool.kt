package app.daiyu.android.integration.tools

import android.system.ErrnoException
import android.system.OsConstants
import app.daiyu.android.delivery.*
import app.daiyu.android.domain.tools.*
import app.daiyu.android.workspace.PrivateWorkspaceRecovery
import java.io.File

/** No publication, grant, install or export here. Only the user can initiate those operations. */
internal class DeliverFilesTool(
    private val filesDir: File,
    private val workingDirectory: File,
    private val admission: (ToolExecutionContext) -> ExecutionReceipt.NotExecuted?,
    private val recovery: PrivateWorkspaceRecovery?,
    private val approve: (ToolExecutionContext, WriteEffect, String) -> Boolean,
    private val blocked: () -> Boolean,
) : RegisteredTool {
    override val definition = ToolDefinition(DELIVERY_TOOL, if (recovery == null) 1 else 2,
        "为用户生成最终文件后，回复前调用一次，将文件作为本条消息的交付卡片。files 中 path 是当前会话工作区相对路径，description 可选。仅交付用户需要的成品，不含中间文件。最多12项、合计512 MiB，不跟随符号链接。" +
            (if (recovery == null) "仅核验并登记" else "仅当应用无法读取私有工作区内的 Root 产物时，按授权恢复指定文件的应用归属和安全标签，再核验登记。不要自行放宽权限") +
            "，不安装、不外发。",
        RunCommandTools.CAPABILITY, if (recovery == null) ToolEffect.READ_ONLY else ToolEffect.WRITE, ToolSchema(listOf(
            ArgumentField("files", ArgumentType.ArrayValue(ArgumentType.ObjectValue(ToolSchema(listOf(
                ArgumentField("path", ArgumentType.Text(maxLength = 512, minimumLength = 1)),
                ArgumentField("description", ArgumentType.Text(maxLength = 100), required = false),
            ))), minimumItems = 1, maximumItems = MAX_FILES)))))

    override fun prepare(arguments: ToolArguments): PreparedTool {
        val requests = arguments.array("files").map { raw ->
            val item = raw as ToolArguments
            DeliveryRequest(item.text("path"), if (item.contains("description")) item.text("description") else "")
        }
        require(requests.distinctBy { it.path }.size == requests.size)
        if (recovery == null) return PreparedTool.contextual(admit = admission, execute = { call ->
            register(requests) { call.cancelled() || admission(call) != null }
        })
        // No I/O in preparation or admission. Use the run's normal exact-effect approval and ledger.
        // Control characters (including LF) are forbidden in paths. Descriptions don't affect ownership.
        val paths = requests.map { it.path }.sorted().joinToString("\n")
        val effect = WriteEffect("workspace.delivery", "recover-file-owner", workingDirectory.path, paths)
        val disclosure = "仅在应用读取被拒绝时恢复以下 Root 文件的应用归属及安全标签，不修改权限位和目录。\n工作目录：${workingDirectory.path}\n$paths"
        return PreparedTool.approvedWrite(effect, repeatConfirmed = true,
            admit = { call -> admission(call) ?: if (blocked()) ExecutionReceipt.NotExecuted("terminal_closed_or_unknown") else null },
            approve = { call ->
                if (call.cancelled() || blocked() || !approve(call, effect, disclosure)) null else
                    TaskAuthorization(call.authorization.sessionId, call.authorization.taskId, setOf(effect))
            }, execute = { call ->
                if (call.authorization.allowedWrites != setOf(effect)) ExecutionReceipt.NotExecuted("terminal_exact_approval_required")
                else register(requests) { call.cancelled() || blocked() }
            })
    }

    private fun register(requests: List<DeliveryRequest>, stopped: () -> Boolean): ExecutionReceipt {
        var attempted = false
        val guarded = recovery?.let { helper -> PrivateWorkspaceRecovery { relative, tree, expected, cancelled ->
            check(!tree && expected != null)
            if (cancelled()) throw InterruptedException()
            attempted = true
            helper.prepare(relative, false, expected, cancelled)
        } }
        return try {
            val receipt = DeliveryFiles(filesDir, workingDirectory).register(requests, guarded, stopped)
            if (stopped()) throw InterruptedException()
            ExecutionReceipt.Confirmed(receipt)
        } catch (_: InterruptedException) {
            if (attempted) ExecutionReceipt.Unknown("delivery_recovery_unconfirmed")
            else ExecutionReceipt.NotExecuted("delivery_cancelled")
        } catch (failure: Exception) {
            val error = when {
                failure is ErrnoException && failure.errno == OsConstants.ENOENT -> "delivery_file_not_found"
                failure is ErrnoException && failure.errno == OsConstants.EACCES -> "delivery_file_permission_denied"
                failure.message == "delivery_too_large" -> "delivery_too_large"
                failure.message in setOf("workspace_entry_changed", "delivery_file_changed") -> "delivery_file_changed"
                failure.message in setOf("workspace_recovery_timeout", "workspace_recovery_receipt_missing") ->
                    return ExecutionReceipt.Unknown("delivery_recovery_unconfirmed")
                failure.message?.startsWith("workspace_recovery_") == true -> "delivery_file_permission_denied"
                else -> "delivery_file_unavailable"
            }
            ExecutionReceipt.Confirmed("""{"ok":false,"error":"$error"}""", isError = true)
        }
    }
}
