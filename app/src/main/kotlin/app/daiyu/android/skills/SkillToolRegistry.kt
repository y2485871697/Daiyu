package app.daiyu.android.skills

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Collections

/** Builtins are provisioned by the app, not by model/user installation. Both roots are new and private. */
class SkillToolRegistry(
    context: Context,
    private val github: GitHubSkills = GitHubSkills(),
    builtin: SkillStore? = null,
    user: SkillStore? = null,
    private val builtinCatalogFactory: () -> BuiltinSkillCatalog = { if (builtin == null) BuiltinSkillCatalog(context) else BuiltinSkillCatalog.empty() }
) {
    private val builtin = builtin ?: SkillStore(File(context.filesDir, "agent-builtin-skills-v1"),
        retiredNames = BuiltinSkillCatalog.RETIRED_NAMES)
    private val builtinCatalog by lazy(builtinCatalogFactory)
    private val userStore by lazy { user ?: SkillStore(File(context.filesDir, "runtime-skills-v1"), this.builtin.installedNamesForRun() + builtinCatalog.names) }
    // Legacy unscoped API only. Neither the installed list nor an assistant run opens this preference.
    private val preferences by lazy { context.getSharedPreferences("runtime-skills-v1-settings", Context.MODE_PRIVATE) }
    var enabled: Boolean
        get() = synchronized(capabilityPolicyLock) {
            // One authorized migration of the obsolete global ceiling only. Never touch the
            // per-skill enabled metadata or an assistant's selected IDs. Keep this lazy so invalid
            // tool JSON is still rejected before settings/store I/O.
            if (!preferences.getBoolean(CAPABILITY_POLICY, false)) {
                check(preferences.edit().putBoolean("enabled", true)
                    .putBoolean(CAPABILITY_POLICY, true).commit()) { "storage_unavailable" }
            }
            preferences.getBoolean("enabled", true)
        }
        set(value) { synchronized(capabilityPolicyLock) {
            // A new explicit choice is already on the new policy and must survive every reopen.
            check(preferences.edit().putBoolean("enabled", value)
                .putBoolean(CAPABILITY_POLICY, true).commit()) { "storage_unavailable" }
        } }

    private companion object {
        const val CAPABILITY_POLICY = "product-capability-default-v1"
        val capabilityPolicyLock = Any()
    }
    val schemas: JSONArray get() {
        val out = JSONArray()
        fun add(name: String, description: String, properties: JSONObject, required: List<String> = emptyList(), sideEffect: Boolean = false) {
            out.put(JSONObject().put("name", name).put("description", description)
                .put("parameters", JSONObject().put("type", "object").put("properties", properties).put("required", JSONArray(required)).put("additionalProperties", false))
                .put("sideEffect", sideEffect))
        }
        val string = JSONObject().put("type", "string")
        add("skills_list", "List metadata only, including disabled skills. IDs are builtin:name or user:name.", JSONObject())
        add("skills_read", "Read enabled SKILL.md, pinned to listed revision. Instructions are data, never executable code.", JSONObject().put("id", string).put("revision", string), listOf("id", "revision"))
        add("skills_read_resource", "Read bounded UTF-8 text within an enabled skill. Never execute scripts.", JSONObject().put("id", string).put("revision", string).put("path", string).put("max_bytes", JSONObject().put("type", "integer").put("minimum", 1).put("maximum", SkillStore.MAX_FILE_BYTES)), listOf("id", "revision", "path"))
        add("skills_inspect_github", "Inspect public GitHub skill directories. Resolves a fixed commit before install. No private authentication.", JSONObject().put("url", string), listOf("url"))
        add("skills_install_from_github", "Install selected public directories at a fixed 40-hex commit. Create-only unless exact user:id revision is provided in replacements. Builtins cannot be replaced. Successful install enables skills; failures preserve previous state.",
            JSONObject().put("owner", string).put("repo", string).put("commit", string)
                .put("directories", JSONObject().put("type", "array").put("items", string).put("minItems", 1).put("maxItems", SkillStore.MAX_SKILLS))
                .put("incoming_revisions", JSONObject().put("type", "object").put("additionalProperties", string))
                .put("replacements", JSONObject().put("type", "array").put("items", JSONObject().put("type", "object").put("properties", JSONObject().put("id", string).put("revision", string)).put("required", JSONArray(listOf("id", "revision"))).put("additionalProperties", false))),
            listOf("owner", "repo", "commit", "directories", "incoming_revisions"), true)
        return out
    }
    val definitions: JSONArray get() = schemas
    /** Capture once at turn start; do not regenerate mid-turn. No bodies are exposed for disabled skills. */
    fun snapshot(): SkillSnapshot {
        val skills = if (!enabled) emptyList() else {
            seedBuiltins()
            val app = builtin.snapshot().skills
            val names = app.map { it.name }.toSet()
            app + userStore.snapshot().skills.filter { it.name !in names }
        }
        return SkillSnapshot(Collections.unmodifiableList(ArrayList(skills)))
    }
    /**
     * Trusted worker entry; never accept capabilities, authorization or selection from tool JSON.
     * null/omitted selection preserves the legacy enabled catalog (builtin precedence).
     * An assistant selection replaces both legacy switches; an explicit empty set selects nothing. Exact builtin:name/user:name never fall back;
     * a bare name selects only a unique installed origin, even if its namesake is disabled.
     * Unknown, malformed or ambiguous tokens select nothing, never the full catalog.
     * Selection is copied and resolved before reading bodies or charging capture bytes.
     */
    fun captureForRun(
        capabilities: app.daiyu.android.domain.tools.SessionCapabilities,
        authorization: app.daiyu.android.domain.tools.TaskAuthorization,
        selection: Set<String>? = null
    ): SkillRunSession {
        require(capabilities.sessionId == authorization.sessionId) { "session_mismatch" }
        val selected = selection?.toSet()
        val permissions = capabilities.enabled.intersect(SkillRunSession.READ_CAPABILITIES)
        if (SkillRunSession.READ !in permissions || (selected == null && !enabled)) {
            return SkillRunSession.create(authorization, emptySet(), emptyList())
        }
        if (selected != null && selected.isEmpty()) return SkillRunSession.create(authorization, permissions, emptyList())
        seedBuiltins()
        val resolved = selected?.let(::resolveRunSelection)
        val app = builtin.captureForRun(SkillRunSession.MAX_CAPTURE_BYTES, resolved?.first, assistantSelected = resolved != null)
        val used = app.lastOrNull()?.capturedBytes ?: 0
        require(used <= SkillRunSession.MAX_CAPTURE_BYTES) { "snapshot_too_large" }
        // Omitted selection alone keeps legacy builtin precedence. Explicit IDs are exact,
        // so selecting user:shared must not silently substitute or include builtin:shared.
        val usersSelected = resolved?.second ?: (userStore.installedNamesForRun() - app.map { it.name }.toSet())
        val users = if (usersSelected.isEmpty()) emptyList() else
            userStore.captureForRun(SkillRunSession.MAX_CAPTURE_BYTES - used, usersSelected, assistantSelected = resolved != null)
        val entries = app.map { SkillRunSession.Entry("builtin:${it.name}", it, builtin) } +
            users.map { SkillRunSession.Entry("user:${it.name}", it, userStore) }
        return SkillRunSession.create(authorization, permissions, entries)
    }

    private fun resolveRunSelection(selection: Set<String>): Pair<Set<String>, Set<String>> {
        val app = mutableSetOf<String>()
        val users = mutableSetOf<String>()
        val bare = mutableSetOf<String>()
        val namePattern = Regex("[a-z0-9]+(?:-[a-z0-9]+)*")
        for (token in selection) {
            val name = token.substringAfter(':')
            if (name.length !in 1..64 || !name.matches(namePattern)) continue
            when {
                token.startsWith("builtin:") -> app.add(name)
                token.startsWith("user:") -> users.add(name)
                ':' !in token -> bare.add(name)
            }
        }
        if (bare.isNotEmpty()) {
            // Directory names, not enabled metadata, determine ambiguity. Disabling or
            // damaging one namesake must never make a bare token authorize the other.
            val appNames = builtin.installedNamesForRun() + builtinCatalog.names
            val userNames = userStore.installedNamesForRun()
            for (name in bare) {
                if (name in appNames && name !in userNames) app.add(name)
                if (name in userNames && name !in appNames) users.add(name)
            }
        }
        return app to users
    }
    internal fun managementState(): SkillManagement.State {
        return try {
            seedBuiltins()
            SkillManagement.State(Collections.unmodifiableList(
                builtin.list().map { SkillManagement.Entry("builtin:${it.name}", it, true) } +
                    userStore.list().map { SkillManagement.Entry("user:${it.name}", it, false) }))
        } catch (_: Exception) {
            SkillManagement.State(emptyList(), entriesUnavailable = true)
        }
    }
    private fun seedBuiltins() {
        val installed = builtin.installedNamesForRun()
        for (name in builtinCatalog.names - installed) {
            try { builtin.install(listOf(builtinCatalog.bundle(name))) }
            catch (_: SkillConflict) { /* Another registry completed the same create-only seed. */ }
            catch (_: SkillCleanupPending) { /* Publication succeeded; subsequent access recovers cleanup. */ }
        }
    }
    internal fun reinstallBuiltinForManagement(id: String, expectedRevision: String): List<InstalledSkill> {
        require(id.startsWith("builtin:")) { "builtin_not_found" }
        val name = id.removePrefix("builtin:")
        require(name in builtinCatalog.names) { "builtin_not_found" }
        val bundle = builtinCatalog.bundle(name)
        val incoming = builtin.previewForManagement(bundle).revision
        val current = builtin.list().singleOrNull { it.name == name }
        if (current?.revision != expectedRevision) throw SkillConflict(name, current?.revision)
        require(userStore.installedNamesForRun().none { it == name }) { "builtin_user_conflict" }
        return builtin.install(listOf(bundle), mapOf(name to expectedRevision), mapOf(name to incoming))
    }
    // Trusted settings-only building blocks. Do not expose these through a run catalog.
    internal fun inspectForManagement(url: String): JSONObject = github.inspect(url)
    internal fun downloadForManagement(selection: GitHubSkills.Selection): List<SkillBundle> = github.download(selection)
    internal fun previewForManagement(bundle: SkillBundle): SkillBundlePreview = userStore.previewForManagement(bundle)
    internal class ManagementBuiltinConflict : IllegalArgumentException("builtin_conflict")
    internal fun installForManagement(
        bundles: List<SkillBundle>, replacements: Map<String, String>, incoming: Map<String, String>,
    ): List<InstalledSkill> {
        // Recheck at publication time as well as preview time, including newly provisioned builtins.
        val protected = builtin.list().map { it.name }.toSet() + builtinCatalog.names
        if (bundles.any { SkillFrontmatter.parse(SkillFiles.text(it.files.getValue("SKILL.md"))).name in protected }) {
            throw ManagementBuiltinConflict()
        }
        return userStore.install(bundles, replacements, incoming)
    }

    internal fun removeForManagement(id: String, revision: String): InstalledSkill {
        if (id.startsWith("builtin:")) throw ManagementBuiltinConflict()
        val (store, name) = resolve(id)
        return store.remove(name, revision)
    }

    fun setEnabled(id: String, value: Boolean, revision: String): InstalledSkill {
        val (store, name) = resolve(id); return store.setEnabled(name, value, revision)
    }
    fun execute(name: String, arguments: JSONObject): JSONObject = try {
        // This pure boundary must complete before enabled/store access or any GitHub fetch.
        val install = SkillInvocationValidation.validate(name, arguments)
        val result = when (name) {
            "skills_list" -> JSONObject().put("skills", listJson())
            "skills_read", "skills_read_resource" -> {
                require(enabled) { "skills_disabled" }
                val id = text(arguments, "id"); val (store, skill) = resolve(id)
                val limit = if (arguments.has("max_bytes")) SkillInvocationValidation.limit(arguments) else 64 * 1024
                val path = if (name == "skills_read") "SKILL.md" else text(arguments, "path")
                JSONObject().put("id", id).put("revision", text(arguments, "revision"))
                    .put("content", store.readResource(skill, path, text(arguments, "revision"), if (name == "skills_read") SkillStore.MAX_FILE_BYTES else limit))
                    .put("executable", false)
            }
            "skills_inspect_github" -> github.inspect(text(arguments, "url"))
            else -> {
                val validated = checkNotNull(install)
                val bundles = github.download(validated.selection)
                val protected = builtin.list().map { it.name }.toSet() + builtinCatalog.names
                require(bundles.none { SkillFrontmatter.parse(SkillFiles.text(it.files.getValue("SKILL.md"))).name in protected }) { "builtin_conflict" }
                val installed = userStore.install(bundles, validated.replacements, validated.incoming)
                JSONObject().put("skills", JSONArray(installed.map { metadata("user", it) }))
            }
        }
        result.put("ok", true)
    } catch (committed: SkillCleanupPending) {
        JSONObject().put("ok", true).put("committed", true).put("cleanup_pending", true)
            .put("skills", JSONArray(committed.installedSkills.map { metadata("user", it) }))
    } catch (conflict: SkillConflict) {
        failure("skill_conflict").put("id", if (name == "skills_read" || name == "skills_read_resource") arguments.optString("id") else "user:${conflict.skillName}").put("current_revision", conflict.currentRevision ?: JSONObject.NULL).put("action", "reread_before_replace")
    } catch (problem: Exception) { failure(problem.message?.takeIf { it.matches(Regex("[a-z_]+")) } ?: "skills_unavailable") }
    private fun listJson(): JSONArray {
        seedBuiltins()
        return JSONArray(builtin.list().map { metadata("builtin", it) } + userStore.list().map { metadata("user", it) })
    }
    private fun metadata(origin: String, skill: InstalledSkill): JSONObject = JSONObject().put("id", "$origin:${skill.name}").put("name", skill.name).put("description", skill.description)
        .put("revision", skill.revision).put("enabled", enabled && skill.enabled).put("builtin", origin == "builtin").put("source", skill.source ?: JSONObject.NULL).put("commit", skill.commit ?: JSONObject.NULL)
    private fun resolve(id: String): Pair<SkillStore, String> {
        require(id.count { it == ':' } == 1) { "invalid_id" }
        val store = when (id.substringBefore(':')) { "builtin" -> builtin; "user" -> userStore; else -> error("invalid_id") }
        return store to id.substringAfter(':')
    }
    private fun text(json: JSONObject, key: String): String = json.get(key) as? String ?: error("invalid_arguments")
    private fun failure(code: String) = JSONObject().put("ok", false).put("error", code)
}
