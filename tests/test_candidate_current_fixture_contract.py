"""Keep candidate fixtures aligned with the live controls and persistence boundaries."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
DEVICE = ROOT / 'app/src/androidTest/kotlin/app/daiyu/android'
MAIN = ROOT / 'app/src/main/kotlin/app/daiyu/android'


class CandidateCurrentFixtureContractTests(unittest.TestCase):
    def test_terminal_clearance_release_survives_its_own_layout_disposal(self):
        source = (MAIN / 'ui/screens/chat/conversation/ChatMessageList.kt').read_text()
        viewport = source.split('if (turn is ChatTurnUi.Assistant && viewportState != null)', 1)[1].split('else turnContent()', 1)[0]
        self.assertIn('remember(viewportState) { mutableStateOf<ChatTurnUi.Assistant?>(null) }', viewport)
        self.assertIn('turn.status != RunStatus.RUNNING && revealedTurns[turn.listKey] == turn', viewport)
        self.assertIn('releasedClearanceTurn = turn', viewport)
        self.assertIn('turn.status == RunStatus.RUNNING || releasedClearanceTurn != turn', viewport)
        preserve = viewport.split('preserveTextClearance =', 1)[1].split('documentFollow =', 1)[0]
        self.assertNotIn('revealedTurns[', preserve)

    def test_first_node_grows_but_an_arrived_connector_releases_the_full_row(self):
        source = (MAIN / 'ui/screens/chat/conversation/WorkflowTimelineLayout.kt').read_text()
        self.assertIn('line?.incoming != null && entrance?.arrived == true', source)
        self.assertIn('(entrance?.progress?.value ?: 0f).coerceIn(0f, 1f)', source)
        device = (DEVICE / 'ui/screens/chat/conversation/WorkflowNodeMotionTest.kt').read_text()
        self.assertIn('val visualScope = WorkflowVisualScope(baseline)', device)
        self.assertIn('LocalWorkflowVisualScope provides visualScope', device)
        self.assertIn('displayed.length < reasoning.text.length && reasoning.text.startsWith(displayed)', device)
        unit = (ROOT / 'app/src/test/kotlin/app/daiyu/android/ui/screens/chat/conversation/AssistantWorkflowCompositionTest.kt').read_text()
        for token in ('firstWorkflowNodeReservesInkWithItsOwnEntrance',
                      'connectedWorkflowNodeReservesCompleteInkAsSoonAsItsEntranceArrives',
                      'entrance.progress.snapTo(.5f)', 'assertEquals(94, layout.extent(200, 12, 17f, 27f))',
                      'WorkflowLineMotion(incoming = WorkflowLinePart(incoming, 0, 1))',
                      'assertEquals(17, layout.extent(200, 12, 17f, 27f))'):
            self.assertIn(token, unit)

    def test_physical_editor_inset_can_correct_a_still_animating_disclosure(self):
        source = (MAIN / 'ui/screens/chat/conversation/WorkflowDisclosureMotion.kt').read_text()
        self.assertIn('anchoredSafeBottom = viewport.bounds()?.bottom', source)
        self.assertIn('!refreshGeometry && !safeBottomChanged', source)
        self.assertIn('!animationIdle', source)
        self.assertIn('!(anchorRequester ?: this).animationIdle && safe.bottom == anchoredSafeBottom', source)
        self.assertIn('workflowDisclosureCardClearance(turnClearance, cardBottom, safe.bottom)', source)

    def test_native_search_fixture_has_a_supported_model_before_controller_creation(self):
        fixture = (DEVICE / 'RunControlFixture.kt').read_text()
        self.assertLess(fixture.index('settings.save(initialSettings)'), fixture.index('controller=ChatController('))
        search = (DEVICE / 'ResponsesSearchSettingsActivityTest.kt').read_text()
        for token in ('initialSettings = app.daiyu.android.storage.ModelSettings(',
                      '"https://api.openai.com/v1", "gpt-4o-search-preview"',
                      'awaitModelSearchEditorClosed()', 'assertEquals(0, fixture.opens.get())',
                      'assertEquals(before.endpoint, fixture.settings.load().endpoint)'):
            self.assertIn(token, search)

    def test_preparation_callbacks_bind_by_name_after_initial_settings_was_added(self):
        for name in ('ChatSubmissionActivityTest.kt', 'ControllerBrowserSendTest.kt',
                     'ControllerTerminalSendTest.kt', 'TextSendActivityTest.kt', 'TextSendTicketTest.kt'):
            with self.subTest(source=name):
                self.assertIn('beforeModel = {', (DEVICE / name).read_text())
        job = (DEVICE / 'ControllerTerminalJobSendTest.kt').read_text()
        self.assertIn('RunControlFixture(instrumentation.targetContext)', job)
        self.assertNotIn('RunControlFixture(instrumentation.targetContext) {}', job)
        fixture = (DEVICE / 'RunControlFixture.kt').read_text()
        self.assertIn('initialSettings: ModelSettings = ModelSettings(', fixture)
        self.assertIn('beforeModel()', fixture)

    def test_all_checks_compile_device_sources_without_building_apks(self):
        workflow = (ROOT / '.github/workflows/build.yml').read_text()
        step = workflow.split('      - name: 全量设备测试源码预检（不打包、不启动模拟器）', 1)[1].split('      - name:', 1)[0]
        for token in ("inputs.check_scope == 'all'", "inputs.check_scope == 'unit'",
                      './gradlew.bat', './gradlew', ':app:compileDebugAndroidTestKotlin',
                      '-I scripts/cooperation/checks_only.init.gradle'):
            self.assertIn(token, step)
        for forbidden in (':app:assemble', ':app:package', ':app:install', ':app:connected'):
            self.assertNotIn(forbidden, step)

    def test_retained_cache_choice_does_not_call_a_detached_haptic_modifier(self):
        source = (MAIN / 'ui/screens/settings/ProviderSettingsComponents.kt').read_text()
        for token in ('val select: () -> Unit =', 'visit == menuVisit && expanded && currentEnabled',
                      'lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)',
                      'this[RetainedProviderChoice] = select', 'onClick = select'):
            self.assertIn(token, source)
        device = (DEVICE / 'RequestBodyFieldsActivityTest.kt').read_text()
        body = device.split('fun testPausedCacheChoiceCannotChangeTheDraftOrSaveAfterReopening()', 1)[1]
        self.assertIn('.config[app.daiyu.android.ui.screens.settings.RetainedProviderChoice]', body)
        self.assertNotIn('.config[SemanticsActions.OnClick].action', body)
        for token in ('realPauseResume(activity, atPause =', 'assertEquals(initial, draft)',
                      'assertNull(saved); assertEquals(0, saveCount)',
                      'assertEquals(0, fixture.opens.get())'):
            self.assertIn(token, body)

    def test_preset_commits_preserve_neighbors_not_the_old_target_snapshot(self):
        source = (DEVICE / 'SubAgentSettingsProfileSheetTest.kt').read_text()
        for method, expected in (
            ('testSettingsMenuDeleteCancelPreservesAllAndConfirmRemovesOnlyTarget', 'before.copy(profiles = listOf(neighbor))'),
            ('testSettingsRenameCancelThenConfirmPersistsOnlyTheSelectedProfile', 'expected'),
            ('testSettingsAddAndDirectEditsPersistOnlyTheSelectedPresetInDarkTheme', 'expected'),
        ):
            body = source.split('fun ' + method + '()', 1)[1].split('\n    fun ', 1)[0]
            self.assertIn('if (it.id == owner.value) it.copy(config = ' + expected + ') else it', body)
            self.assertIn('assertEquals(otherBefore, repository.snapshot(otherOwner))', body)
            self.assertIn('assertEquals(conversationBefore, repository.snapshot(conversation))', body)
        self.assertIn('SemanticsProperties.Selected', source)

    def test_skill_removal_targets_the_shared_native_delete_confirmation(self):
        source = (DEVICE / 'SkillInstallScreenTest.kt').read_text()
        self.assertIn('ready("skills-confirm-remove")', source)
        self.assertNotIn('"dialog-confirm"', source)
        production = (MAIN / 'ui/screens/settings/SkillManagementScreen.kt').read_text()
        self.assertIn('confirmModifier = Modifier.testTag("skills-confirm-remove")', production)
        self.assertIn('config[RetainedSkillRemovalCancel]', source)
        self.assertIn('mainThread { oldCancel() }', source)
        self.assertIn('assertTrue(skills.user.list().isEmpty())', source)

    def test_cas_checks_the_current_complete_schema_without_changing_cas_behavior(self):
        source = (DEVICE / 'assistants/AssistantProfileCasDatabaseTest.kt').read_text()
        self.assertIn('"enabled_skill_ids", "position", "auto_memory_write_enabled"', source)
        self.assertNotIn('assertEquals(9,', source)
        for token in ('stale { first.compareAndSet(original,', 'stale { first.compareAndSet(saved,',
                      'assertNull(restored.read(original.id))', 'assertEquals(1, winners.get())'):
            self.assertIn(token, source)
