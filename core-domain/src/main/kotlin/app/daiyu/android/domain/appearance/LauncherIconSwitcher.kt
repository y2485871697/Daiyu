package app.daiyu.android.domain.appearance

/** Mirrors PM's explicit state, including DEFAULT. Restore it, not just a boolean. */
enum class IconComponentState { DEFAULT, ENABLED, DISABLED, DISABLED_USER, DISABLED_UNTIL_USED }
data class IconComponentSnapshot(val state: IconComponentState, val enabled: Boolean)

interface LauncherComponentPort {
    /** Must reject absent components, non-alias components and aliases without their required filters. */
    fun validate(componentName: String)
    fun snapshot(componentName: String): IconComponentSnapshot
    /** Must use DONT_KILL_APP. */
    fun setState(componentName: String, state: IconComponentState)
}

/** Production validates both alias families and can enumerate active aliases in bulk. */
interface PairedIconComponentPort : LauncherComponentPort {
    // Manifest class names do not change when a test variant adds an applicationIdSuffix.
    val aliasNamespace: String
    fun validatedEnabledAliases(): Set<String>
}

/** Refresh active notifications, not just future builders. No service restart is implied. */
fun interface IconNotificationPort {
    /** 在调用线程同步刷新，失败抛错，通知 ID 和渠道由实现管理。
     * MainThreadIconNotifications 须在主线程调用，线程切换由调用方负责。
     */
    fun refresh(entry: DaiyuIconCatalog.Entry)
}

/** Receipts distinguish launcher success from notification/persistence failure. */
data class IconSyncResult(
    val launcherApplied: Boolean,
    val selected: DaiyuIconCatalog.Entry,
    val failures: List<IconSyncFailure> = emptyList(),
    val retainedComponents: List<String> = emptyList(),
) {
    val complete: Boolean get() = launcherApplied && failures.isEmpty()
}
data class IconSyncFailure(val stage: String, val component: String?, val detail: String)

class LauncherIconSwitcher(
    packageName: String,
    private val components: LauncherComponentPort,
    private val notifications: IconNotificationPort,
    /** Persist current resource only after launcher success, before refreshing notifications. */
    private val recordSelection: (DaiyuIconCatalog.Entry) -> Unit,
) {
    private val paired = components as? PairedIconComponentPort
    private val namespace = paired?.aliasNamespace ?: packageName
    private val launchers = DaiyuIconCatalog.entries.map { it.componentName(namespace) }
    private val shares = if (paired == null) emptyList() else DaiyuIconCatalog.entries.map {
        DaiyuIconManifest.shareComponentName(namespace, it)
    }

    /** Only an explicit user choice may re-enable a DISABLED_USER target. */
    @Synchronized
    fun apply(selected: DaiyuIconCatalog.Entry, userInitiated: Boolean = false): IconSyncResult {
        require(selected in DaiyuIconCatalog.entries)
        val launcherTarget = selected.componentName(namespace)
        val groups = linkedMapOf(launcherTarget to launchers)
        if (paired != null) groups[DaiyuIconManifest.shareComponentName(namespace, selected)] = shares
        val targets = groups.keys
        val before = linkedMapOf<String, IconComponentSnapshot>()
        val failures = mutableListOf<IconSyncFailure>()
        fun failure(stage: String, component: String?, error: Exception) {
            failures += IconSyncFailure(stage, component, error.message ?: error.javaClass.simpleName)
        }
        try {
            // Only active aliases and the two destinations can be changed. Never cache live PM state:
            // an upgrade may have an explicit launcher but only the manifest-default share alias.
            val active = paired?.validatedEnabledAliases()
            val names = if (active == null) launchers else active + targets
            names.forEach { components.validate(it); before[it] = components.snapshot(it) }
            check(active == null || active == before.filterValues { it.enabled }.keys) { "Alias state changed during sync" }
        } catch (error: Exception) {
            failure("validate", null, error)
            return IconSyncResult(false, selected, failures, before.filterValues { it.enabled }.keys.toList())
        }
        val previous = before.filterValues { it.enabled }.keys
        val blocked = targets.firstOrNull { before.getValue(it).state == IconComponentState.DISABLED_USER }
        if (!userInitiated && blocked != null) {
            failures += IconSyncFailure("user-disabled", blocked, "Only an explicit user choice may re-enable this alias")
            return IconSyncResult(false, selected, failures, previous.toList())
        }
        val touched = linkedSetOf<String>()
        var changing: String? = null
        fun write(name: String, state: IconComponentState) {
            touched += name // PM can mutate before throwing.
            components.setState(name, state)
        }
        try {
            // Verify BOTH new entrances before retiring any old one, even during startup repair.
            for (target in targets) {
                changing = target
                if (before.getValue(target).state != IconComponentState.ENABLED) {
                    write(target, IconComponentState.ENABLED)
                }
            }
            if (touched.isNotEmpty() || previous != targets) {
                for (target in targets) {
                    changing = target
                    check(components.snapshot(target).enabled) { "New alias did not become enabled: $target" }
                }
            }
            for (name in previous - targets) {
                changing = name
                write(name, IconComponentState.DISABLED)
            }
            if (touched.isNotEmpty()) {
                changing = null
                val active = paired?.validatedEnabledAliases() ?: launchers.filterTo(mutableSetOf()) {
                    components.snapshot(it).enabled
                }
                check(active == targets) { "Unexpected active aliases: $active" }
            }
        } catch (error: Exception) {
            failure("switch", changing, error)
            fun enabled(name: String) = try { components.snapshot(name).enabled } catch (_: Exception) { false }
            fun restore(name: String, state: IconComponentState, stage: String) {
                try { components.setState(name, state) }
                catch (recovery: Exception) { failure(stage, name, recovery) }
            }
            // Restore exact former states first, including manifest DEFAULT. An active launcher
            // is not proof that an old share receiver survived (or vice versa).
            for (name in touched.intersect(previous)) {
                restore(name, before.getValue(name).state, "restore-enable")
                if (!enabled(name)) restore(name, IconComponentState.ENABLED, "restore-enable")
            }
            val retained = mutableListOf<String>()
            for ((destination, family) in groups) {
                val prior = previous.filter { it in family }
                if (destination in touched && destination !in previous && prior.any(::enabled)) {
                    restore(destination, before.getValue(destination).state, "restore-state")
                }
                val live = (prior + destination).distinct().filter(::enabled)
                if (live.isNotEmpty()) {
                    retained += live
                } else {
                    restore(destination, IconComponentState.ENABLED, "emergency-enable")
                    if (enabled(destination)) retained += destination
                    else failures += IconSyncFailure("no-verified-entry", destination, "PackageManager rejected recovery")
                }
            }
            return IconSyncResult(false, selected, failures, retained)
        }
        try { recordSelection(selected) } catch (error: Exception) { failure("persist-current", launcherTarget, error) }
        // Also refresh when already selected: process restart / theme change can stale notifications.
        try { notifications.refresh(selected) } catch (error: Exception) { failure("notification", launcherTarget, error) }
        return IconSyncResult(true, selected, failures, targets.toList())
    }
}
