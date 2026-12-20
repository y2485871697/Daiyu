package app.daiyu.android.assistants

import org.junit.Assert.*
import org.junit.Test

class AssistantMemoryReadPortTest {
    @Test fun frozenBindingHasBoundedCoreAndCanFindTailWithoutReadingAnotherAssistant() {
        val a = AssistantProfile("a", "A", "")
        val b = AssistantProfile("b", "B", "")
        val store = MemoryTestStore(a, b)
        val text = "前置😀".repeat(3000) + "TAIL-only-a"
        val assets = MemoryTestAssets("a" to text, "b" to "private-only-b")
        val context = store.capture("a", assets)
        assertTrue(context.resolvedMemory.toByteArray(Charsets.UTF_8).size <= AssistantMemoryLimits.CORE_BYTES)
        assertTrue(context.resolvedMemory.endsWith(AssistantMemoryLimits.TRUNCATION))
        assertFalse(context.resolvedMemory.contains("TAIL-only-a"))
        assertEquals("a-v1", context.memoryRevision)
        assertTrue(context.systemPrompt.contains(AssistantMemoryLimits.MODEL_POLICY))
        val port = context.memoryReadPort!!
        val hits = port.search("TAIL-only-a")
        assertEquals("a", hits.assistantId)
        assertTrue(hits.hits.single().content.contains("TAIL-only-a"))
        assertTrue(port.search("private-only-b").hits.isEmpty())
        assertEquals("TAIL-only-a", port.read(text.indexOf("TAIL-only-a")).content)
        assertEquals(setOf("a"), assets.reads.toSet())
        store.save(b.copy(name = "changed B"))
        assertEquals("a-v1", port.read().revision)
        assets.replace("a", "late replacement", "a-v2")
        assertThrows(AssistantMemoryRevisionConflict::class.java) { port.read() }
        assertThrows(AssistantMemoryRevisionConflict::class.java) { port.search("late") }
        assertFalse(context.resolvedMemory.contains("late replacement"))
    }

    @Test fun disabledMemoryHasZeroReadsZeroCoreZeroPortAndNoRevision() {
        val store = MemoryTestStore(AssistantProfile("off", "Off", "", memoryEnabled = false))
        val assets = MemoryTestAssets("off" to "never read")
        val captured = store.capture("off", assets)
        assertEquals("", captured.resolvedMemory)
        assertNull(captured.memoryRevision)
        assertNull(captured.memoryReadPort)
        assertEquals(AssistantPrompt.build("Off", "") + "\n\n" + AssistantRunContext.EXECUTION_POLICY, captured.systemPrompt)
        assertTrue(assets.reads.isEmpty())
    }

    @Test fun deletedOrDisabledLiveBindingCannotReadAndPreparationRejectsProfileRace() {
        val a = AssistantProfile("a", "A", "")
        val store = MemoryTestStore(a)
        val assets = MemoryTestAssets("a" to "a memory")
        val port = store.capture("a", assets).memoryReadPort!!
        store.save(a.copy(memoryEnabled = false))
        val reads = assets.reads.size
        assertThrows(AssistantMemoryUnavailable::class.java) { port.read() }
        assertEquals(reads, assets.reads.size)
        store.delete("a")
        assertThrows(AssistantMemoryUnavailable::class.java) { port.search("a") }
        store.save(a)
        assets.afterRead = { store.save(a.copy(prompt = "concurrent")) }
        assertThrows(StaleAssistantProfileException::class.java) { store.capture("a", assets) }
    }

    @Test fun utf8BudgetsOffsetsAndSearchAreBoundedAndLiteral() {
        val store = MemoryTestStore(AssistantProfile("a", "A", ""))
        val assets = MemoryTestAssets("a" to ("😀中[.*]".repeat(3000)))
        val port = store.capture("a", assets).memoryReadPort!!
        assertEquals("😀", port.read(maxBytes = 4).content)
        assertEquals(2, port.read(maxBytes = 4).nextOffset)
        assertThrows(IllegalArgumentException::class.java) { port.read(1) }
        assertThrows(IllegalArgumentException::class.java) { port.read(maxBytes = 1) }
        assertThrows(IllegalArgumentException::class.java) { port.read(maxBytes = AssistantMemoryLimits.READ_BYTES + 1) }
        assertThrows(IllegalArgumentException::class.java) { port.search(" ") }
        assertThrows(IllegalArgumentException::class.java) { port.search("x".repeat(257)) }
        val result = port.search("[.*]", maxHits = 3, maxBytes = 100)
        assertTrue(result.truncated)
        assertTrue(result.hits.size <= 3)
        assertTrue(result.hits.sumOf { it.content.toByteArray(Charsets.UTF_8).size } <= 100)
        assertTrue(result.hits.first().content.contains("[.*]"))
        val legacy = store.capture("a", "\"".repeat(100000))
        assertTrue(legacy.resolvedMemory.toByteArray(Charsets.UTF_8).size <= AssistantMemoryLimits.CORE_BYTES)
        assertNull(legacy.memoryReadPort)
    }

