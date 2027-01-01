"""Production entry-point contracts; timing/storage behavior has real JVM tests."""
from pathlib import Path
import re
import unittest
ROOT = Path(__file__).resolve().parents[1]
APP = ROOT / "app/src/main/kotlin/app/daiyu/android"

class PageFrameLoggingContract(unittest.TestCase):
    def test_activity_installs_once_before_composition(self):
        source = (APP / "MainActivity.kt").read_text()
        self.assertEqual(1, source.count("WindowFramePerformance.install(this, controller.diagnostics)"))
        self.assertLess(source.index("WindowFramePerformance.install"), source.index("        setContent {"))

    def test_all_static_main_routes_are_privacy_safe_labels(self):
        source = (APP / "MainActivity.kt").read_text()
        routes = set(re.findall(r'retainedPage(?:State)?\s*=\s*"([a-z][a-z-]+)"', source))
        policy = (APP / "diagnostics/FramePerformanceLog.kt").read_text().split("    fun part")[0]
        for route in routes:
            self.assertIn('"' + route + '"', policy)

    def test_nested_route_not_animation_content_is_reported(self):
        source = (APP / "ui/navigation/PageBackGestures.kt").read_text()
        self.assertIn("ObservePageFrames(visualRouteKey)", source)
        self.assertNotIn("ObservePageFrames(contentKey)", source)

    def test_shared_scaffolds_register_content_without_title_logging(self):
        source = (APP / "ui/components/MiuixScaffoldPage.kt").read_text()
        self.assertEqual(2, source.count('ObserveFrameContext("screen", title)'))
        policy = (APP / "diagnostics/PerformanceScreenNames.kt").read_text()
        self.assertIn('title.takeIf { it in names } ?: "detail"', policy)

    def test_all_third_party_dialog_content_paths_register_real_windows(self):
        for path in APP.rglob("*.kt"):
            source = path.read_text()
            if re.search(r"\bWindowDialog\(", source):
                self.assertIn("ObserveDialogFrames(", source, str(path.relative_to(APP)))
        for name in ("DialogMotion.kt", "PreviewDialog.kt"):
            self.assertIn("ObserveDialogFrames(", (APP / "ui/components" / name).read_text())
        self.assertIn("watchNative", (APP / "ui/components/NativeDialogMotion.kt").read_text())

    def test_listener_has_background_handler_and_real_window_metrics(self):
        source = (APP / "diagnostics/WindowFramePerformance.kt").read_text()
        self.assertIn('HandlerThread("daiyu-frame-metrics")', source)
        self.assertIn("addOnFrameMetricsAvailableListener(session.listener, target)", source)
        self.assertIn("removeOnFrameMetricsAvailableListener(session.listener)", source)
        self.assertIn("FrameMetrics.INTENDED_VSYNC_TIMESTAMP", source)
        self.assertIn("Build.VERSION.SDK_INT >= 31", source)
        self.assertIn("done.await(5, TimeUnit.SECONDS)", source)
        self.assertNotIn("Log.d(", source)
        self.assertNotIn("window.title", source)

    def test_chat_scroll_probe_is_bounded_and_does_not_read_accessibility_nodes(self):
        source = (APP / "diagnostics/WindowFramePerformance.kt").read_text()
        probe = source.split("private fun scrollProbe", 1)[1].split("internal fun requestPopup", 1)[0]
        self.assertIn("log.captureEpoch() ?: return", probe)
        self.assertIn("var remaining = 12", probe)
        for counter in ("accessibility_enabled", "touch_exploration", "accessibility_stack"):
            self.assertIn(f'"{counter}"', probe)
        self.assertNotIn("rootInActiveWindow", probe)
        self.assertNotIn("getEnabledAccessibilityServiceList", probe)

    def test_history_scroll_records_counts_and_separate_page_apply_time(self):
        source = (APP / "ui/screens/chat/conversation/ChatMessageList.kt").read_text()
        probe = source.split("// Use a coarse timer", 1)[1].split("// Keep a single motion", 1)[0]
        self.assertIn("listState.isScrollInProgress", probe)
        self.assertIn("while (app.daiyu.android.diagnostics.ChatGeometryTrace.active)", probe)
        self.assertIn("delay(250)", probe)
        for counter in ("plain_rows", "image_rows", "video_rows", "workflow_rows", "reasoning_rows"):
            self.assertIn(f'"{counter}"', probe)
        hydration = (APP / 'MainActivity.kt').read_text()
        for counter in ('history_display_prepared', 'disk_hit', 'elapsed_us', 'display_bytes'):
            self.assertIn(f'"{counter}"', hydration)

    def test_writer_is_bounded_and_capture_does_not_take_file_lock(self):
        source = (APP / "diagnostics/FramePerformanceLog.kt").read_text()
        self.assertIn("ArrayBlockingQueue(8)", source)
        capture = source.split("    fun captureEpoch()", 1)[1].split("    fun append", 1)[0]
        self.assertNotIn("synchronized", capture)
        self.assertIn("synchronized(fileLock)", source)
        self.assertIn('"corrupt_rows_skipped"', source)
        self.assertIn('"queue_dropped_windows"', source)

    def test_settings_keeps_existing_switch_and_single_json_export(self):
        source = (APP / "ui/screens/settings/SettingsDiagnosticsHost.kt").read_text()
        self.assertIn('CreateDocument("application/json")', source)
        self.assertIn('picker.launch("daiyu-diagnostics.json")', source)
        self.assertIn('store.exportDocument(context.cacheDir,', source)
        self.assertIn('openInputStream(uri)', source)
        document = (APP / 'diagnostics/DiagnosticDocument.kt').read_text()
        self.assertLess(document.index('writeSnapshot(sink)'), document.index('output().use'))
        self.assertLess(document.index('output().use'), document.index('readBack().use'))
        self.assertIn('check(buffer[i] == mirror[i])', document)
        self.assertIn('check(source.read() == -1)', document)
        store = (APP / "diagnostics/DiagnosticLogStore.kt").read_text()
        self.assertIn('.put("frame_performance", frames.export())', store)
        self.assertIn('frames.setEnabled(enabled)', store)
        self.assertIn('frames.clear()', store)

    def test_diagnostic_export_dismisses_picker_ime_on_focused_return_only(self):
        source = (APP / "ui/screens/settings/SettingsDiagnosticsHost.kt").read_text()
        result = source.split('CreateDocument("application/json")', 1)[1].split('LaunchedEffect', 1)[0]
        self.assertIn('if (pickerPending && !pickerRetired && current())', result)
        self.assertIn('hidePickerImeOnReturn = uri?.scheme == "content"', result)
        hide = source.split('LaunchedEffect(pickerReturned, resumed, windowFocused, view)', 1)[1]
        hide, write = hide.split('LaunchedEffect(pendingUri, resumed)', 1)
        self.assertIn('pickerReturned && resumed && windowFocused && view.hasWindowFocus()', hide)
        self.assertIn('pickerReturned = true', result)
        self.assertLess(hide.index('pickerSoftInput.restore()'), hide.index('requestDiagnosticPickerImeHide(view, scope)'))
        self.assertIn('if (shouldHide && admitted())', hide)
        self.assertLess(hide.index('hidePickerImeOnReturn = false'), hide.index('requestDiagnosticPickerImeHide(view, scope)'))
        self.assertNotIn('windowFocused', write)
        self.assertIn('hidePickerImeOnReturn = false', write.split('retirePicker = {', 1)[1])

    def test_picker_window_policy_is_armed_before_launch_and_released_on_abandon(self):
        source = (APP / "ui/screens/settings/SettingsDiagnosticsHost.kt").read_text()
        launch, retire = source.split('export = {', 1)[1].split('retirePicker = {', 1)
        self.assertLess(launch.index('pickerSoftInput.arm(view)'), launch.index('picker.launch('))
        self.assertIn('pickerSoftInput.restore()', launch.split('catch (_: Exception)', 1)[1])
        self.assertIn('pickerSoftInput.restore()', retire)
        self.assertIn('onDispose { pickerSoftInput.restore() }', source)
        guard = (APP / "ui/screens/settings/DiagnosticPickerImeTrace.kt").read_text()
        self.assertIn('if (previousState == LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN) return', guard)
        self.assertIn('if ((mode and LayoutParams.SOFT_INPUT_MASK_STATE) != LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN) return', guard)
        self.assertIn('(mode and LayoutParams.SOFT_INPUT_MASK_STATE.inv()) or previousState', guard)

    def test_diagnostic_picker_hides_only_after_visible_ime_control_handoff(self):
        trace = (APP / "ui/screens/settings/DiagnosticPickerImeTrace.kt").read_text()
        wait, rest = trace.split('while (stillCurrent() && view.isAttachedToWindow && view.hasWindowFocus()) {', 1)
        gate, rest = rest.split('if (!requested && elapsed <= PICKER_IME_HANDOFF_MS && imeVisible && (controller == null || control == true)) {', 1)
        self.assertNotIn('hideManagedInputIme(view)', wait + gate)
        action, after = rest.split('val tracing = traceActive()', 1)
        self.assertLess(action.index('requested = true'), action.index('controller.hide(WindowInsetsCompat.Type.ime())'))
        self.assertIn('else hideManagedInputIme(view)', action)
        self.assertNotIn('hideManagedInputIme', after)
        self.assertIn('elapsed >= PICKER_IME_HANDOFF_MS', after)
        self.assertIn('if (traceActive()) RuntimeDiagnostics.event', action)
        self.assertIn('RuntimeDiagnostics.currentEpoch() == epoch', wait)
        self.assertIn('finally {\n            controller?.removeOnControllableInsetsChangedListener(listener)', after)

    def test_diagnostic_picker_observation_is_retained(self):
        runtime = (APP / "diagnostics/RuntimeDiagnostics.kt").read_text()
        self.assertIn('appendRetainedRow(DIAGNOSTIC_PICKER_IME, row, limit = DIAGNOSTIC_PICKER_IME_LIMIT)', runtime)
        self.assertIn('DIAGNOSTIC_PICKER_IME_LIMIT = 32', runtime)

    def test_login_and_attachment_have_independent_activity_capture(self):
        for path, page in (("model/oauth/CodexLoginActivity.kt", "oauth-login"),
                           ("attachments/OpenAttachmentActivity.kt", "attachment-receive")):
            source = (APP / path).read_text()
            self.assertIn("WindowFramePerformance.install(this,", source)
            self.assertIn('"' + page + '"', source)
        collector = (APP / "diagnostics/WindowFramePerformance.kt").read_text()
        self.assertIn("registerCapture(host, flushHook)", collector)
        self.assertIn("unregisterCapture(this@WindowFramePerformance)", collector)

    def test_discrete_nonroute_contexts_are_connected(self):
        checks = {
            "ui/screens/terminal/TerminalScreen.kt": ("terminal-mode", "terminal-session"),
            "ui/screens/settings/LinuxSettingsScreen.kt": ("linux-tab",),
            "browser/ported/ui/browser/BrowserSheet.kt": ("browser-tab", "browser-panel"),
            "ui/screens/settings/ProviderManagementRoute.kt": ("provider-tab",),
        }
        for path, tags in checks.items():
            source = (APP / path).read_text()
            for tag in tags:
                self.assertIn('ObserveFrameContext("' + tag + '"', source)

