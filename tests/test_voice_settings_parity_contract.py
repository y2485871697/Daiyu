"""检查语音设置各入口一致性的源码连接。"""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
SRC = ROOT / 'app/src/main/kotlin/app/daiyu/android'


def source(name):
    return (SRC / name).read_text()


class VoiceSettingsParityContractTest(unittest.TestCase):
    def test_preview_click_uses_default_permission_and_retains_frozen_reference_guards(self):
        text = source('VoiceSettingsPreview.kt')
        for old in ('var consent by remember', 'else consent = frozen', 'consent?.let', '仅授权本次试听'):
            self.assertNotIn(old, text)
        self.assertIn('val frozen = personalPreview ?: runtime.prepareSpeech(profile)\n                        play(frozen)', text)
        self.assertIn('if (initialize) DaiyuConfirmDialog("启用系统语音"', text)
        play = text.split('fun play(frozen: FrozenVoiceSpeech)', 1)[1].split('DisposableEffect(host, lifecycle)', 1)[0]
        for guard in ('!current() || !allowed', '!runtime.current(frozen)', 'val token = ++request',
                      'request == token && current() && allowed && runtime.current(ready)',
                      'lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)',
                      'host.speak(host.owner, "settings-preview", sampleText)'):
            self.assertIn(guard, play)
        self.assertLess(play.index('runtime.authorizeReference(frozen)'), play.index('runtime.current(ready)'))
        self.assertLess(play.index('runtime.current(ready)'), play.index('host.speak('))

    def test_five_original_groups_and_embedded_offline_page(self):
        text = source('VoiceSettingsPanel.kt')
        for key, title in [('RECOGNITION', '语音识别'), ('READ_ALOUD', '朗读'),
                           ('CONVERSATION', '语音对话'), ('REALTIME', '豆包实时通话'), ('PERSONAL', '我的声音')]:
            self.assertIn(f'"{key}" to "{title}"', text)
        self.assertIn('val profile = if (section == "CONVERSATION")', text)
        self.assertIn('OfflineSpeechSettingsScreen(context, onBack = ::leaveChild', text)
        self.assertNotIn('onOpenOfflineSpeech', text)

    def test_speech_picker_projects_builtin_and_cached_models_without_writing_chat_catalog(self):
        dialog = source('VoiceSettingsDialogs.kt').split('internal fun VoiceModelDialog(', 1)[1].split('internal fun VoiceProviderDialog(', 1)[0]
        self.assertIn('source.speechChoices()', dialog)
        self.assertIn('source.withSpeechModel(choice)', dialog)
        self.assertIn('groupBy { it.connection.provider.slotId }', dialog)
        self.assertNotIn('SettingsModelPicker(', dialog)
        for shared in ('ChatModelPicker(', 'ChatModelPickerState(', 'ChatModelProviderUi('):
            self.assertIn(shared, dialog)
        self.assertNotIn('WindowDialog(', dialog)
        self.assertNotIn('voice-catalog-open:', dialog)
        self.assertIn('ModelCatalogEntryUi(it.speechPickerId, it.name, apiModelId = it.model)', dialog)
        self.assertIn('current = selected?.speechPickerId.orEmpty()', dialog)
        self.assertIn('includeSpeech = true', dialog)
        self.assertIn('it.connection.provider.slotId == provider && it.speechPickerId == model', dialog)
        self.assertIn('if (identity.isBlank()) "model:$model" else "local:$identity"', dialog)
        model_source = source('ui/screens/settings/SettingsModelSource.kt')
        speech = model_source.split('fun speechChoices()', 1)[1].split('fun providerName(', 1)[0]
        self.assertIn('SpeechModelCapabilities.builtInModels', speech)
        self.assertIn('.filter { SpeechModelCapabilities.readAloud(it.selection.record.id) }', speech)
        self.assertIn('if (SpeechModelCapabilities.readAloud(current)', speech)
        self.assertIn('require(SpeechModelCapabilities.readAloud(value.model))', speech)
        self.assertIn('catalog.revision == cached.selection.expectedRevision', speech)
        self.assertIn('it == cached.selection.record', speech)
        self.assertNotIn('save(', speech)
        self.assertIn('voice = initial.voice.takeIf', dialog)

    def test_selection_only_voice_dialogs_share_sheet_without_close_buttons(self):
        text = source('VoiceSettingsDialogs.kt')
        for name in ('VoiceChoiceDialog', 'VoiceProviderDialog'):
            dialog = text.split(f'internal fun {name}(', 1)[1].split('\n@Composable', 1)[0]
            self.assertIn('ChatSelectionSheet(title, onDismiss = onDismiss, showCloseButton = false', dialog)
            self.assertNotIn('WindowDialog(', dialog)
            self.assertNotIn('TextButton(', dialog)
        tone = text.split('internal fun VoiceToneDialog(', 1)[1]
        self.assertIn('VoiceTonePicker(title, initial, choices.map { (id, label) -> VoiceToneOption(id, label) }', tone)
        self.assertIn('onSelect, onDismiss, Modifier.testTag("voice-tone-dialog")', tone)
        picker = source('VoiceTonePicker.kt')
        self.assertIn('ChatSelectionSheet(title = title,', picker)
        self.assertIn('onDismiss = onDismiss,', picker)
        self.assertIn('showCloseButton = false', picker)
        self.assertIn('options.distinctBy { it.id }', picker)
        self.assertIn('listOf("女声", "男声", "其他音色", "个人音色")', picker)
        self.assertIn('val selected = voice.id == selectedId', picker)
        self.assertIn('onClick = { onSelect(voice.id) }', picker)
        self.assertNotIn('WindowDialog(', picker)
        self.assertNotIn('TextButton(', picker)
        panel = source('VoiceSettingsPanel.kt')
        self.assertIn('"VOICE" -> VoiceToneDialog(', panel)
        self.assertIn('"DUPLEX_VOICE" -> VoiceToneDialog(', panel)
        advanced = panel.split('"ASR_ADVANCED" -> ChatSelectionSheet(', 1)[1].split('"DUPLEX_VOICE"', 1)[0]
        self.assertIn('showCloseButton = false', advanced)
        editor = text.split('internal fun VoiceTextDialog(', 1)[1].split('\n@Composable', 1)[0]
        self.assertIn('MiuixDialogActions("保存", onCancel = onDismiss', editor)

    def test_clone_account_uses_secret_eye_and_explicit_toolbar_save(self):
        panel = source('VoiceSettingsPanel.kt')
        account = panel.split('if (child == "DOUBAO_ACCOUNT") {', 1)[1].split('val pageTitle =', 1)[0]
        form = source('DoubaoAccountForm.kt')
        self.assertIn('AccountSecret("API Key", "填写 API Key", apiKey, enabled && keyEditable', form)
        self.assertIn('SettingsTextField(if (label == "API Key") "声音复刻 API Key" else label', form)
        self.assertIn('password = true, enabled = enabled, compact = true, embedded = true', form)
        self.assertIn('AccountToolbar(title, small, busy, canSave, { back() }, { save() })', form)
        self.assertIn('uri.openUri("https://console.volcengine.com/speech/app")', form)
        self.assertIn('uri.openUri("https://console.volcengine.com/iam/keymanage/")', form)
        for required in ('DoubaoAccountForm(accountKeyDraft, access', 'onEdit = { accountKeyDraft = it;',
                         'enabled = !busy && lifecycleState == Lifecycle.State.RESUMED && canConfigure()',
                         'runtime.saveAccount(value)', 'key = accountKeyDraft.trim()',
                         'child = null; accountKeyDraft = ""', '账户未保存，请检查密钥后重试。'):
            self.assertIn(required, account)
        self.assertLess(account.index('accounts.saveDoubaoAccess('), account.index('runtime.saveAccount(value)'))
        self.assertNotIn('SettingsRow("保存账户"', account)
        self.assertNotIn('save(draft', account)

    def test_account_modes_share_drafts_not_secret_visibility_or_storage(self):
        form = source('DoubaoAccountForm.kt').split('internal const val DOUBAO_ACCESS_FAILURE', 1)[0]
        for marker in ('var compact by remember { mutableStateOf(false) }', '"精简" else "表单"',
                       'key(compact, decision, busy)', 'if (compact && expanded != group)',
                       'expanded = if (expanded == group) null else group', '"收起"',
                       'val pairChanged = access.changed(apiKey)', 'keyChanged || pairChanged',
                       'access.ak.isNotBlank() && access.sk.isNotBlank() && !access.mismatched(apiKey)',
                       'AccountSecret("AK", "Access Key ID", access.ak',
                       'AccountSecret("SK", "Secret Access Key", access.sk',
                       '"待补全"', '"已配置"', '"已修改"', '"未配置"',
                       'AccountDecision.Discard', 'ask(AccountDecision.ChangeKey', 'ask(AccountDecision.ChangeId',
                       'expanded = if (apiKey.isBlank()) AccountGroup.Speech else AccountGroup.Access'):
            self.assertIn(marker, form)
        for forbidden in ('rememberSaveable', 'preferences.', 'projects.list(', 'DEMO'):
            self.assertNotIn(forbidden, form)
        self.assertIn('else settingsPageBackground()', form)
        self.assertIn('MiuixTheme.colorScheme.background != Color.Black', form)
        self.assertIn('.background(studioSurface(), RoundedCornerShape(', form)

    def test_doubao_without_account_opens_browsing_home_and_only_then_requests_credentials(self):
        panel = source('VoiceSettingsPanel.kt')
        entry = panel.split('"PERSONAL" -> item', 1)[1].split('SettingsRow("MiMo 语音"', 1)[0]
        self.assertIn('if (selected != null && runtime.accountCurrent(selected)) accountPage = selected', entry)
        self.assertIn('else child = "DOUBAO_VOICES"', entry)
        self.assertNotIn('else child = "DOUBAO_ACCOUNT"', entry)
        empty_route = panel.split('if (child == "DOUBAO_VOICES") {', 1)[1].split('if (child == "DOUBAO_ACCOUNT")', 1)[0]
        self.assertIn('VoicePersonalEmptyPage(isCurrent = ::current', empty_route)
        self.assertIn('child = "DOUBAO_ACCOUNT"', empty_route)
        self.assertNotIn('ProductionVoiceAccountPage(', empty_route)
        empty = source('VoicePersonalScaffold.kt').split('internal fun VoicePersonalEmptyPage(', 1)[1]
        for marker in ('"豆包语音"', '"还没有声音"', '"先配置账户，再添加自己的声音。"',
                       '"voice-account-configure"', 'VoiceAccountSettingsSheet(',
                       'isEnabled = { it == "ACCOUNT" && isCurrent() }'):
            self.assertIn(marker, empty)
        self.assertNotIn('runtime.', empty)
        self.assertNotIn('preview', empty)
        self.assertNotIn('VoiceConfiguration(', empty)
        choice = source('VoiceSettingsDialogs.kt').split('internal fun VoiceChoiceDialog(', 1)[1].split('internal fun VoiceModelDialog(', 1)[0]
        self.assertIn('enabled = isEnabled(id)', choice)
        self.assertIn('if (isEnabled(id)) onSelect(id)', choice)

    def test_doubao_has_two_actions_and_home_keeps_settings_menu(self):
        scaffold = source('VoicePersonalScaffold.kt').split('internal fun VoicePersonalEmptyPage(', 1)[0]
        self.assertIn('Column(Modifier.padding(horizontal = gutter).widthIn(', scaffold)
        self.assertIn('testTag("voice-account-menu")', scaffold)
        self.assertIn('Icon(DaiyuIcons.Settings, "声音设置"', scaffold)
        leaf = source('VoiceAccountPanel.kt')
        self.assertIn('DoubaoVoiceEntry("制作声音", DaiyuIcons.Voice, Modifier.weight(1f).testTag("voice-account-add")', leaf)
        self.assertIn('DoubaoVoiceEntry("导入声音", DaiyuIcons.Import, Modifier.weight(1f).testTag("voice-account-import")', leaf)
        self.assertIn('VoicePersonalScaffold(title, ::back', leaf)
        self.assertIn('if (addMenu) VoiceAddSheet(', leaf)
        menu = source('VoicePersonalMenus.kt')
        self.assertIn('VoiceActionItem("CREATE", "用录音制作声音", DaiyuIcons.Voice)', menu)
        self.assertIn('VoiceActionItem("IMPORT", "导入已有声音", DaiyuIcons.File)', menu)
        self.assertIn('if (page == "LIST")', leaf)

    def test_saved_doubao_account_editor_returns_real_new_snapshot(self):
        leaf = source('VoiceAccountPanel.kt')
        account = leaf.split('if (page == "ACCOUNT") {', 1)[1].split('return@PageBackStack', 1)[0]
        self.assertIn('remember(resources, frozenConfiguration.revision, accessLoaded, page == "ACCOUNT")', leaf)
        self.assertIn('accessLoaded && hasAccess && !accessUnreadable', leaf)
        self.assertIn('DoubaoAccessDraft(frozenConfiguration.key, ak, sk)', leaf)
        self.assertNotIn('hasSavedAccess', account)
        self.assertIn('keyEditable = onAccountKeyChange != null', account)
        self.assertIn('DoubaoAccountForm(accountKey, accessDraft', account)
        self.assertIn('onSave = ::saveAccount', account)
        self.assertLess(leaf.index('resources.saveDoubaoAccess('), leaf.index('checkNotNull(onAccountKeyChange).invoke(key)'))
        self.assertNotIn('SettingsRow("保存账户"', account)
        page = source('ProductionVoiceAccountPage.kt')
        saved = page.split('onAccountKeyChange = { key ->', 1)[1].split('stopPreviewStrictly = {', 1)[0]
        self.assertLess(saved.index('runtime.saveAccount('), saved.index('runtime.accountConfigurations.value[frozen.engine]'))
        self.assertIn('runtime.accountCurrent(updated) && onAccountSaved != null', saved)
        self.assertIn('active.set(false); preview.close(); onAccountSaved(updated)', saved)
        panel = source('VoiceSettingsPanel.kt')
        self.assertIn('accountPage == accountConfiguration && runtime.accountCurrent(updated)', panel)
        self.assertIn('LaunchedEffect(personalAccounts, lifecycleState, child, accountLoadState, busy, accountReadError)', panel)
        self.assertIn('updated != opened && runtime.accountCurrent(updated)) accountPage = updated', panel)

    def test_doubao_slot_and_recording_details_match_existing_flows_without_new_requests(self):
        leaf = source('VoiceAccountPanel.kt')
        self.assertIn('personalVoiceSlots(creationCandidates ?: voices, creating = true, postpaid = false)', leaf)
        self.assertIn('val importSlots = importCandidates.filter { it.canImport }', leaf)
        self.assertIn('personalVoiceSlotTitle(voice, index)', leaf)
        self.assertIn('voiceSlotSummary(voice)', leaf)
        self.assertIn('.sortedWith(compareBy<PersonalVoices.Voice> { it.unused }.thenBy { it.name })', leaf)
        self.assertIn('if (voice.name == voice.id) "音色名额 ${index + 1}" else voice.name', leaf)
        self.assertIn('OpenableColumns.DISPLAY_NAME', leaf)
        self.assertIn('LaunchedEffect(sampleUri, lifecycleState, frozenConfiguration.revision)', leaf)
        self.assertIn('if (current() && sampleUri == uri) sampleName = label', leaf)
        self.assertIn('if (sampleUri == null) "从设备选择单人录音" else sampleName', leaf)
        self.assertIn('SettingsSwitchRow("我有权使用此录音并同意本次上传制作", agreed', leaf)
        self.assertIn('StudioAction("确认上传并制作"', leaf)
        project = leaf.split('if (projectPicker && page == "SYNC") ChatSelectionSheet(', 1)[1].split('voiceMenu?.let', 1)[0]
        self.assertIn('showCloseButton = false', project)
        self.assertIn('item.name.takeIf { it != item.displayName }', project)
        self.assertNotIn('TextButton("关闭"', project)
        self.assertIn('复制已复刻成功的音色 ID', leaf)
        self.assertIn('resources.voices.importPurchased(speech!!, a, s, p)', leaf)
        self.assertIn('resources.voices.create(speech!!, sample, n, slot, confirmed = true)', leaf)
        self.assertIn('resources.voices.importExisting(speech!!, id, n)', leaf)
        self.assertIn('action != "REMOVE" || !voice.uncertain', leaf)
        self.assertIn(
            '"REMOVE" -> if (!latestVoice.uncertain) ask(null) {\n'
            '                            preview.stop(); withContext(Dispatchers.IO) { resources.voices.removeLocal(latestVoice) }\n'
            '                        }',
            leaf)
        self.assertIn(
            'if (pending.label == null) VoiceLocalRemovalSheet(onConfirm = confirm, onDismiss = { confirmation = null })',
            leaf)
        removal = source('voice/account/PersonalVoices.kt').split(
            '    @Synchronized fun removeLocal(', 1)[1].split(
            '    @Synchronized fun accept(', 1)[0]
        self.assertEqual(
            'voice: Voice) {\n'
            '        require(mutable.value.none { it.account == voice.account && it.id == voice.id && it.uncertain }) {\n'
            '            "提交结果未知，请保留原音色并查询状态"\n'
            '        }\n'
            '        persist(mutable.value.filterNot { it.account == voice.account && it.id == voice.id })\n'
            '        removed.add(voice.account to voice.id)\n'
            '    }\n',
            removal)

    def test_mimo_preview_editor_has_its_own_shared_card_and_keeps_text_pipeline(self):
        panel = source('VoiceSettingsPanel.kt')
        mimo = source('MimoStudio.kt')
        studio = source('VoiceStudio.kt')
        self.assertIn('MimoStudio(runtime, profile, connection, voices', panel)
        self.assertIn('"voice-mimo-preview-card"', studio)
        self.assertIn('draft.text = it.take(300)', studio)
        self.assertIn('sampleText = studio.text', mimo)
        self.assertIn('runtime.preparePersonalPreview(connection, voice.id)', mimo)
        self.assertIn('it.providerId == connection?.referenceOwner()', mimo)
        self.assertIn('studio.text.isNotBlank()', mimo)
        self.assertIn('assistantPreviewPalette()', studio)
        self.assertIn('if (c.dark)', studio)
        self.assertIn('OptionSelectionSheet("试听语速"', studio)
        self.assertNotIn('用于朗读', panel + mimo)
        self.assertNotIn('runtime.save', mimo)

    def test_reference_voice_save_uses_theme_pill_without_changing_import_boundary(self):
        panel = source('VoiceSettingsPanel.kt')
        button = panel.split('StudioButton("保存参考声音"', 1)[1].split('if (notice.isNotBlank())', 1)[0]
        for required in ('padding(horizontal = StudioFormInset).fillMaxWidth().testTag("voice-sample-save")',
                         'enabled = !busy && selectedSample != null, onClick = {',
                         'enabled = !busy && selectedSample != null',
                         'selection.configuration == mimoConnection()',
                         'runtime.personal.import(context, selection.value, selection.name, selection.configuration.referenceOwner())',
                         'selectedSample = null', '录音未保存，请检查名称及 MP3 / WAV 文件。'):
            self.assertIn(required, button)
        self.assertNotIn('SettingsRow("保存参考声音"', panel)
        self.assertNotIn('runtime.saveAccount', button)
        self.assertNotIn('remote.', button)
        self.assertIn('"支持 MP3 / WAV，参考录音不超过 7.5 MB。", "voice-sample-import", horizontalInset = StudioFormInset', panel)

    def test_speech_and_account_tickets_recheck_configuration_before_loading_credentials(self):
        text = source('ui/screens/settings/SettingsModelSource.kt')
        speech = text.split('fun speechChoices()', 1)[1].split('fun <T> withSpeechModel(', 1)[0]
        providers = text.split('fun voiceProviders(', 1)[1].split('fun <T> withVoiceProvider(', 1)[0]
        for enumeration in (speech, providers):
            self.assertIn('readConfiguration { revision ->', enumeration)
            self.assertIn('SettingsVoiceProviderChoice(editor, provider.name, endpoint, revision)', enumeration)
        for marker, end, check in [
            ('fun <T> withSpeechModel(', 'private fun checkSpeechConnection(', 'choice.connection.configurationRevision'),
            ('fun <T> withVoiceProvider(', '/** Credentials exist', 'choice.configurationRevision'),
        ]:
            consume = text.split(marker, 1)[1].split(end, 1)[0]
            self.assertIn('readConfiguration { revision ->', consume)
            self.assertLess(consume.index(f'check(revision == {check})'), consume.index('store.load()'))
        ticket = text.split('internal data class SettingsVoiceProviderChoice(', 1)[1].split('internal data class SettingsSpeechModelChoice(', 1)[0]
        self.assertIn('val configurationRevision: Long,', ticket)
        self.assertNotIn('revision >= 0', speech + providers)

    def test_dirty_return_flushes_and_saving_failure_retains_both_profiles(self):
        panel = source('VoiceSettingsPanel.kt')
        leave = panel.split('fun leavePage(', 1)[1].split('fun leaveChild()', 1)[0]
        self.assertLess(leave.index('runtime.save(pending, target)'), leave.index('if (current()) after()'))
        self.assertIn('onSaved = { if (draft.instructions == pending.instructions)', panel)
        self.assertIn('multiline = true, enabled = !busy', panel)
        runtime = source('ControllerVoiceRuntime.kt')
        save = runtime.split('suspend fun save(', 1)[1].split('suspend fun saveAccount(', 1)[0]
        self.assertIn('failed = true', save)
        self.assertIn('persist("voice_save_unconfirmed")', save)
        persist = runtime.split('private suspend fun persist(', 1)[1].split('fun accountCurrent(', 1)[0]
        self.assertIn('check(vault.load().apiKey == encoded)', persist)
        self.assertLess(persist.index('vault.save(envelope(encoded))'), persist.index('check(vault.load().apiKey == encoded)'))
        self.assertLess(persist.index('check(vault.load().apiKey == encoded)'), persist.index('publish(next); failed = false'))
        self.assertNotIn('VoiceProfileEnvelope(emptyMap()', save)

    def test_personal_accounts_do_not_replace_the_whole_playback_profile(self):
        page = source('ProductionVoiceAccountPage.kt')
        self.assertIn('if (standalone) runtime.accountCurrent(frozen)', page)
        self.assertIn('if (standalone) runtime.saveAccount', page)
        self.assertIn('val next = current.withSpeech(speech)', page)
        self.assertIn('setCloudEnabled(profile, true)', page)
        runtime = source('ControllerVoiceRuntime.kt')
        account_save = runtime.split('suspend fun saveAccount(', 1)[1].split('fun accountCurrent(', 1)[0]
        self.assertLess(account_save.index('failed = true'), account_save.index('invalidateSpeech()'))
        self.assertIn('publish(next); failed = false', account_save)

    def test_demo_is_not_a_billable_synthesis_or_an_acceptance_action(self):
        leaf = source('voice/account/PersonalVoicePreview.kt')
        self.assertIn('demoOnly = true', leaf)
        self.assertNotIn('voice.tts && voice.accepted', leaf)
        host = source('ActivityVoiceAccountPreviewHost.kt')
        self.assertIn('if (request.demoOnly) fetchVoiceResource(request.demoUrl, calls)', host)
        resource = source('VoiceResourceFetch.kt')
        self.assertIn('Request.Builder().url(url).get().build()', resource)
        self.assertIn('MAX_DEMO_BYTES = 8 * 1024 * 1024', resource)
        self.assertIn('output.size() + count <= MAX_DEMO_BYTES', resource)
        self.assertNotIn('Authorization', resource)
        self.assertNotIn('accept(', leaf)

    def test_voice_modes_are_filtered_and_rechecked_at_execution(self):
        menus = source('ui/screens/chat/conversation/ChatMenus.kt')
        self.assertIn('.filter { it.action in available }', menus)
        self.assertNotIn('entry.action != ChatMenuAction.VOICE_DOUBAO', menus)
        composer = source('ui/screens/chat/conversation/ChatComposer.kt')
        self.assertIn('val toolbarEnabled = toolEntriesEnabled && !editing', composer)
        self.assertIn('val voiceMenuEnabled = toolbarEnabled && state.voiceModes.isNotEmpty()', composer)
        self.assertIn('onClick = { if (callUi != null || state.voiceMode in state.voiceModes) actions.onVoice() }', composer)
        self.assertIn('enabled = pageActive && (callUi != null || voiceMenuEnabled)', composer)
        self.assertIn('voiceModes && voiceMenuEnabled && callUi == null', composer)
        self.assertNotIn('state.voiceModes.single()', composer)
        main = source('MainActivity.kt')
        self.assertIn('if (!VoiceSettingsPreferences(applicationContext).enabled(feature)) return@voice', main)
        self.assertIn('remoteVoice.startDuplex', main)
        self.assertIn('cfg.dictation == "SYSTEM" -> UniversalRecognitionConfiguration.Offline', main)


if __name__ == '__main__':
    unittest.main()