    @Test fun onlyCompleteItemsGetHandlesAndPagesAdvanceWithoutGaps() {
        val store = MemoryTestStore(AssistantProfile("a", "A", "", autoMemoryWriteEnabled = true, autoMemoryDeleteEnabled = true))
        val text = "# heading\nplain - inline\n- parent\n  - child\n- 完整😀\r\n" + "- item\n".repeat(70)
        val context = store.capture("a", MemoryTestAssets("a" to text))
        val port = checkNotNull(context.memoryReadPort)
        val at = port.search("完整").hits.single().lineOffset
        assertEquals(text.indexOf("- 完整"), at)
        assertTrue(port.read(at, 5).entries.isEmpty())
        assertEquals(at, port.read(maxBytes = text.substring(0, at).toByteArray().size + 4).nextOffset)
        assertTrue(port.read(text.indexOf("- inline"), 9).entries.isEmpty())
        val first = port.read()
        assertEquals(at, first.entries.first().offset)
        val label = first.entries.first().entryId
        assertTrue(label.matches(Regex("m[0-9]{14,16}")))
        assertEquals(label, port.read(at).entries.first().entryId)
        assertEquals(64, first.entries.size)
        val second = port.read(checkNotNull(first.nextOffset))
        assertEquals(7, second.entries.size)
        assertEquals(text, first.content + second.content)
        assertEquals(71, (first.entries + second.entries).map { it.entryId }.distinct().size)
    }

    @Test fun labelsAreLocalToOneCaptureEvenForIdenticalTextAndRevision() {
        val store = MemoryTestStore(AssistantProfile("a", "A", "", autoMemoryWriteEnabled = true, autoMemoryDeleteEnabled = true))
        val assets = MemoryTestAssets("a" to "- same")
        val label = store.capture("a", assets).memoryReadPort!!.read().entries.single().entryId
        for (revision in listOf("a-v1", "a-v2")) {
            assets.replace("a", "- same", revision)
            val next = store.capture("a", assets)
            assertNotEquals(label, next.memoryReadPort!!.read().entries.single().entryId)
            val invalid = assertThrows(AssistantMemoryWriteRejected::class.java) {
                next.memoryWritePort!!.delete(label, null) { true }
            }
            assertEquals("assistant_memory_invalid_entry", invalid.code)
            assertEquals("- same", assets.memory("a").content)
        }
    }

    @Test fun retiredHandleCannotBeReusedAndResolutionRechecksTheWholeItem() {
        val handles = MemoryEntryHandles("a", "v1")
        val content = "- x\n".repeat(4097)
        fun issue(i: Int) = handles.issue(checkNotNull(memoryListItem(content, i * 4)))
        val first = issue(0)
        val retired = issue(1)
        val identity = checkNotNull(handles.identity(retired))
        for (i in 2 until 4096) issue(i)
        assertEquals(first, issue(0))
        assertEquals(identity, handles.identity(retired)) // Pure effect lookup does not refresh LRU.
        issue(4096)
        assertNull(handles.identity(retired))
        assertNull(handles.resolve(retired, identity, content))
        assertEquals(first, issue(0))
        val fresh = issue(1)
        assertNotEquals(retired, fresh)
        assertEquals(identity, handles.identity(fresh))
        assertEquals(4, handles.resolve(fresh, identity, content)!!.start)
        assertNull(handles.resolve(retired, identity, content))
        assertNull(handles.resolve(fresh, null, content))
        assertNull(handles.resolve(fresh, handles.identity(first), content))
        assertNull(handles.resolve(fresh, identity, "- x\n- y"))
        assertNull(handles.resolve(fresh, identity, "- x\n- x\n  - child"))
    }

    @Test fun anotherAssistantOrClosedRunCannotUseDeletionHandle() {
        val a = AssistantProfile("a", "A", "", autoMemoryWriteEnabled = true, autoMemoryDeleteEnabled = true)
        val store = MemoryTestStore(a, a.copy(id = "b"))
        val assets = MemoryTestAssets("a" to "- same", "b" to "- same")
        assets.replace("b", "- same", "a-v1")
        val first = store.capture("a", assets)
        val other = store.capture("b", assets)
        val id = checkNotNull(first.memoryReadPort).read().entries.single().entryId
        val wrong = assertThrows(AssistantMemoryWriteRejected::class.java) {
            checkNotNull(other.memoryWritePort).delete(id, null) { true }
        }
        assertEquals("assistant_memory_invalid_entry", wrong.code)
        val writer = checkNotNull(first.memoryWritePort)
        val closed = assertThrows(AssistantMemoryWriteRejected::class.java) { writer.delete(id, null) { false } }
        assertEquals("assistant_memory_run_closed", closed.code)
        assertEquals("- same", assets.memory("a").content)
        assertEquals("- same", assets.memory("b").content)
        assertEquals("", writer.delete(id, null) { true }.content)
    }
}
