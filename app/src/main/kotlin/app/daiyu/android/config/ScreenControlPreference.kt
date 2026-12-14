package app.daiyu.android.config

import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class ScreenControlMode(val label: String) {
    ON("开启"), CONVERSATION_OFF("当前会话关闭"), ALL_OFF("所有会话关闭")
}

/** Local to this device. A global pause masks, rather than erases, individual opt-outs. */
internal class ScreenControlPreference(private val preferences: SharedPreferences) {
    data class Settings(val paused: Boolean, val disabled: Set<String>) {
        fun mode(id: String?) = when {
            paused -> ScreenControlMode.ALL_OFF
            id.orEmpty() in disabled -> ScreenControlMode.CONVERSATION_OFF
            else -> ScreenControlMode.ON
        }
    }

    private val settings = MutableStateFlow(runCatching {
        Settings(preferences.getBoolean(PAUSED, false), preferences.getStringSet(DISABLED, null).orEmpty().toSet())
    }.getOrDefault(Settings(true, emptySet())))
    val state = settings.asStateFlow()
    fun enabled(id: String?) = settings.value.mode(id) == ScreenControlMode.ON

    // A run may have frozen its tool catalog before the user revoked access. Close only its
    // screen scope, including pending location questions and foreground/virtual leases.
    private val scopes = mutableMapOf<AutoCloseable, String>()
    fun watch(id: String, scope: AutoCloseable): AutoCloseable {
        val allowed = synchronized(this) { enabled(id).also { if (it) scopes[scope] = id } }
        if (!allowed) scope.close()
        return AutoCloseable { synchronized(this) { scopes.remove(scope) } }
    }

    fun cycle(id: String?) {
        val key = id.orEmpty()
        val revoked = synchronized(this) {
            val old = settings.value
            save(when (old.mode(id)) {
                ScreenControlMode.ON -> old.copy(disabled = old.disabled + key)
                ScreenControlMode.CONVERSATION_OFF -> old.copy(paused = true)
                ScreenControlMode.ALL_OFF -> Settings(false, old.disabled - key)
            })
            scopes.filterValues { !enabled(it) }.keys
        }
        revoked.forEach { it.close() }
    }

    // The empty key is the unsent composer. Move it only after the first real send commits.
    fun acceptDraft(id: String) {
        val revoked = synchronized(this) {
            val old = settings.value
            if ("" !in old.disabled) return
            save(old.copy(disabled = old.disabled - "" + id))
            scopes.filterValues { it == id }.keys
        }
        revoked.forEach { it.close() }
    }

    private fun save(value: Settings) {
        preferences.edit().putBoolean(PAUSED, value.paused).putStringSet(DISABLED, value.disabled).apply()
        settings.value = value
    }

    private companion object {
        const val PAUSED = "screen_control_all_disabled"
        const val DISABLED = "screen_control_disabled_conversations"
    }
}
