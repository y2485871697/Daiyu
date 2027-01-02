package app.daiyu.android

import androidx.activity.compose.setContent
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.AnnotatedString
import app.daiyu.android.balance.*
import app.daiyu.android.stapi.StPickerAccounts
import app.daiyu.android.ui.screens.settings.ModelSettingsDraftUi
import app.daiyu.android.ui.screens.settings.ModelSettingsScreen
import app.daiyu.android.ui.screens.settings.providerBalanceConfiguration
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.data.model.AppearanceThemeMode
import app.daiyu.android.diagnostics.RuntimeDiagnostics.StBalanceEvent
import app.daiyu.android.model.ProviderProtocol
import app.daiyu.android.model.ProviderRequestOptions
import app.daiyu.android.model.catalog.SavedCatalogModel
import app.daiyu.android.model.catalog.isStClaudeOnly
import app.daiyu.android.model.catalog.isClaudeModelId
import app.daiyu.android.model.catalog.withStModelProtocol
import app.daiyu.android.stapi.StUsageApi
import app.daiyu.android.storage.ModelSettings
import app.daiyu.android.model.catalog.CatalogModelEdit
import app.daiyu.android.stapi.StAccountInfo
import app.daiyu.android.stapi.StAccountService
import app.daiyu.android.stapi.StBalanceIssue
import app.daiyu.android.stapi.StQuotaEvidence
import app.daiyu.android.stapi.StCacheRecord
import app.daiyu.android.ui.app.AgentAppTheme
import app.daiyu.android.ui.components.StVisibleGroup
import app.daiyu.android.ui.screens.chat.conversation.ChatModelPicker
import app.daiyu.android.ui.screens.chat.conversation.ChatModelPickerState
import app.daiyu.android.ui.screens.chat.conversation.ChatModelProviderUi
import app.daiyu.android.ui.screens.settings.CatalogModelEditorDialog
import app.daiyu.android.ui.screens.settings.ModelCatalogEntryUi
import app.daiyu.android.ui.screens.settings.StAccountSheet
import java.io.File
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield

/** Render only deterministic fixture data; do not connect or read real account information. */
class StProviderVisualTest : WiredActivityTestCase() {
    override val requiresWindowDraw = true
    private val sample = StAccountInfo("pro", "1.25×", "官方直连", "¥2.50", "不限额")

