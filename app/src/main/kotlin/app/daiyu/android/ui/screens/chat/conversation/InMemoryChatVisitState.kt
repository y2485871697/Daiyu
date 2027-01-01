package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.ReusableContent
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.runtime.saveable.SaveableStateRegistry
import app.daiyu.android.memory.Dmr
import app.daiyu.android.memory.DmrArea
import app.daiyu.android.ui.ChatCacheTrims
import app.daiyu.android.ui.ChatTrimTarget
import app.daiyu.android.memory.DmrLease
import java.io.Closeable

/** Only chat providers get a private registry. Siblings keep the Activity registry;
 * the visit holder itself is remembered, never saved to the Activity Bundle. */
@Composable
internal fun InMemoryChatVisitState(content: @Composable (SaveableStateHolder) -> Unit) {
    val holder = remember { ChatVisitStates() }
    content(holder)
    // On host disposal don't snapshot children into a cache that is going away.
    DisposableEffect(holder) {
        ChatCacheTrims.watch(holder)
        onDispose {
            ChatCacheTrims.forget(holder)
            holder.forgetAll()
        }
    }
}

private typealias VisitSnapshot = Map<String, List<Any?>>

/** Main-confined. During a handoff BOTH registries can be mounted. Only a disposed
 * registry's saved values enter the LRU, never providers, compositions or actions. */
internal class ChatVisitStates(
    private val maxEntries: Int = 16,
    private val maxBytes: Long = 8L * 1024 * 1024,
    private val pressure: () -> Int = Dmr::pressure,
    private val reserve: (Long, Long) -> DmrLease? = { bytes, owner -> Dmr.cache(DmrArea.PAGE, bytes, owner) },
) : SaveableStateHolder, ChatTrimTarget {
    private class Saved(val state: VisitSnapshot, val bytes: Long, val lease: DmrLease)
    private val warm = LinkedHashMap<Any, Saved>()
    private var used = 0L
    private val mounted = HashMap<Any, SaveableStateRegistry>()
    private val owner = Dmr.owner()

    @Composable
    override fun SaveableStateProvider(key: Any, content: @Composable () -> Unit) {
        ReusableContent(key) {
            // Read only. An abandoned candidate must not consume the warm visit.
            val registry = remember(key) { registryFor(key) }
            CompositionLocalProvider(LocalSaveableStateRegistry provides registry, content = content)
            // Dispose before child providers unregister, just like SaveableStateHolder.
            DisposableEffect(registry) {
                val visit = mount(key, registry)
                onDispose { visit.close() }
            }
        }
    }

    internal fun registryFor(key: Any) = SaveableStateRegistry(warm[key]?.state) { true }

    internal fun mount(key: Any, registry: SaveableStateRegistry): Closeable {
        require(key !in mounted) { "Chat visit already mounted" }
        mounted[key] = registry
        val restored = drop(key)
        if (pressure() != 0) clearWarm()
        // Estimate from the last snapshot; never invoke live savers to sample a frame.
        val pin = Dmr.track(DmrArea.PAGE, restored.coerceAtLeast(512L), owner)
        var open = true
        return Closeable {
            if (open) {
                open = false
                unmount(key, registry, pin)
            }
        }
    }

    private fun unmount(key: Any, registry: SaveableStateRegistry, pin: DmrLease) {
        val save = mounted[key] === registry
        if (save) mounted.remove(key)
        val state = try {
            if (!save || maxEntries <= 0) return
            if (pressure() != 0) {
                clearWarm()
                return
            }
            registry.performSave()
        } finally { pin.close() }
        if (state.isEmpty()) return
        val bytes = visitBytes(key, state, maxBytes)
        if (bytes > maxBytes) return
        while (warm.size >= maxEntries || used > maxBytes - bytes) drop(warm.keys.first())
        val lease = reserve(bytes, owner) ?: return
        warm[key] = Saved(state, bytes, lease)
        used += bytes
    }

    override fun removeState(key: Any) {
        // Suppress the next save without closing the mounted provider's pin.
        mounted.remove(key)
        drop(key)
    }

    private fun drop(key: Any): Long {
        val old = warm.remove(key) ?: return 0L
        used -= old.bytes
        old.lease.close()
        return old.bytes
    }

    internal fun forgetAll() {
        mounted.clear() // Disposed providers still close their own pins.
        clearWarm()
    }

    override fun trimOptional() = clearWarm()

    internal fun clearWarm() {
        for (entry in warm.values) entry.lease.close()
        warm.clear()
        used = 0L
    }
}

// Saved lists include nested lazy-row registries and mutableStateOf wrappers.
// Bound the walk even for cyclic/oversized custom savers. Never parcel a snapshot.
private fun visitBytes(key: Any, state: VisitSnapshot, limit: Long): Long {
    var bytes = 512L
    var remaining = 16_384
    fun visit(value: Any?, depth: Int) {
        if (--remaining < 0 || depth > 32) {
            bytes = limit + 1
            return
        }
        bytes += 48
        when (value) {
            is String -> bytes += 2L * value.length
            is ByteArray -> bytes += value.size
            is BooleanArray -> bytes += value.size
            is ShortArray -> bytes += value.size * 2L
            is FloatArray -> bytes += value.size * 4L
            is DoubleArray -> bytes += value.size * 8L
            is CharArray -> bytes += value.size * 2L
            is IntArray -> bytes += value.size * 4L
            is LongArray -> bytes += value.size * 8L
            is MutableState<*> -> visit(value.value, depth + 1)
            is Map<*, *> -> for ((k, v) in value) {
                if (bytes > limit) break
                visit(k, depth + 1)
                visit(v, depth + 1)
            }
            is List<*> -> for (item in value) {
                if (bytes > limit) break
                visit(item, depth + 1)
            }
            is Array<*> -> for (item in value) {
                if (bytes > limit) break
                visit(item, depth + 1)
            }
        }
    }
    visit(key, 0)
    visit(state, 0)
    return bytes
}
