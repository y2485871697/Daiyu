package app.daiyu.android.stapi

import app.daiyu.android.balance.BalancePersistence
import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.diagnostics.RuntimeDiagnostics.StBalanceEvent
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/** Transient, closed classifications of the current response. Never store the response or a key identifier. */
enum class StQuotaEvidence { TOKEN_ONLY, CACHE_HINT, ALLOWED, DISABLED, OTHER_SHAPE, PARSER_MISMATCH, UNVERIFIED }

enum class StBalanceIssue { NOT_ENABLED, MISSING, EMPTY, BAD_FORMAT, DENIED, LIMITED, UNAVAILABLE }

/** Display values only; neither credentials nor raw HTTP diagnostics enter the UI. */
data class StAccountInfo(
    val group: String,
    val ratio: String,
    val desc: String,
    val balance: String?,
    val quota: String,
    val balanceIssue: StBalanceIssue? = null,
    val quotaEvidence: StQuotaEvidence? = null,
)

object StAccountService {
    // Background inventory is not a reason to poll every key. Only visible group labels
    // use the short interval, independently of the automatic or separate balance source.
    private const val VISIBLE_GROUP_INTERVAL = 10_000L
    private const val GROUP_COALESCE = 2_000L
    private const val GROUP_TTL = 24 * 60 * 60_000L
    private const val BALANCE_TTL = 10 * 60_000L
    private const val RETRY = 60_000L
    // An authenticated response missing the account field is not a successful balance sample.
    // Retry only on demand (including the visible card); never shorten a transport cooldown.
    internal fun tokenInterval(issue: StBalanceIssue?): Long = when (issue) {
        StBalanceIssue.NOT_ENABLED, StBalanceIssue.MISSING, StBalanceIssue.EMPTY -> RETRY
        else -> BALANCE_TTL
    }

    // A foreground transition or registry change can wake the entire provider list. Do not turn
    // a single visible-card recheck into a minute-by-minute poll of every permission miss.
    internal fun tokenDue(record: StCacheRecord, now: Long, background: Boolean): Boolean {
        if (record.tokenDueAt > now || record.limitedUntil > now) return false
        if (background && record.info?.balanceIssue == StBalanceIssue.NOT_ENABLED && record.tokenDueAt > 0) {
            return now - record.tokenDueAt >= BALANCE_TTL - RETRY
        }
        return true
    }

    // Coming back from the console must not restart a full minute on a cached miss.
    internal fun remainingRecheck(record: StCacheRecord, now: Long): Long? {
        if (tokenInterval(record.info?.balanceIssue) != RETRY) return null
        return (maxOf(record.tokenDueAt, record.limitedUntil) - now).coerceAtLeast(0L)
    }

    internal suspend fun recheckDelay(key: String): Long? = withAccount(key) {
        remainingRecheck(it.record, System.currentTimeMillis())
    }

    private const val INVALID = "无法确认 ST API 分组，请检查密钥和分组配置"
    private const val LIMITED = "ST API 查询过于频繁，请稍后再试"
    private const val UNAVAILABLE = "ST API 分组暂不可用，请稍后再试"

    internal class Account(initial: StCacheRecord = StCacheRecord()) {
        val lock = Mutex()
        val state = MutableStateFlow(initial.info)
        val view = state.asStateFlow()
        @Volatile var record = initial
            private set
        var lastError: String? = null
            private set
        var callers = 0

        // Under the same per-key lock as admission and token refresh. A timestamp-only tick
        // advances the in-memory deadline without rewriting the encrypted account collection.
        suspend fun publish(next: StCacheRecord, failure: String?, persist: suspend () -> Unit, live: Boolean = false) {
            val previous = record
            if (next == previous) return
            lastError = failure
            record = next
            state.value = next.info
            if (!live || next != previous.copy(groupAt = next.groupAt)) persist()
        }

