package app.daiyu.android.domain.haptics

/**
 * Serialized policy. The Android adapter calls it on the main thread; tests need no Android clock.
 * Owners are capabilities: a disposed token can never affect its replacement or another screen.
 */
class HapticEngine(private val clock: HapticClock) {
    class Owner internal constructor()
    private data class Host(
        val conversation: String,
        val port: HapticPort,
        var resumed: Boolean,
        var visible: Boolean,
        var enabled: Boolean,
        var pacedOutput: Boolean = false,
    )
    private data class Pending(val owner: Owner, val reasoning: Boolean, val background: Boolean, val toolId: String? = null)
    private val hosts = linkedMapOf<Owner, Host>()
    private val tools = LinkedHashSet<String>()
    private val pending = ArrayDeque<Pending>()
    private var currentConversation: String? = null
    private var lastTick = 0L
    private var lastSelection = 0L
    private var nextTick: Long? = null
    // Ports may be shared by rebound hosts; only the host that last played owns cancellation.
    private var activeHost: Host? = null
    var settings = HapticSettings()
        private set
    var foreground = true
        private set
    var lastDelivery: HapticDelivery? = null
        private set

    fun attach(conversation: String, port: HapticPort, resumed: Boolean = false,
               visible: Boolean = true, enabled: Boolean = true): Owner {
        require(conversation.isNotBlank())
        val owner = Owner()
        hosts[owner] = Host(conversation, port, resumed, visible, enabled)
        if (resumed && enabled) claim(conversation)
        return owner
    }

    fun lifecycle(owner: Owner, resumed: Boolean, visible: Boolean, enabled: Boolean = true) {
        val host = hosts[owner] ?: return
        host.resumed = resumed
        host.visible = visible
        host.enabled = enabled
        if (!enabled && activeHost === host) cancelActive()
        if (resumed && enabled) claim(host.conversation)
        prune()
    }

    fun pacedOutput(owner: Owner, enabled: Boolean) {
        val host = hosts[owner] ?: return
        if (host.pacedOutput == enabled) return
        host.pacedOutput = enabled
        if (enabled) {
            pending.removeAll { it.owner === owner && it.background && it.toolId == null }
            if (pending.isEmpty()) nextTick = null
        }
    }

    fun detach(owner: Owner) {
        val host = hosts.remove(owner) ?: return
        pending.removeAll { it.owner === owner }
        if (activeHost === host) cancelActive()
        if (pending.isEmpty()) nextTick = null
    }

    private fun claim(conversation: String) {
        if (currentConversation != conversation) {
            pending.clear()
            nextTick = null
            cancelActive()
            currentConversation = conversation
        }
    }

    fun updateSettings(value: HapticSettings) {
        val previous = settings
        settings = value
        if ((previous.touch && !value.touch) || (previous.generationOn && !value.generationOn) ||
            (!foreground && previous.backgroundOn && !value.backgroundOn) ||
            (!foreground && previous.backgroundReasoningOn && !value.backgroundReasoningOn)) cancelActive()
        prune()
    }

    fun setForeground(value: Boolean) {
        foreground = value
        if (!value) cancelActive()
        prune()
    }

    private fun allowed(host: Host, reasoning: Boolean): Boolean = host.enabled &&
        host.conversation == currentConversation && settings.generationOn &&
        (foreground || if (reasoning) settings.backgroundReasoningOn else settings.backgroundOn)

    private fun visible(host: Host) = foreground && host.resumed && host.visible && host.enabled
    private fun backgroundVisible(conversation: String) = hosts.values.any {
        it.conversation == conversation && visible(it)
    }

    fun touch(owner: Owner, kind: HapticKind): HapticDelivery? {
        val host = hosts[owner] ?: return null
        if (!foreground || !host.resumed || !host.enabled || !settings.touch ||
            host.conversation != currentConversation) return null
        return play(host, HapticRequest(kind, settings.intensity))
    }

