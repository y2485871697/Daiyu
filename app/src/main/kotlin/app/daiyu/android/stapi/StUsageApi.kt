package app.daiyu.android.stapi

import app.daiyu.android.balance.BalanceJsonSyntax
import app.daiyu.android.diagnostics.RuntimeDiagnostics.StBalanceEvent
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.json.JSONTokener

/** Only the two fixed usage routes receive the complete ST credential. */
internal object StUsageApi {
    private const val GROUP = "https://api.123336.xyz/api/usage/group/"
    private const val TOKEN = "https://api.123336.xyz/api/usage/token/"
    private const val LIMIT = 64 * 1024L
    private val client = OkHttpClient.Builder()
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .callTimeout(8, TimeUnit.SECONDS).connectTimeout(5, TimeUnit.SECONDS)
        .addNetworkInterceptor { chain ->
            val response = chain.proceed(chain.request())
            // OkHttp can otherwise replay a 503 with Retry-After: 0.
            if (response.code == 503) response.newBuilder().removeHeader("Retry-After").build() else response
        }.build()

    class Limited(val delayMs: Long) : Exception()
    class Denied(val event: StBalanceEvent = StBalanceEvent.HTTP_DENIED) : Exception()
    class HttpError : Exception()
    class InvalidGroup : Exception()

    private fun <T> get(url: String, key: String, parse: (String, Boolean) -> T): T {
        val request = Request.Builder().url(url).get()
            .header("Authorization", "Bearer $key")
            .header("Cache-Control", "no-store").header("Accept", "application/json").build()
        return client.newCall(request).execute().use { response ->
            when (response.code) {
                429 -> throw Limited(retryDelay(response.header("Retry-After")))
                401, 403 -> throw Denied()
            }
            if (!response.isSuccessful) throw HttpError()
            val source = checkNotNull(response.body).source()
            check(!source.request(LIMIT + 1))
            val cacheHint = (response.header("Age")?.toLongOrNull() ?: 0L) > 0 ||
                response.header("CF-Cache-Status").equals("HIT", ignoreCase = true)
            parse(source.readByteArray().decodeToString(throwOnInvalidSequence = true), cacheHint)
        }
    }

    private fun retryDelay(header: String?): Long {
        val value = header?.trim() ?: return 600_000L
        value.toLongOrNull()?.let { return it.coerceIn(600L, 86400L) * 1000 }
        val date = runCatching {
            ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
        }.getOrNull() ?: return 600_000L
        return (date - System.currentTimeMillis()).coerceIn(600_000L, 86_400_000L)
    }

    fun group(key: String): StAccountInfo {
        val json = get(GROUP, key) { text, _ -> BalanceJsonSyntax(text) }
        if (json.select("/success") != "true") throw InvalidGroup()
        val group = json.label("/data/group", 64) ?: throw InvalidGroup()
        val ratio = when (val raw = json.select("/data/ratio")) {
            "\"auto\"" -> "自动"
            else -> {
                val value = decimal(raw)?.takeIf { it.signum() >= 0 } ?: throw InvalidGroup()
                "${value.stripTrailingZeros().toPlainString()}×"
            }
        }
        return StAccountInfo(group.ifEmpty { "继承" }, ratio, json.label("/data/desc", 256).orEmpty(), null, "—")
    }

    fun token(key: String, info: StAccountInfo) = get(TOKEN, key) { text, cacheHint ->
        parseTokenResponse(text, info, cacheHint)
    }

