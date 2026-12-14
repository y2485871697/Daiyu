"""Message deletion and regeneration use scoped, themed confirmation actions."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
APP = ROOT / "app/src/main/kotlin/app/daiyu/android"


class MessageConfirmationContractTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.main = (APP / "MainActivity.kt").read_text()

    def callback(self, start, end):
        return self.main.split(start, 1)[1].split(end, 1)[0]

    def test_delete_and_regenerate_use_distinct_confirmations(self):
        deletion = self.callback("onDeleteTurn = delete@{ id ->", "}, onRetryStep =")
        self.assertIn('ConfirmPrompt("删除这条消息及后面的内容？", "", "删除",', deletion)
        self.assertEqual(1, deletion.count('messageCallbacks.onDeleteTurn(firstSourceKey)'))
        self.assertLess(deletion.index('action = {'), deletion.index('messageDelete(DeleteStep.CONFIRM_DISPATCH)'))
        self.assertLess(deletion.index('messageDelete(DeleteStep.CONFIRM_DISPATCH)'), deletion.index('messageCallbacks.onDeleteTurn(firstSourceKey)'))
        self.assertIn('messageDeletion = true', deletion)
        self.assertEqual(1, self.main.count('messageDeletion = true'))
        self.assertIn('showCloseButton = false, deletionAppearance = true', deletion)
        self.assertIn('val firstSourceKey = chatState.turns.firstOrNull { it.matchesKey(id) }?.listKey ?: id', deletion)
        caller = self.callback("onRegenerate = regenerate@{ id ->", "}, onSpeak =")
        self.assertIn('messageCallbacks.onConfirmRegenerate(firstSourceKey)', caller)
        self.assertIn('publishChat(rowsChanged = false)', caller)
        self.assertIn('ConfirmPrompt("重新生成将删除后续所有消息", "", "确认",', caller)
        self.assertIn('showCloseButton = false, regenerationAppearance = true', caller)
        self.assertIn('actionSnapshot !== messageActionSnapshot', caller)
        self.assertEqual(1, caller.count('messageCallbacks.onConfirmRegenerate('))
        self.assertLess(caller.index('action = confirm@{'), caller.index('messageCallbacks.onConfirmRegenerate('))
        self.assertNotIn('messageCallbacks.onRegenerate(', caller)
        for guard in ('!messageActionOwnerCurrent()', 'actionSnapshot !== messageActionSnapshot',
                      'messageActionKey?.data != controller.dataRevision'):
            self.assertLess(caller.index('action = confirm@{'), caller.rindex(guard))
            self.assertLess(caller.rindex(guard), caller.index('messageCallbacks.onConfirmRegenerate('))
        card = (APP / 'ui/components/DaiyuDeleteConfirmDialog.kt').read_text()
        self.assertIn('if (regenerate) DaiyuIcons.Regenerate else DaiyuIcons.Delete', card)
        self.assertIn('contentDescription = null, tint = red', card)
        self.assertIn('actions.onPrimary, actions.primary', card)
        self.assertIn('maxLines = 1', card)
        bar = (APP / 'ui/screens/chat/conversation/MessageActionBar.kt').read_text()
        self.assertIn('actions.regenerationTargetKeys?.contains(id) != false', bar)
        self.assertIn('onClick = { actions.onRegenerate(id) }, enabled = canRegenerate', bar)

    def test_regeneration_preparation_is_silent_without_hiding_other_status(self):
        status = self.main.split("progressText = when {", 1)[1].split("composer = ComposerUi(", 1)[0]
        self.assertNotIn("正在准备重新生成", self.main)
        self.assertNotIn("regeneration", status)
        self.assertNotIn("imageHost.sending ->", status)
        for token in ("controller.dataBusy -> controller.dataStatus", 'checkingMessageEdit -> "正在核对消息；未保存编辑已保留"'):
            self.assertIn(token, status)
        self.assertIn("else -> null", status)
        activity = (ROOT / "app/src/androidTest/kotlin/app/daiyu/android/ChatSubmissionActivityTest.kt").read_text()
        self.assertIn("mainThread { assertNull(state().progressText) }", activity)
        self.assertIn('ui.onNodeWithText("正在准备重新生成…").assertDoesNotExist()', activity)
        self.assertIn('ui.onNodeWithTag("chat-status").assertDoesNotExist()', activity)
        for token in ("testRegenerationKeepsDurableCutOnRejectedSend",
                      "testAcceptedRegenerationReplacesPreviewOnlyAfterExactNewReplyIsPublished",
                      "assertEquals(original.dropLast(1), fixture.database.messages(conversation.id))",
                      "assertEquals(1, fixture.opens.get())"):
            self.assertIn(token, activity)

    def test_regeneration_device_scope_runs_only_related_contracts(self):
        import importlib.util
        spec = importlib.util.spec_from_file_location("regeneration_hint_recorder", ROOT / "scripts/acceptance/record_tool_tests.py")
        recorder = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(recorder)
        target = "app.daiyu.android.ChatSubmissionActivityTest"
        command, scope = recorder.command_for("python3", dict(SMOKE_MODE="smoke", SMOKE_TEST_CLASSES=target))
        self.assertEqual("regeneration-preparation-targeted", scope)
        self.assertEqual(["python3", "-B", "-m", "unittest", "test_chat_submission_preview_contract",
                          "test_message_confirmation_contract", "-v"], command)
        for mode, classes in (("compile", target), ("release", target), ("daily", target),
                              ("candidate", target), ("smoke", target + "," + target),
                              ("smoke", target + ",app.daiyu.android.OtherTest")):
            self.assertEqual("full", recorder.command_for("python3", dict(SMOKE_MODE=mode, SMOKE_TEST_CLASSES=classes))[1])

    def test_four_affected_android_classes_select_the_confirmation_contracts_only_as_a_set(self):
        import importlib.util
        spec = importlib.util.spec_from_file_location("regeneration_confirm_recorder", ROOT / "scripts/acceptance/record_tool_tests.py")
        recorder = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(recorder)
        classes = ['app.daiyu.android.' + name for name in ('MessageConfirmationActivityTest', 'MessageActionsActivityTest',
                   'MessageActionScrollActivityTest', 'ChatSubmissionActivityTest')]
        def select(names, mode="smoke"):
            return recorder.command_for("python3", dict(SMOKE_MODE=mode, SMOKE_TEST_CLASSES=",".join(names)))
        command, scope = select(classes)
        self.assertEqual("regeneration-confirm-targeted", scope)
        for module in ("test_message_confirmation_contract", "test_delete_confirm_dialog_contract",
                       "test_conversation_delete_close_contract", "test_message_action_scroll_contract",
                       "test_chat_submission_preview_contract"):
            self.assertIn(module, command)
        for names in (classes[:-1], classes + classes[:1], classes + ["app.daiyu.android.OtherTest"]):
            self.assertEqual("full", select(names)[1])
        self.assertEqual("full", select(classes, "release")[1])

    def test_prompt_options_are_explicit_and_keep_existing_defaults(self):
        prompt = self.main.split("private class ConfirmPrompt(", 1)[1].split("private var prompt", 1)[0]
        self.assertIn("val destructive: Boolean = false", prompt)
        self.assertIn("val showCloseButton: Boolean = true", prompt)
        self.assertIn("val secondaryCancel: Boolean = false", prompt)
        rendering = self.main.split("is ConfirmPrompt ->", 1)[1].split("private fun dismissPrompt", 1)[0]
        for token in ('preview = retainedPage == "chat"', "showCloseButton = current.showCloseButton",
                      "secondaryCancel = current.secondaryCancel", "confirmPrompt(current)",
                      "if (valid()) dismissPrompt(current)"):
            self.assertIn(token, rendering)
        confirmation = self.main.split("private fun confirmPrompt(", 1)[1].split("private fun openSettingsFromPage", 1)[0]
        self.assertIn("activityUsable() && prompt === expected", confirmation)
        self.assertIn("prompt = null; expected.action()", confirmation)

    def test_preview_uses_the_same_action_roles_as_the_theme_preview(self):
        dialog = (APP / "ui/components/DaiyuDialogs.kt").read_text().split("internal fun DaiyuConfirmDialog(", 1)[1].split("internal val RetainedChoiceSelect", 1)[0]
        self.assertIn("secondaryCancel: Boolean = false", dialog)
        self.assertIn('testTag("dialog-cancel"), secondary = secondaryCancel', dialog)
        self.assertIn("primary = !destructive, danger = destructive", dialog)
        self.assertNotIn("actionRow = true", dialog)
        button = (APP / "ui/screens/assistants/AssistantPreviewComponents.kt").read_text()
        for token in ("val secondaryContainer = actions.secondaryContainer", "val onSecondary = actions.onSecondary",
                      "val primary = actions.primary", "val onPrimary = actions.onPrimary",
                      "primary -> colors.primary", "secondary -> colors.secondaryContainer",
                      "secondary -> colors.onSecondary"):
            self.assertIn(token, button)

    def test_android_regression_exercises_actual_routes_and_theme_pixels(self):
        test = (ROOT / "app/src/androidTest/kotlin/app/daiyu/android/MessageConfirmationActivityTest.kt").read_text()
        for token in ("retainedControls(activity).onDeleteTurn", 'node(button).assertIsEnabled().performClick()',
                      '"cancel", "back", "outside"', "KEYCODE_BACK", "exportBackup()",
                      'assertCountEquals(1)', 'assertCountEquals(0)', '"确定"',
                      "cancel.width, confirm.width", "captureScreenNode", "actions.secondaryContainer",
                      "actions.onSecondary", "actions.primary", "actions.onPrimary", "fixture.opens.get()",
                      "testDeleteConfirmKeepsEarlierMessagesAndCommitsOnce",
                      "testRegenerateCancelBackAndOutsideLeaveHistoryUnchanged",
                      "testRegenerateOnlyConfirmUsesPrimaryColorInBothThemes",
                      "testRegenerateButtonMakesOneRequestAndTruncatesLaterMessagesOnlyAfterConfirmation"):
            self.assertIn(token, test)


if __name__ == "__main__":
    unittest.main()
