package app.daiyu.android

import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.*
import app.daiyu.android.data.model.AppearanceThemeMode
import app.daiyu.android.delegation.*
import app.daiyu.android.model.GptSpeedMode
import app.daiyu.android.ui.components.*
import app.daiyu.android.domain.delegation.*
import app.daiyu.android.ui.screens.chat.conversation.CollaborationChat
import app.daiyu.android.ui.screens.chat.conversation.peerExchanges
import java.util.UUID
import androidx.compose.ui.test.*
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.ui.app.AgentAppTheme
import app.daiyu.android.ui.components.subagent.*

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
class SubAgentCollaborationLayoutTest : WiredActivityTestCase() {
    private val preferenceNames = mutableListOf<String>()
    private val editors = mutableListOf<ConversationSubAgentEditor>()

    override fun cleanupFixture() {
        try { super.cleanupFixture() }
        finally {
            mainThread { editors.forEach { it.dispose() }; editors.clear() }
            preferenceNames.forEach { instrumentation.targetContext.deleteSharedPreferences(it) }
            preferenceNames.clear()
        }
    }

    private var displayRestore: String? = null
    private var originalEffectiveSize: String? = null

    private fun displaySize(command: String): String =
        android.os.ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
            .bufferedReader().use { it.readText() }

    private fun effectiveSize(sizes: String): String =
        checkNotNull(Regex("(?:Override|Physical) size: (\\d+x\\d+)").findAll(sizes).lastOrNull()) { sizes }.groupValues[1]

    override fun setUp() {
        if (name == "testProfileFormKeepsEqualFooterAndScrollsAtPhysicalWidthAndLargeFont") {
            val sizes = displaySize("wm size")
            check(Regex("Physical size: \\d+x\\d+").containsMatchIn(sizes)) { sizes }
            originalEffectiveSize = effectiveSize(sizes)
            displayRestore = Regex("Override size: (\\d+x\\d+)").find(sizes)?.groupValues?.get(1) ?: "reset"
            check(displaySize("wm size 1216x2432").isBlank())
            val applied = displaySize("wm size")
            check(effectiveSize(applied) == "1216x2432") { "Requested physical-width fixture; actual: $applied" }
            instrumentation.waitForIdleSync()
        }
        super.setUp()
        if (displayRestore != null) {
            ui.waitUntil(5_000) {
                var width = 0
                instrumentation.runOnMainSync { width = activity.window.decorView.width }
                width == 1216
            }
        }
    }

    override fun cleanupAfterLegacy() {
        try { super.cleanupAfterLegacy() }
        finally {
            displayRestore?.let { original ->
                check(displaySize("wm size $original").isBlank())
                val restored = displaySize("wm size")
                check(effectiveSize(restored) == originalEffectiveSize) { "Display restore failed: $restored" }
                displayRestore = null
                originalEffectiveSize = null
                instrumentation.waitForIdleSync()
            }
        }
    }

    private class ProfileFixture(val repository: ConversationSubAgentPreferences,
        val editor: ConversationSubAgentEditor, val provider: SubAgentProvider, val profile: SubAgentProfile)

    private fun profileFixture(providerName: String = "Provider", modelName: String = "gpt-6.1-sol",
        defaultSpeed: GptSpeedMode = GptSpeedMode.NORMAL, canSave: () -> Boolean = { true }): ProfileFixture {
        val name = "subagent-layout-${UUID.randomUUID()}"
        preferenceNames += name
        val repository = ConversationSubAgentPreferences(instrumentation.targetContext.getSharedPreferences(name, 0)) { canSave() }
        val owner = SubAgentConfigKey.Conversation("layout-fixture")
        val provider = SubAgentProvider("provider", providerName, listOf(
            SubAgentModel("gpt-local", "gpt-6.1-sol", displayName = modelName, supportsGptSpeed = true, defaultGptSpeed = defaultSpeed),
            SubAgentModel("other-local", "gemini-3")))
        val profile = SubAgentProfile("worker", "Worker", role = "implementation", providerId = provider.id,
            modelId = "gpt-local", tier = SubAgentTaskTier.entries.first())
        repository.update(owner) { it.copy(enabled = true, profiles = listOf(profile)) }
        lateinit var editor: ConversationSubAgentEditor
        mainThread { editor = ConversationSubAgentEditor(owner, repository,
            { id -> provider.takeIf { it.id == id } }) { true }; editors += editor }
        return ProfileFixture(repository, editor, provider, profile)
    }

