package app.daiyu.android.proxy

import java.math.BigDecimal
import org.json.JSONObject

internal data class ProxyAccount(val name: String, val status: String, val credits: String, val identity: String = "—",
    val usage: AccountUsage = AccountUsage())
internal data class AccountUsage(
    val used: String = "—", val sampled: Long = 0, val expiry: Long = 0, val amount: String = "—",
    val weekAmount: String = "—", val tokenExpiry: Long = 0, val renewable: Boolean = false, val renewed: Long = 0,
) {
    companion object {
        fun read(obj: JSONObject?): AccountUsage {
            if (obj == null) return AccountUsage()
            fun amount(key: String) = if (obj.isNull(key)) "—" else
                obj.optString(key).toBigDecimalOrNull()?.stripTrailingZeros()?.toPlainString() ?: "—"
            return AccountUsage(amount("used"), obj.optLong("sampled"), obj.optLong("expiry"), amount("amount"),
                amount("week_amount"), obj.optLong("token_expiry"), obj.optBoolean("renewable"), obj.optLong("renewed"))
        }
    }
}
internal data class PoolSettings(
    val expiryFirst: Boolean = true, val hours: Int = 48, val minimum: Int = 100,
    val cooldown: Int = 15, val autoRenew: Boolean = true, val ahead: Int = 7,
)
internal data class ProxyProvider(val id: String, val name: String, val method: String, val label: String, val unit: String)
internal class ProxyLogin(val name: String, val hint: String, val pasteable: Boolean = false)
internal data class ProxyChannel(val provider: ProxyProvider, val enabled: Boolean, val accounts: List<ProxyAccount>, val models: List<String>,
    val closed: Set<String> = emptySet()) {
    val name get() = provider.name
    val ready get() = enabled && accounts.any { it.status == "可用" } && models.isNotEmpty()
    val status get() = when {
        !enabled -> "已停用"
        accounts.none { it.status == "可用" } -> "待授权"
        models.isEmpty() -> "暂无模型"
        else -> "已启用"
    }
}
internal data class CreditRun(val title: String, val detail: String)
internal data class CreditChannel(val provider: ProxyProvider, val count: Int)
internal fun creditChannels(auto: JSONObject, providers: List<ProxyProvider>): List<CreditChannel> {
    val rows = auto.getJSONObject("checkins")
    return providers.filter { !rows.isNull(it.id) }.map { provider ->
        CreditChannel(provider, rows.getInt(provider.id).coerceAtLeast(0))
    }
}
internal data class CreditStatus(
    val enabled: Boolean, val alive: Boolean, val running: Boolean,
    val minutes: Int, val next: String, val zone: String,
    val notice: String, val history: List<CreditRun>, val channels: List<CreditChannel>,
) {
    val count = channels.sumOf { it.count }
    val status get() = when {
        running -> "执行中"
        !enabled -> "未开启"
        !alive -> "托管已停止"
        count == 0 -> "等待账号"
        else -> "托管中"
    }
}
internal fun authIssueLabel(issue: String, code: Int): String? {
    val status = if (code in 400..599) " HTTP $code" else ""
    if (code == 400 && issue.startsWith("pkce:")) {
        val reason = when (issue.substringAfter(':')) {
            "grant" -> "授权凭据被拒绝"
            "code" -> "授权码无效"
            "expired" -> "授权码已过期"
            "client" -> "客户端未获授权"
            "params" -> "请求参数异常"
            "envelope" -> "授权码字段包含结构化数据"
            "verifier" -> "授权校验码不匹配"
            "redirect" -> "回调地址不匹配"
            "format" -> "服务端未返回 JSON"
            else -> "服务端原因未识别"
        }
        return "授权码换票失败$status：$reason"
    }
    return when (issue) {
        "start" -> "无法发起授权"
        "callback" -> "回调链接格式不符"
        "code_format" -> "无法识别回调中的授权码，未发送换票请求"
        "session" -> "回调与当前会话不匹配或已失效"
        "expired" -> "授权会话已过期"
        "missing" -> "回调缺少有效授权信息"
        "pkce" -> "授权码换票失败$status"
        "exchange" -> "刷新凭证换票失败$status"
        "empty" -> "换票响应缺少令牌"
        "tls" -> "安全连接失败"
        "dns" -> "域名解析失败"
        "timeout" -> "授权请求超时"
        "connection" -> "无法连接授权服务"
        "format" -> "授权响应格式异常"
        "processing" -> "回调处理失败，原因未识别"
        "poll" -> "读取授权结果失败"
        "refresh" -> "授权后刷新账号失败"
        else -> null
    }
}
internal data class GatewayLog(val time: String, val source: String, val code: Int, val ms: Long,
    val authIssue: String? = null) {
    val success get() = authIssue == null && code in 200..299
}
internal data class GatewayDay(
    val stream: Long, val tokens: Long, val channels: Map<String, Long>, val latency: Map<String, Long>,
    val credits: Map<String, BigDecimal> = emptyMap(),
) {
    val totalCredits: BigDecimal? get() = credits.values.reduceOrNull(BigDecimal::add)
    val partialCredits: Boolean get() = channels.any { (id, hits) -> hits > 0 && id !in credits }

    companion object {
        fun read(day: JSONObject, providers: Map<String, ProxyProvider>): GatewayDay {
            fun counts(key: String) = day.getJSONObject(key).let { map ->
                map.keys().asSequence().associateWith { map.getLong(it) }
            }
            val channels = counts("channels")
            val source = day.optJSONObject("credits")
            val credits = buildMap<String, BigDecimal> {
                if (source != null) for ((id, hits) in channels) {
                    if (hits <= 0 || providers[id]?.unit != "credits") continue
                    val amount = source.optString(id).toBigDecimalOrNull() ?: continue
                    if (amount.signum() >= 0) put(id, amount)
                }
            }
            return GatewayDay(day.getLong("stream"), day.getLong("tokens"), channels, counts("latency"), credits)
        }
    }
}
// Equivalent to the guest's _route_id. Strip one owning lane only, never a model namespace.
internal data class ProxyModelRoute(val provider: ProxyProvider, val rawId: String, val opened: Boolean) {
    val modelId: String = rawId.removePrefix(if (provider.id == "buddy") "workbuddy:" else "${provider.id}:")
        .ifEmpty { rawId }
}

