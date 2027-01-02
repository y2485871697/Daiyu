#!/usr/bin/env bash
set -euo pipefail
SCRIPT_DIR=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
# Keep stage receipts out of the unmodified instrumentation stdout/stderr.
exec 3>&2
# The pre-launch wrapper bounds action probes; smoke stages set their own budgets.
instrumentation_budget=7200
instrumentation_mode=${SMOKE_MODE:-}
if test "$instrumentation_mode" = smoke && test "${SMOKE_SOURCE_VARIANT:-}" = candidate; then
  instrumentation_mode=candidate
fi
case "$instrumentation_mode" in
  # The 697-method candidate was still advancing when the 25-minute cap expired.
  candidate) instrumentation_budget=3000 ;;
  # Full release shards ran out of the old budget while still advancing.
  release) instrumentation_budget=9600 ;;
esac
export ADB_COMMAND_TIMEOUT=$((instrumentation_budget + 60))
export SMOKE_SCRIPT_DIR="$SCRIPT_DIR"
adb_stage() {
  local phase=$1 limit=$2 code=0
  shift 2
  printf '%s begin phase=%s budget=%ss\n' "$(date -u +%FT%TZ)" "$phase" "$limit" | tee -a smoke/stages.txt >&3
  if test "$phase" = instrumentation; then
    ADB_OUTER_TIMEOUT=1 python3 "$SCRIPT_DIR/acceptance/instrumentation_progress.py" \
      --directory smoke/instrumentation-progress --expected-tests "$expected" --stall-seconds 600 \
      -- timeout --foreground --kill-after=5 "$limit" adb "$@" 2>&3 || code=$?
  else
    ADB_OUTER_TIMEOUT=1 timeout --kill-after=5 "$limit" adb "$@" || code=$?
  fi
  printf '%s end phase=%s exit=%s\n' "$(date -u +%FT%TZ)" "$phase" "$code" | tee -a smoke/stages.txt >&3
  return "$code"
}
check_preinstall_crashes() {
  local phase=$1 log=$2 rc=0
  local matches="smoke/preinstall-crash-${phase}.txt"
  grep -E 'FATAL EXCEPTION|Fatal signal [0-9]+|GL errors!' "$log" > "$matches" || rc=$?
  if test "$rc" = 1; then
    rm -f "$matches"
    return 0
  fi
  if test "$rc" != 0; then return "$rc"; fi
  printf '%s startup crash phase=%s; see %s and %s\n' "$(date -u +%FT%TZ)" "$phase" "$log" "$matches" | tee -a smoke/stages.txt >&3
  cat "$matches" >&3
  # Android's native crash details may not reach logcat if crash_dump loses the PID.
  if grep -q 'Fatal signal [0-9]' "$matches"; then
    adb_stage preinstall-system-tombstone 15 shell dumpsys dropbox --print SYSTEM_TOMBSTONE > smoke/preinstall-system-tombstone.txt 2>&1 || true
  fi
  return 1
}
APK=$(find delivery -maxdepth 1 -name '*.apk' -print -quit)
test -n "$APK"
mkdir -p smoke
rm -f smoke/stages.txt smoke/readiness-command.txt smoke/platform-tests.txt smoke/instrumentation-result.json smoke/selection.json smoke/instrumentation-shards.json smoke/instrumentation-targets.txt smoke/shard-plan.json smoke/webview.txt smoke/webview-package.txt smoke/logcat-before.txt smoke/properties-before.txt smoke/hwui-renderer.txt smoke/logcat-first-boot.txt smoke/ime-default-restored.txt smoke/readiness.txt smoke/ime-enabled-before.txt smoke/ime-enabled-selected.txt smoke/ime-enabled-after.txt smoke/ime-fixture-{path,enable,set,selected,package,after}.txt smoke/rcs-fixture-{emulator,before,stop,stopped,disable,disabled}.txt smoke/video-fixture-{before,disable,disabled}.txt smoke/gmail-fixture-{query,before,jobs-stop,jobs-drained,stop,stop-drained,jobs,stopped,disable,disabled}.txt smoke/logcat-pre-reboot.txt smoke/launcher-fixture.txt smoke/framework-serial.txt smoke/framework-reconnect.txt
rm -f smoke/preinstall-crash-{first-boot,pre-reboot,restored}.txt smoke/preinstall-system-tombstone.txt
rm -rf smoke/settings-ui smoke/visual-diagnostics smoke/instrumentation-progress
# Explicitly name every source test class: legacy default discovery scans all dependency DEX.
target_spec=$(python3 - <<'PYCOUNT'
from pathlib import Path
import re, os, json, hashlib
import sys
sys.path.insert(0, str(Path(os.environ["SMOKE_SCRIPT_DIR"]) / "acceptance"))
from smoke_method import diagnostic_selection
diagnostic = diagnostic_selection(Path("."), os.environ)
raw_filter = os.environ.get("SMOKE_TEST_CLASSES", "")
mode = os.environ.get("SMOKE_MODE", "")
if mode == "smoke" and os.environ.get("SMOKE_SOURCE_VARIANT") == "candidate":
    mode = "candidate"
if mode == "daily":
    import sys
    sys.path.insert(0, os.environ["SMOKE_SCRIPT_DIR"])
    from daily_release import make_plan, verify
    plan = make_plan(Path("."), os.environ)
    verify(Path("delivery"), plan, os.environ)
    raw_filter = ",".join(plan["classes"])
    Path("smoke/daily-plan.json").write_text(json.dumps(plan, sort_keys=True) + "\n")
if mode == "candidate" and not raw_filter:
    raise ValueError("Candidate mode requires explicit test classes")
if raw_filter and mode not in ("smoke", "candidate", "daily"):
    raise ValueError("Class filtering is only allowed in smoke or candidate mode")
requested = set(raw_filter.split(",")) if raw_filter else None
if requested is not None and any(not re.fullmatch(
        r"app\.daiyu\.android\.(?:[A-Za-z_][A-Za-z_0-9]*\.)*[A-Za-z_][A-Za-z_0-9]*", name)
        for name in requested):
    raise ValueError("Expected comma-separated complete instrumentation class names")
history_index_target = "app.daiyu.android.storage.HistoryIndexTimingTest"
history_index_suite = {history_index_target, "app.daiyu.android.ConversationPaneSwitchActivityTest",
                       "app.daiyu.android.ui.screens.chat.conversation.ChatInitialPositionTest"}
history_index_only = mode == "smoke" and (raw_filter == history_index_target or
    sorted(raw_filter.split(",")) == sorted(history_index_suite))
history_index_sources = {Path("app/src/androidTest/kotlin") / (name.replace(".", "/") + ".kt")
                         for name in (requested or ())} if history_index_only else set()
message_action_target = set(('app.daiyu.android.ControllerMessageActionsTest', 'app.daiyu.android.MessageActionsActivityTest', 'app.daiyu.android.MessageConfirmationActivityTest', 'app.daiyu.android.ui.screens.chat.conversation.MessageActionBarLayoutTest', 'app.daiyu.android.ui.screens.chat.conversation.MessageActionAvailabilityTest'))
message_action_only = mode == "smoke" and sorted(raw_filter.split(",")) == sorted(message_action_target)
message_action_sources = {Path("app/src/androidTest/kotlin") / (name.replace(".", "/") + ".kt")
                          for name in message_action_target}
generation_port_target = (
    'app.daiyu.android.GenerationInputImportTest',
    'app.daiyu.android.storage.SQLiteGenerationAttemptStoreTest',
    'app.daiyu.android.storage.SQLiteGenerationOutputStoreTest',
    'app.daiyu.android.integration.tools.RunGenerationToolsDeviceTest',
    'app.daiyu.android.ControllerGenerationResourcesTest',
    'app.daiyu.android.ControllerGenerationIntegrationTest',
    'app.daiyu.android.storage.GenerationProtocolMigrationTest',
)
generation_port_only = mode == "smoke" and sorted(raw_filter.split(",")) == sorted(generation_port_target)
generation_port_sources = {Path("app/src/androidTest/kotlin") / (name.replace(".", "/") + ".kt")
                           for name in generation_port_target}
subagent_preset_target = {
    "app.daiyu.android.SubAgentPresetActionsSheetTest",
    "app.daiyu.android.SubAgentPresetDetailPresentationTest",
}
subagent_preset_only = mode == "smoke" and sorted(raw_filter.split(",")) == sorted(subagent_preset_target)
subagent_preset_sources = {Path("app/src/androidTest/kotlin") / (name.replace(".", "/") + ".kt")
                          for name in subagent_preset_target}
delete_confirm_target = {
    'app.daiyu.android.DeleteConfirmDialogActivityTest',
    'app.daiyu.android.FolderDeleteConfirmationActivityTest',
    'app.daiyu.android.VoiceLocalRemovalSheetActivityTest',
    'app.daiyu.android.ConversationBatchDeleteActivityTest',
    'app.daiyu.android.WorkspaceEntryActionsActivityTest',
    'app.daiyu.android.DeletionButtonAppearanceTest',
    'app.daiyu.android.ConversationPaneManagementActivityTest',
    'app.daiyu.android.SharedSheetSpacingActivityTest',
    'app.daiyu.android.MessageConfirmationActivityTest',
    'app.daiyu.android.ProviderDirectorySelectionActivityTest',
    'app.daiyu.android.AssistantPickerVisualTest',
}
delete_confirm_only = mode == "smoke" and sorted(raw_filter.split(",")) == sorted(delete_confirm_target)
delete_confirm_sources = {Path("app/src/androidTest/kotlin") / (name.replace(".", "/") + ".kt")
                          for name in delete_confirm_target}
batch_delete_target = {
    "app.daiyu.android.ConversationBatchDeleteActivityTest",
    "app.daiyu.android.SharedSheetSpacingActivityTest",
}
batch_delete_only = mode == "smoke" and sorted(raw_filter.split(",")) == sorted(batch_delete_target)
batch_delete_sources = {Path("app/src/androidTest/kotlin") / (name.replace(".", "/") + ".kt")
                        for name in batch_delete_target}
platform_only = mode == "smoke" and raw_filter == "app.daiyu.android.PlatformTest"
platform_source = Path("app/src/androidTest/kotlin/app/daiyu/android/PlatformTest.kt")
speech_target = {"app.daiyu.android.voice.SpeechAudioFileAndroidTest"}
speech_only = mode == "smoke" and requested == speech_target
gui_parser_target = "app.daiyu.android.gui.GuiVisualWindowParserAndroidTest"
gui_parser_only = mode == "smoke" and raw_filter == gui_parser_target
gui_parser_source = Path("app/src/androidTest/kotlin/app/daiyu/android/gui/GuiVisualWindowParserAndroidTest.kt")
sqlite_text_only = mode == "smoke" and raw_filter == "app.daiyu.android.storage.SQLiteTextReadDatabaseTest"
sqlite_text_source = Path("app/src/androidTest/kotlin/app/daiyu/android/storage/SQLiteTextReadDatabaseTest.kt")
screen_history_only = mode == "smoke" and raw_filter == "app.daiyu.android.storage.ScreenProtocolHistoryAndroidTest"
screen_history_source = Path("app/src/androidTest/kotlin/app/daiyu/android/storage/ScreenProtocolHistoryAndroidTest.kt")
rootless_content_only = mode == "smoke" and raw_filter == "app.daiyu.android.gui.GuiRootlessContentAndroidTest"
rootless_content_source = Path("app/src/androidTest/kotlin/app/daiyu/android/gui/GuiRootlessContentAndroidTest.kt")
menu_target = {"app.daiyu.android." + name for name in (
    "BackdropDrawIsolationTest", "ChatGlassMenuSurfaceTest", "ChatGlassBackdropActivityTest",
    "ChatMenuPlacementActivityTest", "ConversationPaneVisualTest", "PreviewDialogStatusBarActivityTest",
)}
menu_navigation_target = {"app.daiyu.android." + name for name in (
    "ChatMenuEntryActivityTest", "ModalRouteBackgroundActivityTest", "ChatChromeActivityTest",
    "ConversationPaneVisualTest",
)}
menu_only = mode == "smoke" and sorted(raw_filter.split(",")) in (
    sorted(menu_target), sorted(menu_navigation_target))
menu_sources = {Path("app/src/androidTest/kotlin") / (name.replace(".", "/") + ".kt")
                for name in (requested if menu_only else menu_target)}
speech_source = Path("app/src/androidTest/kotlin/app/daiyu/android/voice/SpeechAudioFileAndroidTest.kt")
page_back_target = {
    'app.daiyu.android.ui.navigation.PageBackGesturesActivityTest',
    'app.daiyu.android.ui.navigation.PageBackStackActivityTest',
    'app.daiyu.android.ui.navigation.PageEnterActivityTest',
    'app.daiyu.android.ui.navigation.PageRetainedContentActivityTest',
    'app.daiyu.android.ui.screens.chat.conversation.ChatMessageListMeasurePhaseTest',
}
page_back_scopes = (sorted(page_back_target),
                    sorted(page_back_target | {'app.daiyu.android.MessageActionsActivityTest'}))
page_back_only = mode in ('smoke', 'candidate') and sorted(raw_filter.split(',')) in page_back_scopes
page_back_sources = {Path('app/src/androidTest/kotlin') / (name.replace('.', '/') + '.kt')
                     for name in (requested if page_back_only else page_back_target)}
task_scroll_target = {
    'app.daiyu.android.ui.screens.chat.conversation.ChatStreamingFollowTest',
    'app.daiyu.android.ui.screens.chat.conversation.ChatResumeScrollTest',
    'app.daiyu.android.ui.screens.chat.conversation.ChatStreamingOcclusionTest',
    'app.daiyu.android.ui.screens.chat.conversation.ChatMessageSpacingTest',
    'app.daiyu.android.ui.screens.chat.conversation.ReasoningWorkflowTest',
    'app.daiyu.android.ui.screens.chat.conversation.ReportedReasoningTypingTest',
    'app.daiyu.android.ui.screens.chat.conversation.MarkdownRevealTraversalTest',
    'app.daiyu.android.ui.screens.chat.conversation.ChatMessageListMeasurePhaseTest',
}
task_scroll_native_layout_target = task_scroll_target | {
    'app.daiyu.android.ui.screens.chat.conversation.MessageMarkdownTest',
}
task_scroll_occlusion_markdown_target = {
    'app.daiyu.android.ui.screens.chat.conversation.ChatStreamingOcclusionTest',
    'app.daiyu.android.ui.screens.chat.conversation.MessageMarkdownTest',
    'app.daiyu.android.ui.screens.chat.conversation.ReportedReasoningTypingTest',
    'app.daiyu.android.ui.screens.chat.conversation.ChatResumeScrollTest',
}
task_scroll_complement = {
    'app.daiyu.android.ui.screens.chat.conversation.ChatMessageSpacingTest',
    'app.daiyu.android.ui.screens.chat.conversation.ReportedReasoningTypingTest',
    'app.daiyu.android.ui.screens.chat.conversation.MarkdownRevealTraversalTest',
}
task_scroll_complement_only = mode == 'smoke' and sorted(raw_filter.split(',')) == sorted(task_scroll_complement)
task_scroll_resume_only = (mode == 'smoke' and raw_filter ==
    'app.daiyu.android.ui.screens.chat.conversation.ChatResumeScrollTest')
task_scroll_only = mode == 'smoke' and sorted(raw_filter.split(',')) in (
    sorted(task_scroll_target), sorted(task_scroll_native_layout_target), sorted(task_scroll_complement),
    sorted(task_scroll_occlusion_markdown_target),
    ['app.daiyu.android.ui.screens.chat.conversation.ChatResumeScrollTest'])
task_scroll_sources = {Path('app/src/androidTest/kotlin') / (name.replace('.', '/') + '.kt')
                       for name in raw_filter.split(',')}
page_performance_target = task_scroll_target | {
    'app.daiyu.android.UsagePresentationActivityTest',
    'app.daiyu.android.LocalCatalogModelsActivityTest',
    'app.daiyu.android.ModelBulkSelectionActivityTest',
    'app.daiyu.android.AssistantAvatarTest',
    'app.daiyu.android.AssistantNavigationActivityTest',
    'app.daiyu.android.AssistantPickerAdmissionTest',
    'app.daiyu.android.SkillInstallScreenTest',
    'app.daiyu.android.ui.navigation.PageBackGesturesActivityTest',
    'app.daiyu.android.ui.navigation.PageBackStackActivityTest',
    'app.daiyu.android.ui.navigation.PageEnterActivityTest',
    'app.daiyu.android.ui.navigation.PageRetainedContentActivityTest',
}
page_performance_only = mode == 'smoke' and sorted(raw_filter.split(',')) == sorted(page_performance_target)
page_performance_sources = {Path('app/src/androidTest/kotlin') / (name.replace('.', '/') + '.kt')
                            for name in page_performance_target}
markdown_entry_target = {
    'app.daiyu.android.ControllerLifecycleTest',
    'app.daiyu.android.RestoredMarkdownActivityTest',
    'app.daiyu.android.ConversationPaneSwitchActivityTest',
    'app.daiyu.android.AcceptedHistoryActivityTest',
    'app.daiyu.android.ui.screens.chat.conversation.MessageMarkdownTest',
}
markdown_entry_only = mode == 'smoke' and sorted(raw_filter.split(',')) == sorted(markdown_entry_target)
markdown_entry_sources = {Path('app/src/androidTest/kotlin') / (name.replace('.', '/') + '.kt')
                          for name in markdown_entry_target}
session_entry_target = markdown_entry_target | {
    'app.daiyu.android.ui.screens.chat.conversation.ChatInitialPositionTest',
    'app.daiyu.android.ui.screens.chat.conversation.ChatViewportFrameTest',
    'app.daiyu.android.ui.screens.chat.conversation.ChatTimelineDividerTest',
}
session_entry_only = mode == 'smoke' and sorted(raw_filter.split(',')) == sorted(session_entry_target)
session_entry_sources = {Path('app/src/androidTest/kotlin') / (name.replace('.', '/') + '.kt')
                         for name in session_entry_target}
cold_display_target = markdown_entry_target | {
    'app.daiyu.android.storage.SQLiteTextReadDatabaseTest',
    'app.daiyu.android.ChatContextUsageRestoreTest',
    'app.daiyu.android.storage.CloudContextUsageStoreTest',
}
cold_display_only = mode == 'smoke' and sorted(raw_filter.split(',')) == sorted(cold_display_target)
cold_display_sources = {Path('app/src/androidTest/kotlin') / (name.replace('.', '/') + '.kt')
                        for name in cold_display_target}
runtime_screenshot_target = {
    'app.daiyu.android.storage.CommitMessageDecodeDatabaseTest',
    'app.daiyu.android.storage.SQLiteRuntimeStoreDatabaseTest',
    'app.daiyu.android.ui.ToolScreenshotReceiptTest',
}
runtime_screenshot_only = mode == 'smoke' and sorted(raw_filter.split(',')) == sorted(runtime_screenshot_target)
runtime_screenshot_sources = {Path('app/src/androidTest/kotlin') / (name.replace('.', '/') + '.kt')
                              for name in runtime_screenshot_target}
rootless_commit_target = {
    'app.daiyu.android.gui.GuiRootlessContentAndroidTest',
    'app.daiyu.android.storage.CommitMessageDecodeDatabaseTest',
}
rootless_commit_only = mode == 'smoke' and sorted(raw_filter.split(',')) == sorted(rootless_commit_target)
rootless_commit_sources = {Path('app/src/androidTest/kotlin') / (name.replace('.', '/') + '.kt')
                           for name in rootless_commit_target}

screen_cleanup_target = {
    'app.daiyu.android.ControllerGuiStorageRetentionTest',
    'app.daiyu.android.gui.GuiCaptureDisposalProductionTest',
    'app.daiyu.android.gui.GuiRootlessContentAndroidTest',
    'app.daiyu.android.ui.ToolScreenshotReceiptTest',
}
screen_cleanup_scopes = [sorted(screen_cleanup_target), sorted(screen_cleanup_target | {'app.daiyu.android.ToolScreenshotPreviewActivityTest'})]
screen_cleanup_only = mode == 'smoke' and sorted(raw_filter.split(',')) in screen_cleanup_scopes
screen_cleanup_sources = {Path('app/src/androidTest/kotlin') / (name.replace('.', '/') + '.kt')
                          for name in (requested if screen_cleanup_only else screen_cleanup_target)}

pane_receipt_target = {
    'app.daiyu.android.ConversationPaneSwitchActivityTest',
    'app.daiyu.android.ToolReceiptPauseActivityTest',
}
pane_receipt_only = mode == 'smoke' and sorted(raw_filter.split(',')) == sorted(pane_receipt_target)
pane_receipt_sources = {Path('app/src/androidTest/kotlin') / (name.replace('.', '/') + '.kt')
                        for name in pane_receipt_target}

pause_receipt_target = {
    'app.daiyu.android.ToolReceiptPauseActivityTest',
    'app.daiyu.android.RetainedToolOutcomesTest',
    'app.daiyu.android.ControllerRunControlTest',
    'app.daiyu.android.QuestionBarrierIntegrationTest',
}
pause_receipt_only = (mode in ('smoke', 'candidate') and sorted(raw_filter.split(',')) == sorted(pause_receipt_target)) or (
    mode == 'smoke' and raw_filter == 'app.daiyu.android.RetainedToolOutcomesTest')
pause_receipt_sources = {Path('app/src/androidTest/kotlin') / (name.replace('.', '/') + '.kt')
                         for name in (requested if pause_receipt_only else pause_receipt_target)}

linux_settings_target = "app.daiyu.android.ui.screens.settings.LinuxSettingsScreenTest"
linux_settings_only = mode == "smoke" and raw_filter == linux_settings_target
linux_settings_source = Path("app/src/androidTest/kotlin/app/daiyu/android/ui/screens/settings/LinuxSettingsScreenTest.kt")

linux_pin_target = {
    "app.daiyu.android.terminal.LinuxLeaseRecoveryDeviceTest",
    "app.daiyu.android.terminal.TerminalEnvironmentHostDeviceTest",
}
linux_pin_only = mode == "smoke" and sorted(raw_filter.split(",")) == sorted(linux_pin_target)
linux_pin_sources = {Path("app/src/androidTest/kotlin") / (name.replace(".", "/") + ".kt")
                     for name in linux_pin_target}
terminal_screen_target = "app.daiyu.android.terminal.TerminalScreenTest"
terminal_screen_only = mode == "smoke" and raw_filter == terminal_screen_target
terminal_screen_source = Path("app/src/androidTest/kotlin/app/daiyu/android/terminal/TerminalScreenTest.kt")
if raw_filter == terminal_screen_target and not terminal_screen_only:
    raise ValueError("TerminalScreenTest is smoke-only")

terminal_command_pager_target = "app.daiyu.android.terminal.TerminalCommandPagerTest"
terminal_command_pager_only = mode == "smoke" and raw_filter == terminal_command_pager_target
terminal_command_pager_source = Path("app/src/androidTest/kotlin/app/daiyu/android/terminal/TerminalCommandPagerTest.kt")
if raw_filter == terminal_command_pager_target and not terminal_command_pager_only:
    raise ValueError("TerminalCommandPagerTest is smoke-only")

composer_context_target = (
    "app.daiyu.android.TextSendActivityTest", "app.daiyu.android.ChatChromeActivityTest",
    "app.daiyu.android.context.ContextServiceTest", "app.daiyu.android.context.TokenTailCompressionTest",
)
composer_context_only = mode == "smoke" and sorted(raw_filter.split(",")) == sorted(composer_context_target)
composer_context_sources = {Path("app/src/androidTest/kotlin") / (name.replace(".", "/") + ".kt")
                            for name in composer_context_target}


child_stop_target = {"app.daiyu.android.ChildStopChoiceActivityTest", "app.daiyu.android.ControllerChildRetentionTest"}
child_stop_only = mode == "smoke" and sorted(raw_filter.split(",")) == sorted(child_stop_target)
child_stop_sources = {Path("app/src/androidTest/kotlin") / (name.replace(".", "/") + ".kt")
                      for name in child_stop_target}
import sys
sys.path.insert(0, str(Path(os.environ["SMOKE_SCRIPT_DIR"]) / "acceptance"))
from record_tool_tests import CHILD_HOT_CONFIGURATION_PLATFORM_CLASSES, child_hot_configuration_scope
from record_tool_tests import COMPRESSION_HISTORY_CLASSES, CONTEXT_RECEIPT_CLASSES, COMPRESSION_QUEUE_CLASSES

compression_history_target = next((target for target in (COMPRESSION_HISTORY_CLASSES, CONTEXT_RECEIPT_CLASSES, COMPRESSION_QUEUE_CLASSES)
                                   if mode == "smoke" and sorted(raw_filter.split(",")) == sorted(target)), ())
compression_history_only = bool(compression_history_target)
compression_history_sources = {Path("app/src/androidTest/kotlin") / (name.replace(".", "/") + ".kt")
                               for name in compression_history_target}

child_hot_configuration_only = mode == "smoke" and child_hot_configuration_scope(raw_filter)
child_hot_configuration_sources = {Path("app/src/androidTest/kotlin") / (name.replace(".", "/") + ".kt")
                                   for name in CHILD_HOT_CONFIGURATION_PLATFORM_CLASSES}
child_task_card_target = {"app.daiyu.android.ui.screens.chat.conversation." + name for name in (
    "ChildTaskListTest", "ToolOperationCardTest", "ToolCardReadabilityTest", "SubAgentStatusDialogTest",
)}
child_task_card_inheritance_target = child_task_card_target | {"app.daiyu.android.ConversationSelectionInheritanceActivityTest"}
child_task_card_theme_target = child_task_card_inheritance_target | {"app.daiyu.android.ChatThemeInteractionActivityTest"}
child_delegation_target = child_task_card_target | {"app.daiyu.android.ControllerChildModelsTest"}
child_task_card_read_only_target = {
    "app.daiyu.android.ui.screens.chat.conversation.ChildTaskListTest",
    "app.daiyu.android.ChatThemeInteractionActivityTest",
    "app.daiyu.android.ui.screens.chat.conversation.WorkflowDisclosureDirectionTest",
}
child_task_card_read_only_only = mode == "smoke" and sorted(raw_filter.split(",")) == sorted(child_task_card_read_only_target)
child_task_card_only = mode == "smoke" and sorted(raw_filter.split(",")) in (
    sorted(child_task_card_target), sorted(child_task_card_inheritance_target), sorted(child_task_card_theme_target),
    sorted(child_delegation_target), sorted(child_task_card_read_only_target),
    ["app.daiyu.android.ui.screens.chat.conversation.ToolOperationCardTest"])
child_task_card_sources = {Path("app/src/androidTest/kotlin") / (name.replace(".", "/") + ".kt")
                           for name in child_task_card_theme_target | child_delegation_target | child_task_card_read_only_target
                           if name in raw_filter.split(",")}

workflow_body_target = {"app.daiyu.android.ui.screens.chat.conversation." + name for name in (
    "ReasoningWorkflowTest", "ReconnectBoundaryPlacementTest",
)}
workflow_body_only = mode == "smoke" and sorted(raw_filter.split(",")) == sorted(workflow_body_target)
workflow_body_sources = {Path("app/src/androidTest/kotlin") / (name.replace(".", "/") + ".kt")
                         for name in workflow_body_target}

rendering_target = {'app.daiyu.android.ui.screens.chat.conversation.MarkdownTableStyleTest', 'app.daiyu.android.ui.screens.chat.conversation.ReasoningWorkflowTest', 'app.daiyu.android.RestoredMarkdownActivityTest', 'app.daiyu.android.ui.screens.chat.conversation.MessageMarkdownTest', 'app.daiyu.android.ui.screens.chat.conversation.ReportedReasoningMarkdownTest', 'app.daiyu.android.ui.screens.chat.conversation.RenderingRegressionTest'}
rendering_only = mode == 'smoke' and sorted(raw_filter.split(',')) == sorted(rendering_target)
rendering_sources = {Path('app/src/androidTest/kotlin') / (name.replace('.', '/') + '.kt') for name in rendering_target}
popup_scroll_target = ('app.daiyu.android.ui.screens.chat.conversation.ChatMessageListMeasurePhaseTest', 'app.daiyu.android.ui.screens.chat.conversation.ChatStreamingOcclusionTest', 'app.daiyu.android.PreviewDialogStatusBarActivityTest', 'app.daiyu.android.AssistantPickerAdmissionTest', 'app.daiyu.android.ui.screens.chat.conversation.ChatStreamingFollowTest')
popup_scroll_only = mode == "smoke" and sorted(raw_filter.split(",")) == sorted(popup_scroll_target)
popup_scroll_sources = {Path("app/src/androidTest/kotlin") / (name.replace(".", "/") + ".kt") for name in popup_scroll_target}
chat_status_bar_target = "app.daiyu.android.ChatStatusBarInsetsTest"
chat_status_bar_only = mode == "smoke" and raw_filter == chat_status_bar_target
chat_status_bar_source = Path("app/src/androidTest/kotlin/app/daiyu/android/ChatStatusBarInsetsTest.kt")
rename_presentation_target = "app.daiyu.android.RenamePresentationActivityTest"
rename_presentation_only = mode == "smoke" and raw_filter == rename_presentation_target
rename_presentation_source = Path("app/src/androidTest/kotlin/app/daiyu/android/RenamePresentationActivityTest.kt")
profile_editor_target = (rename_presentation_target, "app.daiyu.android.SubAgentCollaborationLayoutTest")
collaboration_target = profile_editor_target + tuple("app.daiyu.android." + name for name in (
    "CollaborationEmptyStateTest", "SubAgentPresetDetailPresentationTest", "SubAgentPresetActionsSheetTest",
    "ConversationSelectionInheritanceActivityTest", "SubAgentCatalogActivityTest",
    "SubAgentSettingsProfileSheetTest", "BottomSheetEdgeActivityTest"))
collaboration_pages_target = collaboration_target + ("app.daiyu.android.CollaborationPagesTest",)
profile_editor_only = mode == "smoke" and sorted(raw_filter.split(",")) in (
    sorted(profile_editor_target), sorted(collaboration_target), sorted(collaboration_pages_target))
profile_editor_sources = {rename_presentation_source.with_name(name.split(".")[-1] + ".kt")
                          for name in requested} if profile_editor_only else set()
assistant_picker_target = "app.daiyu.android.AssistantPickerVisualTest"
assistant_picker_only = mode == "smoke" and raw_filter == assistant_picker_target
assistant_picker_source = Path("app/src/androidTest/kotlin/app/daiyu/android/AssistantPickerVisualTest.kt")
popup_title_target = tuple("app.daiyu.android." + name for name in (
    "PopupTitleGeometryTest", "AssistantPickerVisualTest", "SharedSheetSpacingActivityTest", "CollaborationEmptyStateTest",
))
popup_title_only = mode == "smoke" and sorted(raw_filter.split(",")) == sorted(popup_title_target)
popup_title_sources = {Path("app/src/androidTest/kotlin") / (name.replace(".", "/") + ".kt")
                       for name in popup_title_target}
compression_dialog_target = tuple("app.daiyu.android." + name for name in (
    "ContextManagementPanelTest", "CompressionConversationDialogTest",
    "ContextManagementEntryActivityTest", "ControllerContextManagementEntryTest",
))
compression_dialog_only = mode == "smoke" and sorted(raw_filter.split(",")) == sorted(compression_dialog_target)
compression_dialog_sources = {Path("app/src/androidTest/kotlin") / (name.replace(".", "/") + ".kt")
                              for name in compression_dialog_target}
scroll_popup_target = ('app.daiyu.android.ui.screens.chat.conversation.ChatMessageListMeasurePhaseTest', 'app.daiyu.android.ui.screens.chat.conversation.MessageMarkdownTest', 'app.daiyu.android.OrdinaryDialogLifecycleActivityTest', 'app.daiyu.android.ui.screens.chat.conversation.ChatModelPickerLayoutTest')
scroll_popup_only = mode == "smoke" and sorted(raw_filter.split(",")) == sorted(scroll_popup_target)
scroll_popup_sources = {Path("app/src/androidTest/kotlin") / (name.replace(".", "/") + ".kt") for name in scroll_popup_target}
workspace_import_target = {
    "app.daiyu.android.workspace.PrivateWorkspaceFilesTest", "app.daiyu.android.PrivateWorkspacePanelTest",
}
workspace_import_only = mode == "smoke" and sorted(raw_filter.split(",")) == sorted(workspace_import_target)
workspace_import_sources = {Path("app/src/androidTest/kotlin") / (name.replace(".", "/") + ".kt")
                            for name in workspace_import_target}
workspace_entry_target = {
    "app.daiyu.android.WorkspaceEntryActionsActivityTest", "app.daiyu.android.PrivateWorkspacePanelTest",
}
workspace_entry_only = mode == "smoke" and sorted(raw_filter.split(",")) == sorted(workspace_entry_target)
workspace_entry_sources = {Path("app/src/androidTest/kotlin") / (name.replace(".", "/") + ".kt")
                           for name in workspace_entry_target}
doubao_motion_target = {"app.daiyu.android.ui.screens.chat.conversation." + name for name in (
    "DoubaoCallOverlayTest", "DoubaoCallOrbPixelsTest", "DoubaoCallOverlayZeroDurationTest")}
doubao_motion_reasoning_target = doubao_motion_target | {"app.daiyu.android.ControllerReasoningFreezeTest"}
doubao_motion_voice_target = doubao_motion_reasoning_target | {"app.daiyu.android.storage.ConversationModelBindingDatabaseTest"}
doubao_motion_floating_target = doubao_motion_voice_target | {"app.daiyu.android.VoiceCallFloatingWindowTest"}
doubao_motion_only = mode == "smoke" and sorted(raw_filter.split(",")) in (
    sorted(doubao_motion_target), sorted(doubao_motion_reasoning_target), sorted(doubao_motion_voice_target), sorted(doubao_motion_floating_target), ["app.daiyu.android.VoiceCallFloatingWindowTest"],
    ["app.daiyu.android.ChatComposerImeActivityTest", "app.daiyu.android.VoiceCallFloatingWindowTest"])
doubao_motion_sources = {Path("app/src/androidTest/kotlin") / (name.replace(".", "/") + ".kt")
                         for name in raw_filter.split(",")} if doubao_motion_only else set()
st_provider_target = "app.daiyu.android.StProviderVisualTest"
st_provider_only = mode == "smoke" and raw_filter == st_provider_target
st_provider_source = Path("app/src/androidTest/kotlin") / (st_provider_target.replace(".", "/") + ".kt")
catalog_model_editor_target = "app.daiyu.android.ui.screens.settings.CatalogModelEditorLayoutTest"
catalog_model_editor_only = mode == "smoke" and raw_filter == catalog_model_editor_target
catalog_model_editor_source = Path("app/src/androidTest/kotlin") / (catalog_model_editor_target.replace(".", "/") + ".kt")
search_browser_target = (
    catalog_model_editor_target,
    "app.daiyu.android.storage.ModelSettingsCatalogBindingTest",
    "app.daiyu.android.browser.BrowserProductionCompositionTest",
)
search_browser_only = mode == "smoke" and sorted(raw_filter.split(",")) == sorted(search_browser_target)
search_browser_sources = {Path("app/src/androidTest/kotlin") / (name.replace(".", "/") + ".kt")
                          for name in search_browser_target}
provider_catalog_target = (
    "app.daiyu.android.ui.screens.settings.ProviderCatalogSettingsScreenTest",
    "app.daiyu.android.LocalCatalogModelsActivityTest",
)
provider_catalog_only = mode == "smoke" and sorted(raw_filter.split(",")) == sorted(provider_catalog_target)
provider_catalog_sources = {Path("app/src/androidTest/kotlin") / (name.replace(".", "/") + ".kt")
                            for name in provider_catalog_target}
search_history_target = tuple("app.daiyu.android." + name for name in (
    "SearchHistoryDialogTest",
    "SearchHostActivityTest",
    "RetainedSearchDataTest",
    "SearchSQLiteCancellationTest",
))
search_history_only = mode == "smoke" and sorted(raw_filter.split(",")) == sorted(search_history_target)
search_history_sources = {Path("app/src/androidTest/kotlin") / (name.replace(".", "/") + ".kt")
                          for name in search_history_target}
ime_target = (
    'app.daiyu.android.ui.navigation.PageImeCompositionActivityTest',
    'app.daiyu.android.ChatComposerImeActivityTest',
    'app.daiyu.android.ChatAttachmentSizingActivityTest',
    'app.daiyu.android.ui.screens.chat.conversation.ChatComposerMeasurePhaseTest',
    'app.daiyu.android.ui.screens.chat.conversation.ChatMessageListMeasurePhaseTest',
    'app.daiyu.android.ui.screens.chat.conversation.ChatResumeScrollTest',
    'app.daiyu.android.ui.screens.chat.conversation.ChatStreamingOcclusionTest',
    'app.daiyu.android.ManagedInputActivityTest',
)
ime_only = mode == "smoke" and sorted(raw_filter.split(",")) == sorted(ime_target)
ime_sources = {Path("app/src/androidTest/kotlin") / (name.replace(".", "/") + ".kt") for name in ime_target}
conversation_date_target = "app.daiyu.android.storage.ConversationDateGroupingTest"
conversation_date_only = mode == "smoke" and raw_filter == conversation_date_target
conversation_date_source = Path("app/src/androidTest/kotlin/app/daiyu/android/storage/ConversationDateGroupingTest.kt")
pet_presentation_target = tuple("app.daiyu.android.pet." + name for name in (
    "PetOverlayHostTest", "PetHostTest", "PetApplicationHostTest", "PetHostCloseTest",
    "PetCupboardDialogTest", "PetPresentationTest",
))
pet_presentation_only = mode == "smoke" and sorted(raw_filter.split(",")) == sorted(pet_presentation_target)
pet_presentation_sources = {Path("app/src/androidTest/kotlin") / (name.replace(".", "/") + ".kt")
                            for name in pet_presentation_target}
pane_question_target = {
    "app.daiyu.android.QuestionBarrierIntegrationTest",
    "app.daiyu.android.ConversationPaneSwitchActivityTest",
    "app.daiyu.android.ui.screens.chat.conversation.MessageActionBarLayoutTest",
    "app.daiyu.android.ui.screens.chat.conversation.ChatStreamingOcclusionTest",
    "app.daiyu.android.ui.screens.chat.conversation.WorkflowDisclosureDirectionTest",
}
pane_question_core_target = {
    "app.daiyu.android.QuestionBarrierIntegrationTest",
    "app.daiyu.android.ConversationPaneSwitchActivityTest",
    "app.daiyu.android.ui.screens.chat.conversation.MessageActionBarLayoutTest",
}
pane_question_core_only = mode == "smoke" and sorted(raw_filter.split(",")) == sorted(pane_question_core_target)
pane_question_only = mode == "smoke" and sorted(raw_filter.split(",")) == sorted(pane_question_target)
pane_question_sources = {Path("app/src/androidTest/kotlin") / (name.replace(".", "/") + ".kt")
                         for name in (pane_question_core_target if pane_question_core_only else pane_question_target)}
question_card_target = {
    "app.daiyu.android.ui.screens.chat.conversation.QuestionCardReadabilityTest",
    "app.daiyu.android.question.QuestionCardBindingTest",
    "app.daiyu.android.question.QuestionTest",
}
question_card_only = mode == "smoke" and sorted(raw_filter.split(",")) == sorted(question_card_target)
question_card_sources = {Path("app/src/androidTest/kotlin") / (name.replace(".", "/") + ".kt")
                         for name in question_card_target}
classes = {diagnostic["class_name"]: diagnostic["expected_tests"]} if diagnostic else {}
pet_model_target = (
    "app.daiyu.android.pet.AndroidPetStoreCapacityTest",
    "app.daiyu.android.pet.AndroidPetStoreTest", "app.daiyu.android.pet.PetThinkingPickerActivityTest",
    "app.daiyu.android.pet.PetCupboardDialogTest", "app.daiyu.android.pet.PetApplicationHostTest",
    "app.daiyu.android.pet.PetHostTest", "app.daiyu.android.IndependentModelProductionTest",
)
pet_model_only = mode == "smoke" and sorted(raw_filter.split(",")) == sorted(pet_model_target)
pet_model_sources = {Path("app/src/androidTest/kotlin") / (name.replace(".", "/") + ".kt")
                     for name in pet_model_target}
from record_tool_tests import command_for
file_text_only = command_for("", os.environ)[1] == "file-text-targeted"
file_text_sources = {Path("app/src/androidTest/kotlin") / (name.replace(".", "/") + ".kt")
                     for name in (requested or ())}
error_details_only = command_for("", os.environ)[1] == "error-details-targeted"
error_details_sources = {Path("app/src/androidTest/kotlin") / (name.replace(".", "/") + ".kt")
                         for name in (requested or ())}
media_send_only = command_for("", os.environ)[1] == "media-send-targeted"
media_send_sources = {Path("app/src/androidTest/kotlin") / (name.replace(".", "/") + ".kt")
                      for name in (requested or ())}
voice_browser_only = command_for("", os.environ)[1] == "voice-browser-targeted"
voice_browser_sources = {Path("app/src/androidTest/kotlin") / (name.replace(".", "/") + ".kt")
                         for name in (requested or ())}
timeline_divider_target = "app.daiyu.android.ui.screens.chat.conversation.ChatTimelineDividerTest"
timeline_divider_only = mode == "smoke" and raw_filter == timeline_divider_target
timeline_divider_source = Path("app/src/androidTest/kotlin") / (timeline_divider_target.replace(".", "/") + ".kt")
release_dialog_only = (mode == "smoke" and raw_filter == "app.daiyu.android.SettingsReleaseActivityTest"
                       and os.environ.get("SMOKE_SHARD_COUNT", "1") == "1")
release_dialog_source = Path("app/src/androidTest/kotlin/app/daiyu/android/SettingsReleaseActivityTest.kt")
for path in sorted([] if diagnostic else history_index_sources if history_index_only else [release_dialog_source] if release_dialog_only else file_text_sources if file_text_only else error_details_sources if error_details_only else media_send_sources if media_send_only else voice_browser_sources if voice_browser_only else child_hot_configuration_sources if child_hot_configuration_only else task_scroll_sources if task_scroll_only else child_stop_sources if child_stop_only else pane_question_sources if pane_question_only or pane_question_core_only else question_card_sources if question_card_only else message_action_sources if message_action_only else generation_port_sources if generation_port_only else pet_model_sources if pet_model_only else pet_presentation_sources if pet_presentation_only else delete_confirm_sources if delete_confirm_only else subagent_preset_sources if subagent_preset_only else batch_delete_sources if batch_delete_only else ime_sources if ime_only else [conversation_date_source] if conversation_date_only else search_history_sources if search_history_only else [timeline_divider_source] if timeline_divider_only else [st_provider_source] if st_provider_only else [catalog_model_editor_source] if catalog_model_editor_only else search_browser_sources if search_browser_only else provider_catalog_sources if provider_catalog_only else doubao_motion_sources if doubao_motion_only else workspace_entry_sources if workspace_entry_only else workflow_body_sources if workflow_body_only else workspace_import_sources if workspace_import_only else scroll_popup_sources if scroll_popup_only else [platform_source] if platform_only else compression_dialog_sources if compression_dialog_only else [assistant_picker_source] if assistant_picker_only else popup_title_sources if popup_title_only else profile_editor_sources if profile_editor_only else [rename_presentation_source] if rename_presentation_only else [chat_status_bar_source] if chat_status_bar_only else popup_scroll_sources if popup_scroll_only else rendering_sources if rendering_only else Path("app/src/androidTest").rglob("*")):
    if path.suffix not in {".kt", ".java"} or not path.is_file():
        continue
    if speech_only and path != speech_source:
        continue
    if gui_parser_only and path != gui_parser_source:
        continue
    if sqlite_text_only and path != sqlite_text_source:
        continue
    if screen_history_only and path != screen_history_source:
        continue
    if rootless_content_only and path != rootless_content_source:
        continue
    if menu_only and path not in menu_sources:
        continue
    if page_back_only and path not in page_back_sources:
        continue
    if task_scroll_only and path not in task_scroll_sources:
        continue
    if page_performance_only and path not in page_performance_sources:
        continue
    if session_entry_only and path not in session_entry_sources:
        continue
    if markdown_entry_only and path not in markdown_entry_sources:
        continue
    if cold_display_only and path not in cold_display_sources:
        continue
    if runtime_screenshot_only and path not in runtime_screenshot_sources:
        continue
    if rootless_commit_only and path not in rootless_commit_sources:
        continue
    if screen_cleanup_only and path not in screen_cleanup_sources:
        continue
    if pane_receipt_only and path not in pane_receipt_sources:
        continue
    if pause_receipt_only and path not in pause_receipt_sources:
        continue
    if linux_settings_only and path != linux_settings_source:
        continue
    if linux_pin_only and path not in linux_pin_sources:
        continue
    if terminal_screen_only and path != terminal_screen_source:
        continue
    if terminal_command_pager_only and path != terminal_command_pager_source:
        continue
    if compression_history_only and path not in compression_history_sources:
        continue
    if composer_context_only and path not in composer_context_sources:
        continue
    if child_task_card_only and path not in child_task_card_sources:
        continue
    source = path.read_text()
    if path.suffix == ".kt":
        count = len(re.findall(r"^\s*fun test\w+\(", source, re.M))
        packages = re.findall(r"^package\s+([\w.]+)\s*$", source, re.M)
        names = re.findall(r"^class\s+(\w+Test)(?:\s+private\s+constructor\s*\([^)]*\))?\s*:", source, re.M)
    else:
        count = len(re.findall(r"^\s*public\s+void\s+test\w+\s*\(\s*\)", source, re.M))
        packages = re.findall(r"^package\s+([\w.]+)\s*;\s*$", source, re.M)
        names = re.findall(r"^public\s+(?:final\s+)?class\s+(\w+Test)\s+extends\b", source, re.M)
    if path.suffix == ".kt" and not count:
        count = len(re.findall(r"^\s*@Test\s+fun\s+\w+\s*\(\s*\)", source, re.M))
        if count:
            names = re.findall(r"^class\s+(\w+Test)(?:\s*:\s*[^\n{]+)?\s*\{", source, re.M)
    if not count:
        continue
    # As in daily_release.discover, only the exact standalone cloud-pressure probe
    # is outside smoke discovery. Changes in its guard or inventory fail closed.
    if (path.as_posix() == 'app/src/androidTest/kotlin/app/daiyu/android/MixedTwentyPressure.kt'
            and packages == ['app.daiyu.android'] and not names and count == 1
            and re.findall(r'^class\s+(\w+)', source, re.M) == ['MixedTwentyPressure']
            and re.findall(r'^\s*fun (test\w+)\(', source, re.M) == ['testTwentyMixed']
            and 'getString("mixed20") != "cloud-only"' in source):
        continue
    if len(packages) != 1 or len(names) != 1:
        raise ValueError(f"Ambiguous instrumentation test declaration: {path}")
    name = packages[0] + "." + names[0]
    if name in classes:
        raise ValueError(f"Duplicate instrumentation test class: {name}")
    classes[name] = count
if not classes:
    raise ValueError("No instrumentation tests found")
if requested is not None and not requested <= classes.keys():
    raise ValueError("Unknown instrumentation test class")
shards = int(os.environ.get("SMOKE_SHARD_COUNT", "1"))
shard = int(os.environ.get("SMOKE_SHARD_INDEX", "0"))
if mode == "daily" and (shards != 1 or shard != 0):
    raise ValueError("Daily Release requires one complete targeted shard per API")
if terminal_screen_only and (os.environ.get("SMOKE_API") != "all" or shards != 1 or shard != 0):
    raise ValueError("TerminalScreenTest requires smoke_api=all and its sole shard")
if terminal_command_pager_only and (os.environ.get("SMOKE_API") != "all" or shards != 1 or shard != 0):
    raise ValueError("TerminalCommandPagerTest requires smoke_api=all and its sole shard")
if mode == "candidate" and shards not in (1, 4, 10):
    raise ValueError("Candidate mode requires one diagnostic, four legacy, or ten parallel shards per API")
# The dual API compile workflow uses ten shards. Only the exact eight-class
# scroll suite may have two empty slots here; missing classes still fail above.
scroll_ten = (mode == 'smoke' and shards == 10 and sorted(raw_filter.split(',')) == sorted(task_scroll_target)
              and set(classes) == task_scroll_target)
if not 1 <= shards <= 16 or not 0 <= shard < shards or (not scroll_ten and not search_history_only and not file_text_only and not voice_browser_only and not child_hot_configuration_only and not compression_history_only and not child_stop_only and not st_provider_only and not catalog_model_editor_only and not search_browser_only and not subagent_preset_only and not batch_delete_only and not conversation_date_only and not assistant_picker_only and not provider_catalog_only and not doubao_motion_only and not workflow_body_only and not workspace_import_only and not platform_only and not speech_only and not gui_parser_only and not screen_history_only and not rootless_content_only and not sqlite_text_only and not runtime_screenshot_only and not rootless_commit_only and not screen_cleanup_only and not pane_receipt_only and not pause_receipt_only and not linux_pin_only and not linux_settings_only and not chat_status_bar_only and not rename_presentation_only and not workspace_entry_only and not question_card_only and not child_task_card_read_only_only and not task_scroll_complement_only and not task_scroll_resume_only and not pane_question_core_only and not session_entry_only and not message_action_only and len(classes) < shards):
    raise ValueError("Invalid instrumentation shard")
# Use one shared plan for both APIs, so allocation and completeness stay identical.
import sys
sys.path.insert(0, str(Path(os.environ["SMOKE_SCRIPT_DIR"]) / "acceptance"))
from shard_plan import allocate
if requested is None:
    groups, plan = allocate(classes, shards)
else:
    # Balance what will actually execute; retain the rest of discovery for audit.
    groups, plan = allocate({name: classes[name] for name in sorted(requested)}, shards)
    remainder, _ = allocate({name: count for name, count in classes.items() if name not in requested}, shards)
    for group, unselected in zip(groups, remainder):
        group.update(unselected)
plan["allocation_scope"] = "targeted" if requested is not None else "full"
plan["allocated_classes"] = sorted(requested if requested is not None else classes)
Path("smoke/shard-plan.json").write_text(json.dumps(plan, sort_keys=True) + "\n")
assert sum(len(group) for group in groups) == len(classes)
assert set().union(*(set(group) for group in groups)) == set(classes)
manifest = dict(schema_version=1, shard_index=shard, shard_count=shards,
                discovery_scope="targeted" if diagnostic or history_index_only or release_dialog_only or message_action_only or file_text_only or error_details_only or media_send_only or voice_browser_only or child_hot_configuration_only or compression_history_only or child_stop_only or pane_question_only or pane_question_core_only or question_card_only or generation_port_only or pet_model_only or timeline_divider_only or st_provider_only or catalog_model_editor_only or search_browser_only or pet_presentation_only or delete_confirm_only or subagent_preset_only or batch_delete_only or ime_only or conversation_date_only or search_history_only or provider_catalog_only or doubao_motion_only or workspace_entry_only or workflow_body_only or workspace_import_only or scroll_popup_only or platform_only or compression_dialog_only or assistant_picker_only or popup_title_only or profile_editor_only or rename_presentation_only or chat_status_bar_only or speech_only or gui_parser_only or screen_history_only or rootless_content_only or menu_only or page_back_only or task_scroll_only or page_performance_only or markdown_entry_only or session_entry_only or sqlite_text_only or cold_display_only or runtime_screenshot_only or rootless_commit_only or screen_cleanup_only or pane_receipt_only or pause_receipt_only or linux_pin_only or linux_settings_only or terminal_screen_only or terminal_command_pager_only or composer_context_only or child_task_card_only or rendering_only or popup_scroll_only else "full",
                total_tests=sum(classes.values()), all_classes=classes,
                shards=[dict(index=index, expected_tests=sum(group.values()), classes=sorted(group))
                        for index, group in enumerate(groups)])
Path("smoke/instrumentation-shards.json").write_text(json.dumps(manifest, sort_keys=True) + "\n")
selected = {name: count for name, count in groups[shard].items()
            if requested is None or name in requested}
inventory = Path("smoke/instrumentation-shards.json")
selection = dict(schema_version=1, scope="targeted" if requested is not None else "full",
                 requested_classes=sorted(requested or ()), selected_classes=sorted(selected),
                 expected_tests=sum(selected.values()), shard_index=shard, shard_count=shards,
                 status="planned" if selected else "filtered-empty-shard",
                 inventory=dict(path=inventory.name, sha256=hashlib.sha256(inventory.read_bytes()).hexdigest()))
if mode in ("candidate", "daily"):
    selection.update(mode=mode, formal_acceptance=False, full_regression_passed=False)
if diagnostic:
    if not selected or set(selected) != {diagnostic["class_name"]}:
        raise ValueError("Diagnostic must execute its sole selected class")
    selection.update(diagnostic=True, requested_method=diagnostic["method"],
                     selected_targets=[diagnostic["target"]], formal_acceptance=False,
                     full_regression_passed=False)
Path("smoke/selection.json").write_text(json.dumps(selection, sort_keys=True) + "\n")
print(sum(selected.values()))
print(diagnostic["target"] if diagnostic else ",".join(sorted(selected)))
PYCOUNT
)
expected=${target_spec%%$'\n'*}
test_classes=""
if test "$expected" -gt 0; then
  test_classes=${target_spec#*$'\n'}
  test -n "$test_classes"
fi
printf '%s\n%s\n' "$expected" "$test_classes" > smoke/instrumentation-targets.txt
collect_diagnostics() {
  local exit_status=$?
  if test "${call_clock_demo:-0}" = 1; then
    ADB_OUTER_TIMEOUT=1 timeout --kill-after=5 10 adb shell am broadcast --receiver-foreground -a com.android.systemui.demo --es command exit > smoke/call-clock-exit.txt 2>&1 || true
    if test "$call_clock_previous" = null; then
      ADB_OUTER_TIMEOUT=1 timeout --kill-after=5 10 adb shell settings delete global sysui_demo_allowed > smoke/call-clock-restore.txt 2>&1 || true
    else
      ADB_OUTER_TIMEOUT=1 timeout --kill-after=5 10 adb shell settings put global sysui_demo_allowed "$call_clock_previous" > smoke/call-clock-restore.txt 2>&1 || true
    fi
  fi
  if test "$exit_status" -ne 0 && test -f smoke/platform-tests.txt; then
    ADB_OUTER_TIMEOUT=1 timeout --kill-after=5 20 adb pull /sdcard/Android/data/app.daiyu.android/files/settings-ui smoke/settings-ui > smoke/settings-ui-pull.txt 2>&1 || true
  fi
  ADB_OUTER_TIMEOUT=1 timeout --kill-after=5 10 adb devices -l > smoke/devices.txt 2>&1 || true
  ADB_OUTER_TIMEOUT=1 timeout --kill-after=5 10 adb shell getprop > smoke/properties.txt 2>&1 || true
  ADB_OUTER_TIMEOUT=1 timeout --kill-after=5 10 adb shell df -h /data > smoke/storage.txt 2>&1 || true
  ADB_OUTER_TIMEOUT=1 timeout --kill-after=5 10 adb shell cat /proc/meminfo > smoke/memory-exit.txt 2>&1 || true
  ADB_OUTER_TIMEOUT=1 timeout --kill-after=5 15 adb logcat -d -b all > smoke/logcat-exit.txt 2>&1 || true
  ADB_OUTER_TIMEOUT=1 timeout --kill-after=5 15 adb shell dumpsys dropbox --print data_app_anr > smoke/anr-dropbox.txt 2>&1 || true
  ADB_OUTER_TIMEOUT=1 timeout --kill-after=5 10 adb shell ime list -a > smoke/ime-list-exit.txt 2>&1 || true
  ADB_OUTER_TIMEOUT=1 timeout --kill-after=5 10 adb shell dumpsys input_method > smoke/input-method-exit.txt 2>&1 || true
  ADB_OUTER_TIMEOUT=1 timeout --kill-after=5 10 adb shell dumpsys window > smoke/window-exit.txt 2>&1 || true
  ADB_OUTER_TIMEOUT=1 timeout --kill-after=5 10 adb shell dumpsys input > smoke/input-exit.txt 2>&1 || true
  ADB_OUTER_TIMEOUT=1 timeout --kill-after=5 10 adb shell dumpsys package com.google.android.inputmethod.latin > smoke/ime-package.txt 2>&1 || true
  ADB_OUTER_TIMEOUT=1 timeout --kill-after=5 10 adb shell 'getprop vendor.qemu.vport.uwb; ls -l /dev/hvc2 /dev/uwb0; for p in /sys/class/virtio-ports/*; do printf "%s " "$p"; cat "$p/name"; done' > smoke/uwb-transport.txt 2>&1 || true
  ADB_OUTER_TIMEOUT=1 timeout --kill-after=5 20 adb pull /sdcard/Android/data/app.daiyu.android/files/visual-diagnostics smoke/visual-diagnostics > smoke/visual-diagnostics-pull.txt 2>&1 || true
  ps axww -o args= | grep '[q]emu-system-' > smoke/qemu-command.txt || true
  return "$exit_status"
}
call_clock_demo=0
trap collect_diagnostics EXIT
adb_stage device 60 wait-for-device
api=$(adb_stage api 15 shell getprop ro.build.version.sdk | tr -d '\r')
if test "${SMOKE_TEST_CLASSES:-}" = "app.daiyu.android.terminal.TerminalScreenTest"; then
  python3 - "$api" "${SMOKE_SHARD_INDEX:-0}" <<'PYTERMINAL'
import os, sys
sys.path.insert(0, os.path.join(os.environ['SMOKE_SCRIPT_DIR'], 'acceptance'))
from terminal_retention_contract import select_terminal_screen
select_terminal_screen(__import__('os').environ.get('SMOKE_MODE', ''),
                      __import__('os').environ.get('SMOKE_API', ''),
                      __import__('os').environ['SMOKE_TEST_CLASSES'],
                      int(sys.argv[1]), int(sys.argv[2]))
PYTERMINAL
fi
# Observe the image's renderer without restarting framework processes or hiding startup crashes.
adb_stage image-state 15 shell getprop > smoke/properties-before.txt
if [[ ${SMOKE_DIAGNOSTIC:-} == true ]]; then
  source "$SCRIPT_DIR/diagnostics/motion-probe.sh"
  diagnostic_ime
fi
adb_stage ime-list 15 shell ime list -a > smoke/ime-list-before.txt
adb_stage ime-default 15 shell settings get secure default_input_method > smoke/ime-default-before.txt
adb_stage ime-state 15 shell dumpsys input_method > smoke/input-method-before.txt
adb_stage hwui-state 15 shell getprop debug.hwui.renderer | tr -d '\r' > smoke/hwui-renderer.txt
# Current gfxstream images crash in gesture-bar region sampling before app install.
if test "$api" -ge 36; then
  adb_stage navigation 15 shell cmd overlay enable com.android.internal.systemui.navbar.threebutton
  adb_stage navigation 15 shell cmd overlay disable com.android.internal.systemui.navbar.gestural
  adb_stage navigation 15 shell cmd overlay list > smoke/navigation-overlays.txt
fi
wait_for_framework_ready() {
  local stable=0 previous="" current current_boot_id boot_changed probe_status=0 probe_failures=0 unready_attempts=0 system_server_pids surfaceflinger_pids reconnect_attempted=0
  for attempt in $(seq 1 60); do
    probe_status=0
    probe=$(ADB_OUTER_TIMEOUT=1 timeout --kill-after=5 5 adb shell 'boot_id=$(cat /proc/sys/kernel/random/boot_id) || exit; system_server=$(pidof system_server 2>/dev/null || true); surfaceflinger=$(pidof surfaceflinger 2>/dev/null || true); printf "boot_id=%s\nsystem_server=%s\nsurfaceflinger=%s\n" "$boot_id" "$system_server" "$surfaceflinger"' 2>>smoke/readiness-command.txt | tr -d '\r') || probe_status=$?
    current_boot_id=$(printf '%s\n' "$probe" | sed -n 's/^boot_id=//p' | head -n 1)
    system_server_pids=$(printf '%s\n' "$probe" | sed -n 's/^system_server=//p' | head -n 1)
    surfaceflinger_pids=$(printf '%s\n' "$probe" | sed -n 's/^surfaceflinger=//p' | head -n 1)
    current="$system_server_pids $surfaceflinger_pids"
    boot_changed=1
    if ! [[ "$current_boot_id" =~ ^[0-9a-fA-F-]{36}$ ]] ||
       { test -n "${previous_boot_id:-}" && test "$current_boot_id" = "$previous_boot_id"; }; then
      boot_changed=0
    fi
    if test "$probe_status" -ne 0; then probe_failures=$((probe_failures + 1)); else probe_failures=0; fi
    if [[ "$current_boot_id" =~ ^[0-9a-fA-F-]{36}$ ]] && test -n "$system_server_pids" && test -n "$surfaceflinger_pids"; then
      unready_attempts=0
    else
      unready_attempts=$((unready_attempts + 1))
    fi
    if test "$probe_failures" -ge 3 && test "$api" = 26 && test "$reconnect_attempted" = 0 &&
       { test "$probe_status" -eq 124 || test "$probe_status" -eq 137; }; then
      reconnect_attempted=1
      printf '%s attempt=%s stable=%s boot_changed=%s probe_exit=%s boot_id=%s system_server=%s surfaceflinger=%s\n' "$(date -u +%FT%TZ)" "$attempt" "$stable" "$boot_changed" "$probe_status" "$current_boot_id" "$system_server_pids" "$surfaceflinger_pids" | tee -a smoke/readiness.txt >&2
      # Repair only the known emulator transport, not its guest or framework.
      adb_stage framework-reconnect 5 -s "$framework_serial" reconnect > smoke/framework-reconnect.txt 2>&1 || return 1
      probe_failures=0
      stable=0
      previous=""
      continue
    fi
    if test "$probe_failures" -ge 3; then
      printf '%s readiness abort: ADB framework probe failed %s consecutive times (exit=%s); preserving diagnostic output\n' "$(date -u +%FT%TZ)" "$probe_failures" "$probe_status" | tee -a smoke/readiness.txt >&2
      printf '%s attempt=%s stable=%s boot_changed=%s probe_exit=%s boot_id=%s system_server=%s surfaceflinger=%s\n' "$(date -u +%FT%TZ)" "$attempt" "$stable" "$boot_changed" "$probe_status" "$current_boot_id" "$system_server_pids" "$surfaceflinger_pids" | tee -a smoke/readiness.txt >&2
      return 1
    fi
    if test "$unready_attempts" -ge 15; then
      printf '%s readiness abort: framework boot id or system_server/surfaceflinger PIDs stayed unavailable for %s attempts; preserving diagnostic output\n' "$(date -u +%FT%TZ)" "$unready_attempts" | tee -a smoke/readiness.txt >&2
      printf '%s attempt=%s stable=%s boot_changed=%s probe_exit=%s boot_id=%s system_server=%s surfaceflinger=%s\n' "$(date -u +%FT%TZ)" "$attempt" "$stable" "$boot_changed" "$probe_status" "$current_boot_id" "$system_server_pids" "$surfaceflinger_pids" | tee -a smoke/readiness.txt >&2
      return 1
    fi
    if test "$probe_status" = 0 && test "$boot_changed" = 1 &&
       [[ "$current_boot_id" =~ ^[0-9a-fA-F-]{36}$ ]] && test -n "$system_server_pids" && test -n "$surfaceflinger_pids" && test "$current" = "$previous" &&
       test "$(ADB_OUTER_TIMEOUT=1 timeout --kill-after=5 5 adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 &&
       ADB_OUTER_TIMEOUT=1 timeout --kill-after=5 5 adb shell cmd package list packages -f android 2>&1 | tr -d '\r' > smoke/package-ready.txt &&
       grep -Eq '^package:/[^[:space:]=]+\.apk=android$' smoke/package-ready.txt; then
      stable=$((stable + 1))
    else
      stable=0
    fi
    previous="$current"
    printf '%s attempt=%s stable=%s boot_changed=%s probe_exit=%s boot_id=%s system_server=%s surfaceflinger=%s\n' "$(date -u +%FT%TZ)" "$attempt" "$stable" "$boot_changed" "$probe_status" "$current_boot_id" "$system_server_pids" "$surfaceflinger_pids" | tee -a smoke/readiness.txt >&2
    if test "$stable" -ge 15; then break; fi
    sleep 2
  done
  test "$stable" -ge 15
}
# Large native framebuffer permits the phone-density fixture; all other tests keep the original canvas.
verify_display_baseline() {
  local phase=$1
  adb_stage display-size-state 15 shell wm size | tr -d '\r' > "smoke/display-size-$phase.txt"
  adb_stage display-density-state 15 shell wm density | tr -d '\r' > "smoke/display-density-$phase.txt"
  grep -Fx 'Physical size: 1216x2432' "smoke/display-size-$phase.txt"
  grep -Fx 'Override size: 320x640' "smoke/display-size-$phase.txt"
  awk '/Physical density:/ {density=$NF} /Override density:/ {density=$NF} END {exit density != 160}' "smoke/display-density-$phase.txt"
}
# Preserve first-boot crashes before isolating the launcher from display changes.
adb_stage logcat-before 20 logcat -d -b all > smoke/logcat-before.txt
check_preinstall_crashes first-boot smoke/logcat-before.txt
if test "$api" = 26; then
  adb_stage home-fixture 25 shell sh > smoke/launcher-fixture.txt <<'HOMEPREP'
set -e
package=$(cmd package list packages -s -f com.google.android.apps.nexuslauncher | tr -d '\r')
printf '%s\n' "$package"
test "$package" = 'package:/system/priv-app/NexusLauncherPrebuilt/NexusLauncherPrebuilt.apk=com.google.android.apps.nexuslauncher'
park=$(am start -W -a android.settings.SETTINGS | tr -d '\r')
printf '%s\n' "$park"
printf '%s\n' "$park" | grep -Fx 'Status: ok'
printf '%s\n' "$park" | grep -E '^Activity: com\.android\.settings/'
# The preloaded notification listener otherwise rebinds immediately after force-stop.
# Isolate only that launcher listener in this disposable emulator, not the package.
listeners=$(settings --user 0 get secure enabled_notification_listeners)
listeners=$(printf '%s' "$listeners" | tr -d '\r')
printf 'notification_listeners_before=%s\n' "$listeners"
retained=""
removed=0
if test "$listeners" != null && test -n "$listeners"; then
  remaining=$listeners
  while test -n "$remaining"; do
    component=${remaining%%:*}
    if test "$remaining" = "$component"; then remaining=""; else remaining=${remaining#*:}; fi
    case "$component" in
      com.google.android.apps.nexuslauncher/com.android.launcher3.notification.NotificationListener)
        removed=$((removed + 1)) ;;
      com.google.android.apps.nexuslauncher/*) exit 1 ;;
      *) if test -n "$retained"; then retained=$retained:$component; else retained=$component; fi ;;
    esac
  done
fi
if test "$removed" -gt 0; then
  settings --user 0 put secure enabled_notification_listeners "$retained"
  actual=$(settings --user 0 get secure enabled_notification_listeners)
  actual=$(printf '%s' "$actual" | tr -d '\r')
  test "$actual" = "$retained"
fi
listener_clear=false
for poll in 1 2 3 4 5 6 7 8 9 10; do
  notification=$(dumpsys notification --package com.google.android.apps.nexuslauncher)
  printf '%s\n' "$notification"
  printf '%s\n' "$notification" | grep -Fx '  Notification listeners:'
  printf '%s\n' "$notification" | grep -Eq '^    All notification listeners \([0-9]+\) enabled for current profiles:$'
  printf '%s\n' "$notification" | grep -Eq '^    Live notification listeners \([0-9]+\):$'
  if ! printf '%s\n' "$notification" | grep -Fq 'ComponentInfo{com.google.android.apps.nexuslauncher/'; then
    listener_clear=true
    break
  fi
  if test "$poll" -lt 10; then sleep 1; fi
done
test "$listener_clear" = true
am force-stop --user 0 com.google.android.apps.nexuslauncher
stopped=$(dumpsys package com.google.android.apps.nexuslauncher)
printf '%s\n' "$stopped"
printf '%s\n' "$stopped" | grep -E '^[[:space:]]*User 0:.*stopped=true([[:space:]]|$)'
HOMEPREP
fi
adb_stage display-size 15 shell wm size 320x640
adb_stage display-density 15 shell wm density 160
verify_display_baseline before
adb_stage memory 15 shell cat /proc/meminfo > smoke/memory-start.txt
if test -n "${EMULATOR_RAM_MB:-}"; then
  awk -v expected="$EMULATOR_RAM_MB" '/^MemTotal:/ {found=1; if ($2 < expected * 1024 * 0.9) exit 1} END {if (!found) exit 1}' smoke/memory-start.txt
fi
# API26 preloads launcher/IME at the native tablet size. Reboot once with the
# persisted logical phone size so their process-local resources start there.
# Check and retain the first boot's crashes before any restart can remove them.
if test "$api" = 26; then
  cp smoke/logcat-before.txt smoke/logcat-first-boot.txt
  # Isolate the image's unrelated RCS startup before reboot; never erase its crashes.
  adb_stage rcs-fixture-emulator 15 shell getprop ro.kernel.qemu | tr -d '\r' > smoke/rcs-fixture-emulator.txt
  test "$(cat smoke/rcs-fixture-emulator.txt)" = 1
  adb_stage rcs-fixture-state 15 shell cmd package list packages -s -f com.google.android.apps.messaging | tr -d '\r' > smoke/rcs-fixture-before.txt
  if test -s smoke/rcs-fixture-before.txt; then
    grep -Eq '^package:/[^[:space:]=]+\.apk=com\.google\.android\.apps\.messaging$' smoke/rcs-fixture-before.txt
    test "$(wc -l < smoke/rcs-fixture-before.txt)" -eq 1
    # Stop the default-SMS receiver before disabling provider metadata it may be loading.
    adb_stage rcs-fixture-stop 15 shell cmd activity force-stop --user 0 com.google.android.apps.messaging > smoke/rcs-fixture-stop.txt
    adb_stage rcs-fixture-stopped 15 shell dumpsys package com.google.android.apps.messaging > smoke/rcs-fixture-stopped.txt
    grep -Eq '^[[:space:]]*User 0:.* stopped=true([[:space:]]|$)' smoke/rcs-fixture-stopped.txt
    # Android 8.0 IPackageManager transaction 91 is setApplicationEnabledSetting.
    # Use the native client to avoid pm app_process Binder threads racing System.exit.
    adb_stage rcs-fixture-disable 15 shell service call package 91 s16 com.google.android.apps.messaging i32 3 i32 0 i32 0 s16 shell:2000 > smoke/rcs-fixture-disable.txt
    adb_stage rcs-fixture-disabled 15 shell cmd package list packages -d --user 0 com.google.android.apps.messaging | tr -d '\r' > smoke/rcs-fixture-disabled.txt
    test "$(cat smoke/rcs-fixture-disabled.txt)" = 'package:com.google.android.apps.messaging'
  fi
  adb_stage video-fixture-state 15 shell cmd package list packages -s -f com.google.android.videos | tr -d '\r' > smoke/video-fixture-before.txt
  if test -s smoke/video-fixture-before.txt; then
    grep -Fx 'package:/system/app/Videos/Videos.apk=com.google.android.videos' smoke/video-fixture-before.txt
    test "$(wc -l < smoke/video-fixture-before.txt)" -eq 1
    adb_stage video-fixture-disable 15 shell service call package 91 s16 com.google.android.videos i32 3 i32 0 i32 0 s16 shell:2000 > smoke/video-fixture-disable.txt
    adb_stage video-fixture-disabled 15 shell cmd package list packages -d --user 0 com.google.android.videos | tr -d '\r' > smoke/video-fixture-disabled.txt
    test "$(cat smoke/video-fixture-disabled.txt)" = 'package:com.google.android.videos'
  fi
  adb_stage gmail-fixture-state 15 shell cmd package list packages -s -f com.google.android.gm | tr -d '\r' > smoke/gmail-fixture-query.txt
  awk -F= '$NF == "com.google.android.gm"' smoke/gmail-fixture-query.txt > smoke/gmail-fixture-before.txt
  if test -s smoke/gmail-fixture-before.txt; then
    grep -Fx 'package:/system/app/PrebuiltGmail/PrebuiltGmail.apk=com.google.android.gm' smoke/gmail-fixture-before.txt
    test "$(wc -l < smoke/gmail-fixture-before.txt)" -eq 1
    # API26 cancels jobs through the asynchronous PACKAGE_RESTARTED receiver.
    # Drain that cancellation before the final stop: a queued job can restart Gmail
    # between the first stop and delivery of its cancellation broadcast.
    adb_stage gmail-fixture-jobs-stop 15 shell cmd activity force-stop --user 0 com.google.android.gm > smoke/gmail-fixture-jobs-stop.txt
    adb_stage gmail-fixture-jobs-drained 180 shell cmd activity wait-for-broadcast-idle | tr -d '\r' > smoke/gmail-fixture-jobs-drained.txt
    grep -Fx 'All broadcast queues are idle!' smoke/gmail-fixture-jobs-drained.txt
    # Content providers can also wake Gmail between the last stop and its readback.
    # Retry that exact transient state only; unknown user state or live jobs still fail closed.
    gmail_stopped=false
    for gmail_stop_attempt in {1..3}; do
      adb_stage gmail-fixture-stop 15 shell cmd activity force-stop --user 0 com.google.android.gm > smoke/gmail-fixture-stop.txt
      adb_stage gmail-fixture-stop-drained 180 shell cmd activity wait-for-broadcast-idle | tr -d '\r' > smoke/gmail-fixture-stop-drained.txt
      grep -Fx 'All broadcast queues are idle!' smoke/gmail-fixture-stop-drained.txt
      # Cancellation removes registered/pending jobs synchronously; active service
      # teardown can finish later. Inspect live entries, not historical tracker rows.
      gmail_jobs_clear=false
      for gmail_job_poll in {1..10}; do
        adb_stage gmail-fixture-jobs 15 shell dumpsys jobscheduler | tr -d '\r' > smoke/gmail-fixture-jobs.txt
        grep -Eq '^Registered [0-9]+ jobs:' smoke/gmail-fixture-jobs.txt
        grep -Fx 'Pending queue:' smoke/gmail-fixture-jobs.txt
        grep -Fx 'Active jobs:' smoke/gmail-fixture-jobs.txt
        if ! grep -Eq '^[[:space:]]*(JOB #[^:]+:|Pending #[0-9]+:|Slot #[0-9]+:).*[[:space:]]com\.google\.android\.gm/' smoke/gmail-fixture-jobs.txt; then
          gmail_jobs_clear=true
          break
        fi
        if test "$gmail_job_poll" -lt 10; then sleep 1; fi
      done
      test "$gmail_jobs_clear" = true
      adb_stage gmail-fixture-stopped 15 shell dumpsys package com.google.android.gm > smoke/gmail-fixture-stopped.txt
      if grep -Eq '^[[:space:]]*User 0:.* stopped=true([[:space:]]|$)' smoke/gmail-fixture-stopped.txt; then
        gmail_stopped=true
        break
      fi
      grep -Eq '^[[:space:]]*User 0:.* stopped=false([[:space:]]|$)' smoke/gmail-fixture-stopped.txt
    done
    test "$gmail_stopped" = true
    adb_stage gmail-fixture-disable 15 shell service call package 91 s16 com.google.android.gm i32 3 i32 0 i32 0 s16 shell:2000 > smoke/gmail-fixture-disable.txt
    adb_stage gmail-fixture-disabled 15 shell cmd package list packages -d --user 0 com.google.android.gm | tr -d '\r' > smoke/gmail-fixture-disabled.txt
    test "$(cat smoke/gmail-fixture-disabled.txt)" = 'package:com.google.android.gm'
  fi
  previous_boot_id=$(adb_stage boot-id 15 shell cat /proc/sys/kernel/random/boot_id | tr -d '\r')
  [[ "$previous_boot_id" =~ ^[0-9a-fA-F-]{36}$ ]]
  adb_stage logcat-pre-reboot 20 logcat -d -b all > smoke/logcat-pre-reboot.txt
  check_preinstall_crashes pre-reboot smoke/logcat-pre-reboot.txt
  adb_stage framework-serial 5 get-serialno | tr -d '\r' > smoke/framework-serial.txt
  framework_serial=$(cat smoke/framework-serial.txt)
  [[ "$framework_serial" =~ ^emulator-[0-9]+$ ]]
  adb_stage display-reboot 30 reboot
  adb_stage display-device 60 wait-for-device
fi
wait_for_framework_ready
verify_display_baseline before
adb_stage ime-restored 15 shell settings get secure default_input_method > smoke/ime-default-restored.txt
cmp smoke/ime-default-before.txt smoke/ime-default-restored.txt
# Keep the original image/default identity above; select one explicit real IME
# fixture before tests, never as a retry after a keyboard or focus failure.
if test "$api" = 26; then
  fixture_ime=jp.co.omronsoft.openwnn/.OpenWnnJAJP
  adb_stage ime-enabled-before 15 shell settings get secure enabled_input_methods > smoke/ime-enabled-before.txt
  adb_stage ime-fixture-path 15 shell cmd package list packages -f jp.co.omronsoft.openwnn | tr -d '\r' > smoke/ime-fixture-path.txt
  grep -Fx 'package:/system/app/OpenWnn/OpenWnn.apk=jp.co.omronsoft.openwnn' smoke/ime-fixture-path.txt
  adb_stage ime-fixture-enable 15 shell ime enable "$fixture_ime" > smoke/ime-fixture-enable.txt
  adb_stage ime-fixture-set 15 shell ime set "$fixture_ime" > smoke/ime-fixture-set.txt
  adb_stage ime-enabled-selected 15 shell settings get secure enabled_input_methods > smoke/ime-enabled-selected.txt
  adb_stage ime-selected 15 shell settings get secure default_input_method > smoke/ime-fixture-selected.txt
  test "$(tr -d '\r\n' < smoke/ime-fixture-selected.txt)" = "$fixture_ime"
  python3 - <<'PYIME'
from pathlib import Path

def enabled(name):
    return {entry for entry in Path("smoke/" + name).read_text().strip().split(":") if entry}

before = enabled("ime-enabled-before.txt")
after = enabled("ime-enabled-selected.txt")
fixture = "jp.co.omronsoft.openwnn/.OpenWnnJAJP"
assert before and before <= after, "Original enabled IMEs changed"
assert {entry.split(";")[0] for entry in after} - {entry.split(";")[0] for entry in before} <= {fixture}, "Unexpected added IME"
assert fixture in {entry.split(";")[0] for entry in after}, "Fixture IME not enabled"
PYIME
  adb_stage ime-fixture-package 15 shell dumpsys package jp.co.omronsoft.openwnn > smoke/ime-fixture-package.txt
fi
adb_stage webview-state 15 shell dumpsys webviewupdate | tr -d '\r' > smoke/webview.txt
provider=$(python3 - <<'PYWEBVIEW'
from pathlib import Path
import re
state = Path("smoke/webview.txt").read_text()
current = re.findall(r"^\s*Current WebView package \(name, version\): \(([\w.]+), [^)]+\)\s*$", state, re.M)
assert len(current) == 1, "WebView has no unique current provider"
for field, value in (("Any WebView package installed", "true"), ("WebView package dirty", "false")):
    assert re.findall(r"^\s*" + field + r": (\w+)\s*$", state, re.M) == [value], field
started = re.findall(r"^\s*Number of relros started: (\d+)\s*$", state, re.M)
finished = re.findall(r"^\s*Number of relros finished: (\d+)\s*$", state, re.M)
assert len(started) == len(finished) == 1 and started == finished, "WebView relro not ready"
print(current[0])
PYWEBVIEW
)
adb_stage webview-package 15 shell cmd package list packages -f "$provider" | tr -d '\r' > smoke/webview-package.txt
awk -F= -v package="$provider" '
  { path=$0; sub(/=[^=]*$/, "", path) }
  path ~ /^package:\/[^[:space:]]+\.apk$/ && $NF == package { found=1 }
  END { exit !found }
' smoke/webview-package.txt
adb_stage logcat-restored 20 logcat -d -b all > smoke/logcat-before.txt
check_preinstall_crashes restored smoke/logcat-before.txt
adb_stage install-app 120 install "$APK" 2>&1 | tee smoke/install.txt
adb_stage install-tests 120 install delivery/tests/platform-test.apk 2>&1 | tee smoke/test-install.txt
# Fresh emulator only: choose normal through the real UI. Do not seed app data or
# weaken the final post-instrumentation cold launch / chat accessibility checks.
if test -f app/src/androidTest/kotlin/app/daiyu/android/FirstChatModeTest.kt; then
  adb_stage first-chat-mode 120 shell am instrument -w -r -e freshMode true \
    -e class app.daiyu.android.FirstChatModeTest app.daiyu.android.test/androidx.test.runner.AndroidJUnitRunner |
    tee smoke/first-chat-mode.txt
  grep -Fq 'OK (2 tests)' smoke/first-chat-mode.txt
  grep -q '^INSTRUMENTATION_CODE: -1' smoke/first-chat-mode.txt
fi
if test "$expected" -gt 0; then
  if { test "$api" = 26 || test "$api" = 37; } && test "${SMOKE_MODE:-}" = smoke &&
      { test "${SMOKE_TEST_CLASSES:-}" = "app.daiyu.android.ui.screens.chat.conversation.DoubaoCallOverlayTest,app.daiyu.android.ui.screens.chat.conversation.DoubaoCallOrbPixelsTest,app.daiyu.android.ui.screens.chat.conversation.DoubaoCallOverlayZeroDurationTest" ||
        test "${SMOKE_TEST_CLASSES:-}" = "app.daiyu.android.ui.screens.chat.conversation.DoubaoCallOverlayTest,app.daiyu.android.ui.screens.chat.conversation.DoubaoCallOrbPixelsTest,app.daiyu.android.ui.screens.chat.conversation.DoubaoCallOverlayZeroDurationTest,app.daiyu.android.ControllerReasoningFreezeTest" ||
        test "${SMOKE_TEST_CLASSES:-}" = "app.daiyu.android.ui.screens.chat.conversation.DoubaoCallOverlayTest,app.daiyu.android.ui.screens.chat.conversation.DoubaoCallOrbPixelsTest,app.daiyu.android.ui.screens.chat.conversation.DoubaoCallOverlayZeroDurationTest,app.daiyu.android.ControllerReasoningFreezeTest,app.daiyu.android.storage.ConversationModelBindingDatabaseTest" ||
        test "${SMOKE_TEST_CLASSES:-}" = "app.daiyu.android.VoiceCallFloatingWindowTest,app.daiyu.android.ui.screens.chat.conversation.DoubaoCallOverlayTest,app.daiyu.android.ui.screens.chat.conversation.DoubaoCallOrbPixelsTest,app.daiyu.android.ui.screens.chat.conversation.DoubaoCallOverlayZeroDurationTest,app.daiyu.android.ControllerReasoningFreezeTest,app.daiyu.android.storage.ConversationModelBindingDatabaseTest" ||
        test "${SMOKE_TEST_CLASSES:-}" = "app.daiyu.android.VoiceCallFloatingWindowTest"; }; then
    call_clock_previous=$(adb_stage call-clock-previous 15 shell settings get global sysui_demo_allowed | tr -d '\r')
    [[ "$call_clock_previous" =~ ^(null|0|1)$ ]]
    call_clock_demo=1
    adb_stage call-clock-enable 15 shell settings put global sysui_demo_allowed 1 > smoke/call-clock-enable.txt
    adb_stage call-clock-enter 15 shell am broadcast --receiver-foreground -a com.android.systemui.demo --es command enter > smoke/call-clock-enter.txt
    adb_stage call-clock-freeze 15 shell am broadcast --receiver-foreground -a com.android.systemui.demo --es command clock --es hhmm 1200 > smoke/call-clock-freeze.txt
    printf 'API=%s\nSystemUI clock=1200\nprevious_demo_allowed=%s\n' "$api" "$call_clock_previous" > smoke/call-clock-fixture.txt
  fi
  instrumentation_options=()
  if test "$instrumentation_mode" = candidate; then
    instrumentation_options=(-e timeout_msec 180000)
  fi
  if [[ ${SMOKE_DIAGNOSTIC:-} == true ]]; then diagnostic_motion_start; fi
  adb_stage instrumentation "$instrumentation_budget" shell am instrument -w -r "${instrumentation_options[@]}" -e class "$test_classes" app.daiyu.android.test/androidx.test.runner.AndroidJUnitRunner |
    tee smoke/platform-tests.txt
  if [[ ${SMOKE_DIAGNOSTIC:-} == true ]]; then diagnostic_motion_stop; fi
  result_options=()
  if test -n "${SMOKE_TEST_METHOD:-}"; then
    result_options=(--expected-target "$test_classes")
  fi
  python3 "$SCRIPT_DIR/acceptance/instrumentation_result.py" "${result_options[@]}" \
    --output smoke/platform-tests.txt --expected-tests "$expected" \
    > smoke/instrumentation-result.json
  if [[ ",$test_classes," == *",app.daiyu.android.SettingsChromeActivityTest,"* ]]; then
    adb_stage settings-previews 30 pull /sdcard/Android/data/app.daiyu.android/files/settings-ui smoke/settings-ui
  fi
  python3 - <<'PYSELECTION'
from pathlib import Path
import hashlib, json
path = Path("smoke/selection.json")
selection = json.loads(path.read_text())
output = Path("smoke/platform-tests.txt")
selection.update(status="completed", instrumentation=dict(
    path=output.name, sha256=hashlib.sha256(output.read_bytes()).hexdigest()))
path.write_text(json.dumps(selection, sort_keys=True) + "\n")
PYSELECTION
else
  printf '%s skip phase=instrumentation reason=filtered-empty-shard\n' "$(date -u +%FT%TZ)" | tee -a smoke/stages.txt >&3
fi
if test "$api" = 26; then
  adb_stage ime-fixture-after 15 shell settings get secure default_input_method > smoke/ime-fixture-after.txt
  cmp smoke/ime-fixture-selected.txt smoke/ime-fixture-after.txt
  adb_stage ime-enabled-after 15 shell settings get secure enabled_input_methods > smoke/ime-enabled-after.txt
  cmp smoke/ime-enabled-selected.txt smoke/ime-enabled-after.txt
fi
verify_display_baseline after
adb_stage packages 20 shell cmd package list packages > smoke/packages.txt
# Verify a fresh application launch, independent of instrumentation Activity state.
adb_stage launch 30 shell am start -S -W -n app.daiyu.android/.MainActivity > smoke/start.txt 2>&1
cat smoke/start.txt
grep -q 'Status: ok' smoke/start.txt
chat_ready() {
  python3 - <<'PYUI'
from pathlib import Path
import sys
import xml.etree.ElementTree as ET
try:
    root = ET.parse(Path('smoke/boot.xml')).getroot()
except (OSError, ET.ParseError):
    sys.exit(1)
nodes = [n for n in root.iter('node') if n.get('package') == 'app.daiyu.android']
descriptions = {n.get('content-desc') for n in nodes}
ready = root.tag == 'hierarchy' and {'打开侧边栏', '更多', '发送'} <= descriptions and any(
    n.get('class') == 'android.widget.EditText' for n in nodes)
sys.exit(0 if ready else 1)
PYUI
}
ready=0
for attempt in $(seq 1 20); do
  remote_xml="/sdcard/daiyu-boot-${attempt}.xml"
  rm -f smoke/boot.xml
  if adb_stage ui-dump 10 shell uiautomator dump "$remote_xml" >/dev/null 2>&1 &&
     adb_stage ui-pull 10 pull "$remote_xml" smoke/boot.xml >/dev/null 2>&1 &&
     chat_ready; then
    ready=1
    break
  fi
  sleep 1
done
test "$ready" = 1
adb_stage activity 20 shell dumpsys activity activities > smoke/activity.txt
adb_stage logcat 20 logcat -d -b all > smoke/logcat.txt
if grep -Eq 'FATAL EXCEPTION|Fatal signal [0-9]+|GL errors!' smoke/logcat.txt; then exit 1; fi
if test "$api" -ge 36; then
  adb_stage screenshot 20 emu screenrecord screenshot "$(pwd)/smoke"
  screenshot=$(find smoke -maxdepth 1 -name 'Screenshot_*.png' -print -quit)
  test -n "$screenshot"
  mv "$screenshot" smoke/启动.png
else
  adb_stage screenshot 20 exec-out screencap -p > smoke/启动.png
fi
python3 - <<'PYPNG'
from pathlib import Path
assert Path('smoke/启动.png').read_bytes().startswith(b'\x89PNG\r\n\x1a\n'), 'Invalid screenshot evidence'
PYPNG

if test "${SMOKE_MODE:-}" = daily; then
  python3 "$SCRIPT_DIR/daily_release.py" result --directory delivery
fi
