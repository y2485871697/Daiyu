"""Pinned OpenMinis-derived UI contracts, independent of an external checkout."""
import hashlib
import json
from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parents[1]
PORT = ROOT / 'app/src/main/kotlin/app/daiyu/android/browser/ported'
BASELINE = ROOT / 'tests/fixtures/browser_original_ui.json'
UI_CALLS = {
    'Text', 'Icon', 'IconButton', 'Button', 'MinisTextButton', 'MinisButton',
    'MinisOutlinedButton', 'RadioButton', 'Column', 'Row', 'Box', 'Spacer',
    'Surface', 'OutlinedTextField', 'BasicTextField', 'HorizontalDivider',
    'LinearProgressIndicator', 'CircularProgressIndicator', 'BadgedBox', 'Badge',
    'LazyColumn', 'LazyRow', 'StandardChatSheet', 'StandardChatSheetHeader',
    'CompactDragHandle', 'ModalBottomSheet', 'AlertDialog', 'TabChip',
    'ToolbarIcon', 'BrowserAddressBarIcon', 'AgentBrowsingOverlay',
    'BrowserHistorySheet', 'BrowserSettingsSheet', 'BrowserDownloadsSheet',
    'ViewportSection', 'UaMismatchBanner', 'DaiyuDialog', 'PreviewDialog',
    'SettingsNote', 'SettingsRow', 'SettingsSectionTitle', 'SettingsCard',
}
APPROVED_BROWSER_BRANDING = {
    'values': ('Minis is browsing', 'Daiyu is browsing'),
    'values-b+zh+Hans': ('Minis 正在浏览', '代鱼 正在浏览'),
    'values-b+zh+Hant': ('Minis 正在瀏覽', '代魚 正在瀏覽'),
}


def approved_original_browser_resources(locale, source):
    old, new = APPROVED_BROWSER_BRANDING[locale]
    old = ('<string name="om_browser_minis_browsing">' + old + '</string>').encode()
    new = ('<string name="om_browser_minis_browsing">' + new + '</string>').encode()
    if source.count(new) != 1 or old in source:
        raise AssertionError('browser branding must use the exact approved translation: ' + locale)
    return source.replace(new, old, 1)


VISUAL_BINDINGS = {
    'ui/browser/BrowserSheet.kt': ('accent', 'secondaryBg', 'tertiaryBg', 'title', 'domain',
                                   'displayTitle', 'bg', 'borderColor', 'textColor', 'angle', 'breathingAlpha'),
    'ui/browser/BrowserSettingsSheet.kt': ('notSetPlaceholder', 'label', 'uaSubtitle',
                                          'viewportPresets', 'active', 'bg', 'fg', 'warning'),
    'ui/browser/BrowserDownloadsSheet.kt': ('(icon, tint)', 'doneText', 'totalText', 'pct', 'statusText'),
}
TOKEN = re.compile(r'(?P<comment>//[^\n]*|/\*[\s\S]*?\*/)|(?P<string>"""[\s\S]*?"""|"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\')|[A-Za-z_]\w*|[^\s]')


HISTORY_PATH = 'ui/browser/BrowserHistorySheet.kt'


TAB_CHIP_STABLE_CLOSE = '        Spacer(Modifier.width(4.dp))\n        Box(Modifier.size(16.dp), contentAlignment = Alignment.Center) {\n            if (showClose) {\n                IconButton(\n                    onClick = onClose,\n                    modifier = Modifier.size(16.dp),\n                ) {\n                    Icon(\n                        Icons.Default.Close,\n                        contentDescription = stringResource(R.string.om_browser_close_tab),\n                        modifier = Modifier.size(10.dp),\n                        tint = MaterialTheme.colorScheme.onSurfaceVariant,\n                    )\n                }\n            }\n        }'
TAB_CHIP_ORIGINAL_CLOSE = '        if (showClose) {\n            Spacer(Modifier.width(4.dp))\n            IconButton(\n                onClick = onClose,\n                modifier = Modifier.size(16.dp),\n            ) {\n                Icon(\n                    Icons.Default.Close,\n                    contentDescription = stringResource(R.string.om_browser_close_tab),\n                    modifier = Modifier.size(10.dp),\n                    tint = MaterialTheme.colorScheme.onSurfaceVariant,\n                )\n            }\n        }'
TAB_CHIP_STABLE_PADDING = '.padding(start = 10.dp, end = 6.dp, top = 5.dp, bottom = 5.dp)'
TAB_CHIP_ORIGINAL_PADDING = '.padding(start = 10.dp, end = if (showClose) 6.dp else 10.dp, top = 5.dp, bottom = 5.dp)'


