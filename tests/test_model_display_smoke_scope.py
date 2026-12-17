"""The single model-label regression must not expand into unrelated full contracts."""
import unittest
from test_record_tool_tests_scope import recorder


class ModelDisplaySmokeScopeTest(unittest.TestCase):
    def test_exact_class_selects_binding_alias_and_receipt_checks(self):
        args, scope = recorder.command_for("python3", dict(SMOKE_MODE="smoke",
            SMOKE_TEST_CLASSES="app.daiyu.android.ProviderConversationIndicatorActivityTest"))
        self.assertEqual("model-display-targeted", scope)
        self.assertEqual(["python3", "-B", "-m", "unittest", *recorder.MODEL_DISPLAY_MODULES, "-v"], args)
        self.assertIn("test_conversation_model_binding_contract", args)
        self.assertIn("test_provider_conversation_indicator_contract", args)
        self.assertIn("test_acceptance_tool_receipt", args)
        self.assertNotIn("discover", args)

    def test_partial_duplicate_or_extra_classes_and_non_smoke_modes_keep_full_fallback(self):
        target = recorder.MODEL_DISPLAY_PLATFORM_CLASS
        for value in ("", target + "Extra", target + "," + target, target + ",other.Test", " " + target, target + " "):
            self.assertEqual("full", recorder.command_for("python3", dict(SMOKE_MODE="smoke", SMOKE_TEST_CLASSES=value))[1])
        for mode in ("compile", "daily", "release", "candidate", "checks", ""):
            self.assertEqual("full", recorder.command_for("python3", dict(SMOKE_MODE=mode, SMOKE_TEST_CLASSES=target))[1])
