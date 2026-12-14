package app.daiyu.android.terminal

import android.content.Context
import android.content.ContextWrapper
import android.system.Os
import android.test.InstrumentationTestCase
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

@Suppress("DEPRECATION")
class LinuxBackupRestoreTest : InstrumentationTestCase() {
    fun testOfflineRestorePublishesNewRootAndRequiresSeparateApprovalWithoutSelectingIt() = withRestoreFixture { fixture ->
        val (base, context, source) = fixture
        val selection = File(base, "user-terminal/linux-selection/selected-linux.json").apply {
            parentFile!!.mkdirs(); writeText("old selection unchanged")
        }
        val restorer = LinuxBackupRestore(context)
        val candidate = fixture.prepare(restorer).use { it.publishAfter {}.second.getOrThrow() }
        assertFalse(candidate.alreadyRestored)
        assertFalse(candidate.installation.rootfs.canonicalFile == source.canonicalFile)
        assertEquals("original environment", File(candidate.installation.rootfs, "sentinel").readText())
        val catalog = TrustedLinuxCatalog(File(base, "trusted-linux-catalog"), File(base, "linux-chroot-installations"))
        assertTrue(runBlocking { catalog.load() }.isEmpty())
        val repeated = fixture.prepare(restorer).use { it.publishAfter {}.second.getOrThrow() }
        assertTrue(repeated.alreadyRestored)
        assertEquals(candidate.installation, repeated.installation)
        runBlocking { restorer.approve(candidate) }

        val chatFailure = IOException("chat import failed on retry")
        val failedRetry = runCatching { fixture.prepare(restorer).use { it.publishAfter { throw chatFailure } } }
        assertSame(chatFailure, failedRetry.exceptionOrNull())
        assertEquals(listOf(candidate.installation), runBlocking { catalog.load() })
        assertEquals(listOf(fixture.destination), fixture.parent.listFiles()!!.toList())
        assertEquals("original environment", File(candidate.installation.rootfs, "sentinel").readText())
        assertEquals("old selection unchanged", selection.readText())
        assertEquals("original environment", File(source, "sentinel").readText())
    }

    fun testChatImportFailureDoesNotPublishAndCleansOnlyPrivateStage() = withRestoreFixture { fixture ->
        val chatFailure = IOException("chat commit not confirmed")
        val failed = runCatching {
            fixture.prepare().use { prepared ->
                prepared.publishAfter {
                    assertFalse(fixture.destination.exists())
                    assertTrue(File(fixture.onlyStage(), "rootfs/sentinel").isFile)
                    throw chatFailure
                }
            }
        }
        assertSame(chatFailure, failed.exceptionOrNull())
        assertTrue(chatFailure.suppressed.isEmpty())
        assertFalse(fixture.destination.exists())
        assertTrue(fixture.parent.listFiles()!!.isEmpty())
        assertEquals("original environment", File(fixture.source, "sentinel").readText())
    }

    fun testCloseFailureIsSuppressedOnChatFailureAndLeavesUnownedStageReplacement() = withRestoreFixture { fixture ->
        val chatFailure = IOException("chat import failed")
        val failed = runCatching {
            fixture.prepare().use { prepared ->
                prepared.publishAfter {
                    val stage = fixture.onlyStage()
                    Files.move(stage.toPath(), File(fixture.parent, "moved-aside").toPath())
                    check(stage.mkdir())
                    File(stage, "sentinel").writeText("not ours")
                    throw chatFailure
                }
            }
        }
        assertSame(chatFailure, failed.exceptionOrNull())
        assertEquals("linux_restore_stage_changed", chatFailure.suppressed.single().message)
        assertEquals("not ours", File(fixture.onlyStage(), "sentinel").readText())
        assertFalse(fixture.destination.exists())
    }

    fun testDestinationAppearingDuringChatImportIsNotReplaced() = withRestoreFixture { fixture ->
        val (chat, publication) = fixture.prepare().use { prepared ->
            prepared.publishAfter {
                check(fixture.destination.mkdir())
                "chat committed"
            }
        }
        assertEquals("chat committed", chat)
        assertEquals("linux_restore_target_exists", publication.exceptionOrNull()?.message)
        assertTrue(fixture.destination.listFiles()!!.isEmpty())
        assertEquals(listOf(fixture.destination), fixture.parent.listFiles()!!.toList())
    }

