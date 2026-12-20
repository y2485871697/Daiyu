package app.daiyu.android.integration.tools

import app.daiyu.android.assistants.*
import app.daiyu.android.domain.*
import app.daiyu.android.domain.tools.*
import app.daiyu.android.skills.SkillRunSession
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RunCatalogAssistantMemoryTest {
    @get:org.junit.Rule val liveOwners = app.daiyu.android.integration.tools.LiveRunnerOwners()
    private val message = Message(MessageId("assistant"), ConversationId("conversation"), RunId("run"),
        Message.ASSISTANT_ROLE, emptyList(), RunStatus.RUNNING)

    @Test fun sameFrozenContextSuppliesPromptAndPrivateCatalogWithCloseFence() {
        val store = MemoryTestStore(AssistantProfile("a", "A", ""))
        val assets = MemoryTestAssets("a" to ("x".repeat(9000) + "unique-tail"))
        val context = AssistantRunContext.capture(store, "a", assets)
        assertTrue(context.systemPrompt.contains(AssistantMemoryLimits.TRUNCATION))
        assertFalse(context.systemPrompt.contains("unique-tail"))
        val capabilities = SessionCapabilities("run", setOf(ScopedAssistantMemoryTools.READ))
        val tools = RunCatalogTools(ToolRegistry(), capabilities, ToolLedger(InMemoryToolLedgerStore()),
            message.conversationId, message.runId, memoryContext = context) { caps, task ->
            SkillRunSession.create(task, caps.enabled, emptyList())
        }
        tools.bindOwner(liveOwners.issue(message))
        try {
            assertEquals(setOf("assistant_memory_read", "assistant_memory_search"), tools.definitions.map { it.name }.toSet())
            assertEquals(1, assets.reads.size)
            val call = ToolInvocation(ToolCallId("search"), "assistant_memory_search", "{\"query\":\"unique-tail\"}")
            val outcome = tools.execute(message, listOf(call)) { false }.single().outcome as DispatchOutcome.Confirmed
            assertFalse(outcome.isError)
            val body = JSONObject(outcome.payload)
            assertEquals("a", body.getString("assistant_id"))
            assertEquals(context.memoryRevision, body.getString("revision"))
            assertTrue(body.getJSONArray("hits").getJSONObject(0).getString("content").contains("unique-tail"))
            val reads = assets.reads.size
            tools.close()
            val denied = tools.execute(message, listOf(call.copy(id = ToolCallId("after-close")))) { false }.single()
            assertTrue(denied.outcome is DispatchOutcome.NotExecuted)
            assertEquals(reads, assets.reads.size)
        } finally { tools.close() }
    }

    @Test fun cachedReadIsReplayedOnlyWhileItsFrozenRevisionRemainsCurrent() {
        assertMemoryReplayFence(
            name = "assistant_memory_read", arguments = "{}",
            deniedCode = "assistant_memory_revision_conflict",
        ) { _, assets -> assets.replace("a", "new private text", "a-v2") }
    }

    @Test fun disablingMemoryBlocksCachedSearchWithoutReadingAssets() {
        assertMemoryReplayFence(
            name = "assistant_memory_search", arguments = "{\"query\":\"saved\"}",
            deniedCode = "assistant_memory_unavailable",
        ) { store, _ -> store.save(checkNotNull(store.read("a")).copy(memoryEnabled = false)) }
    }

    private fun assertMemoryReplayFence(
        name: String, arguments: String, deniedCode: String,
        revoke: (MemoryTestStore, MemoryTestAssets) -> Unit,
    ) {
        val store = MemoryTestStore(AssistantProfile("a", "A", ""))
        val assets = MemoryTestAssets("a" to "saved text")
        val context = store.capture("a", assets)
        val capabilities = SessionCapabilities("run", setOf(ScopedAssistantMemoryTools.READ))
        val tools = RunCatalogTools(ToolRegistry(), capabilities, ToolLedger(InMemoryToolLedgerStore()),
            message.conversationId, message.runId, memoryContext = context) { caps, task ->
            SkillRunSession.create(task, caps.enabled, emptyList())
        }
        tools.bindOwner(liveOwners.issue(message))
        try {
            assertTrue(tools.definitions.any { it.name == name })
            val call = ToolInvocation(ToolCallId("same-call"), name, arguments)
            fun invoke() = tools.execute(message, listOf(call)) { false }.single().outcome
            val first = invoke() as DispatchOutcome.Confirmed
            assertFalse(first.isError)
            assertFalse(first.replayed)
            assertTrue(first.payload.contains("saved text"))
            assertEquals(first.copy(replayed = true), invoke())
            revoke(store, assets)
            val reads = assets.reads.size
            assertEquals(DispatchOutcome.NotExecuted(deniedCode), invoke())
            if (deniedCode == "assistant_memory_unavailable") assertEquals(reads, assets.reads.size)
        } finally { tools.close() }
    }

    @Test fun optedInWriteCanMakeMultipleConfirmedChangesAndReplaysAreIdempotent() = withWriter { tools, _, assets ->
        val read = ToolInvocation(ToolCallId("read-to-fence"), "assistant_memory_read", "{}")
        assertTrue(tools.execute(message, listOf(read)) { false }.single().outcome is DispatchOutcome.Confirmed)
        val write = memoryWrite("append", "Prefers metric units")
        val result = tools.execute(message, listOf(write)) { false }.single().outcome as DispatchOutcome.Confirmed
        assertFalse(result.isError)
        val replay = tools.execute(message, listOf(write)) { false }.single().outcome
        assertEquals(result.copy(replayed = true), replay)
        assertEquals(DispatchOutcome.NotExecuted("call_id_conflict"),
            tools.invokeMemory(memoryWrite("append", "Different preference")))
        assertEquals(DispatchOutcome.NotExecuted("assistant_memory_revision_conflict"), tools.invokeMemory(read))
        assertEquals("saved text\n\n- Prefers metric units\n", assets.memory("a").content)
        val second = tools.execute(message, listOf(memoryWrite("second", "Prefers short replies"))) { false }
            .single().outcome as DispatchOutcome.Confirmed
        assertFalse(second.isError)
        assertEquals("saved text\n\n- Prefers metric units\n\n- Prefers short replies\n", assets.memory("a").content)
        // Recreating the original contents/revision must not resurrect this run's old receipt.
        assets.replace("a", "saved text", "a-v1")
        assertEquals(DispatchOutcome.NotExecuted("assistant_memory_revision_conflict"), tools.invokeMemory(read))
        val fresh = tools.invokeMemory(read.copy(id = ToolCallId("read-after-external-change"))) as DispatchOutcome.Confirmed
        assertTrue(fresh.isError)
        assertEquals("assistant_memory_revision_conflict", JSONObject(fresh.payload).getString("error"))
    }

    @Test fun disablingAndReEnablingCannotReviveFrozenWriteGrant() = withWriter { tools, store, assets ->
        val optedIn = checkNotNull(store.read("a"))
        store.save(optedIn.copy(memoryEnabled = false, autoMemoryWriteEnabled = false))
        store.save(optedIn)
        val reads = assets.reads.size
        assertEquals(DispatchOutcome.NotExecuted("assistant_memory_unavailable"), tools.execute(message,
            listOf(memoryWrite("revoked", "Prefers metric units"))) { false }.single().outcome)
        assertEquals(reads, assets.reads.size)
        assertEquals("saved text", assets.memory("a").content)
    }

    @Test fun recurringPreferenceWithLocalTaskReferenceAppendsAsAuthored() = withWriter { tools, _, assets ->
        val text = "代鱼项目维护：每次完成本次任务的源码修改并做可用的验证后，自动提交相关改动并推送到仓库 origin/main，无需用户另行提醒；不夹带无关改动，不强推。"
        val outcome = tools.execute(message, listOf(memoryWrite("recurring", text))) { false }.single().outcome
        assertFalse((outcome as DispatchOutcome.Confirmed).isError)
        assertEquals("saved text\n\n- $text\n", assets.memory("a").content)
    }

    @Test fun recurringCleanupKeepsLocalTaskOutputReferenceVerbatim() = withWriter { tools, _, assets ->
        val text = "用户偏好：每次任务结束后，自动清理本次任务产生且不再需要的临时文件，保留交付成果和用户原有文件。"
        val outcome = tools.execute(message, listOf(memoryWrite("cleanup", text))) { false }.single().outcome
        assertFalse((outcome as DispatchOutcome.Confirmed).isError)
        assertEquals("saved text\n\n- $text\n", assets.memory("a").content)
    }

    @Test fun invalidMemoryProposalMakesNoAssetChanges() = withWriter { tools, _, assets ->
        for ((index, text) in listOf("my password: example", "本次任务完成后提交",
            "清理本次任务产生的临时文件", "每次任务结束后，本次任务例外",
            "每次任务结束后，自动清理本次任务产生的临时文件，今晚提醒我",
            "每次任务结束后，清理这次任务生成的文件；本次任务只保留日志",
            "每次任务结束后，自动清理本次任务产生的验证码",
            "每次完成本次任务后保存验证码", "每次完成本次任务后自动提交；今晚提醒我", "今天临时打开调试开关").withIndex()) {
            val reads = assets.reads.size
            assertEquals(DispatchOutcome.NotExecuted("content_policy_rejected"), tools.execute(message,
                listOf(memoryWrite("blocked-$index", text))) { false }.single().outcome)
            assertEquals(reads, assets.reads.size)
        }
        val reads = assets.reads.size
        assertEquals(DispatchOutcome.NotExecuted("invalid_content"), tools.execute(message,
            listOf(memoryWrite("multiline", "two\nlines"))) { false }.single().outcome)
        assertEquals(reads, assets.reads.size)
        assertEquals("saved text", assets.memory("a").content)
        assertTrue(tools.execute(message, listOf(memoryWrite("accepted", "Prefers metric units"))) { false }
            .single().outcome is DispatchOutcome.Confirmed)
    }

    @Test fun exceptionAfterCommitIsUnknownAndCannotAppendAgain() = withWriter { tools, _, assets ->
        assets.afterSaveMemory = { error("receipt interrupted") }
        val call = memoryWrite("unknown", "Prefers metric units")
        assertTrue(tools.execute(message, listOf(call)) { false }.single().outcome is DispatchOutcome.Unknown)
        assertEquals(DispatchOutcome.Unknown("unknown_effect_protected"),
            tools.execute(message, listOf(call.copy(id = ToolCallId("reissued")))) { false }.single().outcome)
        assertEquals(DispatchOutcome.Unknown("unknown_effect_protected"),
            tools.execute(message, listOf(memoryWrite("different-after-unknown", "Prefers short replies"))) { false }
                .single().outcome)
        assertEquals("saved text\n\n- Prefers metric units\n", assets.memory("a").content)
    }

    private val readEntries = ToolInvocation(ToolCallId("entries"), "assistant_memory_read", "{}")
    private fun RunCatalogTools.invokeMemory(call: ToolInvocation) = execute(message, listOf(call)) { false }.single().outcome
    private fun RunCatalogTools.entries() = JSONObject((invokeMemory(readEntries) as DispatchOutcome.Confirmed).payload)
        .getJSONArray("entries")
    private fun remove(id: String, entry: String, replacement: String? = null) = ToolInvocation(ToolCallId(id),
        "assistant_memory_delete", JSONObject().put("entry_id", entry).apply {
            if (replacement != null) put("replacement", replacement)
        }.toString())

    @Test fun deleteOnlyChosenDuplicateAndThenReadsTheNewRevision() =
        withWriter("# 备注😀\r\n- 中文\r\n- 保留\n- 中文\r\n原文") { tools, _, assets ->
            val entries = tools.entries()
            assertEquals(3, entries.length())
            assertEquals(4, entries.getJSONObject(2).getInt("line"))
            val target = entries.getJSONObject(2).getString("entry_id")
            assertNotEquals(entries.getJSONObject(0).getString("entry_id"), target)
            val call = remove("delete", target)
            val result = tools.invokeMemory(call) as DispatchOutcome.Confirmed
            assertFalse(result.isError)
            assertFalse(result.payload.contains("中文"))
            assertEquals(result.copy(replayed = true), tools.invokeMemory(call))
            assertEquals("# 备注😀\r\n- 中文\r\n- 保留\n原文", assets.memory("a").content)
            val reread = tools.invokeMemory(readEntries.copy(id = ToolCallId("read-after-delete"))) as DispatchOutcome.Confirmed
            assertFalse(reread.isError)
            assertTrue(reread.payload.contains("- 保留"))
            assertFalse((tools.invokeMemory(memoryWrite("append-again", "short replies")) as
                DispatchOutcome.Confirmed).isError)
            assertEquals("# 备注😀\r\n- 中文\r\n- 保留\n原文\n\n- short replies\n", assets.memory("a").content)
        }

    @Test fun multipleDeletesReplacementAndAppendAreAllowedAfterEachConfirmedReceipt() = withWriter("- first\n- second") { tools, _, assets ->
        val original = tools.entries()
        val first = original.getJSONObject(0).getString("entry_id")
        val stale = original.getJSONObject(1).getString("entry_id")
        assertFalse((tools.invokeMemory(remove("delete-first", first)) as DispatchOutcome.Confirmed).isError)
        assertEquals(DispatchOutcome.NotExecuted("assistant_memory_invalid_entry"), tools.invokeMemory(remove("stale", stale)))
        assertEquals("- second", assets.memory("a").content)
        val afterDelete = JSONObject((tools.invokeMemory(readEntries.copy(id = ToolCallId("read-after-first"))) as
            DispatchOutcome.Confirmed).payload).getJSONArray("entries")
        assertEquals(1, afterDelete.length())
        val second = afterDelete.getJSONObject(0).getString("entry_id")
        assertFalse((tools.invokeMemory(remove("replace-second", second, "updated second")) as
            DispatchOutcome.Confirmed).isError)
        assertEquals("- updated second", assets.memory("a").content)
        assertFalse((tools.invokeMemory(memoryWrite("append-third", "third fact")) as
            DispatchOutcome.Confirmed).isError)
        val afterAppend = JSONObject((tools.invokeMemory(readEntries.copy(id = ToolCallId("read-after-append"))) as
            DispatchOutcome.Confirmed).payload).getJSONArray("entries")
        assertEquals(2, afterAppend.length())
        assertFalse((tools.invokeMemory(remove("delete-updated", afterAppend.getJSONObject(0).getString("entry_id"))) as
            DispatchOutcome.Confirmed).isError)
        // Only the selected line is removed, not the blank separator after it.
        assertEquals("\n- third fact\n", assets.memory("a").content)
    }

    @Test fun copiedDigitErrorRejectsWithoutWritingAndFreshReadAllowsOneExactDelete() =
        withWriter("- keep\n- target\n- keep") { tools, _, assets ->
            val before = assets.memory("a")
            val entry = tools.entries().getJSONObject(1)
            val label = entry.getString("entry_id")
            val start = entry.getInt("offset")
            val oldId = memoryListItem(before.content, start)!!.id("a", before.revision)
            val typo = label.dropLast(1) + (if (label.last() == '0') '1' else '0')
            for ((i, bad) in listOf(typo, label.drop(1), oldId, "$start", "2", "- target").withIndex()) {
                assertEquals(DispatchOutcome.NotExecuted("assistant_memory_invalid_entry"),
                    tools.invokeMemory(remove("wrong-$i", bad)))
                assertEquals(before, assets.memory("a"))
            }
            val reread = tools.invokeMemory(ToolInvocation(ToolCallId("fresh"), "assistant_memory_read",
                JSONObject().put("offset", start).toString())) as DispatchOutcome.Confirmed
            assertFalse(reread.replayed)
            val page = JSONObject(reread.payload)
            assertEquals("- target\n- keep", page.getString("content"))
            val refs = page.getJSONArray("entries")
            val checked = refs.getJSONObject(0).getString("entry_id")
            assertEquals(label, checked)
            val result = tools.invokeMemory(remove("exact", checked)) as DispatchOutcome.Confirmed
            assertFalse(result.isError)
            val afterFirst = JSONObject((tools.invokeMemory(readEntries.copy(id = ToolCallId("after-first"))) as
                DispatchOutcome.Confirmed).payload).getJSONArray("entries")
            assertEquals(2, afterFirst.length())
            val secondDelete = tools.invokeMemory(remove("second-delete", afterFirst.getJSONObject(1).getString("entry_id")))
            assertFalse((secondDelete as DispatchOutcome.Confirmed).isError)
            assertEquals("- keep\n", assets.memory("a").content)
        }

    @Test fun invalidTargetsAndUnsafeReplacementsDoNotChangeMemory() =
        withWriter("正文\n- 旧偏好\r\n- 保留") { tools, _, assets ->
            val entry = tools.entries().getJSONObject(0).getString("entry_id")
            assertEquals(DispatchOutcome.NotExecuted("assistant_memory_invalid_entry"),
                tools.invokeMemory(remove("bad-id", "0:" + entry, "新偏好")))
            assertEquals(DispatchOutcome.NotExecuted("content_policy_rejected"),
                tools.invokeMemory(remove("sensitive", entry, "我的密码是示例")))
            assertEquals(DispatchOutcome.NotExecuted("invalid_content"),
                tools.invokeMemory(remove("multiline", entry, "one\ntwo")))
            assertEquals(DispatchOutcome.NotExecuted("assistant_memory_entry_exists"),
                tools.invokeMemory(remove("duplicate", entry, "保留")))
            assertEquals("正文\n- 旧偏好\r\n- 保留", assets.memory("a").content)
            val result = tools.invokeMemory(remove("replace", entry, "偏好 A+B")) as DispatchOutcome.Confirmed
            assertEquals("replace", JSONObject(result.payload).getString("operation"))
            assertEquals("正文\n- 偏好 A\\+B\r\n- 保留", assets.memory("a").content)
        }

    @Test fun staleDeleteNeverOverwritesConcurrentEdit() = withWriter("- first") { tools, _, assets ->
        val entry = tools.entries().getJSONObject(0).getString("entry_id")
        assets.replace("a", "- newer", "a-v2")
        assertEquals(DispatchOutcome.NotExecuted("assistant_memory_revision_conflict"), tools.invokeMemory(remove("stale", entry)))
        assertEquals("- newer", assets.memory("a").content)
    }

    @Test fun revokingOnlyCleanupBlocksDeleteBeforeAssetAccess() = withWriter("- first") { tools, store, assets ->
        val entry = tools.entries().getJSONObject(0).getString("entry_id")
        store.save(checkNotNull(store.read("a")).copy(autoMemoryDeleteEnabled = false))
        val reads = assets.reads.size
        assertEquals(DispatchOutcome.NotExecuted("assistant_memory_unavailable"), tools.invokeMemory(remove("revoked", entry)))
        assertEquals(reads, assets.reads.size)
    }

    @Test fun pendingBatchCannotApplySecondWriteToANewerRevision() = withWriter { tools, _, assets ->
        val results = tools.execute(message, listOf(memoryWrite("one", "First"), memoryWrite("two", "Second"))) { false }
        assertFalse((results.first().outcome as DispatchOutcome.Confirmed).isError)
        assertEquals(DispatchOutcome.NotExecuted("assistant_memory_revision_conflict"), results.last().outcome)
        assertEquals("saved text\n\n- First\n", assets.memory("a").content)
    }

    @Test fun lostLedgerReceiptFencesOtherOperationsEvenAfterSuccessfulSave() {
        val store = object : ToolLedgerStore {
            val backing = InMemoryToolLedgerStore()
            override fun <T> transaction(block: (MutableList<LedgerEntry>) -> T): T = backing.transaction { rows ->
                val result = block(rows)
                if (rows.any { it.callId == "lost" && it.state == LedgerState.CONFIRMED }) error("receipt lost")
                result
            }
        }
        withWriter("- first", ToolLedger(store)) { tools, _, assets ->
            val label = tools.entries().getJSONObject(0).getString("entry_id")
            assertEquals(DispatchOutcome.Unknown("receipt_persistence_failed"), tools.invokeMemory(remove("lost", label)))
            val batch = tools.start(message, listOf(memoryWrite("after-loss", "New fact"))) { false }
                as app.daiyu.android.domain.runtime.ReceiptBatchStart.Completed
            assertEquals(DispatchOutcome.Unknown("unknown_effect_protected"), batch.receipts.single().outcome)
            assertEquals("", assets.memory("a").content)
            assertTrue(store.backing.transaction { rows -> rows.none { it.callId == "after-loss" } })
        }
    }

    @Test fun interruptedDeleteIsNeverReissued() = withWriter("- first\n- second") { tools, _, assets ->
        val call = remove("delete", tools.entries().getJSONObject(0).getString("entry_id"))
        assets.afterSaveMemory = { error("interrupted") }
        assertTrue(tools.invokeMemory(call) is DispatchOutcome.Unknown)
        assertEquals(DispatchOutcome.Unknown("unknown_effect_protected"), tools.invokeMemory(call.copy(id = ToolCallId("again"))))
        assertEquals("- second", assets.memory("a").content)
    }

    @Test fun newLabelForSameRevisionCannotBypassUnknownDeleteEffect() {
        val ledger = ToolLedger(InMemoryToolLedgerStore())
        val original = "- first\n- keep"
        var previous = ""
        withWriter(original, ledger) { tools, _, assets ->
            previous = tools.entries().getJSONObject(0).getString("entry_id")
            assets.afterSaveMemory = { error("lost receipt") }
            assertTrue(tools.invokeMemory(remove("lost", previous)) is DispatchOutcome.Unknown)
            assertEquals("- keep", assets.memory("a").content)
        }
        // Even if the original snapshot is restored, a second capture must not replay the write.
        withWriter(original, ledger, "fresh-session") { tools, _, assets ->
            val fresh = tools.entries().getJSONObject(0).getString("entry_id")
            assertNotEquals(previous, fresh)
            assertEquals(DispatchOutcome.Unknown("unknown_effect_protected"),
                tools.invokeMemory(remove("another-call", fresh)))
            assertEquals(original, assets.memory("a").content)
        }
    }

    private fun memoryWrite(id: String, content: String) = ToolInvocation(ToolCallId(id), "assistant_memory_write",
        JSONObject().put("content", content).put("purpose", "durable_preference").toString())

    private fun withWriter(initial: String = "saved text", ledger: ToolLedger = ToolLedger(InMemoryToolLedgerStore()),
        session: String = "run", test: (RunCatalogTools, MemoryTestStore, MemoryTestAssets) -> Unit) {
        val original = AssistantProfile("a", "A", "")
        val store = MemoryTestStore(original)
        runBlocking {
            AssistantEditSession(store, original).save("A", "", true, emptySet(), autoMemoryManagement = true) { null }
        }
        val assets = MemoryTestAssets("a" to initial)
        val context = store.capture("a", assets)
        val caps = SessionCapabilities(session, setOf(ScopedAssistantMemoryTools.READ, ScopedAssistantMemoryTools.WRITE))
        val tools = RunCatalogTools(ToolRegistry(), caps, ledger,
            message.conversationId, message.runId, memoryContext = context) { capabilities, task ->
            SkillRunSession.create(task, capabilities.enabled, emptyList())
        }
        tools.bindOwner(liveOwners.issue(message))
        try {
            assertTrue(tools.definitions.any { it.name == "assistant_memory_write" })
            assertTrue(tools.definitions.any { it.name == "assistant_memory_delete" && it.sideEffect })
            assertTrue(context.systemPrompt.contains("assistant_memory_delete"))
            test(tools, store, assets)
        } finally { tools.close() }
    }

    @Test fun disabledMemoryHasNoPrivateCatalogToolsOrAssetReads() {
        val store = MemoryTestStore(AssistantProfile("a", "A", "", memoryEnabled = false))
        val assets = MemoryTestAssets("a" to "must not read")
        val context = AssistantRunContext.capture(store, "a", assets)
        val capabilities = SessionCapabilities("run", emptySet())
        val tools = RunCatalogTools(ToolRegistry(), capabilities, ToolLedger(InMemoryToolLedgerStore()),
            message.conversationId, message.runId, memoryContext = context) { caps, task ->
            SkillRunSession.create(task, caps.enabled, emptyList())
        }
        tools.bindOwner(liveOwners.issue(message))
        try {
            assertTrue(tools.definitions.isEmpty())
            assertTrue(assets.reads.isEmpty())
        } finally { tools.close() }
    }
}
