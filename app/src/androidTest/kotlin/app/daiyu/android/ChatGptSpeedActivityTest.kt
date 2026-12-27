package app.daiyu.android

import android.view.KeyEvent
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.data.model.AppearanceThemeMode
import app.daiyu.android.ui.app.AgentAppTheme
import app.daiyu.android.ui.screens.chat.conversation.*
import top.yukonga.miuix.kmp.theme.MiuixTheme
import kotlin.math.abs
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import app.daiyu.android.delegation.ReasoningEffort
import app.daiyu.android.model.GptSpeedMode
import app.daiyu.android.balance.*
import app.daiyu.android.storage.ProviderRegistry
import kotlinx.coroutines.runBlocking

class ChatGptSpeedActivityTest : WiredActivityTestCase() {
    private val balanceHost = ProviderBalanceRuntimeHost { slot ->
        BalanceRuntime(
            ProviderBalanceStore(object : BalancePersistence {
                private var bytes: ByteArray? = null
                override fun read() = bytes?.clone()
                override fun write(record: ByteArray?) { bytes = record?.clone() }
            }).also { store ->
                store.save(BalanceConfiguration(slot, "https://balance.example.test", "fixture-key",
                    "", "CNY", BalanceOption(enabled = true, apiPath = "/balance", resultPath = "balance")))
            }, BalanceQuery {
                BalanceResult.Available(
                    BalanceMoney("12.34".toBigDecimal(), "CNY"), 1234L)
            })
    }

    override fun createFixture() = RunControlFixture(instrumentation.targetContext, providerBalanceHost = balanceHost).also {
        it.settings.save(it.settings.load().copy(model = "gpt-5"))
        runBlocking { balanceHost.get(ProviderRegistry.PRIMARY).manualRefresh() }
    }

    override fun cleanupFixture() {
        try { super.cleanupFixture() } finally { balanceHost.close() }
    }

    fun testOnlyLatestQueuedModelLabelReadRunsAndLaterRefreshStillReads() {
        val primary = ProviderRegistry.PRIMARY
        val runtime = runBlocking { balanceHost.get(primary) }
        awaitUniqueTag("chat-composer-provider-balance")
        val reads = java.util.concurrent.atomic.AtomicInteger()
        val jobs = mutableListOf<kotlinx.coroutines.Job>()
        fun enqueue() {
            jobs += activity.requestModelLabel(java.util.UUID.randomUUID().toString()) { owner ->
                reads.incrementAndGet()
                fixture.controller.conversationModelEditing(owner)
            }
        }
        mainThread {
            repeat(3) { enqueue() }
            assertNull(invokeHost(activity, "getBalanceRuntime"))
        }
        runBlocking { jobs.forEach { it.join() } }
        assertEquals(1, reads.get())
        mainThread {
            assertSame(runtime, invokeHost(activity, "getBalanceRuntime"))
            enqueue()
        }
        runBlocking { jobs.last().join() }
        assertEquals(2, reads.get())
        mainThread { assertSame(runtime, invokeHost(activity, "getBalanceRuntime")) }
    }

    fun testSpeedReloadRetainsOnlyTheMatchingProviderBalanceBeforeReadBack() {
        val primary = ProviderRegistry.PRIMARY
        val runtime = runBlocking { balanceHost.get(primary) }
        awaitUniqueTag("chat-composer-provider-balance")
        mainThread {
            assertSame(runtime, invokeHost(activity, "getBalanceRuntime"))
            invokeHost(activity, "reloadConfirmedModelLabel", primary)
            assertSame(runtime, invokeHost(activity, "getBalanceRuntime"))
            invokeHost(activity, "reloadConfirmedModelLabel", java.util.UUID.randomUUID().toString())
            assertNull(invokeHost(activity, "getBalanceRuntime"))
        }
        awaitUniqueTag("chat-composer-provider-balance")
        mainThread {
            invokeHost(activity, "refreshConfirmedModelLabel")
            assertSame(runtime, invokeHost(activity, "getBalanceRuntime"))
        }
        awaitUniqueTag("chat-composer-provider-balance")
    }

