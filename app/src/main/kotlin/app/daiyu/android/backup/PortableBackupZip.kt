package app.daiyu.android.backup

import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** A bounded metadata document and raw, content-addressed originals. No entry name is a path on disk. */
internal object PortableBackupZip {
    const val MAX_ORIGINAL = 96L * 1024 * 1024
    const val MAX_TOTAL = 512L * 1024 * 1024
    const val MAX_FILE = 640L * 1024 * 1024
    const val MAX_METADATA = 112L * 1024 * 1024
    private const val INDEX = "daiyu-data.json"
    private val marker = Regex("daiyu-v(8|9|10)-([0-9a-f]{64})")
    private val original = Regex("originals/([0-9a-f]{64})")

    fun recognizes(file: File): Boolean = try {
        file.length() <= MAX_FILE && ZipFile(file).use { it.getEntry(INDEX) != null }
    } catch (_: java.util.zip.ZipException) { false }

    fun write(file: File, version: Long, metadata: File, hash: String, originals: Map<String, File>) {
        require(version in 8L..10L && metadata.length() in 1..MAX_METADATA)
        ZipOutputStream(file.outputStream().buffered(65536)).use { zip ->
            fun entry(name: String, source: File?) {
                zip.putNextEntry(ZipEntry(name).apply { time = 0L })
                if (source != null) source.inputStream().use { it.copyTo(zip, 65536) }
                zip.closeEntry()
            }
            entry("daiyu-v$version-$hash", null)
            entry(INDEX, metadata)
            zip.setLevel(0)
            originals.toSortedMap().forEach { (key, source) -> entry("originals/$key", source) }
        }
        require(file.length() <= MAX_FILE) { "backup_file_limit" }
    }

    /** Read the central directory as well: a stream truncated after its last blob is not a valid backup. */
    fun read(file: File, metadata: File, allocate: () -> File, accept: (String, File) -> Unit): Pair<Long, String> {
        require(file.length() in 1..MAX_FILE) { "backup_file_limit" }
        return ZipFile(file).use { zip ->
            require(zip.size() in 2..50002) { "backup_archive_entries" }
            val names = HashSet<String>()
            var total = 0L
            var header: MatchResult? = null
            var digest: String? = null
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                require(names.add(entry.name) && !entry.isDirectory) { "backup_archive_entries" }
                val match = marker.matchEntire(entry.name)
                when {
                    match != null -> {
                        require(header == null && entry.size == 0L)
                        zip.getInputStream(entry).use { require(it.read() == -1) }
                        header = match
                    }
                    entry.name == INDEX -> digest = extract(zip, entry, metadata, MAX_METADATA)
                    else -> {
                        val hash = requireNotNull(original.matchEntire(entry.name)) { "backup_archive_entries" }.groupValues[1]
                        val target = allocate()
                        require(extract(zip, entry, target, minOf(MAX_ORIGINAL, MAX_TOTAL - total)) == hash) { "backup_archive_checksum" }
                        total += target.length()
                        accept(hash, target)
                    }
                }
            }
            val fields = requireNotNull(header).groupValues
            require(fields[2] == digest) { "backup_archive_checksum" }
            fields[1].toLong() to fields[2]
        }
    }

    private fun extract(zip: ZipFile, entry: ZipEntry, target: File, limit: Long): String {
        val sha = MessageDigest.getInstance("SHA-256")
        require(entry.size in 0..limit) { "backup_file_limit" }
        zip.getInputStream(entry).use { input ->
            target.outputStream().use { out ->
                require(copy(input, out, entry.size, sha) == entry.size) { "backup_archive_checksum" }
            }
        }
        return sha.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    fun copy(input: InputStream, output: OutputStream, limit: Long, digest: MessageDigest? = null): Long {
        val buffer = ByteArray(65536)
        var total = 0L
        while (true) {
            val size = input.read(buffer)
            if (size < 0) return total
            require(size > 0 && total + size <= limit) { "backup_file_limit" }
            digest?.update(buffer, 0, size)
            output.write(buffer, 0, size)
            total += size
        }
    }
}
