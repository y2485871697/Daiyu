package app.daiyu.android.spacemanagement

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.system.Os
import android.system.OsConstants
import java.io.File
import kotlinx.coroutines.*

internal data class CacheEntry(val file: File, val device: Long, val inode: Long, val bytes: Long, val changed: Long, val length: Long)
internal object StorageCaches {
    const val DAY = 86_400_000L
    val days = listOf(7, 14, 30, 90)
    private const val JOB = 0x44594341
    private val folder = Regex("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")
    private val thumbnail = Regex("[a-f0-9]{64}\\.cover")
    private fun children(dir: File): List<File> = if (dir.canonicalFile == dir && dir.isDirectory)
        dir.listFiles()?.asList().orEmpty() else emptyList()
    private fun entry(file: File, before: Long): CacheEntry? = runCatching {
        val stat = Os.lstat(file.path)
        if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_nlink != 1L || file.canonicalFile != file ||
            stat.st_mtime * 1000 >= before || stat.st_ctime * 1000 >= before) return null
        CacheEntry(file, stat.st_dev, stat.st_ino, stat.st_blocks * 512L, stat.st_ctime, stat.st_size)
    }.getOrNull()

    fun delivery(cache: File): List<CacheEntry> {
        val cutoff = System.currentTimeMillis() - DAY
        return children(File(cache.canonicalFile, "delivery-out")).filter { folder.matches(it.name) && it.lastModified() < cutoff }
            .flatMap { dir -> children(dir).mapNotNull { entry(it, cutoff) } }
    }
    fun removeDelivery(cache: File, preview: List<CacheEntry>): Boolean {
        val current = delivery(cache).toSet()
        if (preview.isEmpty() || !current.containsAll(preview)) return false
        return preview.all { item ->
            val file = item.file
            val removed = entry(file, System.currentTimeMillis() - DAY) == item && file.delete()
            if (removed) file.parentFile?.delete() // Only an empty, already expired staging directory.
            removed
        }
    }
    private fun scheduler(context: Context) = checkNotNull(context.getSystemService(JobScheduler::class.java))
    private fun settings(context: Context) = context.getSharedPreferences("thumbnail-retention", Context.MODE_PRIVATE)
    fun period(context: Context): Int = settings(context).getInt("days", 0).takeIf { it in days } ?: 0

    // Re-register after reboot on next app start, without adding boot permissions.
    fun restore(context: Context) {
        CoroutineScope(Dispatchers.IO).launch {
            runCatching { synchronized(this@StorageCaches) {
                val value = period(context)
                if (value > 0 && scheduler(context).getPendingJob(JOB) == null) schedule(context, value)
            } }
        }
    }
    @Synchronized fun schedule(context: Context, period: Int) {
        val service = scheduler(context)
        if (period == 0) service.cancel(JOB) else {
            require(period in days)
            val job = JobInfo.Builder(JOB, ComponentName(context, ThumbnailCleanupJob::class.java))
                .setExtras(android.os.PersistableBundle().apply { putInt("days", period) })
                .setPeriodic(DAY).setRequiresCharging(true).build()
            check(service.schedule(job) == JobScheduler.RESULT_SUCCESS)
        }
        settings(context).edit().putInt("days", period).apply()
    }
    suspend fun trim(cache: File, period: Int) {
        require(period in days)
        val cutoff = System.currentTimeMillis() - period * DAY
        for (dir in listOf("message-image-thumbnails-v1", "message-video-covers-v1")) {
            for (file in children(File(cache.canonicalFile, dir))) {
                currentCoroutineContext().ensureActive()
                if (thumbnail.matches(file.name) && entry(file, cutoff) != null) file.delete()
            }
        }
    }
}

class ThumbnailCleanupJob : JobService() {
    private var running: Job? = null
    override fun onStartJob(params: JobParameters): Boolean {
        running = CoroutineScope(Dispatchers.Main).launch {
            val retry = try {
                withContext(Dispatchers.IO) { val days = params.extras.getInt("days"); if (days > 0 && days == StorageCaches.period(applicationContext)) StorageCaches.trim(cacheDir, days) }
                false
            } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { true }
            jobFinished(params, retry)
        }
        return true
    }
    override fun onStopJob(params: JobParameters): Boolean { running?.cancel(); return false }
}