    private fun capture(name: String, tag: String = "chat-selection-sheet") {
        awaitUniqueTag(tag)
        val image = captureScreenNode(node(tag)).asAndroidBitmap()
        val dir = File(checkNotNull(activity.getExternalFilesDir(null)), "visual-diagnostics")
        check(dir.isDirectory || dir.mkdirs())
        File(dir, "st-$name.png").outputStream().use {
            check(image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
        }
    }

    fun testTemplateRoundTripRetainsDirectoryAndFilter() {
        openProviderManagement()
        awaitVisualIdle()
        val original = node("provider-management").fetchSemanticsNode().id
        node("provider-library-add").performClick()
        awaitUniqueTag("provider-template-search")
        awaitVisualIdle()
        node("provider-template-search").performTextReplacement("123336")
        awaitUniqueTag("template:st")
        node("template:st").performClick()
        awaitUniqueTag("st-api-key")
        capture("connect-empty")
        node("st-connect").assertIsNotEnabled()
        node("st-api-key").performSemanticsAction(SemanticsActions.SetText) { it(AnnotatedString("PREVIEW-FORMAT")) }
        dismissIme()
        awaitDialogImeFrame(node("st-api-key"), visible = false)
        awaitVisualIdle()
        node("st-connect").assertIsEnabled()
        capture("connect")
        node("st-key-clear").performClick()
        awaitVisualIdle()
        node("st-connect").assertIsNotEnabled()
        node("provider-library").assertDoesNotExist()
        assertEquals(original, node("provider-management").fetchSemanticsNode().id)
        node("st-back-to-templates").performClick()
        awaitUniqueTag("provider-library")
        awaitVisualIdle()
        node("provider-template-search").assertTextContains("123336")
        node("template:st").assertExists()
        node("st-api-key").assertDoesNotExist()
        assertEquals(original, node("provider-management").fetchSemanticsNode().id)
        node("template:st").performClick()
        awaitUniqueTag("st-api-key")
        // Test dismissal of the sheet, not dismissal of a pending input method on older devices.
        awaitDialogTouchReady(node("st-api-key"))
        dismissIme()
        awaitDialogImeFrame(node("st-api-key"), visible = false)
        awaitDialogTouchReady(node("st-back-to-templates"))
        androidx.test.espresso.Espresso.pressBack()
        awaitUniqueTag("provider-library") { "activityFocused=${activity.hasWindowFocus()}" }
        awaitVisualIdle()
        node("st-api-key").assertDoesNotExist()
        assertEquals(original, node("provider-management").fetchSemanticsNode().id)
    }

    fun testIllustrationsAndNoRefreshButton() {
        val account = StAccountService.Account(StCacheRecord(sample, groupAt = 1_000L))
        mainThread {
            activity.setContent {
                AgentAppTheme(AppearanceSettings(themeMode = AppearanceThemeMode.LIGHT), true) {
                    val info = checkNotNull(account.view.collectAsStateWithLifecycle().value)
                    StAccountSheet(info, info.group, "api.123336.xyz", true, {}, {})
                }
            }
        }
        awaitUniqueTag("st-scene-0")
        awaitVisualIdle()
        for (i in 0..5) node("st-scene-$i").assertIsDisplayed()
        node("st-scene-0").performClick()
        capture("account")
        node("st-scene-0").assertIsSelected()
        ui.onNodeWithText("1.25×").assertExists()
        runBlocking { account.visibleGroupTick(true, { 5_000L }, {}) { sample.copy(ratio = "0.12×", balance = null) } }
        awaitVisualIdle()
        ui.onNodeWithText("0.12×").assertExists()
        ui.onNodeWithText("1.25×").assertDoesNotExist()
        capture("account-rate")
        node("st-scene-5").performClick()
        awaitVisualIdle()
        node("st-scene-5").assertIsSelected()
        ui.onNodeWithContentDescription("刷新余额").assertDoesNotExist()
    }

    fun testEditorKeepsUpstreamInItsOwnSection() {
        mainThread {
            activity.setContent {
                AgentAppTheme(AppearanceSettings(themeMode = AppearanceThemeMode.LIGHT), true) {
                    CatalogModelEditorDialog(CatalogModelEdit("gpt-6.2-astra", "GPT-6.2 Astra", "1000000"),
                        isNew = false, enabled = true, onSave = {}, onDismiss = {}, showUpstreamFormat = true)
                }
            }
        }
        awaitUniqueTag("catalog-model-upstream-format")
        awaitDialogEnter(node("catalog-model-upstream-format"))
        node("catalog-model-upstream-format").scrollToVisible()
        awaitNodeTouchReady(node("catalog-model-upstream-format"))
        capture("editor", "catalog-model-dialog")
        ui.onNodeWithText("ST API 专属设置").assertIsDisplayed()
    }

    fun testPickerKeepsGroupSeparateFromProviderName() {
        val models = listOf(ModelCatalogEntryUi("gpt-6.2-astra"), ModelCatalogEntryUi("gpt-6.2-sol"))
        val account = StAccountService.Account(StCacheRecord(sample))
        val provider = ChatModelProviderUi("st-visual", "ST API", models, stAccount = account.view)
        mainThread {
            activity.setContent {
                AgentAppTheme(AppearanceSettings(themeMode = AppearanceThemeMode.LIGHT), true) {
                    ChatModelPicker(ChatModelPickerState(models.first().id, models, providerId = provider.id,
                        providers = listOf(provider, ChatModelProviderUi("other", "OpenAI", models))), {}, {})
                }
            }
        }
        awaitUniqueTag("chat-selection-sheet")
        capture("picker")
        ui.onNodeWithTag("chat-model-provider-name:st-visual", useUnmergedTree = true).assertTextEquals("ST API")
        fun field(tag: String) = ui.onNodeWithTag("$tag:st-visual", useUnmergedTree = true)
        val count = field("chat-model-count").fetchSemanticsNode().boundsInRoot
        field("st-group").assertTextEquals(" · pro")
        val ratio = field("st-ratio").assertTextEquals(" · 1.25×").fetchSemanticsNode().boundsInRoot
        assertTrue(count.top >= field("chat-model-provider-name").fetchSemanticsNode().boundsInRoot.bottom)
        // Latin and CJK glyph metrics may have different tops. Require all three to share a line.
        fun verifyCaption() {
            val c = field("chat-model-count").fetchSemanticsNode().boundsInRoot
            val g = field("st-group").fetchSemanticsNode().boundsInRoot
            val r = field("st-ratio").fetchSemanticsNode().boundsInRoot
            val overlap = minOf(c.bottom, g.bottom, r.bottom) - maxOf(c.top, g.top, r.top)
            assertTrue("second row: $c, $g, $r", overlap > minOf(c.height, g.height, r.height) * .75f &&
                c.right <= g.left + .5f && g.right <= r.left + .5f && g.width > 0f && r.width >= ratio.width - .5f)
        }
        verifyCaption()
        runBlocking { account.visibleGroupTick(true, { 10_000L }, {}) {
            sample.copy(group = "长分组演示 · 官方直连 · 高倍率专属渠道")
        } }
        awaitVisualIdle()
        capture("picker-long")
        verifyCaption()
        field("st-ratio").assertIsDisplayed().assertTextEquals(" · 1.25×")
        runBlocking { account.visibleGroupTick(false, { 20_000L }, {}) {
            sample.copy(group = "动态倍率", ratio = "0.12×", balance = null, quota = "—")
        } }
        awaitVisualIdle()
        field("st-group").assertTextEquals(" · 动态倍率")
        field("st-ratio").assertIsDisplayed().assertTextEquals(" · 0.12×")
        capture("picker-rate")
        ui.onNodeWithTag("st-group:other", useUnmergedTree = true).assertDoesNotExist()
    }

    fun testStAutoRoutesRequestIdAndHonoursExplicitProtocol() {
        val base = ModelSettings("https://api.123336.xyz", "claude-sonnet", "", false)
        assertEquals(ProviderProtocol.MESSAGES, base.withStModelProtocol(null).protocol)
        for (id in listOf("gemini-2.5-pro", "models/Gemini-2.5-flash", "deepseek-v4.1-flash", "deepseek/DeepSeek-R1")) {
            val model = base.copy(model = id)
            val effective = model.withStModelProtocol(null)
            assertEquals(ProviderProtocol.CHAT_COMPLETIONS, effective.protocol)
            assertEquals("https://api.123336.xyz/v1/chat/completions", effective.requestEndpoint())
            assertEquals(id, effective.model)
            assertEquals(ProviderProtocol.GEMINI, model.withStModelProtocol(ProviderProtocol.GEMINI).protocol)
            assertEquals(ProviderProtocol.RESPONSES, model.copy(endpoint = "https://api.123336.xyz.example.test").withStModelProtocol(null).protocol)
        }
        val custom = base.copy(requestOptions = ProviderRequestOptions(customBody = """{"model":"deepseek-chat"}"""))
        assertEquals(ProviderProtocol.CHAT_COMPLETIONS, custom.withStModelProtocol(null).protocol)
        assertEquals(ProviderProtocol.RESPONSES, base.copy(model = "gpt-6.1-sol").withStModelProtocol(null).protocol)
        assertEquals(ProviderProtocol.RESPONSES, base.copy(model = "not-deepseek").withStModelProtocol(null).protocol)
        assertEquals(ProviderProtocol.UNKNOWN, base.copy(protocol = ProviderProtocol.UNKNOWN).withStModelProtocol(null).protocol)
    }

    fun testStOnlyClaudeHidesConnectionFormatUntilMixed() {
        val endpoint = "https://v1.123336.xyz/v1/"
        val claude = listOf(SavedCatalogModel("claude-opus", "A", Unit), SavedCatalogModel("anthropic/Claude-sonnet", "B", Unit))
        val mixed = claude + SavedCatalogModel("deepseek-chat", "Claude", Unit)
        assertFalse(isStClaudeOnly(endpoint, emptyList()))
        assertFalse(isStClaudeOnly("https://example.test", claude))
        assertTrue(isStClaudeOnly(endpoint, claude))
        assertFalse(isStClaudeOnly(endpoint, mixed))
        val models = mutableStateOf(claude)
        val draft = ModelSettingsDraftUi(endpoint = endpoint, providerName = "ST API")
        mainThread {
            activity.setContent {
                AgentAppTheme(AppearanceSettings(themeMode = AppearanceThemeMode.LIGHT), true) {
                    ModelSettingsScreen(draft, {}, {}, {}, {}, providerName = "ST API", showCatalog = false,
                        stClaudeOnly = isStClaudeOnly(endpoint, models.value),
                        hasClaude = models.value.any { isClaudeModelId(it.id) })
                }
            }
        }
        awaitVisualIdle()
        node("provider-endpoint-select").assertDoesNotExist()
        reveal("provider-cache-retention", lazyKey = "provider_cache_retention").assertIsDisplayed()
        mainThread { models.value = mixed }
        reveal("provider-endpoint-select", lazyKey = "model_connection").assertIsDisplayed()
        reveal("provider-cache-retention", lazyKey = "provider_cache_retention").assertIsDisplayed().performClick()
        awaitUniqueTag("provider-cache-retention-menu")
        node("provider-cache-retention:5m").performClick()
        instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        awaitVisualIdle()
        mainThread { models.value = listOf(mixed.last()) }
        reveal("provider-balance-open", lazyKey = "provider_balance").assertIsDisplayed()
        node("provider-cache-retention").assertDoesNotExist()
    }

    fun testStAutomaticBalanceDistinguishesAccountFromTokenQuota() {
        fun parse(body: String) = StUsageApi.parseToken(BalanceJsonSyntax(body), sample)
        val result = parse("""{"code":true,"data":{"user_quota":{"total_available":1250000},"total_available":500000}}""")
        assertEquals(StBalanceEvent.TOKEN_OK, result.second)
        assertEquals("¥2.50", result.first.balance)
        assertEquals("¥1.00", result.first.quota)
        val tokenOnly = parse("""{"success":true,"data":{"total_available":500000}}""")
        assertNull(tokenOnly.first.balance)
        assertEquals(StBalanceEvent.NO_USER_QUOTA, tokenOnly.second)
        assertEquals(StBalanceIssue.MISSING, tokenOnly.first.balanceIssue)
        assertEquals(60_000L, StAccountService.tokenInterval(tokenOnly.first.balanceIssue))
        assertEquals(600_000L, StAccountService.tokenInterval(result.first.balanceIssue))
        assertEquals(StBalanceEvent.NULL_USER_QUOTA, parse("""{"code":true,"data":{"user_quota":null}}""").second)
        assertEquals(StBalanceEvent.MISSING_QUOTA_ALLOWED, parse("""{"code":true,"data":{"allow_user_quota_query":true}}""").second)
        val other = parse("""{"code":true,"data":{"unlimited_quota":true},"user_quota":{"total_available":100}}""")
        assertEquals(StBalanceEvent.ROOT_USER_QUOTA, other.second)
        assertNull(other.first.balance)
        assertEquals("无限额", other.first.quota)
        val next = StUsageApi.parseToken(BalanceJsonSyntax("""{"code":true,"data":{"user_quota":{"total_available":1250000}}}"""), tokenOnly.first)
        assertNull(next.first.balanceIssue)
        assertEquals("¥2.50", next.first.balance)
        assertEquals(StBalanceEvent.NO_ACCOUNT_AMOUNT, parse("""{"success":true,"data":{"user_quota":{}}}""").second)
        assertEquals(StBalanceEvent.INVALID_AMOUNT, parse("""{"success":true,"data":{"user_quota":{"total_available":"bad"}}}""").second)
        assertEquals("¥0.00", parse("""{"success":true,"data":{"user_quota":{"total_available":"0"}}}""").first.balance)
        assertTrue(runCatching { parse("""{"success":false}""") }.exceptionOrNull() is StUsageApi.Denied)
    }

    fun testStTokenOnlyResponseIsCrossCheckedWithoutReadingTokenAsMoney() {
        val body = """{"code":true,"message":"ok","data":{"object":"token_usage","total_available":0,"unlimited_quota":true}}"""
        val missing = StUsageApi.parseTokenResponse(body, sample).first
        assertNull(missing.balance)
        assertEquals("无限额", missing.quota)
        assertEquals(StQuotaEvidence.TOKEN_ONLY, missing.quotaEvidence)
        assertEquals(StBalanceIssue.NOT_ENABLED, missing.balanceIssue)
        assertEquals(StBalanceIssue.NOT_ENABLED, StUsageApi.parseTokenResponse(
            """{"code":true,"data":{"unlimited_quota":true,"total_available":0}}""", sample).first.balanceIssue)
        assertEquals(StBalanceIssue.EMPTY, StUsageApi.parseTokenResponse(
            """{"code":true,"data":{"user_quota":null,"unlimited_quota":true}}""", sample).first.balanceIssue)
        assertEquals(StBalanceIssue.MISSING, StUsageApi.parseTokenResponse(body, sample, true).first.balanceIssue)
        assertEquals(StQuotaEvidence.CACHE_HINT, StUsageApi.parseTokenResponse(body, sample, true).first.quotaEvidence)
        fun withFields(fields: String) = body.dropLast(2) + "," + fields + "}}"
        for ((value, evidence) in listOf(true to StQuotaEvidence.ALLOWED, false to StQuotaEvidence.DISABLED)) {
            val flagged = StUsageApi.parseTokenResponse(withFields("\"allow_user_quota_query\":$value"), missing).first
            assertEquals(evidence, flagged.quotaEvidence)
            assertEquals(if (value) StBalanceIssue.MISSING else StBalanceIssue.NOT_ENABLED, flagged.balanceIssue)
            assertNull(flagged.balance)
        }
        val success = StUsageApi.parseTokenResponse(withFields(""""user_quota":{"total_available":3750000}"""), missing).first
        assertEquals("¥7.50", success.balance)
        assertEquals("无限额", success.quota)
        assertNull(success.quotaEvidence)
        assertNull(success.balanceIssue)
        val unexpected = StUsageApi.parseTokenResponse("""{"code":true,"data":{"quota":1234}}""", missing).first
        assertEquals(StQuotaEvidence.OTHER_SHAPE, unexpected.quotaEvidence)
        assertNull(unexpected.balance)
        assertTrue(runCatching { StUsageApi.parseTokenResponse(withFields(""""total_available":99"""), sample) }.isFailure)
    }

    fun testLiveGroupDeduplicatesAndPreservesTokenDeadlines() {
        val original = sample.copy(ratio = "0.01×", balanceIssue = StBalanceIssue.MISSING,
            quotaEvidence = StQuotaEvidence.CACHE_HINT)
        val account = StAccountService.Account(StCacheRecord(original, groupAt = 1_000L, tokenDueAt = 99_000L))
        var clock = 5_000L
        var requests = 0
        var writes = 0
        suspend fun tick(opening: Boolean) = account.visibleGroupTick(opening, { clock }, { writes++ }) {
            requests++
            yield() // Let a second surface enter while the first group response is pending.
            sample.copy(group = "动态", ratio = "0.12×", desc = "updated", balance = null, quota = "—")
        }
        runBlocking {
            val first = async { tick(true) }
            val second = async { tick(true) }
            assertEquals(10_000L, first.await())
            assertEquals(10_000L, second.await())
            assertEquals(1, requests)
            assertEquals(original.copy(group = "动态", ratio = "0.12×", desc = "updated"), account.view.value)
            assertEquals(99_000L, account.record.tokenDueAt)
            clock += 1_000L
            assertEquals(9_000L, tick(true))
            clock += 8_999L
            assertEquals(1L, tick(false))
            assertEquals(1, requests)
            clock++
            assertEquals(10_000L, tick(false))
            assertEquals(2, requests)
            assertEquals(1, writes) // No rewrite when only the group timestamp changes.
        }
    }

    fun testLiveGroupHonoursFailureAndRateLimitAcrossReopening() {
        val account = StAccountService.Account(StCacheRecord(sample, tokenDueAt = 123L))
        var clock = 20_000L
        var attempts = 0
        suspend fun attempt() = account.visibleGroupTick(true, { clock }, {}) {
            when (++attempts) {
                1 -> throw java.io.IOException()
                2 -> throw StUsageApi.Limited(750_000L)
                else -> sample.copy(ratio = "自动")
            }
        }
        runBlocking {
            assertEquals(60_000L, attempt())
            clock += 59_000L
            assertEquals(1_000L, attempt())
            assertEquals(1, attempts)
            clock += 1_000L
            assertEquals(750_000L, attempt())
            clock += 10_000L
            assertEquals(740_000L, attempt())
            assertEquals(2, attempts)
            assertEquals(sample, account.view.value)
            clock += 740_000L
            assertEquals(10_000L, attempt())
            assertEquals(3, attempts)
            assertEquals("自动", account.view.value?.ratio)
            assertEquals(123L, account.record.tokenDueAt)
        }
    }

    fun testLiveGroupOnlyWhileLabelVisibleAndResumed() {
        val label = mutableStateOf("elsewhere")
        val starts = java.util.concurrent.atomic.AtomicInteger()
        val stops = java.util.concurrent.atomic.AtomicInteger()
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry(this)
        }
        mainThread {
            owner.lifecycle.currentState = Lifecycle.State.RESUMED
            activity.setContent {
                CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                    val list = rememberLazyListState()
                    LazyColumn(state = list) {
                        item(key = label.value) { androidx.compose.material3.Text("ST API") }
                    }
                    StVisibleGroup(list, "st-account", "fixture") {
                        starts.incrementAndGet()
                        try { awaitCancellation() } finally { stops.incrementAndGet() }
                    }
                }
            }
        }
        fun advance() { ui.mainClock.advanceTimeBy(400); awaitVisualIdle() }
        advance()
        assertEquals(0, starts.get())
        mainThread { label.value = "st-account" }
        ui.waitUntil(5_000) { advance(); starts.get() == 1 }
        mainThread { owner.lifecycle.currentState = Lifecycle.State.STARTED }
        ui.waitUntil(5_000) { advance(); stops.get() == 1 }
        mainThread { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
        ui.waitUntil(5_000) { advance(); starts.get() == 2 }
        mainThread { label.value = "elsewhere" }
        ui.waitUntil(5_000) { advance(); stops.get() == 2 }
        mainThread { owner.lifecycle.currentState = Lifecycle.State.DESTROYED }
        assertEquals(2, starts.get())
    }

