package app.daiyu.android

import android.database.sqlite.SQLiteDatabase
import androidx.activity.compose.setContent
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.test.*
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.data.model.AppearanceThemeMode
import app.daiyu.android.data.repository.ModelUsageEvent
import app.daiyu.android.data.repository.ModelUsageModelUi
import app.daiyu.android.data.repository.ModelUsageProviderUi
import app.daiyu.android.data.repository.ModelUsageSnapshot
import app.daiyu.android.data.repository.RecordedUsageStats
import app.daiyu.android.data.repository.UsageTokenMetrics
import app.daiyu.android.data.repository.UsageStatsSnapshot
import app.daiyu.android.domain.ModelEvent
import app.daiyu.android.domain.runtime.RequestCheckpoint
import app.daiyu.android.domain.runtime.RequestOperation
import app.daiyu.android.domain.usage.AttributedRequestUsage
import app.daiyu.android.domain.usage.UsageOrigin
import app.daiyu.android.domain.usage.aggregateAttributedUsage
import app.daiyu.android.model.usage.AttributedUsageStats
import app.daiyu.android.model.usage.ChildUsageCoverage
import app.daiyu.android.storage.ConversationUsageStore
import app.daiyu.android.storage.UsageStatisticsStore
import app.daiyu.android.ui.app.AgentAppTheme
import app.daiyu.android.ui.components.UsagePalette
import app.daiyu.android.ui.screens.stats.ConversationHeatmap
import app.daiyu.android.ui.screens.stats.StatsUsageSurface
import app.daiyu.android.ui.screens.stats.UsageStatsScreen
import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.atomic.AtomicInteger
import java.time.LocalDate
import java.time.ZoneId
import java.time.DayOfWeek
import java.time.temporal.TemporalAdjusters

