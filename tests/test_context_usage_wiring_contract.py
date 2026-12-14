"""检查上下文用量的源码连接和 SQLite 查询。"""
import re
import sqlite3
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SRC = ROOT / 'app/src/main/kotlin/app/daiyu/android'

def text(path):
    return (SRC / path).read_text()

def create_sql(path):
    source = text(path)
    expression = source.split('db.execSQL(', 1)[1].split(')\n', 1)[0]
    return ''.join(re.findall(r'"([^"\\]*(?:\\.[^"\\]*)*)"', expression)).replace('$TABLE', 'conversation_usage_receipts')

class ContextUsageWiringContractTest(unittest.TestCase):
    def test_actuals_follow_checkpoint_ownership_in_the_same_transaction(self):
        source = text('storage/SQLiteRuntimeStore.kt')
        commit = source.split('private fun commit(', 1)[1].split('@Synchronized override fun readCommitted', 1)[0]
        self.assertLess(commit.index('transactions.run { db ->'), commit.index('CloudContextUsageStore.record'))
        self.assertLess(commit.index('拒绝过期或异主检查点'), commit.index('CloudContextUsageStore.record'))
        self.assertLess(commit.index('database.writeRuntimeMessage(db, m, decodeReuse, checkpointJsonWriter)'), commit.index('CloudContextUsageStore.record'))
        self.assertIn('if (contextChanged) contextUsageRevision++', commit)
        self.assertIn('it.first.id == m.id && it.first.runId == m.runId && it.first.conversationId == m.conversationId',
                      ' '.join(commit.split()))

    def test_only_latest_admitted_main_request_can_advance_actual(self):
        source = text('storage/CloudContextUsageStore.kt')
        self.assertIn('it.source == UsageRequestSource.MAIN', source)
        self.assertIn('checkpoint.usageRequests.ifEmpty', source)
        self.assertIn('blockedMainCount = admitted.size', source)
        self.assertIn('admitted.size > next.blockedMainCount', source)
        self.assertIn('val request = admitted.last()', source)
        self.assertIn('it.request.owner == request.owner && it.request.requestId == request.requestId', source)
        for forbidden in ('afterTokens', 'localTokens', 'estimateTokens(', 'context_usage WHERE'):
            self.assertNotIn(forbidden, source)

    def test_restore_requires_actual_receipt_provenance_and_configuration(self):
        source = text('storage/CloudContextUsageStore.kt')
        for token in ('"cloud_actual"', '"version"', '"conversation"', '"epoch"', '"requestOwner"', '"requestId"',
                      'model.accepts(it.model)', '"identity"'):
            self.assertIn(token, source)
        model = text('ui/model/CloudContextUsage.kt')
        for token in ('provider == receipt.provider', 'model == receipt.model',
                      'configuration == receipt.configuration', 'registryRevision == receipt.registryRevision',
                      'receiptIdentity == receipt.receiptIdentity'):
            self.assertIn(token, model)

    def test_receipt_identity_is_frozen_at_send_and_rebuilt_from_read_only_model_scope(self):
        repository = text('storage/ProviderRepository.kt')
        self.assertIn('contextReceiptIdentity(store, metadata)', repository)
        self.assertIn('contextReceiptIdentity(store, settings)', repository)
        helper = repository.split('private fun contextReceiptIdentity(', 1)[1].split('fun isCurrentActive(', 1)[0]
        for token in ('localModelCatalogSnapshot()', 'catalog.providerIdentity', 'record.settings.localIdentity',
                      'settings.protocol.wireName', 'settings.requestEndpoint()', 'settings.requestOptions.customBody'):
            self.assertIn(token, helper)
        for forbidden in ('apiKey', 'loadForRun', 'loadForEditing', '.save(', 'configurationChange'):
            self.assertNotIn(forbidden, helper)
        binding = text('ChatController.kt').split('bindContextUsage(assistant,', 1)[1].split('val owned = ChatRunner', 1)[0]
        self.assertIn('frozenProvider.contextReceiptIdentity', binding)
        self.assertIn('revision == frozen.configurationRevision', repository)
        self.assertIn('state.revision == editor.registryRevision', repository)

    def test_recovery_read_is_rearmed_by_ready_without_polling_or_writes(self):
        helper = text('ui/screens/chat/conversation/ChatContextUsage.kt')
        self.assertIn('modelRevision: Long, ready: Boolean', helper)
        self.assertNotIn('ComposerPhase', helper)
        self.assertIn('modelRevision, ready, active)', helper)
        self.assertIn('active: Boolean = true', helper)
        self.assertIn('if (!ready || !active) return@LaunchedEffect', helper)
        call = text('MainActivity.kt').split('rememberChatContextUsage(', 1)[1].split('val usageConfiguration', 1)[0]
        self.assertIn('active = routeActive && !sidebarVisible', call)
        self.assertIn('ready = controller.ready && selectionReady', call)
        self.assertNotIn('displayWindow', call)
        for forbidden in ('delay(', '.save(', 'while (', 'NonCancellable'):
            self.assertNotIn(forbidden, helper)
        self.assertIn('testFileReopenRestoresStableActualWithoutRelaxingLegacyOrInvalidation',
            (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/storage/CloudContextUsageStoreTest.kt').read_text())
        self.assertIn('testReadyTransitionAndRemountReadSavedActualWithoutANewRequest',
            (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ChatContextUsageRestoreTest.kt').read_text())

    def test_history_edits_and_successful_summary_revoke_in_the_write_transaction(self):
        service = text('context/ContextService.kt')
        self.assertEqual(2, service.count('CloudContextUsageStore.invalidate(db, id)'))
        self.assertIn('CloudContextUsageStore.invalidate(db, id)', text('storage/MessageActionStore.kt'))
        commit = service.split('RuntimeDiagnostics.measure(Stage.SUMMARY_COMMIT)', 1)[1].split('terminal = terminal.copy(succeeded = true)', 1)[0]
        self.assertLess(commit.index('transactions.run { db ->'), commit.index('insertSummary(db, id,'))
        self.assertLess(commit.index('insertSummary(db, id,'), commit.index('CloudContextUsageStore.invalidate(db, id)'))
        insert = service.split('private fun insertSummary(', 1)[1].split('internal fun <T> readQuery', 1)[0]
        self.assertIn('check(db.insertOrThrow("context_archives"', insert)
        self.assertIn('!= -1L)', insert)

    def test_idle_summary_commit_reloads_actual_without_a_new_model_request(self):
        controller = text('ChatController.kt')
        activity = controller.split('private fun postCompressionActivity(', 1)[1].split('internal fun timelineHistory', 1)[0]
        success = activity.split('if (!value.running && value.succeeded && value.failure == null && value.taskId == null)', 1)[1].split('if (value.running)', 1)[0]
        self.assertIn('value.runId == null && completedMainCompression[value.conversationId] != value.id', success)
        self.assertIn('idleCompressionUsageRevision.incrementAndGet()', success)
        self.assertIn('(runtimeStore?.contextUsageRevision ?: 0L) + idleCompressionUsageRevision.get()', controller)
        self.assertIn('contextReceiptRevision = controller.contextUsageRevision', text('MainActivity.kt'))
        self.assertIn('LaunchedEffect(controller, conversation, receiptRevision,', text('ui/screens/chat/conversation/ChatContextUsage.kt'))

    def test_all_request_sources_update_the_conversation_ledger(self):
        for path in ('storage/SQLiteRuntimeStore.kt', 'model/usage/SQLiteAdditionalUsageStore.kt',
                     'model/usage/SQLiteChildUsageStore.kt', 'context/SQLitePreparationRuntime.kt'):
            self.assertIn('ConversationUsageStore.record(db', text(path))
        ledger = text('storage/ConversationUsageStore.kt')
        for field in ('inputTokens', 'outputTokens', 'cachedTokens', 'cacheCreationTokens'):
            self.assertIn('usage.' + field + ' ?: old?.' + field, ledger)
        self.assertIn('if (merged == old', ledger)
        self.assertIn('private data class Fields(', ledger)
        self.assertIn('val merged = Fields(', ledger)
        self.assertNotIn('val merged = ModelEvent.Usage(', ledger)
        self.assertNotIn('runtime_checkpoints', ledger.split('fun read(', 1)[1].split('private fun readUsage', 1)[0])

    def test_ledger_is_chosen_whole_without_adding_current_usage(self):
        controller = text('ChatController.kt').split('internal fun conversationTokenUsage(', 1)[1].split('internal val usageRevision', 1)[0]
        self.assertIn('ConversationUsageStore.read(db, conversation.value)\n                ?:', controller)
        self.assertNotIn(' + ', controller)
        dialog = text('ui/screens/chat/conversation/ChatUsageDialog.kt')
        self.assertIn('conversationId ?: return@LaunchedEffect', dialog)
        self.assertIn('controller.conversationTokenUsage(owner)', dialog)
        self.assertNotIn('recordedRequestUsage()', dialog)

    def test_production_composer_gets_fraction_and_unclamped_decimal_label(self):
        main = text('MainActivity.kt')
        self.assertIn('contextFraction = contextUsage.fraction, contextUsageText = contextUsageLabels.first', main)
        self.assertIn('contextTokensText = contextUsageLabels.second', main)
        self.assertIn('rememberChatContextUsageLabels(contextUsage, usageLocale)', main)
        self.assertIn('rememberChatContextUsage(', main)
        helper = text('ui/screens/chat/conversation/ChatContextUsage.kt')
        self.assertIn('withContext(Dispatchers.IO)', helper)
        self.assertNotIn('contentRevision', helper)
        self.assertIn('catch (cancelled: CancellationException) { throw cancelled }', helper)
        model = text('ui/model/CloudContextUsage.kt')
        self.assertIn('coerceIn(0f, 1f)', model)
        self.assertIn('minimumFractionDigits = 1; maximumFractionDigits = 1', model)
        self.assertNotIn('outputTokens', model)
        self.assertNotIn('reserveTokens', model)

    def test_actual_label_and_window_use_provider_settings_even_during_a_run(self):
        main = text('MainActivity.kt')
        self.assertIn('contextTokensText = contextUsageLabels.second', main)
        controller = text('ChatController.kt')
        binding = controller.split('bindContextUsage(assistant,', 1)[1].split('val owned = ChatRunner', 1)[0]
        self.assertIn('provider.contextWindowOverride?.toLong()', binding)
        self.assertNotIn('frozen.policy.contextTokens', binding)
        self.assertIn('readRegisteredModel(metadata.model)?.settings?.contextWindowOverride', text('storage/ProviderRepository.kt'))
        self.assertIn('if (conversation == null) return app.daiyu.android.ui.model.CloudContextUsageUi(0, model.windowTokens)', controller)
        helper = text('ui/screens/chat/conversation/ChatContextUsage.kt')
        self.assertIn('controller.cloudContextUsage(conversation)', helper)
        self.assertNotIn('conversation ?: return', helper)

    def test_actual_zero_survives_validation_and_receipt_restore(self):
        model = text('ui/model/CloudContextUsage.kt')
        self.assertIn('CodexContextPolicy.acceptedInput(usage, window)', model)
        policy = (ROOT / 'core-domain/src/main/kotlin/app/daiyu/android/domain/context/CodexContextPolicy.kt').read_text()
        self.assertIn('usage.inputTokens?.takeIf { it >= 0 }', policy)
        self.assertIn('inputTokens?.takeIf { it >= 0 }', model)
        self.assertIn('it.input >= 0', text('storage/CloudContextUsageStore.kt'))
        self.assertIn('"${compact(inputTokens)}/${compact(windowTokens?.takeIf { it > 0 })}"', model)

    def test_schema_upgrade_installs_before_early_return_and_does_not_seed_actuals(self):
        schema = text('storage/ConversationDatabase.kt')
        schema_version = re.search(r'null,\s*(\d+)\)', schema)
        self.assertIsNotNone(schema_version)
        self.assertGreaterEqual(int(schema_version.group(1)), 32)
        upgrade = schema.split('override fun onUpgrade(', 1)[1]
        guard = 'oldVersion in 1..35 && newVersion == 36'
        self.assertIn(guard, upgrade)
        schema_33_path = re.search(
            r'if\s*\(\s*oldVersion\s*==\s*33\s*\)\s*\{(?P<body>[^{}]*)\}', upgrade)
        self.assertIsNotNone(schema_33_path)
        self.assertLess(upgrade.index(guard), schema_33_path.start())
        direct_upgrade = schema_33_path.group('body')
        self.assertIn('SQLiteGenerationOutputStore.upgradeProtocols(db)', direct_upgrade)
        self.assertIn('SQLiteGenerationAttemptStore.upgradeOutcomeLimit(db)', direct_upgrade)
        self.assertRegex(direct_upgrade, r'\breturn\s*$')
        legacy_upgrade = upgrade[schema_33_path.end():]
        for token in ('CloudContextUsageStore.installSchema(db)', 'ConversationUsageStore.installSchema(db)',
                      'ConversationUsageStore.backfill(db)'):
            self.assertNotIn(token, direct_upgrade)
            self.assertLess(legacy_upgrade.index(token), legacy_upgrade.rindex('migrateVideoBlocks(db)'))
        self.assertIn('if (needsUsageReceiptBackfill) ConversationUsageStore.backfill(db)', legacy_upgrade)
        self.assertNotIn('CloudContextUsageStore.record', schema)

    def test_sql_schema_keeps_request_receipts_when_messages_are_deleted(self):
        db = sqlite3.connect(':memory:')
        db.execute('PRAGMA foreign_keys=ON')
        db.execute('CREATE TABLE conversations(id TEXT PRIMARY KEY)')
        db.execute('CREATE TABLE messages(id TEXT PRIMARY KEY,conversation_id TEXT REFERENCES conversations(id) ON DELETE CASCADE)')
        db.execute(create_sql('storage/CloudContextUsageStore.kt'))
        db.execute(create_sql('storage/ConversationUsageStore.kt'))
        db.execute("INSERT INTO conversations VALUES('a')")
        db.execute("INSERT INTO messages VALUES('message','a')")
        db.execute("INSERT INTO context_ui_state VALUES('a','{}')")
        db.execute("INSERT INTO conversation_usage_receipts(conversation_id,request_owner,request_id,input_tokens) VALUES('a','owner','request',100)")
        db.execute("DELETE FROM messages WHERE id='message'")
        self.assertEqual(100, db.execute('SELECT input_tokens FROM conversation_usage_receipts').fetchone()[0])
        with self.assertRaises(sqlite3.IntegrityError):
            db.execute("INSERT INTO conversation_usage_receipts(conversation_id,request_owner,request_id) VALUES('a','owner','request')")
        db.execute("DELETE FROM conversations WHERE id='a'")
        self.assertEqual(0, db.execute('SELECT COUNT(*) FROM conversation_usage_receipts').fetchone()[0])
        self.assertEqual(0, db.execute('SELECT COUNT(*) FROM context_ui_state').fetchone()[0])
        db.close()

if __name__ == '__main__':
    unittest.main()