def approved_browser_presentation_source(path, source):
    if path not in ('ui/browser/BrowserSheet.kt', HISTORY_PATH):
        return source
    protected = []
    def stash(match):
        protected.append(match.group())
        return f'__PRESENTATION_LITERAL_{len(protected) - 1}__'
    source = TOKEN.sub(lambda match: stash(match) if match.lastgroup in ('string', 'comment') else match.group(), source)
    source = source.replace('import app.daiyu.android.browser.BrowserSheetUiState\n', '', 1)
    if path == 'ui/browser/BrowserSheet.kt':
        source = source.replace('import androidx.compose.runtime.SideEffect\n', '', 1)
        source = source.replace('val trimmed = urlInput.text.trim()', 'val trimmed = urlInput.trim()', 1)
        source = source.replace('uiState.submittedAddress(normalized)', 'urlInput = normalized', 1)
        source = source.replace(
            'BrowserHistorySheet(\n            historyStore = BrowserHistoryStore.getInstance(context),\n            uiState = uiState,\n',
            'BrowserHistorySheet(\n            historyStore = BrowserHistoryStore.getInstance(context),\n', 1)
    return re.sub(r'__PRESENTATION_LITERAL_(\d+)__', lambda match: protected[int(match.group(1))], source)


def approved_original_ui_source(path, source):
    source = approved_browser_presentation_source(path, source)
    if path == 'ui/chat/StandardChatSheet.kt':
        # Only the delivery HTML opts in. Compare the unchanged default tab sheet.
        source = source.replace('    sheetModifier: ((() -> Float) -> Modifier)? = null,\n    bindBack: (@Composable (suspend () -> Unit) -> Unit)? = null,\n', '', 1)
        source = source.replace('        modifier = sheetModifier?.invoke { if (sheetState.hasExpandedState) sheetState.requireOffset() else 0f } ?: Modifier,\n', '', 1)
        source = source.replace('        if (bindBack != null) bindBack {\n            sheetState.hide()\n            if (!sheetState.isVisible) onDismiss()\n        }\n', '', 1)
        return source.replace('        sheetGesturesEnabled = false,\n', '', 1)
    if path == 'ui/browser/BrowserSheet.kt':
        # Compare the unchanged drawing against the frozen original, not its removed gesture guard.
        before, marker, web = source.partition('// ── WebView + overlays ──')
        if '.nestedScroll(webViewScrollGuard)' not in web:
            web = web.replace('.fillMaxWidth(),', '.fillMaxWidth()\n                    .nestedScroll(webViewScrollGuard),', 1)
        source = before + marker + web
        for name in ('androidx.compose.ui.geometry.Offset',
                     'androidx.compose.ui.input.nestedscroll.NestedScrollConnection',
                     'androidx.compose.ui.input.nestedscroll.NestedScrollSource',
                     'androidx.compose.ui.input.nestedscroll.nestedScroll'):
            if 'import ' + name + '\n' not in source:
                source = 'import ' + name + '\n' + source
        prefix, marker, chip = source.partition('private fun TabChip(')
        chip = chip.replace(TAB_CHIP_STABLE_CLOSE, TAB_CHIP_ORIGINAL_CLOSE, 1)
        chip = chip.replace(TAB_CHIP_STABLE_PADDING, TAB_CHIP_ORIGINAL_PADDING, 1)
        return prefix + marker + chip
    if path == 'ui/browser/BrowserSettingsSheet.kt':
        source = source.replace(
            'modifier = Modifier.fillMaxWidth().focusRequester(initialFocus).focusable(),',
            'modifier = Modifier.fillMaxWidth(),', 1)
        for name in ('androidx.compose.foundation.focusable', 'androidx.compose.ui.focus.FocusRequester',
                     'androidx.compose.ui.focus.focusRequester', 'androidx.compose.ui.platform.LocalWindowInfo'):
            source = source.replace('import ' + name + '\n', '', 1)
        return source
    if path != HISTORY_PATH:
        return source
    source = source.replace('import androidx.compose.ui.platform.LocalLocale', 'import java.util.Locale')
    return source.replace('SimpleDateFormat("HH:mm", LocalLocale.current.platformLocale)',
                          'SimpleDateFormat("HH:mm", Locale.getDefault())')



