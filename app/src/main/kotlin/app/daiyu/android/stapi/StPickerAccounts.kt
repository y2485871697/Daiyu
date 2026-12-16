package app.daiyu.android.stapi

import android.content.Context
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import app.daiyu.android.balance.EncryptedBalancePersistence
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

/** No provider-name heuristic, user-supplied URL, alternate port, suffix or extra path. */
internal object StPickerAccounts {
    private val endpoint = Regex("""(?i:https://(?:api|v1)\.123336\.xyz)(?:/v1)?/?""")

    fun showBalance(context: Context, slot: String): Boolean =
        context.getSharedPreferences("st_account_ui", 0).getBoolean("show:$slot", true)

    suspend fun observe(settings: ModelSettings?): StateFlow<StAccountInfo?>? {
        if (settings == null || !endpoint.matches(settings.endpoint)) return null
        return StAccountService.observe(settings.apiKey)
    }

    /** Foreground and saved-provider changes drive refresh, never opening or scrolling the picker. */
    fun start(context: Context, owner: LifecycleOwner, providers: ProviderRepository) {
        StAccountService.attach(EncryptedBalancePersistence(context.applicationContext, "st-accounts-v1"))
        owner.lifecycleScope.launch(Dispatchers.IO) {
            owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                providers.changesFlow.collectLatest {
                    while (isActive) {
                        refreshEnabled(providers, context)
                        delay(10 * 60_000L)
                    }
                }
            }
        }
    }

    private suspend fun refreshEnabled(providers: ProviderRepository, context: Context) = coroutineScope {
        val snapshot = try { providers.snapshot() } catch (_: Exception) { return@coroutineScope }
        for (provider in snapshot.providers) {
            if (!provider.enabled) continue
            launch {
                try {
                    val editor = ProviderEditorSlot(provider.slotId, snapshot.revision)
                    val key = providers.withEditor(editor) { store ->
                        val url = store.nonSecretConfiguration()["endpoint"] as? String
                        if (url == null || !endpoint.matches(url)) null
                        else store.load().takeIf { endpoint.matches(it.endpoint) }?.apiKey
                    } ?: return@launch
                    // Neither network nor encrypted cache I/O runs under the provider registry lock.
                    StAccountService.refresh(key, showBalance(context, provider.slotId))
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { /* A single unavailable account cannot prevent local selection. */ }
            }
        }
    }
}