    fun agentAction(owner: Owner, action: HapticAgentAction): HapticDelivery? {
        val host = hosts[owner] ?: return null
        if (!foreground || !host.resumed || !host.enabled || !settings.touch ||
            host.conversation != currentConversation) return null
        return play(host, HapticRequest(HapticKind.CLICK, settings.intensity, agentAction = action))
    }

    /** Preview bypasses only the app switch, never foreground, lifecycle or system settings. */
    fun preview(owner: Owner, intensity: HapticIntensity): HapticDelivery? {
        val host = hosts[owner] ?: return null
        if (!foreground || !host.resumed || !host.enabled || host.conversation != currentConversation) return null
        return play(host, HapticRequest(HapticKind.CLICK, intensity, preview = true))
    }

    fun selectionStart(owner: Owner): HapticDelivery? {
        val now = clock.nowMillis()
        if (now - lastSelection < 80L) return null
        lastSelection = now
        return touch(owner, HapticKind.LONG_PRESS)
    }

    enum class TickSkip { NO_OWNER, NOT_VISIBLE, NOT_ALLOWED, THROTTLED, NOT_PACED, FOREGROUND }
    fun visibleAdvance(owner: Owner, skipped: ((TickSkip) -> Unit)? = null): HapticDelivery? {
        val host = hosts[owner] ?: run { skipped?.invoke(TickSkip.NO_OWNER); return null }
        if (!visible(host)) { skipped?.invoke(TickSkip.NOT_VISIBLE); return null }
        if (!allowed(host, false)) { skipped?.invoke(TickSkip.NOT_ALLOWED); return null }
        return cursorTick(host, skipped)
    }

    /** Call once per newly arrived grapheme batch, not once per UI rebind. */
    fun backgroundOutput(owner: Owner, graphemes: Int, reasoning: Boolean = false) =
        backgroundOutput(owner, reasoning) { graphemes }

    /** Visible output has its own reveal clock; do not scan network text that cannot emit a tick. */
    fun backgroundOutput(owner: Owner, reasoning: Boolean = false, graphemes: () -> Int) {
        val host = hosts[owner] ?: return
        if (host.pacedOutput || !allowed(host, reasoning) || backgroundVisible(host.conversation)) return
        // The foreground chat (including its history viewport) returned above. A hidden
        // chat on another page still uses the bounded event queue, including reasoning.
        val count = graphemes()
        if (count <= 0) return
        val room = FALLBACK_TEXT_ROOM - pending.count { it.background }
        repeat(count.coerceAtMost(room.coerceAtLeast(0))) {
            pending.addLast(Pending(owner, reasoning, true))
        }
        schedule(background = true)
    }

    /** Network tool events can vibrate only when the chat is not presenting output. */
    fun backgroundToolAppeared(owner: Owner, id: String) {
        val host = hosts[owner] ?: return
        if (backgroundVisible(host.conversation) || !allowed(host, false) || id.isBlank() ||
            pending.any { it.owner === owner && it.toolId == id }) return
        if (host.pacedOutput) {
            // No visible card in this mode. Use the same one-shot rule as first draw:
            // a tool arriving during another tick belongs to that tick, not a later burst.
            toolTick(host, id)
            return
        }
        pending.addLast(Pending(owner, false, true, toolId = id))
        schedule(background = false)
    }

    /** A foreground card either shares a nearby tick or plays on its first visible draw. */
    fun toolCardDrawn(owner: Owner, id: String): HapticDelivery? {
        val host = hosts[owner] ?: return null
        if (!visible(host) || !allowed(host, false)) return null
        return toolTick(host, id)
    }

    private fun toolTick(host: Host, id: String): HapticDelivery? =
        if (claimTool(host, id)) cursorTick(host) else null

