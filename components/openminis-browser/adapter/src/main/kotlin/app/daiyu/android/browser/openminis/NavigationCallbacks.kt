package app.daiyu.android.browser.openminis

import java.net.URI
import java.util.Locale

/**
 * GuardedClient 统一处理固定管理器的 navigationDeferred 和历史写入回调。
 * 生命周期调用在主线程执行；同步锁同时协调请求线程发起的资源退役。
 *
 * WebView 无法区分同一 URL 的迟到完成回调和新加载的完成回调，因此隔离先前轮次出现过的 URL。
 * 新 URL 可继续导航；导航完成后仍可读取页面。
 *
 * FINISHED 表示已转发匹配的主框架完成回调；DOM 和渲染稳定性另行等待。
 */
internal class NavigationCallbacks(
    private val live: () -> Boolean,
    private val approveHistory: (url: String, title: String) -> Boolean,
    private val reject: (String) -> Unit,
    private val permits: (String?) -> Boolean = OpenMinisNavigationPolicy::permits,
    private val nowNanos: () -> Long = System::nanoTime,
    private val withoutHistory: (() -> Unit) -> Unit = { it() },
    private val diagnostic: (String) -> Unit = {},
) {
    internal enum class Phase { IDLE, AWAITING_START, LOADING, FORWARDING, FINISHED, QUARANTINED }

    @Volatile
    var phase: Phase = Phase.IDLE
        private set
    private val used = mutableSetOf<String>()
    private val epochUrls = mutableSetOf<String>()
    private val started = mutableSetOf<String>()
    private var current: String? = null
    private var pending: String? = null
    private var directLoadSeen = false
    private var begunNanos = 0L
    private var budgetNanos = 0L

    var manualSequence: Long = 0
        private set
    @Volatile var isManual: Boolean = false
        private set

    @Synchronized fun hasObservedNavigation(): Boolean = used.isNotEmpty()

    @Synchronized fun enterManual() {
        check(phase == Phase.IDLE) { "BROWSER_OPENMINIS_NATIVE_ACTIVE" }
        isManual = true
    }

    @Synchronized fun leaveManual() {
        check(phase == Phase.IDLE) { "BROWSER_OPENMINIS_NATIVE_ACTIVE" }
        isManual = false
    }

    @Synchronized fun manualOverride(url: String, mainFrame: Boolean): Boolean {
        if (!isManual || !available()) return false
        if (!mainFrame) return permits(url)
        val key = permittedKey(url) ?: return false
        if (phase == Phase.IDLE) {
            used += key
            epochUrls += key
            pending = key
            directLoadSeen = true
            begunNanos = 0L
            budgetNanos = 0L
            phase = Phase.AWAITING_START
            return true
        }
        if (phase !in setOf(Phase.AWAITING_START, Phase.LOADING)) return fail("BROWSER_OPENMINIS_NAVIGATION_UNKNOWN")
        if (key == pending) return true
        used += key
        epochUrls += key
        pending = key
        return true
    }

    @Synchronized fun cancelManualLoad() {
        if (!isManual || phase == Phase.QUARANTINED) return
        current = null; pending = null; epochUrls.clear(); started.clear()
        directLoadSeen = false; begunNanos = 0L; budgetNanos = 0L; phase = Phase.IDLE
    }

    @Synchronized
    fun begin(url: String, timeoutMillis: Long = 8_000): Boolean {
        if (isManual) return false
        if (!available()) return false
        if (phase != Phase.IDLE) return unknown("begin_while_active")
        require(timeoutMillis in 1..60_000)
        begunNanos = nowNanos()
        // Keep the host main-frame completion window capped at 30 seconds.
        // A later finish cannot retroactively confirm an expired navigation.
        budgetNanos = minOf(timeoutMillis, 30_000) * 1_000_000
        val key = permittedKey(url) ?: return false
        if (key in used) return fail("BROWSER_OPENMINIS_NAVIGATION_URL_REUSE")
        // The command itself reserves the URL even if loadUrl/start never arrives.
        used += key
        epochUrls += key
        pending = key
        directLoadSeen = false
        phase = Phase.AWAITING_START
        return true
    }

    /** The actual manager loadUrl must match the admitted command; no spontaneous direct loads. */
    @Synchronized
    fun directLoad(url: String): Boolean {
        if (!available()) return false
        val key = permittedKey(url) ?: return false
        if (phase != Phase.AWAITING_START || directLoadSeen || key != pending) {
            return unknown("direct_load_mismatch")
        }
        directLoadSeen = true
        return true
    }

    /** Modern override identifies the main frame. Subframes never gain history approval. */
    @Synchronized
    fun allowOverride(url: String, mainFrame: Boolean): Boolean {
        if (!available()) return false
        if (!mainFrame) return permits(url)
        // WebView has not started this page-initiated navigation. Returning false here
        // makes GuardedClient cancel it without revoking the confirmed document. An
        // unexpected onPageStarted (i.e. actual delivery) still quarantines the view.
        if (phase == Phase.IDLE) return false
        val key = permittedKey(url) ?: return false
        if (!directLoadSeen || phase !in setOf(Phase.AWAITING_START, Phase.LOADING)) {
            return unknown("override_without_active_load")
        }
        if (key == pending) return true
        // Repeated/same-document main-frame navigation is ambiguous too. Fail before upstream.
        if (key in used) return fail("BROWSER_OPENMINIS_NAVIGATION_URL_REUSE")
        used += key
        epochUrls += key
        pending = key
        return true
    }

    @Synchronized
    fun onStarted(url: String?): Boolean {
        if (!available()) return false
        val key = permittedKey(url) ?: return false
        if (isManual && phase == Phase.IDLE) {
            if (key in used || !manualOverride(checkNotNull(url), true)) return false
        }
        if (isManual && (pending != null && key != pending && key in used ||
                pending == null && phase == Phase.LOADING && key in used && key != current)) return false
        if (!directLoadSeen || phase !in setOf(Phase.AWAITING_START, Phase.LOADING)) {
            return unknown("start_without_active_load")
        }
        if (isManual) {
            manualSequence++
            used += key
            epochUrls += key
            current = key
            pending = null
            phase = Phase.LOADING
            return true
        }
        if (key in started || (key in used && key !in epochUrls)) {
            return fail("BROWSER_OPENMINIS_NAVIGATION_URL_REUSE")
        }
        if (pending != null && key != pending) {
            return unknown("start_pending_mismatch")
        }
        if (key !in epochUrls) {
            // Some WebView redirect paths have a start without an override callback.
            if (phase != Phase.LOADING) return unknown("start_without_redirect_override")
            used += key
            epochUrls += key
        }
        started += key
        current = key
        pending = null
        phase = Phase.LOADING
        return true
    }

    /**
     * 统一转发 upstream.onPageFinished，完成 deferred 并写入全局历史。
     * 过滤过期、重复、尚未开始或已被替换的完成回调；visibleUrl 用作附加一致性检查。
     */
    @Synchronized
    fun onFinished(url: String?, title: String, visibleUrl: String?, forward: () -> Unit): Boolean {
        if (!available()) return false
        val key = permittedKey(url) ?: return false
        if (phase != Phase.LOADING || key != current || pending != null) {
            // Even an unmatched observed callback taints that URL for future epochs. It must
            // not become eligible merely because we did not forward its earlier finish.
            used += key
            return false
        }
        if (key != keyOf(visibleUrl)) {
            if (isManual) { used += key; return false }
            return unknown("finish_visible_mismatch")
        }
        if (isManual) {
            current = null
            pending = null
            epochUrls.clear()
            started.clear()
            directLoadSeen = false
            begunNanos = 0L
            budgetNanos = 0L
            phase = Phase.IDLE
            return true
        }
        // The host may suppress history persistence without forbidding normal navigation.
        val recordHistory = try { approveHistory(checkNotNull(url), title) } catch (_: Exception) { false }
        if (!available()) return false
        phase = Phase.FORWARDING
        return try {
            if (recordHistory) forward() else withoutHistory(forward)
            if (!available() || phase != Phase.FORWARDING) return false
            phase = Phase.FINISHED
            true
        } catch (_: Exception) {
            unknown("forward_callback_failed")
        }
    }

    /** 收到匹配完成回调且未超时才确认成功；否则拒绝并隔离，即使上游返回成功。 */
    @Synchronized
    fun returned(success: Boolean): Boolean {
        if (isManual) return false
        if (!available()) return false
        if (!success || phase != Phase.FINISHED) return unknown("returned_without_finish")
        current = null
        pending = null
        epochUrls.clear()
        started.clear()
        directLoadSeen = false
        phase = Phase.IDLE
        return true
    }

    @Synchronized
    fun failed(reason: String = "BROWSER_OPENMINIS_NAVIGATION_FAILED") {
        if (phase != Phase.QUARANTINED) fail(reason)
    }

    /** Cancellation/unknown executions are terminal; no late callback can re-arm the manager. */
    @Synchronized
    fun retire() { phase = Phase.QUARANTINED }

    private fun available(): Boolean {
        if (phase == Phase.QUARANTINED) return false
        if (!live()) { phase = Phase.QUARANTINED; return false }
        if (phase in setOf(Phase.AWAITING_START, Phase.LOADING, Phase.FORWARDING) &&
            budgetNanos > 0 && nowNanos() - begunNanos >= budgetNanos) {
            return fail("BROWSER_OPENMINIS_NAVIGATION_TIMEOUT")
        }
        return true
    }

    private fun permittedKey(url: String?): String? {
        if (!permits(url)) { fail("BROWSER_OPENMINIS_PAGE_URL_BLOCKED"); return null }
        return keyOf(url) ?: run { fail("BROWSER_OPENMINIS_PAGE_URL_BLOCKED"); null }
    }


    private fun unknown(stage: String): Boolean {
        // Only constant transitions and enum/counter fields; never web content.
        runCatching { diagnostic("$stage:phase=$phase:started=${started.size}:epoch=${epochUrls.size}") }
        return fail("BROWSER_OPENMINIS_NAVIGATION_UNKNOWN")
    }

    private fun fail(reason: String): Boolean {
        if (phase != Phase.QUARANTINED) {
            phase = Phase.QUARANTINED
            reject(reason)
        }
        return false
    }

    private fun keyOf(url: String?): String? {
        return try {
            val uri = URI(url ?: return null).normalize()
            val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
            val host = uri.host?.lowercase(Locale.ROOT) ?: return null
            val port = when {
                uri.port == -1 || (scheme == "https" && uri.port == 443) ||
                    (scheme == "http" && uri.port == 80) -> ""
                else -> ":${uri.port}"
            }
            // Fragment changes do not produce a new main-frame document. Treat them as reuse.
            "$scheme://$host$port${uri.rawPath.orEmpty().ifEmpty { "/" }}" +
                (uri.rawQuery?.let { "?$it" } ?: "")
        } catch (_: Exception) { null }
    }
}
