package app.daiyu.android.spacemanagement

import app.daiyu.android.attachments.AttachmentCopies
import app.daiyu.android.attachments.CopyStamp
import app.daiyu.android.terminal.TerminalApplicationState
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class StorageUsageTest {
    @Test fun initialScanWaitsForCatalogInsteadOfReturningPartialImmediately() = runTest {
        val state = MutableStateFlow<TerminalApplicationState>(TerminalApplicationState.Loading)
        val firstScan = async { awaitStorageCatalog(state) }
        yield()
        assertFalse(firstScan.isCompleted)
        state.value = TerminalApplicationState.Unavailable
        assertEquals(TerminalApplicationState.Unavailable, firstScan.await())
        assertEquals(firstScan.await(), awaitStorageCatalog(state))
    }

    @Test fun stuckCatalogDoesNotBlockLocalStorageScanIndefinitely() = runTest {
        val state = MutableStateFlow<TerminalApplicationState>(TerminalApplicationState.Loading)
        assertEquals(TerminalApplicationState.Loading, awaitStorageCatalog(state))
        assertEquals(5_000L, testScheduler.currentTime)
    }

    private fun privateCopies(base: File) = AttachmentCopies(base) { f, dir ->
        require(!Files.isSymbolicLink(f.toPath()) && (if (dir) f.isDirectory else f.isFile))
        val inode = (Files.getAttribute(f.toPath(), "unix:ino") as Number).toLong()
        CopyStamp(1L, inode, 0L, f.lastModified(), f.length(), if (dir) 0L else f.length())
    }

    private fun publish(base: File, name: String = java.util.UUID.randomUUID().toString()): File {
        val dir = File(base, "opened-attachments/$name").apply { check(mkdirs()) }
        File(dir, "content").writeText("abc")
        File(dir, "metadata.json").writeText("""{"name":"同名.txt","mime":"text/plain","size":3}""")
        return dir
    }

    @Test fun copySelectionIsByIdentityNotNameAndNeverExpandsAfterPreview() = runTest {
        val base = Files.createTempDirectory("attachment-selection").toFile()
        try {
            val one = publish(base)
            val two = publish(base)
            val staging = publish(base, ".${java.util.UUID.randomUUID()}")
            val store = privateCopies(base)
            val list = store.scan()
            assertEquals(2, list.size)
            val later = publish(base)
            val selected = list.single { it.id == one.name }
            val total = list.sumOf { it.bytes }
            val usage = UsageSnapshot(mapOf(Space.COPIES to mapOf("附件副本" to total)), null, false,
                null, emptyList(), copies = list)
            assertEquals(total, usage.available)
            assertEquals(total, usage.total)
            assertEquals(Space.COPIES, storagePart("files/opened-attachments/${one.name}/content").first)
            assertEquals(Space.WORK, storagePart("files/workspace/opened-attachments/x").first)
            assertTrue(store.remove(setOf(selected)))
            assertFalse(one.exists())
            assertTrue(listOf(two, later, staging).all { File(it, "content").readText() == "abc" })
            assertFalse(store.remove(setOf(selected)))
        } finally { base.deleteRecursively() }
    }

    @Test fun changedIncompleteOrRedirectedCopiesAreNotRemoved() = runTest {
        val base = Files.createTempDirectory("attachment-stale").toFile()
        try {
            val store = privateCopies(base)
            val good = publish(base)
            val changed = publish(base)
            val before = store.scan().toSet()
            File(changed, "content").writeText("changed")
            assertFalse(store.remove(before))
            assertTrue(File(good, "content").isFile)
            val bad = publish(base)
            File(bad, "metadata.json").writeText("not-json")
            val extra = publish(base)
            File(extra, "unrelated").writeText("keep")
            val outside = File(base, "original").apply { writeText("abc") }
            val redirected = File(publish(base), "content")
            check(redirected.delete())
            Files.createSymbolicLink(redirected.toPath(), outside.toPath())
            val only = store.scan().single()
            assertEquals(good.name, only.id)
            assertFalse(store.remove(setOf(only.copy(id = "../original"))))
            assertEquals("abc", outside.readText())
            assertTrue(File(extra, "unrelated").exists())
        } finally { base.deleteRecursively() }
    }

    @Test fun categoriesAreRootedAndDisjoint() {
        assertEquals(Space.LINUX to "临时目录", storagePart("files/linux-chroot-installations/debian/id/rootfs/tmp/test"))
        assertEquals(Space.LINUX to "软件包缓存", storagePart("files/linux-installations/id/rootfs/var/cache/apt/x"))
        assertEquals(Space.WORK to "安装包", storagePart("files/workspace/代鱼/安装包/app.apk"))
        assertEquals(Space.WORK, storagePart("files/workspace/cache/delivery-out/file").first)
        assertEquals(Space.CHAT, storagePart("databases/conversations.db-wal").first)
        assertEquals(Space.CACHE, storagePart("cache/delivery-out/id/app.apk").first)
        assertEquals(Space.TERMINAL, storagePart("files/terminal-jobs/x").first)
        assertEquals(Space.MEDIA, storagePart("files/media-message-images/a").first)
    }
    @Test fun sizesUseDecimalUnitsAndCountCacheOnce() {
        val snapshot = UsageSnapshot(mapOf(Space.LINUX to mapOf("临时目录" to 4_410_000_000L),
            Space.CACHE to mapOf("缓存" to 861_000_000L)), 861_000_000L, false, null, emptyList())
        assertEquals("5.27 GB", storageSize(snapshot.total))
        assertEquals("861 MB", storageSize(snapshot.system!!))
        assertEquals(0L, snapshot.suggestions.values.sum())
    }
    @Test fun sharedLinuxShowsUsageButNeverAddsBlockedCandidatesToCleanup() {
        val linux = app.daiyu.android.terminal.LinuxStorage(File("/rootfs"), emptyList(), 0, 700, 300, 1200,
            listOf("500", "200", "1", "2"), "占用待释放")
        val files = listOf(CacheEntry(File("/sample"), 0, 1, 50, 0, 50))
        val busy = UsageSnapshot(mapOf(Space.LINUX to mapOf("Debian" to linux.total)), null, false, linux, files)
        assertEquals(1200L, busy.total)
        assertEquals(500L, busy.suggestions.getValue(Reclaim.TEMP))
        assertEquals(200L, busy.suggestions.getValue(Reclaim.APT))
        assertFalse(busy.selectable(Reclaim.TEMP))
        assertFalse(busy.selectable(Reclaim.APT))
        assertTrue(busy.selectable(Reclaim.DELIVERY))
        assertEquals(50L, busy.available)
        assertEquals(750L, busy.copy(linux = linux.copy(blocked = null)).available)
        assertNotEquals(storageFailure("linux_environment_not_selected"), storageFailure("linux_runner_generation_unknown"))
    }

    @Test fun workspaceScanIsReadOnlyAndIgnoresSymlinkTargets() {
        val helper = checkNotNull(System.getProperty("daiyu.pty.helper"))
        val base = Files.createTempDirectory("storage-work").toFile()
        try {
            val root = File(base, "workspace").apply { mkdir() }
            val git = File(root, ".git/index").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(8192)) }
            val apk = File(root, "example.apk").apply { writeBytes(ByteArray(16384)) }
            val outside = File(base, "outside").apply { writeBytes(ByteArray(1048576)) }
            Files.createSymbolicLink(File(root, "redirect").toPath(), outside.toPath())
            val attrs = Files.readAttributes(root.toPath(), "unix:dev,ino")
            val args = listOf(helper, "--storage-workspace", root.path, attrs.getValue("dev").toString(), attrs.getValue("ino").toString())
            val process = ProcessBuilder(args).redirectErrorStream(true).start()
            val report = process.inputStream.bufferedReader().use { it.readText().trim() }
            assertEquals(report, 0, process.waitFor())
            val fields = report.split(' ')
            assertEquals("DSW1", fields.first())
            assertTrue(fields[1].toLong() >= git.length())
            assertTrue(fields[2].toLong() >= apk.length())
            assertTrue(fields[3].toLong() < outside.length())
            assertNotEquals(0, ProcessBuilder(args + "1").start().waitFor())
            assertEquals(16384L, apk.length())
        } finally { base.deleteRecursively() }
    }

    @Test fun nativePreviewSkipsFreshTreesAndRefusesChangedIdentity() {
        val helper = checkNotNull(System.getProperty("daiyu.pty.helper"))
        val root = Files.createTempDirectory("storage-test").toFile()
        try {
            val file = File(root, "tmp/daiyu-test.abc012/result").apply { parentFile!!.mkdirs(); writeText("keep") }
            val deb = File(root, "var/cache/apt/archives/test.deb").apply { parentFile!!.mkdirs(); writeText("keep") }
            val attrs = Files.readAttributes(root.toPath(), "unix:dev,ino")
            val cutoff = System.currentTimeMillis() / 1000 - 86401
            fun run(mask: Int, inode: String = attrs.getValue("ino").toString()): Pair<Int, String> {
                val process = ProcessBuilder(helper, "--storage-cache", root.path, attrs.getValue("dev").toString(), inode,
                    cutoff.toString(), mask.toString(), if (mask == 0) "0" else "4096", "0", "0", "0").redirectErrorStream(true).start()
                val text = process.inputStream.bufferedReader().use { it.readText().trim() }
                return process.waitFor() to text
            }
            val result = run(0)
            assertEquals(result.second, 0, result.first)
            assertEquals(listOf("0", "0", "0", "0"), result.second.split(' ').takeLast(4))
            assertNotEquals(0, run(1).first)
            assertNotEquals(0, run(0, "0").first)
            assertEquals("keep", file.readText())
            assertEquals("keep", deb.readText())
        } finally { root.deleteRecursively() }
    }
}
