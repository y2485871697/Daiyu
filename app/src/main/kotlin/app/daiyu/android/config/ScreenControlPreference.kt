package app.daiyu.android.config

import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Local to this device; changes also revoke live screen leases. */
internal class ScreenControlPreference(private val preferences: SharedPreferences) {
    private val settings = MutableStateFlow(runCatching {
        ConversationSwitch(preferences.getBoolean(PAUSED, false), preferences.getStringSet(DISABLED, null).orEmpty().toSet())
    }.getOrDefault(ConversationSwitch(true, emptySet())))
    val state = settings.asStateFlow()
    fun enabled(id: String?) = settings.value.mode(id) == ConversationSwitchMode.ON

    // A run may have frozen its tool catalog before the user revoked access. Close only its
    // screen scope, including pending location questions and foreground/virtual leases.
    private val scopes = mutableMapOf<AutoCloseable, String>()
    fun watch(id: String, scope: AutoCloseable): AutoCloseable {
        val allowed = synchronized(this) { enabled(id).also { if (it) scopes[scope] = id } }
        if (!allowed) scope.close()
        return AutoCloseable { synchronized(this) { scopes.remove(scope) } }
    }

    fun cycle(id: String?) {
        val revoked = synchronized(this) {
            save(settings.value.cycle(id))
            scopes.filterValues { !enabled(it) }.keys
        }
        revoked.forEach { it.close() }
    }

    // The empty key is the unsent composer. Move it only after the first real send commits.
    fun acceptDraft(id: String) {
        val revoked = synchronized(this) {
            val old = settings.value
            val next = old.acceptDraft(id)
            if (old == next) return
            save(next)
            scopes.filterValues { it == id }.keys
        }
        revoked.forEach { it.close() }
    }

    private fun save(value: ConversationSwitch) {
        preferences.edit().putBoolean(PAUSED, value.paused).putStringSet(DISABLED, value.disabled).apply()
        settings.value = value
    }

    private companion object {
        const val PAUSED = "screen_control_all_disabled"
        const val DISABLED = "screen_control_disabled_conversations"
    }
}
