package app.daiyu.android.stapi

import android.content.Context
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import app.daiyu.android.balance.EncryptedBalancePersistence
import app.daiyu.android.balance.BalanceState
import app.daiyu.android.balance.ProviderBalanceRuntimeHost
import app.daiyu.android.balance.formatBalanceDisplay
import app.daiyu.android.storage.ModelSettings
import app.daiyu.android.storage.ProviderEditorSlot
import app.daiyu.android.storage.ProviderRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** No provider-name heuristic, user-supplied URL, alternate port, suffix or extra path. */
internal object StPickerAccounts {
    private val endpoint = Regex("""(?i:https://(?:api|v1)\.123336\.xyz)(?:/v1)?/?""")

    fun independent(state: BalanceState?): Boolean = state?.configured == true && state.queryEnabled

    fun amount(info: StAccountInfo?, state: BalanceState?): String? = if (independent(state)) {
        state?.amountValue?.let { "¥" + formatBalanceDisplay(it.toPlainString()) }
    } else info?.balance

    fun showBalance(context: Context, slot: String): Boolean =
        context.getSharedPreferences("st_account_ui", 0).getBoolean("show:$slot", true)

    suspend fun observe(settings: ModelSettings?): StateFlow<StAccountInfo?>? {
        if (settings == null || !endpoint.matches(settings.endpoint)) return null
        return StAccountService.observe(settings.apiKey)
    }

    private fun savedKey(providers: ProviderRepository, editor: ProviderEditorSlot): String? =
        providers.withEditor(editor) { store ->
            val url = store.nonSecretConfiguration()["endpoint"] as? String
            if (url == null || !endpoint.matches(url)) null
            else store.load().takeIf { endpoint.matches(it.endpoint) }?.apiKey
        }

    /** Re-resolve only the displayed slot, off the UI thread. A key change invalidates the
     * old row's read-only binding; it must not poll either key for a stale picker. */
    suspend fun followVisibleGroup(providers: ProviderRepository, slot: String, expected: StateFlow<StAccountInfo?>): Unit =
        withContext(Dispatchers.IO) {
            providers.changesFlow.collectLatest {
                try {
                    val snapshot = providers.snapshot()
                    if (snapshot.providers.none { it.enabled && it.slotId == slot }) return@collectLatest
                    val key = savedKey(providers, ProviderEditorSlot(slot, snapshot.revision)) ?: return@collectLatest
                    StAccountService.followGroup(key, expected)
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { /* Keep local selection usable if the registry is unavailable. */ }
            }
        }

    /** Only foreground and saved-provider changes drive the existing balance refresh. */
    fun start(context: Context, owner: LifecycleOwner, providers: ProviderRepository, balances: ProviderBalanceRuntimeHost) {
        StAccountService.attach(EncryptedBalancePersistence(context.applicationContext, "st-accounts-v1"))
        owner.lifecycleScope.launch(Dispatchers.IO) {
            owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                providers.changesFlow.collectLatest {
                    while (isActive) {
                        refreshEnabled(providers, context, balances)
                        delay(10 * 60_000L)
                    }
                }
            }
        }
    }

    private suspend fun refreshEnabled(providers: ProviderRepository, context: Context, balances: ProviderBalanceRuntimeHost) = coroutineScope {
        val snapshot = try { providers.snapshot() } catch (_: Exception) { return@coroutineScope }
        for (provider in snapshot.providers) {
            if (!provider.enabled) continue
            launch {
                try {
                    val editor = ProviderEditorSlot(provider.slotId, snapshot.revision)
                    val key = savedKey(providers, editor) ?: return@launch
                    // Neither network nor encrypted cache I/O runs under the provider registry lock.
                    val auto = !independent(balances.get(provider.slotId).state.value)
                    StAccountService.refresh(key, auto && showBalance(context, provider.slotId), background = true)
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { /* A single unavailable account cannot prevent local selection. */ }
            }
        }
    }
}
