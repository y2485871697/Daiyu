package app.daiyu.android.terminal

import java.io.File
import java.nio.file.Files

/** One conservative usage/export domain for all approved roots, including workspace stores. */
internal class LinuxRootfsBackupAccess internal constructor(
    private val files: File,
    directorySync: (File) -> Unit = TerminalDurability::syncDirectory,
    fileKey: (java.nio.file.Path) -> Any? = ::strictLinuxFileKey,
    internal val bootIdentity: () -> String? = ::linuxKernelBootIdentity,
) {
    private val directory = File(files, "linux-rootfs-access-v1").also { TerminalDurability.ensureDirectory(it, directorySync) }
    private val pins = LinuxRunnerGenerationPins(directory, fileKey = fileKey, bootIdentity = bootIdentity, directorySync = directorySync)
    private var exporting = false
    private var reservations = 0

    @Synchronized fun inspectAdmission() = pins.admitted(allowRetained = true) {
        check(!exporting) { "linux_rootfs_in_use" }
    }

    /** Advisory only. Actual cleanup always takes the exclusive backup lease again. */
    @Synchronized internal fun checkStorageIdle() = pins.admitted(requireEmpty = true) {
        check(!exporting && reservations == 0) { "linux_rootfs_in_use" }
        requireNoLegacyPins()
    }

    @Synchronized fun reserve(installation: LinuxInstallation, identities: List<String>): Reservation = pins.admitted(allowRetained = true) {
        check(!exporting) { "linux_rootfs_in_use" }
        reservations++
        Reservation(installation, identities.toList())
    }

    internal inner class Reservation(private val installation: LinuxInstallation, private val identities: List<String>) : AutoCloseable {
        private var closed = false
        private var claimed = false

        fun claimExecution(): AutoCloseable = synchronized(this@LinuxRootfsBackupAccess) {
            check(!closed && !claimed) { "linux_rootfs_reservation_closed" }
            val execution = acquire(installation, identities)
            claimed = true
            AutoCloseable { synchronized(this@LinuxRootfsBackupAccess) {
                if (!closed) {
                    execution.close()
                    closed = true
                    reservations--
                }
            } }
        }

        override fun close() = synchronized(this@LinuxRootfsBackupAccess) {
            if (!closed && !claimed) { closed = true; reservations-- }
        }
    }

    @Synchronized fun acquire(installation: LinuxInstallation, identities: List<String>, export: Boolean = false): AutoCloseable {
        val pin = pins.claim(LinuxGenerationRef(installation.environmentId, installation.generation), identities,
            requireEmpty = export, allowRetained = !export) {
            check(!exporting) { "linux_rootfs_in_use" }
            if (export) {
                check(reservations == 0) { "linux_rootfs_in_use" }
                requireNoLegacyPins()
                // A failed durable claim deliberately stays blocked until its owner can settle it.
                exporting = true
            }
        }
        return object : AutoCloseable {
            private var closed = false
            override fun close() = synchronized(this@LinuxRootfsBackupAccess) {
                if (!closed) {
                    pin.settleAfterTermination()
                    if (export) exporting = false
                    closed = true
                }
            }
        }
    }

    private fun requireNoLegacyPins() {
        fun children(directory: File, allowMissing: Boolean = false): List<File> {
            val path = directory.toPath()
            val before = try {
                Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes::class.java,
                    java.nio.file.LinkOption.NOFOLLOW_LINKS)
            } catch (failure: java.nio.file.NoSuchFileException) {
                if (allowMissing) return emptyList()
                throw failure
            }
            check(before.isDirectory && !before.isSymbolicLink && before.fileKey() != null) { "linux_rootfs_unknown" }
            val entries = checkNotNull(directory.listFiles()) { "linux_rootfs_unknown" }.toList()
            check(entries.size <= 4096) { "linux_rootfs_unknown" }
            val after = Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes::class.java,
                java.nio.file.LinkOption.NOFOLLOW_LINKS)
            check(after.isDirectory && !after.isSymbolicLink && after.fileKey() == before.fileKey()) { "linux_rootfs_unknown" }
            return entries
        }
        fun inspect(directory: File) {
            check(children(directory).none { it.name.startsWith(".runner-pin-") }) { "linux_rootfs_unknown" }
        }
        val terminal = File(files, "user-terminal")
        children(terminal)
        inspect(File(terminal, "linux-selection"))
        children(File(terminal, "workspace-generations"), allowMissing = true).forEach(::inspect)
    }

    companion object {
        private val instances = mutableMapOf<String, LinuxRootfsBackupAccess>()
        @Synchronized fun forFiles(files: File, bootIdentity: () -> String? = ::linuxKernelBootIdentity): LinuxRootfsBackupAccess {
            val canonical = files.canonicalFile
            return instances.getOrPut(canonical.path) { LinuxRootfsBackupAccess(canonical, bootIdentity = bootIdentity) }
        }
    }
}
