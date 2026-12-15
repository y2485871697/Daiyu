"""检查页面恢复时布局和生命周期的源码连接。"""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
SRC = ROOT / "app/src/main/kotlin/app/daiyu/android"


class ResumeLayoutContractTest(unittest.TestCase):
    def test_chevron_presentation_is_independent_of_click_authority(self):
        text = (SRC / "ui/screens/settings/SettingsUiComponents.kt").read_text()
        row = text.split("internal fun SettingsRow(", 1)[1].split("internal fun SettingsSwitchRow(", 1)[0]
        self.assertIn("showChevron: Boolean = onClick != null", row)
        self.assertIn("} else if (showChevron) {", row)
        self.assertNotIn("} else if (onClick != null) {", row)
        # A revoked callback still removes both pointer and accessibility actions.
        self.assertIn(".then(if (onClick != null) Modifier.semantics", row)
        self.assertIn(".clickable(onClick = onClick) else Modifier)", row)
        self.assertIn("Column(Modifier.weight(1f)", row)
        for workaround in ("requiredHeight", "maxLines =", "animateContentSize", "LocalDensity"):
            self.assertNotIn(workaround, row)

    def test_all_audited_temporary_actions_keep_their_existing_chevron_slot(self):
        expected = {'ui/screens/settings/BackupScreen.kt': 2, 'ui/screens/settings/CompressionSettingsForm.kt': 1, 'ui/screens/settings/LinuxSettingsScreen.kt': 2, 'ui/screens/settings/PetSettingsScreen.kt': 1, 'ui/screens/settings/BrowserSettingsScreen.kt': 1, 'ui/screens/settings/IndependentModelScreen.kt': 1, 'ui/screens/settings/OfflineSpeechSettingsScreen.kt': 1, 'ui/screens/settings/ModelSettingsScreen.kt': 1, 'ui/screens/settings/GuiSettingsPanel.kt': 4, 'ui/screens/settings/McpSettingsScreen.kt': 2, 'ui/screens/settings/SettingsHomeScreen.kt': 1, 'ui/screens/settings/SettingsDiagnosticsHost.kt': 2, 'ui/screens/settings/RequestBodyFieldsEditor.kt': 1, 'ui/screens/settings/ProviderDirectoryPage.kt': 2, 'title/TitleModelSettingsPanel.kt': 1, 'VoiceAccountPanel.kt': 2, 'VoiceSettingsPanel.kt': 10, 'VoiceSettingsPreview.kt': 1}
        for path, count in expected.items():
            with self.subTest(path=path):
                text = (SRC / path).read_text()
                actual = text.count("showChevron = true, onClick = if")
                if path.endswith("PetSettingsScreen.kt"):
                    actual += text.count('settingsDisclosureRotation(expanded).testTag("pet-options-chevron")')
                if path.endswith("OfflineSpeechSettingsScreen.kt"):
                    actual += text.count("showChevron = !pack.ready, onClick = if")
                self.assertEqual(count, actual)
        voice = (SRC / "VoiceSettingsPanel.kt").read_text()
        self.assertIn('TextButton("保存连接设置"', voice)
        self.assertNotIn('SettingsRow("保存连接设置"', voice)
        account = (SRC / "VoiceAccountPanel.kt").read_text()
        for state in ("advancedCreation", "manualId"):
            self.assertIn(f'Modifier.settingsDisclosureRotation({state})', account)
        self.assertIn('DoubaoAccountForm(accountKeyDraft, access,', voice)
        self.assertIn('enabled = !busy && lifecycleState == Lifecycle.State.RESUMED && canConfigure()', voice)
        self.assertIn('DoubaoAccountForm(accountKey, accessDraft,', account)
        self.assertIn('enabled = accessLoaded && !busy && lifecycleState == Lifecycle.State.RESUMED && current()', account)
        form = (SRC / "DoubaoAccountForm.kt").read_text()
        self.assertIn('AccountToolbar(title, small, busy, canSave, { back() }, { save() })', form)
        toolbar = form.split('private fun AccountToolbar(', 1)[1].split('\n}', 1)[0]
        self.assertIn('Box(Modifier.size(46.dp).testTag("voice-account-save")', toolbar)
        self.assertIn('clickable(enabled = canSave && !busy, role = Role.Button, onClick = onSave)', toolbar)
        self.assertIn('if (busy) CircularProgressIndicator(', toolbar)
        self.assertIn('else Icon(DaiyuIcons.Check, "保存"', toolbar)
        self.assertNotIn('SettingsRow("保存账户"', voice + account + form)
        self.assertIn('StudioButton("保存参考声音"', voice)
        self.assertIn('enabled = !busy && selectedSample != null', voice)
        self.assertNotIn('SettingsRow("保存参考声音"', voice)

    def test_provider_revalidation_and_callback_revocation_are_preserved(self):
        route = (SRC / "ui/screens/settings/ProviderManagementRoute.kt").read_text()
        self.assertIn("checkingRegistry = true", route)
        self.assertIn("!checkingRegistry", route)
        self.assertIn("resumed = false; permit.revoke()", route)
        self.assertIn("permit = ProviderPagePermit(); resumed = true", route)
        self.assertRegex(route, r"fun current\(p: ProviderPagePermit\) = visit\.get\(\) && p\.live\.get\(\) && "
                                r"permit === p && resumed &&\s*"
                                r"lifecycle\.currentState\.isAtLeast\(Lifecycle\.State\.RESUMED\) && ownerCheck\(\)")
        self.assertRegex(route, r"val configurationEnabled = version\.let \{ current\(p\) && "
                                r"controller\.providerConfigurationAvailable\(\) &&\s*busy == null && !loading && !checkingRegistry")
        directory = route.split("ProviderDirectoryPage(", 1)[1].split("if (d != null", 1)[0]
        self.assertIn("addEnabled = configurationEnabled && registry != null", directory)
        page = (SRC / "ui/screens/settings/ProviderDirectoryPage.kt").read_text()
        templates = (SRC / "ui/screens/settings/ProviderBrandCards.kt").read_text()
        self.assertIn('directory.showTemplates && addEnabled && selectedSlots == null', page)
        self.assertIn('DaiyuIcon(DaiyuIcons.ChevronRight', templates.split('private fun TemplateEntrance', 1)[1])
        for key, action in (("openai", "onAddOpenAi"), ("claude", "onAddAnthropic"), ("doubao", "onAddSpeech")):
            self.assertIn(f'"{key}" -> {action}()', page)
            self.assertIn(f'TemplateEntrance("{key}",', templates)
            self.assertIn(f"{action} = {{ if (current(p) && configurationEnabled)", directory)
        self.assertIn("showChevron = true, onClick = if (enabled) onApiKey else null", page)

    def test_permanent_read_only_rows_do_not_gain_navigation_arrows(self):
        home = (SRC / "ui/screens/settings/SettingsHomeScreen.kt").read_text()
        rootfs = (SRC / "ui/screens/settings/LinuxRootfsPanel.kt").read_text()
        self.assertIn('"donate" -> showSponsor = true', home)
        self.assertIn("onClick = { if (entryCurrent() && entry.directory) load(entry) }", rootfs)
        row = rootfs.split("SettingsRow(entry.name", 1)[1].split('tag = "linux-rootfs-entry:', 1)[0]
        self.assertNotIn("showChevron = true", row)
        self.assertIn('onLongClickLabel = "文件操作"', row)
        offline = (SRC / "ui/screens/settings/OfflineSpeechSettingsScreen.kt").read_text()
        self.assertIn("showChevron = !pack.ready, onClick = if (pack.checking || pack.ready) null", offline)

    def test_local_catalog_action_keeps_its_icon_and_disabled_state(self):
        text = (SRC / "ui/screens/settings/LocalCatalogModelsScreen.kt").read_text()
        self.assertIn("val add = if (actions.add != null && editorEnabled && editingEnabled && selection == null", text)
        self.assertIn('ModelManagementAction("手动添加", DaiyuIcons.Add, "local-model-add"', text)
        self.assertIn('ProviderModelManagementCard(fetchingModels, onFetchModels.takeIf { editorEnabled }, add)', text)
        actions = (SRC / "ui/screens/settings/ProviderModelsComponents.kt").read_text()
        self.assertIn('if (onClick == null) Modifier.semantics { disabled() }', actions)
        self.assertIn('DaiyuIcon(icon, null, size = 20.dp, tint = tint)', actions)

    def test_collaboration_presentation_is_retained_but_authority_is_not(self):
        row = (SRC / "ui/components/SubAgentProfileRow.kt").read_text()
        self.assertIn("editor?.modelDisplayProviders?.collectAsState()?.value ?: providers", row)
        self.assertIn("editor?.modelRefreshing?.collectAsState()?.value ?: false", row)
        self.assertIn("enabled && editor?.enabled == true && !modelRefreshing", row)
        self.assertIn("profile.role, presentationProviders)", row)
        self.assertEqual(3, row.count("SubAgentGptSpeedButton(profile, presentationProviders, usable"))
        self.assertIn("SubAgentModelPickerProjector.project(providers,", row)
        self.assertIn("SubAgentProfileConfigDialog(session, editor, providers,", row)
        editor = (SRC / "ui/components/ConversationSubAgentEditor.kt").read_text()
        self.assertIn("val resolvedProvider = providerLookup(providerId)", editor)
        regression = (ROOT / "app/src/androidTest/kotlin/app/daiyu/android/SubAgentResumeGeometryActivityTest.kt").read_text()
        for assertion in ("testCollaborationCardKeepsModelAndSpeedWhileLookupIsRevoked", "source.clear()",
                          "speed.assertIsNotEnabled().performTouchInput", "reload(emptyList())", "assertEquals(saved, repository.snapshot(owner))"):
            self.assertIn(assertion, regression)

    def test_frame_regressions_use_current_semantics_and_real_pending_reads(self):
        tests = ROOT / "app/src/androidTest/kotlin/app/daiyu/android"
        provider = (tests / "ProviderDirectoryResumeGeometryActivityTest.kt").read_text()
        collaboration = (tests / "SubAgentResumeGeometryActivityTest.kt").read_text()
        for text in (provider, collaboration):
            self.assertIn("semanticsOwner.unmergedRootSemanticsNode", text)
            self.assertIn("release.await(30, TimeUnit.SECONDS)", text)
            self.assertIn("failure.compareAndSet(null, caught)", text)
        self.assertIn("fixture.settings.modelCatalog.readConfiguration", provider)
        self.assertIn("assertFalse(checkNotNull(refresh).isCompleted)", collaboration)
        self.assertIn("source.refreshAll {", collaboration)
        self.assertIn("refreshScope.cancel()", collaboration)
        search = (tests / "SearchHistoryDialogTest.kt").read_text()
        self.assertIn("node(target).assertIsDisplayed().assertHasClickAction()", search)
        self.assertIn("assertEquals(bounds, node(target).fetchSemanticsNode().boundsInRoot)", search)

    def test_global_font_density_and_refresh_rate_are_not_frozen(self):
        theme = (SRC / "ui/app/AgentAppTheme.kt").read_text()
        self.assertIn("density = platformDensity.density * appearance.interfaceScale", theme)
        self.assertIn("fontScale = platformDensity.fontScale", theme)
        activity = (SRC / "MainActivity.kt").read_text()
        self.assertIn("applyPreferredRefreshRate()", activity)
        self.assertNotIn("resources.updateConfiguration", activity)


if __name__ == "__main__":
    unittest.main()
