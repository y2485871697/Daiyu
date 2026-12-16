package app.daiyu.android.ui.screens.settings

import android.os.Bundle
import androidx.compose.runtime.mutableStateOf
import app.daiyu.android.update.ReleaseCheckResult.Available
import app.daiyu.android.update.ReleaseDownloads
import app.daiyu.android.update.ScreenDownloads
import java.util.UUID

/** Activity-owned presentation only. A queue by itself never implies an open dialog. */
internal class ReleaseDialogs {
    val manual = mutableStateOf<Available?>(null)
    val startup = mutableStateOf<Available?>(null)
    val screen = mutableStateOf<Available?>(null)
    val installed = mutableStateOf<String?>(null)

    fun settingsPage(): SettingsLocalPage? = when {
        screen.value != null -> SettingsLocalPage.TASK_SURFACE
        manual.value != null -> SettingsLocalPage.APP_INFO
        else -> null
    }

    // The stopped Activity may be reclaimed without killing the worker process. Keep only
    // one immutable snapshot, never the Activity, callbacks, progress, or URLs in the Bundle.
    private data class Snapshot(val key: String, val page: SettingsLocalPage?, val release: Available,
        val installed: String?, val hadDownload: Boolean)
    private companion object {
        const val KEY = "release-dialog-visit"
        var saved: Snapshot? = null
    }
    private var savedKey: String? = null

    fun forgetSnapshot() {
        if (saved?.key == savedKey) saved = null
        savedKey = null
    }

    fun save(state: Bundle, route: String) {
        forgetSnapshot()
        val page = if (route == "settings") settingsPage() ?: return else null
        val release = when (page) {
            SettingsLocalPage.TASK_SURFACE -> screen.value
            SettingsLocalPage.APP_INFO -> manual.value
            else -> startup.value.takeIf { route == "chat" }
        } ?: return
        val task = if (page == SettingsLocalPage.TASK_SURFACE) ScreenDownloads.state.value else ReleaseDownloads.state.value
        if (task != null && task.release != release) return
        val key = UUID.randomUUID().toString()
        saved = Snapshot(key, page, release, installed.value, task != null)
        savedKey = key
        state.putString(KEY, key)
    }

    fun restore(state: Bundle) {
        val snapshot = saved?.takeIf { it.key == state.getString(KEY) } ?: return
        saved = null
        val task = if (snapshot.page == SettingsLocalPage.TASK_SURFACE) ScreenDownloads.state.value else ReleaseDownloads.state.value
        if (task?.release != (if (snapshot.hadDownload) snapshot.release else null)) return
        when (snapshot.page) {
            SettingsLocalPage.TASK_SURFACE -> {
                installed.value = snapshot.installed
                screen.value = snapshot.release
            }
            SettingsLocalPage.APP_INFO -> manual.value = snapshot.release
            null -> startup.value = snapshot.release
            else -> Unit
        }
    }
}