    fun testStVisibleRecheckUsesRemainingCooldownOnReturn() {
        val miss = StCacheRecord(info = sample.copy(balance = null, balanceIssue = StBalanceIssue.MISSING), tokenDueAt = 61_000L)
        val blocked = miss.copy(info = sample.copy(balance = null, balanceIssue = StBalanceIssue.NOT_ENABLED))
        assertEquals(1_000L, StAccountService.remainingRecheck(blocked, 60_000L))
        assertFalse(StAccountService.tokenDue(blocked, 60_999L, background = false))
        assertTrue(StAccountService.tokenDue(blocked, 61_000L, background = false))
        assertFalse(StAccountService.tokenDue(blocked, 600_999L, background = true))
        assertTrue(StAccountService.tokenDue(blocked, 601_000L, background = true))
        assertFalse(StAccountService.tokenDue(blocked.copy(limitedUntil = 901_000L), 601_000L, background = false))
        assertTrue(StAccountService.tokenDue(miss, 61_000L, background = true))
        assertEquals(60_000L, StAccountService.remainingRecheck(miss, 1_000L))
        assertEquals(1_000L, StAccountService.remainingRecheck(miss, 60_000L))
        assertEquals(0L, StAccountService.remainingRecheck(miss, 62_000L))
        assertEquals(540_000L, StAccountService.remainingRecheck(miss.copy(limitedUntil = 600_000L), 60_000L))
        assertNull(StAccountService.remainingRecheck(miss.copy(info = sample), 1_000L))
        assertNull(StAccountService.remainingRecheck(miss.copy(info = sample.copy(balanceIssue = StBalanceIssue.LIMITED)), 1_000L))
    }

