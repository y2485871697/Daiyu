package app.daiyu.android

import android.content.Context
import android.content.SharedPreferences

/** Local presentation history, never a running-mode selection or a permission grant. */
internal class ChatOnboarding(
    private val prefs: SharedPreferences,
    private val updatedInstall: () -> Boolean,
) {
    constructor(context: Context) : this(context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE), {
        @Suppress("DEPRECATION")
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        isUpgrade(info.firstInstallTime, info.lastUpdateTime)
    })

    // Older releases could use NORMAL indefinitely without writing a mode file. Only
    // waive the first-run UI for them; never write NORMAL over an existing selection.
    fun needsMode(hasSelection: Boolean): Boolean {
        if (hasSelection) return false
        if (prefs.contains(LEGACY_DEFAULT)) return !prefs.getBoolean(LEGACY_DEFAULT, false)
        val legacy = try { updatedInstall() } catch (_: Exception) { return true }
        // Keep an interrupted fresh setup explicit, even across a later APK update.
        prefs.edit().putBoolean(LEGACY_DEFAULT, legacy).apply()
        return !legacy
    }

    val needsGuide: Boolean get() = !prefs.getBoolean(GUIDE_SHOWN, false)

    fun guideShown() {
        if (needsGuide) prefs.edit().putBoolean(GUIDE_SHOWN, true).apply()
    }

    companion object {
        const val PREFERENCES = "chat-onboarding"
        const val GUIDE_SHOWN = "gesture-guide-v1-shown"
        private const val LEGACY_DEFAULT = "legacy-default-mode"
        fun isUpgrade(firstInstall: Long, lastUpdate: Long) = firstInstall > 0L && lastUpdate > firstInstall
    }
}
