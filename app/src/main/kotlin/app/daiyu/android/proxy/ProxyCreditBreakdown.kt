package app.daiyu.android.proxy

import java.math.BigDecimal
import java.math.MathContext

internal data class ProxyChannelCredits(val id: String, val name: String, val balance: BigDecimal, val partial: Boolean)

internal class ProxyCreditBreakdown(channels: List<ProxyChannel>) {
    private val creditChannels = channels.filter { it.provider.unit == "credits" }
    val balances: List<ProxyChannelCredits> = creditChannels.mapNotNull { channel ->
        val balances = channel.accounts.mapNotNull { account -> account.credits.toBigDecimalOrNull()?.takeIf { it.signum() >= 0 } }
        if (balances.isEmpty()) null else ProxyChannelCredits(
            channel.provider.id, channel.name, balances.fold(BigDecimal.ZERO, BigDecimal::add), balances.size < channel.accounts.size,
        )
    }
    // Unknown balances and differently denominated accounts never contribute to the chart.
    val partial = balances.size < creditChannels.size || balances.any { it.partial }
    val total: BigDecimal? = balances.takeIf { it.isNotEmpty() }?.fold(BigDecimal.ZERO) { sum, channel -> sum + channel.balance }
    val segments = balances.filter { it.balance.signum() > 0 }

    fun fraction(channel: ProxyChannelCredits): BigDecimal = channel.balance.divide(checkNotNull(total), MathContext.DECIMAL64)
}