    internal fun parseTokenResponse(text: String, info: StAccountInfo, cacheHint: Boolean = false): Pair<StAccountInfo, StBalanceEvent> {
        // Strict parsing must finish first (including depth and duplicate checks). The second reader
        // only checks shape on a miss; it never supplies a monetary value or overrides rejection.
        val result = parseToken(BalanceJsonSyntax(text), info)
        if (result.first.balanceIssue != StBalanceIssue.MISSING) return result
        val evidence = try {
            val root = JSONObject(text)
            val data = root.optJSONObject("data")
            when {
                data == null -> StQuotaEvidence.OTHER_SHAPE
                data.has("user_quota") -> StQuotaEvidence.PARSER_MISMATCH
                result.second == StBalanceEvent.MISSING_QUOTA_ALLOWED -> StQuotaEvidence.ALLOWED
                result.second == StBalanceEvent.MISSING_QUOTA_DISABLED -> StQuotaEvidence.DISABLED
                root.opt("code") != true || root.opt("success") == false -> StQuotaEvidence.OTHER_SHAPE
                data.has("object") && data.opt("object") != "token_usage" -> StQuotaEvidence.OTHER_SHAPE
                data.opt("object") != "token_usage" && data.opt("unlimited_quota") !is Boolean &&
                    data.opt("total_available") !is Number -> StQuotaEvidence.OTHER_SHAPE
                cacheHint -> StQuotaEvidence.CACHE_HINT
                else -> StQuotaEvidence.TOKEN_ONLY
            }
        } catch (_: Exception) { StQuotaEvidence.UNVERIFIED }
        // ST's model-key contract: code=true + token data with the whole user_quota object
        // omitted signals unavailable permission. A null object, numeric zero, unexpected shape
        // or explicit allow=true is NOT this signal. Never infer a value from the token quota.
        val issue = when (evidence) {
            StQuotaEvidence.TOKEN_ONLY, StQuotaEvidence.DISABLED -> StBalanceIssue.NOT_ENABLED
            else -> StBalanceIssue.MISSING
        }
        return result.first.copy(balanceIssue = issue, quotaEvidence = evidence) to result.second
    }

    internal fun parseToken(json: BalanceJsonSyntax, info: StAccountInfo): Pair<StAccountInfo, StBalanceEvent> {
        if (json.select("/code") != "true" && json.select("/success") != "true") throw Denied(StBalanceEvent.API_DENIED)
        val balance = json.money("/data/user_quota/total_available")
        val quota = if (json.select("/data/unlimited_quota") == "true") "无限额"
            else json.money("/data/total_available") ?: "—"
        val event = when {
            balance != null -> StBalanceEvent.TOKEN_OK
            json.select("/data/user_quota") == "null" -> StBalanceEvent.NULL_USER_QUOTA
            json.select("/data/user_quota") == null -> when {
                // Shape diagnostics only. Never use a token limit or an unverified field as account money.
                json.select("/user_quota/total_available") != null -> StBalanceEvent.ROOT_USER_QUOTA
                json.select("/data/allow_user_quota_query") == "true" -> StBalanceEvent.MISSING_QUOTA_ALLOWED
                json.select("/data/allow_user_quota_query") == "false" -> StBalanceEvent.MISSING_QUOTA_DISABLED
                else -> StBalanceEvent.NO_USER_QUOTA
            }
            json.select("/data/user_quota/total_available").let { it == null || it == "null" } -> StBalanceEvent.NO_ACCOUNT_AMOUNT
            else -> StBalanceEvent.INVALID_AMOUNT
        }
        val issue = when (event) {
            StBalanceEvent.TOKEN_OK -> null
            StBalanceEvent.NULL_USER_QUOTA, StBalanceEvent.NO_ACCOUNT_AMOUNT -> StBalanceIssue.EMPTY
            StBalanceEvent.INVALID_AMOUNT, StBalanceEvent.ROOT_USER_QUOTA -> StBalanceIssue.BAD_FORMAT
            else -> StBalanceIssue.MISSING
        }
        return info.copy(balance = balance, quota = quota, balanceIssue = issue, quotaEvidence = null) to event
    }

    // Use the strict, duplicate-rejecting balance parser; never coerce null/missing to zero.
    private fun BalanceJsonSyntax.label(path: String, limit: Int): String? {
        val raw = select(path)?.takeIf { it.startsWith('"') } ?: return null
        val text = (JSONTokener(raw).nextValue() as? String)?.trim() ?: return null
        return text.takeIf { it.length <= limit && !it.contains("sk-", ignoreCase = true) &&
            it.none { c -> c.isISOControl() || c in '\u202a'..'\u202e' || c in '\u2066'..'\u2069' } }
    }

    private fun BalanceJsonSyntax.money(path: String): String? {
        val raw = select(path) ?: return null
        val amount = decimal(if (raw.startsWith('"')) JSONTokener(raw).nextValue() as? String else raw) ?: return null
        return "¥" + amount.divide(BigDecimal(500_000), 2, RoundingMode.HALF_UP).toPlainString()
    }

    private fun decimal(raw: String?): BigDecimal? = raw?.takeIf { it.length in 1..48 }
        ?.toBigDecimalOrNull()?.takeIf { it.scale() in -16..24 && it.precision() <= 32 }
}
