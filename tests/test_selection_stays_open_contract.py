"""Source wiring assertions; Android fixtures own actual input and window behavior."""
from pathlib import Path
import unittest
ROOT = Path(__file__).resolve().parents[1]
SRC = ROOT / "app/src/main/kotlin/app/daiyu/android"
class SelectionStaysOpenContractTest(unittest.TestCase):
    def test_assistant_keeps_stable_owner_and_advances_only_confirmed_selection(self):
        main = (SRC / "MainActivity.kt").read_text()
        body = main.split("assistantSelectionOwner?.let { owner -> key(owner)", 1)[1].split("usageVisit?.let", 1)[0]
        self.assertIn("var confirmedAssistantId by remember(owner) { mutableStateOf(owner.expectedAssistantId) }", body)
        self.assertIn("selectedId = confirmedAssistantId", body)
        self.assertIn("controller.bindConversationAssistant(conversationId,confirmedAssistantId,id)", body)
        self.assertLess(body.index("controller.bindConversationAssistant("), body.index("confirmedAssistantId = id"))
        selection = body.split("onSelect = { id -> guard", 1)[1].split("onEdit =", 1)[0]
        self.assertNotIn("assistantPicker = false", selection)
        self.assertNotIn("assistantSelectionOwner =", selection)
        self.assertIn("allowAssistantSelection(owner)", selection)
        leaf = (SRC / "ui/screens/assistants/AssistantPickerDialogs.kt").read_text()
        self.assertIn("onClick = { if (canSelect()) onSelect(profile.id) }", leaf)
        self.assertIn("finishSelection(onDismiss)", leaf)
        self.assertIn("finishSelection { if (canInteract()) actionProfileId = profile.id }", leaf)
    def test_model_success_refreshes_authoritative_session_without_remount(self):
        main = (SRC / "MainActivity.kt").read_text()
        selection = main.split("private fun selectChatModel(", 1)[1].split("\n    private fun ", 1)[0]
        success = selection.split("completed = { success ->", 1)[1]
        self.assertIn("dialogActionsCurrent(lease) && chatModelOwner === owner && chatModelSession === session", success)
        self.assertIn("reloadChatModels(owner, retainPresentation = true)", success)
        self.assertNotIn("dismissChatModels()", success)
        reload = main.split("private fun reloadChatModels(", 1)[1].split("private fun selectChatModel(", 1)[0]
        self.assertIn("if (!retainPresentation)", reload)
        self.assertIn("controller.database.modelBinding(conversation)", reload)
        self.assertIn("LocalCatalogChatModelPickerSession(", reload)
        self.assertIn("cancelled.get() || chatModelCancelled !== cancelled", reload)
    def test_subagent_value_callbacks_keep_their_child_and_draft_boundary(self):
        row = (SRC / "ui/components/SubAgentProfileRow.kt").read_text()
        self.assertNotIn("LaunchedEffect(profile.role) { rolePicker = false", row)
        form = (SRC / "ui/components/SubAgentProfileConfigDialog.kt").read_text()
        self.assertNotIn("}; choices = null", form)
        self.assertNotIn("session.selectModel(ModelFeatureSelection(true, provider, model)); modelPicker = false", form)
        self.assertIn("commitProfileDraft", form)
        self.assertIn("WriteResult.Saved", form)
        self.assertIn("session.canCommit(latestEditor, latestEnabled)", form)
    def test_linux_keeps_window_identity_separate_from_value_authorization(self):
        linux = (SRC / "ui/screens/settings/LinuxSettingsScreen.kt").read_text()
        self.assertIn("choiceScope = remember(page, runningMode, installChoice)", linux)
        self.assertIn("currentChoiceScope.value === choiceScope", linux)
        self.assertNotIn("popupScope = choiceScope", linux)
        self.assertEqual(2, linux.count("popupScope = remember(page, runningMode, renderedTabScope) { Any() }"))
    def test_voice_values_retain_but_record_actions_still_close(self):
        leaf = (SRC / "VoiceSettingsDialogs.kt").read_text()
        self.assertIn("retainOnSelect: Boolean = false", leaf)
        self.assertIn("if (retainOnSelect)", leaf)
        tone = leaf.split("internal fun VoiceToneDialog(", 1)[1]
        self.assertNotIn("rememberBottomSheetAction", tone)
        panel = (SRC / "VoiceSettingsPanel.kt").read_text()
        self.assertIn("key(profile, dialog)", panel)
        asr = panel.split('"ASR_ADVANCED" -> ChatSelectionSheet', 1)[1].split('"DUPLEX_VOICE" ->', 1)[0]
        self.assertIn("onDismiss = { dialog = null }", asr)
        choice = asr.split("SettingsRadioRow(", 1)[1]
        self.assertIn("if (current() && !busy)", choice)
        self.assertIn("changeDraft(draft.copy(asrResource = resource))", choice)
        self.assertIn("save((saved ?: VoiceConfiguration()).copy(asrResource = resource))", choice)
        self.assertNotIn("dialog =", choice)
        self.assertNotIn("rememberBottomSheetAction", asr)
        self.assertNotIn("finishSelection", asr)
        provider = panel.split('onSelect = { choice, settings ->', 1)[1].split('}, onDismiss =', 1)[0]
        self.assertIn('if (current() && !busy && stopAudio())', provider)
        duplex, record = provider.split('if (dialog == "DUPLEX_PROVIDER") {', 1)[1].split('} else {', 1)
        self.assertIn('save(realtimeConfiguration().copy(duplexKey = settings.apiKey, duplexProvider = choice.provider.slotId))', duplex)
        self.assertNotIn('dialog = null', duplex)
        self.assertIn('if (kind == "MIMO") invalidatePicker() dialog = null busy = true', ' '.join(record.split()))
        self.assertLess(record.index('dialog = null'), record.index('runtime.saveAccount(value)'))
        account = (SRC / "VoiceAccountPanel.kt").read_text()
        self.assertIn('onSelect = { action -> voiceMenu = null', ' '.join(account.split()))
        for picker, candidates, permission, target in (
            ('slotPicker', 'creationSlots', 'canTrain', 'slotId'),
            ('importSlotPicker', 'importCandidates', 'canImport', 'existingId'),
        ):
            sheet = account.split(f'if ({picker} && page ==', 1)[1].split('\n        )', 1)[0]
            select = sheet.split('onSelect = { id ->', 1)[1]
            self.assertIn('voice != null && enabled && !busy && current()', select)
            self.assertIn(f'{candidates}.any {{ it.account == account?.fingerprint && it.id == voice.id && it.{permission} }}', select)
            self.assertLess(select.index(f'{target} = voice.id'), select.index(f'confirmation = null; {picker} = false'))
    def test_priority_picker_retains_batch_checks_until_add_but_replaces_one_immediately(self):
        ui = SRC / "ui/screens/settings"
        picker = (ui / "SettingsModelPicker.kt").read_text().split('internal fun PriorityModelPicker(', 1)[1]
        batch, sheet = picker.split('private fun SettingsModelPickerSheet(', 1)
        self.assertIn('val batch = multiple && selectedKey == null', batch)
        self.assertIn('remember(source, protocols, selectedKey, batch) { mutableStateListOf<SettingsModelChoice>() }', batch)
        self.assertIn('val pending = checked.filterNot { it.key in excludedKeys }', batch)
        self.assertIn('checkedIds = pending.mapTo(mutableSetOf()) { it.key }', batch)
        self.assertIn('onAdd = if (batch) ({ if (pending.isNotEmpty()) onApply(pending) }) else null', batch)
        select = batch.split('onSelect = { choice ->', 1)[1].split('}, onDismiss = onDismiss', 1)[0]
        self.assertIn('if (choice.key !in excludedKeys)', select)
        self.assertIn('if (!batch) onApply(listOf(choice))', select)
        self.assertIn('else if (!checked.remove(choice)) checked.add(choice)', select)
        self.assertEqual(select.count('onApply('), 1)
        self.assertNotIn('onDismiss', select)
        self.assertIn('if (priority) choice.key else choice.selection.record.id', sheet)
        self.assertIn('it.provider.slotId == slot && pickerId(it) == id', sheet)
        chat = (SRC / "ui/screens/chat/conversation/ChatModelPicker.kt").read_text()
        self.assertIn('AddModelsButton(selection.checkedIds.size, selection.onAdd)', chat)
        self.assertIn('val enabled = count > 0', chat)
        page = (ui / "ModelPriorityPage.kt").read_text()
        self.assertIn('onApply = { choices -> picker = null', ' '.join(page.split()))
        self.assertIn('else if (selected != null && added.size == 1)', page)
        self.assertIn('this[index] = if (replacement.key == selected && replacement.endpoint != null)', page)
        self.assertIn('replacement.copy(endpoint = entries[index].endpoint ?: replacement.endpoint) else replacement', page)
        title = (SRC / "title/TitleModelSettingsScreen.kt").read_text()
        self.assertIn('if (!ownerCurrent() || busy || displayed == null || settings !== displayed) return', title)
        self.assertIn('save { owner.prepareApply(it, source, entries) }', title)

    def test_conversation_compression_keeps_the_independent_picker_after_selection(self):
        context = (SRC / "ui/screens/chat/context/ContextManagementPanel.kt").read_text().split('SettingsModelPicker("压缩模型"', 1)[1]
        selected, dismiss = context.split("onDismiss =", 1)
        self.assertNotIn("presentation.choosingModel = false", selected)
        self.assertIn("rememberChoice(draft.copy(modelLabel = choice.label, modelKey = choice.key,", selected)
        self.assertIn("if (choice.key == draft.modelKey) draft.reasoning else SummaryReasoningLevel.OFF", selected)
        self.assertNotIn("submitCompression(", selected)
        self.assertNotIn("onConfirmed(", selected)
        self.assertIn("if (!isCurrent() || !canEdit || adapter == null || adapter.state.value.compressionAccepted) return@select", selected)
        self.assertIn("presentation.choosingModel = false", dismiss)

    def test_settings_values_do_not_reset_on_value_changes(self):
        provider = (SRC / "ui/screens/settings/ProviderSettingsComponents.kt").read_text()
        self.assertIn("remember(tag) { mutableStateOf(false) }", provider)
        self.assertNotIn("DisposableEffect(lifecycle, value", provider)
        self.assertIn("Lifecycle.Event.ON_PAUSE) expanded = false", provider)
        appearance = (SRC / "ui/screens/settings/AppearanceSettingsScreen.kt").read_text()
        self.assertNotIn("val finishSelection =", appearance)
        blur = appearance.split('ProviderChoiceRow("顶栏模糊样式"', 1)[1].split('item(key = "appearance_gestures")', 1)[0]
        self.assertNotIn('dismissOnSelection', blur)
        row = provider.split('internal fun ProviderChoiceRow(', 1)[1].split('\n}', 1)[0]
        self.assertIn('dismissOnSelection: Boolean = false', row)
        self.assertIn('onDismiss = { expanded = false }', row)
        select = row.split('val select: () -> Unit = {', 1)[1].split('OptionSelectionItem(', 1)[0]
        self.assertEqual(1, select.count('expanded = false'))
        self.assertIn('if (dismissOnSelection) expanded = false onSelect(index)', ' '.join(select.split()))
if __name__ == "__main__": unittest.main()