    fun testMoveFailureWithUnknownOutcomeDoesNotCleanEitherPath() = withRestoreFixture { fixture ->
        for (renameFirst in listOf(false, true)) {
            val attempt = fixture.copy(id = (if (renameFirst) "b" else "c").repeat(64))
            val moveFailure = IOException("move outcome unknown")
            val restorer = LinuxBackupRestore(attempt.context, moveDirectory = { from, to ->
                if (renameFirst) Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE)
                throw moveFailure
            })
            val (chat, publication) = attempt.prepare(restorer).use { it.publishAfter { "chat committed" } }
            assertEquals("chat committed", chat)
            assertSame(moveFailure, publication.exceptionOrNull())
            assertEquals(renameFirst, attempt.destination.exists())
            val retained = if (renameFirst) attempt.destination else attempt.onlyStage()
            assertEquals("original environment", File(retained, "rootfs/sentinel").readText())
        }
    }

    fun testDirectorySyncFailureKeepsPublishedRootAndRetryConfirmsDurability() = withRestoreFixture { fixture ->
        val syncFailure = IOException("directory sync failed")
        var syncCalls = 0
        val restorer = LinuxBackupRestore(fixture.context, syncPublishedDirectory = { directory ->
            assertEquals(fixture.parent, directory)
            if (++syncCalls == 1) throw syncFailure
            TerminalDurability.syncDirectory(directory)
        })
        val (chat, publication) = fixture.prepare(restorer).use { it.publishAfter { "chat committed" } }
        assertEquals("chat committed", chat)
        assertSame(syncFailure, publication.exceptionOrNull())
        val record = File(fixture.destination, "restore.json").readText()
        val candidate = fixture.prepare(restorer).use { it.publishAfter {}.second.getOrThrow() }
        assertEquals(2, syncCalls)
        assertTrue(candidate.alreadyRestored)
        assertEquals(JSONObject(record).getString("approval_generation"), candidate.installation.generation)
        assertEquals(record, File(fixture.destination, "restore.json").readText())
        assertEquals("original environment", File(candidate.installation.rootfs, "sentinel").readText())
    }

    private data class Fixture(val base: File, val context: Context, val source: File,
        val archive: File, val metadata: JSONObject, val id: String = "a".repeat(64)) {
        val parent get() = File(base, "linux-installations/restore-${id.take(32)}")
        val destination get() = File(parent, id)
        fun onlyStage(): File = parent.listFiles()!!.single { it.name.startsWith("restore-stage-") }
        fun prepare(restorer: LinuxBackupRestore = LinuxBackupRestore(context)): LinuxBackupRestore.Prepared =
            restorer.prepare(id, metadata, archive) {}
    }

    private fun withRestoreFixture(test: (Fixture) -> Unit) {
        val base = File(instrumentation.targetContext.cacheDir.canonicalFile, "restore-${UUID.randomUUID()}").apply { check(mkdir()) }
        val context = object : ContextWrapper(instrumentation.targetContext) { override fun getFilesDir() = base }
        val process = LinuxBackupProcess(context)
        try {
            val unsupported = LinuxRuntimePlatform.unavailableReason(LinuxExecutionMode.PROOT)
            if (unsupported != null) {
                assertTrue(runCatching { LinuxRuntimePlatform.requireSupported(LinuxExecutionMode.PROOT) }.isFailure)
                assertFalse(File(base, "linux-installations").exists())
                return
            }
            val source = File(base, "original").apply { check(mkdir()); Os.chmod(path, 448) }
            File(source, "bin").mkdir()
            File(source, "bin/sh").apply { writeText("not an executable guest; never run"); Os.chmod(path, 493) }
            File(source, "sentinel").writeText("original environment")
            val archive = File(base, "rootfs.gz")
            process.pack(source, LinuxExecutionMode.PROOT, archive) {}
            val metadata = JSONObject().put("distribution", "debian").put("mode", "proot")
                .put("abi", LinuxRuntimePlatform.requireSupported(LinuxExecutionMode.PROOT))
                .put("host_uid", android.os.Process.myUid()).put("host_gid", Os.getgid())
            test(Fixture(base, context, source, archive, metadata))
        } finally {
            // Clear only roots owned by this fixture, through the same no-follow host helper.
            File(base, "linux-installations").listFiles()?.forEach { environment ->
                environment.listFiles()?.forEach { generation ->
                    val root = File(generation, "rootfs")
                    if (root.isDirectory) process.remove(root, LinuxExecutionMode.PROOT)
                }
            }
            check(base.deleteRecursively())
        }
    }
}
