package app.daiyu.android.integration.tools

import android.app.Application
import app.daiyu.android.assistants.AssistantProfile
import app.daiyu.android.browser.BrowserSettings
import app.daiyu.android.browser.session.BrowserAccess
import app.daiyu.android.domain.*
import app.daiyu.android.domain.runtime.*
import app.daiyu.android.domain.tools.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class, manifest = Config.NONE)
class RunOrdinaryBrowserPreparationTest {
    @get:org.junit.Rule val liveOwners = app.daiyu.android.integration.tools.LiveRunnerOwners()
    private fun owner(): RunExecutionOwner =
        liveOwners.issue(Message(MessageId("reply"), ConversationId("conversation"),
            RunId("run"), Message.ASSISTANT_ROLE, emptyList(), RunStatus.RUNNING))

    @Test fun unknownOrdinaryBrowserFenceRejectsBothReadAndWriteWithoutReopeningOrSuggestingWait() {
        val owner = owner()
        val authorization = TaskAuthorization("run", "run")
        RunOrdinaryBrowserTools(RuntimeEnvironment.getApplication(), owner,
            authorization, AssistantProfile("profile", "Profile", ""), MessageId("reply"),
            BrowserSettings(BrowserAccess.FULL), {}, { _, _, _, _ -> error("fenced browser must not open") }).use { leaf ->
            val registry = ToolRegistry().apply { leaf.tools.forEach { register(it) } }.snapshot()
            val dispatcher = ToolDispatcher(registry, SessionCapabilities("run",
                setOf(RunBrowserTools.READ_CAPABILITY, RunBrowserTools.WRITE_CAPABILITY)),
                ToolLedger(InMemoryToolLedgerStore()))
            leaf.markUnknown()
            for ((index, request) in listOf(
                RunBrowserTools.READ_TOOL_NAME to """{"action":"list_tabs"}""",
                RunBrowserTools.READ_TOOL_NAME to """{"action":"get_page_info"}""",
                RunBrowserTools.WRITE_TOOL_NAME to """{"action":"navigate","url":"https://example.invalid/"}""",
            ).withIndex()) {
                val (name, json) = request
                val result = dispatcher.dispatchOwned(authorization,
                    listOf(ToolInvocation(ToolCallId("after-$index"), name, json)), owner).single().outcome
                assertEquals(DispatchOutcome.NotExecuted("run_tool_outcome_unknown_no_retry"), result)
                val receipt = org.json.JSONObject(requireNotNull(ModelHistory.browserScopeNotExecutedResult(name,
                    (result as DispatchOutcome.NotExecuted).code)))
                assertFalse(receipt.getBoolean("executed"))
                assertFalse(receipt.getBoolean("replay_allowed"))
                assertFalse(receipt.getBoolean("browser_available"))
                assertTrue(receipt.getString("message").contains("等待不会恢复"))
                assertFalse(ModelHistory.isUnknownToolResult(receipt.toString()))
            }
            val unknown = ModelHistory.unknownToolResult(ModelHistory.BROWSER_SCOPE_UNKNOWN_CODE)
            assertTrue(ModelHistory.isUnknownToolResult(unknown))
            val payload = org.json.JSONObject(unknown)
            assertEquals("UNKNOWN", payload.getString("outcome"))
            assertFalse(payload.getBoolean("replay_allowed"))
            assertFalse(payload.getBoolean("browser_available"))
            assertFalse(payload.getBoolean("verification_available"))
            assertTrue(payload.getString("message").contains("读取和写入均已停用"))
            assertTrue(payload.getString("message").contains("等待不会恢复"))
            assertNull(ModelHistory.browserScopeNotExecutedResult("terminal_exec", "run_tool_outcome_unknown_no_retry"))
        }
    }

    @Test fun firstNavigationAndNewTabUrlPrepareThroughTheActualOrdinaryLeafWithoutOpeningHost() {
        var opened = 0
        val leaf = RunOrdinaryBrowserTools(RuntimeEnvironment.getApplication(), owner(),
            TaskAuthorization("run", "run"), AssistantProfile("profile", "Profile", ""), MessageId("reply"),
            BrowserSettings(BrowserAccess.FULL), { opened++ })
        try {
            val write = leaf.tools.single { it.definition.name == RunBrowserTools.WRITE_TOOL_NAME }
            for (raw in listOf("""{"action":"navigate","url":"https://example.invalid/first"}""",
                """{"action":"new_tab","url":"https://example.invalid/new"}""")) {
                val prepared = write.prepare(write.definition.schema.parse(raw))
                assertNotNull(prepared.writeEffect)
            }
            assertEquals(0, opened)
        } finally { leaf.close() }
    }
}
