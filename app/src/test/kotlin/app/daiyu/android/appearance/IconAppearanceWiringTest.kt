package app.daiyu.android.appearance

import app.daiyu.android.domain.appearance.DaiyuIconCatalog
import app.daiyu.android.domain.appearance.DaiyuIconManifest
import java.io.File
import java.security.MessageDigest
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test
import org.w3c.dom.Element

/** 只读检查清单和图标目录的配置。 */
class IconAppearanceWiringTest {
    private val root: File = generateSequence(File(System.getProperty("user.dir")).canonicalFile) { it.parentFile }
        .first { File(it, "app/src/main/AndroidManifest.xml").isFile }
    private val android = "http://schemas.android.com/apk/res/android"
    private fun Element.attr(name: String): String = getAttributeNS(android, name)
    private fun Element.elements(tag: String): List<Element> = getElementsByTagName(tag).let { nodes ->
        (0 until nodes.length).map { nodes.item(it) as Element }
    }
    private fun readXml(path: String): Element {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }
        return factory.newDocumentBuilder().parse(File(root, path)).documentElement
    }

    private fun application(): Element = readXml("app/src/main/AndroidManifest.xml").elements("application").single()

    @Test fun productionManifestHasOneLauncherAndOneShareAliasPerIcon() {
        val app = application()
        val aliases = app.elements("activity-alias")
        val pkg = "app.daiyu.android"
        val launchers = DaiyuIconCatalog.entries.associateBy { it.componentName(pkg) }
        val shares = DaiyuIconCatalog.entries.associateBy { DaiyuIconManifest.shareComponentName(pkg, it) }
        assertEquals(128, aliases.size)
        assertEquals(launchers.keys + shares.keys, aliases.map { it.attr("name") }.toSet())
        assertEquals(setOf("$pkg.icon.L_F6F7F9_2491FF", "$pkg.icon.S_F6F7F9_2491FF"),
            aliases.filter { it.attr("enabled") == "true" }.map { it.attr("name") }.toSet())
        val shareActions = setOf("android.intent.action.SEND", "android.intent.action.SEND_MULTIPLE")
        assertTrue(app.elements("activity").none { activity ->
            activity.elements("action").any { it.attr("name") in shareActions }
        })
        aliases.forEach { alias ->
            val name = alias.attr("name")
            val share = name in shares
            val entry = shares[name] ?: launchers.getValue(name)
            assertEquals(if (share) "$pkg.attachments.OpenAttachmentActivity" else "$pkg.MainActivity",
                alias.attr("targetActivity"))
            assertEquals("true", alias.attr("exported"))
            assertEquals((entry == DaiyuIconCatalog.defaultEntry).toString(), alias.attr("enabled"))
            assertEquals("@drawable/${entry.resourceName}", alias.attr("icon"))
            assertEquals(alias.attr("icon"), alias.attr("roundIcon"))
            val filters = alias.elements("intent-filter")
            val actions = if (share) shareActions else setOf("android.intent.action.MAIN")
            assertEquals(actions.size, filters.size)
            assertEquals(actions, filters.map { it.elements("action").single().attr("name") }.toSet())
            filters.forEach { filter ->
                assertTrue(filter.attr("icon").isEmpty())
                assertEquals(if (share) "android.intent.category.DEFAULT" else "android.intent.category.LAUNCHER",
                    filter.elements("category").single().attr("name"))
                if (share) {
                    val data = filter.elements("data").single()
                    assertEquals("*/*", data.attr("mimeType"))
                    assertTrue(data.attr("scheme").isEmpty())
                } else assertTrue(filter.elements("data").isEmpty())
            }
        }
    }

    @Test fun systemSurfacesUseWhiteAdaptiveDaiyuIconsIndependentlyOfLauncherAliases() {
        val app = application()
        assertEquals("@mipmap/ic_daiyu", app.attr("icon"))
        assertEquals("@mipmap/ic_daiyu_round", app.attr("roundIcon"))
        val res = "app/src/main/res"
        val variants = listOf("ic_daiyu", "ic_daiyu_round")
        for (name in variants) {
            val icon = readXml("$res/mipmap-anydpi-v26/$name.xml")
            assertEquals("adaptive-icon", icon.tagName)
            assertEquals("@drawable/ic_daiyu_background", icon.elements("background").single().attr("drawable"))
            assertEquals("@drawable/ic_daiyu_foreground", icon.elements("foreground").single().attr("drawable"))
        }
        val background = readXml("$res/drawable/ic_daiyu_background.xml")
        assertEquals("#FFFFFF", background.elements("solid").single().attr("color"))
        for (density in listOf("mdpi", "hdpi", "xhdpi", "xxhdpi", "xxxhdpi")) {
            val layers = variants.map { "mipmap-$density/$it.png" } + "drawable-$density/ic_daiyu_foreground.png"
            for (path in layers) {
                assertTrue(path, File(root, "$res/$path").isFile)
            }
        }
    }

    @Test fun targetRemainsEnabledAndDocumentsUseDedicatedReceiverWithoutDuplicateLauncher() {
        val app = application()
        val target = app.elements("activity").single { it.attr("name") in listOf(".MainActivity", "app.daiyu.android.MainActivity") }
        assertNotEquals("false", target.attr("enabled"))
        assertEquals("true", target.attr("exported"))
        assertEquals("singleTop", target.attr("launchMode"))
        assertTrue(app.elements("activity").none { activity ->
            activity.elements("category").any { it.attr("name") == "android.intent.category.LAUNCHER" }
        })
        assertTrue(target.elements("intent-filter").isEmpty())
        val receiver = app.elements("activity").single {
            it.attr("name") in listOf(".attachments.OpenAttachmentActivity",
                "app.daiyu.android.attachments.OpenAttachmentActivity")
        }
        assertNotEquals("false", receiver.attr("enabled"))
        assertEquals("true", receiver.attr("exported"))
        assertTrue(receiver.attr("icon").isEmpty())
        assertTrue(receiver.attr("roundIcon").isEmpty())
        val filters = receiver.elements("intent-filter")
        assertEquals(2, filters.size)
        assertTrue(filters.all { it.attr("icon").isEmpty() })
        assertEquals(
            setOf(
                Triple(setOf("android.intent.action.VIEW"), "content", "*/*"),
                Triple(setOf("android.intent.action.VIEW"), "content", ""),
            ),
            filters.map { filter ->
                assertEquals(listOf("android.intent.category.DEFAULT"),
                    filter.elements("category").map { it.attr("name") })
                val data = filter.elements("data").single()
                Triple(filter.elements("action").map { it.attr("name") }.toSet(),
                    data.attr("scheme"), data.attr("mimeType"))
            }.toSet(),
        )
        assertEquals("false", app.attr("allowBackup"))
        assertEquals("false", app.attr("usesCleartextTraffic"))
    }

    @Test fun terminalArtHasUniqueLauncherAndTransparentVariantsAndStatusVectors() {
        val resources = File(root, "app/src/main/res")
        for (prefix in listOf("ic_daiyu_launcher_", "ic_terminal_mark_")) {
            val hashes = DaiyuIconCatalog.entries.map { entry ->
                val name = entry.resourceName.replace("ic_daiyu_launcher_", prefix)
                val image = checkNotNull(javax.imageio.ImageIO.read(File(resources, "drawable-nodpi/$name.png")))
                assertEquals(image.width, image.height)
                assertEquals(0, image.getRGB(0, 0) ushr 24)
                assertTrue(image.width >= 256)
                MessageDigest.getInstance("SHA-256").digest(File(resources, "drawable-nodpi/$name.png").readBytes()).toList()
            }
            assertEquals(64, hashes.toSet().size)
        }
        (0..2).forEach { style ->
            assertEquals("vector", readXml("app/src/main/res/drawable/ic_terminal_stat_$style.xml").tagName)
        }
    }
}
