"""Quota-sync presentation contracts; no credentials, network or cloud mutations."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
SRC = ROOT / "app/src/main/kotlin/app/daiyu/android"


def body(text, marker):
    start = text.index("{", text.index(marker))
    depth = 0
    for index in range(start, len(text)):
        depth += (text[index] == "{") - (text[index] == "}")
        if depth == 0:
            return text[start + 1:index]
    raise AssertionError(f"Unclosed block: {marker}")


class VoiceSyncLayoutContractTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.panel = (SRC / "VoiceAccountPanel.kt").read_text()
        cls.form = (SRC / "DoubaoAccountForm.kt").read_text()
        cls.sync = body(cls.panel, 'if (page == "SYNC")')

    def test_project_and_console_cards_surround_the_primary_read_action(self):
        cards = ["project", "read", "console"]
        positions = []
        for card in cards:
            container = 'Box' if card == 'read' else 'StudioPanel'
            marker = f'item {{ {container}(Modifier.testTag("voice-sync-{card}-card"))'
            self.assertEqual(1, self.sync.count(marker))
            positions.append(self.sync.index(marker))
        self.assertEqual(sorted(positions), positions)
        self.assertNotIn('VoiceSettingsCard', self.sync)
        self.assertNotIn('.background(', self.sync)
        self.assertNotIn('.clip(', self.sync)
        self.assertNotIn('TextButton(', self.sync)

    def test_stats_are_gated_by_successful_read_and_current_project(self):
        self.assertIn('if (slots != null) StudioQuotaStats(slots)', self.sync)
        self.assertIn('feedback.visit == origin && ak == a && sk == s && project == p) quota = result', self.sync)
        self.assertIn('quota = null', body(self.panel, 'fun selectProject('))
        storage = (SRC / 'voice/account/PersonalVoices.kt').read_text()
        self.assertIn('val byId = state.value.filter { it.account == account.fingerprint }', storage)
        self.assertIn('onComplete(slots.mapNotNull { byId[it.id] })', storage)

    def test_credentials_use_compact_trailing_eyes_and_clear_stale_secret(self):
        self.assertNotIn('SettingsTextField(', self.sync)
        credentials = self.form.split('AccountCard(AccountGroup.Access,', 1)[1].split('notices()', 1)[0]
        for key in ('AK', 'SK'):
            self.assertIn(f'AccountSecret("{key}",', credentials)
        editor = body(self.form, 'private fun AccountSecret(')
        self.assertIn('SettingsTextField(', editor)
        self.assertIn('password = true, enabled = enabled, compact = true, embedded = true', editor)
        self.assertIn('editAccess(it, access.sk)', credentials)
        self.assertIn('editAccess(access.ak, it)', credentials)
        edit = body(self.form, 'fun editAccess(')
        self.assertIn('if (id != access.ak && access.sk.isNotBlank())', edit)
        self.assertIn('ask(AccountDecision.ChangeId, id)', edit)
        confirm = body(self.form, 'onConfirm =')
        self.assertIn('access.edit(apiKey, value, "")', confirm)
        self.assertIn('access.switchKey(value)', confirm)
        self.assertIn('if (original(key)) edit(key, savedAk, savedSk) else edit(key, "", "")', self.form)
        self.assertIn('if (!draft.changed(target.key)) return null', self.form)
        self.assertIn('!mismatched(key) && ak.isBlank() == sk.isBlank()', self.form)
        self.assertIn('access.valid(apiKey)', self.form)
        self.assertNotIn('preferences.load(', self.form)
        self.assertNotIn('resources.', credentials)
        self.assertNotIn('execute', credentials)

    def test_current_project_fetches_before_opening_without_cached_list_gate(self):
        project = body(self.sync, 'StudioPanel(Modifier.testTag("voice-sync-project-card"))')
        self.assertEqual(1, project.count('StudioItem('))
        self.assertIn('StudioItem("当前项目", summary = if (hasAccess) project', project)
        self.assertIn('if (enabled && hasAccess) ({ chooseProject() }) else null', project)
        self.assertNotIn('projects.isEmpty()', project)
        self.assertNotIn('ask(', project)
        self.assertIn('val hasAccess = ak.isNotBlank() && sk.isNotBlank()', self.panel)
        for removed in ('获取项目列表', '刷新项目列表', '手动填写项目（备用）', '清除已记住的信息', 'projectManual'):
            self.assertNotIn(removed, self.panel)

    def test_shared_refresh_rechecks_owner_and_resolves_only_fetched_projects(self):
        refresh = body(self.panel, 'fun chooseProject()')
        self.assertIn('projects = emptyList(); projectPicker = false', refresh)
        markers = ['resources.projects.list(a, s)', 'currentCoroutineContext().ensureActive()',
                   'check(current() && page == "SYNC" && ak == a && sk == s && feedback.visit == origin)',
                   'check(fetched.any { it.allowed })', 'projects = fetched; projectPicker = true']
        self.assertEqual(sorted(refresh.index(marker) for marker in markers),
                         [refresh.index(marker) for marker in markers])
        self.assertNotIn('catch', refresh)
        self.assertEqual(1, self.panel.count('resources.projects.list('))

    def test_save_fetches_every_time_before_encrypted_write_and_success(self):
        storage = body(self.form, 'suspend fun VoiceAccountResources.saveDoubaoAccess(')
        self.assertNotIn('VoiceAccountSaveButton', self.sync)
        save = body(self.form, 'fun save()')
        self.assertLess(save.index('if (!canSave || !current()) return'), save.index('onSave()'))
        self.assertLess(save.index('if (!access.valid(apiKey))'), save.index('onSave()'))
        self.assertIn('onSave = ::saveAccount', self.panel)
        self.assertIn('if (draft.empty) return null', storage)
        markers = ['VoiceProjectCatalog.selectProject(projects.list(a, s), preferred)',
                   'currentCoroutineContext().ensureActive()', 'withContext(Dispatchers.IO)',
                   'preferences.save(identity.fingerprint, a, s, selected.name)']
        self.assertEqual(sorted(storage.index(marker) for marker in markers),
                         [storage.index(marker) for marker in markers])
        self.assertEqual(2, storage.count('check(current())'))
        select = body(self.panel, 'fun selectProject(')
        self.assertIn('projects.none { it === selected && it.allowed }', select)
        self.assertLess(select.index('stored.keyId == a && stored.secret == s'), select.index('resources.preferences.save('))
        self.assertLess(select.index('resources.preferences.save('), select.index('project = selected.name'))
        self.assertNotIn('resources.preferences.clear(', self.panel)
        self.assertIn('账户保存未确认', self.form)
        self.assertIn('catch (cancelled: CancellationException) { throw cancelled }', self.panel)
        self.assertIn('else voiceAccountFailure(failure, failureNotice)', self.panel)
        self.assertIn('execute(pending.failureNotice, block = pending.action)', self.panel)

    def test_query_and_console_keep_existing_functionality(self):
        read = body(self.sync, 'Box(Modifier.testTag("voice-sync-read-card"))')
        self.assertIn('if (!enabled || !hasAccess || project.isBlank()) null', read)
        self.assertNotIn('ask(', read)
        self.assertIn('execute("名额读取失败', read)
        self.assertIn('showCompletion = false', read)
        self.assertIn('resources.voices.importPurchased(speech!!, a, s, p)', read)
        console = body(self.sync, 'StudioPanel(Modifier.testTag("voice-sync-console-card"))')
        self.assertIn('StudioItem("打开火山访问密钥管理"', console)
        self.assertIn('if (!busy && current()) uriHandler.openUri("https://console.volcengine.com/iam/keymanage/")', console)
        for unexpected in ('resources.voices.create(', 'resources.voices.accept(', '.synthesize(', 'LaunchedEffect'):
            self.assertNotIn(unexpected, self.sync)

    def test_shared_hint_centers_the_icon_without_vertical_offset(self):
        hint = body((SRC / 'StudioForms.kt').read_text(), 'fun StudioHint(')
        self.assertIn('verticalAlignment = Alignment.CenterVertically', hint)
        self.assertIn('Icon(DaiyuIcons.Info, null, Modifier.size(', hint)

    def test_redundant_footers_are_removed_but_hints_and_errors_remain(self):
        self.assertNotIn('SettingsNote(', self.sync)
        self.assertIn('if (count == 0) report("本项目未找到名额', self.sync)
        self.assertNotIn('已同步 $count 个名额', self.sync)
        self.assertIn('StudioHint("点击名额查看详情。导入已有声音不会消耗制作次数。")', self.sync)
        for marker in ('fun chooseProject()', 'fun selectProject('):
            project = body(self.panel, marker)
            self.assertIn('showCompletion = false', project)
            self.assertNotIn('report(', project)
        self.assertIn('feedback.report(feedback.visit, "账户信息已加密保存在本机")', self.panel)
        self.assertIn('if (notice.isNotBlank()) item { SettingsNote(notice) }', self.panel)
        self.assertIn('previewState.error?.let', self.panel)
        self.assertIn('confirmation === pending && enabled', self.panel)
        self.assertIn('Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP', self.panel)
        self.assertIn('confirmation = null; operation?.cancel(); preview.stop()', self.panel)


if __name__ == '__main__':
    unittest.main()
