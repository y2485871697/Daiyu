package app.daiyu.android.appearance

import android.content.Context
import android.content.Intent
import android.content.pm.LauncherApps
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.os.Process
import app.daiyu.android.domain.appearance.DaiyuIconCatalog
import app.daiyu.android.domain.appearance.DaiyuIconManifest

/** Pixel samples from this package only. They do not represent another app's rendered window. */
internal data class IconSurfaceSample(val label: String, val bitmap: Bitmap?, val result: String)

@Suppress("DEPRECATION")
internal fun iconSurfaceSnapshot(context: Context): List<IconSurfaceSample> {
    val pkg = context.packageName
    val pm = context.packageManager
    val current = IconAppearanceStore(context).current() ?: DaiyuIconCatalog.defaultEntry
    val namespace = "app.daiyu.android"
    fun render(drawable: Drawable): Bitmap {
        val out = Bitmap.createBitmap(120, 120, Bitmap.Config.ARGB_8888)
        val old = drawable.copyBounds()
        try {
            drawable.setBounds(0, 0, out.width, out.height)
            drawable.draw(Canvas(out))
        } finally { drawable.bounds = old }
        return out
    }
    val expected = render(checkNotNull(context.getDrawable(DaiyuIconResources.drawableId(context, current))))
    val base = runCatching { render(pm.getApplicationIcon(pkg)) }.getOrNull()
    fun read(label: String, load: () -> Pair<Boolean, Drawable>): IconSurfaceSample = try {
        val (matched, drawable) = load()
        val icon = render(drawable)
        IconSurfaceSample(label, icon, when {
            !matched -> "入口不符"
            icon.sameAs(expected) -> "图像一致"
            base != null && icon.sameAs(base) -> "应用默认图"
            else -> "图像有差异"
        })
    } catch (_: Exception) { IconSurfaceSample(label, null, "未能读取") }
    fun share(label: String, action: String, type: String) = read(label) {
        val intent = Intent(action).setType(type).addCategory(Intent.CATEGORY_DEFAULT).setPackage(pkg)
        val match = pm.queryIntentActivities(intent, 0).single()
        (match.activityInfo.name == DaiyuIconManifest.shareComponentName(namespace, current)) to match.loadIcon(pm)
    }
    return listOf(IconSurfaceSample("当前方案", expected, "已应用记录"),
        read("桌面入口") {
            val launcher = checkNotNull(context.getSystemService(LauncherApps::class.java))
            val item = launcher.getActivityList(pkg, Process.myUserHandle()).single()
            (item.componentName.className == current.componentName(namespace)) to checkNotNull(item.getIcon(0))
        },
        share("分享文字", Intent.ACTION_SEND, "text/plain"),
        share("分享图片", Intent.ACTION_SEND, "image/png"),
        share("多项分享", Intent.ACTION_SEND_MULTIPLE, "image/png"),
        IconSurfaceSample("应用默认图", base, "对照用"))
}