def approved_input_behavior_source(source):
    """Match code only: strings and comments must remain part of the frozen UI contract."""
    protected = []
    def stash(match):
        protected.append(match.group())
        return f'__INPUT_LITERAL_{len(protected) - 1}__'
    literal = re.compile(r'//[^\n]*|/\*[\s\S]*?\*/|"""[\s\S]*?"""|"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\'')
    source = literal.sub(stash, source)
    source = re.sub(r'(?m)^import app\.daiyu\.android\.ui\.components\.(?:managedInput|imeCursorBrush|materialImeCursorColor)\n', '', source)
    source = source.replace('.managedInput()', '')
    source = source.replace('imeCursorBrush(accent)', 'androidx.compose.ui.graphics.SolidColor(accent)')
    colors = ('colors = androidx.compose.material3.OutlinedTextFieldDefaults.colors('
              'cursorColor = materialImeCursorColor(androidx.compose.material3.MaterialTheme.colorScheme.primary), '
              'errorCursorColor = materialImeCursorColor(androidx.compose.material3.MaterialTheme.colorScheme.error)),')
    source = source.replace(colors, '')
    return re.sub(r'__INPUT_LITERAL_(\d+)__', lambda m: protected[int(m.group(1))], source)


def digest(value):
    return hashlib.sha256(value.encode()).hexdigest()


def tokens(source):
    source = approved_input_behavior_source(source)
    source = source.replace('BrowserUiPool', 'BrowserTabPool')
    source = re.sub(r'(?m)^(?:package|import) [^\n]*\n', '', source)
    return [m.group() for m in TOKEN.finditer(source) if m.lastgroup != 'comment']


def end_group(items, start):
    matching = {'(': ')', '{': '}', '[': ']'}
    stack = [matching[items[start]]]
    for index in range(start + 1, len(items)):
        token = items[index]
        if token in matching:
            stack.append(matching[token])
        elif token == stack[-1]:
            stack.pop()
            if not stack:
                return index + 1
    raise AssertionError('unclosed Kotlin group')


def appearance(items):
    """Only instrumentation and gesture callbacks are non-drawing modifiers."""
    result = []
    index = 0
    while index < len(items):
        if (items[index:index + 2] in (['.', 'testTag'], ['.', 'clickable'])
                and index + 2 < len(items) and items[index + 2] in ('(', '{')):
            index = end_group(items, index + 2)
            if index < len(items) and items[index] == '{':
                index = end_group(items, index)
        else:
            result.append(items[index])
            index += 1
    return result


def arguments(items):
    parts = []
    start = 0
    index = 0
    while index < len(items):
        if items[index] in ('(', '{', '['):
            index = end_group(items, index)
            continue
        if items[index] == ',':
            parts.append(items[start:index])
            start = index + 1
        index += 1
    parts.append(items[start:])
    visible = []
    for part in parts:
        if not part:
            continue
        if len(part) >= 3 and part[1] == '=':
            # Slot contents are compared as their own render calls below; callbacks
            # remain wired to the new backend and are checked by the wiring suite.
            if part[0].startswith('on') or part[2] == '{':
                continue
        part = appearance(part)
        if part == ['modifier', '=', 'Modifier']:
            continue
        if part and part[0] == 'Modifier':
            part = ['modifier', '='] + part
        visible.append(part)
    return visible


