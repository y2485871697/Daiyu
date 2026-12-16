package app.daiyu.android

import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.TextAlign
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.daiyu.android.balance.*
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.data.model.AppearanceThemeMode
import app.daiyu.android.ui.app.AgentAppTheme
import app.daiyu.android.ui.screens.settings.*
import top.yukonga.miuix.kmp.basic.Text

class ProviderBalanceFrontendTest : WiredActivityTestCase() {
    private val title = "测试提供商"
    private var draft by mutableStateOf(ModelSettingsDraftUi(), referentialEqualityPolicy())
    private var pageEnabled by mutableStateOf(true)
    private var mounted by mutableStateOf(true)
    private var tester by mutableStateOf<ProviderBalanceTester?>(null)
    private lateinit var latestUi: ProviderBalanceTestUi
    private lateinit var owner: TestOwner
    private val success = BalanceResult.Available(BalanceMoney("12.34".toBigDecimal(), "CNY"), 1234L)
    private class Request(val draft: ModelSettingsDraftUi, val cancelled: () -> Boolean, val deliver: (BalanceResult) -> Unit)
    private class Fake {
        val requests = mutableListOf<Request>()
        val tester: ProviderBalanceTester = { value, cancelled, deliver ->
            requests += Request(value, cancelled, deliver); true
        }
        val last get() = requests.last()
    }
    private class TestOwner : LifecycleOwner {
        val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry
    }
    private fun validDraft(): ModelSettingsDraftUi {
        val option = BalanceOption(enabled = true, apiPath = "/balance", resultPath = "balance")
        return ModelSettingsDraftUi(providerName = title, providerEnabled = true,
            endpoint = "https://chat.invalid/v1", apiKey = "provider-key", balanceOption = option)
    }
    private fun show(fake: Fake, dark: Boolean = false, initial: ModelSettingsDraftUi =
        ModelSettingsDraftUi(providerName = title, providerEnabled = true)) {
        mainThread {
            draft = initial; pageEnabled = true
            activity.setContent {
                AgentAppTheme(AppearanceSettings(themeMode = if (dark) AppearanceThemeMode.DARK else AppearanceThemeMode.LIGHT),
                    applyInterfaceScale = false) {
                    key(dark) { ModelSettingsScreen(draft, { draft = it }, {}, {}, {}, pageTitle = title,
                        providerName = title, showCatalog = false, enabled = pageEnabled, testBalance = fake.tester) }
                }
            }
        }
        ui.waitForIdle()
    }
    private fun field(tag: String) = node(tag).scrollToVisible().assertIsDisplayed()
    private fun edit(tag: String, value: String) {
        field(tag).performSemanticsAction(SemanticsActions.SetText) { assertTrue(it(AnnotatedString(value))) }
        ui.waitForIdle()
    }
    private fun start() {
        field("provider-balance-test").assertIsEnabled().performClick()
        ui.waitForIdle()
    }
    private fun retry(fake: Fake) {
        val previous = fake.last
        val count = fake.requests.size
        ui.onNode(SemanticsMatcher.keyIsDefined(androidx.compose.ui.semantics.SemanticsProperties.Text) and
            hasAnyAncestor(hasTestTag("provider-balance-test-amount")),
            useUnmergedTree = true).assertIsDisplayed().performTouchInput { click() }
        ui.waitForIdle()
        assertEquals(count + 1, fake.requests.size)
        assertSame(previous.draft, fake.last.draft)
        field("provider-balance-test").assertIsNotEnabled()
        noReceipt()
    }
    private fun preset(id: String) {
        val row = field("provider-balance-preset").assertHasNoClickAction().fetchSemanticsNode().boundsInRoot
        val ids = listOf("new_api", "sub2api", "deepseek", "custom")
        var right = row.left
        for (key in ids) {
            val bounds = node("provider-balance-preset:$key").assertIsDisplayed().assertHasClickAction()
                .assert(hasAnyAncestor(hasTestTag("provider-balance-preset"))).fetchSemanticsNode().boundsInRoot
            assertEquals(row.center.y, bounds.center.y, 1f)
            assertTrue("non-overlapping preset $key", bounds.left >= right - 1f && bounds.right <= row.right + 1f)
            right = bounds.right
        }
        node("provider-balance-preset:$id").performClick()
        ui.waitForIdle()
        for (key in ids) {
            val choice = node("provider-balance-preset:$key")
            if (key == id) choice.assertIsSelected() else choice.assertIsNotSelected()
        }
        for (description in listOf("自行填写接口路径和 JSON 结果键",
            "请求 /api/user/self，并用 data.quota / 500000 换算额度", "填入 /usage 和 remaining，可以再改",
            "填入 /user/balance 和 balance_infos[0].total_balance，可以再改")) {
            ui.onNodeWithText(description, useUnmergedTree = true).assertDoesNotExist()
        }
    }
    private fun deliver(request: Request, result: BalanceResult = success) {
        mainThread { request.deliver(result) }; ui.waitForIdle()
    }
    private fun awaitReceipt(expected: String) {
        ui.mainClock.advanceTimeByFrame()
        ui.waitUntil(5_000) { ui.onAllNodesWithText(expected).fetchSemanticsNodes().size == 1 }
        ui.onNodeWithText(expected).assertExists()
    }
    private fun awaitAmount(raw: String) {
        val expected = formatBalanceDisplay(raw)
        awaitUniqueTag("provider-balance-test-result")
        val result = field("provider-balance-test-result").assertHasClickAction().assertIsEnabled().assertTextEquals(expected)
        node("provider-balance-test").assertDoesNotExist()
        ui.onNodeWithText("测试余额查询", useUnmergedTree = true).assertDoesNotExist()
        val container = result.fetchSemanticsNode().boundsInRoot
        val amount = ui.onNodeWithTag("provider-balance-test-amount", useUnmergedTree = true)
            .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertEquals(container.center.x, amount.center.x, 1f)
        assertEquals(container.center.y, amount.center.y, 1f)
        ui.onAllNodesWithText("余额测试成功", substring = true).assertCountEquals(0)
        ui.onAllNodesWithText("仅本次测试", substring = true).assertCountEquals(0)
    }
    private fun noReceipt() {
        node("provider-balance-test-result").assertDoesNotExist()
        ui.onAllNodesWithText("余额测试成功", substring = true).assertCountEquals(0)
        ui.onAllNodesWithText("仅本次测试", substring = true).assertCountEquals(0)
    }
    private fun assertNoCoordinatorReceipt() {
        assertNull(latestUi.status)
        assertNull(latestUi.money)
    }

