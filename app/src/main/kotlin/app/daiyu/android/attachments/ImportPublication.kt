package app.daiyu.android.attachments

import android.system.ErrnoException
import android.system.OsConstants
import java.io.File
import java.io.IOException

/** Publish the completed private staging file once, without creating an Android app-data hard link. */
internal object ImportPublication {
    private val loaded by lazy {
        try { System.loadLibrary("daiyu_import"); true } catch (_: UnsatisfiedLinkError) { false }
    }
    private external fun moveExclusive(staged: ByteArray, directory: Int, name: ByteArray): Int

    /** Only a name collision allows the caller to select a new name. All other failures stop the import. */
    fun publish(staged: File, directory: Int, name: String): Boolean {
        if (!loaded) throw IOException("import_library_unavailable")
        val result = try { moveExclusive(staged.absolutePath.toByteArray(), directory, name.toByteArray()) }
        catch (error: UnsatisfiedLinkError) { throw IOException("import_library_unavailable", error) }
        return when (result) {
            0 -> true
            OsConstants.EEXIST -> false
            else -> throw ErrnoException("renameat2", result)
        }
    }
}
