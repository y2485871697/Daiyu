package app.daiyu.android.assistants

import java.util.Collections

class MissingAssistantBindingException : IllegalArgumentException("会话未绑定助手")
class AssistantNotFoundException(val assistantId: String) : IllegalArgumentException("会话绑定的助手不存在或已删除")

/**
 * One run's frozen assistant input. Revision-scoped memory ports retain store/assets;
 * skill IDs are metadata only, never a tool or device permission.
 */
class AssistantRunContext private constructor(
    val assistantId: String,
    val name: String,
    val prompt: String,
    val avatarFileName: String?,
    val memoryEnabled: Boolean,
    val resolvedMemory: String,
    enabledSkillIds: List<String>,
    val memoryRevision: String? = null,
    val memoryReadPort: AssistantMemoryReadPort? = null,
    internal val memoryWritePort: AssistantMemoryWritePort? = null,
) {
    val enabledSkillIds: List<String> = Collections.unmodifiableList(ArrayList(enabledSkillIds))
    val systemPrompt: String = AssistantPrompt.build(name, prompt).let { personality ->
        val base = if (resolvedMemory.isEmpty()) personality else "$personality\n\n记忆：\n$resolvedMemory"
        val withMemoryPolicy = when {
            memoryWritePort != null -> "$base\n\n${AssistantMemoryLimits.COMMON_POLICY}${AutomaticMemoryPolicy.MODEL_POLICY}" +
                (if (memoryWritePort.canDelete) AutomaticMemoryPolicy.DELETE_POLICY else "")
            memoryReadPort != null -> "$base\n\n${AssistantMemoryLimits.MODEL_POLICY}"
            else -> base
        }
        "$withMemoryPolicy\n\n$EXECUTION_POLICY"
    }

    // Preserve issued entry handles across unrelated edits and our own confirmed mutations.
    internal fun retainCurrentPorts(previous: AssistantRunContext): AssistantRunContext {
        if (assistantId != previous.assistantId || memoryEnabled != previous.memoryEnabled ||
            memoryRevision != previous.memoryReadPort?.revision ||
            memoryWritePort?.grant != previous.memoryWritePort?.grant) return this
        return AssistantRunContext(assistantId, name, prompt, avatarFileName, memoryEnabled, resolvedMemory,
            enabledSkillIds, memoryRevision, previous.memoryReadPort, previous.memoryWritePort)
    }

    internal fun forVoiceConversation(): AssistantRunContext = AssistantRunContext(
        assistantId, name, prompt + "\n\n本轮为实时语音对话。只输出适合朗读的自然语言正文，不输出音频、图片、代码块或其它模态。" +
            "需要查询时，若本轮提供模型原生搜索，应优先使用原生搜索；仅在原生搜索不可用或结果不足时，才使用本轮提供的内置浏览器补充。浏览器复用会话工具与权限，不打开外部浏览器或操作设备。查询在后台进行，不播报工具调用、日志和原始结果。" +
            app.daiyu.android.voice.VoiceCallOutput.INSTRUCTIONS,
        avatarFileName, memoryEnabled, resolvedMemory, emptyList(), memoryRevision, memoryReadPort)

    companion object {
        const val EXECUTION_POLICY = "仅使用本轮提供的工具、选定执行身份和前后台位置；工具未执行、权限不足或后端不可用不授权换通道。" +
            "屏幕点击前先观察当前窗口，不沿用前一任务的应用包名；本轮提供launch_app时，打开应用应先用search_apps确认包名并直接launch_app，再观察目标界面，不必先观察助手或返回桌面。" +
            "助手self观察不授权跨应用HOME等全局操作；这种作用域拒绝不是Android触摸权限不足。普通screen observe遇到节点根缺失会自动尝试一次视觉读取；若返回screen_read_mode=visual_fallback，以图像和capture_id继续，不重复无效的节点观察。也可显式请求screen screenshot（不带observation_id）；仅当返回visual_actions_available=true时用capture_id执行它明确支持的视觉动作，不伪造节点、不混用两种ID。截图或窗口见证失败时停止屏幕操作。观察或屏幕准入失败后，不得改用 shell、Shizuku、su、input、screencap 或 uiautomator 绕过目标、显示器及位置限制。" +
            "Root 通道失败不得换 Shizuku 或应用身份重试。结果未知表示可能已执行：立即停止，不重复、不改参数或换通道重放，仅以独立获准的只读方式核实。" +
            "操作成功并达到用户目标后结束，不继续无关探测；只有确实需要读取后续界面或确认最终结果时才再次观察。"

        /** Preferred host entry: resolve exactly this binding, freeze its revision and core.
         * Disabled memory performs zero asset reads and exposes no memory port. */
        fun capture(store: AssistantStore, assistantId: String?, assets: AssistantAssets): AssistantRunContext {
            if (assistantId.isNullOrBlank()) throw MissingAssistantBindingException()
            val profile = store.read(assistantId)?.let { it.copy(enabledSkillIds = it.enabledSkillIds.toList()) }
                ?: throw AssistantNotFoundException(assistantId)
            val snapshot = if (profile.memoryEnabled) assets.memory(profile.id) else null
            if (store.read(assistantId) != profile) throw StaleAssistantProfileException()
            val memoryState = snapshot?.let(::AssistantMemoryRunState)
            val writer = memoryState?.takeIf { profile.autoMemoryManagementEnabled }?.let { state ->
                store.automaticMemoryWriteGrant(profile)?.let { grant ->
                    AssistantMemoryWritePort(profile.id, state, grant, store, assets, profile.autoMemoryDeleteEnabled)
                }
            }
            val port = memoryState?.let { state ->
                RevisionAssistantMemoryReadPort(profile.id, state, store, assets, writer?.handles)
            }
            return AssistantRunContext(profile.id, profile.name, profile.prompt, profile.avatarFileName,
                profile.memoryEnabled, boundedAssistantMemoryCore(snapshot?.content.orEmpty()),
                profile.enabledSkillIds, memoryState?.revision, port, writer)
        }

        /** 限制调用方提供的记忆长度；需要按版本校验并按需读取时，使用 assets 重载。 */
        fun capture(store: AssistantStore, assistantId: String?, resolvedMemory: String): AssistantRunContext {
            if (assistantId.isNullOrBlank()) throw MissingAssistantBindingException()
            val profile = store.read(assistantId) ?: throw AssistantNotFoundException(assistantId)
            return AssistantRunContext(
                assistantId = profile.id,
                name = profile.name,
                prompt = profile.prompt,
                avatarFileName = profile.avatarFileName,
                memoryEnabled = profile.memoryEnabled,
                resolvedMemory = if (profile.memoryEnabled) boundedAssistantMemoryCore(resolvedMemory) else "",
                enabledSkillIds = profile.enabledSkillIds,
            )
        }
    }
}

fun AssistantStore.capture(assistantId: String?, resolvedMemory: String): AssistantRunContext =
    AssistantRunContext.capture(this, assistantId, resolvedMemory)

fun AssistantStore.capture(assistantId: String?, assets: AssistantAssets): AssistantRunContext =
    AssistantRunContext.capture(this, assistantId, assets)