    private fun assertCenteredStatus(message: String) {
        awaitReceipt(message)
        val status = field("provider-balance-test-status").assertTextEquals(message)
        val layouts = mutableListOf<TextLayoutResult>()
        status.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
        val layout = layouts.single()
        assertEquals(TextAlign.Center, layout.layoutInput.style.textAlign)
        val button = node("provider-balance-test").fetchSemanticsNode().boundsInRoot
        val bounds = status.fetchSemanticsNode().boundsInRoot
        assertEquals(button.center.x, bounds.center.x, 1f)
        for (line in 0 until layout.lineCount) {
            val center = bounds.left + (layout.getLineLeft(line) + layout.getLineRight(line)) / 2f
            assertEquals("center of line $line", button.center.x, center, 2f)
        }
    }

    fun testFirstEnableIsQuietAndOnlyExplicitTestShowsCenteredLocalError() {
        val message = "请检查余额查询设置和连接地址"
        val fake = Fake()
        val original = validDraft().copy(balanceOption = BalanceOption())
        show(fake, initial = original)
        fun quiet() {
            awaitVisualIdle()
            ui.onNodeWithText(message).assertDoesNotExist()
            node("provider-balance-test-status").assertDoesNotExist()
            assertTrue(fake.requests.isEmpty())
        }
        openProviderAdvanced("provider-balance-open", title)
        field("settings-switch:余额").assertIsOff().performClick()
        quiet()
        providerApply().assertIsNotEnabled()
        start(); assertCenteredStatus(message)
        assertTrue(fake.requests.isEmpty())
        providerApply().assertIsNotEnabled()
        edit("provider-balance-path", "/user/balance")
        quiet()
        start(); assertCenteredStatus(message)
        field("settings-switch:余额").performClick()
        field("settings-switch:余额").performClick()
        quiet()
        start(); assertCenteredStatus(message)
        preset("deepseek"); quiet()
        providerApply().assertIsEnabled()
        closeProviderAdvanced(apply = false)
        assertSame(original, draft)
        openProviderAdvanced("provider-balance-open", title)
        field("settings-switch:余额").assertIsOff().performClick()
        quiet()
        edit("provider-balance-path", "/user/balance")
        edit("provider-balance-result", "balance")
        quiet()
        providerApply().assertIsEnabled()
        start(); assertEquals(1, fake.requests.size)
        deliver(fake.last); awaitAmount("12.34")
        assertSame(original, draft)
    }

