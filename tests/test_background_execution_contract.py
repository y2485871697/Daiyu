"""Controller wiring guards; JVM tests exercise ownership and actual Android service lifecycle."""
from pathlib import Path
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
        for token in ["acquireExecution {", "token.revoked = true", "token.cancellation.cancel()", "stop(owner)", "backgroundRuns[owner.runId]"]:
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

    def test_unknown_cleanup_fixture_keeps_local_lease_without_poisoning_process_service(self):
        fixture = (ROOT / "app/src/androidTest/kotlin/app/daiyu/android/ControllerVirtualDisplayParentTest.kt").read_text()
        self.assertIn("import app.daiyu.android.execution.UserExecutionLeases", fixture)
        self.assertNotIn("val execution = app.daiyu.android.execution", fixture)
        self.assertIn("UserExecutionLeases().apply { started(attach()) }", fixture)
        self.assertIn("acquireExecution = { onStop -> execution.acquire(onStop) }", fixture)
        unknown = fixture.split("fun testReleaseReceiptUnknownRetainsSameSessionRunIdentityAndExclusiveLease()", 1)[1].split("fun testProductionCleanup", 1)[0]
        self.assertEqual(2, unknown.count("assertEquals(1, f.execution.count())"))
        self.assertNotIn("execution.revoke", fixture)
        self.assertNotIn("execution.retireIfIdle", fixture)

    def test_original_haptic_settings_motor_usage_and_tick_rate_are_not_replaced(self):
        engine = (ROOT / "core-domain/src/main/kotlin/app/daiyu/android/domain/haptics/HapticEngine.kt").read_text()
        port = (APP / "haptics/AndroidHapticPort.kt").read_text()
        self.assertIn("private fun tickInterval(): Long = if (foreground) 32L else 80L", engine)
        self.assertIn("if (now - lastTick < tickInterval()) { skipped?.invoke(TickSkip.THROTTLED); return null }", engine)
        self.assertIn("nextTick = now + interval", engine)
        self.assertIn("VibrationAttributes.USAGE_TOUCH", port)
        self.assertIn("if (request.background) VibrationAttributes.USAGE_NOTIFICATION else VibrationAttributes.USAGE_TOUCH", port)
        self.assertIn("if (request.background) AudioAttributes.USAGE_NOTIFICATION else AudioAttributes.USAGE_ASSISTANCE_SONIFICATION", port)
        self.assertIn("if (!request.generation && !request.background && request.agentAction == null && request.intensity == HapticIntensity.DEFAULT)", port)
        self.assertIn("if (!systemEnabled()) HapticDelivery.SYSTEM_DISABLED", port)
        self.assertIn("generation = true, background = !foreground", engine)
        self.assertNotIn("FLAG_BYPASS", port)
        for token in ["settings.generationOn", "settings.backgroundOn", "settings.backgroundReasoningOn"]:
            self.assertIn(token, engine)

if __name__ == "__main__":
    unittest.main()
