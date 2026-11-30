"""Maximum standard-runner topology retains both full API inventories."""
from pathlib import Path
import json
import re
import unittest

ROOT = Path(__file__).resolve().parents[1]


class MaximumParallelRegressionContractTest(unittest.TestCase):
    def test_formal_and_candidate_use_ten_shards_per_api(self):
        workflow = (ROOT / '.github/workflows/build.yml').read_text()
        smoke = workflow.split('  smoke:\n', 1)[1]
        expression = re.search(r'include: \$\{\{ fromJSON\((.*?)\) \}\}', smoke).group(1)
        for mode in ('release', 'candidate'):
            value = expression
            for key, item in (('mode', mode), ('smoke_api', 'all'), ('smoke_classes', '')):
                value = value.replace('inputs.' + key, repr(item))
            matrix = json.loads(eval(value.replace('&&', ' and ').replace('||', ' or '),
                                     {'__builtins__': {}}, {}))
            self.assertEqual(len(matrix), 20)
            self.assertEqual({(r['api'], r['shard']) for r in matrix},
                             {(api, i) for api in ('26', '37.2') for i in range(10)})
        self.assertIn('max-parallel: 20', smoke)
        self.assertIn('fail-fast: false', smoke)
        self.assertIn("(inputs.mode == 'candidate' || (inputs.mode == 'smoke' && inputs.source_variant == 'candidate')) && '75' || '255'", smoke)
        self.assertIn("(inputs.mode == 'candidate' || (inputs.mode == 'smoke' && inputs.source_variant == 'candidate')) && '60' || '245'", smoke)
        self.assertIn('test -z "$SMOKE_TEST_CLASSES" || test "$SMOKE_MODE" = smoke', smoke)

    def test_async_terminal_projection_keeps_exact_output_and_single_send(self):
        source = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/terminal/TerminalScreenTest.kt').read_text()
        method = source.split('fun testActualOutputInputAndCloseStayWiredWithoutAutoReopen()', 1)[1].split('fun testModeMovesToolbar', 1)[0]
        self.assertIn('ui.waitUntil(5_000)', method)
        self.assertIn('ui.mainClock.advanceTimeByFrame()', method)
        self.assertIn('hasTestTag("terminal-output") and hasText("real-pty-output")', method)
        self.assertIn('.assertTextEquals("real-pty-output")', method)
        self.assertEqual(method.count('node("terminal-send").assertIsDisplayed().assertIsEnabled().performClick()'), 1)
        self.assertIn('assertEquals(1, closes)', method)
        self.assertIn('assertTrue(created.isEmpty())', method)
