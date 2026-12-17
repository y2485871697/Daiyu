"""Execute the production selector only; no emulator or project compilation."""
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
SCRIPT = (ROOT / "scripts/smoke_boot.sh").read_text().split("<<'PYCOUNT'\n", 1)[1].split("\nPYCOUNT", 1)[0]
CLASS = "app.daiyu.android.voice.SpeechAudioFileAndroidTest"
SOURCE = Path("app/src/androidTest/kotlin/app/daiyu/android/voice/SpeechAudioFileAndroidTest.kt")
LEGACY = "package app.daiyu.android.voice\nclass SpeechAudioFileAndroidTest : TestCase() {\n fun testNativeDuration() {}\n}\n"


class SpeechPlatformDiscoveryTest(unittest.TestCase):
    def select(self, root, shard=0, classes=CLASS, mode="smoke", count=4):
        return subprocess.run([sys.executable, "-B", "-"], input=SCRIPT, cwd=root, text=True, capture_output=True,
                              env=dict(os.environ, SMOKE_SCRIPT_DIR=str(ROOT / "scripts"), SMOKE_MODE=mode,
                                       SMOKE_TEST_CLASSES=classes, SMOKE_SHARD_COUNT=str(count), SMOKE_SHARD_INDEX=str(shard)))

    def fixture(self, root, source=LEGACY):
        (root / "smoke").mkdir()
        path = root / SOURCE
        path.parent.mkdir(parents=True)
        path.write_text(source)
        (path.parent / "UnrelatedTest.kt").write_text(
            "package app.daiyu.android.voice\nclass OneTest : TestCase() {\n fun testOne() {}\n}\nclass TwoTest : TestCase() {}\n")

    def test_exact_speech_scope_ignores_unrelated_inventory_and_keeps_empty_shards(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self.fixture(root)
            for shard in range(4):
                result = self.select(root, shard)
                self.assertEqual(0, result.returncode, result.stderr)
                selection = json.loads((root / "smoke/selection.json").read_text())
                inventory = json.loads((root / "smoke/instrumentation-shards.json").read_text())
                self.assertEqual("targeted", inventory["discovery_scope"])
                self.assertEqual({CLASS: 1}, inventory["all_classes"])
                self.assertEqual(1 if shard == 0 else 0, selection["expected_tests"])
                self.assertEqual([CLASS] if shard == 0 else [], selection["selected_classes"])
                self.assertEqual("planned" if shard == 0 else "filtered-empty-shard", selection["status"])

    def test_ambiguity_in_the_requested_file_still_fails_closed(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self.fixture(root, LEGACY + "class OtherTest : TestCase() {}\n")
            result = self.select(root)
            self.assertNotEqual(0, result.returncode)
            self.assertIn("Ambiguous instrumentation test declaration", result.stderr)

    def test_missing_requested_file_does_not_report_success(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self.fixture(root)
            (root / SOURCE).unlink()
            result = self.select(root)
            self.assertNotEqual(0, result.returncode)
            self.assertFalse((root / "smoke/selection.json").exists())

    def test_other_filtered_scopes_preserve_full_inventory_validation(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self.fixture(root)
            for classes in ("app.daiyu.android.voice.UnknownTest", CLASS + ",app.daiyu.android.voice.UnknownTest"):
                result = self.select(root, classes=classes)
                self.assertNotEqual(0, result.returncode)
                self.assertIn("Ambiguous instrumentation test declaration", result.stderr)

    def test_unknown_class_remains_rejected_with_an_otherwise_valid_inventory(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self.fixture(root)
            (root / SOURCE.parent / "UnrelatedTest.kt").unlink()
            result = self.select(root, classes="app.daiyu.android.voice.UnknownTest", count=1)
            self.assertNotEqual(0, result.returncode)
            self.assertIn("Unknown instrumentation test class", result.stderr)

    def menu_fixture(self, root):
        from test_record_tool_tests_scope import recorder
        self.fixture(root)
        for name in recorder.MENU_PLATFORM_CLASSES:
            path = root / "app/src/androidTest/kotlin" / (name.replace(".", "/") + ".kt")
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text("package app.daiyu.android\nclass " + name.rsplit(".", 1)[1]
                            + " : TestCase() {\n fun testOne() {}\n}\n")
        return ",".join(recorder.MENU_PLATFORM_CLASSES)

    def test_exact_menu_scope_ignores_unrelated_multi_class_files_and_covers_every_requested_class(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            classes = self.menu_fixture(root)
            selected = []
            for shard in range(4):
                result = self.select(root, shard, classes=classes)
                self.assertEqual(0, result.returncode, result.stderr)
                selection = json.loads((root / "smoke/selection.json").read_text())
                inventory = json.loads((root / "smoke/instrumentation-shards.json").read_text())
                self.assertEqual("targeted", inventory["discovery_scope"])
                self.assertEqual(set(classes.split(",")), set(inventory["all_classes"]))
                selected.extend(selection["selected_classes"])
            self.assertCountEqual(classes.split(","), selected)

    def test_unapproved_menu_filters_keep_full_inventory_checks(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            classes = self.menu_fixture(root)
            for filtered in (classes.rsplit(",", 1)[0], classes + ",app.daiyu.android.UnknownTest",
                             classes + "," + classes.split(",")[0]):
                result = self.select(root, classes=filtered)
                self.assertNotEqual(0, result.returncode)
                self.assertIn("Ambiguous instrumentation test declaration", result.stderr)

    def test_menu_scope_rejects_ambiguous_and_missing_requested_sources(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            classes = self.menu_fixture(root)
            path = root / "app/src/androidTest/kotlin/app/daiyu/android/BackdropDrawIsolationTest.kt"
            with path.open("a") as output:
                output.write("class OtherTest : TestCase() {}\n")
            result = self.select(root, classes=classes)
            self.assertNotEqual(0, result.returncode)
            self.assertIn("Ambiguous instrumentation test declaration", result.stderr)
            path.unlink()
            result = self.select(root, classes=classes)
            self.assertNotEqual(0, result.returncode)
            self.assertIn("Unknown instrumentation test class", result.stderr)

    def test_timeline_divider_uses_just_the_frozen_class_and_requires_one_shard(self):
        name = "app.daiyu.android.ui.screens.chat.conversation.ChatTimelineDividerTest"
        path = Path("app/src/androidTest/kotlin") / (name.replace(".", "/") + ".kt")
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self.fixture(root)
            (root / path).parent.mkdir(parents=True)
            source = (ROOT / path).read_text()
            self.assertIn("fun testFirstReconnectFrameKeepsInterleavedProseAndBothWorkflowCards()", source)
            (root / path).write_text(source)
            result = self.select(root, classes=name, count=1)
            self.assertEqual(0, result.returncode, result.stderr)
            selection = json.loads((root / "smoke/selection.json").read_text())
            inventory = json.loads((root / "smoke/instrumentation-shards.json").read_text())
            self.assertEqual("targeted", inventory["discovery_scope"])
            self.assertEqual([name], selection["selected_classes"])
            self.assertEqual(source.count("    fun test"), selection["expected_tests"])
            self.assertNotEqual(0, self.select(root, classes=name, count=2).returncode)
            (root / path).unlink()
            self.assertNotEqual(0, self.select(root, classes=name, count=1).returncode)

    def test_singleton_tool_operation_card_scope_uses_targeted_discovery(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self.fixture(root)
            name = "app.daiyu.android.ui.screens.chat.conversation.ToolOperationCardTest"
            path = root / "app/src/androidTest/kotlin" / (name.replace(".", "/") + ".kt")
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(
                "package app.daiyu.android.ui.screens.chat.conversation\n"
                "class ToolOperationCardTest : TestCase() {\n fun testOne() {}\n}\n")
            result = self.select(root, classes=name, count=1)
            self.assertEqual(0, result.returncode, result.stderr)
            selection = json.loads((root / "smoke/selection.json").read_text())
            inventory = json.loads((root / "smoke/instrumentation-shards.json").read_text())
            self.assertEqual("targeted", inventory["discovery_scope"])
            self.assertEqual({name: 1}, inventory["all_classes"])
            self.assertEqual([name], selection["selected_classes"])
            self.assertEqual(1, selection["expected_tests"])

    def test_full_inventory_and_legacy_class_remain_unchanged(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self.fixture(root)
            (root / SOURCE.parent / "UnrelatedTest.kt").unlink()
            result = self.select(root, classes="", mode="build", count=1)
            self.assertEqual(0, result.returncode, result.stderr)
            inventory = json.loads((root / "smoke/instrumentation-shards.json").read_text())
            self.assertEqual("full", inventory["discovery_scope"])
            self.assertEqual({CLASS: 1}, inventory["all_classes"])


    def test_junit4_only_class_is_in_unfiltered_full_four_shard_discovery(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self.fixture(root)
            (root / SOURCE.parent / "UnrelatedTest.kt").unlink()
            annotated = root / SOURCE.parent / "AnnotatedTest.kt"
            annotated.write_text("package app.daiyu.android.voice\nclass AnnotatedTest {\n"
                                 " @Test fun firstCase() {}\n @Test fun secondCase() {}\n}\n")
            for name in ("ExtraOneTest", "ExtraTwoTest"):
                (root / SOURCE.parent / (name + ".kt")).write_text(
                    "package app.daiyu.android.voice\nclass " + name + " : TestCase() {\n fun testOne() {}\n}\n")
            expected = {CLASS: 1, "app.daiyu.android.voice.AnnotatedTest": 2,
                        "app.daiyu.android.voice.ExtraOneTest": 1, "app.daiyu.android.voice.ExtraTwoTest": 1}
            selected = []
            for shard in range(4):
                result = self.select(root, shard=shard, classes="", mode="release")
                self.assertEqual(result.returncode, 0, result.stderr)
                inventory = json.loads((root / "smoke/instrumentation-shards.json").read_text())
                selection = json.loads((root / "smoke/selection.json").read_text())
                self.assertEqual(inventory["all_classes"], expected)
                self.assertEqual(inventory["total_tests"], 5)
                self.assertEqual(inventory["discovery_scope"], "full")
                self.assertEqual(selection["scope"], "full")
                self.assertEqual(selection["requested_classes"], [])
                selected.extend(selection["selected_classes"])
            self.assertCountEqual(selected, expected)
            self.assertEqual(len(set(selected)), len(selected))
            with annotated.open("a") as output:
                output.write("class AmbiguousTest {}\n")
            result = self.select(root, classes="", mode="release")
            self.assertNotEqual(result.returncode, 0)
            self.assertIn("Ambiguous instrumentation test declaration", result.stderr)
