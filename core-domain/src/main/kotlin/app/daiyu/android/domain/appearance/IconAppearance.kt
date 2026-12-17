package app.daiyu.android.domain.appearance

/** User preferences for Daiyu launcher icon colors and theme. */
data class IconAppearance(
    val themeMode: IconThemeMode = IconThemeMode.LIGHT,
    val iconLightColor: Int = DEFAULT_ICON_LIGHT,
    val iconDarkColor: Int = DEFAULT_ICON_DARK,
    val iconCatColor: Int = DEFAULT_ICON_CAT,
    val style: Int = 0,
    val lightPalette: Int = 0,
    val darkPalette: Int = 0,
    val detail: Int = 0,
    val syncWelcome: Boolean = true,
    val design: TerminalDesign = TerminalDesign.legacy(detail),
) {
    fun colors(dark: Boolean) = design.colors(dark, if (dark) darkPalette else lightPalette)

    fun withColors(dark: Boolean, base: Int, ink: Int): IconAppearance {
        val index = design.closest(dark, base, ink)
        val custom = if (TerminalDesign.preset(dark, index) == (base to ink)) design.withColors(dark)
            else design.withColors(dark, base, ink)
        return if (dark) copy(darkPalette = index, design = custom) else copy(lightPalette = index, design = custom)
    }

    fun withDesign(value: TerminalDesign) = copy(design = value, detail = value.systemDetail())

    fun needsDrawing(dark: Boolean) = design.hasColors(dark) ||
        design.copy(dayBase = 0, dayInk = 0, nightBase = 0, nightInk = 0) != TerminalDesign.legacy(if (style == 0) detail else 0)

    fun normalized(): IconAppearance = copy(
        design = design.normalized(),
        style = style.coerceIn(0, 2), lightPalette = lightPalette.coerceIn(0, 5),
        darkPalette = darkPalette.coerceIn(0, 5), detail = detail.coerceIn(0, 2),
        iconLightColor = iconLightColor or 0xFF000000.toInt(),
        iconDarkColor = iconDarkColor or 0xFF000000.toInt(),
        iconCatColor = iconCatColor or 0xFF000000.toInt(),
    )

    fun selectedIcon(systemNight: Boolean): DaiyuIconCatalog.Entry {
        val dark = when (themeMode) {
            IconThemeMode.LIGHT -> false
            IconThemeMode.DARK -> true
            IconThemeMode.SYSTEM -> systemNight
        }
        return previewIcon(dark)
    }

    fun previewIcon(dark: Boolean) = DaiyuIconCatalog.terminal(style, if (dark) darkPalette else lightPalette, detail, dark)

    companion object {
        const val DEFAULT_ICON_LIGHT: Int = 0xFFFFFFFF.toInt()
        const val DEFAULT_ICON_DARK: Int = 0xFF1C1C1E.toInt()
        const val DEFAULT_ICON_CAT: Int = 0xFF2491FF.toInt()
    }
}

enum class IconThemeMode(val persistedValue: String) {
    SYSTEM("system"), LIGHT("light"), DARK("dark");
    companion object {
        fun fromPersistedValue(value: String?): IconThemeMode =
            entries.firstOrNull { it.persistedValue == value } ?: LIGHT
    }
}
