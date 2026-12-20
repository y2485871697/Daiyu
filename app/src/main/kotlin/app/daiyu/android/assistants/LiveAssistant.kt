package app.daiyu.android.assistants

import java.util.concurrent.atomic.AtomicLong

/** Refresh on the runner worker before advertising tools. Never change an in-flight request,
 * its assistant binding, or the identity stored alongside an existing reply. */
internal class LiveAssistant(
    initial: AssistantRunContext,
    private val store: AssistantStore,
    private val assets: AssistantAssets,
    private val voice: Boolean = false,
) {
    companion object {
        private val changes = AtomicLong()
        fun changed() { changes.incrementAndGet() }
    }

    @Volatile var current = initial
        private set
    private var observed = -1L

    fun prepare() {
        val version = changes.get()
        if (version == observed) return
        val snapshot = AssistantRunContext.capture(store, current.assistantId, assets)
        val next = if (voice) snapshot.forVoiceConversation() else snapshot
        current = next.retainCurrentPorts(current)
        observed = version
    }
}
