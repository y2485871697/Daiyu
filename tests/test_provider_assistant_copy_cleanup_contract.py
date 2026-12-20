"""Targeted presentation-only cleanup; persistence and failure feedback stay wired."""
from pathlib import Path
import unittest
ROOT = Path(__file__).resolve().parents[1]
SRC = ROOT / "app/src/main/kotlin/app/daiyu/android"

def source(path):
    return (SRC / path).read_text()

class SettingsCopyCleanupContractTest(unittest.TestCase):
    def test_provider_directory_has_one_add_entry_and_explains_auth_inside_sheet(self):
        page = source("ui/screens/settings/ProviderDirectoryPage.kt")
        self.assertIn('ProviderProtocol.RESPONSES, ProviderProtocol.CHAT_COMPLETIONS -> "OpenAi"', page)
        cards = source("ui/screens/settings/ProviderBrandCards.kt")
        self.assertNotIn('item("provider-create")', page)
        self.assertIn('TemplateEntrance("openai", "OpenAI 及兼容接口"', cards)
        self.assertIn('"API Key 或 Codex 登录"', cards)
        create = page.split('if (directory.showTemplates) ProviderLibrary', 1)[1].split('FloatingPageActionsLayout(', 1)[0]
        self.assertIn('addEnabled && selectedSlots == null', create)
        for callback in ('onAddOpenAi', 'onAddAnthropic', 'onAddSpeech'):
            self.assertIn(callback, create)
        self.assertIn('it.wireName == labels.getString("$feature.protocol", null)', source("ui/screens/settings/SettingsModelSource.kt"))

    def test_authentication_omits_only_the_footer(self):
        page = source("ui/screens/settings/ProviderDirectoryPage.kt").split('internal fun ProviderAuthenticationPage(', 1)[1]
        self.assertNotIn('OAuth 通过服务商网页登录；API Key 使用您手动配置的密钥。', page)
        for kept in ('OpenAI 官方接口或兼容的第三方站点', '使用 OpenAI Codex 登录', 'SettingsNote(it, error = true)', 'onApiKey else null', 'onOAuth else null'):
            self.assertIn(kept, page)

    def test_speech_probe_omits_static_caption_not_button_or_result(self):
        page = source("ui/screens/settings/ModelSettingsScreen.kt")
        self.assertNotIn('测试会合成“你好”，可能产生语音服务用量；不会播放或录音。', page)
        self.assertIn('enabled = enabled && !connection.running, onClick = connection.start', page)
        result = page.split('connection.status?.let { message ->', 1)[1].split('if (requestOptionsUnavailable)', 1)[0]
        for kept in ('Text(text = message', 'textAlign = TextAlign.Center',
                     'Modifier.testTag("model-connection-status").fillMaxWidth()'):
            self.assertIn(kept, result)

    def test_request_options_show_cache_duration_and_keep_header_guidance(self):
        inline = source("ui/screens/settings/ProviderInlineEditors.kt")
        self.assertNotIn('不是请求头', inline)
        self.assertIn('可覆盖 User-Agent；认证与传输请求头由系统管理。', inline)
        page = source("ui/screens/settings/ModelSettingsScreen.kt")
        self.assertIn('if (!speechOnly && (draft.protocol == ProviderProtocol.MESSAGES || hasClaude)) item(key = "provider_cache_retention")', page)
        cache = page.split('item(key = "provider_cache_retention")', 1)[1].split('if (providerName != null)', 1)[0]
        self.assertIn('DaiyuPromptCacheFields(draft, enabled, changeDraft)', cache)
        self.assertNotIn('RequestBodyFieldsEditor(', page)
        self.assertNotIn('ProviderInlineFields(', cache)
        retention = source("ui/screens/settings/DaiyuPromptCacheFields.kt")
        self.assertIn('listOf("不保留", "5分钟", "1小时")', retention)
        self.assertIn('onDraftChange(draft.copy(promptCacheRetention = values[index]))', retention)
        policy = source("ui/screens/settings/ProviderRequestFieldPolicy.kt")
        for cleared in ('customBody = ""', 'bodyFieldsValid = true', 'bodyFieldRows = null', 'bodyFieldsError = null'):
            self.assertIn(cleared, policy)
        self.assertIn('draft.providerRequestDraft(speechOnly).inlineFieldsSaveError()', page)

    def test_memory_editor_keeps_switch_and_draft_without_label_or_status(self):
        page = source("ui/screens/assistants/AssistantEditScreen.kt")
        self.assertNotIn('R.string.assistant_memory_content', page)
        for removed in ('assistant_auto_memory', 'assistant_manage_memory_caption', 'assistant_memory_caption', 'assistant-auto-memory-switch'):
            self.assertNotIn(removed, page)
        self.assertEqual(1, page.count('R.string.assistant_manage_memory'))
        self.assertEqual(1, page.count('"assistant-manage-memory-switch"'))
        self.assertNotIn('R.string.assistant_enabled else R.string.assistant_disabled', page)
        for kept in ('assistant-memory-switch', 'assistant-edit-memory', 'memoryEditor.edit(it); memoryDraft = it', 'R.string.assistant_manage_memory', 'R.string.assistant_memory_placeholder', 'if (memoryOverLimit)'):
            self.assertIn(kept, page)

    def test_recognition_save_omits_success_and_local_caption_not_errors(self):
        page = source("VoiceSettingsPanel.kt")
        self.assertNotIn('notice = "已保存"', page)
        self.assertNotIn('无需账户。上一页下载语音包后，即可离线识别。', page)
        for kept in ('if (alive.get()) { onSaved(); notice = "" }', 'runtime.save(next, target)', 'preferences.rememberCloud(target, next)', '未保存，请检查模型、接口地址、音色和密钥。', '设置未保存', 'if (notice.isNotBlank()) item { SettingsNote(notice, error = notice.startsWith("未")) }'):
            self.assertIn(kept, page)

    def test_upstream_format_has_no_protocol_description(self):
        page = source("ui/screens/settings/ProviderSettingsComponents.kt")
        section = page.split('internal fun ProviderProtocolFields(', 1)[1].split('internal fun ProviderChoiceRow(', 1)[0]
        self.assertIn('ProviderChoiceRow("上游格式",', section)
        self.assertNotIn('summary =', section)
        self.assertNotIn('Endpoint 模式', section)
        self.assertIn('listOf(ProviderProtocol.CHAT_COMPLETIONS, ProviderProtocol.RESPONSES, ProviderProtocol.GEMINI)', section)
        self.assertIn('onChange(draft.selectProtocol(protocols[choice]))', section)

    def test_all_four_balance_templates_omit_only_preset_description(self):
        page = source("ui/screens/settings/ProviderBalanceFields.kt")
        selector = page.split('ProviderSegments(names,', 1)[1].split('if (options.preset ==', 1)[0]
        self.assertNotIn('summary =', selector)
        self.assertIn('change(BalanceOption.applyPreset(presets[it], options))', selector)
        self.assertIn('listOf("NewAPI", "Sub2API", "DeepSeek", "自定义")', page)
        self.assertNotIn('从 NewAPI 的个人安全设置获取；留空使用提供商 API Key。', page)
        self.assertIn('SettingsSwitchRow("启用余额查询"', page)
        self.assertIn('val canTest = enabled && testBalance != null && !test.running', page)
