package app.daiyu.android.assistants

import app.daiyu.android.skills.SkillManagement

/** Older profiles can contain bare names. Like run capture, resolve them only for a unique origin. */
data class AssistantSkill(val id: String, val name: String, val description: String,
    private val uniqueName: Boolean = true) {
    fun selectedBy(ids: Set<String>) = id in ids || (uniqueName && name in ids)

    fun toggle(ids: Set<String>, on: Boolean): Set<String> = when {
        on -> ids + id
        uniqueName -> ids - id - name
        else -> ids - id
    }
}

internal fun SkillManagement.State.assistantSkills(): List<AssistantSkill> {
    val counts = entries.groupingBy { it.skill.name }.eachCount()
    return entries.map { AssistantSkill(it.id, it.skill.name, it.skill.description, counts[it.skill.name] == 1) }
}
