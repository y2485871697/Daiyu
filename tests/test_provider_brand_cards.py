"""Verify the Android resource set and template defaults without hitting any provider."""
from pathlib import Path
from urllib.parse import urlsplit
import re
import unittest

MAIN = Path(__file__).resolve().parents[1] / 'app/src/main'
UI = MAIN / 'kotlin/app/daiyu/android/ui/screens/settings'


class ProviderBrandCardsTest(unittest.TestCase):
    source = (UI / 'ProviderTemplates.kt').read_text()
    brands = re.findall(r'ProviderTemplate\("(\w+)", "([^"]+)", "([^"]+)", "([^"]*)",\s*"([^"]*)", ProviderProtocol\.(\w+)', source)

    def test_complete_unique_resources(self):
        keys = {entry[0] for entry in self.brands}
        self.assertEqual(45, len(keys))
        self.assertEqual(len(keys), len(self.brands))
        self.assertEqual({'国内', '海外', '聚合', '本地'}, {entry[2] for entry in self.brands})
        for kind in ('mark', 'card_day', 'card_night'):
            seen = set()
            for key in keys:
                name = f'dy_{kind}_{key}'
                self.assertIn('R.drawable.' + name + ',', self.source)
                data = (MAIN / 'res/drawable-nodpi' / (name + '.webp')).read_bytes()
                self.assertEqual(data[:4] + data[8:12], b'RIFFWEBP')
                self.assertEqual(int.from_bytes(data[4:8], 'little') + 8, len(data))
                seen.add(data)
            self.assertEqual(len(keys), len(seen))

    def test_defaults_are_not_credentials_and_local_http_stays_local(self):
        protocols = {}
        for key, _, section, _, address, protocol in self.brands:
            protocols[key] = protocol
            if not address:
                continue
            url = urlsplit(address)
            self.assertTrue(url.hostname)
            self.assertFalse(url.username or url.password or url.query or url.fragment)
            if section == '本地':
                self.assertEqual('localhost', url.hostname)
            else:
                self.assertEqual('https', url.scheme)
        self.assertEqual('GEMINI', protocols['gemini'])
        self.assertEqual('MESSAGES', protocols['claude'])
        self.assertEqual('RESPONSES', protocols['openai'])

    def test_card_preview_has_no_model_mutation_or_network(self):
        cards = (UI / 'ProviderBrandCards.kt').read_text()
        self.assertIn('showCloseButton = false', cards)
        self.assertIn('if (dark) brand.dark else brand.light', cards)
        for word in ('apiKey', 'WebView', 'registerProvider(', 'selectConversationModel(', '切换模型'):
            self.assertNotIn(word, cards)
        route = (UI / 'ProviderManagementRoute.kt').read_text()
        template = route.split('onTemplate = { template ->', 1)[1].split('onManage =', 1)[0]
        self.assertIn('NewProviderDraft(template.protocol)', template)
        self.assertIn('draft.copy(providerName = template.name, endpoint = template.endpoint)', template)
        self.assertNotIn('controller.', template)