def render_contract(source):
    items = tokens(source)
    calls = []
    for index, token in enumerate(items[:-1]):
        if token in UI_CALLS and items[index + 1] == '(' and (index == 0 or items[index - 1] != 'fun'):
            end = end_group(items, index + 1)
            calls.append([token, arguments(items[index + 2:end - 1])])
    return json.dumps(calls, ensure_ascii=False, separators=(',', ':'))


def body_contract(source):
    items = appearance(tokens(source))
    index = 0
    while index + 3 < len(items):
        if items[index:index + 3] == ['modifier', '=', 'Modifier'] and items[index + 3] in (',', ')'):
            if index > 0 and items[index - 1] == ',' and items[index + 3] == ')':
                del items[index - 1:index + 3]
                index = max(0, index - 1)
            else:
                end = index + 4 if items[index + 3] == ',' else index + 3
                del items[index:end]
        else:
            index += 1
    return json.dumps(items, ensure_ascii=False, separators=(',', ':'))


def visual_binding_contract(source, name):
    """Keep the initializer behind rendered color, copy, animation and list bindings."""
    source = source.replace('BrowserUiPool', 'BrowserTabPool')
    declaration = re.search(r'(?m)^[ \t]*(?:private )?val ' + re.escape(name) + r'(?=\s|:|=)', source)
    if declaration is None:
        raise AssertionError('missing visual binding: ' + name)
    items = []
    stack = []
    previous_end = declaration.start()
    matching = {'(': ')', '{': '}', '[': ']'}
    for match in TOKEN.finditer(source, declaration.start()):
        if match.lastgroup == 'comment':
            continue
        token = match.group()
        if (items and not stack and '\n' in source[previous_end:match.start()]
                and token not in ('.', '?', ':', 'else', '&', '|')
                and items[-1] not in ('=', 'by')):
            break
        items.append(token)
        if token in matching:
            stack.append(matching[token])
        elif stack and token == stack[-1]:
            stack.pop()
        previous_end = match.end()
    return json.dumps(items, ensure_ascii=False, separators=(',', ':'))


def imports_contract(source):
    source = approved_input_behavior_source(source)
    imports = set(re.findall(r'(?m)^import (.*)$', source))
    normalized = set()
    for name in imports:
        name = name.replace('app.daiyu.android.ui.haptics.material.', 'androidx.compose.material3.')
        name = name.replace('app.daiyu.android.ui.haptics.clickable', 'androidx.compose.foundation.clickable')
        name = name.replace('app.daiyu.android.ui.components.DaiyuAlertDialog as AlertDialog', 'androidx.compose.material3.AlertDialog')
        name = name.replace('app.daiyu.android.browser.ui.BrowserUiPool', 'app.daiyu.android.browser.ported.browser.BrowserTabPool')
        name = name.replace('com.openminis.app.browser.', 'app.daiyu.android.browser.ported.browser.')
        if name in ('androidx.compose.ui.platform.testTag', 'androidx.compose.runtime.LaunchedEffect',
                    'app.daiyu.android.browser.ported.logging.AppLogger'):
            continue
        normalized.add(name)
    return '\n'.join(sorted(normalized))


def helper_contract(source, name):
    items = tokens(source)
    start = next(i for i, token in enumerate(items[:-1]) if token == 'fun' and items[i + 1] == name)
    body = items.index('{', start)
    return json.dumps(items[start:end_group(items, body)], ensure_ascii=False, separators=(',', ':'))


class BrowserOriginalUiContractTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.baseline = json.loads(BASELINE.read_text())

    def test_pinned_original_file_set(self):
        self.assertEqual('3196270e361c82cc1f399218d914ec49de0d83cc', self.baseline['local_snapshot_revision'])
        self.assertEqual('OpenMinis/OpenMinis', self.baseline['upstream_repository'])
        self.assertEqual('4ef29002e88db1e20e462ec2ff46916e8a7dcb45', self.baseline['upstream_revision'])
        self.assertEqual('local-adaptation-baseline', self.baseline['snapshot_kind'])
        self.assertEqual(set(self.baseline['files']), {p.relative_to(PORT).as_posix() for p in PORT.rglob('*.kt')})

    def test_original_rendered_copy_controls_and_layout_arguments(self):
        for path, expected in self.baseline['files'].items():
            with self.subTest(path=path):
                source = approved_original_ui_source(path, (PORT / path).read_text())
                contract = body_contract if expected['mode'] == 'body' else render_contract
                self.assertEqual(expected['contract_sha256'], digest(contract(source)), 'original UI contract changed: ' + path)
                self.assertEqual(expected['imports_sha256'], digest(imports_contract(source)), 'non-approved UI import: ' + path)

    def test_presentation_retention_keeps_the_frozen_drawing_and_input_contract(self):
        path = 'ui/browser/BrowserSheet.kt'
        source = (PORT / path).read_text()
        normalized = approved_original_ui_source(path, source)
        self.assertEqual(self.baseline['files'][path]['contract_sha256'], digest(render_contract(normalized)))
        for old, new in [('fontSize = 13.sp', 'fontSize = 14.sp'),
                         ('singleLine = true', 'singleLine = false'),
                         ('ImeAction.Go', 'ImeAction.Search'),
                         ('uiState = uiState,', 'uiState = otherState,'),
                         ('uiState.submittedAddress(normalized)', 'uiState.submittedAddress(currentURL)')]:
            self.assertIn(old, source)
            self.assertNotEqual(render_contract(normalized),
                render_contract(approved_original_ui_source(path, source.replace(old, new, 1))))
        changed = source.replace('import app.daiyu.android.browser.BrowserSheetUiState',
                                 'import app.daiyu.android.browser.OtherState', 1)
        self.assertNotEqual(imports_contract(normalized),
                            imports_contract(approved_original_ui_source(path, changed)))

    def test_presentation_adapter_protects_literals_comments_and_callback_contents(self):
        path = 'ui/browser/BrowserSheet.kt'
        source = (PORT / path).read_text()
        for a, b in [('uiState.submittedAddress(normalized)', 'urlInput = normalized'),
                     ('val trimmed = urlInput.text.trim()', 'val trimmed = urlInput.trim()'),
                     ('uiState = uiState,', 'uiState = otherState,')]:
            first = approved_original_ui_source(path, source + '\nText("' + a + '")')
            second = approved_original_ui_source(path, source + '\nText("' + b + '")')
            self.assertNotEqual(render_contract(first), render_contract(second))
            comment = '\n// ' + a
            self.assertTrue(approved_original_ui_source(path, source + comment).endswith(comment))
        changed = source.replace('KeyboardActions(onGo = {', 'KeyboardActions(onGo = { Text("extra")', 1)
        self.assertNotEqual(render_contract(approved_original_ui_source(path, source)),
                            render_contract(approved_original_ui_source(path, changed)))

    def test_browser_gesture_adaptation_does_not_hide_drawing_changes(self):
        for path, old, new in [
            ('ui/chat/StandardChatSheet.kt', 'height(sheetHeight)', 'height(100.dp)'),
            ('ui/browser/BrowserSheet.kt', '.weight(1f)\n                    .fillMaxWidth(),',
             '.weight(2f)\n                    .fillMaxWidth(),')]:
            source = (PORT / path).read_text()
            self.assertIn(old, source)
            contract = body_contract if self.baseline['files'][path]['mode'] == 'body' else render_contract
            self.assertNotEqual(contract(approved_original_ui_source(path, source)),
                                contract(approved_original_ui_source(path, source.replace(old, new, 1))))

    def test_history_locale_uses_only_the_approved_observable_adaptation(self):
        source = (PORT / HISTORY_PATH).read_text()
        self.assertEqual(1, source.count('import androidx.compose.ui.platform.LocalLocale'))
        self.assertEqual(1, source.count('SimpleDateFormat("HH:mm", LocalLocale.current.platformLocale)'))
        self.assertNotIn('Locale.getDefault()', source)
        normalized = approved_original_ui_source(HISTORY_PATH, source)
        self.assertEqual(self.baseline['files'][HISTORY_PATH]['contract_sha256'], digest(render_contract(normalized)))
        for old, new in [('"HH:mm"', '"hh:mm"'), ('"HH:mm"', '"HH:mm:ss"'),
                         ('Date(entry.timestamp)', 'Date(0)'), ('fontSize = 11.sp', 'fontSize = 12.sp')]:
            changed = source.replace(old, new)
            self.assertNotEqual(render_contract(normalized),
                                render_contract(approved_original_ui_source(HISTORY_PATH, changed)))
        self.assertEqual(source, approved_original_ui_source('ui/browser/BrowserSettingsSheet.kt', source))

    def test_busy_tab_reserves_only_the_original_close_slot(self):
        path = 'ui/browser/BrowserSheet.kt'
        source = (PORT / path).read_text()
        chip = source.split('private fun TabChip(', 1)[1].split('private fun ToolbarIcon(', 1)[0]
        self.assertIn(TAB_CHIP_STABLE_CLOSE, chip)
        self.assertIn(TAB_CHIP_STABLE_PADDING, chip)
        self.assertNotIn(TAB_CHIP_ORIGINAL_PADDING, chip)
        self.assertIn('showClose = !isAgentBusy', source)
        normalized = approved_original_ui_source(path, source)
        self.assertEqual(self.baseline['files'][path]['contract_sha256'], digest(render_contract(normalized)))
        for old, new in [('Box(Modifier.size(16.dp)', 'Box(Modifier.size(17.dp)'),
                         ('Spacer(Modifier.width(4.dp))', 'Spacer(Modifier.width(5.dp))'),
                         ('end = 6.dp, top = 5.dp', 'end = 7.dp, top = 5.dp'),
                         ('if (showClose) {', 'if (true) {')]:
            changed = source.replace(old, new)
            self.assertNotEqual(render_contract(normalized),
                                render_contract(approved_original_ui_source(path, changed)))
        self.assertEqual(source, approved_original_ui_source('ui/browser/BrowserSettingsSheet.kt', source))

    def test_input_policy_keeps_visible_cursor_and_layout_frozen(self):
        for path in ('ui/browser/BrowserHistorySheet.kt', 'ui/browser/BrowserSettingsSheet.kt', 'ui/browser/BrowserSheet.kt'):
            source = approved_original_ui_source(path, (PORT / path).read_text())
            contract = body_contract if self.baseline['files'][path]['mode'] == 'body' else render_contract
            expected = contract(source)
            self.assertIn('.managedInput()', source)
            if path.endswith('BrowserSheet.kt'):
                changed = source.replace('imeCursorBrush(accent)', 'imeCursorBrush(Color.Red)')
                self.assertNotEqual(expected, contract(changed))
            else:
                changed = source.replace('materialImeCursorColor(androidx.compose.material3.MaterialTheme.colorScheme.primary)',
                                         'materialImeCursorColor(androidx.compose.material3.MaterialTheme.colorScheme.error)')
                self.assertNotEqual(expected, contract(changed))
                changed = source.replace('errorCursorColor = materialImeCursorColor(androidx.compose.material3.MaterialTheme.colorScheme.error)',
                                         'errorCursorColor = materialImeCursorColor(androidx.compose.material3.MaterialTheme.colorScheme.primary)')
                self.assertNotEqual(expected, contract(changed))
            self.assertNotEqual(expected, contract(source.replace('.managedInput()', '.padding(1.dp).managedInput()', 1)))
            self.assertNotEqual(expected, contract(source.replace('.managedInput()', '.managedInput(Color.Red)', 1)))

    def test_settings_initial_focus_is_once_per_dialog_without_scrolling_or_visual_changes(self):
        path = 'ui/browser/BrowserSettingsSheet.kt'
        source = (PORT / path).read_text()
        content = source.split('sheetState = sheetState,', 1)[1]
        self.assertLess(content.index('LocalWindowInfo.current.isWindowFocused'), content.index('Column('))
        for token in ('val initialFocus = remember { FocusRequester() }',
                      'var initialFocusAssigned by remember { mutableStateOf(false) }',
                      'LaunchedEffect(windowFocused)', 'if (windowFocused && !initialFocusAssigned)',
                      'initialFocusAssigned = true', 'initialFocus.requestFocus()'):
            self.assertIn(token, content)
        self.assertEqual(1, source.count('initialFocus.requestFocus()'))
        self.assertEqual(1, source.count('.focusRequester(initialFocus).focusable()'))
        self.assertIn('Modifier.managedInput().weight(1f).bringIntoViewOnFocus()', source)
        for token in ('scrollTo(', 'animateScrollTo(', 'captureFocus(', 'clearFocus('):
            self.assertNotIn(token, source)
        original = approved_original_ui_source(path, source)
        expected = render_contract(original)
        for old, new in [('.fillMaxWidth().focusRequester(initialFocus)', '.width(240.dp).focusRequester(initialFocus)'),
                         ('.focusRequester(initialFocus).focusable()', '.focusRequester(initialFocus).focusable().padding(1.dp)'),
                         ('Modifier.managedInput().weight(1f)', 'Modifier.managedInput().weight(2f)')]:
            self.assertNotEqual(expected, render_contract(approved_original_ui_source(path, source.replace(old, new, 1))))
        test = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/BrowserVisualLayoutTest.kt').read_text()
        method = test.split('fun testTaskBrowserKeepsOriginalPopupWithoutExtraDescriptionsOrTaskButtons()', 1)[1].split('fun testBusyTabKeeps', 1)[0]
        self.assertEqual(2, method.count('idleTimeout.assertIsNotFocused()'))
        self.assertEqual(2, method.count('userAgent.assertIsDisplayed()'))
        self.assertEqual(2, method.count('node("browser-visual-controls").performClick()'))
        for token in ('scrollTo', 'performScroll', 'Thread.sleep', 'SystemClock.sleep'):
            self.assertNotIn(token, method)

    def test_input_normalization_never_erases_literal_copy(self):
        for literal in ('.managedInput()', 'imeCursorBrush(accent)', 'colors = cursorColor'):
            original = 'Text("original")'
            changed = 'Text("original' + literal + '")'
            self.assertNotEqual(render_contract(original), render_contract(changed))

    def test_original_visual_bindings_and_preset_lists(self):
        self.assertEqual(set(VISUAL_BINDINGS), set(self.baseline['visual_bindings']))
        for path, names in VISUAL_BINDINGS.items():
            source = (PORT / path).read_text()
            self.assertEqual(set(names), set(self.baseline['visual_bindings'][path]))
            for name in names:
                with self.subTest(path=path, binding=name):
                    self.assertEqual(self.baseline['visual_bindings'][path][name],
                                     digest(visual_binding_contract(source, name)))

    def test_binding_comparator_rejects_color_changes_and_additional_presets(self):
        main = (PORT / 'ui/browser/BrowserSheet.kt').read_text()
        changed = main.replace('val accent = MaterialTheme.colorScheme.primary', 'val accent = Color.Red')
        self.assertNotEqual(visual_binding_contract(main, 'accent'), visual_binding_contract(changed, 'accent'))
        settings = (PORT / 'ui/browser/BrowserSettingsSheet.kt').read_text()
        changed = settings.replace('private val viewportPresets = listOf(',
                                   'private val viewportPresets = listOf(Triple("extra action", 1000, 800),')
        self.assertNotEqual(visual_binding_contract(settings, 'viewportPresets'),
                            visual_binding_contract(changed, 'viewportPresets'))

    def test_original_bare_host_recognition_helper(self):
        pool = (ROOT / 'app/src/main/kotlin/app/daiyu/android/browser/ui/BrowserUiPool.kt').read_text()
        self.assertEqual(self.baseline['navigation_helper_sha256'], digest(helper_contract(pool, 'looksLikeUrl')))

    def test_original_helper_warning_copy_is_preserved(self):
        source = (PORT / 'ui/browser/BrowserSettingsSheet.kt').read_text()
        for name, expected in self.baseline['settings_helpers'].items():
            self.assertEqual(expected, digest(helper_contract(source, name)), name)

    def test_original_three_language_resource_bytes(self):
        for locale, expected in self.baseline['resources'].items():
            source = ROOT / 'app/src/main/res' / locale / 'openminis_browser.xml'
            self.assertEqual(expected, hashlib.sha256(approved_original_browser_resources(locale, source.read_bytes())).hexdigest(), locale)

    def test_branding_adaptation_rejects_other_copy_layout_or_missing_brand(self):
        for locale, (old, new) in APPROVED_BROWSER_BRANDING.items():
            source = (ROOT / 'app/src/main/res' / locale / 'openminis_browser.xml').read_bytes()
            old, new = old.encode(), new.encode()
            for changed in (source.replace(new, old), source.replace(new, b'Other brand'),
                            source.replace(new, new + b'!'), source.replace(new, b''),
                            source.replace(b'</resources>', b'<string name="extra">extra</string></resources>'),
                            source.replace(b'<?xml', b' <?xml')):
                with self.subTest(locale=locale, changed=changed[:20]):
                    try:
                        digest = hashlib.sha256(approved_original_browser_resources(locale, changed)).hexdigest()
                    except AssertionError:
                        continue
                    self.assertNotEqual(self.baseline['resources'][locale], digest)
            tag = ('<string name="om_browser_minis_browsing">' + new.decode() + '</string>').encode()
            with self.assertRaises(AssertionError):
                approved_original_browser_resources(locale, source + tag)

    def test_no_added_task_description_controls_or_notice_area(self):
        settings = (PORT / 'ui/browser/BrowserSettingsSheet.kt').read_text()
        main = (PORT / 'ui/browser/BrowserSheet.kt').read_text()
        for text in ('tabPool.taskOwned', 'browser-visual-restore', 'browser-visual-stop-owner',
                     '归还浏览器并继续任务', '查看网页会暂停当前任务'):
            self.assertNotIn(text, settings)
        self.assertNotIn('browserNotice', main)
        self.assertNotIn('tabPool.notice', main)

    def test_comparator_rejects_new_description_button_or_layout_change(self):
        source = (PORT / 'ui/browser/BrowserSettingsSheet.kt').read_text()
        contract = render_contract(source)
        self.assertNotEqual(contract, render_contract(source + '\n@Composable fun Extra() { Text("extra description") }'))
        self.assertNotEqual(contract, render_contract(source + '\n@Composable fun Extra() { MinisTextButton(onClick = {}) { Text("extra action") } }'))
        self.assertNotEqual(contract, render_contract(source.replace('height(16.dp)', 'height(17.dp)', 1)))

    def test_comparator_allows_only_nonvisual_tags_and_backend_callbacks(self):
        original = 'IconButton(onClick = { oldOwner.takeover() }, modifier = Modifier.size(36.dp)) { Text("original") }'
        adapted = 'IconButton(onClick = { visit.takeover() }, modifier = Modifier.size(36.dp).testTag("browser-original")) { Text("original") }'
        self.assertEqual(render_contract(original), render_contract(adapted))
