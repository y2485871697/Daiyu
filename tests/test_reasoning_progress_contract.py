from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
APP = ROOT / "app/src/main/kotlin/app/daiyu/android"
DOMAIN = ROOT / "core-domain/src/main/kotlin/app/daiyu/android/domain"


class ReasoningProgressContractTest(unittest.TestCase):
    def test_responses_partial_snapshots_are_ongoing_not_finals(self):
        source = (APP / "model/ResponsesStream.kt").read_text()
        partial = source.split("fun summary(event:", 1)[1].split("fun summaryItem(", 1)[0]
        self.assertIn("ReasoningDelta(id,combined, cumulative = true)", partial)
        self.assertNotIn("ReasoningFinal(", partial)
        self.assertIn("ReasoningFinal(id,combined)", source.split("fun summaryItem(", 1)[1])

    def test_runner_replaces_cumulative_text_without_finishing_the_item(self):
        source = (DOMAIN / "ChatRunner.kt").read_text()
        branch = source.split("is ModelEvent.ReasoningDelta ->", 1)[1].split("is ModelEvent.ReasoningFinal ->", 1)[0]
        self.assertIn("final = event.cumulative", branch)
        self.assertIn("final = false", branch)
        self.assertIn("replace = event.cumulative", branch)
        history = (DOMAIN / "RunnerHistorySegments.kt").read_text()
        self.assertIn("if (replace) text else", history)
        self.assertIn("if (final) next.frozen(now) else next", history)

    def test_budget_and_haptics_consume_the_same_replacement_semantics(self):
        budget = (APP / "context/SummaryOutputBudget.kt").read_text()
        haptics = (APP / "haptics/HapticsActivityHost.kt").read_text()
        self.assertIn("is ModelEvent.ReasoningDelta -> reasoning.update(event.itemId, event.text, replace = event.cumulative)", budget)
        self.assertIn("if (event.cumulative) event.text else old + event.text", haptics)

    def test_disclosure_completion_invalidates_live_override_header_toggles_and_body_opens_reader(self):
        source = (APP / "ui/screens/chat/conversation/ReportedReasoningCard.kt").read_text()
        self.assertIn("var overridePhase by rememberSaveable(ownerKey)", source)
        self.assertIn("overridePhase == isThinking && overrideStopped == stopped", source)
        card = source.split('testTag("reported-reasoning-header:$ownerKey")', 1)[1]
        header, detail = card.split('testTag("reported-reasoning-content:$ownerKey")', 1)
        self.assertIn('onClickLabel = if (expanded) "收起思考摘要" else "展开思考摘要"', header)
        self.assertIn("disclosure.toggle(opening = !disclosureExpanded)", header)
        self.assertIn("expandedOverride = !disclosureExpanded", header)
        body = detail.split("verticalArrangement =", 1)[0]
        self.assertIn('conversationClickable(onClickLabel = "查看思考全文") { reader.page = page }', body)
        self.assertIn(".thoughtPreview()", body)
        self.assertNotIn("expandedOverride =", body)
        self.assertNotIn("disclosure.toggle(", body)

    def test_timer_stays_local_and_uses_compact_tenths(self):
        source = (APP / "ui/screens/chat/conversation/ReportedReasoningCard.kt").read_text()
        self.assertIn("delay(100L)", source)
        self.assertNotIn("withFrameNanos", source)
        self.assertIn('Text("${duration / 1_000}.${duration / 100 % 10}s",', source)
        self.assertLess(source.index("ReasoningElapsedTime(ownerKey"), source.index("Icon(ChatPreviewIcons.Chevron"))
        device = (ROOT / "app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/ReportedReasoningCardTest.kt").read_text()
        case = device.split('fun testRunningThoughtClockAdvancesBetweenChunksWithoutStreamingTransportFlag()', 1)[1]
        for token in ('status = RunStatus.RUNNING', 'isStreaming = false',
                      '"reported-reasoning-duration:between-chunks:reasoning:r", useUnmergedTree = true',
                      'Thread.sleep(250)', 'before == after', 'duration.assertTextEquals("2.5s")'):
            self.assertIn(token, case)


if __name__ == "__main__":
    unittest.main()
