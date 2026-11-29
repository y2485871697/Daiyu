"""Current ink fixtures retain real draw, pause, pacing and no-replay responsibility."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
DEVICE = ROOT / "app/src/androidTest/kotlin/app/daiyu/android"
CHAT = DEVICE / "ui/screens/chat/conversation"


class CurrentInkFixtureContract(unittest.TestCase):
    def test_native_fence_is_shared_and_keeps_the_manual_clock_unchanged(self):
        base = (DEVICE / "ComposeActivityTestCase.kt").read_text()
        fence = base.split("protected fun awaitNativeWindowDraw(", 1)[1].split("protected fun captureScreenNode", 1)[0]
        for token in ("check(!ui.mainClock.autoAdvance)", "addOnDrawListener(listener)",
                      "view.invalidate()", "drawn.await(2,", "removeOnDrawListener(listener)",
                      "clock, ui.mainClock.currentTime"):
            self.assertIn(token, fence)
        for file in (DEVICE / "RunControlActivityTest.kt", CHAT / "ChatResumeScrollTest.kt",
                     CHAT / "MessageMarkdownTest.kt", CHAT / "ChatMessageSpacingTest.kt"):
            self.assertIn("awaitNativeWindowDraw(", file.read_text())

    def test_probe_reads_real_ink_draws_not_admission_or_retired_document_receipts(self):
        probe = (CHAT / "MarkdownPaintSlotsProbe.kt").read_text()
        for token in ("Snapshot.withoutReadObservation", "publication.inks", 'field(ink, "paintedEnds")',
                      "onInk?.invoke(InkSample", "ink.hasPaintedGlyph"):
            self.assertIn(token, probe)
        resume = (CHAT / "ChatResumeScrollTest.kt").read_text()
        self.assertNotIn('lane.answerPaint["final"]', resume)
        self.assertNotIn('restored.answerPaint["final"]', resume)
        for token in ('retainedInk.paintedLength(0)', 'retainedInk, ink)',
                      'next in painted..(text.length + suffix.length)', 'sawIntermediate'):
            self.assertIn(token, resume)

    def test_current_body_ink_keeps_intermediate_pause_and_inactive_paint_checks(self):
        source = (CHAT / "MessageMarkdownTest.kt").read_text().split('private fun verifyChunkPaint(', 1)[1]
        for token in ('probe.sampleInk("bounded-paint")', 'sample.ink.hasPaintedGlyph',
                      'length = maxOf(length, sample.painted)', 'frozen in 1 until initial.length',
                      'Pause must freeze actual paint', 'Inactive time cannot pay the pending typing debt',
                      'assertEquals(full.length, previous)'):
            self.assertIn(token, source)
        self.assertIn('shown - previous <= 1', source)

    def test_live_body_is_monotonic_and_motor_callbacks_do_not_replay(self):
        source = (CHAT / "ChatMessageSpacingTest.kt").read_text()
        for token in ('shown.startsWith(previousSnapshot)', 'shown.length >= (lengths.lastOrNull() ?: 0)',
                      'received.startsWith(shown)', 'Every received batch must finish within its original frame budget',
                      'painted == expectedLength', 'pulses.size in 2..10', 'b - a >= 45L',
                      'settledPulses, pulses.size'):
            self.assertIn(token, source)
        self.assertNotIn('assertEquals(4, pulses.size)', source)
