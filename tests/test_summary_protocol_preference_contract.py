import unittest
from pathlib import Path
ROOT = Path(__file__).resolve().parents[1] / "app/src/main/kotlin/app/daiyu/android"

UI = ROOT / "ui/screens/settings"

class SummaryProtocolPreferenceContract(unittest.TestCase):
    def test_ui_is_derived_from_the_saved_preference_and_uses_the_existing_save_owner(self):
        page = (UI / "ModelPriorityPage.kt").read_text()
        self.assertIn("priorityProtocols = listOf(ProviderProtocol.CHAT_COMPLETIONS, ProviderProtocol.RESPONSES)", page)
        self.assertIn('record.settings.requestOptions.codex || host == "chatgpt.com" || host.endsWith(".chatgpt.com")', page)
        self.assertIn("(record.settings.upstreamProtocol ?: protocol).takeIf { !codex && it in priorityProtocols }", page)
        self.assertIn("protocol = { apiIndex = index }", page)
        menu = page.split("apiIndex?.let { index ->", 1)[1].split("\n}", 1)[0]
        self.assertIn("val entry = entries.getOrNull(index) ?: return@let", menu)
        self.assertIn("priorityProtocols.forEach { protocol ->", menu)
        self.assertIn("selected = protocol == entry.endpoint, enabled = canAct", menu)
        self.assertIn("if (protocol != entry.endpoint && canAct) onApply(entries.toMutableList().apply { this[index] = entry.copy(endpoint = protocol) })", menu)
        self.assertNotIn("onSelect = {}", menu)
        screen = (UI / "CompressionSettingsScreen.kt").read_text()
        self.assertIn("settings.summaryProtocol.takeIf { compatible }", screen)
        self.assertIn("value.priorities.map { PriorityEntry(it.key, it.provider, it.name, it.endpoint) }", screen)
        self.assertIn("choice ?: return existing.getValue(key).copy(endpoint = endpoint)", screen)
        self.assertIn("return SummaryPriority(binding, key, provider, name, endpoint,", screen)
        self.assertIn("reasoning = existing[key]?.reasoning ?: SummaryReasoningLevel.OFF", screen)
        self.assertIn("val queue = requested.map { it.summary(existing) }", screen)
        self.assertIn("if (added.isEmpty()) save(settings) else editor.prepareSelection(settings)", screen)
        self.assertIn("if (current()) editor.prepareSave(CompressionSettingsEditor.SaveRequest(settings))", screen)

    def test_each_settings_list_round_trips_its_own_nullable_endpoints(self):
        priority = (ROOT / "context/SummaryPriority.kt").read_text()
        self.assertIn('.put("endpoint", item.endpoint?.wireName ?: JSONObject.NULL)', priority)
        self.assertIn('val endpoint = if (item.isNull("endpoint")) null else', priority)
        self.assertIn('it.wireName == item.configurationString("endpoint")', priority)
        store = (ROOT / "title/TitleModelSettingsStore.kt").read_text()
        self.assertIn('.put("endpoint", entry.endpoint?.wireName ?: JSONObject.NULL)', store)
        self.assertIn('if (item.isNull("endpoint")) null else protocol(item.get("endpoint") as String)', store)
        self.assertIn("value.forTitle(entry).requestSnapshot()", store)
        editor = (ROOT / "title/TitleModelSettingsEditor.kt").read_text()
        self.assertIn("original.copy(endpoint = item.endpoint)", editor)
        self.assertIn("value.titleEndpoint()?.let { item.endpoint ?: it }", editor)
        entry = (ROOT / "title/TitleModelEntry.kt").read_text()
        self.assertIn("if (!protocol.isOpenAi() || oauth != null || requestOptions.codex) return null", entry)
        self.assertIn("val target = entry.endpoint ?: protocol", entry)
        self.assertIn("protocol = target, endpoint = switched", entry)

    def test_busy_locks_the_choices_without_disposing_the_open_sheet(self):
        text = (ROOT / "ui/screens/settings/ProviderSettingsComponents.kt").read_text()
        self.assertIn("rememberUpdatedState(enabled && !busy)", text)
        self.assertIn("if (expanded && enabled) OptionSelectionSheet", text)
        self.assertIn("selected = index == selectedIndex, enabled = enabled && !busy", text)
        self.assertNotIn("DisposableEffect(lifecycle, tag, enabled, busy)", text)

    def test_automatic_main_and_custom_paths_receive_the_frozen_protocol(self):
        text = (ROOT / "context/ContextPreparationCoordinator.kt").read_text()
        self.assertIn("current.summaryModel ?: return checkNotNull(chatModel)", text)
        self.assertIn('checkNotNull(chatProvider) { "需要本次冻结的聊天模型" }, checkNotNull(policy.contextTokens), usage, null)', text)
        self.assertIn("if (current.priorities.isEmpty()) return models.resolve(binding, usage, current.summaryProtocol)", text)
        self.assertIn("resolveSummaryQueue(current.priorities, usage, cancellation::check)", text)
        self.assertIn("requireNotNull(models.resolve(item.binding, port, item.endpoint))", text)
        self.assertIn("require(model.binding == item.binding)", text)
        self.assertIn("model.startingAt(item.reasoning)", text)
        self.assertIn("resolve(settings, summaryUsage)", text)
        self.assertIn("requireNotNull(resolve(current, usage))", text)
        prep = (ROOT / "context/ProductionContextPreparation.kt").read_text()
        self.assertIn("chatConfiguration(snapshot, window, protocol)", prep)
        self.assertIn("provider.resolve(binding, usage, protocol)", prep)
        self.assertIn("if (current.summaryModel == null) return candidate(null, null, usage)", prep)
        self.assertIn("candidate(current.summaryModel, current.summaryProtocol, usage)", prep)
        self.assertIn("candidate(item.binding, item.endpoint, checkNotNull(port)).startingAt(item.reasoning)", prep)

    def test_manual_dialog_takes_only_the_independently_saved_default(self):
        text = (ROOT / "ui/screens/chat/context/ContextManagementPanel.kt").read_text()
        self.assertIn("fun from(saved: ManualCompressionSettings)", text)
        self.assertIn("saved.protocol, saved.reasoning", text)
        self.assertIn("if (draft.customModel) draft.reasoning else SummaryReasoningLevel.OFF", text)
        self.assertIn("ContextManagementSelection(if (draft.customModel) binding else null, draft.protocol,", text)
        self.assertIn("ManualCompressionSettings(draft.customModel, binding, draft.modelLabel, draft.protocol, draft.reasoning)", text)
        self.assertIn("if (!next.customModel || target != null) onPreferenceChanged(CompressionDialogSeed(next, target))", text)
        self.assertIn("rememberChoice(it, binding)", text)
        before, confirm = text.split("onConfirm = confirm@ {", 1)
        self.assertNotIn("submitCompression(", before)
        self.assertEqual(1, confirm.count("adapter.submitCompression(selection)"))
        self.assertNotIn("onPreferenceChanged(", confirm)
        self.assertIn("onPreferenceChanged = ::rememberManualCompression", (ROOT / "MainActivity.kt").read_text())
        self.assertNotIn("ProductionCompressionSettingsStore", text)
        self.assertNotIn("ModelPriorityPage", text)
        self.assertNotIn("PriorityModelPicker", text)

    def test_manual_sheet_has_no_queue_import_or_hidden_fallback(self):
        dialog = (ROOT / "ui/screens/chat/context/CompressionConversationDialog.kt").read_text()
        panel = (ROOT / "ui/screens/chat/context/ContextManagementPanel.kt").read_text()
        storage = (ROOT / "context/ManualCompressionSettings.kt").read_text()
        worker = (ROOT / "context/ContextManagementWorker.kt").read_text()
        for token in ("从设置导入模型优先级", "compression-dialog-import", "onImportQueue", "importPriorities", "draft.priorities"):
            self.assertNotIn(token, dialog + panel + storage)
        self.assertNotIn("ProductionCompressionSettingsStore", storage)
        self.assertNotIn("selection.priorities", worker)
        self.assertIn("return model.startingAt(candidate.reasoning)", worker)
        self.assertIn("summaryReasoning = candidate.reasoning", worker)
        self.assertNotIn(".putPriorities(", storage)
        self.assertIn("json.readPriorities().firstOrNull()", storage)
        self.assertIn("require(binding == first.binding)", storage)
        self.assertIn("first.endpoint ?: protocol", storage)
        self.assertIn('if (draft.customModel) item("model")', dialog)
        self.assertIn('if (draft.customModel) item("protocols")', dialog)
        self.assertIn('onChange(draft.copy(protocol = protocol))', dialog)

    def test_summary_transformation_is_opt_in_and_reuses_the_existing_protocol_rules(self):
        text = (ROOT / "context/CatalogSummaryExecutionPolicy.kt").read_text()
        self.assertIn("if (protocol == null) this else", text)
        self.assertIn("ManualSummaryTargets.forSummary(provider.asModelSettings(), protocol)", text)
        targets = (ROOT / "context/ManualSummaryTargets.kt").read_text()
        self.assertIn("settings.protocol == ProviderProtocol.MESSAGES || settings.requestOptions.codex || settings.oauth != null", targets)
        self.assertIn("settings.protocol else requested", targets)
        resolver = (ROOT / "context/ProviderSummaryModel.kt").read_text()
        self.assertIn("(lookup(binding) ?: return null).withSummaryProtocol(protocol)", resolver)

if __name__ == "__main__": unittest.main()
