from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
CHAT = ROOT / "app/src/main/kotlin/app/daiyu/android/ui/screens/chat/conversation"


class ReportedReasoningMarkdownContractTest(unittest.TestCase):
    def test_summary_uses_background_projection_and_shared_renderer(self):
        source = (CHAT / "ReportedReasoningCard.kt").read_text()
        self.assertIn("rememberMarkdownProjection(listOf(text), streaming = streamingProjection, windows = listOf(sourceWindow))", source)
        self.assertIn("summary.text.takeIf(::hasReportedReasoningText).orEmpty()", source)
        self.assertIn("RevealedMessageMarkdown(", source)
        self.assertIn("deferBlockReveal = true", source)
        leaf = (CHAT / "MessageMarkdown.kt").read_text().split("internal fun RevealedMessageMarkdown(", 1)[1].split("@Composable", 1)[0]
        self.assertIn("val sourceReady = reveal.ready(partId, text, sourceWindow)", leaf)
        self.assertIn(
            "if (deferBlockReveal) ProjectedMessageMarkdown(text, blocks, presented,\n"
            "            generationComplete = generationComplete, visibility = reveal.visibility(partId), sourceWindow = sourceWindow,\n"
            "            onCurrentBodyInstalled = { MarkdownPaintApplied(reveal, partId) })",
            leaf,
        )
        self.assertIn("else ProjectedMessageMarkdown(text, blocks, presented, reveal.limit(partId), generationComplete, sourceWindow = sourceWindow,\n            onCurrentBodyInstalled = { MarkdownPaintApplied(reveal, partId) })", leaf)
        self.assertIn("projection?.blocksAt(0)", source)
        self.assertNotRegex(source, r"\bText\(it\.text")
        self.assertNotIn("MarkdownParser.parse", source)

    def test_summary_state_and_code_completion_are_bound_to_their_owner(self):
        source = (CHAT / "ReportedReasoningCard.kt").read_text()
        self.assertIn("key(ownerKey, summary.itemId)", source)
        rendered = source.split(
            "drawnDetail.summaries.filter { it.projection?.sources?.any(::hasReportedReasoningText) == true }.forEach { display ->", 1
        )[1].split("private data class ReasoningSummaryDisplay", 1)[0]
        self.assertIn("key(ownerKey, display.reported.itemId)", rendered)
        self.assertLess(rendered.index("key(ownerKey, display.reported.itemId)"),
                        rendered.index("RevealedMessageMarkdown("))
        self.assertIn("generationComplete = generationComplete && projection != null && displayed == summary.text", source)
        caller = (CHAT / "ChatMessageList.kt").read_text()
        ordered = caller.split("private fun AssistantTextContent", 1)[1]
        self.assertNotIn("ReportedReasoningCard(", ordered)
        self.assertIn("MessageContent(steps, actions, imageLoader, markdown = true", ordered)
        self.assertIn("ReasoningStepRow(ownerKey, reported, connector,", ordered)
        row = ordered.split("ReasoningStepRow(", 1)[1].split("}, entryBody", 1)[0]
        self.assertIn("generationComplete = generationComplete, stopped = turn.reasoningStopped,", ordered)
        self.assertIn("val generationComplete = (turn.status != RunStatus.RUNNING || requestComplete)", caller)
        self.assertIn("generationComplete = generationComplete", row)
        self.assertIn("stopped = turn.reasoningStopped", ordered)
        self.assertIn("stopped = stopped", row)
        self.assertIn("onHandoffReady = { if (it) handoff.complete(reported) }", row)
        step = source.split("internal fun ReasoningStepRow(", 1)[1]
        self.assertIn('ReportedReasoningCard("$ownerKey:reasoning:${reported.itemId}", listOf(reported),', step)
        self.assertIn("generationComplete = generationComplete, stopped = stopped, embedded = true", step)
        self.assertIn("onHandoffReady = onHandoffReady", step)

    def test_plain_progress_does_not_install_disabled_button_semantics(self):
        source = (CHAT / "ReportedReasoningCard.kt").read_text()
        self.assertNotIn("conversationClickable(enabled = hasSummary)", source)
        self.assertIn("if (hasSummary) Modifier.conversationClickable", source)
        self.assertIn("semantics(mergeDescendants = true)", source)

    def test_answer_has_no_extra_thinking_placeholder(self):
        source = (CHAT / "ChatMessageList.kt").read_text()
        self.assertNotIn('Text("正在思考…"', source)
        card = (CHAT / "ReportedReasoningCard.kt").read_text()
        self.assertIn('reasoningDisplayLabel(displayThinking, displayPaused)', card)

    def test_reply_identity_waits_for_content_without_blocking_readiness(self):
        source = (CHAT / "ChatMessageList.kt").read_text()
        assistant = source.split("internal fun AssistantTurn(", 1)[1].split("private fun AssistantTextContent", 1)[0]
        self.assertIn("val actionsVisible = showActions && when {", assistant)
        gate = assistant.index("if (responseVisible || actionsVisible || holdActionSlot || reserveHistoryActionSlot)")
        self.assertLess(assistant.index("SideEffect { onContentReady(contentReady) }"), gate)
        self.assertLess(assistant.index("SideEffect { onContentDisplayed(hasDisplayBody || contentReady) }"), gate)
        self.assertLess(gate, assistant.index('Modifier.testTag("reply-identity:'))

    def test_restoration_prepares_reasoning_with_the_existing_budget(self):
        source = (CHAT / "RestoredMarkdown.kt").read_text()
        self.assertIn("message.reportedReasoning", source)
        self.assertIn("hasReportedReasoningText", source)
        self.assertIn("prepareRestoredMarkdownSources(restoredMarkdownSources(messages), cache, parser, checkActive)", source)
        self.assertIn("val prepared = cache.preparationSources(sources).map { source ->", source)

    def test_new_component_regressions_cover_rich_stream_and_identity(self):
        tests = ROOT / "app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/ReportedReasoningMarkdownTest.kt"
        source = tests.read_text() if tests.exists() else ""
        for case in ("testRichHistoricalSummaryRendersMarkdownWithoutChangingAnswer",
                     "testColdAndAppendedSummaryNeverExposeRawMarkup",
                     "testOwnerAndItemChangesDoNotBorrowPreviousFormattedSummary"):
            self.assertIn(case, source)


if __name__ == "__main__":
    unittest.main()
