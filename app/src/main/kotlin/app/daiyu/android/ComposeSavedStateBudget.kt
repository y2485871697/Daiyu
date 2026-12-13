package app.daiyu.android

import android.os.Bundle
import android.os.Parcel
import android.util.Log

/** Bound optional UI restoration before Android sends the stopped Activity state over Binder. */
internal object ComposeSavedStateBudget {
    // AndroidX SavedStateRegistry envelope and Compose's Android registry prefix.
    // MainActivitySavedStateBudgetTest uses a real ComposeView to guard this integration.
    private const val LIFECYCLE_STATE = "androidx.lifecycle.BundlableSavedStateRegistry.key"
    private const val COMPOSE_PREFIX = "SaveableStateRegistry:"
    private const val MAX_BYTES = 128 * 1024

    private data class Entry(val registry: Bundle, val key: String, val bytes: Int)

    @Suppress("DEPRECATION") // Compose entries are heterogeneous, so no typed Bundle getter applies.
    fun trim(activityState: Bundle) {
        val lifecycle = activityState.getBundle(LIFECYCLE_STATE) ?: return
        val registries = lifecycle.keySet().filter { it.startsWith(COMPOSE_PREFIX) }
            .mapNotNull { key -> lifecycle.getBundle(key)?.let { key to it } }
        if (registries.isEmpty()) return

        val parcel = Parcel.obtain()
        try {
            fun sizeOf(registry: Bundle): Int {
                parcel.setDataSize(0)
                parcel.setDataPosition(0)
                parcel.writeBundle(registry)
                return parcel.dataSize()
            }
            val originalBytes = registries.sumOf { (_, registry) -> sizeOf(registry) }
            if (originalBytes <= MAX_BYTES) return

            // Only change the outgoing snapshot, not the live composition or other state providers.
            val copies = registries.map { (key, registry) -> key to Bundle(registry) }
            val entries = copies.flatMap { (_, registry) ->
                registry.keySet().map { key ->
                    parcel.setDataSize(0)
                    parcel.setDataPosition(0)
                    parcel.writeString(key)
                    parcel.writeValue(registry[key])
                    Entry(registry, key, parcel.dataSize())
                }
            }.sortedByDescending { it.bytes }
            var remainingBytes = originalBytes
            var removed = 0
            for (entry in entries) {
                if (remainingBytes <= MAX_BYTES) break
                entry.registry.remove(entry.key)
                remainingBytes -= entry.bytes
                removed++
            }
            // Verify with the actual Bundle encoding, not the per-entry size estimate.
            val kept = copies.filterNot { (_, registry) -> registry.isEmpty }
            val keptBytes = kept.sumOf { (_, registry) -> sizeOf(registry) }
            val bounded = Bundle(lifecycle)
            registries.forEach { (key, _) -> bounded.remove(key) }
            if (keptBytes <= MAX_BYTES) kept.forEach { (key, registry) -> bounded.putBundle(key, registry) }
            activityState.putBundle(LIFECYCLE_STATE, bounded)
            Log.w("DaiyuSavedState", "Compose state trimmed: $originalBytes bytes; " +
                "retained=${if (keptBytes <= MAX_BYTES) keptBytes else 0}; removed entries=${if (keptBytes <= MAX_BYTES) removed else entries.size}")
        } finally {
            parcel.recycle()
        }
    }
}
