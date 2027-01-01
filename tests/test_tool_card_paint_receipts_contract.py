"""Keep tool-card feedback on the real visible-paint and exact host-receipt path."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
MAIN = ROOT / "app/src/main/kotlin/app/daiyu/android"
CHAT = MAIN / "ui/screens/chat/conversation"
DEVICE = ROOT / "app/src/androidTest/kotlin/app/daiyu/android"


class ToolCardPaintReceiptsContract(unittest.TestCase):
    def test_stable_actions_forward_the_latest_host_and_preserve_its_receipt(self):
        source = (CHAT / "ChatScreen.kt").read_text()
        stable = source.split("internal fun rememberStableChatActions", 1)[1]
        self.assertIn("val onVisibleToolCard: (String, String) -> Boolean", source)
        self.assertIn("onVisibleToolCard = { key, callId -> latest.value.onVisibleToolCard(key, callId) }", stable)
        listing = (CHAT / "ChatMessageList.kt").read_text()
        row, feedback = listing.split("LocalToolCardPaintFeedback provides", 1)
        self.assertEqual(1, row.count("val feedbackKey = turn.listKey"))
        self.assertIn("val feedbackRunning = turn.status == RunStatus.RUNNING", row)
        paint = " ".join(feedback.split("LocalWorkflowDisclosureContext", 1)[0].split())
        self.assertIn("!currentRetainingRows && !initialPositionPending && feedbackRunning", paint)
        self.assertIn("headerBounds.bottom > listBounds.top && headerBounds.top < visibleBottom) { "
                      "actions.onVisibleToolCard(feedbackKey, callId) } else false } else false", paint)
        device = (DEVICE / "ui/screens/chat/conversation/ToolCardPaintFeedbackTest.kt").read_text()
        self.assertIn("testStableActionWrapperForwardsPaintReceiptsToTheLatestHost", device)
        self.assertIn("assertSame(retained, captured)", device)
        self.assertIn("testRestoredChatOnlyAcknowledgesNewCardsAfterTheHostAcceptsTheirVisiblePaint", device)

    def test_restored_baselines_seed_existing_cards_once_outside_lazy_rows(self):
        source = (CHAT / "WorkflowNarration.kt").read_text()
        self.assertIn("if (toolPaintBaselineSeeded) return", source)
        self.assertIn("paintedToolCards.addAll(keys())", source)
        self.assertIn("fun awaitsToolPaint(key: String) = toolPaintBaselineSeeded && key !in paintedToolCards", source)
        listing = (CHAT / "ChatMessageList.kt").read_text()
        seed = listing.split("initialScope.seedToolPaint {", 1)[1].split("items(turns, key =", 1)[0]
        self.assertIn("turn.forEachSourceTool { step ->", seed)
        self.assertIn("if (step.deliveredFiles.isNotEmpty()) initialScope.claimDelivery(step.renderKey)", seed)
        self.assertIn("add(step.renderKey)", seed)
        self.assertNotIn("turn.workflowContent()", seed.split("} }", 1)[0])
        unit = (ROOT / "app/src/test/kotlin/app/daiyu/android/ui/screens/chat/conversation/WorkflowToolPaintAdmissionTest.kt").read_text()
        self.assertIn("restoredOwnerSeedsOnlyItsExistingCardsAndAdmitsLaterArrivals", unit)
        self.assertIn("acceptedSendKeepsItsFirstCardsLiveEvenInInitialLayout", unit)

    def test_binding_only_acknowledges_the_matching_live_arrival(self):
        binding = (MAIN / "haptics/HapticsHostBinding.kt").read_text()
        body = binding.split("internal fun toolCardDrawn(stableCallId: String): Boolean", 1)[1].split("fun reasoningCompleted", 1)[0]
        self.assertIn("closed || !enabled || ended || current !== this || !cardDrawsPending.remove(stableCallId)", body)
        self.assertLess(body.index("cardDrawsPending.remove"), body.index("HC.TOOL_CARD_DRAW"))
        self.assertLess(body.index("session.toolCardDrawn"), body.index("return true"))
        activity = (MAIN / "MainActivity.kt").read_text().split("onVisibleToolCard =", 1)[1].split("onTerminalTextAdvance", 1)[0]
        self.assertIn("HC.TOOL_CARD_PAINT_ACCEPTED else HC.TOOL_CARD_PAINT_REJECTED", activity)
        device = (DEVICE / "haptics/HapticsActivityHostTest.kt").read_text()
        self.assertIn("testToolPaintReceiptRequiresTheArrivedCallAndExactLiveOwner", device)
        self.assertIn("testReplacementStopAndConversationChangeRejectStaleCardReceipts", device)


if __name__ == "__main__":
    unittest.main()