        suspend fun visibleGroupTick(opening: Boolean, now: () -> Long, persist: suspend () -> Unit,
            fetch: suspend () -> StAccountInfo): Long = lock.withLock {
            val time = now()
            val blocked = maxOf(record.retryAt, record.limitedUntil)
            if (blocked > time) return@withLock blocked - time
            val age = time - record.groupAt
            val interval = if (opening) GROUP_COALESCE else VISIBLE_GROUP_INTERVAL
            if (record.info != null && age in 0L until interval) {
                return@withLock VISIBLE_GROUP_INTERVAL - age
            }
            val (next, failure) = readGroup(record, now, fetch)
            publish(next, failure, persist, live = true)
            if (failure == null) VISIBLE_GROUP_INTERVAL
            else (maxOf(next.limitedUntil, next.retryAt) - now()).coerceAtLeast(1_000L)
        }
    }

    private val accounts = LinkedHashMap<String, Account>(16, .75f, true)
    private val network = Semaphore(3)
    private val cache = StAccountCache()

    /** Called once by the activity data source, before loading any ST providers. */
    internal fun attach(store: BalancePersistence) = cache.attach(store)

    /** Admission requires an actual successful group check, never a stale fallback. */
    suspend fun lookup(key: String): StAccountInfo = query(key, admission = true)

    suspend fun refresh(key: String, allowBalance: Boolean = true, background: Boolean = false): StAccountInfo =
        query(key, admission = false, allowBalance = allowBalance, background = background)

    /** Local only. The picker receives a read-only flow, not a key, digest or network callback. */
    internal suspend fun observe(key: String): StateFlow<StAccountInfo?>? {
        if (!valid(key)) return null
        return withAccount(key) { it.view }
    }

    /** Caller owns visibility. No account balance or token endpoint is involved in this loop. */
    internal suspend fun followGroup(key: String, expected: StateFlow<StAccountInfo?>? = null) {
        if (!valid(key)) return
        withAccount(key) { account ->
            if (expected != null && account.view !== expected) return@withAccount
            var opening = true
            while (currentCoroutineContext().isActive) {
                val wait = account.visibleGroupTick(opening, System::currentTimeMillis, ::persistAccounts) {
                    StUsageApi.group(key)
                }
                opening = false
                delay(wait)
            }
        }
    }

    private suspend fun persistAccounts() {
        cache.save { synchronized(accounts) { accounts.mapValues { it.value.record } } }
    }

    private suspend fun readGroup(previous: StCacheRecord, now: () -> Long,
        fetch: suspend () -> StAccountInfo): Pair<StCacheRecord, String?> {
        return try {
            val group = network.withPermit {
                currentCoroutineContext().ensureActive()
                fetch()
            }
            val info = previous.info?.copy(group = group.group, ratio = group.ratio, desc = group.desc) ?: group
            previous.copy(info = info, groupAt = now(), retryAt = 0, limitedUntil = 0) to null
        } catch (e: CancellationException) { throw e }
        catch (e: StUsageApi.Limited) {
            previous.copy(limitedUntil = now() + e.delayMs) to LIMITED
        } catch (e: Exception) {
            if (e is StUsageApi.InvalidGroup || e is StUsageApi.Denied) {
                StCacheRecord(retryAt = now() + BALANCE_TTL) to INVALID
            } else {
                previous.copy(retryAt = now() + RETRY) to UNAVAILABLE
            }
        }
    }

    private fun valid(key: String) = key.length in 4..8192 && key.startsWith("sk-") && key.all { it.code in 33..126 }

    private suspend fun <T> withAccount(key: String, block: suspend (Account) -> T): T = withContext(Dispatchers.IO) {
        val id = Base64.getUrlEncoder().withoutPadding().encodeToString(
            MessageDigest.getInstance("SHA-256").digest(key.toByteArray()))
        cache.restore { saved ->
            synchronized(accounts) {
                saved.forEach { (digest, record) -> accounts.putIfAbsent(digest, Account(record)) }
            }
        }
        val account = synchronized(accounts) { accounts.getOrPut(id) { Account() }.also { it.callers++ } }
        try {
            block(account)
        } finally {
            synchronized(accounts) {
                account.callers--
                if (accounts.size > 128) accounts.entries.firstOrNull {
                    it.value.callers == 0 && it.value.state.subscriptionCount.value == 0
                }?.let { accounts.remove(it.key) }
            }
        }
    }

