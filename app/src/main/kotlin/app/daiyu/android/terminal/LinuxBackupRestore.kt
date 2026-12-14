package app.daiyu.android.terminal

import android.content.Context
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import app.daiyu.android.terminal.install.PackagedProotHelperProvider
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption
import java.util.UUID

/** Offline restoration is separate from approval. No imported program, download or selection is executed. */
internal class LinuxBackupRestore(
    private val context: Context,
    private val moveDirectory: (File, File) -> Unit = { from, to ->
        Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE)
    },
    private val syncPublishedDirectory: (File) -> Unit = TerminalDurability::syncDirectory,
) {
    internal data class Candidate(val packageId: String, val installation: LinuxInstallation,
        val approval: FrozenLinuxApproval, val alreadyRestored: Boolean)

    internal class Stage(val directory: File, val identity: StructStat) {
        var rootIdentity: StructStat? = null
    }

    internal inner class Prepared internal constructor(private val stage: Stage?, private val destination: File,
        private val candidate: Candidate, private val mode: LinuxExecutionMode) : Closeable {
        private var used = false
        private var closed = false
        private var moveStarted = false

        /** Only a normally returned chat import (including a verified retry) can publish Linux. */
        @Synchronized
        fun <T> publishAfter(importChat: () -> T): Pair<T, Result<Candidate>> {
            check(!closed && !used) { "linux_restore_prepared_unavailable" }
            used = true
            val imported = importChat()
            // Keep the committed chat result even if Linux publication cannot be confirmed.
            val linux: Result<Candidate> = try {
                Result.success(publish())
            } catch (failure: Exception) {
                Result.failure(failure)
            }
            return imported to linux
        }

        private fun publish(): Candidate {
            check(!closed) { "linux_restore_prepared_unavailable" }
            synchronized(publicationGate) {
                if (stage != null) {
                    requireOwnedStage(stage)
                    requireOwnedDirectory(File(stage.directory, "rootfs"), stage.rootIdentity)
                    // ATOMIC_MOVE alone may replace an existing empty directory. Serialize the
                    // check and rename for restore writers in this app process; fail closed on unknown paths.
                    check(Files.notExists(destination.toPath(), NOFOLLOW_LINKS)) { "linux_restore_target_exists" }
                    moveStarted = true // Even a throwing move can leave its outcome uncertain.
                    moveDirectory(stage.directory, destination)
                }
                // A previous attempt may have renamed but failed to sync. Confirm on reuse too.
                syncPublishedDirectory(checkNotNull(destination.parentFile))
            }
            validate(candidate.installation)
            return candidate
        }

        @Synchronized
        override fun close() {
            if (closed) return
            closed = true
            // Never delete the destination, or clean a stage once a rename was attempted.
            if (stage != null && !moveStarted) removeStage(stage, mode)
        }
    }

    fun prepare(packageId: String, metadata: JSONObject, archive: File, progress: (Long) -> Unit): Prepared {
        require(packageId.matches(Regex("[a-f0-9]{64}")))
        val mode = LinuxExecutionMode.fromWire(metadata.getString("mode"))
        check(metadata.getString("abi") == LinuxRuntimePlatform.requireSupported(mode)) { "linux_restore_abi_mismatch" }
        val environmentId = "restore-" + packageId.take(32)
        val parent = synchronized(publicationGate) {
            val base = secureDirectory(File(context.filesDir.canonicalFile,
                if (mode == LinuxExecutionMode.CHROOT) "linux-chroot-installations" else "linux-installations"))
            secureDirectory(File(base, environmentId))
        }
        val destination = File(parent, packageId)
        fun installation(rootfs: File, generation: String): LinuxInstallation {
            val helpers = if (mode == LinuxExecutionMode.PROOT) PackagedProotHelperProvider(context).resolve() else null
            return LinuxInstallation(metadata.getString("distribution"), environmentId, generation, rootfs,
                helpers?.proot, helpers?.prootSha256.orEmpty(), helpers?.loader, helpers?.loaderSha256.orEmpty(),
                executionMode = mode)
        }
        if (!Files.notExists(destination.toPath(), NOFOLLOW_LINKS)) {
            require(!Files.isSymbolicLink(destination.toPath()) && destination.isDirectory)
            val record = File(destination, "restore.json")
            check(Files.isRegularFile(record.toPath(), NOFOLLOW_LINKS) && record.length() in 1..16384)
            val saved = JSONObject(record.readText(Charsets.UTF_8))
            check(saved.getString("package_id") == packageId && metadata.keys().asSequence().all { saved.getJSONObject("environment").get(it).toString() == metadata.get(it).toString() }) {
                "linux_restore_target_conflict"
            }
            val value = installation(File(destination, "rootfs"), saved.getString("approval_generation"))
            validate(value)
            return Prepared(null, destination, Candidate(packageId, value, FrozenLinuxApproval(value), true), mode)
        }
        // This component must also be legal under the chroot path policy for pre-publication
        // validation. It is private, distinct from a package ID, and never offered for approval.
        val directory = File(parent, "restore-stage-${UUID.randomUUID()}")
        Files.createDirectory(directory.toPath())
        val stage = Stage(directory, Os.lstat(directory.path))
        try {
            Os.chmod(directory.path, 448)
            val rootfs = File(directory, "rootfs")
            Files.createDirectory(rootfs.toPath())
            stage.rootIdentity = Os.lstat(rootfs.path)
            Os.chmod(rootfs.path, 448)
            LinuxBackupProcess(context).unpack(archive, rootfs, mode, metadata.getInt("host_uid"), metadata.getInt("host_gid"), progress)
            val shell = File(rootfs, "bin/sh").canonicalFile
            check(shell.toPath().startsWith(rootfs.canonicalFile.toPath()) && shell.isFile && shell.canRead()) { "linux_restore_shell_unavailable" }
            val generation = UUID.randomUUID().toString()
            val value = installation(File(destination, "rootfs"), generation)
            validate(value.copy(rootfs = rootfs))
            val record = JSONObject().put("package_id", packageId).put("environment", metadata)
                .put("approval_generation", generation)
            TerminalDurability.replace(File(directory, "restore.json"), record.toString().toByteArray(Charsets.UTF_8))
            TerminalDurability.syncDirectory(directory)
            return Prepared(stage, destination, Candidate(packageId, value, FrozenLinuxApproval(value), false), mode)
        } catch (failure: Throwable) {
            try { removeStage(stage, mode) } catch (cleanup: Throwable) {
                if (cleanup !== failure) failure.addSuppressed(cleanup)
            }
            throw failure
        }
    }

    private fun requireOwnedStage(stage: Stage) = requireOwnedDirectory(stage.directory, stage.identity)

    private fun requireOwnedDirectory(directory: File, identity: StructStat?) {
        check(identity != null) { "linux_restore_stage_changed" }
        check(directory.canonicalFile == directory) { "linux_restore_stage_changed" }
        val current = Os.lstat(directory.path)
        check(OsConstants.S_ISDIR(current.st_mode) && current.st_dev == identity.st_dev &&
            current.st_ino == identity.st_ino) { "linux_restore_stage_changed" }
    }

    private fun removeStage(stage: Stage, mode: LinuxExecutionMode) {
        requireOwnedStage(stage)
        val directory = stage.directory.toPath()
        val root = directory.resolve("rootfs")
        if (!Files.notExists(root, NOFOLLOW_LINKS)) {
            requireOwnedDirectory(root.toFile(), stage.rootIdentity)
            LinuxBackupProcess(context).remove(root.toFile(), mode)
            Files.delete(root)
        }
        Files.deleteIfExists(directory.resolve("restore.json"))
        Files.deleteIfExists(directory.resolve("restore.json.tmp"))
        Files.delete(directory) // Refuse to recurse over anything except the private rootfs.
    }

    suspend fun approve(candidate: Candidate): List<LinuxInstallation> {
        validate(candidate.installation)
        return catalog().approve(candidate.approval)
    }
    private fun catalog() = TrustedLinuxCatalog(File(context.filesDir.canonicalFile, "trusted-linux-catalog"),
        File(context.filesDir.canonicalFile, "linux-chroot-installations"))
    private fun validate(installation: LinuxInstallation) {
        LinuxEnvironmentStore(File(context.filesDir, "linux-restore-validation"),
            File(context.filesDir.canonicalFile, "linux-chroot-installations")).installationIdentity(installation)
    }
    private fun secureDirectory(directory: File): File {
        var current: File? = directory
        while (current != null) {
            require(!Files.isSymbolicLink(current.toPath())) { "linux_restore_symlink" }
            current = current.parentFile
        }
        if (!Files.exists(directory.toPath(), NOFOLLOW_LINKS)) {
            Files.createDirectory(directory.toPath()); Os.chmod(directory.path, 448)
            TerminalDurability.syncDirectory(checkNotNull(directory.parentFile))
        }
        require(directory.isDirectory && directory.canonicalFile == directory) { "linux_restore_unsafe_directory" }
        return directory
    }

    private companion object {
        val publicationGate = Any()
    }
}
