package app.daiyu.android

import android.app.Instrumentation
import android.app.UiAutomation
import android.content.pm.ApplicationInfo
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.security.MessageDigest

/** One local fixture for a non-debuggable test pair. No component, path parameter,
 * screen access, shared storage, network listener or production entry point. */
internal object HandsetHistoryInput {
    private const val MAX = 16L * 1024 * 1024 * 1024

    @Synchronized
    fun stage(driver: Instrumentation, digest: String) {
        val base = driver.targetContext
        check(base.packageName == "app.daiyu.android.synthetic" &&
            driver.context.packageName == "${base.packageName}.test")
        check(base.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0)
        require(digest.matches(Regex("[0-9a-f]{64}")))
        val dir = File(base.dataDir.canonicalFile, "no_backup")
        check(dir == base.noBackupFilesDir.canonicalFile && dir.isDirectory)
        val target = File(dir, "private-$digest.zip")
        check(target.canonicalFile == target && !target.exists())
        val tmp = File.createTempFile("import-", ".part", dir)
        try {
            val sha = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(128 * 1024)
            var bytes = 0L
            // The input is only readable by the paired shell. Read a single fixed
            // test artifact, not a path or a command supplied by the caller.
            val automation = driver.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
            val fd = automation.executeShellCommand("cat /data/local/tmp/daiyu-fixed-$digest/history.zip")
            ParcelFileDescriptor.AutoCloseInputStream(fd).use { input ->
                FileOutputStream(tmp).use { out ->
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        bytes += count
                        check(bytes <= MAX)
                        sha.update(buffer, 0, count)
                        out.write(buffer, 0, count)
                    }
                    out.fd.sync()
                }
            }
            check(bytes > 0 && tmp.length() == bytes)
            check(sha.digest().joinToString("") { "%02x".format(it) } == digest)
            // Some physical devices deny link(2) even inside no_backup. Keep the
            // verified file in that same private directory. No REPLACE_EXISTING or
            // ATOMIC_MOVE: a target that appeared during the read must fail closed.
            Files.move(tmp.toPath(), target.toPath())
            android.util.Log.i("DyPrivate", "staged_bytes=$bytes")
        } finally {
            Files.deleteIfExists(tmp.toPath())
        }
    }
}