    fun testFourTemplatesUseProviderCredentialsAndOnlyDisplayTestReceiptsInBothThemes() {
        val saved = fixture.settings.load()
        val registry = fixture.controller.providers.snapshot()
        for (dark in listOf(false, true)) {
            val fake = Fake(); show(fake, dark)
            reveal("settings-switch:启用", title).assertIsOn().performClick()
            assertFalse(draft.providerEnabled)
            val original = draft
            openProviderAdvanced("provider-balance-open", title)
            field("settings-switch:余额").assertIsOff().performClick()
            field("provider-balance-test").assertIsEnabled()
            node("provider-balance-test-status").assertDoesNotExist()
            node("provider-balance-token").assertDoesNotExist()
            node("provider-balance-token-clear").assertDoesNotExist()
            preset("sub2api")
            node("provider-balance-token").assertDoesNotExist()
            field("provider-balance-path").assertEditableText("/usage")
            field("provider-balance-result").assertEditableText("remaining")
            preset("deepseek")
            node("provider-balance-token").assertDoesNotExist()
            field("provider-balance-path").assertEditableText("/user/balance")
            field("provider-balance-result").assertEditableText("balance_infos[0].total_balance")
            preset("custom"); edit("provider-balance-path", "/my/balance")
            field("provider-balance-path").assertEditableText("/my/balance")
            node("provider-balance-token").assertDoesNotExist()
            node("provider-balance-token-clear").assertDoesNotExist()
            preset("new_api"); edit("provider-balance-token", "discard-token")
            node("provider-balance-test-status").assertDoesNotExist()
            start(); assertCenteredStatus("请检查余额查询设置和连接地址")
            assertTrue(fake.requests.isEmpty())
            providerApply().assertIsNotEnabled()
            closeProviderAdvanced(apply = false)
            assertSame(original, draft)
            mainThread { draft = draft.copy(endpoint = "https://provider.invalid/v1", apiKey = "provider-key") }
            ui.waitForIdle()
            val before = draft
            openProviderAdvanced("provider-balance-open", title)
            field("settings-switch:余额").assertIsOff().performClick()
            preset("new_api"); edit("provider-balance-token", "independent-token")
            ui.onAllNodesWithText("从 NewAPI 的个人安全设置获取", substring = true).assertCountEquals(0)
            for (suffix in listOf("token-clear", "account", "endpoint", "key", "currency")) {
                node("provider-balance-$suffix").assertDoesNotExist()
            }
            providerApply().assertIsEnabled()
            start()
            assertEquals(1, fake.requests.size)
            assertSame(before, draft)
            assertEquals(before.copy(balanceOption = fake.last.draft.balanceOption), fake.last.draft)

            val config = checkNotNull(fake.last.draft.providerBalanceConfiguration())
            assertEquals("balance-preview", config.accountId); assertEquals("https://provider.invalid/v1", config.endpoint)
            assertEquals("provider-key", config.apiKey); assertEquals("independent-token", config.resolvedToken())
            assertTrue(config.customHeaders.isEmpty())
            field("provider-balance-test").assertIsNotEnabled()
            deliver(fake.last)
            awaitAmount("12.34")
            retry(fake); deliver(fake.last, BalanceResult.Failed(BalanceFailure.AUTHORIZATION))
            assertCenteredStatus("余额查询未授权；请检查独立密钥（仅本次测试，未保存）")
            node("provider-balance-test-result").assertDoesNotExist()
            assertSame(before, draft)
            field("settings-switch:余额").performClick()
            node("provider-balance-test").assertDoesNotExist()
            closeProviderAdvanced(apply = true)
            assertFalse(draft.balanceOption.enabled)
            assertEquals(saved, fixture.settings.load()); assertEquals(registry, fixture.controller.providers.snapshot())
            assertEquals(0, fixture.opens.get())
        }
    }

