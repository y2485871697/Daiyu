"""Keep protocol diagnostics bounded and preserve stopped content ownership."""
from pathlib import Path
import unittest
ROOT = Path(__file__).resolve().parents[1]
APP = ROOT / 'app/src/main/kotlin/app/daiyu/android'
CHAT = APP / 'ui/screens/chat/conversation'


class ResponsesProtocolDiagnosticsContract(unittest.TestCase):
    def test_decoder_reports_closed_stage_and_issue_without_payload_logging(self):
        source = (APP / 'model/ResponsesStream.kt').read_text()
        self.assertIn('trace?.streamStage = ModelStreamStage.JSON_ENVELOPE', source)
        self.assertIn('trace?.streamStage = when (type)', source)
        self.assertIn('ModelStreamStage.UNKNOWN_EVENT', source)
        self.assertIn('trace?.streamIssue = issue', source)
        for issue in ('TOOL_OUTPUT_ECHO', 'TOOL_DUPLICATE_ID', 'TOOL_UNCONFIRMED',
                      'TOOL_NAME_MISMATCH', 'TOOL_ARGUMENT_MISMATCH'):
            self.assertIn('ModelStreamIssue.' + issue, source)
        self.assertIn('if (failure !== deliveryFailure)', source)
        self.assertNotIn('RuntimeDiagnostics.', source)
        self.assertNotIn('Log.', source)
        self.assertNotIn('ChatGeometryTrace.', source)
        test = (ROOT / 'app/src/test/kotlin/app/daiyu/android/model/ResponsesProtocolCompatibilityTest.kt').read_text()
        self.assertIn('protocolDiagnosticsNameOnlyTheFixedEventStageAndRejectedCondition', test)
        self.assertIn('consumerFailureNeverBecomesAProviderProtocolDiagnostic', test)
        self.assertIn('assertFalse(transport.toString().contains(canary))', test)

    def test_headers_and_framing_limits_keep_strict_rejection(self):
        source = (APP / 'model/ResponsesModel.kt').read_text()
        self.assertEqual(2, source.count('trace.streamStage = ModelStreamStage.HTTP_HEADERS'))
        self.assertEqual(2, source.count('trace.streamIssue = ModelStreamIssue.CONTENT_TYPE'))
        sse = (APP / 'model/SseReader.kt').read_text()
        self.assertIn('frameLimit: Int = 1_048_576', sse)
        self.assertIn('lineLength == frameLimit', sse)
        stream = (APP / 'model/ResponsesStream.kt').read_text()
        self.assertIn('frameLimit = if (imageOutput != null) ResponsesImageOutput.FRAME_LIMIT else 1_048_576', stream)
        self.assertIn('data.length == frameLimit', sse)
        self.assertLess(sse.index('data.length == frameLimit'), sse.index('data.append(c)'))
        self.assertIn(r"if (pending) appendData('\n')", sse)
        self.assertIn("lineLength != DATA.length || c != ' '", sse)
        self.assertNotIn('.substring(', sse)
        self.assertNotIn('.removeSuffix(', sse)
        self.assertEqual(2, sse.count('ModelStreamStage.SSE_FRAME'))
        self.assertIn('ModelFailure.INCOMPLETE, transportInterrupted = true', sse)

    def test_jump_diagnostics_use_real_draw_coordinates_without_business_identifiers(self):
        for path, event in [('ChatTimelineDivider.kt', 'timeline_notice_draw'),
                            ('ReconnectedAssistantTurn.kt', 'reconnect_parts_draw')]:
            source = (CHAT / path).read_text()
            trace = source.split(f'.record("{event}",', 1)[1].split('}', 1)[0]
            self.assertIn('"owner" to traceOwner', trace)
            self.assertNotIn('"label"', trace)
            self.assertNotIn('"id"', trace)
            self.assertNotIn('"text"', trace)
            self.assertIn('drawContent()', source)
            self.assertIn('positionInWindow()', source)
            self.assertIn(f'event == "{event}"', (APP / 'diagnostics/ChatGeometryTrace.kt').read_text())


    def test_tool_confirmation_stays_strict_and_distinguishes_missing_conflicting_and_echoed_items(self):
        source = (APP / 'model/ResponsesStream.kt').read_text()
        self.assertIn('calls.forEach { (id, value) -> confirmCall(value, confirmed[id]) }', source)
        self.assertIn('confirmed.put(value.id.value, value) == null', source)
        self.assertIn('sameJson(MessagesRequest.jsonObject(expected.arguments), MessagesRequest.jsonObject(confirmed.arguments))', source)
        test = (ROOT / 'app/src/test/kotlin/app/daiyu/android/model/ResponsesProtocolCompatibilityTest.kt').read_text()
        self.assertIn('terminalToolConflictsReportTheExactConditionWithoutPublishingAnyTools', test)
        self.assertIn('repeatedDoneIsIdempotentAndFinalArgumentsCompareAsJson', test)
        self.assertIn('emptyTerminalListAdoptsOnlyCompletedStreamItemsAtTheirSlots', test)
        self.assertIn('reported.length() != 0 || calls.isEmpty() -> null', source)
        self.assertIn('diagnosed.diagnostic.toString().contains(secret)', test)

if __name__ == '__main__':
    unittest.main()