    private suspend fun query(key: String, admission: Boolean, allowBalance: Boolean = true, background: Boolean = false): StAccountInfo {
        require(valid(key)) { "请输入完整的 sk- 密钥" }
        val epoch = RuntimeDiagnostics.currentEpoch()
        fun trace(event: StBalanceEvent) = RuntimeDiagnostics.stBalance(epoch, event)
        return withAccount(key) { account ->
            val before = account.record
            account.lock.withLock {
                val previous = account.record
                val now = System.currentTimeMillis()
                if (previous.limitedUntil > now) {
                    trace(StBalanceEvent.GROUP_BLOCKED)
                    if (admission) error(LIMITED)
                    return@withLock previous.info ?: error(LIMITED)
                }
                // Concurrent admissions share success or failure, but a later lookup must revalidate.
                if (admission && previous !== before && previous.retryAt > now) error(account.lastError ?: UNAVAILABLE)
                val checkGroup = if (admission) previous.groupAt == before.groupAt || previous.info == null else
                    (previous.info == null || now - previous.groupAt !in 0L until GROUP_TTL) && previous.retryAt <= now
                val checkToken = allowBalance && tokenDue(previous, now, background)
                if (!checkToken) trace(when {
                    !allowBalance -> StBalanceEvent.BALANCE_DISABLED
                    previous.info?.balance == null -> StBalanceEvent.COOLDOWN_EMPTY
                    else -> StBalanceEvent.COOLDOWN_AVAILABLE
                })
                if (!checkGroup && !checkToken) return@withLock previous.info ?: error(account.lastError ?: UNAVAILABLE)
                var next = previous
                var failure: String? = null
                if (checkGroup) {
                    val result = readGroup(previous, System::currentTimeMillis) { StUsageApi.group(key) }
                    next = result.first
                    failure = result.second
                }
                val info = next.info
                if (checkToken && (failure != null || info == null)) trace(StBalanceEvent.GROUP_FAILED)
                if (failure == null && info != null && checkToken) {
                    currentCoroutineContext().ensureActive()
                    // A token cooldown must not block a successful group admission.
                    var delayMs = BALANCE_TTL
                    val updated = try {
                        val (result, event) = network.withPermit { StUsageApi.token(key, info) }
                        trace(event)
                        delayMs = tokenInterval(result.balanceIssue)
                        result
                    } catch (e: CancellationException) { throw e }
                    catch (e: StUsageApi.Limited) {
                        trace(StBalanceEvent.RATE_LIMITED)
                        delayMs = e.delayMs
                        info.copy(quotaEvidence = null, balanceIssue = StBalanceIssue.LIMITED)
                    } catch (e: StUsageApi.Denied) {
                        trace(e.event)
                        info.copy(balance = null, quota = "—", quotaEvidence = null, balanceIssue = StBalanceIssue.DENIED)
                    } catch (e: Exception) {
                        trace(when (e) {
                            is StUsageApi.HttpError -> StBalanceEvent.HTTP_ERROR
                            is java.io.IOException -> StBalanceEvent.NETWORK_ERROR
                            else -> StBalanceEvent.INVALID_RESPONSE
                        })
                        info.copy(quotaEvidence = null, balanceIssue = StBalanceIssue.UNAVAILABLE)
                    }
                    next = next.copy(info = updated, tokenDueAt = System.currentTimeMillis() + delayMs)
                }
                account.publish(next, failure, ::persistAccounts)
                if (admission && failure != null) error(failure)
                next.info ?: error(failure ?: account.lastError ?: UNAVAILABLE)
            }
        }
    }
}
