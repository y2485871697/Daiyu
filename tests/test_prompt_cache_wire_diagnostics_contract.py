"""Numeric cache observations must follow the actual frozen Messages POST, for both TTLs."""
from pathlib import Path
import unittest

R = Path(__file__).resolve().parents[1]
M = R / 'app/src/main/kotlin/app/daiyu/android/model'
T = R / 'app/src/test/kotlin/app/daiyu/android/model'


class PromptCacheWireDiagnosticsContractTest(unittest.TestCase):
    def test_trace_begins_after_final_body_and_send_means_body_completed(self):
        source = (M / 'MessagesModel.kt').read_text()
        tokens = ('request = DaiyuPromptCaching.apply(', 'val requestBytes = ImageRequestPreflight.prepare(',
                  'val cacheTrace = PromptCacheRequestTrace(request, settings.requestOptions.promptCacheRetention, requestBytes.size)',
                  'trace.promptCache = cacheTrace', 'conn.send(requestBytes, cancelled::get)', 'val status = conn.responseCode {',
                  'cacheTrace.sent()', 'cacheTrace.status(status)', 'if (status !in 200..299)',
                  'cacheTrace.close(cacheFailure)')
        cursor = 0
        for token in tokens:
            index = source.find(token, cursor)
            self.assertGreaterEqual(index, cursor, token)
            cursor = index + len(token)
        self.assertIn('cacheFailure = original', source)
        transport = (M / 'ModelHttpConnection.kt').read_text()
        self.assertIn('send(body.size.toLong()) { output -> body.use { it.writeTo(output, cancelled) } }', transport)

    def test_trace_distinguishes_both_ttls_missing_usage_and_zero_without_payloads(self):
        source = (M / 'PromptCacheRequestTrace.kt').read_text()
        for token in ('DaiyuPromptCacheRetention.FIVE_MINUTES -> Code.CACHE_POLICY_5M',
                      'DaiyuPromptCacheRetention.ONE_HOUR -> Code.CACHE_POLICY_1H',
                      'Code.CACHE_MARKERS_5M', 'Code.CACHE_MARKERS_1H', 'Code.CACHE_MARKERS_INVALID',
                      'Code.CACHE_USAGE', 'Code.CACHE_READ_TOKENS', 'Code.CACHE_CREATION_TOKENS',
                      'cached ?: -1L', 'creation ?: -1L', 'span.end(failure)'):
            self.assertIn(token, source)
        for token in ('apiKey', 'endpoint', '.toString()', 'getString("text")', 'headers'):
            self.assertNotIn(token, source)

    def test_usage_observation_precedes_terminal_validation_and_both_have_runtime_coverage(self):
        source = (M / 'MessagesStream.kt').read_text()
        self.assertIn('trace?.promptCache?.usage(input, cached, creation, value.optJSONObject("cache_creation"))', source)
        self.assertIn('trace?.promptCache?.messageStop(', source)
        self.assertIn('if (reason == null && id != null && blocks.values.all { it.stopped }', source)
        self.assertIn('it.wire.getString("type") in setOf("text", "thinking", "redacted_thinking")', source)
        self.assertIn('it.wire.getString("type") == "text" && it.wire.getString("text").isNotBlank()', source)
        for issue in ('MISSING_STOP_REASON', 'EMPTY_RESPONSE', 'UNCLOSED_BLOCK', 'TOOL_STOP_MISMATCH'):
            self.assertIn('ModelStreamIssue.' + issue, source)
        runtime = (T / 'PromptCacheRequestTraceTest.kt').read_text()
        self.assertIn('usageSurvivesRejectedTerminalAndMissingCountersAreDistinctFromReportedZero', runtime)
        self.assertIn('events.none { it is ModelEvent.Usage || it is ModelEvent.ToolReady || it is ModelEvent.TextFinal }', runtime)
        wire = (T / 'DaiyuPromptCacheWireTest.kt').read_text()
        self.assertIn('bothDurationsAreDiagnosedOnTheActualFailedPostWithoutChangingTheFrozenChoice', wire)
        self.assertIn('listOf(DaiyuPromptCacheRetention.FIVE_MINUTES, DaiyuPromptCacheRetention.ONE_HOUR)', wire)
        self.assertIn('capture(frozen.asModelSettings())', wire)

    def test_disclosure_row_and_switch_have_separate_actions_and_unsupported_pref_only_turns_off(self):
        screen = R / 'app/src/main/kotlin/app/daiyu/android/ui/screens/settings'
        editor = (screen / 'CatalogModelEditorDialog.kt').read_text()
        self.assertIn('nativeSupported || value.searchTools && value.preferNativeSearch', editor)
        self.assertIn('onRowClick = if (showNativeSearch) ({ searchExpanded = !searchExpanded })', editor)
        self.assertIn('if (nativeSupported || !it) value = value.copy(preferNativeSearch = it)', editor)
        row = (screen / 'SettingsUiComponents.kt').read_text()
        self.assertIn('onCheckedChange = if (onRowClick != null && !busy) onCheckedChange else null', row)
        self.assertIn('Modifier.testTag("$tag:toggle")', row)
        runtime = (R / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/settings/CatalogModelEditorLayoutTest.kt').read_text()
        self.assertIn('testUnsupportedProtocolOnlyRetainsTheEntryToTurnAnExistingNativePreferenceOff', runtime)
        self.assertIn('click(androidx.compose.ui.geometry.Offset(width * .25f, centerY))', runtime)


if __name__ == '__main__':
    unittest.main()
