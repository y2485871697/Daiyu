package app.daiyu.android.domain.appearance

import org.junit.Assert.*
import org.junit.Test
import java.util.Locale

class DaiyuIconCatalogTest {
    @Test fun daiyuPaletteAnd64UniqueMappings() {
        assertEquals(listOf(0xFFF27A1A.toInt(), 0xFF7B61FF.toInt(), 0xFFF26D9A.toInt(), 0xFF3DDC84.toInt(),
            0xFFF5C542.toInt(), 0xFF2491FF.toInt(), 0xFFF6F7F9.toInt(), 0xFF1C1C1E.toInt()), DaiyuIconCatalog.swatches)
        val entries = DaiyuIconCatalog.entries
        assertEquals(64, entries.size)
        assertEquals(64, entries.map { it.resourceName }.toSet().size)
        assertEquals(64, entries.map { it.componentName("app.daiyu.android") }.toSet().size)
        entries.forEach { entry ->
            assertEquals(entry, DaiyuIconCatalog.entry(entry.background, entry.cat))
            assertEquals(entry, DaiyuIconCatalog.fromResourceName(entry.resourceName))
            assertEquals("ic_daiyu_${entry.persistedName}", entry.resourceName)
            assertEquals(entry, DaiyuIconCatalog.fromResourceName(entry.persistedName))
            assertEquals(entry, DaiyuIconCatalog.fromResourceName("task17_${entry.persistedName}"))
        }
        assertNull(DaiyuIconCatalog.fromResourceName("../../other"))
        assertNull(DaiyuIconCatalog.fromResourceName(null))
    }

    @Test fun defaultsAndNightSelectionKeepExistingColors() {
        val defaults = IconAppearance()
        assertEquals(IconThemeMode.LIGHT, defaults.themeMode)
        assertEquals(0xFFFFFFFF.toInt(), defaults.iconLightColor)
        assertEquals(0xFF1C1C1E.toInt(), defaults.iconDarkColor)
        assertEquals(0xFF2491FF.toInt(), defaults.iconCatColor)
        assertEquals("ic_daiyu_launcher_f6f7f9_2491ff", defaults.selectedIcon(false).resourceName)
        assertEquals(defaults.selectedIcon(false), defaults.selectedIcon(true))
        val system = defaults.copy(themeMode = IconThemeMode.SYSTEM)
        assertEquals("ic_daiyu_launcher_1c1c1e_2491ff", system.selectedIcon(true).resourceName)
        assertEquals(defaults.selectedIcon(false), system.selectedIcon(false))
        assertEquals(system.selectedIcon(true), defaults.copy(themeMode = IconThemeMode.DARK).selectedIcon(false))
        assertEquals(IconThemeMode.LIGHT, IconThemeMode.fromPersistedValue("unknown"))
        IconThemeMode.entries.forEach { assertEquals(it, IconThemeMode.fromPersistedValue(it.persistedValue)) }
        assertEquals(0xFF001122.toInt(), defaults.copy(iconCatColor = 0x00001122).normalized().iconCatColor)
    }

    @Test fun terminalVariantsHaveMatchingStatusStylesAndDistinctPairedIcons() {
        val choices = mutableSetOf<DaiyuIconCatalog.Entry>()
        for (style in 0..2) for (color in 0..5) for (night in listOf(false, true)) {
            for (detail in 0..(if (style == 0) 2 else 0)) {
                val icon = IconAppearance(IconThemeMode.SYSTEM, style = style, lightPalette = color,
                    darkPalette = color, detail = detail).selectedIcon(night)
                assertEquals(style, icon.style)
                assertTrue(choices.add(icon))
            }
        }
        assertEquals(60, choices.size)
    }

    @Test fun nearestIgnoresAlphaAndHasSourceOrderTieBreak() {
        assertEquals(0xFFF6F7F9.toInt(), DaiyuIconCatalog.nearest(0x00FFFFFF))
        // Check midpoint candidates against the source RGB distance and palette-order rule.
        val palette = DaiyuIconCatalog.swatches
        for (a in palette) for (b in palette) {
            val color = ((a and 0xFEFEFE) ushr 1) + ((b and 0xFEFEFE) ushr 1)
            val expected = palette.minBy { swatch ->
                val dr = ((color ushr 16) and 255) - ((swatch ushr 16) and 255)
                val dg = ((color ushr 8) and 255) - ((swatch ushr 8) and 255)
                val db = (color and 255) - (swatch and 255)
                dr * dr + dg * dg + db * db
            }
            assertEquals(expected, DaiyuIconCatalog.nearest(color))
        }
    }

    @Test fun manifestHas64PairsOneDefaultPerFamilyAndIsLocaleIndependent() {
        val original = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            val fragment = DaiyuIconManifest.fragment("app.daiyu.android")
            assertEquals(128, Regex("<activity-alias ").findAll(fragment).count())
            assertEquals(2, Regex("android:enabled=\"true\"").findAll(fragment).count())
            assertEquals(128, Regex("android:exported=\"true\"").findAll(fragment).count())
            assertEquals(64, Regex.fromLiteral("android.intent.action.SEND\"").findAll(fragment).count())
            assertEquals(64, Regex.fromLiteral("android.intent.action.SEND_MULTIPLE\"").findAll(fragment).count())
            assertFalse(fragment.contains("android.intent.action.VIEW"))
            DaiyuIconCatalog.entries.forEach {
                assertTrue(fragment.contains("android:name=\"${it.componentName("app.daiyu.android")}\""))
                val share = DaiyuIconManifest.shareComponentName("app.daiyu.android", it)
                assertTrue(fragment.contains("android:name=\"$share\" android:targetActivity=\"app.daiyu.android.attachments.OpenAttachmentActivity\""))
                assertTrue(fragment.contains("@drawable/${it.resourceName}"))
            }
            assertTrue(fragment.contains("app.daiyu.android.icon.L_F6F7F9_2491FF"))
        } finally { Locale.setDefault(original) }
    }

    @Test(expected = IllegalArgumentException::class)
    fun manifestRejectsXmlInjection() { DaiyuIconManifest.fragment("app.\"evil") }
}
