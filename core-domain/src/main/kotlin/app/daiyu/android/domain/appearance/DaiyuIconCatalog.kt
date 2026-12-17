package app.daiyu.android.domain.appearance

import java.util.Locale

/** Daiyu launcher color combinations and their Android resource names. */
object DaiyuIconCatalog {
    val swatches: List<Int> = listOf(
        0xFFF27A1A.toInt(), 0xFF7B61FF.toInt(), 0xFFF26D9A.toInt(), 0xFF3DDC84.toInt(),
        0xFFF5C542.toInt(), 0xFF2491FF.toInt(), 0xFFF6F7F9.toInt(), 0xFF1C1C1E.toInt(),
    )

    data class Entry(val background: Int, val cat: Int) {
        val style: Int get() = when (slot / 2) {
            in 0..17 -> slot / 12
            30 -> 1
            31 -> 2
            else -> 0
        }
        private val slot: Int get() = terminalSlots.indexOf(this)
        private val pair = String.format(Locale.ROOT, "%06x_%06x", background and 0xFFFFFF, cat and 0xFFFFFF)
        val resourceName: String = "ic_daiyu_launcher_$pair"
        // Stable preference value and component suffix; changing either would affect installed apps.
        val persistedName: String = "launcher_$pair"
        val componentSuffix: String = ".icon.L_${pair.uppercase(Locale.ROOT)}"
        fun componentName(packageName: String): String = packageName + componentSuffix
    }

    val entries: List<Entry> = swatches.flatMap { background -> swatches.map { Entry(background, it) } }
    // Keep the existing default-enabled launcher alias, independently of appearance preferences.
    val defaultEntry: Entry = entry(0xFFF6F7F9.toInt(), 0xFF2491FF.toInt())

    // Preserve every installed component name. Consecutive slots are light/dark pairs.
    private val terminalSlots = listOf(defaultEntry, entry(0xFF1C1C1E.toInt(), 0xFF2491FF.toInt())).let { first ->
        first + entries.filterNot { it in first }
    }

    fun terminal(style: Int, palette: Int, detail: Int, dark: Boolean): Entry {
        val row = if (style == 0 && detail in 1..2) 12 + detail * 6 else style.coerceIn(0, 2) * 6
        return terminalSlots[(row + palette.coerceIn(0, 5)) * 2 + if (dark) 1 else 0]
    }

    fun nearest(color: Int): Int {
        val rgb = color and 0xFFFFFF
        return swatches.minBy { swatch ->
            val other = swatch and 0xFFFFFF
            val dr = ((rgb shr 16) and 0xFF) - ((other shr 16) and 0xFF)
            val dg = ((rgb shr 8) and 0xFF) - ((other shr 8) and 0xFF)
            val db = (rgb and 0xFF) - (other and 0xFF)
            dr * dr + dg * dg + db * db
        }
    }

    fun entry(background: Int, cat: Int): Entry {
        val bg = nearest(background)
        val ink = nearest(cat)
        return entries.first { it.background == bg && it.cat == ink }
    }

    fun fromResourceName(name: String?): Entry? = entries.firstOrNull {
        it.resourceName == name || it.persistedName == name || "task17_${it.persistedName}" == name
    }
}

/** One source of truth for component declarations and resource generation; no hand-maintained mapping. */
object DaiyuIconManifest {
    fun shareComponentName(packageName: String, entry: DaiyuIconCatalog.Entry): String =
        packageName + entry.componentSuffix.replaceFirst(".icon.L_", ".icon.S_")

    /** Insert after both target activities; never rename the installed launcher aliases. */
    fun fragment(packageName: String, targetActivity: String = "$packageName.MainActivity"): String {
        require(packageName.matches(Regex("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)+")))
        require(targetActivity.matches(Regex("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)+")))
        fun alias(entry: DaiyuIconCatalog.Entry, name: String, target: String, filters: String) =
            """<activity-alias android:name="$name" android:targetActivity="$target" android:enabled="${entry == DaiyuIconCatalog.defaultEntry}" android:exported="true" android:icon="@drawable/${entry.resourceName}" android:roundIcon="@drawable/${entry.resourceName}">
$filters
</activity-alias>"""
        val launchers = DaiyuIconCatalog.entries.joinToString("\n") { entry ->
            alias(entry, entry.componentName(packageName), targetActivity, """    <intent-filter>
        <action android:name="android.intent.action.MAIN" />
        <category android:name="android.intent.category.LAUNCHER" />
    </intent-filter>""")
        }
        val shareFilters = listOf("SEND", "SEND_MULTIPLE").joinToString("\n") { action ->
            """    <intent-filter>
        <action android:name="android.intent.action.$action" />
        <category android:name="android.intent.category.DEFAULT" />
        <data android:mimeType="*/*" />
    </intent-filter>"""
        }
        val shares = DaiyuIconCatalog.entries.joinToString("\n") { entry ->
            alias(entry, shareComponentName(packageName, entry), "$packageName.attachments.OpenAttachmentActivity", shareFilters)
        }
        return "$launchers\n$shares"
    }
}