    fun testStQuotaCacheReadsLegacyAndKeepsMissingReasonSeparate() {
        val memory = object : BalancePersistence {
            var bytes: ByteArray? = """[["legacy",1,2,3,4,"group","1×","","¥2.50","—"]]""".toByteArray()
            override fun read() = bytes?.clone()
            override fun write(record: ByteArray?) { bytes = record?.clone() }
        }
        fun cache() = app.daiyu.android.stapi.StAccountCache().also { it.attach(memory) }
        kotlinx.coroutines.runBlocking {
            cache().restore { records ->
                val info = checkNotNull(records["legacy"]?.info)
                assertEquals("¥2.50", info.balance)
                assertNull(info.balanceIssue)
            }
            val missing = sample.copy(balance = null, balanceIssue = StBalanceIssue.MISSING)
            val records = mapOf("missing" to app.daiyu.android.stapi.StCacheRecord(info = missing, tokenDueAt = 123),
                "disabled" to StCacheRecord(info = missing.copy(balanceIssue = StBalanceIssue.NOT_ENABLED)),
                "available" to app.daiyu.android.stapi.StCacheRecord(info = sample))
            cache().save { records }
            var restored = false
            cache().restore { actual -> assertEquals(records, actual); restored = true }
            assertTrue(restored)
        }
    }