if __name__ == "__main__":
    unittest.main()


class FrameMemoryEvidenceContract(unittest.TestCase):
    def test_capture_keeps_frame_memory_and_background_work_together(self):
        source = (APP / "diagnostics/WindowFramePerformance.kt").read_text()
        self.assertIn('if (kind == "main") FrameMemoryEvidence', source)
        self.assertLess(source.index("memory?.observe"), source.index("batch.add(epoch, page, frame)"))
        frame = (APP / "diagnostics/FramePerformanceLog.kt").read_text()
        self.assertIn('summary.put("memory_samples_by_frame", samples)', frame)
        self.assertIn('samples.put(JSONArray().put(index).put(it))', frame)

    def test_evidence_is_bounded_numeric_and_reports_counter_sampling_interval(self):
        source = (APP / "diagnostics/FrameMemoryEvidence.kt").read_text()
        for part in ('capacity: Int = 256', 'AtomicReferenceArray<Interval>',
                     'sample_start_ns', 'since_sample_end_ns', 'sample_ns', 'since_ns',
                     'beforeEnd <= from', 'now >= until', '1_000_000_000L',
                     '50_000_000L', '250_000_000L', '100_000_000L',
                     'observed_overlaps_count_sized_sum_open'):
            self.assertIn(part, source)
        for part in ('message.id', 'conversation.id', '.stackTrace', 'failure.message', 'url', 'readText('):
            self.assertNotIn(part, source)
