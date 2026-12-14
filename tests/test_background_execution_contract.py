"""Controller wiring guards; JVM tests exercise ownership and actual Android service lifecycle."""
from pathlib import Path
import re
import sqlite3
import unittest
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
APP = ROOT / "app/src/main/kotlin/app/daiyu/android"

class BackgroundExecutionContract(unittest.TestCase):
    def test_only_user_execution_foreground_permissions_and_private_service(self):
        manifest = ET.parse(ROOT / "app/src/main/AndroidManifest.xml").getroot()
        key = "{http://schemas.android.com/apk/res/android}"
        permissions = {node.get(key + "name") for node in manifest.findall("uses-permission")}
        self.assertTrue({"android.permission.FOREGROUND_SERVICE", "android.permission.FOREGROUND_SERVICE_SPECIAL_USE"} <= permissions)
        service = next(n for n in manifest.findall("application/service") if n.get(key + "name") == ".execution.UserExecutionService")
        self.assertEqual("false", service.get(key + "exported"))
        self.assertEqual("specialUse", service.get(key + "foregroundServiceType"))
        self.assertNotIn("android.permission.ACCESS_NOTIFICATION_POLICY", permissions)

    def test_service_is_confirmed_before_model_or_database_admission(self):
        controller = (APP / "ChatController.kt").read_text()
        send = controller.split("private fun sendPrepared(", 1)[1]
        self.assertLess(send.index("!beginExecution(token)"), send.index("val frozenDraft"))
        self.assertIn("retainExecution(token, assistant)", send)
        begin = controller.split("private fun beginExecution(", 1)[1].split("private fun retainExecution", 1)[0]
        for token in ["acquireExecution {", "token.revoke(PreparationRevocation.EXECUTION_LEASE)", "token.cancellation.cancel()", "stop(owner)", "backgroundRuns[owner.runId]"]:
            self.assertIn(token, begin)
        self.assertIn("app.daiyu.android.execution.UserExecutionService.acquire(application, onStop)", controller)
        service = (APP / "execution/UserExecutionService.kt").read_text()
        self.assertIn("lease.awaitStarted(8_000)", service)
        self.assertIn("START_NOT_STICKY", service)
        self.assertIn("leases.started(current)", service)
        self.assertIn("FOREGROUND_SERVICE_TYPE_SPECIAL_USE", service)

    def test_physical_drain_not_pause_wait_or_window_lifecycle_releases_lease(self):
        controller = (APP / "ChatController.kt").read_text()
        prune = controller.split("private fun pruneExecutionLeases()", 1)[1].split("// Tools can exist", 1)[0]
        for token in ["mainRuns.values.any { it.initial.runId == run }", "backgroundRuns[run]?.isReleased() == false", "!it.drained", "UserExecutionService.release(lease)"]:
            self.assertIn(token, prune)
        cleanup = controller.split("private fun cleanupRun(", 1)[1].split("@Synchronized internal fun canRetry", 1)[0]
        self.assertLess(cleanup.index("if(!lifetime.deviceCleanup.drained) return"), cleanup.index("pruneExecutionLeases()"))
        self.assertIn("releaseExecutionPreparation(token)", controller)
        self.assertIn("if (!retained) app.daiyu.android.execution.UserExecutionService.release(lease)", controller)
        self.assertIn("unacceptedTools.remove(tools)?.execution?.let(app.daiyu.android.execution.UserExecutionService::release)", controller)
        self.assertIn("if (!token.executionTransferred)", controller)
        service = (APP / "execution/UserExecutionService.kt").read_text()
        self.assertIn("leases.requestStop(current)", service)
        self.assertIn("leases.retireIfIdle(current)", service)
        for forbidden in ["UserExecutionService", "pruneExecutionLeases"]:
            main = (APP / "MainActivity.kt").read_text()
            self.assertNotIn(forbidden, main)


    def test_notification_tracks_dots_not_service_leases(self):
        service = (APP / "execution/UserExecutionService.kt").read_text()
        controller = (APP / "ChatController.kt").read_text()
        self.assertIn('.setContentTitle("代鱼")', service)
        self.assertIn('.setContentText("${counts.running}个进行中•${counts.completed}个已完成")', service)
        self.assertNotIn('leases.count()', service)
        self.assertIn('controller.conversationMarkerRevision.collectLatest', service)
        self.assertIn('withContext(Dispatchers.IO)', service)
        self.assertIn('controller.activeRunOwners().mapNotNullTo(hashSetOf())', service)
        self.assertIn('id.startsWith("voice-call-")', service)
        self.assertIn('ConversationCompletionMarkers.countCompleted(', service)
        self.assertIn('summaryScope.cancel()', service)
        for event in ['retainExecution(token, assistant)', 'mainRuns.remove(lifetime.initial.conversationId)',
                      'ConversationCompletionMarkers.acknowledge(database.writableDatabase, receipt)', 'mutation()']:
            self.assertIn('conversationMarkersChanged()', controller.split(event, 1)[1][:100])
        self.assertIn('controller.acknowledgeCompletion(receipt)', (APP / 'MainActivity.kt').read_text())

    def test_sqlite_completion_count_excludes_active_already_read_and_hidden_conversations(self):
        source = (APP / 'storage/ConversationCompletionMarkers.kt').read_text()
        db = sqlite3.connect(':memory:')
        self.addCleanup(db.close)
        db.executescript("""PRAGMA foreign_keys=ON;
            CREATE TABLE conversations(id TEXT PRIMARY KEY);
            CREATE TABLE messages(id TEXT PRIMARY KEY, conversation_id TEXT, run_id TEXT, role TEXT, status TEXT);
        """)
        for statement in re.findall(r'db.execSQL\("""(.*?)"""', source, re.S):
            db.execute(statement)
        query = re.search(r'"(SELECT COUNT\(\*\) FROM conversation_completion_markers[^"]+)"', source)[1]
        exclude = re.search(r'"( AND conversation_id NOT IN \().+?\)"', source)[1]

        def completed(*active):
            suffix = exclude + ','.join('?' for _ in active) + ')' if active else ''
            return db.execute(query + suffix, active).fetchone()[0]

        for cid in ['a', 'b', 'voice-call-hidden', 'stopped', 'history']:
            db.execute('INSERT INTO conversations VALUES(?)', (cid,))
            db.execute('INSERT INTO messages VALUES(?,?,?, ?, ?)', (cid, cid, cid, 'assistant',
                       'COMPLETED' if cid == 'history' else 'RUNNING'))
        self.assertEqual(0, completed())
        db.execute("UPDATE messages SET status='STOPPED' WHERE id='stopped'")
        db.execute("UPDATE messages SET status='COMPLETED' WHERE status='RUNNING'")
        self.assertEqual(2, completed())
        self.assertEqual(1, completed('a'))
        self.assertEqual(0, completed('a', 'b'))
        db.execute("DELETE FROM conversation_completion_markers WHERE conversation_id='a'")
        self.assertEqual(1, completed())
        db.execute("DELETE FROM conversations WHERE id='b'")
        self.assertEqual(0, completed())

    def test_foreground_and_background_share_touch_usage_and_tick_rate(self):
        engine = (ROOT / "core-domain/src/main/kotlin/app/daiyu/android/domain/haptics/HapticEngine.kt").read_text()
        port = (APP / "haptics/AndroidHapticPort.kt").read_text()
        self.assertIn("const val TICK_INTERVAL_MS = 32L", engine)
        self.assertIn("if (now - lastTick < TICK_INTERVAL_MS) { skipped?.invoke(TickSkip.THROTTLED); return null }", engine)
        self.assertIn("nextTick = now + TICK_INTERVAL_MS", engine)
        self.assertIn("VibrationAttributes.USAGE_TOUCH", port)
        self.assertIn("AudioAttributes.USAGE_ASSISTANCE_SONIFICATION", port)
        self.assertNotIn("USAGE_NOTIFICATION", port)
        self.assertIn("if (!request.generation && !request.background && request.agentAction == null && request.intensity == HapticIntensity.DEFAULT)", port)
        self.assertIn("if (!systemEnabled()) HapticDelivery.SYSTEM_DISABLED", port)
        self.assertIn("generation = true, background = !foreground", engine)
        self.assertNotIn("FLAG_BYPASS", port)
        for token in ["settings.generationOn", "settings.backgroundOn", "settings.backgroundReasoningOn"]:
            self.assertIn(token, engine)

if __name__ == "__main__":
    unittest.main()