internal class ProxyModelGroup(val id: String, val routes: List<ProxyModelRoute>, val paused: Boolean) {
    val hasSelection = routes.any { it.opened }
    val opened = !paused && hasSelection
    fun matches(query: String, filter: Int): Boolean {
        if (filter == 1 && !opened || filter == 2 && opened) return false
        return query.isEmpty() || routes.any {
            it.provider.name.contains(query, true) || it.rawId.contains(query, true)
        }
    }
}

internal data class ProxyState(
    val automation: CreditStatus? = null,
    val running: Boolean = false, val busy: Boolean = false, val status: String = "未开启",
    val port: Int = 8178, val providers: List<ProxyProvider> = emptyList(), val channels: List<ProxyChannel> = emptyList(),
    val strategy: String = "—", val days: List<Long> = emptyList(),
    val tokens: Long = 0, val stream: Long = 0, val logs: List<GatewayLog> = emptyList(),
    val week: List<GatewayDay> = emptyList(),
    val floor: String = "0", val threshold: String = "0", val pending: ProxyLogin? = null,
    val enabled: Boolean = running, val poolSettings: PoolSettings? = null, val pausedModels: Set<String> = emptySet(),
) {
    val address get() = "http://127.0.0.1:$port/v1"
    val modelGroups by lazy {
        channels.filter { it.ready }.flatMap { c ->
            c.models.distinct().map { ProxyModelRoute(c.provider, it, it !in c.closed) }
        }.groupBy { it.modelId }.map { (id, routes) -> ProxyModelGroup(id, routes, id in pausedModels) }
    }
    val models by lazy { modelGroups.filter { it.opened }.map { it.id } }
    fun snapshot(json: JSONObject): ProxyState {
        fun JSONObject.strings(key: String) = getJSONArray(key).let { array -> List(array.length()) { array.getString(it) } }
        val catalog = json.getJSONArray("providers")
        val providers = List(catalog.length()) { i ->
            val item = catalog.getJSONObject(i)
            ProxyProvider(item.getString("id"), item.getString("name"), item.getString("method"),
                item.getString("label"), item.getString("unit"))
        }
        val byId = providers.associateBy { it.id }
        val rows = json.getJSONArray("channels")
        val daily = json.getJSONArray("days")
        require(daily.length() == 7)
        val week = json.getJSONArray("week")
        require(week.length() == 7)
        val events = json.getJSONArray("logs")
        val auto = json.getJSONObject("automation")
        val history = auto.getJSONArray("history")
        val credit = CreditStatus(auto.getBoolean("enabled"), auto.getBoolean("alive"), auto.getBoolean("running"),
            auto.getInt("interval_minutes"),
            auto.getString("next"), auto.getString("zone"), auto.getString("notice"), List(history.length()) {
                val row = history.getJSONObject(it)
                CreditRun(row.getString("title"), row.getString("detail"))
            }, creditChannels(auto, providers))
        return copy(automation = credit, running = true, status = "运行中", providers = providers,
            pausedModels = if (json.has("paused_models")) json.strings("paused_models").toSet() else emptySet(),
            poolSettings = json.optJSONObject("policy_options")?.let { t ->
                PoolSettings(t.getBoolean("expiry_first"), t.getInt("window_hours"), t.getInt("minimum"),
                    t.getInt("cooldown"), t.getBoolean("auto_renew"), t.getInt("ahead_days"))
            },
            channels = List(rows.length()) { index ->
                val row = rows.getJSONObject(index)
                val accounts = row.getJSONArray("accounts")
                ProxyChannel(byId.getValue(row.getString("id")), row.getBoolean("enabled"), List(accounts.length()) {
                    val a = accounts.getJSONObject(it)
                    ProxyAccount(a.getString("name"), a.getString("status"), a.getString("credits"), a.getString("identity"),
                        AccountUsage.read(a.optJSONObject("usage")))
                }, row.strings("models"), row.strings("closed").toSet())
            }, strategy = json.getString("strategy"),
            days = List(7) { daily.getLong(it) },
            logs = List(events.length()) {
                val event = events.getJSONObject(it)
                GatewayLog(event.getString("time"), byId[event.getString("channel")]?.name ?: "本机网关",
                    event.getInt("code"), event.getLong("ms"),
                    authIssueLabel(event.optString("auth_issue"), event.getInt("code")))
            }, week = List(7) {
                GatewayDay.read(week.getJSONObject(it), byId)
            }, tokens = json.getLong("tokens"),
            stream = json.getLong("stream"), floor = json.getString("floor").removeSuffix(".0"), threshold = json.getString("threshold").removeSuffix(".0"))
    }
}