    private fun awaitSpeed(mode: GptSpeedMode) {
        val label = when (mode) {
            GptSpeedMode.NORMAL -> "标准速度"
            GptSpeedMode.FAST -> "快速速度"
            GptSpeedMode.ULTRA_FAST -> "极速速度"
        }
        try {
            ui.waitUntil(5_000) {
                ui.onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, label),
                    useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
        } catch (timeout: ComposeTimeoutException) {
            val diagnostic = runCatching {
                val persisted = fixture.controller.conversationModelEditing(null).second.settings.requestOptions.speedMode
                val composer = ui.runOnUiThread { (invokeHost(activity, "getChatState") as ChatScreenState).composer }
                val tags = listOf("chat-reasoning", "chat-thinking-speed")
                val nodes = tags.associateWith { tag -> ui.onAllNodesWithTag(tag, useUnmergedTree = true)
                    .fetchSemanticsNodes().map { node ->
                        val config = node.config
                        val labelKey = SemanticsProperties.StateDescription
                        "${if (config.contains(labelKey)) config[labelKey] else null}@${node.boundsInRoot}," +
                            "longClick=${config.contains(androidx.compose.ui.semantics.SemanticsActions.OnLongClick)}"
                    } }
                "persisted=$persisted rendered=${composer.gptSpeedMode} enabled=${composer.gptSpeedEnabled} controls=$nodes"
            }.getOrElse { "diagnostic unavailable: ${it.javaClass.simpleName}" }
            throw AssertionError("Speed ${mode.name} was not displayed: $diagnostic", timeout)
        }
        assertEquals(mode, fixture.controller.conversationModelEditing(null).second.settings.requestOptions.speedMode)
    }

    private fun measuredPopupTextLayout(result: androidx.compose.ui.text.TextLayoutResult): androidx.compose.ui.text.TextLayoutResult {
        val input = result.layoutInput
        return androidx.compose.ui.text.TextMeasurer(input.fontFamilyResolver, input.density, input.layoutDirection, cacheSize = 0)
            .measure(text = input.text, style = input.style, overflow = input.overflow, softWrap = input.softWrap,
                maxLines = input.maxLines, placeholders = input.placeholders,
                constraints = androidx.compose.ui.unit.Constraints.fixed(result.size.width, result.size.height))
    }

    fun testLongPressAndPopupClickSharePersistedCycleWithoutChangingDepthOrDraft() {
        setDraft("speed keeps draft")
        fixture.controller.reasoningPreference.set(null, ReasoningEffort.HIGH)
        ui.waitUntil(5_000) {
            ui.onAllNodesWithTag("chat-reasoning").fetchSemanticsNodes().any {
                it.config.contains(androidx.compose.ui.semantics.SemanticsActions.OnLongClick)
            }
        }
        node("chat-reasoning").performTouchInput { longClick() }
        awaitSpeed(GptSpeedMode.FAST)
        ui.onNodeWithText("调整思考深度").assertDoesNotExist()
        awaitNodeTouchReady(node("chat-reasoning"))
        node("chat-reasoning").performClick()
        awaitDialogEnter(node("chat-thinking-speed"))
        awaitNodeTouchReady(node("chat-thinking-speed"))
        node("chat-thinking-speed").performClick()
        awaitSpeed(GptSpeedMode.ULTRA_FAST)
        node("chat-thinking-value").assertTextEquals("高")
        awaitNodeTouchReady(node("chat-thinking-speed"))
        node("chat-thinking-speed").performClick()
        awaitSpeed(GptSpeedMode.NORMAL)
        assertEquals(ReasoningEffort.HIGH, fixture.controller.reasoningPreference.snapshot(null))
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        assertDraft("speed keeps draft")
        assertEquals(0, fixture.opens.get())
    }

