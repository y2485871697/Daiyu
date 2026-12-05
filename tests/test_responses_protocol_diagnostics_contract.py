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
        self.assertIn('ModelStreamIssue.TOOL_CONFIRMATION', source)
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
        self.assertIn('line.length == 1_048_576', sse)
        self.assertIn('data.length+value.length>1_048_576', sse)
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


if __name__ == '__main__':
    unittest.main()
