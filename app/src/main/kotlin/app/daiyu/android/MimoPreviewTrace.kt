package app.daiyu.android

import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.diagnostics.RuntimeDiagnostics.Code
import java.security.MessageDigest
import org.json.JSONObject

/** Scoped to one provider visit. Only categorical comparisons leave this object, never digests. */
internal class MimoPreviewTrace(
    private val emit: (Code, Long, Long) -> Unit = RuntimeDiagnostics::mimoPreview,
) {
    private class Started(val epoch: Long, val editor: ByteArray, val audio: ByteArray)
    private var last: Started? = null
    var current: Attempt? = null
        private set

    // Main thread. A cancelled request must never replace the last actually started clip.
    fun clicked(fromList: Boolean, editor: String) {
        current = null
        val epoch = RuntimeDiagnostics.currentEpoch()
        if (!RuntimeDiagnostics.enabled) return
        runCatching {
            val attempt = Attempt(RuntimeDiagnostics.nextMimoPreview(), epoch, digest(editor.toByteArray()))
            current = attempt
            attempt.mark(if (fromList) Code.MIMO_LIST else Code.MIMO_CARD)
        }
    }

    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)

    internal inner class Attempt(private val id: Long, private val epoch: Long, private val editor: ByteArray) {
        @Volatile private var audio: ByteArray? = null
        private fun active() = RuntimeDiagnostics.enabled && epoch == RuntimeDiagnostics.currentEpoch()
        fun mark(code: Code) {
            if (active()) runCatching { emit(code, id, epoch) }
        }

        fun beforeSpeak(sample: String, live: String) {
            if (!active()) return
            runCatching {
                mark(when {
                    !editor.contentEquals(digest(live.toByteArray())) -> Code.MIMO_EDIT_DURING_PREPARE
                    sample != live -> Code.MIMO_HOST_STALE
                    else -> Code.MIMO_HOST_MATCH
                })
            }
        }

        // IO only. Check the serialized assistant message without parsing/copying the reference recording.
        fun sending(text: String, body: String) {
            if (!active()) return
            runCatching {
                val message = JSONObject().put("role", "assistant").put("content", text).toString()
                mark(when {
                    !body.contains(message) -> Code.MIMO_MESSAGE_UNVERIFIED
                    !editor.contentEquals(digest(text.toByteArray())) -> Code.MIMO_HTTP_STALE
                    else -> Code.MIMO_HTTP_MATCH
                })
            }
        }

        fun decoded(bytes: ByteArray) {
            if (active()) runCatching { audio = digest(bytes) }
        }

        fun started() {
            if (!active()) return
            if (current !== this) { mark(Code.MIMO_LATE_START); return }
            val clip = audio ?: run { mark(Code.MIMO_AUDIO_UNVERIFIED); return }
            val previous = last?.takeIf { it.epoch == epoch }
            last = Started(epoch, editor, clip)
            mark(when {
                previous == null -> Code.MIMO_FIRST_START
                previous.editor.contentEquals(editor) -> Code.MIMO_SAME_EDITOR
                previous.audio.contentEquals(clip) -> Code.MIMO_CHANGED_REPEAT_AUDIO
                else -> Code.MIMO_CHANGED_NEW_AUDIO
            })
        }
    }
}