    fun testCustomBalanceHasOnlyPathAndResultFieldsAndNoTechnicalWarning() {
        val fake = Fake()
        show(fake, initial = validDraft())
        openProviderAdvanced("provider-balance-open", title)
        field("provider-balance-path").assertEditableText("/balance")
        field("provider-balance-result").assertEditableText("balance")
        node("provider-balance-token").assertDoesNotExist()
        node("provider-balance-token-clear").assertDoesNotExist()
        ui.onAllNodesWithText("RFC6901", substring = true).assertCountEquals(0)
        ui.onAllNodesWithText("HTTPS", substring = true).assertCountEquals(0)
        val before = draft
        start()
        assertSame(before, fake.last.draft)
        assertEquals("provider-key", checkNotNull(fake.last.draft.providerBalanceConfiguration()).resolvedToken())
        deliver(fake.last)
        awaitAmount("12.34")
        assertEquals(0, fixture.opens.get())
    }

    fun testEditingOrDisablingBalanceCancelsReceiptsWithoutSaving() {
        val saved = fixture.settings.load(); val fake = Fake(); show(fake, initial = validDraft())
        openProviderAdvanced("provider-balance-open", title)
        start(); val old = fake.last
        edit("provider-balance-path", "/changed-balance")
        assertTrue(old.cancelled()); deliver(old); noReceipt()
        start(); val disabled = fake.last
        field("settings-switch:余额").performClick(); ui.waitForIdle()
        assertTrue(checkNotNull(draft.providerBalanceConfiguration()).queryEnabled)
        assertTrue(disabled.cancelled()); deliver(disabled); noReceipt()
        node("provider-balance-test").assertDoesNotExist()
        closeProviderAdvanced(apply = true)
        assertFalse(checkNotNull(draft.providerBalanceConfiguration()).queryEnabled)
        assertEquals(saved, fixture.settings.load()); assertEquals(0, fixture.opens.get())
    }

    fun testCenteredAmountHasTwoDecimalsAndClearsBeforeRetryOrUnknownInBothThemes() {
        val saved = fixture.settings.load()
        val registry = fixture.controller.providers.snapshot()
        for (dark in listOf(false, true)) {
            val fake = Fake(); show(fake, dark, validDraft())
            openProviderAdvanced("provider-balance-open", title)
            val before = draft
            for (raw in listOf("0", "12", "12.3", "14.123608", "-12.345", "123456789.5")) {
                if (fake.requests.isEmpty()) start() else retry(fake)
                node("provider-balance-test-result").assertDoesNotExist()
                val money = BalanceMoney(raw.toBigDecimal(), "USD")
                deliver(fake.last, BalanceResult.Available(money, 1234L))
                awaitAmount(raw)
                assertEquals(raw.toBigDecimal(), money.amount)
                assertSame(before, draft)
            }
            retry(fake); noReceipt()
            deliver(fake.last, BalanceResult.Unknown)
            awaitReceipt("余额未知；可手动查询或由宿主轮询刷新（仅本次测试，未保存）")
            node("provider-balance-test-result").assertDoesNotExist()
            start(); deliver(fake.last); awaitAmount("12.34")
            edit("provider-balance-path", "/next-balance")
            noReceipt()
            closeProviderAdvanced(apply = false)
            assertSame(before, draft)
        }
        assertEquals(saved, fixture.settings.load())
        assertEquals(registry, fixture.controller.providers.snapshot())
        assertEquals(0, fixture.opens.get())
    }

