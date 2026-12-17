package app.daiyu.android.ui.screens.chat.conversation

import android.content.SharedPreferences
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.daiyu.android.balance.formatBalanceDisplay
import app.daiyu.android.balance.ui.ProviderBalanceAmount
import app.daiyu.android.stapi.StAccountInfo
import app.daiyu.android.stapi.StPickerAccounts
import kotlinx.coroutines.flow.StateFlow

/** A read-only binding, not a credential or a second balance runtime. */
class StComposerAccount internal constructor(
    internal val slot: String,
    internal val account: StateFlow<StAccountInfo?>,
)

@Composable
internal fun StComposerBalance(binding: StComposerAccount, modifier: Modifier, textStyle: TextStyle) {
    val context = LocalContext.current
    val slot = binding.slot
    val visible = key(context, slot) {
        val prefs = remember { context.getSharedPreferences("st_account_ui", 0) }
        var show by remember { mutableStateOf(StPickerAccounts.showBalance(context, slot)) }
        DisposableEffect(prefs) {
            val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, name ->
                if (name == null || name == "show:$slot") show = StPickerAccounts.showBalance(context, slot)
            }
            prefs.registerOnSharedPreferenceChangeListener(listener)
            show = StPickerAccounts.showBalance(context, slot)
            onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
        }
        show
    }
    if (!visible) return
    // A different model key can replace the account without changing the provider slot.
    val info = key(binding.account) { binding.account.collectAsStateWithLifecycle().value }
    val amount = info?.balance?.removePrefix("¥")?.toBigDecimalOrNull() ?: return
    ProviderBalanceAmount(formatBalanceDisplay(amount.toPlainString()), modifier, textStyle, iconSize = 16.dp)
}
