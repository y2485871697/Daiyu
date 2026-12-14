package app.daiyu.android.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.FileProvider
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.UUID

internal enum class DownloadStage { RUNNING, PAUSED, VERIFYING, READY, ERROR }
internal data class ReleaseDownload(val release: ReleaseCheckResult.Available, val stage: DownloadStage,
    val bytes: Long = 0, val error: String? = null) {
    val progress get() = (bytes.toFloat() / requireNotNull(release.apk).size).coerceIn(0f, 1f)
}

/** UI actions are serialized on Main. The worker owns no Activity and can outlive the dialog. */
internal object ReleaseDownloads {
    private val workers = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val disk = Mutex()
    private val mutable = MutableStateFlow<ReleaseDownload?>(null)
    val state = mutable.asStateFlow()
    @Volatile private var attempt: ApkTransfer? = null
    private var target: File? = null

    fun start(context: Context, release: ReleaseCheckResult.Available) {
        val apk = release.apk ?: return
        if ((release.comparison ?: 0) <= 0) return
        val old = state.value
        if (old != null && (old.release != release || old.stage !in setOf(DownloadStage.ERROR, DownloadStage.PAUSED))) return
        val app = context.applicationContext
        val dir = File(app.cacheDir, "release-apk")
        val file = target ?: File(dir, "${UUID.randomUUID()}.apk").also { target = it }
        val transfer = ApkTransfer(apk)
        attempt = transfer
        val running = ReleaseDownload(release, DownloadStage.RUNNING, old?.bytes ?: 0L)
        mutable.value = running
        workers.launch {
            disk.withLock {
                try {
                    if (!dir.isDirectory && !dir.mkdirs()) throw UpdateProblem("无法创建下载目录")
                    if (old == null) dir.listFiles()?.filter { it != file && it.extension == "apk" }?.forEach { it.delete() }
                    if (dir.usableSpace < apk.size - file.length()) throw UpdateProblem("可用空间不足")
                    transfer.download(file) { count ->
                        mutable.update { if (it?.stage == DownloadStage.RUNNING && attempt === transfer) running.copy(bytes = count) else it }
                    }
                    withContext(Dispatchers.Main) {
                        if (attempt !== transfer) return@withContext
                        mutable.value = running.copy(stage = DownloadStage.VERIFYING, bytes = apk.size)
                    }
                    verifyReleaseBytes(file, apk)
                    verifyUpgrade(app, file, release.tag)
                    withContext(Dispatchers.Main) {
                        if (attempt === transfer) mutable.value = running.copy(stage = DownloadStage.READY, bytes = apk.size)
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    if (e is UpdateProblem) file.delete()
                    withContext(Dispatchers.Main) {
                        if (attempt === transfer) mutable.value = running.copy(stage = DownloadStage.ERROR, bytes = 0,
                            error = (e as? UpdateProblem)?.message ?: "下载中断，请检查网络和可用空间")
                    }
                }
            }
        }
    }

    fun pause() {
        val current = state.value ?: return
        if (current.stage != DownloadStage.RUNNING) return
        stopWorker()
        mutable.value = current.copy(stage = DownloadStage.PAUSED)
    }

    fun clear() {
        stopWorker()
        val old = target
        target = null
        mutable.value = null
        workers.launch { disk.withLock { old?.delete() } }
    }

    private fun stopWorker() {
        val previous = attempt
        attempt = null
        previous?.stop()
    }

    fun install(context: Context, release: ReleaseCheckResult.Available): Boolean {
        val downloaded = state.value ?: return false
        if (downloaded.stage != DownloadStage.READY || downloaded.release != release) return false
        val file = target ?: return false
        if (!file.isFile || file.length() != release.apk?.size) { clear(); return false }
        return try {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.delivery", file)
            context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
            true
        } catch (_: Exception) { false }
    }
}

@Suppress("DEPRECATION")
private fun verifyUpgrade(app: Context, file: File, tag: String) {
    val pm = app.packageManager
    val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
    val installed = pm.getPackageInfo(app.packageName, flags)
    val archive = pm.getPackageArchiveInfo(file.absolutePath, flags) ?: throw UpdateProblem("无法读取安装包")
    fun PackageInfo.code() = if (Build.VERSION.SDK_INT >= 28) longVersionCode else versionCode.toLong()
    fun PackageInfo.signers() = (if (Build.VERSION.SDK_INT >= 28) signingInfo?.apkContentsSigners else signatures)?.toSet().orEmpty()
    if (archive.packageName != app.packageName || archive.code() < installed.code() ||
        compareStableVersions(archive.versionName.orEmpty(), tag) != 0 ||
        compareStableVersions(installed.versionName.orEmpty(), tag) != 1) throw UpdateProblem("安装包与代鱼版本不匹配")
    val trusted = installed.signers()
    if (trusted.isEmpty() || archive.signers() != trusted) throw UpdateProblem("安装包签名与当前应用不一致")
}
