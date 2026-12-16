package app.daiyu.android.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.FileProvider
import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.diagnostics.RuntimeDiagnostics.Code
import app.daiyu.android.virtualscreen.SCREEN_PACKAGE
import java.security.MessageDigest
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
    val bytes: Long = 0, val error: String? = null, val bytesPerSecond: Long = 0) {
    val progress get() = (bytes.toFloat() / requireNotNull(release.apk).size).coerceIn(0f, 1f)
}

/** UI actions are serialized on Main. The worker owns no Activity and can outlive the dialog. */
internal object ReleaseDownloads : ReleaseQueue(ReleaseRepo.APP)
internal object ScreenDownloads : ReleaseQueue(ReleaseRepo.SCREEN)

internal open class ReleaseQueue(private val repo: ReleaseRepo) {
    private val workers = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val disk = Mutex()
    private val mutable = MutableStateFlow<ReleaseDownload?>(null)
    val state = mutable.asStateFlow()
    @Volatile private var attempt: ApkTransfer? = null
    private var target: File? = null

    // At most one sample per quarter; never log URLs, paths, release notes or exceptions.
    private fun trace(code: Code, bytes: Long = state.value?.bytes ?: 0L) {
        RuntimeDiagnostics.event(if (repo == ReleaseRepo.APP) RuntimeDiagnostics.Stage.APP_APK_DOWNLOAD
            else RuntimeDiagnostics.Stage.SCREEN_APK_DOWNLOAD, code, size = bytes)
    }

    fun start(context: Context, release: ReleaseCheckResult.Available) {
        val apk = release.apk ?: return
        if (apk.repo != repo) return
        if (repo == ReleaseRepo.APP && (release.comparison ?: 0) <= 0) return
        if (repo == ReleaseRepo.SCREEN && (apk.sha256 == null || Build.VERSION.SDK_INT < 33)) return
        val old = state.value
        if (old != null && (old.release != release || old.stage !in setOf(DownloadStage.ERROR, DownloadStage.PAUSED))) return
        val app = context.applicationContext
        val dir = File(app.cacheDir, if (repo == ReleaseRepo.SCREEN) "release-apk/screen" else "release-apk")
        val file = target ?: File(dir, "${UUID.randomUUID()}.apk").also { target = it }
        val transfer = ApkTransfer(apk)
        attempt = transfer
        val running = ReleaseDownload(release, DownloadStage.RUNNING, old?.bytes ?: 0L)
        mutable.value = running
        trace(Code.APK_START)
        workers.launch {
            disk.withLock {
                try {
                    if (attempt !== transfer) return@withLock
                    if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw UpdateProblem("无法创建下载目录")
                    if (old == null) dir.listFiles()?.filter { it != file && it.extension == "apk" }?.forEach { it.delete() }
                    if (dir.usableSpace < apk.size - file.length()) throw UpdateProblem("可用空间不足")
                    var sample = -1L
                    var since = System.nanoTime()
                    var speed = 0L
                    var quarter = running.bytes * 4 / apk.size
                    transfer.download(file) { count ->
                        val next = count * 4 / apk.size
                        if (next > quarter && attempt === transfer) {
                            quarter = next
                            trace(Code.APK_PROGRESS, count)
                        }
                        if (repo == ReleaseRepo.SCREEN) {
                            val now = System.nanoTime()
                            if (sample < 0 || now - since >= 500_000_000L) {
                                if (sample >= 0) speed = (count - sample) * 1_000_000_000L / (now - since)
                                since = now
                                sample = count
                            }
                        }
                        mutable.update { if (it?.stage == DownloadStage.RUNNING && attempt === transfer)
                            running.copy(bytes = count, bytesPerSecond = speed) else it }
                    }
                    withContext(Dispatchers.Main) {
                        if (attempt !== transfer) return@withContext
                        trace(Code.APK_VERIFY, apk.size)
                        mutable.value = running.copy(stage = DownloadStage.VERIFYING, bytes = apk.size)
                    }
                    if (attempt !== transfer) return@withLock
                    verifyReleaseBytes(file, apk)
                    when (repo) {
                        ReleaseRepo.APP -> verifyUpgrade(app, file, release.tag)
                        ReleaseRepo.SCREEN -> verifyScreen(app, file, release.tag)
                    }
                    withContext(Dispatchers.Main) {
                        if (attempt !== transfer) return@withContext
                        mutable.value = running.copy(stage = DownloadStage.READY, bytes = apk.size)
                        trace(Code.APK_READY)
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    if (e is UpdateProblem) file.delete()
                    withContext(Dispatchers.Main) {
                        if (attempt !== transfer) return@withContext
                        trace(if (e is UpdateProblem) Code.APK_REJECTED else Code.APK_IO_ERROR)
                        mutable.value = running.copy(stage = DownloadStage.ERROR, bytes = 0,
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
        trace(Code.APK_PAUSE)
    }

    fun clear() {
        trace(Code.APK_CLEAR)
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

    @Suppress("DEPRECATION")
    fun install(context: Context, release: ReleaseCheckResult.Available): Boolean {
        val downloaded = state.value ?: return false
        if (downloaded.stage != DownloadStage.READY || downloaded.release != release) return false
        val file = target ?: return false
        if (!file.isFile || file.length() != release.apk?.size) { clear(); return false }
        return try {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.delivery", file)
            val intent = if (repo == ReleaseRepo.SCREEN) Intent(Intent.ACTION_INSTALL_PACKAGE, uri)
                else Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            context.startActivity(intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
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

// Pinned public certificate from android-virtual-screen/docs/DAIYU_RELEASE_CERT.pem.
private const val SCREEN_SIGNER = "11c1eb616fa5b26cfcc76840e202d23b7b632d591071412ef175f6481e56f948"

@Suppress("DEPRECATION")
private fun verifyScreen(app: Context, file: File, tag: String) {
    if (Build.VERSION.SDK_INT < 33) throw UpdateProblem("虚拟屏需要 Android 13 或更高版本")
    val pm = app.packageManager
    val info = pm.getPackageArchiveInfo(file.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES)
        ?: throw UpdateProblem("无法读取虚拟屏安装包")
    if (info.packageName != SCREEN_PACKAGE || info.versionName != tag.removePrefix("v"))
        throw UpdateProblem("虚拟屏安装包与发布版本不匹配")
    val signer = info.signingInfo?.apkContentsSigners?.singleOrNull()
        ?: throw UpdateProblem("无法验证虚拟屏签名")
    val fingerprint = MessageDigest.getInstance("SHA-256").digest(signer.toByteArray()).joinToString("") { "%02x".format(it) }
    if (fingerprint != SCREEN_SIGNER) throw UpdateProblem("虚拟屏安装包签名不匹配")
    val installed = try { pm.getPackageInfo(SCREEN_PACKAGE, 0) } catch (_: PackageManager.NameNotFoundException) { null }
    if (installed != null && installed.longVersionCode > info.longVersionCode) throw UpdateProblem("本机已安装更高版本的虚拟屏")
}
