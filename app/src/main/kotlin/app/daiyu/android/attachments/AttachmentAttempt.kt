package app.daiyu.android.attachments

import android.system.ErrnoException
import app.daiyu.android.diagnostics.RuntimeDiagnostics.AttachmentEntryReason as Reason
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException

/** One per attempt. No exception, source identifier, path, exact size or text escapes this boundary. */
internal class AttachmentAttempt {
    enum class Step {
        PICK, TREE_RESOLVE, TREE_GRANT, TREE_LIST, METADATA, OPEN_SOURCE, RESOLVE_PATH, LOCAL_GRANT,
        WORKSPACE, OPEN_STREAM, MEASURE, CHECK_ROOT, CREATE_FOLDER, CREATE_INDEX, SPACE, CREATE_PART,
        READ, WRITE, CHECK_LENGTH, SYNC, CLOSE_PART, FINGERPRINT, OPEN_FOLDER, VERIFY_FOLDER,
        NAME_CHECK, WRITE_INDEX, PUBLISH, CLOSE_FOLDER, CLOSE_SOURCE, FORMAT,
    }
    enum class Cause { CANCELLED, PERMISSION, NOT_FOUND, SPACE, DENIED, FILESYSTEM, IO, ARGUMENT, STATE, UNSUPPORTED, SYSTEM, OTHER }
    enum class Length { UNKNOWN, DESCRIPTOR, METADATA, SHORT, LONG }
    data class Failure(val step: Step, val cause: Cause, val length: Length, val errno: Int?) {
        val reason get() = when (cause) {
            Cause.PERMISSION -> Reason.NO_READ_GRANT
            Cause.NOT_FOUND -> Reason.SOURCE_UNAVAILABLE
            Cause.ARGUMENT -> Reason.COPY_REJECTED
            else -> Reason.COPY_FAILED
        }
    }
    var step = Step.PICK
    var length = Length.UNKNOWN
    fun failure(error: Exception): Failure {
        val cause = when (error) {
            is android.os.OperationCanceledException, is java.util.concurrent.CancellationException -> Cause.CANCELLED
            is SecurityException -> Cause.PERMISSION
            is WorkspaceImports.SpaceLow -> Cause.SPACE
            is FileNotFoundException, is java.nio.file.NoSuchFileException -> Cause.NOT_FOUND
            is AccessDeniedException -> Cause.DENIED
            is FileSystemException -> Cause.FILESYSTEM
            is IOException -> Cause.IO
            is IllegalArgumentException -> Cause.ARGUMENT
            is IllegalStateException -> Cause.STATE
            is UnsupportedOperationException -> Cause.UNSUPPORTED
            is ErrnoException -> Cause.SYSTEM
            else -> Cause.OTHER
        }
        val errno = generateSequence<Throwable>(error) { it.cause }.take(5).filterIsInstance<ErrnoException>().firstOrNull()?.errno
        return Failure(step, cause, length, errno)
    }
}
