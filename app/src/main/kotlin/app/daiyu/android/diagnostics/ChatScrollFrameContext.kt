package app.daiyu.android.diagnostics

import android.os.Build
import android.os.Trace

/** Fixed labels only. Observe stage/ownership transitions, never per-pixel scroll positions or reply text. */
internal data class ChatScrollFrameContext(val reply: Reply, val bounded: Boolean, val following: Boolean) {
    enum class Reply(val label: String) {
        NONE("none"), RECEIVING("receiving"), RUNNING("running"),
        PRESENTATION_PENDING("presentation-pending"), SETTLED("settled"),
    }

    val routeSuffix: String
        get() = "/chat-reply=${reply.label}/chat-tail=${if (bounded) "bounded" else "document"}" +
            "/chat-follow=${if (following) "following" else "detached"}"
}

internal fun chatSystemTraceEnabled(): Boolean = Build.VERSION.SDK_INT >= 29 && Trace.isEnabled()

/** System trace only: no per-pass log rows or automatic back-capture bookkeeping. */
internal inline fun <T> chatScrollTrace(name: String, block: () -> T): T {
    if (!chatSystemTraceEnabled()) return block()
    Trace.beginSection(name)
    return try { block() } finally { Trace.endSection() }
}
