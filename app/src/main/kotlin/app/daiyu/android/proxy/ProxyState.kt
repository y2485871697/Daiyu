package app.daiyu.android.proxy

import org.json.JSONObject

internal data class ProxyAccount(val name: String, val status: String, val credits: String)
internal data class ProxyChannel(val name: String, val enabled: Boolean, val accounts: List<ProxyAccount>, val models: List<String>)
internal data class ProxyState(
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
        return copy(running = true, status = "运行中", providers = json.strings("providers"),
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
