package app.daiyu.android.timeline

/** Versions for both durable entries and transient overlays. The clock is never
 * reset. A bounded map miss after eviction must not resurrect an earlier read. */
internal class ArchiveRevisions(private val capacity: Int = 1024) {
    init { require(capacity > 0) }
    private val versions = LinkedHashMap<String, Long>()
    private var clock = 0L
    private var floor = 0L

    @Synchronized fun changed(owner: String) {
        versions.remove(owner)
        if (versions.size == capacity) {
            versions.remove(versions.keys.first())
            floor = ++clock
        }
        versions[owner] = ++clock
    }

    @Synchronized fun read(owner: String?): Long = owner?.let(versions::get) ?: floor
}