class UsagePresentationActivityTest : WiredActivityTestCase() {
    private fun usagePage() = node("page:${activity.getString(R.string.stats_page_title)}")
    private fun empty(incomplete: Boolean = false): UsageStatsSnapshot {
        val summary = aggregateAttributedUsage(emptyList())
        return UsageStatsSnapshot(attributedUsage = AttributedUsageStats(summary, emptyList(),
            RecordedUsageStats(summary.main, if (incomplete) 1 else 0, 0, 0, 0, 0, if (incomplete) 1 else 0),
            ChildUsageCoverage(0, 0, 0, 0, 0, 0)))
    }
    private fun reported(): UsageStatsSnapshot {
        val row = AttributedRequestUsage("conversation", "parent", "message", "parent", "message", UsageOrigin.Main,
            RequestCheckpoint("request", "attempt", "owner", RequestOperation.RESUME), ModelEvent.Usage(250, 70, 60, 40))
        val summary = aggregateAttributedUsage(listOf(row))
        return UsageStatsSnapshot(attributedUsage = AttributedUsageStats(summary, listOf(row),
            RecordedUsageStats(summary.main, 1, 1, 0, 0, 0, 0), ChildUsageCoverage(0, 0, 0, 0, 0, 0)))
    }
    private fun show(
        dark: Boolean = false,
        scale: Float = 1f,
        fontScale: Float = .9f,
        onBack: () -> Unit = {},
        load: suspend ((UsageStatsSnapshot) -> Unit) -> UsageStatsSnapshot,
    ) {
        val contentKey = Any()
        mainThread { activity.setContent {
            key(contentKey) {
                val platform = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(platform.density, fontScale)) {
                    AgentAppTheme(AppearanceSettings(interfaceScale = scale,
                        themeMode = if (dark) AppearanceThemeMode.DARK else AppearanceThemeMode.LIGHT),
                        applyInterfaceScale = true) {
                        UsageStatsScreen(onBack = onBack, load = load)
                    }
                }
            }
        } }
        ui.waitForIdle()
    }
    private fun tab(label: Int) = "usage-tab:${activity.getString(label)}"
    private fun selectTab(label: Int) {
        val tag = tab(label)
        usagePage().scrollToDescendant(hasTestTag(tag))
        node(tag).performClick().assertIsSelected()
    }
    private fun assertMetric(label: Int, value: String) = assertMetric(activity.getString(label), value)
    private fun assertMetric(label: String, value: String) {
        val tag = "usage-stat:$label"
        usagePage().scrollToDescendant(hasTestTag(tag))
        ui.onNode(hasText(value) and hasAnyAncestor(hasTestTag(tag)), useUnmergedTree = true)
            .assertIsDisplayed()
    }
    fun testDelayedMessageCountDoesNotBlockOverviewOrModelsOrReloadOnSwitch() {
        val gate = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val ready = reported().copy(currentDataAvailable = true, lifetimeAccountingAvailable = true,
            currentMessages = 11, lifetimeMessages = 17)
        show { publish ->
            calls.incrementAndGet()
            publish(ready.copy(messagesPending = true, currentMessages = 0, lifetimeMessages = 6))
            gate.await()
            ready
        }
        try {
            awaitUniqueTag("usage-heatmap")
            node("usage-loading").assertDoesNotExist()
            assertMetric(R.string.stats_page_total_messages, "…")
            assertMetric(R.string.stats_page_token_total, "320")
            selectTab(R.string.stats_tab_models)
            awaitUniqueTag("usage-model-total")
        } finally { gate.complete(Unit) }
        selectTab(R.string.stats_tab_overview)
        val tag = "usage-stat:${activity.getString(R.string.stats_page_total_messages)}"
        usagePage().scrollToDescendant(hasTestTag(tag))
        ui.waitUntil(5_000) { ui.onAllNodesWithText("11 / 17", useUnmergedTree = true).fetchSemanticsNodes().size == 1 }
        assertMetric(R.string.stats_page_total_messages, "11 / 17")
        assertEquals(1, calls.get())
    }

    fun testPageUsesLedgerWithoutCheckpointsAndRefreshesOnlyChangedMessageVisibility() {
        val context = testContext(activity, "usage-page-${java.util.UUID.randomUUID()}-")
        val store = app.daiyu.android.storage.ConversationDatabase(context)
        try {
            val data = app.daiyu.android.ui.RetainedConversationData(store,
                app.daiyu.android.context.ContextService(context, store))
            val owner = store.create().id.value
            val db = store.writableDatabase
            fun insert(id: String, role: String, blocks: String) {
                db.execSQL("INSERT INTO messages(id,conversation_id,run_id,role,blocks,status,protocol) " +
                    "VALUES(?,?,'run',?,?,'COMPLETED','[]')", arrayOf(id, owner, role, blocks))
            }
            val visible = """[{"type":"text","text":"response"}]"""
            insert("user", "user", "[]")
            insert("old", "assistant", visible)
            db.execSQL("DELETE FROM chat_row_revision WHERE message_id='old'")
            insert("blank", "assistant", """[{"type":"text","text":"  "}]""")
            insert("tools", "assistant", """[{"type":"tool","result":"output"}]""")
            db.beginTransaction()
            try {
                UsageStatisticsStore.record(db, "paid", owner, UsageStatisticsStore.ModelIdentity("p", "P", "m", "M"),
                    120, UsageStatisticsStore.Fields(200, 14, 25, 0), null)
                db.execSQL("INSERT INTO usage_statistics_retired_messages VALUES('retired',?)", arrayOf(owner))
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
            fun verify(count: Int) {
                var early: UsageStatsSnapshot? = null
                val final = data.pageStats({ early = it }) {}
                val preview = checkNotNull(early)
                assertTrue(preview.messagesPending)
                assertNull(preview.attributedUsage)
                assertEquals(214L, preview.overviewTokens.total)
                assertTrue(preview.modelUsage === final.modelUsage)
                assertFalse(final.messagesPending)
                assertEquals(count, final.currentMessages)
                assertEquals(count + 1, final.lifetimeMessages)
                db.beginTransaction()
                try {
                    val reference = UsageStatisticsStore.snapshot(db, final.launchCount)
                    assertEquals(reference.copy(accountingFailure = final.accountingFailure), final)
                    db.setTransactionSuccessful()
                } finally { db.endTransaction() }
            }
            verify(2); verify(2)
            db.execSQL("UPDATE messages SET blocks='[]' WHERE id='old'")
            verify(1)
            db.execSQL("UPDATE messages SET blocks=? WHERE id='blank'", arrayOf(visible))
            verify(2)
            db.execSQL("DELETE FROM messages WHERE id='blank'")
            insert("blank", "assistant", "[]")
            verify(1)
            var published = false
            try {
                data.pageStats({ published = true }) {
                    if (published) throw java.util.concurrent.CancellationException()
                }
                fail("cancelled count completed")
            } catch (_: java.util.concurrent.CancellationException) { assertFalse(db.inTransaction()) }
            verify(1)
        } finally {
            store.close()
            context.deleteDatabase("conversations.db")
        }
    }

    fun testLoadingErrorAndRetryAreDistinctAndDoNotDisplayExceptionContents() {
        val pending = CompletableDeferred<UsageStatsSnapshot>()
        val calls = AtomicInteger()
        show { if (calls.incrementAndGet() == 1) pending.await() else empty() }
        node("usage-loading").assertExists()
        node("usage-error").assertDoesNotExist()
        pending.completeExceptionally(IllegalStateException("private synthetic error details"))
        ui.waitUntil(5_000) { ui.onAllNodesWithTag("usage-error").fetchSemanticsNodes().size == 1 }
        node("usage-loading").assertDoesNotExist()
        ui.onNodeWithText("private synthetic error details").assertDoesNotExist()
        node("usage-retry").performClick()
        ui.waitUntil(5_000) { calls.get() == 2 && ui.onAllNodesWithTag("usage-error").fetchSemanticsNodes().isEmpty() }
        assertEquals(0, fixture.opens.get())
    }
    fun testIncompleteScanHasShortCoverageNoticeWithoutRawDiagnostics() {
        show { empty(incomplete = true) }
        ui.onNodeWithText("部分记录尚未读取，仅显示已读取的用量。").assertDoesNotExist()
        ui.onNodeWithText("输入、输出及缓存为已报告子集", substring = true).assertDoesNotExist()
        ui.onNodeWithText("缺 checkpoint", substring = true).assertDoesNotExist()
        ui.onNodeWithText("预算延后", substring = true).assertDoesNotExist()
        assertEquals(0, fixture.opens.get())
    }

    fun testOriginalOverviewKeepsAllMetricsOnFullPageAcrossThemesAndScales() {
        val stats = reported().copy(
            heatmapAvailable = true, currentDataAvailable = true,
            tokenAccountingAvailable = true, lifetimeAccountingAvailable = true,
            currentConversations = 12, lifetimeConversations = 27,
            currentMessages = 35, lifetimeMessages = 91,
            currentInputTokens = 250, lifetimeInputTokens = 600,
            currentOutputTokens = 70, lifetimeOutputTokens = 180,
            currentCachedTokens = 60, lifetimeCachedTokens = 100,
            currentCacheCreationTokens = 40, lifetimeCacheCreationTokens = 80,
            launchCount = 8,
        )
        listOf(false, true).forEach { dark -> listOf(1f, .8f).forEach { scale ->
            show(dark = dark, scale = scale) { stats }
            awaitUniqueTag("usage-heatmap")
            awaitVisualIdle()
            val page = node("usage-stats-screen").fetchSemanticsNode().boundsInRoot
            val root = ui.onRoot().fetchSemanticsNode().boundsInRoot
            assertTrue("Usage statistics must occupy the page, not a capped dialog", page.height >= root.height * .95f)
            usagePage().scrollToDescendant(hasTestTag("usage-heatmap"))
            node("usage-heatmap").assertIsDisplayed()
            node(tab(R.string.stats_tab_overview)).assertIsSelected()
            usagePage().scrollToDescendant(hasTestTag(tab(R.string.stats_tab_models)))
            awaitVisualIdle()
            node(tab(R.string.stats_tab_models)).assertIsDisplayed()
            val tabNode = node(tab(R.string.stats_tab_models)).fetchSemanticsNode()
            assertTrue(tabNode.boundsInRoot.height / tabNode.layoutInfo.density.density >= 43.5f)
            ui.onNodeWithText("关闭").assertDoesNotExist()
            assertMetric(R.string.stats_page_total_conversations, "12 / 27")
            assertMetric(R.string.stats_page_total_messages, "35 / 91")
            assertMetric("输入（含缓存）", "250")
            assertMetric(R.string.stats_page_token_total, "320")
            assertMetric(R.string.stats_page_output_tokens, "70")
            assertMetric(R.string.stats_page_cached_tokens, "60")
            assertMetric(R.string.stats_page_cache_creation_tokens, "40")
            assertMetric(R.string.stats_page_launch_count, "8")
            ui.onNodeWithText("已记录请求").assertDoesNotExist()
            selectTab(R.string.stats_tab_models)
            node("usage-model-pane").assertExists()
            selectTab(R.string.stats_tab_overview)
            node("usage-heatmap").assertExists()
            node("usage-overview-grid").assertExists()
        } }
        assertEquals(0, fixture.opens.get())
    }

    fun testMissingAccountingDisplaysZeroWithoutChangingAvailability() {
        show { empty() }
        node("usage-heatmap").assertExists()
        listOf(R.string.stats_page_total_conversations, R.string.stats_page_total_messages,
            R.string.stats_page_token_total, R.string.stats_page_output_tokens,
            R.string.stats_page_cached_tokens, R.string.stats_page_cache_creation_tokens,
            R.string.stats_page_launch_count).forEach { assertMetric(it, "0") }
        assertMetric("输入（含缓存）", "0")
        assertMetric(R.string.stats_page_fresh_input_tokens, "0")
        selectTab(R.string.stats_tab_models)
        ui.waitUntil(5_000) {
            ui.mainClock.advanceTimeByFrame()
            ui.onAllNodesWithTag("usage-model-total").fetchSemanticsNodes().size == 1
        }
        usagePage().scrollToDescendant(hasTestTag("usage-model-total"))
        node("usage-model-total").assertIsDisplayed()
        ui.onAllNodes(hasText("0") and hasAnyAncestor(hasTestTag("usage-model-total")),
            useUnmergedTree = true).assertCountEquals(7)
        ui.onAllNodesWithText("—").assertCountEquals(0)
        node("usage-model-filter").assertExists()
        ui.onAllNodesWithText("0%").assertCountEquals(0)
        ui.onAllNodesWithText("0.0%").assertCountEquals(0)
        assertEquals(0, fixture.opens.get())
    }

    fun testIncompleteCacheReportsKeepKnownSubtotalsOnTheExistingRows() {
        val stats = SQLiteDatabase.create(null).use { db ->
            db.execSQL("CREATE TABLE conversations(id TEXT PRIMARY KEY)")
            db.execSQL("CREATE TABLE messages(id TEXT PRIMARY KEY,conversation_id TEXT,role TEXT,blocks TEXT)")
            ConversationUsageStore.installSchema(db)
            db.beginTransaction()
            try {
                UsageStatisticsStore.install(db)
                db.execSQL("INSERT INTO conversations VALUES('one')")
                UsageStatisticsStore.created(db, "one", 0)
                val model = UsageStatisticsStore.ModelIdentity("provider", "Provider", "model", "Incomplete model")
                UsageStatisticsStore.record(db, "known-live", "one", model, 100,
                    UsageStatisticsStore.Fields(200, 70, 40, 10), null)
                UsageStatisticsStore.record(db, "missing-live", "one", model, 200,
                    UsageStatisticsStore.Fields(10, 1, null, null), null)
                UsageStatisticsStore.record(db, "known-other", null, model, 300,
                    UsageStatisticsStore.Fields(20, 2, 6, 2), null)
                UsageStatisticsStore.snapshot(db, 0).also { db.setTransactionSuccessful() }
            } finally {
                db.endTransaction()
            }
        }
        show { stats }
        assertMetric(R.string.stats_page_token_total, "281 / 303")
        assertMetric(R.string.stats_page_cached_tokens, "40 / 46")
        assertMetric(R.string.stats_page_cache_creation_tokens, "10 / 12")
        assertMetric(R.string.stats_page_fresh_input_tokens, "≈160 / ≈172")
        selectTab(R.string.stats_tab_models)
        val byModel = listOf(R.string.stats_page_fresh_input_tokens to "≈172",
            R.string.stats_page_cached_tokens to "46", R.string.stats_page_cache_creation_tokens to "12",
            R.string.stats_model_cache_hit_rate to "≈20.0%")
        val totals = hasAnyAncestor(hasTestTag("usage-model-total"))
        fun assertModelValues(scope: SemanticsMatcher) {
            for ((label, value) in byModel) {
                val row = hasTestTag("usage-model-metric:${activity.getString(label)}") and scope
                usagePage().scrollToDescendant(row)
                ui.onNode(hasText(value) and hasAnyAncestor(row), useUnmergedTree = true).assertIsDisplayed()
            }
        }
        assertModelValues(totals)
        usagePage().scrollToDescendant(hasText("Incomplete model"))
        ui.onNode(hasText("Incomplete model") and hasClickAction()).performClick()
        awaitVisualIdle()
        for (label in listOf(R.string.stats_model_daily_avg, R.string.stats_model_conversation_avg)) {
            val metric = hasText("303") and hasAnyAncestor(hasTestTag("usage-model-metric:${activity.getString(label)}"))
            usagePage().scrollToDescendant(metric)
            ui.onNode(metric, useUnmergedTree = true).assertIsDisplayed()
        }
        assertModelValues(!totals)
        ui.onAllNodesWithText("—").assertCountEquals(0)
        assertEquals(0, fixture.opens.get())
    }

    fun testTotalUsesAllInputAndKnownCacheWhenAnotherProviderOmitsReads() {
        val providers = listOf(
            ModelUsageProviderUi("a", "A", listOf(ModelUsageModelUi("m", "A model", 166_000_000,
                580_000, 1, 1, cachedTokens = 144_000_000, creationComplete = false))),
            ModelUsageProviderUi("b", "B", listOf(ModelUsageModelUi("m", "B model", 512_000,
                4_200, 1, 1, cachedComplete = false, creationComplete = false))))
        show { empty().copy(tokenAccountingAvailable = true, modelUsage = ModelUsageSnapshot(providers)) }
        selectTab(R.string.stats_tab_models)
        for ((label, value) in listOf(R.string.stats_page_token_total to "167.10M",
            R.string.stats_page_fresh_input_tokens to "≈22.51M", R.string.stats_page_cached_tokens to "144.00M",
            R.string.stats_model_cache_hit_rate to "≈86.5%")) {
            val row = hasTestTag("usage-model-metric:${activity.getString(label)}") and
                hasAnyAncestor(hasTestTag("usage-model-total"))
            usagePage().scrollToDescendant(row)
            ui.onNode(hasText(value) and hasAnyAncestor(row), useUnmergedTree = true).assertIsDisplayed()
        }
    }

    fun testCacheReadsWithoutWritesDisplayFreshInputAndTotalAverages() {
        val model = ModelUsageModelUi("m", "Read only cache", 250, 70, 2, 1,
            cachedTokens = 60, creationComplete = false)
        val usage = ModelUsageSnapshot(listOf(ModelUsageProviderUi("p", "Provider", listOf(model))))
        val stats = empty().copy(tokenAccountingAvailable = true, modelUsage = usage)
        show { stats.copy(lifetimeAccountingTokens = stats.modelTokens(usage)) }
        assertMetric(R.string.stats_page_fresh_input_tokens, "190")
        selectTab(R.string.stats_tab_models)
        usagePage().scrollToDescendant(hasText("Read only cache"))
        ui.onNode(hasText("Read only cache") and hasClickAction()).performClick()
        awaitVisualIdle()
        val expanded = !hasAnyAncestor(hasTestTag("usage-model-total"))
        for ((label, value) in listOf(R.string.stats_page_fresh_input_tokens to "190",
            R.string.stats_model_daily_avg to "320", R.string.stats_model_conversation_avg to "160")) {
            val row = hasTestTag("usage-model-metric:${activity.getString(label)}") and expanded
            usagePage().scrollToDescendant(row)
            ui.onNode(hasText(value) and hasAnyAncestor(row), useUnmergedTree = true).assertIsDisplayed()
        }
    }

    fun testShareLongPressTracksSegmentsUntilReleaseOrCancellation() {
        val providers = listOf(
            ModelUsageProviderUi("a", "First", listOf(ModelUsageModelUi("a", "Alpha", 46, 0, 1, 1),
                ModelUsageModelUi("z", "Zero", 0, 0, 1, 1), ModelUsageModelUi("b", "Beta", 27, 0, 1, 1))),
            ModelUsageProviderUi("b", "Second", listOf(ModelUsageModelUi("c", "Tiny", 4, 0, 1, 1),
                ModelUsageModelUi("d", "Delta", 23, 0, 1, 1))))
        show { empty().copy(tokenAccountingAvailable = true, modelUsage = ModelUsageSnapshot(providers)) }
        selectTab(R.string.stats_tab_models)
        awaitUniqueTag("usage-model-shares")
        val bar = node("usage-model-shares").assertIsDisplayed()
        val hint = "usage-share-hint"
        fun checkHint(name: String) {
            ui.onNode(hasText(name) and hasAnyAncestor(hasTestTag(hint)), useUnmergedTree = true).assertIsDisplayed()
        }
        bar.performTouchInput { click(center) }
        node(hint).assertDoesNotExist()
        bar.performTouchInput { down(center.copy(x = width * .15f)) }
        ui.mainClock.advanceTimeBy(1100)
        checkHint("Alpha"); checkHint("First"); checkHint("46.0%")
        bar.performTouchInput { moveTo(center.copy(x = width * .55f)) }
        checkHint("Beta")
        bar.performTouchInput { moveTo(center.copy(x = width * .75f)) }
        checkHint("Tiny"); checkHint("Second"); checkHint("4.0%")
        bar.performTouchInput { moveTo(center.copy(x = width * .95f)) }
        checkHint("Delta")
        bar.performTouchInput { up() }
        node(hint).assertDoesNotExist()
        bar.performTouchInput { down(center) }
        ui.mainClock.advanceTimeBy(1100)
        checkHint("Beta")
        bar.performTouchInput { cancel() }
        node(hint).assertDoesNotExist()
    }

    fun testZeroInputModelCacheRateDisplaysZero() {
        val model = ModelUsageModelUi("zero-input", "Zero input model", 0, 0, 0, 0)
        show { empty().copy(tokenAccountingAvailable = true,
            modelUsage = ModelUsageSnapshot(listOf(ModelUsageProviderUi("provider", "Provider", listOf(model))))) }
        selectTab(R.string.stats_tab_models)
        usagePage().scrollToDescendant(hasText("Zero input model"))
        ui.onNode(hasText("Zero input model") and hasClickAction()).performClick()
        awaitVisualIdle()
        ui.onAllNodes(hasText("0") and hasAnyAncestor(hasTestTag("usage-model-metric:${activity.getString(R.string.stats_model_cache_hit_rate)}")),
            useUnmergedTree = true).assertCountEquals(2)
        ui.onAllNodesWithText("—").assertCountEquals(0)
        assertEquals(0, fixture.opens.get())
    }

    fun testHistoricalCoverageFootersAreAbsentAndKnownTotalsStayUnchanged() {
        val tokens = UsageTokenMetrics(1_000, 200, 100, 0, 1_200)
        val model = ModelUsageModelUi("known", "Known model", 300, 100, 2, 2)
        val stats = empty().copy(tokenAccountingAvailable = true,
            lifetimeAccountingTokens = tokens,
            unknownConversationDates = 5, unattributedUsageRequests = 42, accountingFailure = true,
            modelUsage = ModelUsageSnapshot(listOf(ModelUsageProviderUi("provider", "Provider", listOf(model)))))
        for (dark in listOf(false, true)) {
            show(dark = dark) { stats }
            assertMetric(R.string.stats_page_token_total, "1.2K")
            assertMetric(R.string.stats_page_launch_count, "0")
            node("usage-accounting-coverage").assertDoesNotExist()
            ui.onNodeWithText("个旧会话缺少创建日期", substring = true).assertDoesNotExist()
            selectTab(R.string.stats_tab_models)
            usagePage().scrollToDescendant(hasTestTag("usage-model-total"))
            ui.onNode(hasText("400") and hasAnyAncestor(hasTestTag("usage-model-total")),
                useUnmergedTree = true).assertIsDisplayed()
            node("usage-model-coverage").assertDoesNotExist()
            ui.onNodeWithText("仅含已知模型及日期的请求", substring = true).assertDoesNotExist()
            assertEquals(5, stats.unknownConversationDates)
            assertEquals(42, stats.unattributedUsageRequests)
            assertTrue(stats.accountingFailure)
            assertEquals(tokens, stats.overviewTokens)
            assertEquals(400L, stats.modelTokens(stats.modelUsage).total)
        }
        assertEquals(0, fixture.opens.get())
    }

    private fun heatmapCell(date: LocalDate) =
        ui.onNodeWithTag("usage-heatmap-cell:$date", useUnmergedTree = true)

    fun testHeatmapDatesFitBothEndsAndMovingViewport() {
        // Both outer weeks contain New Year's Day, independently of the emulator clock.
        val today = LocalDate.of(2027, 1, 1)
        val dir = java.io.File(activity.getExternalFilesDir(null), "visual-diagnostics/heatmap").apply { mkdirs() }
        for (scale in listOf(1f, 1.4f)) {
            val scroll = ScrollState(Int.MAX_VALUE)
            mainThread { activity.setContent {
                AgentAppTheme(AppearanceSettings(themeMode = AppearanceThemeMode.LIGHT), applyInterfaceScale = false) {
                    CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, scale)) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            StatsUsageSurface(Modifier.width(300.dp)) {
                                Column(Modifier.padding(12.dp)) {
                                    ConversationHeatmap(emptyMap(), true, today, scroll)
                                }
                            }
                        }
                    }
                }
            } }
            awaitUniqueTag("usage-heatmap-grid")
            awaitVisualIdle()
            val grid = node("usage-heatmap-grid")
            val right = grid.fetchSemanticsNode().boundsInRoot.right
            val left = right - scroll.viewportSize
            val cell = heatmapCell(today).fetchSemanticsNode().size.width
            val pitch = (scroll.maxValue + scroll.viewportSize - cell) / 52
            fun verify(week: Int, atStart: Boolean) {
                awaitVisualIdle()
                val label = ui.onNodeWithTag("usage-heatmap-month:$week", useUnmergedTree = true).assertIsDisplayed()
                if (week == 0 || week == 52) label.assertTextEquals(if (week == 0) "2026" else "2027")
                val text = label.fetchSemanticsNode()
                val bounds = text.boundsInRoot
                assertEquals(text.size.width.toFloat(), bounds.width, .5f)
                assertTrue("$bounds outside $left..$right", bounds.left > left && bounds.right < right)
                val edgeGap = if (atStart) bounds.left - left else right - bounds.right
                assertTrue("Label should stay near its week: $edgeGap", edgeGap < cell)
                java.io.File(dir, "week-$week-$scale.png").outputStream().use {
                    check(grid.captureToImage().asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
                }
            }
            fun moveTo(offset: Int) = mainThread { scroll.dispatchRawDelta((offset - scroll.value).toFloat()) }
            verify(52, false)
            moveTo(0)
            verify(0, true)
            moveTo(22 * pitch + cell / 2 - 1)
            verify(22, true) // June 1, with its week center just inside the left edge.
            moveTo(35 * pitch + cell / 2 + 1 - scroll.viewportSize)
            verify(35, false) // September 1, just inside the right edge.
        }
    }

    private fun assertHeatmapCellContrastsWithCard(date: LocalDate) {
        val grid = node("usage-heatmap-grid")
        val gridBounds = grid.fetchSemanticsNode().boundsInRoot
        val cell = heatmapCell(date).fetchSemanticsNode()
        val bounds = cell.boundsInRoot
        val pixels = grid.captureToImage().toPixelMap()
        val x = (bounds.center.x - gridBounds.left).toInt()
        val y = (bounds.center.y - gridBounds.top).toInt()
        val gapX = (bounds.left - gridBounds.left - cell.layoutInfo.density.density).toInt()
        val actual = pixels[x, y]
        val backing = pixels[gapX, y]
        val contrast = maxOf(kotlin.math.abs(actual.red - backing.red),
            kotlin.math.abs(actual.green - backing.green), kotlin.math.abs(actual.blue - backing.blue))
        assertTrue("Empty heatmap cells must remain visible against the actual card", contrast >= .07f)
    }

    fun testUnavailableHeatmapKeepsSquareGridInsteadOfRowsOfDashesAcrossThemesAndScales() {
        val today = LocalDate.now()
        val sunday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.SUNDAY))
        for (dark in listOf(false, true)) for (scale in listOf(1f, .8f)) {
            show(dark = dark, scale = scale) { empty() }
            awaitUniqueTag("usage-heatmap-grid")
            awaitVisualIdle()
            node("usage-heatmap-grid").assert(SemanticsMatcher.expectValue(
                SemanticsProperties.StateDescription, activity.getString(R.string.stats_page_heatmap_unavailable)))
            ui.onAllNodes(SemanticsMatcher("dated heatmap cells") {
                it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("usage-heatmap-cell:") == true
            }, useUnmergedTree = true).assertCountEquals(53 * 7)
            ui.onAllNodes(hasText("—") and hasAnyAncestor(hasTestTag("usage-heatmap")),
                useUnmergedTree = true).assertCountEquals(0)
            var previousBottom: Float? = null
            for (day in 0..6) {
                val cell = heatmapCell(sunday.plusDays(day.toLong())).assertIsDisplayed().fetchSemanticsNode()
                val bounds = cell.boundsInRoot
                val density = cell.layoutInfo.density.density
                assertEquals(11f, bounds.width / density, .6f)
                assertEquals(bounds.width, bounds.height, 1f)
                previousBottom?.let { assertEquals(2f, (bounds.top - it) / density, .6f) }
                previousBottom = bounds.bottom
            }
            assertHeatmapCellContrastsWithCard(today)
            val pixels = heatmapCell(today).captureToImage().toPixelMap()
            val expected = UsagePalette(dark).heatmapEmpty
            // A real filled cell, not a text dash on a transparent background.
            for (y in listOf(pixels.height / 3, pixels.height / 2, pixels.height * 2 / 3)) {
                val actual = pixels[pixels.width / 2, y]
                assertEquals(expected.red, actual.red, .015f)
                assertEquals(expected.green, actual.green, .015f)
                assertEquals(expected.blue, actual.blue, .015f)
            }
        }
        assertEquals(0, fixture.opens.get())
    }

    fun testAvailableHeatmapPreservesZeroAndFourHeatLevelsWithoutUnknownState() {
        val today = LocalDate.now()
        val counts = (0..6).associate { today.minusDays((6 - it).toLong()) to it + 1 }
        for (dark in listOf(false, true)) {
            show(dark = dark) { empty().copy(heatmapAvailable = true, conversationsPerDay = counts) }
            awaitUniqueTag("usage-heatmap-grid")
            awaitVisualIdle()
            node("usage-heatmap-grid").assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription))
            val dates = listOf(today.minusDays(8), today.minusDays(6), today.minusDays(4),
                today.minusDays(2), today)
            val colors = dates.map { date ->
                val pixels = heatmapCell(date).assertIsDisplayed().captureToImage().toPixelMap()
                pixels[pixels.width / 2, pixels.height / 2].toArgb()
            }
            assertEquals("Zero and the four heat levels must stay distinct", 5, colors.toSet().size)
            assertEquals(if (dark) UsagePalette(dark).heatmapEmpty.toArgb() else 0xffe8e8f0.toInt(), colors.first())
            assertEquals(if (dark) UsagePalette(dark).accent.toArgb() else 0xff54337e.toInt(), colors.last())
            assertHeatmapCellContrastsWithCard(today.minusDays(8))
            val grid = node("usage-heatmap-grid")
            val gridBounds = grid.fetchSemanticsNode().boundsInRoot
            val pixels = grid.captureToImage().toPixelMap()
            for ((date, alpha) in listOf(today.minusDays(6) to .25f,
                today.minusDays(4) to .5f, today.minusDays(2) to .75f)) {
                val cell = heatmapCell(date).fetchSemanticsNode()
                val bounds = cell.boundsInRoot
                val x = (bounds.center.x - gridBounds.left).toInt()
                val y = (bounds.center.y - gridBounds.top).toInt()
                // The 2dp gap above this row exposes the actual card backing.
                val gapY = (bounds.top - gridBounds.top - cell.layoutInfo.density.density).toInt()
                val expected = if (dark) UsagePalette(dark).accent.copy(alpha = alpha).compositeOver(pixels[x, gapY])
                    else androidx.compose.ui.graphics.Color(when (alpha) {
                        .25f -> 0xffd1bfeb
                        .5f -> 0xffad8ad6
                        else -> 0xff8157b2
                    })
                val actual = pixels[x, y]
                assertEquals(expected.red, actual.red, .015f)
                assertEquals(expected.green, actual.green, .015f)
                assertEquals(expected.blue, actual.blue, .015f)
            }
        }
        assertEquals(0, fixture.opens.get())
    }

    fun testOriginalModelFilterAndExpansionRemainUsableWithLargerText() {
        val today = LocalDate.now()
        fun at(date: LocalDate) = date.atTime(12, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val usage = ModelUsageSnapshot(listOf(ModelUsageProviderUi("visual-provider", "Visual provider", listOf(
            ModelUsageModelUi("visual-model", "Visual model", 300, 100, 2, 2,
                cachedTokens = 60, cacheCreationTokens = 30,
                events = listOf(
                    ModelUsageEvent(at(today), 100, 40, 20, 10, "recent"),
                    ModelUsageEvent(at(today.minusDays(10)), 200, 60, 40, 20, "older"),
                )),
        ))))
        show(dark = true, scale = .8f, fontScale = 1.3f) {
            empty().copy(tokenAccountingAvailable = true, modelUsage = usage)
        }
        selectTab(R.string.stats_tab_models)
        usagePage().scrollToDescendant(hasText("Visual model"))
        ui.onNode(hasText("Visual model") and hasClickAction()).performClick()
        awaitVisualIdle()
        val activeDays = activity.getString(R.string.stats_model_active_days)
        usagePage().scrollToDescendant(hasText(activeDays))
        ui.onNodeWithText(activeDays).assertIsDisplayed()
        val filterTitle = activity.getString(R.string.stats_model_filter_title)
        // Return the whole filter to the viewport before expanding it under the pinned header.
        usagePage().performScrollToIndex(0)
        awaitVisualIdle()
        ui.onNode(hasText(filterTitle) and hasClickAction()).assertIsDisplayed().performClick()
        ui.mainClock.advanceTimeBy(500)
        val preset = activity.getString(R.string.stats_model_filter_preset_today)
        // Keep the expanding filter composed until its options are placed; a lazy scan can recycle it.
        val todayOption = ui.onNode(hasText(preset) and isSelectable())
        ui.waitUntil(5_000) {
            ui.mainClock.advanceTimeByFrame()
            ui.onAllNodes(hasText(preset) and isSelectable()).fetchSemanticsNodes().size == 1
        }
        awaitVisualIdle()
        todayOption.scrollToVisible().assertIsDisplayed().performClick()
        todayOption.assertIsSelected()
        usagePage().scrollToDescendant(hasText("140"))
        ui.onAllNodesWithText("140").onFirst().assertIsDisplayed()
        ui.onAllNodesWithText("400").assertCountEquals(0)
        val clear = activity.getString(R.string.stats_model_filter_clear)
        usagePage().scrollToDescendant(hasText(clear))
        ui.onNodeWithText(clear).performClick()
        usagePage().scrollToDescendant(hasText("400"))
        ui.onAllNodesWithText("400").onFirst().assertIsDisplayed()
        assertEquals(0, fixture.opens.get())
    }

    fun testTabSwitchRetainsModelProjectionFilterAndExpansionWithoutReloading() {
        val today = LocalDate.now()
        fun at(date: LocalDate) = date.atTime(12, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val usage = ModelUsageSnapshot(listOf(ModelUsageProviderUi("retained-provider", "Retained provider", listOf(
            ModelUsageModelUi("retained-model", "Retained model", 300, 100, 2, 2,
                cachedTokens = 60, cacheCreationTokens = 30,
                events = listOf(
                    ModelUsageEvent(at(today), 100, 40, 20, 10, "recent"),
                    ModelUsageEvent(at(today.minusDays(10)), 200, 60, 40, 20, "older"),
                )),
        ))))
        val calls = AtomicInteger()
        show {
            calls.incrementAndGet()
            empty().copy(tokenAccountingAvailable = true, modelUsage = usage)
        }
        selectTab(R.string.stats_tab_models)
        usagePage().scrollToDescendant(hasText("Retained model"))
        ui.onNode(hasText("Retained model") and hasClickAction()).performClick()
        val filterTitle = activity.getString(R.string.stats_model_filter_title)
        // Return the whole filter to the viewport before expanding it under the pinned header.
        usagePage().performScrollToIndex(0)
        awaitVisualIdle()
        ui.onNode(hasText(filterTitle) and hasClickAction()).assertIsDisplayed().performClick()
        ui.mainClock.advanceTimeBy(500)
        val preset = activity.getString(R.string.stats_model_filter_preset_today)
        // Keep the expanding filter composed until its options are placed; a lazy scan can recycle it.
        val todayOption = ui.onNode(hasText(preset) and isSelectable())
        ui.waitUntil(5_000) {
            ui.mainClock.advanceTimeByFrame()
            ui.onAllNodes(hasText(preset) and isSelectable()).fetchSemanticsNodes().size == 1
        }
        awaitVisualIdle()
        todayOption.scrollToVisible().assertIsDisplayed().performClick()
        todayOption.assertIsSelected()
        usagePage().scrollToDescendant(hasTestTag("usage-model-total"))
        ui.onNode(hasText("140") and hasAnyAncestor(hasTestTag("usage-model-total")),
            useUnmergedTree = true).assertIsDisplayed()

        repeat(3) {
            selectTab(R.string.stats_tab_overview)
            node("usage-heatmap").assertExists()
            node("usage-model-pane").assertDoesNotExist()
            val modelsTab = tab(R.string.stats_tab_models)
            usagePage().scrollToDescendant(hasTestTag(modelsTab))
            ui.mainClock.autoAdvance = false
            try {
                node(modelsTab).performClick()
                repeat(4) {
                    ui.mainClock.advanceTimeByFrame()
                    node("usage-loading").assertDoesNotExist()
                    node("usage-model-loading").assertDoesNotExist()
                    node("usage-model-total").assertExists()
                    ui.onNode(hasText("140") and hasAnyAncestor(hasTestTag("usage-model-total")),
                        useUnmergedTree = true).assertExists()
                    ui.onNode(hasText("400") and hasAnyAncestor(hasTestTag("usage-model-total")),
                        useUnmergedTree = true).assertDoesNotExist()
                }
            } finally {
                ui.mainClock.autoAdvance = true
            }
            usagePage().scrollToDescendant(hasTestTag("usage-model-total"))
            ui.onNode(hasText("140") and hasAnyAncestor(hasTestTag("usage-model-total")),
                useUnmergedTree = true).assertIsDisplayed()
            usagePage().scrollToDescendant(hasText("Retained model"))
            val activeDays = activity.getString(R.string.stats_model_active_days)
            usagePage().scrollToDescendant(hasText(activeDays))
            ui.onNodeWithText(activeDays).assertIsDisplayed()
        }
        assertEquals("Switching tabs must not read statistics again", 1, calls.get())
        assertEquals(0, fixture.opens.get())
    }

    fun testModelUsageDoesNotMixUnattributedHistoricalUsageOrShowExplanatoryCopy() {
        show { reported() }
        assertMetric(R.string.stats_page_token_total, "320")
        assertMetric("输入（含缓存）", "250")
        ui.onNodeWithText("已记录请求").assertDoesNotExist()
        selectTab(R.string.stats_tab_models)
        node("usage-model-unattributed").assertDoesNotExist()
        ui.onNodeWithText("历史记录未包含模型和时间信息。").assertDoesNotExist()
        ui.onNodeWithText("历史用量缺少时间信息，已排除在时间筛选结果之外。").assertDoesNotExist()
        usagePage().scrollToDescendant(hasTestTag("usage-model-total"))
        node("usage-model-total").assertIsDisplayed()
        ui.onAllNodesWithText("320").assertCountEquals(0)
        val filter = activity.getString(R.string.stats_model_filter_title)
        usagePage().scrollToDescendant(hasText(filter))
        ui.onNode(hasText(filter) and hasClickAction()).performClick()
        val today = activity.getString(R.string.stats_model_filter_preset_today)
        usagePage().scrollToDescendant(hasText(today) and hasClickAction())
        ui.onNode(hasText(today) and hasClickAction()).performClick()
        node("usage-model-unattributed").assertDoesNotExist()
        val clear = activity.getString(R.string.stats_model_filter_clear)
        usagePage().scrollToDescendant(hasText(clear))
        ui.onNodeWithText(clear).performClick()
        node("usage-model-unattributed").assertDoesNotExist()
        assertEquals(0, fixture.opens.get())
    }

    fun testTopBarAndSystemBackEachReturnOneLevel() {
        val returned = AtomicInteger()
        show(onBack = { returned.incrementAndGet() }) { empty() }
        ui.onNodeWithContentDescription(activity.getString(R.string.action_back)).performClick()
        assertEquals(1, returned.get())
        mainThread { activity.onBackPressedDispatcher.onBackPressed() }
        assertEquals(2, returned.get())
        assertEquals(0, fixture.opens.get())
    }
}
