"""Generating message actions use native disabled state and an independent stable-prefix branch."""
from pathlib import Path
import importlib.util
import unittest

ROOT = Path(__file__).resolve().parents[1]
SRC = ROOT / "app/src/main/kotlin/app/daiyu/android"

class MessageGenerationActionsContract(unittest.TestCase):
    def test_native_action_bar_and_long_press_menu_share_capability(self):
        bar = (SRC / "ui/screens/chat/conversation/MessageActionBar.kt").read_text()
        self.assertIn("messageActionsEnabled && actions.messageActionsEnabled", bar)
        for call in ("onEditUser", "onDeleteTurn"):
            self.assertIn("actions." + call + "(id) }, enabled = actionsEnabled", bar)
        self.assertIn("actions.onRegenerate(id) }, enabled = canRegenerate", bar)
        self.assertIn("if (actionsEnabled) 1f else .38f", bar)
        self.assertIn("branchEnabled && actions.messageBranchEnabled", bar)

    def test_quote_ignores_drawer_only_for_appearance(self):
        activity = (SRC / "MainActivity.kt").read_text()
        self.assertIn("messageQuoteEnabled = quoteAvailable(ignoreSidebar = true)", activity)
        availability = activity.split("fun quoteAvailable(", 1)[1].split("fun pickMenuReference", 1)[0]
        self.assertIn("if (ignoreSidebar && (sidebarVisible || historyDisplayPreview))", availability)
        self.assertIn("composerPageAvailable(ignoreSidebar = true) && composerProjectionCurrent(composer) && composerInputIdle()", availability)
        self.assertIn("else composer.enabled", availability)
        for condition in ("displayWindow == null", "inlineMessageEditor == null", "currentComposerSuccessor() == null",
                          "!videoSending", "!shizukuWritesBlocked", "dictationDraft == null"):
            self.assertIn(condition, availability)
        self.assertIn("val composerAvailable = pageAvailable && composerInputIdle() && currentComposerSuccessor() == null", activity)
        quote_action = activity.split("onQuote = quote@{", 1)[1].split("onBranch =", 1)[0]
        self.assertIn("if (!currentChat() || !quoteAvailable() || chatState.composer.text != draft) return@quote", quote_action)
        bar = (SRC / "ui/screens/chat/conversation/MessageActionBar.kt").read_text()
        quote = bar.split("val canQuote =", 1)[1].split('TooltipBox(text = "分支"', 1)[0]
        self.assertTrue(quote.lstrip().startswith('interactionEnabled && messageActionsEnabled && actions.messageQuoteEnabled'))
        self.assertIn("enabled = canQuote && acceptsHistoryInput", quote)
        self.assertIn("alpha = if (canQuote) 1f else .38f", quote)

    def test_drawer_preserves_regenerate_target_appearance_without_admitting_actions(self):
        activity = (SRC / "MainActivity.kt").read_text()
        rendered = activity.split("val renderedActionSnapshot =", 1)[1].split("val actionSnapshot =", 1)[0]
        self.assertNotIn("sidebarVisible", rendered)
        for check in ("chatRouteSelected", "messageActionKey?.data == controller.dataRevision",
                      "it.conversationId.value == renderedConversation", "messageActionKey?.matchesShown() == true"):
            self.assertIn(check, rendered)
        self.assertIn("val actionSnapshot = renderedActionSnapshot.takeUnless { sidebarVisible }", activity)
        self.assertIn("messageActionHost.bind(actionSnapshot, owner = renderedMessageOwner", activity)
        targets = activity.split("regenerationTargetKeys = if (historyDisplayPreview)", 1)[1].split("messageBranchEnabled =", 1)[0]
        self.assertEqual("null else renderedActionSnapshot?.regenerationTargetKeys ?: emptySet(),", targets.strip())
        store = (SRC / "storage/MessageActionStore.kt").read_text()
        projection = store.split("val regenerationTargetKeys: Set<String> = buildSet {", 1)[1].split("fun refreshedEditTarget", 1)[0]
        self.assertIn("target.role == Message.ASSISTANT_ROLE && target.branchPrefixSize == null", projection)
        self.assertIn("key !in renderedTargets && eligible(target)", projection)
        self.assertIn("for ((key, target) in renderedTargets) if (eligible(target)) add(key)", projection)
        click = activity.split("onRegenerate = regenerate@", 1)[1].split("action = confirm@", 1)[0]
        for check in ("!controller.messageMutationsAvailable(renderedMessageOwner)", "!messageActionOwnerCurrent()",
                      "actionSnapshot !== messageActionSnapshot", "actionSnapshot.renderedTargets[firstSourceKey] ?: actionSnapshot.targets[firstSourceKey]",
                      "target?.role != Message.ASSISTANT_ROLE || target.branchPrefixSize != null"):
            self.assertIn(check, click)
        self.assertNotIn("regenerationTargetKeys", click)
        bar = (SRC / "ui/screens/chat/conversation/MessageActionBar.kt").read_text()
        self.assertIn("val acceptsInput = interactionEnabled && !actions.messageActionsCovered", bar)
        self.assertIn("val regenerationAvailable = actionsEnabled && actions.regenerationTargetKeys?.contains(id) != false", bar)

    def test_switching_under_drawer_keeps_inert_display_buttons_undimmed(self):
        activity = (SRC / "MainActivity.kt").read_text()
        self.assertIn("val historyDisplayPreview = chatRouteSelected && displayWindow != null", activity)
        self.assertIn("regenerationTargetKeys = if (historyDisplayPreview) null else renderedActionSnapshot?.regenerationTargetKeys ?: emptySet()", activity)
        self.assertIn("messageSpeechEnabled = historyActionsReadyForAppearance && controller.ready", activity)
        self.assertIn("messageBranchEnabled = controller.messageBranchAvailable(behindCompressionDialog) && historyActionsReadyForAppearance", activity)
        self.assertIn("val historyActionsReadyForAppearance = displayWindow == null || historyDisplayPreview", activity)
        self.assertIn("(displayWindow == null || ignoreSidebar && historyDisplayPreview) && composerAvailable", activity)
        self.assertIn("messageActionsCovered = !chatRouteSelected || sidebarVisible", activity)
        speech = activity.split("onSpeak = speak@{", 1)[1].split("onQuote = quote@{", 1)[0]
        self.assertIn("if (displayWindow != null", speech)
        branch = activity.split("onBranch = branch@{", 1)[1].split("}, onEditUser =", 1)[0]
        self.assertIn("sidebarVisible || displayWindow != null) return@branch", branch)
        messages = (SRC / "ui/screens/chat/conversation/ChatMessageList.kt").read_text()
        self.assertIn("messageActionsEnabled = !actionRunning, branchEnabled = !actionRunning", messages)

    def test_drawer_close_retains_preview_until_history_and_regeneration_targets_arrive(self):
        activity = (SRC / "MainActivity.kt").read_text()
        chat = SRC / "ui/screens/chat/conversation"
        screen = (chat / "ChatScreen.kt").read_text()
        bar = (chat / "MessageActionBar.kt").read_text()
        self.assertIn("val historyDisplayPreview = chatRouteSelected && displayWindow != null", activity)
        self.assertIn("historyActionsReadOnly = historyDisplayPreview", activity)
        self.assertIn("private var checkingActionTargets by mutableStateOf(false)", activity)
        self.assertIn("checkingActionTargets = value != null", activity)
        self.assertIn("regenerationTargetsPending = checkingActionTargets && renderedActionSnapshot == null && messageActionLoading?.let", activity)
        self.assertIn("it.conversation == renderedMessageOwner && it.editor == renderedEditorGeneration && it.data == controller.dataRevision", activity)
        for field in ("historyActionsReadOnly", "regenerationTargetsPending"):
            self.assertIn(f"a.{field},", screen.split("return remember(a.messageActionsEnabled", 1)[1].split("{ ChatScreenActions(", 1)[0])
            self.assertIn(f"{field} = a.{field},", screen)
            self.assertIn(f"{field} = suppliedActions.{field},", screen)
        self.assertIn("val acceptsHistoryInput = acceptsInput && !actions.historyActionsReadOnly", bar)
        for capability in ("canSpeak", "canQuote", "canBranch", "regenerationAvailable"):
            self.assertIn(f"{capability} && acceptsHistoryInput", bar)
        self.assertIn("enabled = acceptsInput)", bar)  # Copy stays independent of the history read.
        self.assertIn("if (regenerationAvailable || actionsEnabled && actions.regenerationTargetsPending)", bar)
        self.assertIn("acceptsHistoryInput && !actions.regenerationTargetsPending", bar)

    def test_host_projects_real_admission_and_blocks_old_mutation_gestures(self):
        activity = (SRC / "MainActivity.kt").read_text()
        self.assertIn("messageActionsEnabled = controller.messageMutationsAvailable(renderedMessageOwner, behindCompressionDialog)", activity)
        self.assertIn("messageBranchEnabled = controller.messageBranchAvailable(behindCompressionDialog)", activity)
        self.assertIn("messageActionsCovered = !chatRouteSelected || sidebarVisible", activity)
        self.assertIn("controller.loadMessageBranchSnapshot(owner)", activity)
        delete = activity.split('onDeleteTurn = delete@{', 1)[1].split('}, onRetryStep =', 1)[0]
        gates = ['if (!messageActionOwnerCurrent())', 'return@delete',
                 'if (!controller.messageMutationsAvailable(renderedMessageOwner))', 'return@delete', 'prompt = ConfirmPrompt(']
        at = 0
        for gate in gates:
            at = delete.index(gate, at) + len(gate)
        regen = activity.split("onRegenerate = regenerate@{", 1)[1].split("}, onSpeak =", 1)[0]
        for token in ("messageCallbacks.onConfirmRegenerate(firstSourceKey)", "REGEN_TAP"):
            self.assertIn(token, regen)
        self.assertLess(regen.index("if (!controller.messageMutationsAvailable(renderedMessageOwner))"),
                        regen.index("messageCallbacks.onConfirmRegenerate(firstSourceKey)"))
        self.assertIn("return@regenerate", regen)
        bar = (SRC / "ui/screens/chat/conversation/MessageActionBar.kt").read_text()
        self.assertIn("val canRegenerate = regenerationAvailable && acceptsHistoryInput && !actions.regenerationTargetsPending", bar)
        self.assertIn("if (regenerationAvailable || actionsEnabled && actions.regenerationTargetsPending) 1f else .38f", bar)
        speech = activity.split("onSpeak = speak@{ id ->", 1)[1].split("onBranch = branch@", 1)[0]
        self.assertNotIn("messageMutationsAvailable(", speech)
        self.assertIn("speechHost.owner != renderedSpeechOwner", speech)
        host = (SRC / "ControllerMessageActions.kt").read_text()
        self.assertIn("action != MessageAction.BRANCH && !controller.messageMutationsAvailable(owner)", host)
        self.assertIn("REGEN_BUSY", host)

    def test_history_snapshot_and_mutation_gate_use_the_exact_conversation(self):
        controller = (SRC / "ChatController.kt").read_text()
        gate = controller.split("internal fun messageMutationsAvailable(", 1)[1].split("internal fun messageBranchAvailable", 1)[0]
        for token in ("activeFor(conversation) == null", "!hasLiveChildTasks(conversation)",
                      "messageBranchAvailable(behindCompressionDialog)"):
            self.assertIn(token, gate)
        self.assertNotIn("idleAvailable(", gate)
        snapshot = controller.split("internal fun loadMessageActionSnapshot(", 1)[1].split("internal fun loadMessageBranchSnapshot", 1)[0]
        self.assertIn("if (!messageMutationsAvailable(owner)) return false", snapshot)
        action = controller.split("internal fun messageAction(action:", 1)[1].split("internal fun skillManagement", 1)[0]
        self.assertIn("else if (!messageMutationsAvailable(target.conversationId)) return false", action)
        activity = (SRC / "MainActivity.kt").read_text()
        prepare = activity.split("private fun prepareMessageActionSnapshot()", 1)[1].split("\n    private fun ", 1)[0]
        self.assertIn("!controller.messageMutationsAvailable(owner)", prepare)
        self.assertNotIn("controller.active", prepare)

    def test_branch_distinguishes_missing_durable_target_from_snapshot_read_failure(self):
        activity = (SRC / "MainActivity.kt").read_text()
        branch = activity.split("onBranch = branch@{", 1)[1].split("}, onEditUser =", 1)[0]
        self.assertIn("if (exactTarget != null && controller.messageMutationsAvailable(renderedMessageOwner))", branch)
        self.assertIn("if (!branchOwnerCurrent()) return@loadMessageBranchSnapshot", branch)
        self.assertIn("if (snapshot == null)", branch)
        self.assertIn("if (target == null)", branch)
        self.assertIn("这条消息不在可分支的已保存历史中", branch)
        self.assertLess(branch.index("if (target == null)"), branch.index("messageActionHost.bind(snapshot"))
        self.assertIn("messageBranchAvailable(behindCompressionDialog) && historyActionsReadyForAppearance", activity)

    def test_live_branch_uses_an_independent_worker_and_lifetime_pin(self):
        controller = (SRC / "ChatController.kt").read_text()
        self.assertIn("private val messageBranchExecutor=Executors.newSingleThreadExecutor()", controller)
        snapshot = controller.split("internal fun loadMessageBranchSnapshot", 1)[1].split("internal data class RegenerationPreview", 1)[0]
        self.assertIn("messageBranchExecutor.execute", snapshot)
        self.assertIn("messageActionReaders++", snapshot)
        self.assertIn("messageActionReaders--", snapshot)
        action = controller.split("internal fun messageAction(action:", 1)[1].split("internal fun skillManagement", 1)[0]
        self.assertIn("val actionExecutor = if (stableBranch) messageBranchExecutor else executor", action)
        self.assertIn("if (stableBranch) messageActionReaders++", action)
        self.assertIn("if (stableBranch) messageActionReaders--", action)
        reader = controller.split("private fun readBranchGenerationOriginal", 1)[1].split("private val branchGenerationAssets", 1)[0]
        self.assertIn("retained.openOutputs", reader)
        self.assertIn(".use { it.readBackup(reference) }", reader)
        self.assertNotIn("generationOutputReaders", reader)

    def test_branch_capability_is_prefix_scoped_and_not_mutation_authority(self):
        store = (SRC / "storage/MessageActionStore.kt").read_text()
        self.assertIn("branchPrefixSize: Int? = null", store)
        self.assertIn("if (branchOnly && c.getString(1) == RunStatus.RUNNING.name) break", store)
        self.assertIn("projection.revision == target.revision", store)
        self.assertIn('require(target.branchPrefixSize == null)', store)
        branch = (SRC / "context/ProductionConversationBranch.kt").read_text()
        self.assertIn("if (!stablePrefixOnly) require(original.none", branch)
        self.assertIn("checkNotNull(selectPrefix).invoke(currentHistory) == snapshot.prefix", branch)
        self.assertIn("if (!stablePrefixOnly) check(archives(db)", branch)
        self.assertIn("else check(currentHistory == snapshot.history && currentMetadataRevision == snapshot.metadataRevision)", branch)
        self.assertIn("val selectedVideoInputs = snapshot.prefix.map { it.inlineVideoInputs() }", branch)
        self.assertIn("row.rebindVideoBlocks(inputs)", branch)
        static = (SRC / "backup/StaticGenerationBranch.kt").read_text()
        self.assertIn("capture.selectedCalls", static)
        self.assertIn("selectedGeneration(BackupGenerationCodec.export", static)

    def test_held_model_and_real_activity_regressions_are_wired(self):
        tests = ROOT / "app/src/androidTest/kotlin/app/daiyu/android"
        controller = (tests / "ControllerMessageActionsTest.kt").read_text()
        self.assertIn("fun testStableBranchCompletesWhileTheSourceModelIsStillHeld()", controller)
        self.assertIn("assertEquals(1L, release.count)", controller)
        self.assertIn("fun testHistoryActionsAndRegenerationPreviewsAreConversationScoped()", controller)
        self.assertIn("fun testBranchOnlyCapabilityCannotBeUsedForIdleHistoryMutation()", controller)
        activity = (tests / "MessageActionsActivityTest.kt").read_text()
        self.assertIn("fun testGeneratingActivityOnlyAllowsCopyAndActualBranchWithoutTheSnapshotDialog()", activity)
        self.assertIn("fun testIdleConversationCanRegenerateWhileAnotherConversationRuns()", activity)
        self.assertIn("clipboard.primaryClip", activity)
        self.assertIn("session.cancelled.count", activity)
        ui = (tests / "ui/screens/chat/conversation/MessageActionAvailabilityTest.kt").read_text()
        self.assertIn("assertIsNotEnabled().performTouchInput", ui)
        self.assertIn("enabled = true", ui)
        self.assertIn("testLongPressUserTextDoesNotOpenASecondMessageMenu", ui)

    def test_exact_five_class_smoke_scope_preserves_full_fallback(self):
        spec = importlib.util.spec_from_file_location("message_action_recorder", ROOT / "scripts/acceptance/record_tool_tests.py")
        recorder = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(recorder)
        classes = recorder.MESSAGE_ACTION_PLATFORM_CLASSES
        self.assertEqual(5, len(classes))
        self.assertIn("test_chat_submission_preview_contract", recorder.MESSAGE_ACTION_MODULES)
        for chosen in (classes, tuple(reversed(classes))):
            command, scope = recorder.command_for("python3", dict(SMOKE_MODE="smoke", SMOKE_TEST_CLASSES=",".join(chosen)))
            self.assertEqual("message-actions-targeted", scope)
            self.assertEqual(["python3", "-B", "-m", "unittest", *recorder.MESSAGE_ACTION_MODULES, "-v"], command)
        for chosen in (classes[:-1], (*classes, classes[0]), (*classes, "app.daiyu.android.OtherTest")):
            self.assertEqual("full", recorder.command_for("python3", dict(SMOKE_MODE="smoke", SMOKE_TEST_CLASSES=",".join(chosen)))[1])
        for mode in ("compile", "candidate", "daily", "release"):
            self.assertEqual("full", recorder.command_for("python3", dict(SMOKE_MODE=mode, SMOKE_TEST_CLASSES=",".join(classes)))[1])
        smoke = (ROOT / "scripts/smoke_boot.sh").read_text()
        self.assertIn("message_action_sources if message_action_only", smoke)

    def test_frozen_message_action_tools_execute_their_own_modules_and_keep_dual_sha(self):
        import io
        import json
        import os
        import tempfile
        from types import SimpleNamespace
        from unittest.mock import patch
        spec = importlib.util.spec_from_file_location("message_action_frozen_recorder", ROOT / "scripts/acceptance/record_tool_tests.py")
        recorder = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(recorder)
        with tempfile.TemporaryDirectory() as directory:
            tools = Path(directory).resolve() / "frozen-tools"
            evidence = Path(directory) / "evidence"
            source = tools / "scripts/acceptance/record_tool_tests.py"
            env = dict(GITHUB_SHA="b" * 40, EXPECTED_SHA="a" * 40,
                       GITHUB_RUN_ID="43", GITHUB_RUN_ATTEMPT="1", SMOKE_MODE="smoke",
                       SMOKE_TEST_CLASSES=",".join(recorder.MESSAGE_ACTION_PLATFORM_CLASSES))
            def child(command, stdout, stderr, env=None, cwd=None):
                self.assertEqual(tools, cwd)
                self.assertEqual(str(tools / "tests"), env["PYTHONPATH"].split(os.pathsep)[0])
                stdout.write(b"fixture failed as expected\n")
                return 7
            with patch.dict(os.environ, env, clear=True), patch.object(recorder, "__file__", str(source)), \
                    patch.object(recorder, "Path", side_effect=lambda value: evidence if value == "tool-evidence" else Path(value)), \
                    patch.object(recorder.subprocess, "check_output", return_value="a" * 40 + "\n"), \
                    patch.object(recorder.subprocess, "call", side_effect=child), \
                    patch.object(recorder.sys, "stdout", SimpleNamespace(buffer=io.BytesIO())):
                self.assertEqual(7, recorder.record("python3"))
            receipt = json.loads((evidence / "receipt.json").read_text())
            self.assertEqual("message-actions-targeted", receipt["scope"])
            self.assertEqual("a" * 40, receipt["identity"]["sha"])
            self.assertEqual("b" * 40, receipt["validation_tools_sha"])
            self.assertEqual(7, receipt["exit_code"])

if __name__ == "__main__":
    unittest.main()
