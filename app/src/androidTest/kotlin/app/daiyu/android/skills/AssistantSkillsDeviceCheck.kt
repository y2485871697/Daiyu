package app.daiyu.android.skills

import android.content.ContextWrapper
import android.content.SharedPreferences
import app.daiyu.android.assistants.assistantSkills
import app.daiyu.android.domain.tools.SessionCapabilities
import app.daiyu.android.domain.tools.TaskAuthorization
import app.daiyu.android.integration.tools.ScopedSkillTools
import java.io.File

/** Isolated device check against real stores and the catalog; no installation, live app data or model. */
object AssistantSkillsDeviceCheck {
    @JvmStatic fun main(args: Array<String>) {
        val root = File(args.single()).canonicalFile
        check(root.name.startsWith("dy-skills-test-") && root.list()?.isEmpty() == true)
        val context = object : ContextWrapper(null) {
            override fun getFilesDir() = root
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                error("assistant capture touched legacy preferences")
        }
        val user = SkillStore(File(root, "user"))
        val builtin = SkillStore(File(root, "builtin"))
        fun registry() = SkillToolRegistry(context, builtin = builtin, user = user)
        fun bundle(name: String, body: String) = SkillBundle(mapOf(
            "SKILL.md" to "---\nname: $name\ndescription: Selection check\n---\n$body".toByteArray(),
            "references/guide.md" to "guide $body".toByteArray()))
        val old = user.install(listOf(bundle("demo", "first"))).single()
        user.setEnabled(old.name, false, old.revision)
        user.install(listOf(bundle("other", "private")))
        val library = registry().managementState().assistantSkills()
        val demo = library.single { it.id == "user:demo" }
        val selected = demo.toggle(emptySet(), true)
        check(library.filter { it.selectedBy(selected) } == listOf(demo))
        check(demo.selectedBy(setOf("demo")) && demo.toggle(setOf("demo"), false).isEmpty())
        fun grants(task: TaskAuthorization) = SessionCapabilities(task.sessionId,
            setOf(SkillRunSession.READ, SkillRunSession.RESOURCE))
        val path = "references/guide.md"
        for (chat in listOf("first", "second")) {
            val task = TaskAuthorization(chat, "read")
            registry().captureForRun(grants(task), task, selected).use { run ->
                check(run.index(task).single().id == demo.id)
                check(ScopedSkillTools.create(run, task).map { it.definition.name }.toSet() ==
                    setOf("skills_list", "skills_read", "skills_read_resource"))
                check(run.read(task, demo.id, old.revision).endsWith("first"))
                check(run.readResource(task, demo.id, old.revision, path) == "guide first")
                check(runCatching { run.read(task, "user:other", old.revision) }.exceptionOrNull()?.message == "skill_not_found")
            }
        }
        println("PASS two conversations, picker, catalog, body, resource and no legacy preference access")
        val task = TaskAuthorization("third", "unselected")
        registry().captureForRun(grants(task), task, emptySet()).use { run ->
            check(ScopedSkillTools.create(run, task).isEmpty())
            check(runCatching { run.read(task, demo.id, old.revision) }.exceptionOrNull()?.message == "skill_not_found")
        }
        registry().captureForRun(SessionCapabilities(task.sessionId, emptySet()), task, selected).use {
            check(it.availableTools.isEmpty())
        }
        check(!user.list().single { it.name == "demo" }.enabled)
        builtin.install(listOf(bundle("demo", "builtin")))
        check(registry().managementState().assistantSkills().none { it.selectedBy(setOf("demo")) })
        registry().captureForRun(grants(task), task, setOf("demo")).use { check(it.index(task).isEmpty()) }
        println("PASS unselected assistant, missing grant, unchanged legacy flag, ambiguous bare name")
        registry().captureForRun(grants(task), task, selected).use { run ->
            check(run.index(task).single().id == demo.id)
            val child = TaskAuthorization(task.sessionId, "child")
            run.child(task, child, SessionCapabilities(task.sessionId, setOf(SkillRunSession.READ))).use {
                check(it.read(child, demo.id, old.revision).endsWith("first"))
                check(runCatching { it.readResource(child, demo.id, old.revision, path) }.exceptionOrNull()?.message == "skills_not_authorized")
            }
            user.install(listOf(bundle("demo", "new")), mapOf(old.name to old.revision))
            check(run.read(task, demo.id, old.revision).endsWith("first"))
            check(runCatching { run.readResource(task, demo.id, old.revision, path) }.exceptionOrNull() is SkillConflict)
        }
        println("PASS exact origin, narrower child grant, frozen instructions and stale resource rejection")
    }
}
