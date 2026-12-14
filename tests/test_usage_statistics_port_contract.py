"""检查完整用量统计的源码连接。"""
from pathlib import Path
import re
import sqlite3
import unittest
ROOT = Path(__file__).resolve().parents[1]
SRC = ROOT / 'app/src/main/kotlin/app/daiyu/android'
def read(p): return (SRC / p).read_text()
class UsageStatisticsPortContractTest(unittest.TestCase):
    def test_new_and_upgraded_databases_install_independent_accounting(self):
        source=read('storage/ConversationDatabase.kt')
        version = int(re.search(r'SQLiteOpenHelper\(context, "conversations\.db", null, (\d+)\)', source).group(1))
        self.assertGreaterEqual(version, 34)
        self.assertIn(f'oldVersion in 1..{version - 1} && newVersion == {version}', source)
        create = source.split('override fun onCreate', 1)[1].split('override fun onUpgrade', 1)[0]
        self.assertIn('UsageStatisticsStore.install(db)', create)
        upgrade=source.split('override fun onUpgrade',1)[1]
        self.assertLess(upgrade.index('UsageStatisticsStore.install(db)'),upgrade.rindex('migrateVideoBlocks(db)'))
        self.assertLess(upgrade.index('ConversationUsageStore.backfill(db)'),upgrade.index('UsageStatisticsStore.install(db)'))
        self.assertEqual(2, source.count('UsageStatisticsStore.created(db, value.id.value, value.updatedAt)'))
    def test_upgrade_preserves_installed_authoritative_receipts_even_when_empty(self):
        source=read('storage/ConversationDatabase.kt')
        upgrade=source.split('override fun onUpgrade',1)[1].split('private fun installWorkspaceBindings',1)[0]
        self.assertIn('val needsUsageReceiptBackfill = !db.rawQuery(',upgrade)
        self.assertIn('arrayOf("conversation_usage_receipts")',upgrade)
        self.assertLess(upgrade.index('val needsUsageReceiptBackfill'),upgrade.index('SQLiteRuntimeStore.installSchema(db)'))
        self.assertIn('if (needsUsageReceiptBackfill) ConversationUsageStore.backfill(db)',upgrade)
        self.assertNotIn('SELECT count(*) FROM conversation_usage_receipts',upgrade)
    def test_request_table_does_not_cascade_with_runtime_or_messages(self):
        source=read('storage/UsageStatisticsStore.kt')
        expression=source.split('db.execSQL("CREATE TABLE IF NOT EXISTS $REQUESTS',1)[1].split(')")',1)[0]
        self.assertNotIn('REFERENCES',expression)
        self.assertIn('id TEXT PRIMARY KEY',expression)
        self.assertIn('CONFLICT_REPLACE',source)
        self.assertIn('check(prior == null || prior == listOf(',source)
        self.assertNotIn('takeLast(4000)', source)
    def test_partial_null_merge_and_persist_before_ack(self):
        source=read('model/usage/UsageRecordingModel.kt')
        fields=read('storage/UsageStatisticsStore.kt')
        for field in ('input','output','cached','creation'): self.assertIn('next.'+field+' ?: '+field,fields)
        self.assertIn('val current = start()',source)
        self.assertIn('val current = if ((transport as? RequestRetryModelSession)?.retriesCurrentRequest == true) start()\n                else checkNotNull(request) { "尚无可恢复的用量请求" }',source)
        self.assertIn('observe(event)\n            persist()\n            try { sink(event) } finally { persist() }',source)
        self.assertIn('batch.events.forEach(::observe)\n            persist()',source)
        self.assertIn('nextAcknowledged(outputs, { current.deliver(it, localSink) }',source)
        self.assertIn('catch (failure: Exception)',source)
    def test_frozen_metadata_and_every_production_model_path_are_wired(self):
        controller=read('ChatController.kt')
        self.assertIn('UsageRecorder.install(controller.database)',controller)
        self.assertIn('UsageRecorder.wrap(preparedModel, requestProvider, conversationId.value)',controller)
        self.assertLess(controller.index('assembledDelegate.withBackgroundResume(background)'),controller.index('UsageRecorder.wrap(preparedModel'))
        self.assertEqual(2,controller.count('UsageRecorder.wrap(messageImages.wrap(delegate, provider), provider)'))
        for path in ('title/TitleModelCoordinator.kt','context/ProviderSummaryModel.kt','model/auxiliary/AuxiliaryVisionModelAdapter.kt','pet/AndroidPetModelPort.kt'):
            self.assertIn('UsageRecorder.wrap(',read(path))
        self.assertIn('snapshot.usageIdentity',read('model/usage/UsageRecorder.kt'))
        self.assertIn('.opt("model") as? String',read('model/usage/UsageRecorder.kt'))
        self.assertIn('inferConversation = false',read('pet/AndroidPetModelPort.kt'))
        self.assertIn('frozen.settings.copy(usageIdentity = null)',read('storage/ProviderRepository.kt'))
    def test_retirement_and_branch_share_real_write_transactions(self):
        self.assertIn('UsageStatisticsStore.retire(db, id.value)',read('storage/ConversationDatabase.kt'))
        actions = read('storage/MessageActionStore.kt')
        self.assertIn('UsageStatisticsStore.retireMessages(db, removed.filter { it.id != preservedUser })', actions)
        self.assertIn('preservedUser: MessageId? = null', actions)
        self.assertIn('commitPrefix(db, revision.target.conversationId, history, revision.prefix, revision.user.id)', actions)
        self.assertIn('commitPrefix(db, target.conversationId, history, retained)', actions)
        self.assertIn('UsageStatisticsStore.retireMessages(db, original.drop(cutoff))',read('context/ContextService.kt'))
        self.assertIn('UsageStatisticsStore.created(db, copy.value, values.getAsLong("updated"))',read('context/ProductionConversationBranch.kt'))
        store=read('storage/UsageStatisticsStore.kt')
        self.assertIn('SQLiteText.read(db, "messages", "blocks", "id", id)',store)
        self.assertNotIn('SELECT role,blocks FROM messages',store)
    def test_complete_backup_has_receipts_and_static_statistics_not_execution(self):
        source=read('backup/NeutralBackupService.kt')
        self.assertIn('spool.write(archiveVersion, payload, portable)',source)
        self.assertIn('statistics.toString()',source)
        self.assertIn('.put("statistics", capture.statistics)',source)
        self.assertIn('val statisticsReceipt = BackupStatisticsCodec.prepare(db, parsed.statistics,',source)
        self.assertLess(source.index('onStage("正在提交导入事务")'),source.index('BackupStatisticsCodec.verify(db, parsed.statistics, statisticsReceipt)'))
        self.assertIn('UsageStatisticsStore.importLegacyReceipts(db, missing,',source)
        self.assertIn('preserveExistingFor =',source)
        self.assertIn('legacyRequests',source)
        codec=read('backup/BackupStatisticsCodec.kt')
        for field in ('request_owner','request_id','window_tokens','retired_messages'): self.assertIn(field,codec)
        self.assertIn('if (previous != null && !same(fields, previous, row))',codec)
        for token in ('conversation in restoringConversations', 'conversation in incoming.textConversations',
                      'same(fields.filterNot', 'retirement.before', 'retirement.after'):
            self.assertIn(token,codec)
        self.assertIn('restoringConversations = missing',source)
        self.assertIn('val duplicateSnapshot = seen && missing.isEmpty()',source)
        self.assertIn('BackupStatisticsCodec.restore(db, parsed.statistics, statisticsReceipt)',source)
        self.assertNotIn('CONFLICT_REPLACE',codec)
        self.assertNotIn('launch_count',codec)
        self.assertEqual(2,read('backup/BackupPackageSpool.kt').count('1L..9L'))
    def test_unknown_metadata_stays_unknown_and_no_bounded_reader_drives_totals(self):
        source=read('storage/UsageStatisticsStore.kt')
        migrated=source.split('fun importLegacyReceipts',1)[1].split('fun created',1)[0]
        self.assertNotIn('System.currentTimeMillis',migrated)
        self.assertNotIn('put("model_id"',migrated)
        self.assertNotIn('put("at_millis"',migrated)
        ui=read('ui/RetainedConversationData.kt').split('fun stats()',1)[1].split('fun folders',1)[0]
        self.assertIn('UsageStatisticsStore.snapshot',ui)
        self.assertIn('currentAccountingTokens',read('data/repository/UsageStatsSnapshot.kt'))
        screen = read('ui/screens/stats/UsageStatsScreen.kt')
        self.assertNotIn('usage-model-coverage', screen)
        self.assertNotIn('usage-accounting-coverage', screen)
    def test_statistics_missing_tokens_display_zero_without_changing_shared_semantics(self):
        source = read('ui/screens/stats/UsageStatsScreen.kt')
        self.assertIn('private fun formatStatsTokens(value: Long?): String = formatTokenCount(value ?: 0L)', source)
        self.assertNotIn('formatUsageTokens', source)
        self.assertNotIn('"—"', source)
        self.assertIn('value?.let(::formatTokenCount) ?: "—"', read('data/repository/RecordedUsageProjection.kt'))
        self.assertIn('formatStatsTokens(model.totalTokens.takeIf { model.totalAvailable })', source)
        self.assertIn('formatStatsTokens(model.freshInputTokens.takeIf { model.freshInputAvailable })', source)
        self.assertIn('formatStatsTokens(model.outputTokens.takeIf { model.outputComplete })', source)
        for value in ('model.dailyAverageTokens', 'model.conversationAverageTokens', 'tokens.freshInput'):
            self.assertIn(f'formatStatsTokens({value})', source)
        self.assertIn('scoped(currentTokens?.freshInput, tokens.freshInput)', source)
        for value in ('model.reportedCachedTokens', 'model.reportedCreationTokens',
                      'tokens.reportedCached', 'tokens.reportedCreation'):
            self.assertIn(f'formatStatsTokens({value})', source)

    def test_statistics_unavailable_counts_display_zero(self):
        source = read('ui/screens/stats/UsageStatsScreen.kt')
        for flag, value in (('currentDataAvailable', 'currentConversations'),
                            ('lifetimeAccountingAvailable', 'lifetimeConversations'),
                            ('currentDataAvailable', 'currentMessages'),
                            ('lifetimeAccountingAvailable', 'lifetimeMessages'),
                            ('lifetimeAccountingAvailable', 'launchCount')):
            self.assertIn(f'if (stats.{flag}) formatStatCount(stats.{value}.toLong()) else "0"', source)

    def test_statistics_missing_cache_rate_and_zero_denominator_display_zero(self):
        source = read('ui/screens/stats/UsageStatsScreen.kt')
        self.assertIn('tokens.input != null && tokens.cached != null && tokens.input > 0L)', source)
        self.assertIn('formatCacheHitRate(tokens.cached, tokens.input) else "0"', source)
        self.assertIn('if (model.cachedComplete && model.inputComplete && model.inputTokens > 0L)', source)
        self.assertIn('formatCacheHitRate(model.cachedTokens, model.inputTokens) else "0"', source)
        self.assertIn('Modifier.fillMaxWidth().testTag("usage-model-metric:$label")', source)

if __name__=='__main__': unittest.main()
