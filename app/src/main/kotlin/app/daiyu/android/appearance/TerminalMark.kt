package app.daiyu.android.appearance

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.Image
import app.daiyu.android.ui.app.LocalAppearanceDark
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.graphics.asImageBitmap
import app.daiyu.android.R
import app.daiyu.android.domain.appearance.IconAppearance

@Composable
internal fun TerminalMark(modifier: Modifier = Modifier, preview: IconAppearance? = null) {
    val context = LocalContext.current.applicationContext
    val darkSurface = LocalAppearanceDark.current
    var revision by remember(context) { mutableIntStateOf(0) }
    DisposableEffect(context) {
        val preferences = context.getSharedPreferences("task17_icon_appearance", Context.MODE_PRIVATE)
        // The listener can run inside commit(), before the store has verified its write.
        // Invalidate here and read the verified settings on the next composition.
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> revision++ }
        preferences.registerOnSharedPreferenceChangeListener(listener)
        onDispose { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val settings = remember(context, revision, preview) {
        (preview ?: runCatching { IconAppearanceStore(context).load() }.getOrNull())
            ?.takeIf { it.syncWelcome } ?: IconAppearance()
    }
    if (settings.needsDrawing(darkSurface)) {
        val bitmap = remember(settings, darkSurface) { settings.artwork(darkSurface, transparent = true).asImageBitmap() }
        Image(bitmap, contentDescription = null, modifier = modifier)
    } else {
        val mark = remember(context, settings, darkSurface) {
            DaiyuIconResources.markId(context, settings.previewIcon(darkSurface)).takeIf { it != 0 } ?: R.drawable.ic_terminal_mark
        }
        Image(painterResource(mark), contentDescription = null, modifier = modifier)
    }
}
