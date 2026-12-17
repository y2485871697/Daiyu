"""检查已打开文件的附件解析及生产入口连接。"""
from pathlib import Path
import unittest
import xml.etree.ElementTree as ET
ROOT = Path(__file__).resolve().parents[1]
A = "{http://schemas.android.com/apk/res/android}"
class OpenedFileAttachmentContract(unittest.TestCase):
    def test_open_with_stays_on_receiver_and_shares_use_paired_aliases(self):
        tree = ET.parse(ROOT / "app/src/main/AndroidManifest.xml")
        activity = next(a for a in tree.findall("application/activity") if a.get(A+"name") == ".attachments.OpenAttachmentActivity")
        filters = activity.findall("intent-filter")
        self.assertEqual(2, len(filters))
        view, untyped = filters
        self.assertEqual(["android.intent.action.VIEW"], [v.get(A+"name") for v in untyped.findall("action")])
        self.assertEqual("content", untyped.find("data").get(A+"scheme"))
        self.assertIsNone(untyped.find("data").get(A+"mimeType"))
        self.assertEqual(["android.intent.action.VIEW"], [v.get(A+"name") for v in view.findall("action")])
        self.assertEqual("content", view.find("data").get(A+"scheme"))
        self.assertEqual("*/*", view.find("data").get(A+"mimeType"))
        self.assertFalse(any(c.get(A+"name") == "android.intent.category.BROWSABLE" for c in activity.iter("category")))
        actions = {"android.intent.action.SEND", "android.intent.action.SEND_MULTIPLE"}
        self.assertFalse(any(a.get(A+"name") in actions for a in tree.findall("application/activity/intent-filter/action")))
        aliases = tree.findall("application/activity-alias")
        self.assertEqual(128, len(aliases))
        by_name = {a.get(A+"name"): a for a in aliases}
        shares = [a for a in aliases if a.get(A+"targetActivity") == "app.daiyu.android.attachments.OpenAttachmentActivity"]
        self.assertEqual(64, len(shares))
        self.assertEqual(1, sum(a.get(A+"enabled") == "true" for a in shares))
        for alias in shares:
            name = alias.get(A+"name")
            self.assertTrue(name.startswith("app.daiyu.android.icon.S_"))
            launcher = by_name[name.replace(".icon.S_", ".icon.L_")]
            for key in ("icon", "roundIcon", "enabled"):
                self.assertEqual(launcher.get(A+key), alias.get(A+key))
            filters = alias.findall("intent-filter")
            self.assertEqual(2, len(filters))
            self.assertEqual(actions, {f.find("action").get(A+"name") for f in filters})
            for f in filters:
                self.assertEqual(1, len(f.findall("action")))
                self.assertEqual(["android.intent.category.DEFAULT"], [c.get(A+"name") for c in f.findall("category")])
                self.assertEqual("*/*", f.find("data").get(A+"mimeType"))
                self.assertIsNone(f.find("data").get(A+"scheme"))
    def test_owned_provider_is_not_exported_or_grantable(self):
        tree = ET.parse(ROOT / "app/src/main/AndroidManifest.xml")
        provider = next(p for p in tree.findall("application/provider") if p.get(A+"name") == ".attachments.OpenedFileProvider")
        self.assertEqual("false", provider.get(A+"exported"))
        self.assertNotEqual("true", provider.get(A+"grantUriPermissions"))
    def test_no_launcher_alias_receives_documents(self):
        tree = ET.parse(ROOT / "app/src/main/AndroidManifest.xml")
        for alias in tree.findall("application/activity-alias"):
            self.assertFalse(any(v.get(A+"name") == "android.intent.action.VIEW" for v in alias.iter("action")))
    def test_main_consumes_after_ready_and_never_sends_from_handoff(self):
        main = (ROOT / "app/src/main/kotlin/app/daiyu/android/MainActivity.kt").read_text()
        body = main.split("private fun consumeOpenedAttachments()",1)[1].split("private fun currentAssistantLabel",1)[0]
        for token in ["generationResumed()", "controller.ready", "selectionReady", "batch.conversation != selected?.id?.value", "updateDraft(next)"]:
            self.assertIn(token, body)
        for token in ["controller.send", "sendImageDraft(", "importUserBackup"]: self.assertNotIn(token, body)
        self.assertGreaterEqual(main.count("consumeOpenedAttachments()"),5)
    def test_external_files_are_resolved_without_copy_or_faked_grants(self):
        receiver = (ROOT / "app/src/main/kotlin/app/daiyu/android/attachments/OpenAttachmentActivity.kt").read_text()
        self.assertIn("store.import(", receiver)
        store = (ROOT / "app/src/main/kotlin/app/daiyu/android/attachments/OpenedFileStore.kt").read_text()
        self.assertIn("TerminalReference.resolve(", store)
        self.assertNotIn(".mkdir", store)
        self.assertNotIn(".outputStream(", store)
        self.assertIn("linkedSetOf<Uri>()", receiver)
        self.assertNotIn("takePersistableUriPermission", receiver)
        self.assertNotIn("FLAG_GRANT_WRITE_URI_PERMISSION",receiver)
        restored = receiver.split("if (state != null)", 1)[1].split("EntryPhase.RECEIVER_STARTED", 1)[0]
        self.assertIn("finish(); return", restored)
    def test_file_tools_preserve_external_grant_check_and_only_allow_exact_owned_document(self):
        source = (ROOT / "app/src/main/kotlin/app/daiyu/android/platform/AndroidPlatformReads.kt").read_text()
        self.assertIn("!OpenedFileStore(app).owns(uri) &&",source)
        self.assertIn("app.checkUriPermission(uri",source)
        self.assertIn("uri_read_grant_required",source)
if __name__ == "__main__": unittest.main()
