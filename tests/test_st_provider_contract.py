"""ST integration boundaries; no credentials or external network required."""
from pathlib import Path
import unittest

APP = Path(__file__).resolve().parents[1] / 'app/src/main'
SRC = APP / 'kotlin/app/daiyu/android'
UI = SRC / 'ui/screens/settings'


class StProviderContract(unittest.TestCase):
    def test_key_only_flow_and_no_manual_balance(self):
        sheet = (UI / 'StProviderSheets.kt').read_text()
        links = (UI / 'SettingsExternalLinks.kt').read_text()
        self.assertIn('"st_invite" -> "https://st.123336.xyz/i/jc7"', links)
        self.assertIn('openRetainedSettingsLink(context, "st_invite")', sheet)
        self.assertIn('PasswordVisualTransformation()', sheet)
        self.assertNotIn('rememberSaveable', sheet)
        self.assertLess(sheet.index('StAccountService.lookup(key)'), sheet.index('submit(key)'))
        self.assertNotIn('刷新余额', sheet)
        self.assertNotIn('ChatModelPicker', sheet)
        for i in range(1, 7):
            name = f'st_scene_{i}'
            self.assertIn('R.drawable.' + name, sheet)
            self.assertEqual((APP / f'res/drawable-nodpi/{name}.webp').read_bytes()[8:12], b'WEBP')

    def test_first_import_is_guarded_and_append_only(self):
        route = (UI / 'ProviderManagementRoute.kt').read_text()
        self.assertIn('registered && creating?.stSignup == true', route)
        screen = (UI / 'ProviderCatalogSettingsScreen.kt').read_text()
        self.assertLess(screen.index('pageUi.pendingStImport = false'), screen.index('fetchModels(draft, true)'))
        self.assertIn('!initialStImport && canPruneCatalog()', screen)
        self.assertIn('session.prepareCommit(all)', screen)

    def test_usage_is_on_fixed_origins_without_redirects_or_secret_query(self):
        source = (SRC / 'stapi/StUsageApi.kt').read_text()
        for name in ('group', 'token'):
            self.assertIn(f'"https://api.123336.xyz/api/usage/{name}/"', source)
        self.assertIn('.followRedirects(false).followSslRedirects(false)', source)
        self.assertIn('.header("Authorization", "Bearer $key")', source)
        self.assertIn('"/data/user_quota/total_available"', source)
        self.assertNotIn('addQueryParameter', source)
        self.assertNotIn('Log.', source)
