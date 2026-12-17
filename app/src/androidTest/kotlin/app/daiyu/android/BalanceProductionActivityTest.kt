package app.daiyu.android

import android.content.Intent
import androidx.compose.ui.test.*
import androidx.lifecycle.Lifecycle
import app.daiyu.android.balance.*
import app.daiyu.android.storage.ProviderRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Real MainActivity/settings/back/composer wiring with a process-owned, isolated in-memory P05
 * host. No user balance namespace, Keystore, real network or paid model API is used by this fixture.
 * The settings manual-query owner still cancels on ON_STOP; the app-wide coordinator remains active.
 */
class BalanceProductionActivityTest : WiredActivityTestCase() {
    override val engineeringUi = true
    internal override fun createFixture() = RunControlFixture(instrumentation.targetContext, providerBalanceHost = testHost)
    private lateinit var originalHost: ProviderBalanceRuntimeHost
    private lateinit var testHost: ProviderBalanceRuntimeHost
    private lateinit var runtime: BalanceRuntime
    private val draftCalls = AtomicInteger()
    private val draftConfiguration = AtomicReference<BalanceConfiguration>()
    private val calls = AtomicInteger()
    private val hold = AtomicBoolean()
    private val fail = AtomicBoolean()
    private val entered = CompletableDeferred<Unit>()
    private val cancelled = CompletableDeferred<Unit>()

    private class Memory : BalancePersistence {
        var bytes: ByteArray? = null
        override fun read() = bytes?.clone()
        override fun write(record: ByteArray?) { bytes = record?.clone() }
    }