    fun testCardDisplaysInheritedSpeedAndFirstClickAdvancesTheActualSavedMode() {
        for (inherited in listOf(GptSpeedMode.FAST, GptSpeedMode.ULTRA_FAST)) {
            val data = profileFixture(defaultSpeed = inherited)
            mainThread { activity.setContent {
                key(data.editor) {
                    AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                        CompositionLocalProvider(LocalConversationAgentStyle provides true,
                            LocalConversationSubAgentEditor provides data.editor) {
                            val config = (data.editor.observe() as? SubAgentEditorState.Loaded)?.config
                            config?.profiles?.singleOrNull()?.let { SubAgentProfileRow(it, listOf(data.provider)) }
                        }
                    }
                }
            } }
            val label = if (inherited == GptSpeedMode.FAST) "快速" else "极速"
            ui.onNodeWithText("GPT 速度 · $label", useUnmergedTree = true).assertIsDisplayed()
            assertTrue(data.repository.snapshot(data.editor.owner).profiles.single().gptSpeed == null)
            val next = inherited.next()
            node("subagent-gpt-speed-worker").performClick()
            ui.waitUntil(5_000) { data.repository.snapshot(data.editor.owner).profiles.single().gptSpeedForModel() == next }
            val nextLabel = if (next == GptSpeedMode.ULTRA_FAST) "极速" else "标准"
            ui.onNodeWithText("GPT 速度 · $nextLabel", useUnmergedTree = true).assertIsDisplayed()
        }
        assertEquals(0, fixture.opens.get())
    }

    fun testDraftUsesInheritedSpeedAndCancelDoesNotSaveTheCycle() {
        for (inherited in listOf(GptSpeedMode.FAST, GptSpeedMode.ULTRA_FAST)) {
            val data = profileFixture(defaultSpeed = inherited)
            lateinit var session: SubAgentProfileDraftSession
            var visible by mutableStateOf(true)
            mainThread {
                session = checkNotNull(SubAgentProfileDraftSession.open(data.editor, data.profile))
                activity.setContent {
                    key(data.editor) {
                        AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                            if (visible) SubAgentProfileConfigDialog(session, data.editor, listOf(data.provider),
                                onDismiss = { visible = false })
                        }
                    }
                }
            }
            val before = data.repository.snapshot(data.editor.owner)
            assertTrue(before.profiles.single().gptSpeed == null)
            val label = if (inherited == GptSpeedMode.FAST) "快速" else "极速"
            ui.onNode(hasText(label) and hasAnyAncestor(hasContentDescription("草稿GPT速度")),
                useUnmergedTree = true).assertIsDisplayed()
            ui.onNodeWithContentDescription("草稿GPT速度").scrollToVisible().performClick()
            ui.runOnIdle { assertEquals(inherited.next(), session.draft.gptSpeedForModel()) }
            assertEquals(before, data.repository.snapshot(data.editor.owner))
            ui.runOnIdle { session.dismiss(); visible = false }
            ui.onNodeWithText("子代理配置").assertDoesNotExist()
            assertEquals(before, data.repository.snapshot(data.editor.owner))
        }
        assertEquals(0, fixture.opens.get())
    }

    fun testProfileModelSwitchKeepsEditedFieldsAndOnlyShowsSpeedForGpt() {
        val data = profileFixture()
        lateinit var session: SubAgentProfileDraftSession
        mainThread {
            session = requireNotNull(SubAgentProfileDraftSession.open(data.editor, data.profile))
            session.edit { it.copy(tier = SubAgentTaskTier.COMPLEX, reasoning = ReasoningEffort.HIGH, gptSpeed = GptSpeedMode.FAST) }
            session.editParallel("0")
            activity.setContent {
                AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    CompositionLocalProvider(LocalConversationAgentStyle provides true) {
                        SubAgentProfileConfigDialog(session, data.editor, listOf(data.provider), onDismiss = {})
                    }
                }
            }
        }
        // A newly focused configuration window can still resize for the IME after Compose idles.
        val form = node("subagent-config-window")
        awaitDialogTouchReady(form)
        dismissIme()
        awaitDialogImeFrame(form, visible = false)
        val expected = session.draft
        for (id in listOf("other-local", "gpt-local")) {
            ui.runOnIdle { session.selectModel(ModelFeatureSelection(true, data.provider.id, id)) }
            awaitVisualIdle()
            val speed = ui.onNodeWithContentDescription("草稿GPT速度")
            if (id == "gpt-local") speed.assertIsDisplayed() else speed.assertDoesNotExist()
            assertEquals(expected.copy(modelId = id), session.draft)
            assertEquals("0", session.parallelValue)
            val body = node("subagent-config-body")
            awaitNodeTouchReady(body)
            captureDiagnostic(id, body)
        }
        assertEquals(data.profile, data.repository.snapshot(data.editor.owner).profiles.single())
    }

    fun testFourRoleIndicatorsHaveNoClickAction() {
        val roles = listOf("implementation", "review", "image_generation", "video_generation")
        for (dark in listOf(false, true)) {
            mainThread { activity.setContent {
                key(dark) {
                    AgentAppTheme(AppearanceSettings(themeMode = if (dark) AppearanceThemeMode.DARK else AppearanceThemeMode.LIGHT),
                        applyInterfaceScale = false) {
                        Column { roles.forEach { SubAgentRoleIcon(SubAgentProfile(it, it, it)) } }
                    }
                }
            } }
            roles.forEach { role ->
                node("subagent-role-$role").assertIsDisplayed().assertHasNoClickAction()
                    .assertWidthIsEqualTo(24.dp).assertHeightIsEqualTo(24.dp)
                    .assert(SemanticsMatcher.keyNotDefined(androidx.compose.ui.semantics.SemanticsActions.OnLongClick))
                ui.onNodeWithTag("subagent-role-glyph-$role", useUnmergedTree = true).assertIsDisplayed().assertHasNoClickAction()
                    .assertWidthIsEqualTo(16.dp).assertHeightIsEqualTo(16.dp)
            }
        }
    }

    fun testSharedPickerShowsApiModelNotLocalIdentityAndReturnsExactSelection() {
        val local = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
        var selected: Pair<String, String>? = null
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                CompositionLocalProvider(LocalConversationAgentStyle provides true) {
                    SubAgentModelPickerDialog(SubAgentModelPickerUiState(listOf(SubAgentModelGroupUi("provider", "Provider",
                        listOf(SubAgentModelOptionUi(local, "provider", "Custom GPT", false, false, "gpt-6.1-sol")))), null),
                        true, {}, { provider, model -> selected = provider to model }, "选择模型")
                }
            }
        } }
        node("chat-model-picker").assertIsDisplayed()
        node("chat-model-search").performTextInput("gpt-6.1")
        ui.onNodeWithText(local).assertDoesNotExist()
        ui.onNodeWithText("gpt-6.1-sol").assertIsDisplayed()
        node("chat-model-option:$local").performClick()
        ui.runOnIdle { assertEquals("provider" to local, selected) }
        node("chat-model-picker").assertIsDisplayed()
    }

    fun testActualCardKeepsRolePassiveAndRemovesSpeedAndDividerWhenModelChanges() {
        val data = profileFixture()
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                CompositionLocalProvider(LocalConversationAgentStyle provides true,
                    LocalConversationSubAgentEditor provides data.editor) {
                    val config = (data.editor.observe() as? SubAgentEditorState.Loaded)?.config
                    Box(Modifier.requiredWidth(320.dp)) {
                        config?.profiles?.singleOrNull()?.let { SubAgentProfileRow(it, listOf(data.provider)) }
                    }
                }
            }
        } }
        val role = node("subagent-role-worker")
        role.assertIsDisplayed().assertHasNoClickAction().assertWidthIsEqualTo(24.dp).assertHeightIsEqualTo(24.dp)
            .performTouchInput { click() }
        ui.onNodeWithText("子代理配置").assertDoesNotExist()
        val speed = node("subagent-gpt-speed-worker").assertIsDisplayed().assertHeightIsAtLeast(24.dp)
        val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        ui.onNodeWithText("GPT 速度 · 标准", useUnmergedTree = true)
            .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
        val label = layouts.single()
        assertEquals(10f, label.layoutInput.style.fontSize.value, .01f)
        assertEquals(16f, label.layoutInput.style.lineHeight.value, .01f)
        val paragraph = label.multiParagraph
        val geometry = "size=${label.size} constraints=${label.layoutInput.constraints} " +
            "density=${label.layoutInput.density} style=${label.layoutInput.style} " +
            "paragraph=${paragraph.width}x${paragraph.height} " +
            "overflowWidth=${label.didOverflowWidth} overflowHeight=${label.didOverflowHeight} " +
            "exceededMaxLines=${paragraph.didExceedMaxLines} lineCount=${label.lineCount} " +
            "line0=${label.getLineLeft(0)}..${label.getLineRight(0)} " +
            "line0Bottom=${label.getLineBottom(0)} ellipsized=${label.isLineEllipsized(0)}"
        assertFalse(geometry, label.hasVisualOverflow)
        assertEquals(1, label.lineCount)
        assertFalse(geometry, label.isLineEllipsized(0))
        assertTrue(geometry, label.getLineLeft(0) >= 0f)
        assertTrue(geometry, label.getLineRight(0) <= label.size.width.toFloat())
        assertTrue(geometry, label.getLineBottom(0) <= label.size.height.toFloat())
        val speedBounds = speed.fetchSemanticsNode().boundsInRoot
        val density = label.layoutInput.density.density
        assertTrue("Compact speed does not keep the old 48dp painted block", speedBounds.height < 32f * density)
        val divider = node("subagent-gpt-divider-worker").fetchSemanticsNode().boundsInRoot
        val card = node("subagent-card-worker").fetchSemanticsNode().boundsInRoot
        val topGap = speedBounds.top - divider.bottom
        val bottomGap = card.bottom - speedBounds.bottom
        assertEquals("Speed tag has 8dp above it", 8f * density, topGap, 1.5f)
        assertEquals("Speed tag centers between divider and card bottom", topGap, bottomGap, 1.5f)
        val speedText = ui.onNodeWithText("GPT 速度 · 标准", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot
        assertEquals("Speed text centers inside its tag", speedBounds.center.y, speedText.center.y, 1f)
        speed.performTouchInput { click() }
        awaitControl("compact speed still saves the next mode") {
            data.repository.snapshot(data.editor.owner).profiles.single().gptSpeedForModel() == GptSpeedMode.FAST
        }
        ui.onNodeWithText("GPT 速度 · 快速").assertIsDisplayed()
        node("subagent-gpt-divider-worker").assertExists()
        ui.onNodeWithContentDescription("Worker模型").assertHeightIsAtLeast(48.dp).performClick()
        node("chat-model-picker").assertIsDisplayed()
        ui.onAllNodes(hasText("无") and hasClickAction() and hasAnyAncestor(hasTestTag("chat-model-picker"))).assertCountEquals(0)
        node("chat-model-option:other-local").performClick()
        awaitControl("non-GPT binding saved") { data.repository.snapshot(data.editor.owner).profiles.single().modelId == "other-local" }
        node("chat-model-picker").assertIsDisplayed()
        node("chat-model-option:other-local").assertIsSelected()
        awaitNodeWindowFocus(node("chat-model-picker"))
        awaitDialogEnter(node("chat-model-picker"))
        dismissIme()
        awaitDialogImeFrame(node("chat-model-picker"), visible = false)
        instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        ui.waitUntil(5_000) { ui.onAllNodesWithTag("chat-model-picker").fetchSemanticsNodes().isEmpty() }
        awaitNodeWindowFocus(ui.onNodeWithContentDescription("Worker模型"))
        node("subagent-gpt-divider-worker").assertDoesNotExist()
        ui.onAllNodes(hasContentDescription("GPT 速度", substring = true)).assertCountEquals(0)
        ui.onNodeWithContentDescription("Worker模型").performTouchInput { longClick() }
        awaitUniqueTag("thinking-depth-slider")
        awaitNodeWindowFocus(node("thinking-depth-slider"))
        instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        ui.waitForIdle()
        node("thinking-depth-slider").assertDoesNotExist()
        ui.onNodeWithContentDescription("配置Worker").performClick()
        ui.onNodeWithText("子代理配置").assertIsDisplayed()
        ui.onNodeWithContentDescription("草稿GPT速度").assertDoesNotExist()
        instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        ui.waitForIdle()
        assertEquals(0, fixture.opens.get())
    }

    fun testModelProviderChipStaysBetweenFlexibleNameAndArrowInBothThemes() {
        val providerName = "Very long provider display name that must never take the arrow slot"
        for (dark in listOf(false, true)) for (fontScale in listOf(1f, 1.3f)) {
            val data = profileFixture(providerName, "Very long model display name that must ellipsize")
            mainThread { activity.setContent {
                key(data.editor, dark, fontScale) {
                    CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                        AgentAppTheme(AppearanceSettings(themeMode = if (dark) AppearanceThemeMode.DARK else AppearanceThemeMode.LIGHT),
                            applyInterfaceScale = false) {
                            CompositionLocalProvider(LocalConversationAgentStyle provides true,
                                LocalConversationSubAgentEditor provides data.editor) {
                                Box(Modifier.requiredWidth(280.dp)) {
                                    SubAgentProfileRow(data.profile, listOf(data.provider))
                                }
                            }
                        }
                    }
                }
            } }
            val chip = ui.onNodeWithTag("subagent-model-provider-worker", useUnmergedTree = true)
                .assertIsDisplayed().assertTextEquals(providerName).assertHasNoClickAction()
                .assert(SemanticsMatcher.keyNotDefined(androidx.compose.ui.semantics.SemanticsActions.OnLongClick))
            val model = ui.onNodeWithTag("subagent-model-name-worker", useUnmergedTree = true)
                .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val provider = chip.fetchSemanticsNode().boundsInRoot
            val arrow = ui.onNodeWithTag("subagent-model-arrow-worker", useUnmergedTree = true)
                .assertIsDisplayed().assertWidthIsEqualTo(20.dp).fetchSemanticsNode().boundsInRoot
            val row = ui.onNodeWithContentDescription("Worker模型").assertHeightIsAtLeast(48.dp)
                .assertHasClickAction().assertIsEnabled().fetchSemanticsNode().boundsInRoot
            assertTrue("Model keeps flexible space", model.width > 0f)
            assertTrue("Provider follows model", model.right <= provider.left)
            assertTrue("Arrow follows provider", provider.right <= arrow.left)
            assertTrue("Arrow stays within touch row", arrow.right <= row.right)
            val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            chip.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
            val label = layouts.single()
            val density = label.layoutInput.density.density
            val title = ui.onNodeWithText("Worker", useUnmergedTree = true)
                .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val gapDp = (model.top - title.bottom) / density
            val centerDistanceDp = (model.center.y - title.center.y) / density
            val geometry = "dark=$dark fontScale=$fontScale title=$title model=$model"
            assertTrue("Model remains below the title: $geometry", gapDp >= -1f / density)
            assertTrue("Title/model gap stays compact: $geometry", gapDp <= 24f + 1f / density)
            assertTrue("Title/model centers stay compact: $geometry",
                centerDistanceDp > 0f && centerDistanceDp <= 44f + 1f / density)
            val configure = ui.onNodeWithContentDescription("配置Worker")
                .assertHasClickAction().assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
                .fetchSemanticsNode().boundsInRoot
            assertTrue("Configure and model touch rows do not overlap", configure.bottom <= row.top + 1f)
            assertTrue("Provider chip is bounded to 96dp", provider.width <= 96f * label.layoutInput.density.density + 1f)
            assertEquals(11f, label.layoutInput.style.fontSize.value, .01f)
            assertEquals(ConversationAgentColors(dark).accent, label.layoutInput.style.color)
            assertEquals(1, label.lineCount)
            assertTrue("Long provider is ellipsized", label.isLineEllipsized(0))
        }
    }

    fun testModelProviderChipOmitsUnselectedUnavailableAndBlankProviderNames() {
        for (providerName in listOf("Provider", "   ")) {
            val data = profileFixture(providerName)
            var profile by mutableStateOf(data.profile)
            mainThread { activity.setContent {
                AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    CompositionLocalProvider(LocalConversationAgentStyle provides true,
                        LocalConversationSubAgentEditor provides data.editor) {
                        SubAgentProfileRow(profile, listOf(data.provider), enabled = false)
                    }
                }
            } }
            val chip = ui.onNodeWithTag("subagent-model-provider-worker", useUnmergedTree = true)
            if (providerName.isBlank()) chip.assertDoesNotExist() else chip.assertIsDisplayed()
            ui.onNodeWithContentDescription("Worker模型").assertIsNotEnabled().assertHeightIsAtLeast(48.dp)
            mainThread { profile = data.profile.copy(modelId = "missing-model") }
            ui.onNodeWithText("模型不可用").assertExists()
            chip.assertDoesNotExist()
            mainThread { profile = data.profile.copy(providerId = "", modelId = "") }
            ui.onNodeWithText("无").assertExists()
            chip.assertDoesNotExist()
        }
    }

    fun testPeerChatReusesChatChromeTurnsAndMemberComposerInBothThemes() {
        val data = profileFixture()
        val member = data.profile.copy(role = "peer", name = "云舟", tier = null)
        val config = ConversationSubAgentConfig(listOf(member), enabled = true, mode = CollaborationKind.PEER,
            appliedPresetName = "星河")
        val task = ChildTaskRecord(ChildRunOwner("layout-fixture", "run", "group", 1L, "task", "answer"),
            "message", "owner", 0, member.id, "同一个会话怎么展示？", status = ChildTaskStatus.COMPLETED,
            text = "按会话合并，显示匹配数和预览。", display = ChildTaskDisplay(member.name, "gpt-6.1-sol", "gpt-6.1-sol"),
            originalRole = ChildModelRole.PEER)
        val rows = peerExchanges("layout-fixture", listOf(task), emptyList()) { "" }
        for (mode in listOf(AppearanceThemeMode.LIGHT, AppearanceThemeMode.DARK)) {
            mainThread { activity.setContent {
                // Each fixture starts on Messages, not the preceding fixture's final Members tab.
                key(mode) {
                    AgentAppTheme(AppearanceSettings(themeMode = mode), applyInterfaceScale = false) {
                        CollaborationChat(config, rows, listOf(data.provider), false, {}, {}, {}, true) { error("no dispatch") }
                    }
                }
            } }
            node("chat-top-bar").assertIsDisplayed()
            node("chat-composer-header").assertIsDisplayed()
            node("chat-composer-bottom").assertIsDisplayed()
            ui.onNodeWithText("选择任务后回复", useUnmergedTree = true).assertIsDisplayed()
            node("peer-exchange:task").assertExists()
            ui.onNodeWithText("回复此条").performScrollTo().performClick()
            ui.onNodeWithText("@云舟").assertIsDisplayed()
            ui.onNodeWithText("给云舟发消息", useUnmergedTree = true).assertIsDisplayed()
            node("chat-model").assertIsDisplayed()
            ui.waitForIdle()
            captureDiagnostic("collaboration-chat-${mode.name.lowercase()}", node("peer-chat"))
            ui.onNodeWithText("只看结论").performClick()
            ui.onNodeWithText("发给 云舟").assertDoesNotExist()
            node("peer-exchange:task").assertExists()
            ui.onNodeWithText("任务").performClick()
            ui.onNodeWithText("已完成").assertIsDisplayed()
            ui.onNodeWithText("成员").performClick()
            ui.onNodeWithText("追加消息").assertIsDisplayed()
            ui.onNodeWithText("消息").performClick()
            ui.onNodeWithText("@云舟").assertIsDisplayed()
        }
    }

    private fun captureDiagnostic(name: String, target: SemanticsNodeInteraction) {
        val image = captureScreenNode(target).asAndroidBitmap()
        val dir = java.io.File(checkNotNull(activity.getExternalFilesDir(null)), "visual-diagnostics/subagent")
        check(dir.isDirectory || dir.mkdirs())
        java.io.File(dir, "$name.png").outputStream().use {
            check(image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
        }
    }

    private fun showCollaboration(data: ProfileFixture, running: () -> Boolean = { false },
        matches: () -> Boolean = { true }): SemanticsNodeInteraction {
        val source = object : SubAgentModelSource {
            override val providers = kotlinx.coroutines.flow.MutableStateFlow(listOf(data.provider))
        }
        var visible by mutableStateOf(true)
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(themeMode = AppearanceThemeMode.LIGHT), applyInterfaceScale = false) {
                Box(Modifier.fillMaxSize().background(Color.White)) {
                    ConversationCollaborationDialog(visible, data.editor.owner.value, { visible = false },
                        taskRunning = running(), ownerMatches = matches, repositoryFactory = { data.repository }, modelSource = source)
                }
            }
        } }
        return node("subagent-collaboration-card").also { awaitDialogTouchReady(it) }
    }

    private fun openGroupPicker(): SemanticsNodeInteraction {
        val parent = node("subagent-collaboration-card").fetchSemanticsNode().root
        ui.onNodeWithText("切换协作组").assertIsEnabled().performClick()
        val chooser = node("subagent-collaboration-chooser")
        awaitDialogTouchReady(chooser)
        assertNotSame(parent, chooser.fetchSemanticsNode().root)
        ui.onNodeWithText("选择协作组").assertIsDisplayed()
        return chooser
    }

    private fun chooseGroup(name: String) {
        ui.onNodeWithContentDescription("应用协作组$name").assertIsDisplayed().assertIsEnabled().performClick()
        node("subagent-collaboration-chooser").assertDoesNotExist()
        awaitNodeWindowFocus(node("subagent-collaboration-card"))
        ui.onNodeWithText(name).assertDoesNotExist()
    }

    private fun pickDraftModel(id: String) {
        val model = ui.onNodeWithContentDescription("草稿模型")
        awaitDialogTouchReady(model)
        model.performClick()
        val candidate = node("chat-model-option:$id")
        awaitDialogTouchReady(candidate)
        candidate.performClick()
        val picker = node("chat-selection-sheet")
        awaitNodeWindowFocus(picker)
        dismissIme()
        awaitDialogImeFrame(picker, visible = false)
        instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        ui.waitUntil(5_000) { ui.onAllNodesWithTag("chat-selection-sheet").fetchSemanticsNodes().isEmpty() }
        awaitDialogTouchReady(node("subagent-config-window"))
    }

    fun testSwitchingModesKeepsSeparateDraftsAndBackDiscardsAllChanges() {
        val data = profileFixture()
        val repository = data.repository
        val owner = data.editor.owner
        val delegate = repository.addPreset("执行组")
        val peer = repository.addPreset("讨论组", CollaborationKind.PEER)
        repository.update(SubAgentConfigKey.Preset(delegate.id)) {
            it.copy(profiles = listOf(data.profile.copy(id = "new-worker", name = "执行员")))
        }
        val before = repository.snapshot(owner)
        val revision = repository.revision.value
        val panel = showCollaboration(data)
        ui.onNodeWithText("主从委派").assertIsSelected()
        val auto = node("subagent-collaboration-auto").assertIsOn()
        openGroupPicker()
        ui.onNodeWithText(peer.name).assertDoesNotExist()
        chooseGroup(delegate.name)
        auto.assertTextEquals("自动委派").assertIsOn().performClick()
        auto.assertIsOff()
        node("subagent-gpt-speed-new-worker").performClick()
        ui.onNodeWithText("GPT 速度 · 快速").assertIsDisplayed()

        ui.onNodeWithText("平级协作").performClick()
        ui.onNodeWithText("平级协作").assertIsSelected()
        node("subagent-card-new-worker").assertDoesNotExist()
        auto.assertTextEquals("自动组队").assertIsOff().performClick()
        openGroupPicker()
        ui.onNodeWithText(delegate.name).assertDoesNotExist()
        chooseGroup(peer.name)
        auto.assertIsOn()
        ui.onNodeWithText("主从委派").performClick()
        auto.assertTextEquals("自动委派").assertIsOff()
        ui.onNodeWithText("GPT 速度 · 快速").assertIsDisplayed()
        ui.onNodeWithText("平级协作").performClick()
        auto.assertTextEquals("自动组队").assertIsOn()
        assertEquals(before, repository.snapshot(owner))
        assertEquals(revision, repository.revision.value)

        awaitNodeWindowFocus(panel)
        instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        ui.waitUntil(5_000) {
            ui.onAllNodesWithTag("subagent-collaboration-card").fetchSemanticsNodes(atLeastOneRootRequired = false).isEmpty()
        }
        assertEquals(before, repository.snapshot(owner))
        assertEquals(revision, repository.revision.value)
        assertEquals(0, fixture.opens.get())
    }

    fun testCaptureCollaborationModesPeerAddAndGroupPickerAndSaveOnlyOnDone() {
        val data = profileFixture(providerName = "云端模型")
        val repository = data.repository
        val owner = data.editor.owner
        val delegate = repository.addPreset("开发组", CollaborationKind.DELEGATE)
        val group = repository.addPreset("创作组", CollaborationKind.PEER)
        val other = repository.addPreset("研讨组", CollaborationKind.PEER)
        val member = SubAgentProfile("writer", "青禾", role = "peer", providerId = data.provider.id, modelId = "other-local")
        repository.update(SubAgentConfigKey.Preset(group.id)) { it.copy(profiles = listOf(member)) }
        repository.update(SubAgentConfigKey.Preset(other.id)) {
            it.copy(profiles = listOf(member.copy(id = "planner", name = "知远"), member.copy(id = "reader", name = "小满")))
        }
        repository.update(owner) { it.copy(profiles = listOf(data.profile.copy(name = "执行员"))) }
        val before = repository.snapshot(owner)
        val directory = repository.presets()
        val revision = repository.revision(owner).value
        val panel = showCollaboration(data)
        dismissIme()
        awaitDialogImeFrame(panel, visible = false)
        ui.onNodeWithText("主从委派").assertIsSelected()
        ui.onNodeWithText("使用当前配置").assertDoesNotExist()
        ui.onNodeWithText(delegate.name).assertDoesNotExist()
        val auto = node("subagent-collaboration-auto").assertTextEquals("自动委派").assertIsOn()
        captureDiagnostic("collaboration-delegate", panel)
        auto.performClick()
        ui.onNodeWithText("平级协作").performClick()
        auto.assertTextEquals("自动组队").assertIsOff()
        openGroupPicker()
        ui.onNodeWithText(delegate.name).assertDoesNotExist()
        ui.onNodeWithText("当前使用").assertDoesNotExist()
        chooseGroup(other.name)
        auto.assertIsOff().performClick()
        ui.onNodeWithText("知远").assertIsDisplayed()
        ui.onNodeWithText("小满").assertIsDisplayed()
        captureDiagnostic("collaboration-peer", panel)
        openGroupPicker()
        chooseGroup(group.name)
        auto.assertIsOn()
        ui.onNodeWithText(member.name).assertIsDisplayed()
        node("subagent-role-${member.id}").assertDoesNotExist()
        node("subagent-collaboration-add").assertTextEquals("添加成员").assertIsEnabled().performClick()
        val form = node("subagent-config-window")
        awaitDialogTouchReady(form)
        ui.onNode(hasText("添加成员") and hasAnyAncestor(hasTestTag("subagent-config-window"))).assertIsDisplayed()
        ui.onNodeWithContentDescription("草稿职责").assertDoesNotExist()
        ui.onNodeWithContentDescription("草稿任务分工").assertDoesNotExist()
        ui.onNodeWithText("职责", useUnmergedTree = true).assertDoesNotExist()
        ui.onNodeWithText("任务分工", useUnmergedTree = true).assertDoesNotExist()
        val confirm = ui.onNode(hasText("确认") and hasClickAction() and hasAnyAncestor(hasTestTag("subagent-config-window")))
        confirm.assertIsNotEnabled()
        pickDraftModel("gpt-local")
        ui.onNodeWithContentDescription("草稿模型").assertTextContains("gpt-6.1-sol", substring = true)
        ui.onNodeWithContentDescription("草稿思考深度").assertExists()
        ui.onNodeWithContentDescription("草稿职责").assertDoesNotExist()
        ui.onNodeWithContentDescription("草稿任务分工").assertDoesNotExist()
        captureDiagnostic("collaboration-add", form)
        confirm.assertIsEnabled().performClick()
        ui.waitUntil(5_000) { ui.onAllNodesWithTag("subagent-config-window").fetchSemanticsNodes().isEmpty() }
        awaitNodeWindowFocus(panel)
        ui.onNodeWithText("成员 2").assertIsDisplayed()
        ui.onNodeWithText("平级协作").assertIsSelected()

        val chooser = openGroupPicker()
        ui.onNodeWithText(delegate.name).assertDoesNotExist()
        ui.onNodeWithText(group.name).assertIsSelected().assertTextContains("当前使用")
            .assertTextContains("成员 2", substring = true)
        ui.onNodeWithText(other.name).assertIsNotSelected()
        ui.onAllNodesWithText("当前使用").assertCountEquals(1)
        captureDiagnostic("collaboration-groups", chooser)
        chooseGroup(group.name)
        ui.onNodeWithText("成员 2").assertIsDisplayed()
        auto.assertIsOn()
        assertEquals(before, repository.snapshot(owner))
        assertEquals(revision, repository.revision(owner).value)
        assertEquals(directory, repository.presets())
        node("subagent-collaboration-done").assertIsEnabled().performClick()
        panel.assertDoesNotExist()
        val saved = repository.snapshot(owner)
        assertEquals(revision + 1, repository.revision(owner).value)
        assertEquals(CollaborationKind.PEER, saved.mode)
        assertTrue(saved.enabled)
        assertEquals(group.id, saved.appliedPresetId)
        assertEquals(listOf(member.name, "成员 2"), saved.profiles.map { it.name })
        assertTrue(saved.profiles.all { it.isPeer && it.tier == null })
        assertEquals("gpt-local", saved.profiles.last().modelId)
        assertEquals(directory, repository.presets())
        assertEquals(0, fixture.opens.get())
    }

    fun testRunningAndOwnerLossInvalidateCallbacksAndFailedDoneRetainsDraft() {
        var allowSave = true
        val data = profileFixture(canSave = { allowSave })
        val group = data.repository.addPreset("空组")
        val before = data.repository.snapshot(data.editor.owner)
        var running by mutableStateOf(false)
        var matches by mutableStateOf(true)
        val panel = showCollaboration(data, running = { running }, matches = { matches })
        val auto = node("subagent-collaboration-auto")
        val done = node("subagent-collaboration-done")
        auto.assertIsOn().performClick()
        // Retain the app callbacks, not Compose click actions tied to the outgoing nodes.
        val oldDone = retainedClickCallback(done.assertIsEnabled().assertHasClickAction())
        val chooser = openGroupPicker()
        val oldSelect = retainedClickCallback(ui.onNode(hasContentDescription("应用协作组${group.name}") and
            hasText(group.name)).assertIsEnabled().assertHasClickAction())
        ui.runOnIdle { running = true }
        chooser.assertDoesNotExist()
        done.assertIsNotEnabled()
        auto.assertIsNotEnabled()
        ui.runOnIdle { oldDone(); running = false }
        done.assertIsEnabled()
        ui.runOnIdle { oldSelect(); oldDone() }
        node("subagent-card-worker").assertIsDisplayed()
        val resumedDone = retainedClickCallback(done.assertIsEnabled().assertHasClickAction())
        ui.runOnIdle { matches = false }
        panel.assertDoesNotExist()
        ui.runOnIdle { matches = true }
        awaitDialogTouchReady(panel)
        ui.runOnIdle { resumedDone() }
        auto.assertIsOff()
        assertEquals(before, data.repository.snapshot(data.editor.owner))
        ui.runOnIdle { allowSave = false }
        done.performClick()
        ui.onNodeWithText("本会话协作未保存", substring = true).assertIsDisplayed()
        auto.assertIsOff()
        assertEquals(before, data.repository.snapshot(data.editor.owner))
        ui.runOnIdle { allowSave = true }
        done.assertIsEnabled().performClick()
        panel.assertDoesNotExist()
        assertFalse(data.repository.snapshot(data.editor.owner).enabled)
    }

    fun testConfirmModelSwitchKeepsCollaborationBackgroundDimmedThroughExit() {
        val data = profileFixture()
        val before = data.repository.snapshot(data.editor.owner)
        val revision = data.repository.revision(data.editor.owner)
        val parent = showCollaboration(data)
        val parentRoot = parent.fetchSemanticsNode().root
        val parentViewport = ui.onNode(hasTestTag("preview-dialog-viewport") and
            SemanticsMatcher("collaboration window") { it.root === parentRoot }, useUnmergedTree = true)
        fun background(target: SemanticsNodeInteraction): Float {
            val pixels = captureScreenNode(target, advanceAnimationClock = false).toPixelMap()
            return pixels[pixels.width / 2, pixels.height * 7 / 100].red
        }
        val baseline = background(parentViewport)
        assertTrue("The collaboration window dims the white host: $baseline", baseline in 0.05f..0.80f)
        ui.onNodeWithText("使用当前配置").assertDoesNotExist()
        ui.onNodeWithContentDescription("配置Worker").assertIsEnabled().performClick()
        pickDraftModel("other-local")
        assertEquals(before, data.repository.snapshot(data.editor.owner))
        val confirm = ui.onNode(hasText("确认") and hasClickAction() and
            hasAnyAncestor(hasTestTag("subagent-config-window")))
        awaitDialogTouchReady(confirm)
        ui.onNodeWithContentDescription("草稿模型").assertTextContains("gemini-3", substring = true)
        val revisionBeforeConfirm = revision.value

        val autoAdvance = ui.mainClock.autoAdvance
        try {
            ui.mainClock.autoAdvance = false
            confirm.assertIsEnabled().performClick()
            val dismissing = SemanticsMatcher.expectValue(DialogDismissing, true)
            ui.waitUntil(5_000) {
                ui.mainClock.advanceTimeByFrame()
                ui.onAllNodes(dismissing, useUnmergedTree = true).fetchSemanticsNodes().size == 1
            }
            val exit = ui.onNode(dismissing, useUnmergedTree = true)
            for (step in listOf(64L, 80L)) {
                ui.mainClock.advanceTimeBy(step)
                val progress = exit.fetchSemanticsNode().config[DialogMotionProgress]
                assertTrue("The saved config window must still be exiting: $progress", progress > 0f && progress < 1f)
                assertEquals("No brightness jump at exit progress $progress", baseline, background(exit), .06f)
            }
            assertEquals(before, data.repository.snapshot(data.editor.owner))
            ui.mainClock.advanceTimeBy(224)
            node("subagent-config-window").assertDoesNotExist()
            assertSame(parentRoot, parent.fetchSemanticsNode().root)
            assertEquals("Collaboration shade survives the window handoff", baseline, background(parentViewport), .06f)
            ui.onNodeWithTag("subagent-model-name-worker", useUnmergedTree = true).assertIsDisplayed().assertTextEquals("gemini-3")
            assertEquals("Confirm edits only the session", revisionBeforeConfirm, revision.value)
            assertEquals(0, fixture.opens.get())
        } finally {
            ui.mainClock.autoAdvance = autoAdvance
        }
        node("subagent-collaboration-done").assertIsEnabled().performClick()
        parent.assertDoesNotExist()
        assertEquals("other-local", data.repository.snapshot(data.editor.owner).profiles.single().modelId)
        assertEquals("Done writes the chosen model once", revisionBeforeConfirm + 1, revision.value)
    }

    fun testProfileFormKeepsEqualFooterAndScrollsAtPhysicalWidthAndLargeFont() {
        for (dark in listOf(false, true)) for (fontScale in listOf(.9f, 1.3f)) {
            val data = profileFixture()
            lateinit var session: SubAgentProfileDraftSession
            var visible by mutableStateOf(true)
            mainThread {
                session = checkNotNull(SubAgentProfileDraftSession.open(data.editor, data.profile))
                activity.setContent {
                    key(data.editor, dark, fontScale) {
                        // A 1216px window at 525dpi is about 370.6dp wide.
                        val targetDensity = activity.resources.displayMetrics.widthPixels / 370.6f
                        CompositionLocalProvider(LocalDensity provides Density(targetDensity, fontScale)) {
                            AgentAppTheme(AppearanceSettings(themeMode = if (dark) AppearanceThemeMode.DARK else AppearanceThemeMode.LIGHT),
                                applyInterfaceScale = false) {
                                CompositionLocalProvider(LocalConversationAgentStyle provides true) {
                                    if (visible) SubAgentProfileConfigDialog(session, data.editor, listOf(data.provider),
                                        onDismiss = { visible = false })
                                }
                            }
                        }
                    }
                }
            }
            val delete = ui.onNode(hasText("删除") and hasClickAction())
            val confirm = ui.onNode(hasText("确认") and hasClickAction())
            delete.assertIsDisplayed().assertHeightIsAtLeast(48.dp)
            confirm.assertIsDisplayed().assertHeightIsAtLeast(48.dp)
            val actions = node("subagent-config-actions")
            awaitNodeWindowFocus(actions)
            val view = (actions.fetchSemanticsNode().root as androidx.compose.ui.platform.ViewRootForTest).view
            data class WindowFrame(val width: Int, val height: Int, val visible: android.graphics.Rect,
                val imeVisible: Boolean, val imeBottom: Int)
            fun windowFrame() = awaitStableWindowFrame(view) {
                val insets = androidx.core.view.ViewCompat.getRootWindowInsets(view)
                if (insets == null) null else {
                    val visibleFrame = android.graphics.Rect()
                    view.getWindowVisibleDisplayFrame(visibleFrame)
                    WindowFrame(view.rootView.width, view.rootView.height, visibleFrame,
                        insets.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime()),
                        insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime()).bottom)
                }
            }
            dismissIme(view.rootView)
            awaitImeFrame(actions, visible = false)
            awaitDialogEnter(actions)
            val titleBounds = ui.onNodeWithText("子代理配置").fetchSemanticsNode().boundsInRoot
            val formBounds = node("subagent-config-window").fetchSemanticsNode().boundsInRoot
            assertEquals("Main configuration title must be centered", formBounds.center.x, titleBounds.center.x, 1f)
            // The main model row hides its provider badge without changing picker identity/grouping.
            ui.onAllNodes(hasText(data.provider.name) and hasAnyAncestor(hasContentDescription("草稿模型")),
                useUnmergedTree = true).assertCountEquals(0)
            val speedLabel = ui.onNode(hasText("GPT 速度") and hasAnyAncestor(hasContentDescription("草稿GPT速度")),
                useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            val speedValue = ui.onNode(hasText("标准") and hasAnyAncestor(hasContentDescription("草稿GPT速度")),
                useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            assertTrue("Compact row must keep label left of current value", speedLabel.right < speedValue.left)
            assertEquals("Compact row label/value share one line", speedLabel.center.y, speedValue.center.y, 1f)
            val windowBefore = windowFrame()
            val deleteNode = delete.fetchSemanticsNode()
            val confirmNode = confirm.fetchSemanticsNode()
            val actionsNode = actions.fetchSemanticsNode()
            val (deleteBounds, confirmBounds, actionsBefore) = ui.runOnIdle {
                Triple(deleteNode.boundsInRoot, confirmNode.boundsInRoot, actionsNode.boundsInRoot)
            }
            val baseline = "dark=$dark fontScale=$fontScale window=$windowBefore delete=$deleteBounds confirm=$confirmBounds actions=$actionsBefore"
            assertEquals(baseline, deleteBounds.height, confirmBounds.height, 1f)
            assertEquals(baseline, deleteBounds.top, confirmBounds.top, 1f)
            val speed = ui.onNodeWithContentDescription("草稿GPT速度")
            for (mode in listOf(GptSpeedMode.FAST, GptSpeedMode.ULTRA_FAST, GptSpeedMode.NORMAL)) {
                speed.scrollToVisible().assertIsDisplayed().assertHeightIsAtLeast(48.dp).performClick()
                ui.runOnIdle { assertEquals(mode, session.draft.gptSpeedForModel()) }
                ui.onNodeWithText("子代理配置").assertIsDisplayed()
                assertEquals(data.profile, data.repository.snapshot(data.editor.owner).profiles.single())
            }
            ui.onNodeWithText("并行上限（0 为不限）").scrollToVisible().assertIsDisplayed()
            val windowAfter = windowFrame()
            val after = actions.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val geometry = "dark=$dark fontScale=$fontScale window=$windowBefore->$windowAfter actions=$actionsBefore->$after"
            assertEquals("Pure scrolling must keep window and IME unchanged: $geometry", windowBefore, windowAfter)
            assertEquals(geometry, actionsBefore.top, after.top, 1f)
            ui.onNodeWithContentDescription("草稿任务分工").scrollToVisible().assertHeightIsAtLeast(48.dp)
            delete.assertIsDisplayed().performClick()
            ui.runOnIdle { assertFalse(visible) }
            assertTrue(data.repository.snapshot(data.editor.owner).profiles.isEmpty())
        }
        assertEquals(0, fixture.opens.get())
    }

}