    private fun coordinator(fake: Fake) {
        mainThread {
            draft = validDraft(); pageEnabled = true; mounted = true; tester = fake.tester
            owner = TestOwner().also { it.registry.currentState = Lifecycle.State.RESUMED }
            activity.setContent {
                CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                    if (mounted) {
                        val state = rememberProviderBalanceTest(draft, pageEnabled, tester)
                        SideEffect { latestUi = state }
                        Text(state.status ?: "idle")
                    }
                }
            }
        }
        ui.waitForIdle()
        awaitCoordinator()
    }
    private fun awaitCoordinator() {
        ui.waitUntil(timeoutMillis = 5_000) {
            var ready = false
            mainThread { ready = ::latestUi.isInitialized }
            ready
        }
    }
    private fun startCoordinator(fake: Fake): Request {
        mainThread { latestUi.start() }; ui.waitForIdle(); assertTrue(latestUi.running)
        return fake.last
    }
    fun testEqualFreshDraftDisableAndTesterRemovalRejectOldReceipts() {
        val fake = Fake(); coordinator(fake)
        val first = startCoordinator(fake)
        mainThread { draft = draft.copy() }; ui.waitForIdle()
        assertTrue(first.cancelled()); deliver(first); assertNoCoordinatorReceipt()
        val second = startCoordinator(fake)
        mainThread { pageEnabled = false }; ui.waitForIdle()
        assertTrue(second.cancelled()); deliver(second); assertNoCoordinatorReceipt()
        val count = fake.requests.size
        mainThread { latestUi.start() }; assertEquals(count, fake.requests.size)
        mainThread { pageEnabled = true }; ui.waitForIdle()
        val third = startCoordinator(fake)
        mainThread { tester = null }; ui.waitForIdle()
        assertTrue(third.cancelled()); deliver(third); assertNoCoordinatorReceipt()
    }
    fun testPauseAndDisposalCannotBorrowResumedOrRemountedVisit() {
        val fake = Fake(); coordinator(fake)
        val paused = startCoordinator(fake)
        mainThread { owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE) }; ui.waitForIdle()
        assertTrue(paused.cancelled()); deliver(paused); assertNoCoordinatorReceipt()
        val count = fake.requests.size
        mainThread { latestUi.start() }; assertEquals(count, fake.requests.size)
        mainThread { owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME) }; ui.waitForIdle()
        val disposed = startCoordinator(fake); val stale = latestUi
        mainThread { mounted = false }; ui.waitForIdle()
        assertTrue(disposed.cancelled())
        mainThread { mounted = true }
        ui.waitUntil(timeoutMillis = 5_000) {
            var remounted = false
            mainThread { remounted = latestUi !== stale }
            remounted
        }
        val before = fake.requests.size
        mainThread { stale.start() }; assertEquals(before, fake.requests.size)
        deliver(disposed); assertNoCoordinatorReceipt()
        val expected = success.money
        val fresh = startCoordinator(fake)
        assertFalse(fresh.cancelled())
        deliver(fresh)
        ui.waitUntil(timeoutMillis = 5_000) {
            var completed = false
            mainThread { completed = !latestUi.running && latestUi.status == null && latestUi.money == expected }
            completed
        }
        mainThread { assertEquals(expected, latestUi.money); assertNull(latestUi.status) }
        assertEquals(0, fixture.opens.get())
    }
}
