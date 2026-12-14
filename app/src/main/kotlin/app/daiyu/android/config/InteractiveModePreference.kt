package app.daiyu.android.config

import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Device-local interaction preference backed by an owner-supplied preferences file.
 * Reading is side-effect free.
 */
internal class InteractiveModePreference(private val preferences: SharedPreferences?) {
    val enabled: Boolean get() = read(preferences)

    /** Explicit user intent is the only write path, including an explicit false. */
    fun setEnabled(enabled: Boolean) {
        preferences?.edit()?.putBoolean(PREF_KEY, enabled)?.apply()
    }

    /**
     * Capture once at run entry. Use this SAME value for the user-barrier registry and capability grant.
     * Keep it with that run: later preference changes apply only to subsequently started runs.
     */
    fun snapshot(): Snapshot = Snapshot(enabled)

    data class Snapshot(val enabled: Boolean)

    // Keep the existing boolean as the global setting, including the original off-by-default behavior.
    private fun settings(): ConversationSwitch = runCatching {
        ConversationSwitch(!enabled, preferences?.getStringSet(DISABLED, null).orEmpty().toSet())
    }.getOrDefault(ConversationSwitch(paused = true))

    fun snapshot(id: String?) = Snapshot(settings().mode(id) == ConversationSwitchMode.ON)

    @Synchronized fun cycle(id: String?) {
        val next = settings().cycle(id)
        preferences?.edit()?.putBoolean(PREF_KEY, !next.paused)?.putStringSet(DISABLED, next.disabled)?.apply()
    }

    @Synchronized fun acceptDraft(id: String) {
        val old = settings()
        val next = old.acceptDraft(id)
        if (next != old) preferences?.edit()?.putStringSet(DISABLED, next.disabled)?.apply()
    }

    fun observeSettings(onChanged: (ConversationSwitch) -> Unit): AutoCloseable =
        observe { onChanged(settings()) }

    /** Immediate current value, then relevant changes, always delivered on the main thread. */
    fun observe(onChanged: (Boolean) -> Unit): AutoCloseable {
        val main = Handler(Looper.getMainLooper())
        val closed = AtomicBoolean(false)
        val refresh = Runnable { if (!closed.get()) onChanged(enabled) }
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (!closed.get() && (key == null || key == PREF_KEY || key == DISABLED)) {
                if (Looper.myLooper() == main.looper) refresh.run() else main.post(refresh)
            }
        }
        preferences?.registerOnSharedPreferenceChangeListener(listener)
        if (Looper.myLooper() == main.looper) refresh.run() else main.post(refresh)
        return AutoCloseable {
            if (closed.compareAndSet(false, true)) {
                preferences?.unregisterOnSharedPreferenceChangeListener(listener)
                main.removeCallbacks(refresh)
            }
        }
    }

    companion object {
        const val PREF_KEY = "interactive_mode"
        private const val DISABLED = "question_card_disabled_conversations"

        /** Missing, unavailable or unreadable preferences mean off. */
        fun read(preferences: SharedPreferences?): Boolean =
            runCatching { preferences?.getBoolean(PREF_KEY, false) ?: false }.getOrDefault(false)
    }
}
