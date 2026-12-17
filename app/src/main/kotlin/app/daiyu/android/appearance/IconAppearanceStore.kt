package app.daiyu.android.appearance

import android.content.Context
import android.content.SharedPreferences
import app.daiyu.android.domain.appearance.IconAppearance
import app.daiyu.android.domain.appearance.IconThemeMode
import app.daiyu.android.domain.appearance.DaiyuIconCatalog
import java.util.WeakHashMap
import app.daiyu.android.domain.appearance.TerminalDesign

/** Stores icon appearance preferences and the current launcher icon resource. */
class IconAppearanceStore internal constructor(
    private val appearance: SharedPreferences,
    private val launcher: SharedPreferences,
) {
    // Keep the existing on-disk namespaces so upgrades retain the chosen colors.
    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences("task17_icon_appearance", Context.MODE_PRIVATE),
        context.applicationContext.getSharedPreferences("launcher_icon", Context.MODE_PRIVATE),
    )

    fun load(): IconAppearance = synchronized(lock) {
        check(fenced[appearance] != true) { "图标偏好写入结果未确认，请重新保存" }
        read()
    }

    private fun read(): IconAppearance = IconAppearance(
        themeMode = IconThemeMode.fromPersistedValue(appearance.getString("theme_mode", null)),
        iconLightColor = appearance.getInt("icon_light_color", IconAppearance.DEFAULT_ICON_LIGHT),
        iconDarkColor = appearance.getInt("icon_dark_color", IconAppearance.DEFAULT_ICON_DARK),
        iconCatColor = appearance.getInt("icon_cat_color", IconAppearance.DEFAULT_ICON_CAT),
        style = appearance.getInt("terminal_style", 0),
        lightPalette = appearance.getInt("terminal_day", 0),
        darkPalette = appearance.getInt("terminal_night", 0),
        detail = appearance.getInt("terminal_detail", 0),
        syncWelcome = appearance.getInt("terminal_welcome", 1) != 0,
        design = TerminalDesign.legacy(appearance.getInt("terminal_detail", 0)).let { old ->
            TerminalDesign(appearance.getInt("day_base", 0), appearance.getInt("day_ink", 0),
                appearance.getInt("night_base", 0), appearance.getInt("night_ink", 0),
                appearance.getInt("terminal_size", old.scale), appearance.getInt("terminal_angle", old.angle),
                appearance.getInt("terminal_dots", if (old.dots) 1 else 0) != 0)
        },
    ).normalized()

    fun save(value: IconAppearance): Unit = synchronized(lock) {
        val settings = value.normalized()
        // commit(false) may already update the process map. New store instances share this fence.
        fenced[appearance] = true
        check(appearance.edit().putString("theme_mode", settings.themeMode.persistedValue)
            .putInt("terminal_style", settings.style)
            .putInt("terminal_day", settings.lightPalette)
            .putInt("terminal_night", settings.darkPalette)
            .putInt("terminal_detail", settings.detail)
            .putInt("terminal_welcome", if (settings.syncWelcome) 1 else 0)
            .putInt("day_base", settings.design.dayBase).putInt("day_ink", settings.design.dayInk)
            .putInt("night_base", settings.design.nightBase).putInt("night_ink", settings.design.nightInk)
            .putInt("terminal_size", settings.design.scale).putInt("terminal_angle", settings.design.angle)
            .putInt("terminal_dots", if (settings.design.dots) 1 else 0)
            .putInt("icon_light_color", settings.iconLightColor)
            .putInt("icon_dark_color", settings.iconDarkColor)
            .putInt("icon_cat_color", settings.iconCatColor).commit()) { "Icon preferences could not be persisted" }
        check(read() == settings) { "图标偏好回读不一致，请重新保存" }
        fenced.remove(appearance)
    }

    // Persist the stable value, not the Android resource name that can change between builds.
    fun recordCurrent(entry: DaiyuIconCatalog.Entry) {
        check(launcher.edit().putString("res", entry.persistedName).commit()) { "Current icon could not be persisted" }
    }

    fun current(): DaiyuIconCatalog.Entry? = DaiyuIconCatalog.fromResourceName(launcher.getString("res", null))

    companion object {
        private val lock = Any()
        private val fenced = WeakHashMap<SharedPreferences, Boolean>()
    }
}
