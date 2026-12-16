package app.daiyu.android

import android.content.res.Configuration
import android.view.ViewTreeObserver
import androidx.activity.compose.setContent
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.test.platform.graphics.HardwareRendererCompat
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.data.model.AppearanceThemeMode
import app.daiyu.android.ui.app.AgentAppTheme
import app.daiyu.android.ui.components.AssistantDisplay
import app.daiyu.android.ui.components.ConversationSidePaneScaffold
import app.daiyu.android.ui.model.ConversationFolderUi
import app.daiyu.android.ui.model.ConversationModeUi
import app.daiyu.android.ui.model.ConversationPaneUiState
import app.daiyu.android.ui.model.ConversationSummaryUi
import app.daiyu.android.ui.screens.chat.conversation.ChatScreenActions
import app.daiyu.android.ui.screens.chat.conversation.ChatScreenState
import app.daiyu.android.ui.screens.chat.conversation.ChatScrollRequest
import app.daiyu.android.ui.screens.chat.conversation.ChatTurnUi
import app.daiyu.android.ui.screens.chat.conversation.ComposerUi
import app.daiyu.android.ui.screens.chat.conversation.DaiyuChatScreen
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ConversationPaneVisualTest : WiredActivityTestCase() {
    private val density = AtomicReference<Density>()
    private val menuSafeInsets = AtomicReference<Rect>()
    private var action: String? = null
    private var generation = 0
    private val conversations = listOf(
        ConversationSummaryUi("pinned", "Pinned run", "", "", mode = ConversationModeUi.Chat,
            isPinned = true, isActiveRun = true),
        ConversationSummaryUi("first", "First chat", "", "", mode = ConversationModeUi.Chat,
            hasCompletionMarker = true, isToday = true),
        ConversationSummaryUi("second", "Second chat", "", "", mode = ConversationModeUi.Chat, isToday = true),
    )

    private fun show(scale: Float = 1f, dark: Boolean = false, fontScale: Float = .9f, compact: Boolean = false,
        loaded: Boolean = true, rows: List<ConversationSummaryUi> = conversations, query: String = "",
        blurEnabled: Boolean = true, initiallyVisible: Boolean = true,
        orientation: Int? = null, maxHeight: Dp? = null,
        content: @Composable () -> Unit = { Box(Modifier.fillMaxSize()) }) {
        action = null
        val renderGeneration = ++generation
        mainThread {
            activity.setContent {
                key(renderGeneration) {
                    val platform = LocalDensity.current
                    val platformConfig = LocalConfiguration.current
                    val configuration = remember(platformConfig, orientation) {
                        if (orientation == null) platformConfig
                        else Configuration(platformConfig).also { it.orientation = orientation }
                    }
                    CompositionLocalProvider(LocalDensity provides Density(platform.density, fontScale),
                        LocalConfiguration provides configuration) {
                        AgentAppTheme(AppearanceSettings(interfaceScale = scale, blurEnabled = blurEnabled,
                            themeMode = if (dark) AppearanceThemeMode.DARK else AppearanceThemeMode.LIGHT),
                            applyInterfaceScale = true) {
                            density.set(LocalDensity.current)
                            val insets = WindowInsets.safeDrawing.union(WindowInsets.ime)
                            val layoutDirection = LocalLayoutDirection.current
                            menuSafeInsets.set(Rect(
                                insets.getLeft(LocalDensity.current, layoutDirection).toFloat(),
                                insets.getTop(LocalDensity.current).toFloat(),
                                insets.getRight(LocalDensity.current, layoutDirection).toFloat(),
                                insets.getBottom(LocalDensity.current).toFloat(),
                            ))
                            var visible by remember { mutableStateOf(initiallyVisible) }
                            var state by remember { mutableStateOf(ConversationPaneUiState(
                                conversations = rows, selectedConversationId = "first", searchQuery = query,
                                folders = listOf(ConversationFolderUi("design", "设计")),
                                historyConversations = rows, conversationsLoaded = loaded,
                            )) }
                            ConversationSidePaneScaffold(
                                controlsState = app.daiyu.android.ui.components.rememberConversationDrawerControlsState(),
                                state = state, visible = visible, backHandlerEnabled = true,
                                onOpen = { visible = true }, onDismiss = { visible = false },
                                onSearchChange = { state = state.copy(searchQuery = it) },
                                onConversationSelected = { action = "conversation:$it" },
                                onConversationRename = { action = "rename:${it.id}" },
                                onConversationDelete = { action = "delete:${it.id}" },
                                onNewConversation = { action = "new" },
                                onSelectFolder = { action = "folder:$it"; state = state.copy(selectedFolderId = it) },
                                onCreateFolder = { action = "create-folder:$it" },
                                assistants = listOf(AssistantDisplay("assistant-a", "Drawer assistant")),
                                selectedAssistantId = "assistant-a",
                                onSelectAssistant = {}, onEditAssistant = {},
                                onOpenAssistants = { action = "assistants" },
                                onOpenSettings = { action = "settings" },
                                onOpenModelProviders = { action = "models" },
                                onOpenUsageStats = { action = "usage" },
                                onOpenSkills = { action = "skills" },
                                onOpenPermissions = { action = "permissions" },
                                modifier = Modifier.testTag("drawer-host")
                                    .then(if (compact) Modifier.widthIn(max = 320.dp) else Modifier)
                                    .then(if (maxHeight != null) Modifier.heightIn(max = maxHeight) else Modifier),
                            ) { content() }
                        }
                    }
                }
            }
        }
        ui.waitForIdle()
    }

    fun testRealOpenedDrawerKeepsPositionAcrossPauseResume() = assertRealDrawerResume(home = false)

    fun testRealOpenedDrawerKeepsPositionAcrossHomeResume() = assertRealDrawerResume(home = true)

    private fun assertRealDrawerResume(home: Boolean) {
        val original = activity
        val task = original.taskId
        val drawingWasEnabled = HardwareRendererCompat.isDrawingEnabled()
        val oldAutoAdvance = ui.mainClock.autoAdvance
        if (!drawingWasEnabled) HardwareRendererCompat.setDrawingEnabled(true)
        val view = original.window.decorView
        var armed = false
        var resumeEpoch = 0
        data class Frame(val kind: String, val epoch: Int, val lifecycle: Lifecycle.State,
            val placed: Boolean, val attached: Boolean, val open: Boolean, val x: Float, val width: Int,
            val projectedWidth: Float, val rootWidth: Int)
        val frames = mutableListOf<Frame>()
        var samplingFailure: Throwable? = null
        var sample: ((String) -> Unit)? = null
        val draw = ViewTreeObserver.OnDrawListener { if (armed) sample?.invoke("draw") }
        val layout = ViewTreeObserver.OnGlobalLayoutListener { if (armed) sample?.invoke("layout") }
        val lifecycle = LifecycleEventObserver { _, event ->
            if (armed) {
                if (event == Lifecycle.Event.ON_RESUME) resumeEpoch++
                sample?.invoke(event.name)
            }
        }
        fun drawFrame() {
            val latch = CountDownLatch(1)
            val listener = ViewTreeObserver.OnDrawListener { latch.countDown() }
            try {
                ui.mainClock.advanceTimeByFrame()
                instrumentation.runOnMainSync {
                    view.viewTreeObserver.addOnDrawListener(listener)
                    view.invalidate()
                }
                assertTrue("Each sampled Compose frame needs a native draw", latch.await(5, TimeUnit.SECONDS))
            } finally {
                instrumentation.runOnMainSync { view.viewTreeObserver.removeOnDrawListener(listener) }
            }
        }
        try {
            dismissIme()
            mainThread { invokeHost(original, "openSidebar") }
            val drawerNode = node("conversation-drawer").assertIsDisplayed().fetchSemanticsNode()
            val originalNodeId = drawerNode.id
            sample = { kind ->
                try {
                    val coordinates = drawerNode.layoutInfo.coordinates
                    val placed = drawerNode.layoutInfo.isPlaced
                    val attached = coordinates.isAttached
                    val position = if (placed && attached) coordinates.positionInRoot() else Offset(Float.NaN, Float.NaN)
                    val right = if (placed && attached) coordinates.localToRoot(Offset(coordinates.size.width.toFloat(), 0f))
                        else Offset(Float.NaN, Float.NaN)
                    val root = if (placed && attached) generateSequence(coordinates) { it.parentLayoutCoordinates }.last() else null
                    frames += Frame(kind, resumeEpoch, original.lifecycle.currentState, placed, attached,
                        invokeHost(original, "getSidebarVisible") as Boolean, position.x,
                        if (placed && attached) coordinates.size.width else 0, right.x - position.x, root?.size?.width ?: 0)
                } catch (failure: Throwable) { samplingFailure = failure }
            }
            instrumentation.runOnMainSync {
                view.viewTreeObserver.addOnDrawListener(draw)
                view.viewTreeObserver.addOnGlobalLayoutListener(layout)
                original.lifecycle.addObserver(lifecycle)
            }
            ui.mainClock.autoAdvance = false
            // Two open returns plus an explicitly closed control; never replace Main's content.
            for (open in listOf(true, true, false)) {
                if (!open) mainThread { invokeHost(original, "dismissSidebar") }
                repeat(3) { drawFrame() }
                instrumentation.runOnMainSync { frames.clear(); sample!!.invoke("baseline"); armed = true }
                val baseline = frames.first()
                assertEquals(open, baseline.open)
                assertTrue("home=$home open=$open baseline=$baseline must be attached", baseline.attached)
                if (open) {
                    assertTrue("Opened drawer must be placed: $baseline", baseline.placed)
                    assertTrue("Baseline geometry must be finite", baseline.x.isFinite() && baseline.projectedWidth.isFinite())
                } else assertFalse("Closed control must no longer place the drawer: $baseline", baseline.placed)
                val expectedEpoch = resumeEpoch + if (home) 2 else 1
                if (home) {
                    // Consume the inactive composition before STOP suspends its frame clock.
                    realPauseResumeWithPausedFrames(original, whilePaused = { repeat(3) { drawFrame() } })
                    assertTrue(instrumentation.uiAutomation.performGlobalAction(
                        android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME))
                    awaitControl("original drawer host stopped after HOME") {
                        !original.isDestroyed && original.lifecycle.currentState == Lifecycle.State.CREATED
                    }
                    restoreOriginalHost(original)
                    awaitHostWindowFocus(original)
                } else realPauseResumeWithPausedFrames(original, whilePaused = {
                    // Do not conflate PAUSE and RESUME while the Compose clock is frozen.
                    repeat(3) { drawFrame() }
                })
                // The observers were armed before pause; drive every remaining animation frame.
                repeat(32) { drawFrame() }
                mainThread {
                    armed = false
                    samplingFailure?.let { throw it }
                    assertTrue("Must capture resumed native draws, not only a stable end node",
                        frames.any { it.kind == "draw" && it.epoch == expectedEpoch && it.lifecycle == Lifecycle.State.RESUMED })
                    frames.forEachIndexed { index, frame ->
                        val message = "home=$home sample=$index baseline=$baseline frame=$frame"
                        assertTrue(message, frame.attached)
                        assertEquals(message, baseline.placed, frame.placed)
                        assertEquals(message, open, frame.open)
                        if (open) {
                            assertTrue(message, frame.x.isFinite() && frame.projectedWidth.isFinite())
                            assertEquals(message, baseline.x, frame.x, .03f)
                            assertEquals(message, baseline.width, frame.width)
                            assertEquals(message, baseline.projectedWidth, frame.projectedWidth, .03f)
                            assertEquals(message, baseline.rootWidth, frame.rootWidth)
                        }
                    }
                    assertEquals(task, original.taskId)
                    assertFalse(original.isDestroyed || original.isFinishing)
                }
                assertEquals(originalNodeId, node("conversation-drawer").fetchSemanticsNode().id)
            }
        } finally {
            instrumentation.runOnMainSync {
                armed = false
                original.lifecycle.removeObserver(lifecycle)
                view.viewTreeObserver.removeOnDrawListener(draw)
                view.viewTreeObserver.removeOnGlobalLayoutListener(layout)
            }
            ui.mainClock.autoAdvance = oldAutoAdvance
            if (!drawingWasEnabled) HardwareRendererCompat.setDrawingEnabled(false)
        }
    }

    fun testEmptyChatSwipesOpenDrawerWithoutCancellingInitialBottomPlacement() {
        for (request in listOf(null, ChatScrollRequest(1))) {
            var turns by mutableStateOf<List<ChatTurnUi>>(emptyList())
            var sends = 0
            show(initiallyVisible = false) {
                DaiyuChatScreen(
                    ChatScreenState(title = "空会话", turns = turns, conversationKey = "empty-swipe",
                        composer = ComposerUi(text = "保留草稿"), scrollRequest = request),
                    ChatScreenActions(onSend = { sends++ }),
                )
            }
            node("drawer-list").assertIsNotDisplayed()
            node("drawer-host").performTouchInput { click(Offset(width * .5f, height * .5f)) }
            node("drawer-host").performTouchInput {
                swipe(Offset(width * .5f, height * .65f), Offset(width * .5f, height * .3f), 350)
            }
            node("drawer-list").assertIsNotDisplayed()
            node("drawer-host").performTouchInput {
                swipe(Offset(width * .85f, height * .5f), Offset(width * .15f, height * .5f), 350)
            }
            node("drawer-list").assertIsNotDisplayed()
            node("drawer-host").performTouchInput {
                swipe(Offset(width * .15f, height * .5f), Offset(width * .9f, height * .5f), 350)
            }
            node("drawer-list").assertIsDisplayed()
            node("drawer-host").performTouchInput { click(Offset(width * .98f, height * .5f)) }
            node("drawer-list").assertIsNotDisplayed()
            node("chat-draft").assertTextEquals("保留草稿")
            assertEquals(0, sends)

            mainThread { turns = List(60) { ChatTurnUi.User("swipe-$it", "swipe row $it") } }
            ui.waitForIdle()
            ui.onNodeWithText("swipe row 59").assertIsDisplayed()
            ui.onNodeWithText("swipe row 0").assertIsNotDisplayed()
            node("drawer-host").performTouchInput {
                swipe(Offset(width * .15f, height * .5f), Offset(width * .9f, height * .5f), 350)
            }
            node("drawer-list").assertIsDisplayed()
            node("drawer-host").performTouchInput { click(Offset(width * .98f, height * .5f)) }
            node("drawer-list").assertIsNotDisplayed()
            node("chat-draft").assertTextEquals("保留草稿")
            assertEquals(0, sends)
        }
        assertEquals(0, fixture.opens.get())
    }

    fun testDrawerKeepsExposedContentUndimmedAndUnblurredInBothThemes() {
        for (dark in listOf(false, true)) for (blurEnabled in listOf(false, true)) {
            for (open in listOf(false, true)) {
                show(dark = dark, compact = true, blurEnabled = blurEnabled, initiallyVisible = open) {
                    Canvas(Modifier.fillMaxSize()) {
                        val boundary = (size.height / 2).toInt().toFloat()
                        drawRect(Color.White)
                        drawRect(Color.Black, topLeft = Offset(0f, boundary),
                            size = Size(size.width, size.height - boundary))
                    }
                }
                val pixels = node("drawer-host").captureToImage().toPixelMap()
                val x = pixels.width - (12 * density.get().density).toInt()
                val boundary = pixels.height / 2
                for ((expected, y) in listOf(Color.White to boundary - 1, Color.Black to boundary)) {
                    val actual = pixels[x, y]
                    val label = "dark=$dark blur=$blurEnabled open=$open y=$y"
                    assertEquals(label, expected.red, actual.red, .015f)
                    assertEquals(label, expected.green, actual.green, .015f)
                    assertEquals(label, expected.blue, actual.blue, .015f)
                }
                assertNull(action)
            }
        }
        assertEquals(0, fixture.opens.get())
    }

    fun testLightDrawerSeparatesWhiteChatWithoutLeavingShadowWhenClosed() {
        for (open in listOf(true, false)) {
            show(compact = true, initiallyVisible = open) {
                Canvas(Modifier.fillMaxSize()) { drawRect(Color.White) }
            }
            val host = bounds("drawer-host")
            val pixels = node("drawer-host").captureToImage().toPixelMap()
            val d = density.get().density
            val y = pixels.height / 2
            if (open) {
                val edge = (bounds("conversation-drawer").right - host.left).toInt()
                val line = pixels[edge - 1, y]
                val expected = Color(0xFFD6D0E0)
                assertEquals(expected.red, line.red, .015f)
                assertEquals(expected.green, line.green, .015f)
                assertEquals(expected.blue, line.blue, .015f)
                val near = pixels[edge + (2 * d).toInt(), y]
                val far = pixels[edge + (40 * d).toInt(), y]
                assertTrue("Expected a short soft shadow: $near to $far", near.red in 0.78f..0.96f && far.red > .985f)
                val search = bounds("drawer-search")
                val outline = pixels[(search.center.x - host.left).toInt(), (search.top - host.top).toInt()]
                assertEquals(Color(0xFFE0DCE9).red, outline.red, .015f)
                assertEquals(Color(0xFFE0DCE9).green, outline.green, .015f)
                assertEquals(Color(0xFFE0DCE9).blue, outline.blue, .015f)
            } else {
                for (x in 0 until (24 * d).toInt()) assertEquals("Closed shadow at $x", Color.White, pixels[x, y])
            }
        }
    }

    fun testFolderNameUsesInsetRoundedFieldAndPlaceholderWithoutChangingSaveOrCancel() {
        for (dark in listOf(false, true)) for (scale in listOf(1f, .8f)) {
            show(scale, dark)
            node("drawer-folder-new").scrollToVisible().performClick()
            node("chat-selection-sheet").assertIsDisplayed()
            ui.onNode(hasContentDescription("关闭") and
                hasAnyAncestor(hasTestTag("chat-selection-sheet")), useUnmergedTree = true).assertDoesNotExist()
            val field = node("folder-name-input").assertHeightIsEqualTo(48.dp)
            val bounds = field.fetchSemanticsNode().boundsInRoot
            val cancel = node("folder-name-cancel").fetchSemanticsNode().boundsInRoot
            val save = node("folder-name-save").assertIsNotEnabled().fetchSemanticsNode().boundsInRoot
            assertEquals(9f, dp(bounds.left - cancel.left), dp(1f) + .01f)
            assertEquals(9f, dp(save.right - bounds.right), dp(1f) + .01f)
            ui.onNode(hasText(text(R.string.drawer_folder_name)) and
                hasAnyAncestor(hasTestTag("folder-name-input")), useUnmergedTree = true).assertIsDisplayed()
            field.performSemanticsAction(SemanticsActions.SetText) { assertTrue(it(AnnotatedString("项目资料"))) }
                .assertEditableText("项目资料")
            ui.onNodeWithText(text(R.string.drawer_folder_name), useUnmergedTree = true).assertDoesNotExist()
            node("folder-name-save").assertIsEnabled().performClick()
            assertEquals("create-folder:项目资料", action)
            node("folder-name-input").assertDoesNotExist()
            action = null
            node("drawer-folder-new").scrollToVisible().performClick()
            node("folder-name-input").assertEditableText("")
            node("folder-name-cancel").performClick()
            assertNull(action)
        }
    }

    private fun text(id: Int) = instrumentation.targetContext.getString(id)
    private fun bounds(tag: String) = ui.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
    private fun dp(px: Float) = px / density.get().density
    private fun layout(text: String): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        ui.onNodeWithText(text, useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(results)) }
        return results.single()
    }
    private fun assertType(text: String, size: TextUnit, lineHeight: TextUnit) {
        val input = layout(text).layoutInput
        assertEquals(size, input.style.fontSize)
        assertEquals(lineHeight, input.style.lineHeight)
        assertEquals(.9f, input.density.fontScale, .001f)
    }

    fun testDrawerGroupsDifferentTimesUnderOneLocalDateAndFiltersEmptyDays() {
        val date = LocalDate.of(2026, 10, 26)
        val previous = date.minusDays(1)
        val zone = ZoneId.systemDefault()
        val rows = listOf(
            ConversationSummaryUi("day-new", "match new", "", "2026/10/26 20:34",
                updatedAtMillis = date.atTime(20, 34).atZone(zone).toInstant().toEpochMilli(), mode = ConversationModeUi.Chat),
            ConversationSummaryUi("day-old", "match old", "", "2026/10/26 08:14",
                updatedAtMillis = date.atTime(8, 14).atZone(zone).toInstant().toEpochMilli(), mode = ConversationModeUi.Chat),
            ConversationSummaryUi("previous-day", "other", "", "2026/10/25 22:10",
                updatedAtMillis = previous.atTime(22, 10).atZone(zone).toInstant().toEpochMilli(), mode = ConversationModeUi.Chat),
        )
        val heading = "drawer-heading:section-Dated(date=$date)"
        val olderHeading = "drawer-heading:section-Dated(date=$previous)"
        for (dark in listOf(false, true)) {
            show(dark = dark, rows = rows)
            ui.onAllNodesWithTag(heading, useUnmergedTree = true).assertCountEquals(1)
            node(heading).assertIsDisplayed().assertTextEquals(date.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.SHORT)))
            assertTrue(bounds(heading).bottom <= bounds("drawer-conversation:day-new").top)
            assertTrue(bounds("drawer-conversation:day-new").bottom <= bounds("drawer-conversation:day-old").top)
            assertTrue(bounds("drawer-conversation:day-old").bottom <= bounds(olderHeading).top)
            node("drawer-conversation:previous-day").assertIsDisplayed()
            rows.forEach { ui.onNodeWithText(it.timeLabel).assertDoesNotExist() }
            node("drawer-conversation:day-old").performClick()
            assertEquals("conversation:day-old", action)
            show(dark = dark, rows = rows, query = "match")
            ui.onAllNodesWithTag(heading, useUnmergedTree = true).assertCountEquals(1)
            node("drawer-conversation:day-new").assertIsDisplayed()
            node("drawer-conversation:day-old").assertIsDisplayed()
            node(olderHeading).assertDoesNotExist()
            node("drawer-conversation:previous-day").assertDoesNotExist()
        }
        assertEquals(0, fixture.opens.get())
    }

    fun testEmptyAndSearchMessagesRequireACompletedSnapshot() {
        for (dark in listOf(false, true)) {
            show(dark = dark, loaded = false, rows = emptyList())
            ui.onNodeWithText(text(R.string.conversation_empty)).assertDoesNotExist()
            ui.onNodeWithText(text(R.string.conversation_no_results)).assertDoesNotExist()
            show(dark = dark, loaded = false, rows = emptyList(), query = "not-loaded")
            ui.onNodeWithText(text(R.string.conversation_empty)).assertDoesNotExist()
            ui.onNodeWithText(text(R.string.conversation_no_results)).assertDoesNotExist()
            show(dark = dark, rows = emptyList())
            ui.onNodeWithText(text(R.string.conversation_empty)).assertIsDisplayed()
            show(dark = dark, query = "no matching conversation")
            ui.onNodeWithText(text(R.string.conversation_no_results)).assertIsDisplayed()
            show(dark = dark)
            node("drawer-conversation:first").assertIsDisplayed()
        }
        assertEquals(0, fixture.opens.get())
    }

    fun testDrawerKeepsReadableGeometryAcrossThemesAndInterfaceScales() {
        for (dark in listOf(false, true)) for (scale in listOf(1f, .8f)) {
            show(scale, dark)
            val drawer = bounds("conversation-drawer")
            val search = bounds("drawer-search")
            val newChat = bounds("drawer-new")
            val manage = bounds("drawer-manage")
            val folders = bounds("drawer-folder-unfiled")
            val list = bounds("drawer-list")
            val pinned = bounds("drawer-conversation:pinned")
            val first = bounds("drawer-conversation:first")
            val second = bounds("drawer-conversation:second")
            val pinnedHeading = bounds("drawer-heading:section-Pinned")
            val todayHeading = bounds("drawer-heading:section-Today")
            assertEquals(minOf(dp(bounds("drawer-host").width) * .78f, 320f), dp(drawer.width), .7f)
            assertEquals(14f, dp(search.left - drawer.left), .6f)
            assertEquals(15f, dp(drawer.right - search.right), .6f)
            assertEquals(44f, dp(search.height), .6f)
            assertEquals(13f, dp(bounds("drawer-search-icon").left - search.left), dp(1f) + .01f)
            assertEquals(20f, dp(bounds("drawer-search-icon").width), .6f)
            assertEquals(8f, dp(bounds("drawer-search-input").left - bounds("drawer-search-icon").right), .6f)
            assertEquals(12f, dp(newChat.top - search.bottom), .6f)
            assertEquals(44f, dp(newChat.height), .6f)
            assertEquals(44f, dp(manage.height), .6f)
            assertEquals(8f, dp(manage.top - newChat.bottom), .6f)
            assertEquals(13f, dp(bounds("drawer-new-icon").left - newChat.left), dp(1f) + .01f)
            assertEquals(12f, dp(folders.top - manage.bottom), .6f)
            assertEquals(36f, dp(folders.height), .6f)
            assertEquals(6f, dp(bounds("drawer-folder:design").left - folders.right), .6f)
            assertEquals(12f, dp(bounds("drawer-folder:design-icon").left - bounds("drawer-folder:design").left), .6f)
            assertEquals(15f, dp(bounds("drawer-folder:design-icon").width), .6f)
            assertEquals(12f, dp(list.top - folders.bottom), .6f)
            assertEquals(5f, dp(pinnedHeading.top - list.top), .6f)
            assertEquals(6f, dp(pinned.top - pinnedHeading.bottom), .6f)
            assertEquals(12f, dp(todayHeading.top - pinned.bottom), .6f)
            assertEquals(6f, dp(first.top - todayHeading.bottom), .6f)
            assertEquals(44f, dp(first.height), .6f)
            assertEquals(2f, dp(second.top - first.bottom), .6f)
            assertEquals(13f, dp(bounds("drawer-title:first").left - first.left), dp(1f) + .01f)
            assertEquals(8f, dp(bounds("drawer-status:pinned").left - bounds("drawer-title:pinned").right), .6f)
            assertEquals(8f, dp(bounds("drawer-pin:pinned").left - bounds("drawer-status:pinned").right), .6f)
            assertEquals(11f, dp(bounds("drawer-pin:pinned").width), .6f)

            val footer = bounds("drawer-footer-border")
            val assistant = bounds("drawer-assistant")
            val avatar = bounds("drawer-assistant-avatar")
            val dock = bounds("drawer-dock")
            assertEquals(1f, dp(footer.height), .6f)
            assertEquals(11f, dp(assistant.top - footer.bottom), .6f)
            assertEquals(48f, dp(assistant.height), .6f)
            assertEquals(32f, dp(avatar.width), .6f)
            assertEquals(32f, dp(avatar.height), .6f)
            assertEquals(8f, dp(assistant.right - avatar.right), .6f)
            assertEquals(8f, dp(dock.top - assistant.bottom), .6f)
            for (id in listOf("permissions", "models", "skills", "usage", "settings")) {
                val button = bounds("drawer-dock-$id")
                val icon = bounds("drawer-dock-$id-icon")
                assertEquals(dp(dock.width) * .15625f, dp(button.width), .6f)
                assertEquals(dp(button.width), dp(button.height), .6f)
                assertEquals(dp(button.width) * .5f, dp(icon.width), maxOf(.6f, dp(1f) + .01f))
            }
            assertEquals(dp(dock.width) * .0390625f,
                dp(bounds("drawer-dock-models").left - bounds("drawer-dock-permissions").right), .6f)
            assertEquals(0f, dp(dock.right - bounds("drawer-dock-settings").right), .6f)
            assertType(text(R.string.conversation_search_hint), 14.sp, 20.sp)
            assertType(text(R.string.drawer_new_conversation), 14.sp, 20.sp)
            assertType(text(R.string.drawer_chats_chip), 12.sp, 16.sp)
            assertType("First chat", 14.sp, 20.sp)
            assertType("Drawer assistant", 14.sp, 20.sp)
            assertEquals(FontWeight.SemiBold, layout("First chat").layoutInput.style.fontWeight)
            assertEquals(if (dark) Color(0xFFE0DCE8) else Color(0xFF573C73), layout("First chat").layoutInput.style.color)
            assertEquals(if (dark) Color(0xFFC6B7D5) else Color(0xFF292932),
                layout(text(R.string.drawer_new_conversation)).layoutInput.style.color)
        }
    }

    private fun assertFolderFill(tag: String, fill: Color) {
        node(tag).scrollToVisible().assertIsDisplayed()
        val drawer = bounds("conversation-drawer")
        val chip = bounds(tag)
        val pixels = node("conversation-drawer").captureToImage().toPixelMap()
        val x = (chip.center.x - drawer.left).toInt()
        val top = chip.top - drawer.top
        val background = pixels[x, (top - 3 * density.get().density).toInt()]
        val actual = pixels[x, (top + 4 * density.get().density).toInt()]
        val expected = fill.compositeOver(background)
        assertEquals(expected.red, actual.red, .015f)
        assertEquals(expected.green, actual.green, .015f)
        assertEquals(expected.blue, actual.blue, .015f)
    }

    fun testSearchMatchesActionFillBeforeAndAfterEditing() {
        for (dark in listOf(false, true)) for (scale in listOf(1f, .8f)) {
            show(scale = scale, dark = dark)
            val fill = if (dark) Color(0x17AC93C2) else Color.White
            fun assertFill(tag: String) {
                node(tag).assertIsDisplayed()
                val drawer = bounds("conversation-drawer")
                val control = bounds(tag)
                val pixels = node("conversation-drawer").captureToImage().toPixelMap()
                val d = density.get().density
                val x = (control.center.x - drawer.left).toInt()
                val y = (control.top - drawer.top + 4f * d).toInt()
                val leftX = (control.left - drawer.left - 3f * d).toInt()
                val rightX = (control.right - drawer.left + 3f * d).toInt()
                assertTrue("$tag background samples stay inside drawer",
                    leftX > 0 && rightX < pixels.width - 1 && leftX < x && x < rightX)
                assertTrue("$tag sample row stays inside control",
                    y >= 0 && y < pixels.height && drawer.top + y > control.top && drawer.top + y < control.bottom)
                val left = pixels[leftX, y]
                val right = pixels[rightX, y]
                val t = (x - leftX).toFloat() / (rightX - leftX).toFloat()
                // Compare the translucent fill against the same row of the drawer's diagonal gradient.
                val background = Color(left.red + (right.red - left.red) * t,
                    left.green + (right.green - left.green) * t,
                    left.blue + (right.blue - left.blue) * t,
                    left.alpha + (right.alpha - left.alpha) * t)
                val expected = fill.compositeOver(background)
                val actual = pixels[x, y]
                val label = "dark=$dark scale=$scale tag=$tag sample=($x,$y) backgroundX=[$leftX,$rightX]"
                assertEquals("$label red", expected.red, actual.red, .015f)
                assertEquals("$label green", expected.green, actual.green, .015f)
                assertEquals("$label blue", expected.blue, actual.blue, .015f)
            }
            node("drawer-search").assertHeightIsAtLeast(44.dp)
            assertEquals(bounds("drawer-new").width, bounds("drawer-search").width, 1f)
            assertFill("drawer-search")
            assertFill("drawer-new")
            assertFill("drawer-manage")
            node("drawer-search").performClick()
            node("drawer-search-input").performSemanticsAction(SemanticsActions.SetText) {
                assertTrue(it(AnnotatedString("Second")))
            }.assertEditableText("Second")
            assertFill("drawer-search")
            dismissIme()
            assertFill("drawer-search")
            node("drawer-list").scrollToDescendant(hasTestTag("drawer-conversation:second"))
            node("drawer-conversation:second").assertIsDisplayed()
            node("drawer-conversation:first").assertDoesNotExist()
            assertNull(action)
        }
        assertEquals(0, fixture.opens.get())
    }

    fun testFolderAndCreateChipsKeepIdleBackgroundWhenSelectionChanges() {
        for (dark in listOf(false, true)) {
            show(dark = dark)
            val idle = if (dark) Color(0x24C0ACD7) else Color.White
            val selected = if (dark) Color(0xFF786A89) else Color(0xFFE8DFF5)
            assertFolderFill("drawer-folder-unfiled", selected)
            assertFolderFill("drawer-folder:design", idle)
            assertFolderFill("drawer-folder-new", if (dark) idle else Color.Transparent)
            node("drawer-folder:design").scrollToVisible().performTouchInput { click() }
            assertEquals("folder:design", action)
            assertFolderFill("drawer-folder:design", selected)
            assertFolderFill("drawer-folder-unfiled", idle)
            assertFolderFill("drawer-folder-new", if (dark) idle else Color.Transparent)
        }
    }

    fun testShortLandscapeDrawerScrollsItsHeaderAndConversationsAboveAFixedFooter() {
        show(blurEnabled = false, orientation = Configuration.ORIENTATION_LANDSCAPE, maxHeight = 290.dp)
        val list = node("drawer-list")
        val searchInList = hasTestTag("drawer-search") and hasAnyAncestor(hasTestTag("drawer-list"))
        ui.onNode(searchInList, useUnmergedTree = true).assertIsDisplayed()
        val fixedTags = listOf("drawer-footer-border", "drawer-assistant-avatar", "drawer-dock")
        val initialFooter = fixedTags.map(::bounds)

        // The first gesture starts in the area that was previously a non-scrolling header.
        repeat(3) { list.performTouchInput { swipeUp(durationMillis = 350L) } }
        node("drawer-search").assertIsNotDisplayed()
        assertEquals(initialFooter, fixedTags.map(::bounds))

        // Lazy-list semantics dispatch on the test clock; observe each placement after its frame.
        list.performScrollToKey("second")
        awaitVisualIdle()
        node("drawer-conversation:second").assertIsDisplayed().performClick()
        assertEquals("conversation:second", action)
        list.performScrollToIndex(0)
        awaitVisualIdle()
        ui.onNode(searchInList, useUnmergedTree = true).assertIsDisplayed()
        assertEquals(initialFooter, fixedTags.map(::bounds))
    }

    fun testPortraitDrawerKeepsItsHeaderOutsideTheConversationList() {
        show(blurEnabled = false, orientation = Configuration.ORIENTATION_PORTRAIT)
        val searchInList = hasTestTag("drawer-search") and hasAnyAncestor(hasTestTag("drawer-list"))
        ui.onNode(searchInList, useUnmergedTree = true).assertDoesNotExist()
        val searchBefore = bounds("drawer-search")
        node("drawer-list").performScrollToKey("second")
        assertEquals(searchBefore, bounds("drawer-search"))
    }

    fun testNarrowDrawerAndLargerSystemFontKeepControlsReadableAndReachable() {
        for (dark in listOf(false, true)) {
            show(dark = dark, fontScale = 1.3f, compact = true)
            node("drawer-search").assertHeightIsAtLeast(44.dp)
            node("drawer-new").assertHeightIsAtLeast(44.dp)
            node("drawer-manage").assertHeightIsAtLeast(44.dp)
            val search = layout(text(R.string.conversation_search_hint))
            assertEquals(14.sp, search.layoutInput.style.fontSize)
            assertEquals(1.3f, search.layoutInput.density.fontScale, .001f)
            assertFalse(search.hasVisualOverflow)
            val newChat = layout(text(R.string.drawer_new_conversation))
            assertFalse("New chat overflows: width=${newChat.didOverflowWidth} height=${newChat.didOverflowHeight} " +
                "constraints=${newChat.layoutInput.constraints} size=${newChat.size} lines=${newChat.lineCount}",
                newChat.hasVisualOverflow)
            assertTrue(bounds("drawer-manage").bottom < bounds("drawer-folder-unfiled").top)
            assertTrue(bounds("drawer-list").height > 0)
            assertTrue(bounds("drawer-list").bottom <= bounds("drawer-footer-border").top)
            node("drawer-folder-new").scrollToVisible().assertIsDisplayed()
                .performTouchInput { click() }
            node("folder-name-input").assertIsDisplayed()
            node("folder-name-cancel").performClick()
            node("drawer-dock-settings").assertIsDisplayed().performClick()
            ui.waitForIdle()
            assertEquals("settings", action)
        }
    }

    fun testManageAndSearchKeepExistingSelectionCallbacks() {
        show()
        node("drawer-manage").performClick()
        node("drawer-selection-count").assertTextEquals("已选择 0 项")
        node("drawer-conversation:first").performClick().assertIsSelected()
        node("drawer-selection-count").assertTextEquals("已选择 1 项")
        assertNull(action)
        assertEquals(13f, dp(bounds("drawer-select:first").width), .6f)
        assertType("已选择 1 项", 12.sp, 17.sp)
        node("drawer-manage").performClick()
        node("drawer-selection-count").assertDoesNotExist()
        node("drawer-search").performClick()
        node("drawer-search-input").performSemanticsAction(SemanticsActions.SetText) { assertTrue(it(AnnotatedString("Second"))) }
        node("drawer-search-input").assertEditableText("Second")
        dismissIme()
        node("drawer-list").scrollToDescendant(hasTestTag("drawer-conversation:second"))
        node("drawer-conversation:first").assertDoesNotExist()
        node("drawer-conversation:second").assertIsDisplayed().performClick()
        assertEquals("conversation:second", action)
    }

    fun testLongPressMenuWorksNormallyAndInManageModeWithoutChangingSelectionOrOpeningConversation() {
        for (dark in listOf(false, true)) {
            show(dark = dark)
            val normalBounds = bounds("drawer-conversation:second")
            node("drawer-conversation:second").performTouchInput { longClick() }
            ui.onNodeWithText(text(R.string.action_rename)).assertIsDisplayed()
            ui.onNodeWithText(text(R.string.action_delete)).assertIsDisplayed()
            assertEquals(normalBounds, bounds("drawer-conversation:second"))
            assertNull(action)
            mainThread { activity.onBackPressedDispatcher.onBackPressed() }
            node("drawer-manage").performClick()
            node("drawer-conversation:first").performClick().assertIsSelected()
            node("drawer-selection-count").assertTextEquals("已选择 1 项")
            val before = bounds("drawer-conversation:second")
            node("drawer-conversation:second").performTouchInput { longClick() }
            ui.onNodeWithText(text(R.string.action_rename)).assertIsDisplayed()
            ui.onNodeWithText(text(R.string.conversation_pin)).assertIsDisplayed()
            ui.onNodeWithText(text(R.string.conversation_export)).assertIsDisplayed()
            ui.onNodeWithText(text(R.string.drawer_move_to_folder)).assertIsDisplayed()
            ui.onNodeWithText(text(R.string.conversation_batch_delete)).assertIsDisplayed()
            node("drawer-conversation:second").assertIsNotSelected()
            node("drawer-conversation:first").assertIsSelected()
            node("drawer-selection-count").assertTextEquals("已选择 1 项")
            assertEquals(before, bounds("drawer-conversation:second"))
            assertNull(action)
            mainThread { activity.onBackPressedDispatcher.onBackPressed() }
            ui.onNodeWithText(text(R.string.action_rename)).assertDoesNotExist()
            node("drawer-selection-count").assertTextEquals("已选择 1 项")
            node("drawer-conversation:first").performTouchInput { longClick() }
            ui.onNodeWithText(text(R.string.action_rename)).performClick()
            assertEquals("rename:first", action)
            node("drawer-selection-count").assertTextEquals("已选择 1 项")
        }
        assertEquals(0, fixture.opens.get())
    }

    fun testLongPressMenuFollowsTouchAfterScrollingAndReopeningWithinNarrowHost() {
        val rows = (0 until 36).map { index ->
            ConversationSummaryUi("touch-$index", "Touch chat $index", "", "",
                mode = ConversationModeUi.Chat, isToday = true)
        }
        for (compact in listOf(false, true)) {
            show(compact = compact, fontScale = 1.3f, rows = rows)
            awaitNodeWindowFocus(node("drawer-host"))
            dismissIme()
            awaitImeFrame(node("drawer-host"), visible = false)
            val host = bounds("drawer-host")
            val insets = menuSafeInsets.get()
            val safeHost = Rect(host.left + insets.left, host.top + insets.top,
                host.right - insets.right, host.bottom - insets.bottom)
            val margin = with(density.get()) { 9.dp.toPx() }
            fun menuBounds(): Rect {
                val menu = ui.onNode(SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, "会话菜单"),
                    useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode().layoutInfo.coordinates
                assertTrue(menu.isAttached)
                val origin = menu.positionInRoot()
                return Rect(origin.x, origin.y, origin.x + menu.size.width, origin.y + menu.size.height)
            }
            fun assertPlacement(anchor: Rect, menu: Rect) {
                val label = "compact=$compact anchor=$anchor menu=$menu safeHost=$safeHost"
                assertTrue(label, menu.width > 0f && menu.height > 0f)
                assertTrue(label, menu.left >= safeHost.left && menu.right <= safeHost.right &&
                    menu.top >= safeHost.top && menu.bottom <= safeHost.bottom)
                val expectedX = (anchor.right - menu.width).coerceIn(safeHost.left + margin,
                    (safeHost.right - menu.width - margin).coerceAtLeast(safeHost.left + margin))
                val fitsBelow = anchor.bottom + menu.height + margin <= safeHost.bottom
                val wantedY = if (fitsBelow) anchor.bottom else anchor.top - menu.height
                val expectedY = wantedY.coerceIn(safeHost.top + margin,
                    (safeHost.bottom - menu.height - margin).coerceAtLeast(safeHost.top + margin))
                assertEquals(label, expectedX, menu.left, 1.5f)
                assertEquals(label, expectedY, menu.top, 1.5f)
            }
            fun dismissMenu() {
                mainThread { activity.onBackPressedDispatcher.onBackPressed() }
                ui.mainClock.advanceTimeBy(200)
                ui.waitForIdle()
                ui.onNodeWithText(text(R.string.action_rename)).assertDoesNotExist()
            }
            fun longPress(id: Int, xFraction: Float, yFraction: Float): Rect {
                val tag = "drawer-conversation:touch-$id"
                node(tag).assertIsDisplayed()
                val before = bounds(tag)
                val touch = Offset(before.left + before.width * xFraction, before.top + before.height * yFraction)
                node(tag).performTouchInput { longClick(Offset(width * xFraction, height * yFraction)) }
                node("drawer-conversation-menu:touch-$id").assertIsDisplayed()
                ui.mainClock.advanceTimeBy(1000)
                ui.waitForIdle()
                val menu = menuBounds()
                assertPlacement(Rect(touch, touch), menu)
                assertEquals(before, bounds(tag))
                assertNull(action)
                for (resource in listOf(R.string.action_rename, R.string.conversation_pin,
                    R.string.conversation_export, R.string.drawer_move_to_folder, R.string.action_delete)) {
                    ui.onNodeWithText(text(resource)).assertIsDisplayed().assertHasClickAction()
                }
                dismissMenu()
                return before
            }
            longPress(0, .2f, .25f)
            node("drawer-list").performScrollToKey("touch-8")
            awaitVisualIdle()
            val firstPosition = longPress(8, .9f, .75f)
            node("drawer-list").performScrollToKey("touch-6")
            awaitVisualIdle()
            val movedPosition = longPress(8, .9f, .25f)
            assertTrue("Same row must move before reopening", kotlin.math.abs(firstPosition.top - movedPosition.top) > 1f)
            node("drawer-list").performScrollToKey("touch-35")
            awaitVisualIdle()
            longPress(35, .9f, .75f)
            val row = bounds("drawer-conversation:touch-35")
            node("drawer-conversation:touch-35").performSemanticsAction(SemanticsActions.OnLongClick) { assertTrue(it()) }
            ui.mainClock.advanceTimeBy(1000)
            ui.waitForIdle()
            val accessibleMenu = menuBounds()
            assertPlacement(row, accessibleMenu)
            assertNull(action)
            dismissMenu()
        }
        assertEquals(0, fixture.opens.get())
    }

    fun testShortcutsStillDispatchTheirOriginalDestinations() {
        for ((tag, expected) in listOf("drawer-new" to "new", "drawer-assistant-button" to "assistants",
            "drawer-dock-permissions" to "permissions", "drawer-dock-models" to "models",
            "drawer-dock-skills" to "skills", "drawer-dock-usage" to "usage", "drawer-dock-settings" to "settings")) {
            show()
            node(tag).performClick()
            ui.waitForIdle()
            assertEquals(expected, action)
        }
        show()
        node("drawer-folder:design").performTouchInput { click() }
        assertEquals("folder:design", action)
    }
}