    fun testStMissingBalanceReasonIsOnlyForVisibleAutomaticAccount() {
        val independent = mutableStateOf(false)
        val show = mutableStateOf(true)
        val account = mutableStateOf(sample.copy(balance = null, balanceIssue = StBalanceIssue.MISSING))
        mainThread {
            activity.setContent {
                AgentAppTheme(AppearanceSettings(themeMode = AppearanceThemeMode.LIGHT), true) {
                    StAccountSheet(account.value, sample.group, "api.123336.xyz", show.value, {}, {}, independent = independent.value)
                }
            }
        }
        val tag = "st-account-balance-reason"
        awaitUniqueTag(tag)
        node(tag).assertTextContains("ST 未返回账户余额", substring = true)
        mainThread { account.value = account.value.copy(balanceIssue = StBalanceIssue.NOT_ENABLED, quotaEvidence = StQuotaEvidence.TOKEN_ONLY) }
        node(tag).assertTextContains("未开启账户余额查询", substring = true)
        node(tag).assertTextContains("缺少 data.user_quota", substring = true)
        mainThread { independent.value = true }
        node(tag).assertDoesNotExist()
        ui.onNodeWithText("未开启账户余额查询").assertDoesNotExist()
        mainThread { independent.value = false; account.value = account.value.copy(balanceIssue = StBalanceIssue.MISSING, quotaEvidence = StQuotaEvidence.ALLOWED) }
        node(tag).assertTextContains("已标记允许查询", substring = true)
        mainThread { independent.value = true }
        node(tag).assertDoesNotExist()
        mainThread { independent.value = false; show.value = false }
        node(tag).assertDoesNotExist()
        mainThread { show.value = true; account.value = sample }
        node(tag).assertDoesNotExist()
        ui.onNodeWithContentDescription("刷新余额").assertDoesNotExist()
    }

