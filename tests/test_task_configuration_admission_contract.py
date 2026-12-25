"""Source wiring and SQLite predicate checks; Android input/lifetime tests run in the device batch."""
from pathlib import Path
import re
import sqlite3
import unittest

ROOT = Path(__file__).resolve().parents[1]
SRC = ROOT / 'app/src/main/kotlin/app/daiyu/android'


class TaskConfigurationAdmissionContractTest(unittest.TestCase):
    def test_task_gate_covers_preparation_cleanup_and_retained_children(self):
        text = (SRC / 'ChatController.kt').read_text()
        gate = text.split('@Synchronized internal fun taskConfigurationBusy()', 1)[1].split('@Synchronized internal fun setChatReasoning', 1)[0]
        for required in ('preparing', 'active != null', 'mainRuns.isNotEmpty()', 'generationEntry != null',
                         'guiEntry != null', 'generationReaders > 0',
                         'pendingShizuku != null', 'pendingPlatformAction != null', 'unacceptedTools.isNotEmpty()',
                         'hasLiveChildTasks()'):
            self.assertIn(required, gate)

    def test_model_rejection_precedes_switching_and_all_controller_side_effects(self):
        text = (SRC / 'MainActivity.kt').read_text()
        method = text.split('private fun selectChatModel(', 1)[1].split('private fun gatewayCurrent', 1)[0]
        self.assertLess(method.index('if (!allowTaskConfigurationChange(conversation)) return'), method.index('picker.copy(switching = true)'))
        self.assertLess(method.index('if (!allowTaskConfigurationChange(conversation)) return'), method.index('try {'))
        refresh = text.split('private fun refresh()', 1)[1].split('controlOwner = controller.active', 1)[0]
        self.assertNotIn('controller.active == null', refresh)
        load = text.split('chatModelPicker = (session?.state', 1)[1].split('private fun selectChatModel(', 1)[0]
        self.assertNotIn('controller.active == null', load)
        controller = (SRC / 'ChatController.kt').read_text().split('internal fun selectActiveProviderCatalogModel', 1)[1].split('internal fun renameProviderCatalogModel', 1)[0]
        self.assertLess(controller.index('check(!taskConfigurationBusy(conversation))'), controller.index('conversationConfigurationTask(conversation,'))
        pure = controller.split('internal fun saveConversationGptSpeed', 1)[0]
        self.assertNotIn('invalidateVideoConfiguration()', pure)
        self.assertNotIn('dataTask(', pure)
        self.assertIn('{ "任务占用中" }', controller)

    def test_reasoning_is_saved_only_under_its_conversation_gate(self):
        text = (SRC / 'MainActivity.kt').read_text()
        surface = text.split('private fun ChatThinkingPickerSurface() {', 1)[1].split('\n    }', 1)[0]
        self.assertIn('val thinkingOwner = chatState.conversationKey', surface)
        body = surface.split('onEffortChange = { effort ->', 1)[1]
        self.assertIn('selected?.id?.value == thinkingOwner', body)
        self.assertIn('allowTaskConfigurationChange(thinkingOwner?.let(::ConversationId))', body)
        self.assertIn('controller.setChatReasoning(thinkingOwner, effort)', body)
        self.assertNotIn('reasoningPreference.set(', body)
        controller = (SRC / 'ChatController.kt').read_text().split('@Synchronized internal fun setChatReasoning', 1)[1].split('@Synchronized internal fun deleteAssistant', 1)[0]
        self.assertLess(controller.index('if (taskConfigurationBusy(owner?.let(::ConversationId))) return false'), controller.index('reasoningPreference.set'))
        picker = (SRC / 'ui/components/subagent/ConversationThinkingPicker.kt').read_text().split('    ConversationAgentTypography {', 1)[1].split('/** .depth-slider', 1)[0]
        self.assertIn('ConversationDepthSlider(selected,', picker)
        self.assertNotIn('selected = index', picker)
        self.assertIn('choices.getOrNull(selected)', picker)

    def test_assistant_rejection_keeps_picker_and_management_state(self):
        text = (SRC / 'ui/screens/assistants/AssistantPickerDialogs.kt').read_text()
        self.assertIn('onClick = { if (canSelect()) onSelect(profile.id) }', text)
        self.assertIn('canSelect = canSelect', text)
        self.assertIn('if (canInteract()) actionProfileId = profile.id', text)
        self.assertIn('if (canInteract()) { deleteProfile = null; onDelete(profile.id) }', text)
        self.assertIn('if (canInteract()) onEdit(profile.id)', text)
        self.assertIn('canInteract = canInteract', text)
        host = (SRC / 'MainActivity.kt').read_text()
        # Long-press editing is allowed during a run. Binding or deleting is not:
        # require the owner and busy gates again at the actual mutation boundary.
        picker = host.split('AssistantPickerDialog(show = assistantPicker,', 1)[1].split('onDismiss =', 1)[0]
        for name in ('canMutate', 'canInteract'):
            self.assertIn(name + ' = { assistantOwnerMatches(owner) && !controller.dataBusy }', picker)
        self.assertIn('onEdit = { id -> if (!controller.dataBusy) editAssistant(id) }', picker)
        self.assertIn('canSelect = { assistantOwnerMatches(owner) && allowAssistantSelection(owner) }', picker)
        delete = picker.split('onDelete = { id -> guard {', 1)[1].split('onSelect =', 1)[0]
        self.assertLess(delete.index('if (!assistantOwnerMatches(owner) || !allowTaskConfigurationChange()) return@guard'),
                        delete.index('controller.deleteAssistant(id)'))
        select = picker.split('onSelect = { id -> guard {', 1)[1].split('onEdit =', 1)[0]
        gate_at = select.index('if (!allowAssistantSelection(owner)) return@guard')
        self.assertLess(select.index('check(assistantOwnerMatches(owner))'), gate_at)
        for mutation in ('assistantStore.select(id)', 'controller.bindConversationAssistant(', 'confirmedAssistantId = id'):
            self.assertLess(gate_at, select.index(mutation))
        self.assertIn('if (owner.global) allowTaskConfigurationChange(null) '
                      'else allowTaskConfigurationChange(ConversationId(checkNotNull(owner.conversationId)))',
                      ' '.join(host.split()))
        self.assertIn('if (sidebarVisible) selectCurrentConversationAssistant(id, renderedAssistantConversation, renderedAssistantGeneration)', host)
        gate = host.split('private fun allowTaskConfigurationChange()', 1)[1].split('private var assistantPicker', 1)[0]
        self.assertIn('toast("任务占用中")', gate)

    def test_delete_reserves_data_lane_before_store_or_asset_writes(self):
        text = (SRC / 'ChatController.kt').read_text().split('@Synchronized internal fun deleteAssistant', 1)[1].split('internal val selections', 1)[0]
        self.assertLess(text.index('check(idleAvailable() && !hasLiveChildTasks())'), text.index('dataTask('))
        self.assertLess(text.index('dataTask('), text.index('assistantStore.delete(id)'))
        self.assertLess(text.index('assistantStore.delete(id)'), text.index('assistantAssets.deleteMemory(id)'))
        store = (SRC / 'assistants/SqliteAssistantStore.kt').read_text().split('override fun delete(id: String) = change { db ->', 1)[1].split('override fun select', 1)[0]
        self.assertLess(store.index("m.status='RUNNING'"), store.index('db.delete("assistants"'))
        self.assertIn('throw AssistantInUseException()', store)
        self.assertIn('if (failure is AssistantInUseException) "任务占用中"', (SRC / 'ChatController.kt').read_text())

    def test_scoped_gate_collects_real_retained_owners_and_freezes_every_preparation(self):
        text = (SRC / 'ChatController.kt').read_text()
        owners = text.split('private fun configurationTaskOwners()', 1)[1].split('@Synchronized internal fun taskConfigurationBusy(conversation:', 1)[0]
        for required in ('it.conversationOwner?.value', 'mainRuns.keys.forEach { add(it.value) }', 'it.identity.conversationId.value',
                         'it.source?.value', 'it.conversation.value', 'filterNot { it.settled }',
                         'browserChildren.filterNot { it.drained }'):
            self.assertIn(required, owners)
        self.assertNotIn('reservePreparation()', text)
        self.assertIn('reservePreparation(conversation?.id, ticket)', text)
        self.assertIn('reservePreparation(target.conversationId)', text)
        self.assertIn('UnacceptedToolCleanup(source, conversation, token.execution?.takeUnless { token.executionTransferred })', text)

    def test_conversation_binding_operation_does_not_replace_running_resources_or_diagnostics(self):
        text = (SRC / 'ChatController.kt').read_text()
        operation = text.split('private fun conversationConfigurationTask(', 1)[1].split('@Synchronized internal fun setChatReasoning', 1)[0]
        for forbidden in ('dataBusy=true', 'dataBusy = true', 'problem=', 'problem =', 'invalidateVideoConfiguration(', 'reservePreparation('):
            self.assertNotIn(forbidden, operation)
        self.assertIn('private val conversationConfigurationExecutor=Executors.newSingleThreadExecutor()', text)
        self.assertIn('try { conversationConfigurationExecutor.execute {', operation)
        self.assertNotIn('try { executor.execute {', operation)
        close_storage = text.split('private fun closeStorageWhenIdle()', 1)[1].split('private val staticGenerationAssets', 1)[0]
        self.assertIn('conversationConfigurationExecutor.shutdown()', close_storage.split('finally {', 1)[1])
        self.assertIn('conversationConfigurations.current(operation)', operation)
        self.assertIn('conversationConfigurations.release(operation)', operation)
        assistant = text.split('internal fun bindConversationAssistant(', 1)[1].split('private val conversationWorkspaces', 1)[0]
        self.assertNotIn('problem=', assistant)
        self.assertNotIn('reservePreparation(', assistant)
        self.assertIn('database.bindAssistant(owner, expected, replacement)', assistant)
        guard = close_storage.split('pruneBackgroundRuns()', 1)[1].split('if(!childrenClosed)', 1)[0]
        self.assertRegex(' '.join(guard.split()),
                         r'^if\(providerConfigurationWrite != null \|\| conversationConfigurations\.occupied \|\| '
                         r'drainingRuns\.isNotEmpty\(\) \|\| mainRuns\.isNotEmpty\(\) \|\| .*closingStorage\) return$')

    def test_actual_sql_query_distinguishes_running_other_conversation_from_idle_binding(self):
        source = (SRC / 'assistants/SqliteAssistantStore.kt').read_text()
        query = re.search(r'rawQuery\("(SELECT 1 FROM conversations c JOIN messages m[^"\n]+)"', source)[1]
        with sqlite3.connect(':memory:') as db:
            self.addCleanup(db.close)
            db.executescript("""
                CREATE TABLE conversations(id TEXT PRIMARY KEY, assistant_id TEXT);
                CREATE TABLE messages(conversation_id TEXT, status TEXT);
                INSERT INTO conversations VALUES('running-x', 'x'), ('viewing-y', 'y'), ('idle-x', 'x');
                INSERT INTO messages VALUES('running-x', 'RUNNING'), ('idle-x', 'COMPLETED'), ('viewing-y', 'COMPLETED');
            """)
            self.assertIsNotNone(db.execute(query, ('x',)).fetchone())
            self.assertIsNone(db.execute(query, ('y',)).fetchone())
            self.assertIsNone(db.execute(query, ('missing',)).fetchone())
            for terminal in ('COMPLETED', 'STOPPED', 'FAILED', 'INTERRUPTED'):
                db.execute("UPDATE messages SET status=? WHERE conversation_id='running-x'", (terminal,))
                self.assertIsNone(db.execute(query, ('x',)).fetchone())
            db.execute("INSERT INTO messages VALUES('idle-x', 'RUNNING')")
            self.assertIsNotNone(db.execute(query, ('x',)).fetchone())


if __name__ == '__main__':
    unittest.main()
