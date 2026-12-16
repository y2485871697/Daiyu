"""Balance test receipts reuse the composer amount without saving the draft."""
from pathlib import Path
import unittest
ROOT = Path(__file__).resolve().parents[1]
SRC = ROOT / "app/src/main/kotlin/app/daiyu/android"

class ProviderBalanceReceiptContractTest(unittest.TestCase):
    def setUp(self):
        self.page = (SRC / "ui/screens/settings/ProviderBalanceFields.kt").read_text()

    def test_token_helper_is_removed_without_removing_token_editor(self):
        self.assertNotIn("从 NewAPI 的个人安全设置获取", self.page)
        self.assertIn('tag = "provider-balance-token"', self.page)
        binding = (SRC / "balance/BalanceModels.kt").read_text()
        self.assertIn('option?.accessToken?.ifBlank { apiKey } ?: apiKey', binding)

    def test_balance_editor_tracks_keyboard_after_focus_without_resetting_list(self):
        ui = SRC / "ui/screens/settings"
        form = (ui / "ModelSettingsScreen.kt").read_text()
        self.assertIn('FloatingPageActionsLayout(modifier.imePadding().fillMaxSize()', form)
        self.assertIn('val reserved = if (editingWithIme) bottomSpacerMinHeight else 0.dp', form)
        self.assertIn('modifier = Modifier.fillMaxSize().padding(bottom = reserved), listState = listState', form)
        self.assertIn('bottomSpacerMinHeight = bottomSpacerMinHeight - reserved', form)
        self.assertIn('ChatSelectionSheet(title, { advanced = null }, showCloseButton = false', form)
        self.assertIn('verticalScroll(rememberScrollState())', form)
        self.assertIn('ProviderBalanceFields(', form)
        for name in ('token', 'path', 'result'):
            self.assertIn(f'compact = true, tag = "provider-balance-{name}"', self.page)
        field = (ui / "SettingsUiComponents.kt").read_text().split('internal fun SettingsTextField(', 1)[1]
        compact = field.split('if (compact) {', 1)[1].split('if (password) visibilityButton()', 1)[0]
        self.assertIn('if (fieldFocused && !multiline', compact)
        self.assertIn('snapshotFlow { ime.getBottom(density) }.collectLatest', compact)
        self.assertLess(compact.index('withFrameNanos'), compact.index('rowRequester.bringIntoView()'))
        self.assertIn('.bringIntoViewRequester(rowRequester)', compact)

    def test_success_is_structured_and_never_a_status_sentence(self):
        self.assertIn("internal data class ProviderBalanceTestUi", self.page)
        self.assertIn("var money by remember { mutableStateOf<BalanceMoney?>(null) }", self.page)
        self.assertIn("money = (result as? BalanceResult.Available)?.money", self.page)
        self.assertIn("is BalanceResult.Available -> null", self.page)
        self.assertNotIn("余额测试成功", self.page)

    def test_result_group_is_centered_and_reuses_composer_visuals(self):
        self.assertIn('testTag("provider-balance-test-result")', self.page)
        self.assertIn("contentAlignment = Alignment.Center", self.page)
        self.assertIn("ProviderBalanceAmount(formatBalanceDisplay(money.amount.toPlainString())", self.page)
        self.assertIn("iconSize = 16.dp", self.page)
        self.assertIn("fontSize = 14.sp, lineHeight = 28.sp", self.page)
        shared = (SRC / "balance/ui/ProviderBalanceIndicator.kt").read_text()
        self.assertIn("Icon(MoneyBag02", shared)
        self.assertIn('DecimalFormat("#,##0.00"',  (SRC / "balance/ProviderBalanceFetcher.kt").read_text())

    def test_money_is_cleared_on_cancel_and_before_next_request(self):
        self.assertIn("request = null; status = null; money = null", self.page)
        self.assertIn("request = flag; status = null; money = null", self.page)
        for guard in ("request === flag && currentEnabled && currentOwner == owner", "flag.set(true); request = null", "Lifecycle.Event.ON_PAUSE", "DisposableEffect(owner, enabled, tester != null)"):
            self.assertIn(guard, self.page)

    def test_failure_feedback_and_existing_request_gates_remain(self):
        self.assertIn("else -> BalanceState(configured = true, result = result).project().statusText", self.page)
        self.assertIn('test.status?.let { ProviderFormError(it, tag = "provider-balance-test-status") }', self.page)
        self.assertIn("val canTest = enabled && testBalance != null && !test.running", self.page)
        self.assertEqual(2, self.page.count("enabled = canTest"))
        start = self.page.split('money, start = {', 1)[1]
        self.assertLess(start.index('if (!owner.draft.canQueryProviderBalance())'), start.index('invoke(owner.draft,'))
        self.assertIn('status = "请检查余额查询设置和连接地址"', start)
        form = (SRC / 'ui/screens/settings/ModelSettingsScreen.kt').read_text()
        self.assertNotIn('请检查余额查询设置和连接地址', form)
        self.assertIn('headers || !temporary.balanceOption.enabled || temporary.canQueryProviderBalance()', form)
        self.assertIn('IconButton(enabled = canApply', form)
        self.assertIn('headerIssue?.let { SettingsNote(it, error = true) }', form)
        validation = (SRC / 'ui/screens/settings/ProviderBalanceConfiguration.kt').read_text().split('fun ModelSettingsDraftUi.canQueryProviderBalance()', 1)[1]
        self.assertIn('configuration.validateProviderBinding()', validation)
        self.assertIn('configuration.queryEnabled', validation)
        self.assertNotIn("saveConfiguration", self.page)

if __name__ == "__main__":
    unittest.main()