    fun testStBalanceTabsAndIndependentTokenRoundTrip() {
        val draft = mutableStateOf(ModelSettingsDraftUi(endpoint = "https://api.123336.xyz/v1", apiKey = "model-fixture",
            providerName = "ST API"))
        mainThread {
            activity.setContent {
                AgentAppTheme(AppearanceSettings(themeMode = AppearanceThemeMode.LIGHT), true) {
                    ModelSettingsScreen(draft.value, { draft.value = it }, {}, {}, {}, providerName = "ST API",
                        showCatalog = false, listState = androidx.compose.foundation.lazy.rememberLazyListState(50))
                }
            }
        }
        fun open() {
            awaitUniqueTag("provider-balance-open")
            node("provider-balance-open").scrollToVisible().performClick()
            awaitUniqueTag("provider-balance-preset:auto")
            awaitVisualIdle()
        }
        fun applyMode() {
            node("provider-advanced-apply").assertIsEnabled().performClick()
            awaitVisualIdle()
        }
        open()
        node("provider-balance-preset:auto").assertIsSelected()
        node("provider-balance-token").assertDoesNotExist()
        node("provider-balance-test").assertDoesNotExist()
        ui.onNodeWithText("自动使用当前 API Key 查询余额。").assertDoesNotExist()
        capture("balance-auto")
        node("provider-balance-preset:new_api").performClick()
        awaitUniqueTag("provider-balance-token")
        node("provider-advanced-apply").assertIsNotEnabled()
        node("provider-balance-token").performSemanticsAction(SemanticsActions.SetText) { it(AnnotatedString("independent-fixture")) }
        dismissIme()
        awaitDialogImeFrame(node("provider-balance-token"), visible = false)
        capture("balance-newapi")
        applyMode()
        val config = checkNotNull(draft.value.providerBalanceConfiguration("fixture"))
        assertTrue(config.queryEnabled && config.resolvedToken() == "independent-fixture" && config.apiKey == "model-fixture")
        assertEquals("https://api.123336.xyz/api/user/self", config.resolvedEndpoint())
        assertTrue(runCatching { draft.value.copy(balanceConfiguration = config, endpoint = "https://example.test/v1")
            .providerBalanceConfiguration("fixture") }.isFailure)
        open()
        node("provider-balance-preset:new_api").assertIsSelected()
        node("provider-balance-preset:auto").performClick()
        awaitVisualIdle()
        applyMode()
        val saved = checkNotNull(draft.value.providerBalanceConfiguration("fixture"))
        assertFalse(saved.queryEnabled)
        val memory = object : BalancePersistence {
            private var bytes: ByteArray? = null
            override fun read() = bytes?.clone()
            override fun write(record: ByteArray?) { bytes = record?.clone() }
        }
        ProviderBalanceStore(memory).save(saved)
        val store = ProviderBalanceStore(memory).also { it.reload() }
        assertTrue(store.configurationForEditing()?.option?.accessToken == "independent-fixture")
        assertEquals(sample.balance, StPickerAccounts.amount(sample, store.state.value))
        store.save(config)
        assertNull(StPickerAccounts.amount(sample, store.state.value))
        val money = BalanceMoney("7.32".toBigDecimal(), "USD")
        val available = BalanceResult.Available(money, 1L)
        assertEquals("¥" + formatBalanceDisplay("7.32"), StPickerAccounts.amount(sample, store.state.value.copy(result = available)))
    }
}
