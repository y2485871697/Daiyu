package app.daiyu.android.integration.tools

import app.daiyu.android.delivery.*
import app.daiyu.android.domain.tools.*
import java.io.File

/** No publication, grant, install or export here. Only the user can initiate those operations. */
internal class DeliverFilesTool(
    private val filesDir: File,
    private val workingDirectory: File,
    private val admission: (ToolExecutionContext) -> ExecutionReceipt.NotExecuted?,
) : RegisteredTool {
    override val definition = ToolDefinition(DELIVERY_TOOL, 1,
        "为用户生成最终文件后，回复前调用一次，将文件作为本条消息的交付卡片。files 中 path 是当前会话工作区相对路径，description 可选。仅交付用户需要的成品，不含中间文件。最多12项、合计512 MiB，不跟随符号链接。仅核验并登记，不安装、不外发。",
        RunCommandTools.CAPABILITY, ToolEffect.READ_ONLY, ToolSchema(listOf(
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
        return PreparedTool.contextual(admit = admission, execute = { call ->
            fun stopped() = call.cancelled() || admission(call) != null
            try {
                val receipt = DeliveryFiles(filesDir, workingDirectory).register(requests, ::stopped)
                if (stopped()) ExecutionReceipt.NotExecuted("delivery_cancelled") else ExecutionReceipt.Confirmed(receipt)
            } catch (_: InterruptedException) {
                ExecutionReceipt.NotExecuted("delivery_cancelled")
            } catch (_: Exception) {
                ExecutionReceipt.Confirmed("""{"ok":false,"error":"delivery_file_unavailable_or_too_large"}""", isError = true)
            }
        })
    }
}
