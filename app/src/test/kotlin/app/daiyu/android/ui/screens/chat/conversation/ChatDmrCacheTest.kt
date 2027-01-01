package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.memory.DmrArea
import app.daiyu.android.memory.DmrBook
import java.io.Closeable
import org.junit.Assert.*
import org.junit.Test

class ChatDmrCacheTest {
    private fun holder(maxBytes: Long = 8192L, pressure: () -> Int = { 0 }): ChatVisitStates {
        val book = DmrBook(12 * maxBytes)
        return ChatVisitStates(maxEntries = 1, maxBytes = maxBytes, pressure = pressure,
            reserve = { bytes, owner -> book.cache(DmrArea.PAGE, bytes, owner) })
    }

    @Test fun pressureDoesNotPollOrUnregisterLiveProvidersAndNeverSavesAfterDisposal() {
        var level = 0
        val visits = holder { level }
        var saves = 0
        val registry = visits.registryFor("chat")
        registry.registerProvider("anchor") { saves++; "position" }
        val pin = visits.mount("chat", registry)
        level = 2
        visits.trimOptional()
        assertEquals(0, saves)
        level = 0
        pin.close(); pin.close()
        assertEquals(1, saves)
        val restored = visits.registryFor("chat")
        assertEquals("position", restored.consumeRestored("anchor"))
        restored.registerProvider("anchor") { saves++; "new" }
        val last = visits.mount("chat", restored)
        visits.forgetAll()
        last.close()
        assertEquals(1, saves)
        assertNull(visits.registryFor("chat").consumeRestored("anchor"))
    }

    @Test fun abandonedRestoreAndHandoffDoNotConsumeOrTrimMountedProviders() {
        val visits = holder()
        val a = visits.registryFor("a")
        val b = visits.registryFor("b")
        a.registerProvider("anchor") { "first" }
        b.registerProvider("anchor") { "second" }
        val front = visits.mount("a", a)
        val candidate = visits.mount("b", b)
        front.close()
        // Reading the seed in a composition that never applies is not a mount.
        assertEquals("first", visits.registryFor("a").consumeRestored("anchor"))
        assertEquals("first", visits.registryFor("a").consumeRestored("anchor"))
        visits.clearWarm()
        assertNull(visits.registryFor("a").consumeRestored("anchor"))
        candidate.close()
        assertEquals("second", visits.registryFor("b").consumeRestored("anchor"))
        visits.forgetAll()
    }

    @Test fun onlyBoundedInactiveSnapshotsReturnAndRemovedProvidersNeverSave() {
        val visits = holder(maxBytes = 4096L)
        fun save(key: String, value: String) {
            val registry = visits.registryFor(key)
            registry.registerProvider("body") { value }
            visits.mount(key, registry).close()
        }
        save("a", "one")
        save("b", "two")
        save("large", "x".repeat(4096))
        assertNull(visits.registryFor("a").consumeRestored("body"))
        assertNull(visits.registryFor("large").consumeRestored("body"))
        val b = visits.registryFor("b")
        assertEquals("two", b.consumeRestored("body"))
        b.registerProvider("body") { error("removed provider must not save") }
        val pin = visits.mount("b", b)
        visits.removeState("b")
        pin.close()
        assertNull(visits.registryFor("b").consumeRestored("body"))
        visits.forgetAll()
    }

    @Test fun hotWindowReusesCapacityReturnsUnusedChunksAndClosesExactlyOnce() {
        var held = 0L
        var grants = 0
        val memory = ChatCacheWindow(DmrArea.MARKDOWN, admit = { area, bytes, _ ->
            assertEquals(DmrArea.MARKDOWN, area)
            grants++
            held += bytes
            Closeable { held -= bytes }
        }, pressure = { 0 })
        repeat(1000) { assertTrue(memory.cover(512L + it)) }
        assertEquals(1, grants)
        val small = held
        assertTrue(memory.cover(1_048_576L))
        assertTrue(held >= 1_048_576L)
        assertTrue(memory.cover(512L))
        assertEquals(small, held)
        memory.clear()
        memory.clear()
        assertEquals(0L, held)
    }

    @Test fun deniedArchiveGrowthRetiresLateTicketsAndReleasesPartialGrants() {
        var held = 0L
        val memory = ChatCacheWindow(DmrArea.PAGE, admit = { _, bytes, _ ->
            if (held + bytes > 65536L) null else {
                held += bytes
                Closeable { held -= bytes }
            }
        }, pressure = { 0 })
        val demand = ArchiveDemand(memory)
        val band = ArchiveBand(0, 0, 0, 1, true)
        demand.update(band, 3, 1L) { 4096L }
        val old = checkNotNull(demand.next())
        demand.update(band.copy(after = 2), 3, 2L) { if (it == 1) 4096L else 512_000L }
        assertNull(demand.next())
        val plan = ArchiveRenderPlan(IndexedChatHistory.Content(emptyList(), emptyList(), emptyMap(), emptyList(), 0L), null)
        assertFalse(demand.publish(old, plan))
        assertEquals(0L, held)
    }
}
