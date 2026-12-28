package app.daiyu.android.proxy

import org.json.JSONObject

internal data class ProxyAccount(val name: String, val status: String, val credits: String)
internal data class ProxyChannel(val name: String, val enabled: Boolean, val accounts: List<ProxyAccount>, val models: List<String>)
internal data class CreditRun(val title: String, val detail: String)
internal data class CreditStatus(
    val enabled: Boolean, val alive: Boolean, val running: Boolean, val count: Int,
    val mode: String, val minutes: Int, val daily: String, val next: String, val zone: String,
    val notice: String, val history: List<CreditRun>,
) {
    val status get() = when {
        running -> "执行中"
        !enabled -> "未开启"
        !alive -> "托管已停止"
        count == 0 -> "等待账号"
        else -> "托管中"
    }
}
internal data class ProxyState(
    val automation: CreditStatus? = null,
    val running: Boolean = false, val busy: Boolean = false, val status: String = "未开启",
    val port: Int = 8178, val providers: List<String> = emptyList(), val channels: List<ProxyChannel> = emptyList(),
    val strategy: String = "—", val trace: Boolean = false, val days: List<Long> = emptyList(),
    val tokens: Long = 0, val stream: Long = 0, val logs: List<String> = emptyList(),
    val floor: Int = 0, val threshold: Int = 0, val pending: String? = null,
) {
    val address get() = "http://127.0.0.1:$port/v1"
    val models get() = channels.filter { it.enabled }.flatMap { it.models }.distinct()
    fun snapshot(json: JSONObject): ProxyState {
        fun JSONObject.strings(key: String) = getJSONArray(key).let { array -> List(array.length()) { array.getString(it) } }
        val rows = json.getJSONArray("channels")
        val daily = json.getJSONArray("days")
        require(daily.length() == 7)
        val auto = json.getJSONObject("automation")
        val history = auto.getJSONArray("history")
        val credit = CreditStatus(auto.getBoolean("enabled"), auto.getBoolean("alive"), auto.getBoolean("running"),
            auto.getInt("count"), auto.getString("mode"), auto.getInt("interval_minutes"), auto.getString("daily_at"),
            auto.getString("next"), auto.getString("zone"), auto.getString("notice"), List(history.length()) {
                val row = history.getJSONObject(it)
                CreditRun(row.getString("title"), row.getString("detail"))
            })
        return copy(automation = credit, running = true, status = "运行中", providers = json.strings("providers"),
            channels = List(rows.length()) { index ->
                val row = rows.getJSONObject(index)
                val accounts = row.getJSONArray("accounts")
                ProxyChannel(row.getString("name"), row.getBoolean("enabled"), List(accounts.length()) {
                    val a = accounts.getJSONObject(it)
                    ProxyAccount(a.getString("name"), a.getString("status"), a.getString("credits"))
                }, row.strings("models"))
            }, strategy = json.getString("strategy"), trace = json.getBoolean("trace"),
            days = List(7) { daily.getLong(it) }, logs = json.strings("logs"), tokens = json.getLong("tokens"),
            stream = json.getLong("stream"), floor = json.getInt("floor"), threshold = json.getInt("threshold"))
    }
}
