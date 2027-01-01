package app.daiyu.android.ui

import java.util.WeakHashMap

/** Application trim runs on main. Keep neither a disposed owner nor an eviction
 * closure alive. A trim only forgets optional references, never a mounted reader.
 * IO-populated targets provide their own synchronization; don't call them under
 * the registry monitor (or any memory-accounting lock). */
internal interface ChatTrimTarget {
    fun trimOptional()
}

internal object ChatCacheTrims {
    private val targets = WeakHashMap<ChatTrimTarget, Unit>()

    @Synchronized fun watch(target: ChatTrimTarget) { targets[target] = Unit }
    @Synchronized fun forget(target: ChatTrimTarget) { targets.remove(target) }

    fun trim() {
        val current = synchronized(this) { targets.keys.mapTo(ArrayList()) { it } }
        for (target in current) target.trimOptional()
    }
}
