package app.daiyu.android.assistants

object AssistantDefaults {
    val ENABLED_SKILL_IDS: List<String> = emptyList()
}

data class AssistantProfile(
    val id: String,
    val name: String,
    val prompt: String,
    val avatarFileName: String? = null,
    val createdAt: Long = 0L,
    val memoryEnabled: Boolean = true,
    val enabledSkillIds: List<String> = AssistantDefaults.ENABLED_SKILL_IDS,
    val description: String = "",
    val autoMemoryWriteEnabled: Boolean = false,
    val autoMemoryDeleteEnabled: Boolean = false,
) {
    // Legacy profiles may grant append alone. Never infer consent to delete from that bit.
    val autoMemoryManagementEnabled: Boolean
        get() = memoryEnabled && autoMemoryWriteEnabled && autoMemoryDeleteEnabled
}

object AssistantPrompt {
    const val DEFAULT_ID = "default"
    const val DEFAULT_NAME = "代鱼"
    const val EMPTY_PROMPT = "你是 代鱼，运行在 Android 设备上的 AI 助手。" +
        "你可以回答问题、与用户交流，也可以通过当前可用的工具了解设备情况并执行操作。" +
        "回答使用用户的语言，简洁、直接、自然。"
    fun identity(name: String): String {
        val safe = name.trim().ifBlank { DEFAULT_NAME }
        return "你是 $safe，运行在 Android 设备上的 AI 助手。" +
            "你可以回答问题、与用户交流，也可以通过当前可用的工具了解设备情况并执行操作。" +
            "回答使用用户的语言，简洁、直接、自然。"
    }
    fun build(name: String, prompt: String): String {
        val body = prompt.trim()
        return if (body.isEmpty()) identity(name) else identity(name) + "\n\n人格设定：\n" + body
    }
}

object AssistantStorage {
    fun id(raw: String): String {
        require(raw.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,79}"))) { "助手 ID 无效" }
        return raw
    }
}
