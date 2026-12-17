package app.daiyu.android.appearance

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.os.Looper
import android.util.Log
import app.daiyu.android.R
import app.daiyu.android.domain.appearance.DaiyuIconCatalog
import app.daiyu.android.domain.appearance.IconNotificationPort
import app.daiyu.android.execution.UserExecutionService
import app.daiyu.android.voice.control.VoiceCallService

object DaiyuIconResources {
    fun drawableId(context: Context, entry: DaiyuIconCatalog.Entry): Int =
        context.resources.getIdentifier(entry.resourceName, "drawable", context.packageName)

    fun markId(context: Context, entry: DaiyuIconCatalog.Entry): Int {
        val name = entry.resourceName.replace("ic_daiyu_launcher_", "ic_terminal_mark_")
        return context.resources.getIdentifier(name, "drawable", context.packageName)
            .takeIf { it != 0 } ?: R.drawable.ic_terminal_mark
    }

    private fun smallIcon(entry: DaiyuIconCatalog.Entry): Int = when (entry.style) {
        1 -> R.drawable.ic_terminal_stat_1
        2 -> R.drawable.ic_terminal_stat_2
        else -> R.drawable.ic_terminal_stat_0
    }

    fun largeIcon(context: Context, entry: DaiyuIconCatalog.Entry?, onFailure: (Exception) -> Unit): Bitmap? {
        if (entry == null) return null
        return try {
            val id = drawableId(context, entry)
            check(id != 0) { "Missing ${entry.resourceName}" }
            val drawable = checkNotNull(context.getDrawable(id))
            if (drawable is BitmapDrawable) drawable.bitmap else {
                val bitmap = Bitmap.createBitmap(drawable.intrinsicWidth.coerceAtLeast(1), drawable.intrinsicHeight.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                drawable.setBounds(0, 0, bitmap.width, bitmap.height)
                drawable.draw(Canvas(bitmap))
                bitmap
            }
        } catch (error: Exception) { onFailure(error); null }
    }

    /** Use the applied launcher, not a pending preference that PackageManager may have rejected. */
    fun decorate(
        context: Context,
        builder: Notification.Builder,
        entry: DaiyuIconCatalog.Entry? = null,
        onFailure: (Exception) -> Unit = { Log.w("DaiyuIconResources", "Notification icon unavailable", it) },
    ): Notification.Builder {
        val current = entry ?: try {
            IconAppearanceStore(context).current()
        } catch (error: Exception) {
            onFailure(error)
            null
        } ?: DaiyuIconCatalog.defaultEntry
        val bitmap = largeIcon(context, current, onFailure)
            ?: if (current != DaiyuIconCatalog.defaultEntry) largeIcon(context, DaiyuIconCatalog.defaultEntry, onFailure) else null
        return builder.setSmallIcon(smallIcon(current)).setLargeIcon(bitmap)
    }

    /** Only update existing foreground notifications, retaining their actions, timestamps and channels. */
    internal fun refreshActive(context: Context, entry: DaiyuIconCatalog.Entry) {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (!manager.areNotificationsEnabled()) return
        var failure: Exception? = null
        fun record(error: Exception) {
            if (failure == null) failure = error else failure?.addSuppressed(error)
        }
        for (active in manager.activeNotifications) {
            if (active.packageName != context.packageName || active.tag != null) continue
            val channel = when (active.id) {
                UserExecutionService.NOTIFICATION_ID -> UserExecutionService.CHANNEL
                VoiceCallService.ID -> VoiceCallService.CHANNEL
                else -> continue
            }
            if (active.notification.channelId != channel) continue
            try {
                val builder = Notification.Builder.recoverBuilder(context, active.notification)
                val updated = decorate(context, builder, entry, ::record).setOnlyAlertOnce(true).build()
                manager.notify(active.id, updated)
            } catch (error: Exception) {
                // A failure in one channel must not prevent refreshing the other.
                record(error)
            }
        }
        failure?.let { throw it }
    }
}

/** Inline main-thread refresh; workers fail fast without posting or waiting on the main thread. */
class MainThreadIconNotifications(
    private val refreshActive: (DaiyuIconCatalog.Entry) -> Unit,
) : IconNotificationPort {
    override fun refresh(entry: DaiyuIconCatalog.Entry) {
        check(Looper.myLooper() == Looper.getMainLooper()) { "Icon notifications must refresh on the main thread" }
        refreshActive(entry)
    }
}
