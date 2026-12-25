"""The targeted history smoke run must not discover unrelated pressure harnesses."""
import json
from pathlib import Path
import tempfile
import unittest

import test_speech_platform_discovery as discovery


TIMING = "app.daiyu.android.storage.HistoryIndexTimingTest"
SUITE = (TIMING, "app.daiyu.android.ConversationPaneSwitchActivityTest",
         "app.daiyu.android.ui.screens.chat.conversation.ChatInitialPositionTest")


class HistoryIndexSmokeScopeTest(unittest.TestCase):
    def test_only_selected_history_sources_are_discovered(self):
        helper = discovery.SpeechPlatformDiscoveryTest()
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            helper.fixture(root)
            for name in SUITE:
                package, cls = name.rsplit(".", 1)
                path = root / "app/src/androidTest/kotlin" / (name.replace(".", "/") + ".kt")
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text(f"package {package}\nclass {cls} : TestCase() {{\n fun testCase() {{}}\n}}\n")
            pressure = root / "app/src/androidTest/kotlin/app/daiyu/android/MixedTwentyPressure.kt"
            pressure.write_text("package app.daiyu.android\nclass MixedTwentyPressure : TestCase() {\n fun testPressure() {}\n}\n")
            for classes in ((TIMING,), SUITE):
                result = helper.select(root, classes=",".join(classes), count=1)
                self.assertEqual(0, result.returncode, result.stderr)
                inventory = json.loads((root / "smoke/instrumentation-shards.json").read_text())
                self.assertEqual("targeted", inventory["discovery_scope"])
                self.assertEqual(dict.fromkeys(classes, 1), inventory["all_classes"])
            path = root / "app/src/androidTest/kotlin" / (TIMING.replace(".", "/") + ".kt")
            with path.open("a") as out:
                out.write("class OtherTest : TestCase() {}\n")
            result = helper.select(root, classes=TIMING, count=1)
            self.assertNotEqual(0, result.returncode)
            self.assertIn("Ambiguous instrumentation test declaration", result.stderr)
