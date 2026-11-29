"""Keep legacy migration fixtures aligned with the fixed production schema contract."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
TESTS = ROOT / 'app/src/androidTest/kotlin/app/daiyu/android'


class FormalSchemaFixtureContractTests(unittest.TestCase):
    def test_legacy_upgrades_retain_fixed_target_and_full_data_oracles(self):
        date = (TESTS / 'storage/ConversationDateGroupingTest.kt').read_text().split('fun testSchema32UpgradeThenContinuationRenameAndPinKeepTheOriginalDay()', 1)[1].split('fun testExplicitAndImplicit', 1)[0]
        for token in ('db.writableDatabase.version = 32', 'assertEquals(35, db.readableDatabase.version)',
                      'assertEquals(old, accepted.sidebarDateMillis)',
                      'assertEquals(old, row.dateGroupMillis); assertFalse(row.isToday)',
                      'assertEquals(ConversationDrawerSection.Pinned',
                      'assertEquals(old, db.conversations().single().sidebarDateMillis)'):
            self.assertIn(token, date)
        runtime = (TESTS / 'storage/SQLiteRuntimeStoreDatabaseTest.kt').read_text().split('fun testVersionFiveUpgradePreservesSeqHistoryAndDraft()', 1)[1].split('fun testMalformedCheckpoint', 1)[0]
        for token in ('db.writableDatabase.version=5', 'assertEquals(35, db.readableDatabase.version)',
                      'assertEquals(before.map {it.first},restored.map {it.first})',
                      'assertEquals(text.blocks,restored.last().second.blocks)',
                      'assertEquals(text.historySegments,restored.last().second.historySegments)',
                      'assertEquals("draft",db.conversations().single().draft)',
                      'assertEquals(RunStatus.INTERRUPTED,restored.last().second.status)'):
            self.assertIn(token, runtime)
        generation = (TESTS / 'storage/GenerationSchemaMigrationTest.kt').read_text().split('fun testEveryVersionOneThroughTenUpgradesThroughRealHelperAndReopens()', 1)[1].split('fun testStrictV11', 1)[0]
        for token in ('for (version in (1..10).toList() + 29)',
                      'assertEquals("source v$version", 35, db.version)',
                      'assertEquals(35, reopenedDb.version)', 'assertEquals(before.keys + added, migrated.keys)',
                      'assertEquals(0, count(db, "generation_attempts"))',
                      'assertEquals(0, count(db, "generation_outputs"))',
                      'assertEquals("retained draft", helper.conversations().single().draft)',
                      'assertEquals(after, snapshot(reopenedDb))'):
            self.assertIn(token, generation)

    def test_child_access_upgrade_keeps_nullable_assignment_and_legacy_history(self):
        source = (TESTS / 'storage/ChildCommandSchemaMigrationTest.kt').read_text()
        method = source.split('fun testVersionThirtyAddsNullableAccessWithoutChangingLegacyHistory()', 1)[1].split('fun testVersionTwentyAddsOnlyNullableDisplaySnapshots()', 1)[0]
        self.assertEqual(2, method.count('oldColumns + listOf("tool_access_json", "original_role", "assigned_profile_id"), columns(sql)'))
        for token in ('raw.version = 30', 'assertEquals(35, sql.version)',
                      'assertEquals(oldMessages, messages(sql)); assertEquals(oldWitnesses, witnesses(sql))',
                      'assertEquals("TEXT", c.getString(2)); assertEquals(0, c.getInt(3)); assertTrue(c.isNull(4))',
                      'assertTrue(it.moveToFirst()); assertTrue(it.isNull(0))',
                      'assertEquals(app.daiyu.android.domain.delegation.ChildToolAccess.NONE, task.access)',
                      'assertNull(task.originalRole)', 'assertEquals(task.profileId, task.assignedProfileId)',
                      'SQLiteChildTaskStore.installAccessSchema(sql)',
                      'assertEquals(task, SQLiteChildTaskStore(helper).list(conversation.value).single())'):
            self.assertIn(token, method)

    def test_compression_success_keeps_full_terminal_identity(self):
        source = (TESTS / 'timeline/ChatTimelineDatabaseTest.kt').read_text()
        method = source.split('fun testCompressionKeepsCompleteSummaryActualModelProgressAndLegacyUnknown()', 1)[1].split('fun testAcceptedRuntimeSummary', 1)[0]
        for token in ('assertNotNull(archive)', 'assertEquals(summary, entry.summary); assertEquals(model, entry.model)',
                      'assertEquals(2, progress.size)',
                      'assertEquals(progress.first().copy(running = false, succeeded = true), progress.last())',
                      'assertEquals(entry.id, progress.first().id)',
                      'assertEquals(TimelineAnchor.at(originals, originals.lastIndex), progress.first().anchor)',
                      'assertEquals(progress.first().anchor, entry.anchor)',
                      'assertEquals(summary, legacy.summary); assertNull(legacy.model)'):
            self.assertIn(token, method)