    /** Uses the retained reveal cursor instead of queuing network arrivals. */
    fun pacedAdvance(owner: Owner, reasoning: Boolean, skipped: ((TickSkip) -> Unit)? = null): HapticDelivery? {
        val host = hosts[owner] ?: run { skipped?.invoke(TickSkip.NO_OWNER); return null }
        if (!host.pacedOutput) { skipped?.invoke(TickSkip.NOT_PACED); return null }
        if (foreground && host.visible && host.resumed) { skipped?.invoke(TickSkip.FOREGROUND); return null }
        if (!allowed(host, reasoning)) { skipped?.invoke(TickSkip.NOT_ALLOWED); return null }
        return cursorTick(host, skipped)
    }

    private fun cursorTick(host: Host, skipped: ((TickSkip) -> Unit)? = null): HapticDelivery? {
        val now = clock.nowMillis()
        if (now - lastTick < TICK_INTERVAL_MS) { skipped?.invoke(TickSkip.THROTTLED); return null }
        lastTick = now
        return generation(host)
    }

    /** Completion markers may wait for the next slot on the shared generation clock. */
    fun toolAppeared(owner: Owner, id: String) {
        val host = hosts[owner] ?: return
        if (!allowed(host, false) || !claimTool(host, id)) return
        pending.addLast(Pending(owner, false, false))
        schedule(background = false)
    }

    private fun claimTool(host: Host, id: String): Boolean {
        if (id.isBlank()) return false
        val key = "${host.conversation.length}:${host.conversation}:$id"
        if (!tools.add(key)) return false
        while (tools.size > 256) tools.remove(tools.first())
        return true
    }

    fun reasoningCompleted(owner: Owner, id: String) {
        if (id.isNotBlank()) toolAppeared(owner, "$id-completed")
    }

    private fun schedule(background: Boolean) {
        if (pending.isEmpty() || nextTick != null) return
        val now = clock.nowMillis()
        nextTick = maxOf(if (background) now + TICK_INTERVAL_MS else now, lastTick + TICK_INTERVAL_MS)
    }

    private fun prune() {
        pending.removeAll { item ->
            val host = hosts[item.owner]
            host == null || !allowed(host, item.reasoning) ||
                (item.background && backgroundVisible(host.conversation))
        }
        if (pending.isEmpty()) nextTick = null
    }

    /** Adapter schedules exactly one callback; every callback rechecks all gates. No late replay. */
    fun drain() {
        prune()
        val due = nextTick ?: return
        val now = clock.nowMillis()
        if (now < due) return
        nextTick = null
        if (now - lastTick < TICK_INTERVAL_MS) {
            nextTick = lastTick + TICK_INTERVAL_MS
            return
        }
        val item = pending.removeFirstOrNull() ?: return
        val host = hosts[item.owner] ?: return
        if (item.toolId == null || claimTool(host, item.toolId)) {
            lastTick = now
            generation(host)
        }
        if (pending.isNotEmpty()) nextTick = now + TICK_INTERVAL_MS
    }

    private companion object {
        const val TICK_INTERVAL_MS = 32L
        const val FALLBACK_TEXT_ROOM = 6
    }
    fun nextDueMillis(): Long? = nextTick
    fun pendingCount(): Int = pending.size
    private fun generation(host: Host) = play(host,
        HapticRequest(HapticKind.TICK, settings.intensity, generation = true, background = !foreground))
    private fun play(host: Host, request: HapticRequest): HapticDelivery {
        val result = try { host.port.play(request) } catch (_: Exception) { HapticDelivery.FAILED }
        lastDelivery = result
        if (result == HapticDelivery.PLAYED) activeHost = host
        return result
    }
    private fun cancelActive() {
        val port = activeHost?.port
        activeHost = null
        try { port?.cancel() } catch (_: Exception) { lastDelivery = HapticDelivery.FAILED }
    }
    fun close() {
        pending.clear()
        nextTick = null
        cancelActive()
        hosts.clear()
    }
}