    override fun setUp() {
        try {
            val app = instrumentation.targetContext.applicationContext as ChatApplication
            originalHost = app.providerBalanceHost
            testHost = ProviderBalanceRuntimeHost(factory = { slotId ->
                check(slotId == ProviderRegistry.PRIMARY)
                BalanceRuntime(ProviderBalanceStore(Memory()), BalanceQuery {
                    calls.incrementAndGet()
                    if (hold.get()) try {
                        entered.complete(Unit)
                        CompletableDeferred<Unit>().await()
                    } finally { cancelled.complete(Unit) }
                    if (fail.get()) BalanceResult.Failed(BalanceFailure.NETWORK)
                    else BalanceResult.Available(BalanceMoney("12.34".toBigDecimal(), "CNY"), 1234L)
                })
            }, draftQuery = BalanceQuery { configuration ->
                draftCalls.incrementAndGet(); draftConfiguration.set(configuration)
                BalanceResult.Available(BalanceMoney("56.78".toBigDecimal(), "CNY"), 5678L)
            })
            runtime = runBlocking {
                testHost.get(ProviderRegistry.PRIMARY).also {
                    it.save(BalanceConfiguration("test-balance-account", "https://example.test", "balance-only-key",
                        "", "CNY", BalanceOption(enabled = true, apiPath = "/balance", resultPath = "balance")))
                }
            }
            mainThread { app.providerBalanceHost = testHost }
            super.setUp()
            assertEquals(ProviderRegistry.PRIMARY, fixture.controller.providers.activeEditor().slotId)
            ui.waitUntil(timeoutMillis = 5000) { runtime.state.value.successful != null }
        } catch (failure: Throwable) {
            try { cleanupFixture() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            throw failure
        }
    }

    private fun restoreHost() {
        try {
            if (::originalHost.isInitialized) mainThread {
                (instrumentation.targetContext.applicationContext as ChatApplication).providerBalanceHost = originalHost
            }
        } finally { if (::testHost.isInitialized) testHost.close() }
    }

    override fun cleanupFixture() {
        super.cleanupFixture()
        restoreHost()
    }

    private fun openBalance() {
        openSettings()
        val open = retainedSettingsEntry("balance")
        mainThread { open() }
        ui.waitUntil(5_000) { ui.onAllNodesWithText("独立余额设置").fetchSemanticsNodes().size == 1 }
        ui.onNodeWithText("独立余额设置").assertIsDisplayed()
        ui.waitUntil(timeoutMillis = 5000) {
            ui.onAllNodesWithText("独立余额账户标识").fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun querySaved() {
        reveal("balance-query-saved", "独立余额设置").assertIsEnabled().performClick()
    }

    private fun assertComposerMoney() {
        awaitUniqueTag("chat-composer-provider-balance") { "balance=${runtime.state.value.project()}" }
        ui.waitUntil(5_000) { ui.onNodeWithTag("chat-composer-provider-balance").isDisplayed() }
        node("chat-composer-provider-balance").assertIsDisplayed().assertHasNoClickAction()
        node("chat-provider-balance").assertDoesNotExist()
        ui.onNode(hasText("12.34") and hasAnyAncestor(hasTestTag("chat-composer-provider-balance")),
            useUnmergedTree = true).assertIsDisplayed()
    }

    fun testSettingsRouteBackAndActivityRecreationRetainTheSameProcessRuntime() {
        assertComposerMoney()
        openBalance()
        val revision = runtime.state.value.revision
        activity = recreateActivity(activity)
        reveal("balance-settings-title", "独立余额设置").assertIsDisplayed()
        ui.onNodeWithText("独立余额设置").assertIsDisplayed()
        assertSame(runtime, runBlocking { testHost.get(ProviderRegistry.PRIMARY) })
        assertEquals(revision, runtime.state.value.revision)
        backToPage(activity, "page:设置")
        mainThread { activity.onBackPressedDispatcher.onBackPressed() }
        assertComposerMoney()
    }

    fun testBalanceSheetCommitsWithoutProviderSaveAndKeepsOtherEditsDirty() {
        val settings = fixture.settings.load()
        val registry = fixture.controller.providers.snapshot()
        val revision = runtime.state.value.revision
        openModels()
        openProviderAdvanced("provider-balance-open")
        node("provider-balance-preset:new_api").performClick()
        node("provider-balance-token").scrollToVisible().performTextReplacement("fixture-independent")
        closeProviderAdvanced(apply = true)
        ui.waitUntil(5_000) { runtime.state.value.revision != revision && fixture.controller.providerConfigurationAvailable() }
        providerSave().assertIsNotEnabled()
        val first = checkNotNull(runtime.store.configurationForEditing())
        assertTrue(first.queryEnabled && first.option?.accessToken == "fixture-independent")
        assertEquals(ProviderRegistry.PRIMARY, first.accountId)
        reveal("provider-name").performTextReplacement("Uncommitted name")
        openProviderAdvanced("provider-balance-open")
        node("provider-balance-preset:new_api").assertIsSelected()
        node("settings-switch:余额").scrollToVisible().performClick()
        closeProviderAdvanced(apply = true)
        ui.waitUntil(5_000) { !runtime.state.value.queryEnabled && fixture.controller.providerConfigurationAvailable() }
        reveal("provider-name").assertTextContains("Uncommitted name")
        providerSave().assertIsEnabled()
        assertEquals(settings, fixture.settings.load())
        assertEquals(registry, fixture.controller.providers.snapshot())
        assertEquals(0, draftCalls.get())
    }

    fun testProviderDraftUsesProviderBoundInjectedQueryWithoutSavingOrReplacingComposerMoney() {
        val savedBalance = runtime.store.configurationForEditing()
        val revision = runtime.state.value.revision
        val savedChat = fixture.settings.load()
        openModels()
        openProviderAdvanced("provider-balance-open")
        node("provider-balance-preset").assertHasNoClickAction()
        node("provider-balance-preset:new_api").performClick().assertIsSelected()
        node("provider-balance-token").scrollToVisible().performTextReplacement("unsaved-access-token")
        node("provider-balance-account").assertDoesNotExist()
        node("provider-balance-endpoint").assertDoesNotExist()
        node("provider-balance-key").assertDoesNotExist()
        node("provider-balance-test").scrollToVisible().assertIsEnabled().performClick()
        awaitUniqueTag("provider-balance-test-result")
        node("provider-balance-test-result").scrollToVisible().assertIsDisplayed()
            .assertTextEquals(formatBalanceDisplay("56.78")).assertHasClickAction()
        node("provider-balance-test").assertDoesNotExist()
        assertEquals(1, draftCalls.get())
        val seen = checkNotNull(draftConfiguration.get())
        assertEquals(ProviderRegistry.PRIMARY, seen.accountId)
        assertEquals(savedChat.endpoint.trim(), seen.endpoint)
        assertEquals(savedChat.apiKey, seen.apiKey)
        assertEquals("unsaved-access-token", seen.resolvedToken())
        assertTrue(seen.customHeaders.isEmpty())
        closeProviderAdvanced(apply = false)
        providerSave().assertIsNotEnabled()
        assertEquals(savedBalance, runtime.store.configurationForEditing())
        assertEquals(revision, runtime.state.value.revision)
        assertEquals("CNY 12.34", runtime.state.value.project().balanceText)
        assertEquals(savedChat, fixture.settings.load())
        assertEquals(0, fixture.opens.get())
    }

    fun testFailureKeepsActualComposerAmountAndControllerErrorDoesNotMoveChatHeader() {
        fail.set(true)
        runBlocking { withTimeout(5000) { runtime.manualRefresh() } }
        assertEquals(BalanceResult.Failed(BalanceFailure.NETWORK), runtime.state.value.result)
        assertComposerMoney()
        val problem = "运行清理结果未确认"
        val beforeHeader = node("chat-top-bar").fetchSemanticsNode().boundsInRoot
        val beforeMessages = node("chat-messages").fetchSemanticsNode().boundsInRoot
        mainThread {
            ChatController::class.java.getDeclaredMethod("setProblem", String::class.java)
                .apply { isAccessible = true }.invoke(fixture.controller, problem)
            MainActivity::class.java.getDeclaredMethod("publishChat").apply { isAccessible = true }.invoke(activity)
            assertEquals(problem, fixture.controller.problem)
        }
        node("chat-status").assertDoesNotExist()
        ui.onNodeWithText(problem).assertDoesNotExist()
        assertEquals(beforeHeader, node("chat-top-bar").fetchSemanticsNode().boundsInRoot)
        assertEquals(beforeMessages, node("chat-messages").fetchSemanticsNode().boundsInRoot)
        assertComposerMoney()
    }

    fun testBackgroundWithoutPageDisposalCancelsManualAndForegroundCanQueryAgain() {
        openBalance()
        hold.set(true)
        querySaved()
        ui.waitUntil(5_000) { entered.isCompleted }
        assertTrue("saved query entered", entered.isCompleted)
        mainThread { assertTrue(activity.moveTaskToBack(true)) }
        ui.waitUntil(5_000) { cancelled.isCompleted }
        assertTrue("saved query cancelled after ON_STOP", cancelled.isCompleted)
        ui.waitUntil(timeoutMillis = 5000) {
            var stopped = false
            instrumentation.runOnMainSync {
                stopped = activity.lifecycle.currentState == Lifecycle.State.CREATED &&
                    !activity.isFinishing && !activity.isDestroyed && !runtime.state.value.refreshing
            }
            stopped
        }
        assertEquals("CNY 12.34", runtime.state.value.project().balanceText)
        assertTrue(testHost.isPolling)
        hold.set(false)
        fail.set(true)
        mainThread {
            instrumentation.targetContext.startActivity(Intent(instrumentation.targetContext, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        }
        ui.waitUntil(timeoutMillis = 5000) { activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) }
        reveal("balance-settings-title", "独立余额设置").assertIsDisplayed()
        ui.waitUntil(timeoutMillis = 5000) { !runtime.state.value.refreshing }
        val before = calls.get()
        querySaved()
        ui.waitUntil(timeoutMillis = 5000) { calls.get() > before && !runtime.state.value.refreshing }
        assertEquals(BalanceResult.Failed(BalanceFailure.NETWORK), runtime.state.value.result)
        assertEquals("CNY 12.34", runtime.state.value.project().balanceText)
    }
}
