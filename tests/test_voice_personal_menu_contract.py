"""My Voices action-sheet visuals and accent wiring; no account operations."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
SRC = ROOT / "app/src/main/kotlin/app/daiyu/android"


class VoicePersonalMenuContractTest(unittest.TestCase):
    def test_only_personal_navigation_menus_use_action_sheets(self):
        panel = (SRC / "VoiceAccountPanel.kt").read_text()
        scaffold = (SRC / "VoicePersonalScaffold.kt").read_text()
        self.assertIn("if (menu) VoiceAccountSettingsSheet(", panel)
        self.assertIn("if (addMenu) VoiceAddSheet(", panel)
        self.assertIn("onSelect = { navigate(it) }", panel)
        self.assertIn("onSelect = { beginFlow(it) }", panel)
        self.assertIn("if (menu) VoiceAccountSettingsSheet(", scaffold)
        self.assertIn('isEnabled = { it == "ACCOUNT" && isCurrent() }', scaffold)
        self.assertIn('if (isCurrent() && it == "ACCOUNT")', scaffold)
        self.assertIn("VoiceChoiceDialog(voice.name,", panel)
        self.assertIn("SettingsRadioRow", (SRC / "VoiceSettingsDialogs.kt").read_text())

    def test_empty_and_filtered_messages_coexist_with_list_and_feedback(self):
        panel = (SRC / "VoiceAccountPanel.kt").read_text()
        scaffold = (SRC / "VoicePersonalScaffold.kt").read_text()
        self.assertIn('if (studioRows.isEmpty()) item', panel)
        self.assertIn('testTag("voice-account-empty-message")', panel)
        self.assertIn('if (visibleVoices.isEmpty()) "还没有声音。', panel)
        self.assertIn('else "没有匹配的声音。"', panel)
        self.assertIn('items(studioRows.size, key = { studioRows[it].id })', panel)
        self.assertIn('StudioLibraryHeader(studio, visibleVoices.size)', panel)
        self.assertIn('if (notice.isNotBlank()) item { SettingsNote(notice) }', panel)
        self.assertIn('previewState.error?.let { value -> item { SettingsNote(value, error = true) } }', panel)
        self.assertIn('if (lifecycleState == Lifecycle.State.RESUMED && !latestConfigurationCurrent()) item { SettingsNote(', panel)
        self.assertIn('content = content', scaffold)

    def test_sheet_reuses_attachment_shell_and_row_geometry(self):
        menu = (SRC / "VoicePersonalMenus.kt").read_text() if (SRC / "VoicePersonalMenus.kt").exists() else ""
        self.assertIn("ChatSelectionSheet(title", menu)
        self.assertIn("showCloseButton = false, titleFontSize = 18.sp", menu)
        for token in ("heightIn(max = 440.dp)", "verticalScroll(rememberScrollState())",
                      "heightIn(min = 56.dp)", "RoundedCornerShape(12.dp)",
                      "padding(horizontal = 12.dp, vertical = 14.dp)",
                      "Arrangement.spacedBy(16.dp)", "Modifier.size(38.dp)",
                      "fontSize = 16.sp, lineHeight = 24.sp", "Modifier.size(18.dp)",
                      "DaiyuIcons.ChevronRight", "Role.Button"):
            self.assertIn(token, menu)
        self.assertNotIn("SettingsRadioRow", menu)
        self.assertNotIn("height(440.dp)", menu)
        self.assertNotIn("RadioButton", menu)
        self.assertNotIn("resources.", menu)
        self.assertNotIn("execute(", menu)

    def test_voice_menus_inherit_content_sized_shared_header(self):
        menu = (SRC / "VoicePersonalMenus.kt").read_text()
        self.assertIn('titleFontSize = 18.sp', menu)
        self.assertNotIn('compact =', menu)
        self.assertNotIn('height =', menu)
        shell = (SRC / "ui/screens/chat/conversation/ChatSelectionSheet.kt").read_text()
        for token in ('if (height == null) Modifier.heightIn(max = available)',
                      'padding(bottom = 8.dp)',
                      'padding(bottom = 12.dp)',
                      'heightIn(min = if (showCloseButton) 40.dp else 0.dp)',
                      'Column(Modifier.fillMaxWidth().weight(1f, fill = height != null)',
                      'if (showCloseButton) Box(Modifier.size(40.dp)',
                      'PreviewDialog(onDismiss, bottomSheet = true, dismissEnabled = dismissEnabled, automaticPopup = automaticPopup)'):
            self.assertIn(token, shell)

    def test_android_spacing_regression_measures_local_gap_not_the_scrim(self):
        visual = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/VoicePersonalVisualActivityTest.kt').read_text()
        for token in ('bounds.first().top - title.bottom', '12f * menuDensity',
                      'sheet.bottom - bounds.last().bottom', '17f * menuDensity',
                      'listOf(false, true)', 'listOf(1f, 1.3f)',
                      'assertHeightIsAtLeast(56.dp)', 'testDisabledSyncAndBackOrOutsideNeverDispatchAnAction'):
            self.assertIn(token, visual)

    def test_action_ids_icons_order_and_disabled_guard_are_kept(self):
        menu = (SRC / "VoicePersonalMenus.kt").read_text() if (SRC / "VoicePersonalMenus.kt").exists() else ""
        for token in ('"CREATE", "用录音制作声音", DaiyuIcons.Voice',
                      '"IMPORT", "导入已有声音", DaiyuIcons.File',
                      '"ACCOUNT", "声音复刻账户", DaiyuIcons.Key',
                      '"SYNC", "同步音色名额", DaiyuIcons.Refresh',
                      'if (isEnabled(item.id)) onSelect(item.id)',
                      'enabled = enabled', 'indication = null'):
            self.assertIn(token, menu)
        self.assertLess(menu.index('"CREATE"'), menu.index('"IMPORT"'))
        self.assertLess(menu.index('"ACCOUNT"'), menu.index('"SYNC"'))

    def test_add_button_uses_same_primary_pair_as_done(self):
        scaffold = (SRC / "VoicePersonalScaffold.kt").read_text()
        self.assertIn("val c = assistantPreviewPalette()", scaffold)
        self.assertIn(".background(c.primary)", scaffold)
        self.assertIn('DaiyuIcons.Add, "添加声音", Modifier.size(24.dp), tint = c.onPrimary', scaffold)
        self.assertNotIn("MiuixTheme.colorScheme.primary", scaffold)
        self.assertIn("size(56.dp).clip(RoundedCornerShape(18.dp))", scaffold)
        self.assertIn('testTag("voice-account-add")', scaffold)

    def test_record_actions_share_studio_without_changing_read_aloud(self):
        panel = (SRC / "VoiceAccountPanel.kt").read_text()
        row = (SRC / 'VoiceStudio.kt').read_text().split('fun StudioVoiceRow(', 1)[1].split('fun StudioSteps', 1)[0]
        for token in ('Modifier.size(48.dp)', 'ChatPreviewIcons.Play', 'DaiyuIcons.Pause',
                      'ChatPreviewIcons.More', 'testTag("voice-preview:', 'testTag("voice-menu:',
                      'if (started) Text("试听中"', 'selected = selectedForPreview'):
            self.assertIn(token, row)
        for token in ('preview.toggle(speech!!, voice, studio.rate, studio.waveform)', 'voice.tts && voice.demo.isNotBlank()',
                      'preview.stop(); studio.selectedId = voice.id', 'playing && !previewState.loading',
                      'if (checkingId == voice.id) "正在查询制作状态…" else voiceStatus(voice)',
                      'resources.voices.find(voice.id, speech!!) == voice'):
            self.assertIn(token, panel)
        self.assertNotIn('onSelect(frozenConfiguration,', panel)
        demo = panel.split('fun playDemo(', 1)[1].split('fun playText(', 1)[0]
        self.assertNotIn('playConfirmed', demo)
        custom = panel.split('fun playText(', 1)[1].split('fun navigate(', 1)[0]
        self.assertIn('!voice.accepted', custom)
        self.assertIn('preview.playConfirmed(speech!!, voice, text, speed, studio.waveform)', custom)
        for path in (demo, custom):
            self.assertNotIn('ask(', path)
            self.assertIn('execute(showCompletion = false)', path)
            self.assertIn('resources.voices.find(voice.id, speech!!) == voice', path)
        self.assertIn('if (showCompletion && operationCurrent()', panel)
        self.assertNotIn('列表播放原样音。', panel)
        self.assertNotIn('仅在本页试听，', (SRC / 'MimoStudio.kt').read_text())

    def test_preview_card_uses_the_player_clock_and_no_microphone(self):
        studio = (SRC / 'VoiceStudio.kt').read_text()
        self.assertEqual(2, studio.count('if (active) DaiyuIcons.Pause else ChatPreviewIcons.Play'))
        self.assertIn('StudioButton(if (active) "停止" else "试听"', studio)
        self.assertNotIn('付费试听', studio)
        self.assertIn('if (started) draft.waveform else null', studio)
        meter = (SRC / 'PreviewAudioMeter.kt').read_text()
        for token in ('player.currentPosition', 'Dispatchers.Default', 'extractor.release()', 'codec.release()', 'output.end(this'):
            self.assertIn(token, meter)
        for token in ('AudioRecord', 'RECORD_AUDIO', 'Visualizer(', 'MediaPlayer()'):
            self.assertNotIn(token, meter)
        for host in ('ActivityVoiceAccountPreviewHost.kt', 'RemoteVoiceHostPlayer.kt'):
            source = (SRC / host).read_text()
            self.assertIn('start(scope, checkNotNull(file), source)', source)
            self.assertIn('meter?.stop()', source)

    def test_provider_has_a_separate_bordered_sheet_style(self):
        form = (SRC / 'StudioForms.kt').read_text()
        self.assertIn('if (!inSheet) studioSurface() else if (c.dark)', form)
        self.assertIn('if (inSheet) Modifier.border(1.dp, edge, shape)', form)
        self.assertIn('inSheet = true', (SRC / 'VoiceSettingsPanel.kt').read_text())
        self.assertIn('StudioProvider(providerLabel, enabled)', (SRC / 'MimoStudio.kt').read_text())

    def test_record_menu_has_status_local_rename_and_removal_with_live_summary(self):
        panel = (SRC / "VoiceAccountPanel.kt").read_text()
        self.assertIn('voiceMenu?.let { pending ->', panel)
        menu = panel.split('voiceMenu?.let { pending ->', 1)[1].split('confirmation?.let', 1)[0]
        self.assertIn('listOf("QUERY" to "查看状态", "RENAME" to "修改名称", "REMOVE" to "移除本机记录")', menu)
        self.assertIn('resources.voices.refresh(latestVoice, speech!!)', menu)
        self.assertIn('resources.voices.removeLocal(latestVoice)', menu)
        self.assertIn('action != "REMOVE" || !voice.uncertain', menu)
        self.assertIn('"REMOVE" -> if (!latestVoice.uncertain)', menu)
        self.assertIn('voices.firstOrNull { it.account == pending.account && it.id == pending.id }', menu)
        self.assertIn('val latestVoice = resources.voices.state.value.firstOrNull', menu)
        self.assertIn('enabled && current() && latestVoice != null', menu)
        for old in ('"ERROR"', '"SELECT"', '错误详情', '用于朗读'):
            self.assertNotIn(old, menu)
        status = panel.split('internal fun voiceStatus(', 1)[1].split('internal fun voiceSlotSummary', 1)[0]
        for token in ('voice.status == 1', '"训练中"', 'voice.status == 2', '"训练成功"',
                      'voice.status == 3', '"训练失败"', '"已激活，无法再次制作"', '"状态查询失败，请重试"'):
            self.assertIn(token, status)
        self.assertNotIn('voice.status == 3 || voice.error.isNotBlank()', status)
        self.assertNotIn('voice.accepted', status)


if __name__ == "__main__":
    unittest.main()