    fun testPopupLargerIconAndValueRetainSliderAndReopeningDoesNotWriteSpeed() {
        node("chat-reasoning").performClick()
        node("chat-thinking-speed").assertWidthIsEqualTo(48.dp).assertHeightIsEqualTo(48.dp)
        ui.onNodeWithTag("chat-thinking-speed-icon", useUnmergedTree = true)
            .assertWidthIsEqualTo(36.dp).assertHeightIsEqualTo(36.dp)
        node("thinking-depth-slider").assertHeightIsEqualTo(28.dp)
        awaitDialogEnter(node("chat-thinking-title"))
        val title = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        node("chat-thinking-title").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) {
            assertTrue(it(title))
        }
        assertEquals(20f, title.single().layoutInput.style.fontSize.value, .001f)
        assertEquals(28f, title.single().layoutInput.style.lineHeight.value, .001f)
        val titleSemantics = title.single()
        val layout = measuredPopupTextLayout(titleSemantics)
        assertEquals(titleSemantics.size, layout.size)
        assertTrue("a one-pixel title must still report overflow", measuredPopupTextLayout(
            titleSemantics.copy(size = androidx.compose.ui.unit.IntSize(1, titleSemantics.size.height))).hasVisualOverflow)
        assertFalse("title size=${layout.size} constraints=${layout.layoutInput.constraints} " +
            "lines=${layout.lineCount} widthOverflow=${layout.didOverflowWidth} heightOverflow=${layout.didOverflowHeight} " +
            "bounds=${node("chat-thinking-title").fetchSemanticsNode().boundsInRoot}", layout.hasVisualOverflow)
        val values = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        node("chat-thinking-value").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) {
            assertTrue(it(values))
        }
        val valueSemantics = values.single()
        val value = measuredPopupTextLayout(valueSemantics)
        assertEquals(valueSemantics.size, value.size)
        assertEquals(22f, value.layoutInput.style.fontSize.value, .001f)
        assertEquals(30f, value.layoutInput.style.lineHeight.value, .001f)
        assertFalse(value.hasVisualOverflow)
        val iconBounds = ui.onNodeWithTag("chat-thinking-speed-icon", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val textSize = value.layoutInput.style.fontSize.value * value.layoutInput.density.fontScale * value.layoutInput.density.density
        assertTrue("Thinking icon must be larger than the selected value text", iconBounds.height > textSize)
        val sliderBounds = node("thinking-depth-slider").fetchSemanticsNode().boundsInRoot
        val titleBounds = node("chat-thinking-title").fetchSemanticsNode().boundsInRoot
        assertEquals("Slider keeps the existing content width", titleBounds.width, sliderBounds.width, 1f)
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        node("chat-reasoning").performClick()
        assertNull(fixture.controller.conversationModelEditing(null).second.settings.requestOptions.speedMode)
        assertEquals(0, fixture.opens.get())
    }
    fun testPendingSpeedSaveKeepsChatViewportStableForEveryMode() {
        setDraft("speed keeps viewport")
        dismissIme()
        ui.waitUntil(5_000) {
            ui.onAllNodesWithTag("chat-reasoning").fetchSemanticsNodes().any {
                it.config.contains(androidx.compose.ui.semantics.SemanticsActions.OnLongClick)
            }
        }
        val expectedContextLabel = fixture.controller.cloudContextUsage(null).label()
        for (mode in listOf(GptSpeedMode.FAST, GptSpeedMode.ULTRA_FAST, GptSpeedMode.NORMAL)) {
            ui.waitUntil(5_000) {
                ui.onAllNodes(hasTestTag("chat-context-label") and hasText(expectedContextLabel),
                    useUnmergedTree = true).fetchSemanticsNodes().size == 1
            }
            awaitImeFrame(node("chat-draft"), visible = false)
            val beforeModelRevision = ui.runOnIdle { invokeHost(activity, "getContextModelRevision") as Long }
            val beforeMessages = node("chat-messages").fetchSemanticsNode().boundsInRoot
            val beforeComposer = node("chat-composer-surface").fetchSemanticsNode().boundsInRoot
            val stableTags = listOf("chat-model", "chat-context", "chat-send", "chat-composer-provider-balance")
            val beforeControls = stableTags.associateWith { node(it).captureToImage() }
            val entered = java.util.concurrent.CountDownLatch(1)
            val release = java.util.concurrent.CountDownLatch(1)
            val failure = java.util.concurrent.atomic.AtomicReference<Throwable?>()
            val holder = Thread {
                try { fixture.settings.modelCatalog.configurationChange {
                    entered.countDown()
                    check(release.await(60, java.util.concurrent.TimeUnit.SECONDS))
                } } catch (problem: Throwable) { failure.set(problem) }
            }.apply { start() }
            try {
                assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
                node("chat-reasoning").performTouchInput { longClick() }
                mainThread { assertTrue(fixture.controller.dataBusy) }
                node("chat-draft").assertIsNotEnabled()
                node("chat-model").assertIsNotEnabled()
                node("chat-send").assertIsNotEnabled()
                repeat(3) {
                    ui.mainClock.advanceTimeByFrame()
                    stableTags.forEach { tag -> assertSamePixels(tag, beforeControls.getValue(tag), node(tag).captureToImage()) }
                }
                node("chat-status").assertDoesNotExist()
                val pendingMessages = node("chat-messages").fetchSemanticsNode().boundsInRoot
                val pendingComposer = node("chat-composer-surface").fetchSemanticsNode().boundsInRoot
                assertEquals(beforeMessages.top, pendingMessages.top, 1f)
                assertEquals(beforeMessages.bottom, pendingMessages.bottom, 1f)
                assertEquals(beforeComposer.top, pendingComposer.top, 1f)
            } finally {
                release.countDown()
                holder.join(10_000)
            }
            assertFalse(holder.isAlive)
            failure.get()?.let { throw it }
            awaitSpeed(mode)
            ui.waitUntil(5_000) {
                ui.runOnIdle { (invokeHost(activity, "getContextModelRevision") as Long) > beforeModelRevision }
            }
            node("chat-status").assertDoesNotExist()
            node("chat-composer-provider-balance").assertIsDisplayed()
            assertEquals("12.34", balanceHost.cached(ProviderRegistry.PRIMARY)
                ?.state?.value?.amountValue?.toPlainString())
            assertSamePixels("chat-composer-provider-balance", beforeControls.getValue("chat-composer-provider-balance"),
                node("chat-composer-provider-balance").captureToImage())
            val afterMessages = node("chat-messages").fetchSemanticsNode().boundsInRoot
            assertEquals(beforeMessages.top, afterMessages.top, 1f)
            assertEquals(beforeMessages.bottom, afterMessages.bottom, 1f)
            assertDraft("speed keeps viewport")
        }
        assertEquals(0, fixture.opens.get())
    }

    fun testSpeedSavingKeepsColorsButNotActionsInBothThemesAndEmptyDraft() {
        val reference = "文件引用（未读取）：content://documents/document/image%3A100"
        for (dark in listOf(false, true)) {
            val state = mutableStateOf(ComposerUi(modelLabel = "gpt-5", gptSpeedMode = GptSpeedMode.NORMAL,
                gptSpeedEnabled = true))
            var actions = 0
            mainThread { activity.setContent {
                AgentAppTheme(AppearanceSettings(themeMode = if (dark) AppearanceThemeMode.DARK else AppearanceThemeMode.LIGHT),
                    applyInterfaceScale = false) {
                    ChatMenuLayer(Modifier.fillMaxSize().background(MiuixTheme.colorScheme.background)) {
                        ChatComposer(state.value, ChatScreenActions(onSend = { actions++ }, onAttach = { actions++ },
                            onModelClick = { actions++ }, onOpenReasoning = { actions++ }, onCycleGptSpeed = { actions++ },
                            onTextChange = { actions++ }, onProjectedDraftEdit = { _, _, _, _ -> actions++; true }),
                            Modifier.requiredWidth(320.dp))
                    }
                }
            } }
            for (raw in listOf("", "draft\n$reference")) {
                mainThread { state.value = state.value.copy(text = raw, enabled = true, gptSpeedSaving = false) }
                ui.waitForIdle()
                val tags = listOf("chat-model", "chat-context", "chat-send") +
                    if (raw.isEmpty()) emptyList() else listOf("chat-reference-remove:0")
                val before = tags.associateWith { node(it).captureToImage() }
                val attachment = ui.onNodeWithContentDescription("附件")
                val beforeAttachment = attachment.captureToImage()
                if (raw.isEmpty()) node("chat-send").assertIsNotEnabled() else node("chat-send").assertIsEnabled()
                mainThread { state.value = state.value.copy(enabled = false, gptSpeedSaving = true, gptSpeedEnabled = false) }
                ui.waitForIdle()
                node("chat-draft").assertIsNotEnabled()
                node("chat-model").assertIsNotEnabled()
                node("chat-reasoning").assertIsNotEnabled()
                node("chat-send").assertIsNotEnabled()
                attachment.assertIsNotEnabled()
                repeat(3) {
                    ui.mainClock.advanceTimeByFrame()
                    tags.forEach { tag -> assertSamePixels(tag, before.getValue(tag), node(tag).captureToImage()) }
                    assertSamePixels("attachment", beforeAttachment, attachment.captureToImage())
                }
                node("chat-send").performTouchInput { click() }
                node("chat-model").performTouchInput { click() }
                node("chat-reasoning").performTouchInput { longClick() }
                attachment.performTouchInput { click() }
                if (raw.isNotEmpty()) {
                    node("chat-reference-remove:0").assertIsNotEnabled().performTouchInput { click() }
                }
                assertEquals(0, actions)
                assertEquals(raw, state.value.text)
                mainThread { state.value = state.value.copy(gptSpeedSaving = false) }
                ui.waitForIdle()
                val ordinaryDisabled = node("chat-model").captureToImage()
                assertTrue("ordinary disabled model must still dim", pixelsDiffer(before.getValue("chat-model"), ordinaryDisabled))
                node("chat-draft").assertIsNotEnabled()
            }
        }
    }

    private fun pixelsDiffer(before: ImageBitmap, after: ImageBitmap): Boolean {
        assertEquals(before.width, after.width)
        assertEquals(before.height, after.height)
        val first = before.toPixelMap()
        val second = after.toPixelMap()
        for (y in 0 until before.height) for (x in 0 until before.width) {
            val a = first[x, y]
            val b = second[x, y]
            if (abs(a.red - b.red) > .02f || abs(a.green - b.green) > .02f ||
                abs(a.blue - b.blue) > .02f || abs(a.alpha - b.alpha) > .02f) return true
        }
        return false
    }

    private fun assertSamePixels(label: String, before: ImageBitmap, after: ImageBitmap) {
        assertFalse("$label must not dim during a speed save", pixelsDiffer(before, after))
    }

}
