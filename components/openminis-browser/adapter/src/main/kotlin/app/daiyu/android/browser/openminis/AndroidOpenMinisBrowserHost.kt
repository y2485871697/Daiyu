package app.daiyu.android.browser.openminis

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.http.SslError
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import app.daiyu.android.browser.bridge.BrowserCommand
import app.daiyu.android.browser.bridge.BrowserExecutionResult
import app.daiyu.android.browser.host.BrowserToolTakeoverToken
import app.daiyu.android.browser.host.BrowserTabLifecycle
import app.daiyu.android.browser.runtime.AsyncBrowserBackend
import app.daiyu.android.browser.runtime.UiDispatcher
import app.daiyu.android.browser.session.BrowserSessionRegistry
import app.daiyu.android.browser.session.BrowserTabLease
import com.openminis.app.browser.BrowserAction
import com.openminis.app.browser.BrowserActionInput
import com.openminis.app.browser.BrowserActionResult
import com.openminis.app.browser.BrowserUseManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.yield
import java.io.ByteArrayInputStream
import java.util.concurrent.CompletableFuture

data class BrowserVisiblePage(
    val url: String, val title: String, val history: List<Pair<String, String>>,
    val canGoBack: Boolean = false, val canGoForward: Boolean = false,
    val loading: Boolean = false,
)

data class BrowserVisibleConfiguration(
    val profile: com.openminis.app.browser.UserAgentProfile = com.openminis.app.browser.UserAgentProfile.MOBILE_CHROME,
    val customUserAgent: String? = null, val width: Int = 0, val height: Int = 0,
)

enum class BrowserVisibleAction { BACK, FORWARD, RELOAD, STOP }

fun interface BrowserVisibleDownload {
    fun request(url: String, userAgent: String, disposition: String?, mime: String?)
}

/** 绑定到单个界面挂载实例的句柄，与面向模型的标签 ID 分开。 */
class BrowserVisibleAttachment internal constructor(
    private val ui: UiDispatcher,
    private val navigateAction: (String) -> Unit,
    private val loadingAction: () -> Boolean,
    private val detachAction: () -> Unit,
    private val pageAction: () -> BrowserVisiblePage = { BrowserVisiblePage("", "", emptyList()) },
    private val controlAction: (BrowserVisibleAction) -> Unit = {},
    private val configureAction: (BrowserVisibleConfiguration) -> Unit = {},
    private val downloadAction: (BrowserVisibleDownload?) -> Unit = {},
) : AutoCloseable {
    private var closed = false
    fun navigate(url: String) {
        check(ui.isUiThread()) { "BROWSER_DISPATCH_NOT_UI" }
        check(!closed) { "BROWSER_VISIBLE_CLOSED" }
        navigateAction(url)
    }
    val isLoading: Boolean get() {
        check(ui.isUiThread()) { "BROWSER_DISPATCH_NOT_UI" }
        check(!closed) { "BROWSER_VISIBLE_CLOSED" }
        return loadingAction()
    }
    fun page(): BrowserVisiblePage {
        check(ui.isUiThread()) { "BROWSER_DISPATCH_NOT_UI" }
        check(!closed) { "BROWSER_VISIBLE_CLOSED" }
        return pageAction()
    }
    fun control(action: BrowserVisibleAction) { check(!closed); controlAction(action) }
    fun configure(configuration: BrowserVisibleConfiguration) { check(!closed); configureAction(configuration) }
    fun downloads(listener: BrowserVisibleDownload?) { check(!closed); downloadAction(listener) }
    override fun close() {
        check(ui.isUiThread()) { "BROWSER_DISPATCH_NOT_UI" }
        if (closed) return
        closed = true
        detachAction()
    }
}

/** Android 浏览器宿主适配器，与队列端口和 BrowserToolSession 共用一个注册表。
 * 管理器创建、导航和 Cookie 配置推迟到实际使用时执行。
 */
class AndroidOpenMinisBrowserHost(
    context: Context,
    sessions: BrowserSessionRegistry,
    private val ui: UiDispatcher,
    historyApproval: OpenMinisHistoryApproval = OpenMinisHistoryApproval.DENY,
    createTimeoutMillis: Long = 5_000,
    operationTimeoutMillis: Long = 8_000,
    // Trusted composition/test seam only. Policy always runs before this request-thread hook.
    requestOverride: ((WebResourceRequest) -> WebResourceResponse?)? = null,
) : AsyncBrowserBackend, BrowserTabLifecycle {
    private val delegate = LeaseBrowserHost(
        sessions, ui, Dispatchers.Main,
        { lease, reject, live ->
            val application = context.applicationContext
            val cache = application.cacheDir.toPath().toRealPath().toFile()
            // Normalize the trusted app-cache alias before the pinned producer appends its filename.
            val browserContext = object : ContextWrapper(application) {
                override fun getCacheDir() = cache
            }
            AndroidBlankResource(browserContext, sessions, ui, lease, reject, live, historyApproval, requestOverride, operationTimeoutMillis)
        },
        createTimeoutMillis, operationTimeoutMillis,
    )

    override val supportsTakeover: Boolean get() = delegate.supportsTakeover
    override fun create(lease: BrowserTabLease) = delegate.create(lease)
    override fun rebind(allocation: BrowserTabLease, lease: BrowserTabLease) = delegate.rebind(allocation, lease)
    override fun takeoverIdle(allocation: BrowserTabLease, lease: BrowserTabLease) = delegate.takeoverIdle(allocation, lease)

    override fun beforeReleaseTakeover(allocation: BrowserTabLease, lease: BrowserTabLease) =
        delegate.beforeReleaseTakeover(allocation, lease)

    private fun <T> withVisibleResource(
        token: BrowserToolTakeoverToken, requireIdle: Boolean,
        block: (AndroidBlankResource, BrowserTabLease) -> T,
    ): T {
        check(ui.isUiThread()) { "BROWSER_DISPATCH_NOT_UI" }
        return token.session.withTakenOverTab(token) { allocation, lease ->
            delegate.withTakenOverResource(allocation, lease, requireIdle) {
                block(it as AndroidBlankResource, lease)
            }
        }
    }

    /** Reuses the original WebView; no navigation or tab creation occurs here. */
    fun attach(token: BrowserToolTakeoverToken, container: ViewGroup): BrowserVisibleAttachment =
        withVisibleResource(token, requireIdle = true) { resource, lease ->
            val identity = Any()
            resource.attach(identity, container, lease)
            BrowserVisibleAttachment(ui,
                navigateAction = { url ->
                    withVisibleResource(token, requireIdle = false) { current, _ ->
                        check(current === resource) { "BROWSER_STALE_TAB" }
                        resource.navigateVisible(identity, url)
                    }
                },
                loadingAction = {
                    withVisibleResource(token, requireIdle = false) { current, _ ->
                        check(current === resource) { "BROWSER_STALE_TAB" }
                        resource.visibleLoading(identity)
                    }
                },
                // Cleanup remains legal after token/owner revocation, for this instance only.
                detachAction = { resource.detach(identity) },
                pageAction = {
                    withVisibleResource(token, requireIdle = false) { current, _ ->
                        check(current === resource) { "BROWSER_STALE_TAB" }
                        resource.visiblePage(identity)
                    }
                },
                controlAction = { action -> withVisibleResource(token, requireIdle = false) { current, _ ->
                    check(current === resource) { "BROWSER_STALE_TAB" }; resource.controlVisible(identity, action)
                } },
                configureAction = { configuration -> withVisibleResource(token, requireIdle = false) { current, _ ->
                    check(current === resource) { "BROWSER_STALE_TAB" }; resource.configureVisible(identity, configuration)
                } },
                downloadAction = { listener -> withVisibleResource(token, requireIdle = false) { current, _ ->
                    check(current === resource) { "BROWSER_STALE_TAB" }; resource.downloadVisible(identity, listener)
                } },
            )
        }

    fun retryCleanup(lease: BrowserTabLease) = delegate.retryCleanup(lease)
    fun cleanupFailure(lease: BrowserTabLease): Exception? = delegate.cleanupFailure(lease)
    fun closeWithResult() = delegate.closeWithResult()
    fun closeStatus() = delegate.closeStatus()
    /** Trusted UI-side cookie composition lookup; delegate fences the complete execution lease. */
    fun currentUrl(lease: BrowserTabLease): String? = withReadableResource(lease, AndroidBlankResource::currentUrl)

    /** Bounded UI metadata only; does not navigate, attach, or interfere with an active command. */
    fun modelPage(lease: BrowserTabLease): BrowserVisiblePage? = withReadableResource(lease, AndroidBlankResource::modelPage)

    private fun <T> withReadableResource(lease: BrowserTabLease, read: (AndroidBlankResource) -> T): T? {
        check(ui.isUiThread()) { "BROWSER_DISPATCH_NOT_UI" }
        return try {
            delegate.withResource(lease) { read(it as AndroidBlankResource) }
        } catch (failure: IllegalStateException) {
            if (failure.message in setOf(
                    "BROWSER_SESSION_MISSING", "BROWSER_SESSION_CLOSED", "BROWSER_STALE_SESSION",
                    "BROWSER_STALE_TAB", "BROWSER_TAB_MISSING", "BROWSER_TAKEN_OVER",
                    "BROWSER_OPENMINIS_RESOURCE_MISSING", "BROWSER_OPENMINIS_RESOURCE_RETIRED",
                )) null else throw failure
        }
    }
    override fun close(lease: BrowserTabLease) = delegate.close(lease)
    override fun cancel(lease: BrowserTabLease) = delegate.cancel(lease)
    override fun execute(command: BrowserCommand, lease: BrowserTabLease): CompletableFuture<BrowserExecutionResult> =
        delegate.execute(command, lease)
}

/** One logical tab. Each model navigation gets a WebView that has never loaded a
 * document. A WebViewClient callback has no navigation ID; changing clients on the
 * same WebView (or just clearing the URL set) would still admit stale finishes.
 * Keep a bounded native back/forward stack without navigating or replaying URLs. */
private class AndroidBlankResource(
    private val context: Context,
    private val sessions: BrowserSessionRegistry,
    private val ui: UiDispatcher,
    private var lease: BrowserTabLease,
    private val reject: (String) -> Unit,
    private val live: () -> Boolean,
    private val history: OpenMinisHistoryApproval,
    private val requestOverride: ((WebResourceRequest) -> WebResourceResponse?)?,
    private val operationTimeoutMillis: Long,
) : BlankBrowserResource {
    private data class Attachment(
        val identity: Any, val parent: ViewGroup, val lease: BrowserTabLease,
        var download: BrowserVisibleDownload? = null,
    )
    @Volatile private var revoked = false
    @Volatile private var selected = Any()
    private val pages = mutableListOf<AndroidPageResource>()
    private var index = 0
    private var attachment: Attachment? = null
    private var cleanupFailure: Exception? = null
    @Volatile private var active = newPage(selected).also { pages.add(it) }

    private fun newPage(identity: Any) = AndroidPageResource(context, sessions, ui, lease, reject, live,
        history, requestOverride, operationTimeoutMillis, identity, selected = { !revoked && selected === identity },
        rendererGone = { if (!revoked) reject("BROWSER_OPENMINIS_RENDERER_FAILED") })

    override fun initialize() = active.initialize()
    override val isIdle: Boolean get() = !revoked && active.isIdle
    override fun rebind(lease: BrowserTabLease) {
        active.rebind(lease)
        this.lease = lease
    }
    override fun beforeReleaseTakeover() = active.beforeReleaseTakeover()
    override fun revokeAdmission() { revoked = true }
    override fun destroy() {
        revoked = true
        attachment = null
        pages.toList().forEach(::dispose)
        pages.clear()
        cleanupFailure?.let { throw it }
    }

    private fun dispose(page: AndroidPageResource) {
        try { page.destroy() } catch (failure: Exception) {
            cleanupFailure?.addSuppressed(failure) ?: run { cleanupFailure = failure }
        }
    }

    private fun dropForward() {
        while (pages.lastIndex > index) dispose(pages.removeAt(pages.lastIndex))
        cleanupFailure?.let { throw it }
    }

    private fun isolateNavigation() {
        if (active.acceptsFirstModelNavigation()) return
        val previous = active
        dropForward()
        val configuration = previous.configuration()
        val identity = Any()
        val page = newPage(identity)
        pages.add(page) // Keep cleanup ownership even if configuration or layout throws.
        previous.limitNativeForward()
        selected = identity
        previous.pause()
        index = pages.lastIndex
        active = page
        page.initialize()
        page.applyConfiguration(configuration)
        if (pages.size > MAX_LIVE_PAGES_PER_TAB) {
            dispose(pages.removeAt(0))
            index--
            cleanupFailure?.let { throw it }
        }
    }

    private fun traverse(step: Int): Boolean {
        if (active.hasNativeHistory(step) || index + step !in pages.indices) return false
        val previous = active
        val next = pages[index + step]
        val visible = attachment
        val configuration = previous.configuration()
        try {
            if (visible != null) {
                previous.detach(visible.identity)
                previous.beforeReleaseTakeover()
            }
            next.rebind(lease)
            selected = next.identity
            previous.pause()
            index += step
            active = next
            next.resume()
            next.applyConfiguration(configuration)
            if (visible != null) {
                next.attach(visible.identity, visible.parent, visible.lease)
                next.downloadVisible(visible.identity, visible.download)
            }
        } catch (failure: Exception) {
            reject("BROWSER_OPENMINIS_EXECUTION_UNKNOWN")
            throw failure
        }
        return true
    }

    override suspend fun execute(input: BrowserActionInput): BrowserActionResult {
        if (input.action == BrowserAction.NAVIGATE) isolateNavigation()
        return active.execute(input)
    }
    override suspend fun executeCommand(command: BrowserCommand): BrowserActionResult {
        if (command.action !in OpenMinisCommandMapper.hostActions) return execute(OpenMinisCommandMapper.map(command))
        val step = when (command.action) { "go_back" -> -1; "go_forward" -> 1; else -> 0 }
        if (step != 0 && traverse(step)) return BrowserActionResult(text = "${command.action} completed")
        return active.executeCommand(command)
    }

    fun currentUrl() = active.currentUrl()
    fun modelPage() = active.modelPage()
    fun attach(identity: Any, parent: ViewGroup, takenOver: BrowserTabLease) {
        active.attach(identity, parent, takenOver)
        attachment = Attachment(identity, parent, takenOver)
    }
    fun navigateVisible(identity: Any, url: String) {
        check(OpenMinisNavigationPolicy.permits(url)) { "BROWSER_OPENMINIS_PAGE_URL_BLOCKED" }
        try {
            dropForward()
            active.clearNativeForwardLimit()
            active.navigateVisible(identity, url)
        } catch (failure: Exception) {
            reject("BROWSER_OPENMINIS_EXECUTION_UNKNOWN")
            throw failure
        }
    }
    fun controlVisible(identity: Any, action: BrowserVisibleAction) {
        check(attachment?.identity === identity) { "BROWSER_VISIBLE_EXPIRED" }
        val step = when (action) { BrowserVisibleAction.BACK -> -1; BrowserVisibleAction.FORWARD -> 1; else -> 0 }
        if (step == 0 || !traverse(step)) active.controlVisible(identity, action)
    }
    fun configureVisible(identity: Any, configuration: BrowserVisibleConfiguration) = active.configureVisible(identity, configuration)
    fun downloadVisible(identity: Any, listener: BrowserVisibleDownload?) {
        active.downloadVisible(identity, listener)
        attachment?.download = listener
    }
    fun visiblePage(identity: Any): BrowserVisiblePage = active.visiblePage(identity).let { page ->
        page.copy(history = pages.flatMap { it.historyEntries() }.takeLast(100),
            canGoBack = page.canGoBack || index > 0, canGoForward = page.canGoForward || index < pages.lastIndex)
    }
    fun visibleLoading(identity: Any) = active.visibleLoading(identity)
    fun detach(identity: Any) {
        if (attachment?.identity === identity) attachment = null
        active.detach(identity)
    }

    private companion object { const val MAX_LIVE_PAGES_PER_TAB = 4 }
}

private class AndroidPageResource(
    private val context: Context,
    private val sessions: BrowserSessionRegistry,
    private val ui: UiDispatcher,
    private var lease: BrowserTabLease,
    private val reject: (String) -> Unit,
    private val live: () -> Boolean,
    private val history: OpenMinisHistoryApproval,
    private val requestOverride: ((WebResourceRequest) -> WebResourceResponse?)?,
    private val operationTimeoutMillis: Long,
    val identity: Any,
    private val selected: () -> Boolean,
    private val rendererGone: () -> Unit,
) : BlankBrowserResource {
    private var forwardLimit: Int? = null
    @Volatile private var destroyed = false
    @Volatile private var admissionRevoked = false
    @Volatile private var visibleIdentity: Any? = null
    @Volatile private var visibleLease: BrowserTabLease? = null
    private var visibleParent: ViewGroup? = null
    private fun resourceLive(): Boolean {
        if (destroyed || admissionRevoked || !selected()) return false
        if (live()) return true
        val original = visibleLease ?: return false
        return try {
            sessions.publishTakenOver(original) { !destroyed && !admissionRevoked && visibleLease == original }
        } catch (_: IllegalStateException) { false }
    }
    private val navigation = NavigationCallbacks(::resourceLive, { url, title ->
        // Read the rebound lease at each hook, not the allocation/constructor snapshot.
        history.allowUpstreamRecord(lease, url, title)
    }, reject, withoutHistory = com.openminis.app.browser.BrowserHistoryStore::withoutRecording,
        diagnostic = { android.util.Log.w("DaiyuBrowser", "navigation:unconfirmed:$it") })
    private val view = GuardedWebView(context, ::resourceLive, reject, navigation, ::callbackFence)
    private var manager: BrowserUseManager? = null
    private var visualRequest = 0L
    private var visibleDownload: BrowserVisibleDownload? = null
    private var lastVisibleHistory: String? = null
    private var appliedVisibleConfiguration: BrowserVisibleConfiguration? = null

    // All post-suspension callbacks acquire registry before navigation. No disk I/O in this fence:
    // the selected history compatibility store only publishes state and enqueues its private writer.
    private fun callbackFence(action: () -> Unit) {
        check(ui.isUiThread()) { "BROWSER_DISPATCH_NOT_UI" }
        if (!resourceLive()) return
        val human = visibleLease
        if (human != null && visibleIdentity == null) return
        if (human != null) sessions.publishTakenOver(human) { action() }
        else sessions.publish(lease) { action() }
    }

    override fun initialize() {
        // This phase runs only after LeaseBrowserHost owns the destroyable allocation.
        // Offscreen resource has no Activity/window layout pass. Give the real WebView a bounded
        // mobile viewport so JS metrics and upstream bitmap capture have non-zero dimensions.
        val density = context.resources.displayMetrics.density
        val width = (360 * density).toInt().coerceAtLeast(1)
        val height = (800 * density).toInt().coerceAtLeast(1)
        view.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(width, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(height, android.view.View.MeasureSpec.EXACTLY),
        )
        view.layout(0, 0, width, height)
    }

    override val isIdle: Boolean
        get() = !destroyed && !admissionRevoked && navigation.phase == NavigationCallbacks.Phase.IDLE

    fun acceptsFirstModelNavigation() = view.url == null && !navigation.hasObservedNavigation()
    fun pause() { view.stopLoading(); view.onPause() }
    fun resume() { view.onResume() }
    fun limitNativeForward() { forwardLimit = view.copyBackForwardList().currentIndex }
    fun clearNativeForwardLimit() { forwardLimit = null }
    fun hasNativeHistory(step: Int): Boolean = if (step < 0) view.canGoBack() else
        view.canGoForward() && (forwardLimit?.let { view.copyBackForwardList().currentIndex < it } ?: true)

    fun historyEntries(): List<Pair<String, String>> {
        val history = view.copyBackForwardList()
        val end = minOf(history.size, forwardLimit?.plus(1) ?: history.size)
        return (maxOf(0, end - 100) until end).map { index ->
            val item = history.getItemAtIndex(index)
            item.url.orEmpty() to item.title.orEmpty()
        }
    }

    fun currentUrl(): String? {
        check(!destroyed && live()) { "BROWSER_OPENMINIS_RESOURCE_RETIRED" }
        return view.url
    }

    fun modelPage(): BrowserVisiblePage = BrowserVisiblePage(
        currentUrl().orEmpty().take(4096), view.title.orEmpty().take(256), emptyList(),
        loading = navigation.phase != NavigationCallbacks.Phase.IDLE,
    )

    fun attach(identity: Any, parent: ViewGroup, takenOver: BrowserTabLease) {
        check(!destroyed && visibleIdentity == null && view.parent == null && parent.childCount == 0) {
            "BROWSER_VISIBLE_ALREADY_ATTACHED"
        }
        check(navigation.phase == NavigationCallbacks.Phase.IDLE) { "BROWSER_OPENMINIS_NATIVE_ACTIVE" }
        visibleLease = takenOver
        visibleIdentity = identity
        visibleParent = parent
        try {
            if (!navigation.isManual) navigation.enterManual()
            lastVisibleHistory = view.url
            if (!view.url.isNullOrEmpty()) mountVisibleView()
        } catch (failure: Exception) {
            // addView may have partially succeeded. The host owns teardown of the original view.
            visibleIdentity = null
            visibleLease = null
            visibleParent = null
            navigation.retire()
            reject("BROWSER_VISIBLE_ATTACH_FAILED")
            throw failure
        }
    }

    private fun mountVisibleView() {
        val parent = checkNotNull(visibleParent)
        check(view.parent == null || view.parent === parent) { "BROWSER_VISIBLE_PARENT_CHANGED" }
        if (view.parent == null) parent.addView(view,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        view.visibility = android.view.View.VISIBLE
    }

    fun navigateVisible(identity: Any, url: String) {
        check(visibleIdentity === identity && resourceLive()) { "BROWSER_VISIBLE_EXPIRED" }
        check(OpenMinisNavigationPolicy.permits(url)) { "BROWSER_OPENMINIS_PAGE_URL_BLOCKED" }
        view.stopLoading()
        navigation.cancelManualLoad()
        ensureManager()
        mountVisibleView()
        check(navigation.manualOverride(url, true))
        view.loadUrl(url)
    }

    fun controlVisible(identity: Any, action: BrowserVisibleAction) {
        check(visibleIdentity === identity && resourceLive()) { "BROWSER_VISIBLE_EXPIRED" }
        when (action) {
            BrowserVisibleAction.STOP -> { view.stopLoading(); navigation.cancelManualLoad() }
            BrowserVisibleAction.BACK -> if (hasNativeHistory(-1)) {
                val list = view.copyBackForwardList()
                check(navigation.manualOverride(list.getItemAtIndex(list.currentIndex - 1).url, true))
                view.goBackOrForward(-1)
            }
            BrowserVisibleAction.FORWARD -> if (hasNativeHistory(1)) {
                val list = view.copyBackForwardList()
                check(navigation.manualOverride(list.getItemAtIndex(list.currentIndex + 1).url, true))
                view.goBackOrForward(1)
            }
            BrowserVisibleAction.RELOAD -> view.url?.takeIf { it.isNotEmpty() }?.let {
                check(navigation.manualOverride(it, true)); view.reload()
            }
        }
    }

    fun configureVisible(identity: Any, configuration: BrowserVisibleConfiguration) {
        check(visibleIdentity === identity && resourceLive()) { "BROWSER_VISIBLE_EXPIRED" }
        check(configuration.width == 0 && configuration.height == 0 ||
            configuration.width in 320..2560 && configuration.height in 320..2560) { "BROWSER_VIEWPORT_INVALID" }
        if (appliedVisibleConfiguration == configuration) return
        view.stopLoading()
        navigation.cancelManualLoad()
        val active = ensureManager()
        nativeProfile = configuration.profile
        customUserAgent = configuration.customUserAgent?.takeIf { nativeProfile == com.openminis.app.browser.UserAgentProfile.CUSTOM }
        nativeViewport = if (configuration.width > 0) configuration.width to configuration.height else null
        val dimensions = nativeViewport ?: configuration.profile.viewportSize
        (configuration.customUserAgent?.takeIf { configuration.profile == com.openminis.app.browser.UserAgentProfile.CUSTOM }
            ?: configuration.profile.userAgentString)?.let { view.settings.userAgentString = it }
        active.applyViewport(dimensions.first, dimensions.second)
        appliedVisibleConfiguration = configuration
        view.url?.takeIf { it.isNotEmpty() }?.let {
            check(navigation.manualOverride(it, true)); view.reload()
        }
    }

    fun downloadVisible(identity: Any, listener: BrowserVisibleDownload?) {
        check(visibleIdentity === identity && resourceLive()) { "BROWSER_VISIBLE_EXPIRED" }
        visibleDownload = listener
    }

    fun visiblePage(identity: Any): BrowserVisiblePage {
        check(visibleIdentity === identity && resourceLive()) { "BROWSER_VISIBLE_EXPIRED" }
        return BrowserVisiblePage(view.url.orEmpty(), view.title.orEmpty(), emptyList(),
            hasNativeHistory(-1), hasNativeHistory(1), navigation.phase != NavigationCallbacks.Phase.IDLE)
    }

    fun visibleLoading(identity: Any): Boolean {
        check(visibleIdentity === identity && resourceLive()) { "BROWSER_VISIBLE_EXPIRED" }
        return navigation.phase != NavigationCallbacks.Phase.IDLE
    }

    fun detach(identity: Any) {
        check(ui.isUiThread()) { "BROWSER_DISPATCH_NOT_UI" }
        if (visibleIdentity !== identity) return
        val parent = visibleParent
        visibleIdentity = null
        visibleParent = null
        visibleDownload = null
        try {
            check(view.parent == null || view.parent === parent) { "BROWSER_VISIBLE_PARENT_CHANGED" }
            parent?.removeView(view)
            if (admissionRevoked || destroyed) { navigation.retire(); return }
            check(!destroyed) { "BROWSER_OPENMINIS_RESOURCE_RETIRED" }
            view.stopLoading()
            navigation.cancelManualLoad()
        } catch (failure: Exception) {
            navigation.retire()
            reject("BROWSER_VISIBLE_DETACH_UNKNOWN")
            throw failure
        }
    }

    override fun beforeReleaseTakeover() {
        check(!destroyed && visibleIdentity == null) { "BROWSER_VISIBLE_ATTACHED" }
        check(navigation.phase == NavigationCallbacks.Phase.IDLE) { "BROWSER_OPENMINIS_NATIVE_ACTIVE" }
        if (navigation.isManual) navigation.leaveManual()
        visibleLease = null
    }

    override fun rebind(lease: BrowserTabLease) {
        check(!destroyed && visibleIdentity == null && !navigation.isManual && navigation.phase == NavigationCallbacks.Phase.IDLE) {
            "BROWSER_OPENMINIS_NAVIGATION_UNKNOWN"
        }
        this.lease = lease
    }

    private fun ensureManager(): BrowserUseManager = manager ?: BrowserUseManager(view).also { created ->
        manager = created
        // 构造器在投递后的执行区间内配置 Cookie 和 JS。
        // 配置完成后、导航开始前，重新设置文件和 content URI 的访问限制。
        view.settings.apply {
            allowFileAccess = false
            allowContentAccess = false
            @Suppress("DEPRECATION")
            allowFileAccessFromFileURLs = false
            @Suppress("DEPRECATION")
            allowUniversalAccessFromFileURLs = false
            mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
        }
        view.webViewClient = GuardedClient(view.webViewClient, ui, ::resourceLive, reject, navigation, requestOverride, ::callbackFence,
            humanControl = { visibleLease != null }, rendererGone = { if (!destroyed) rendererGone() },
            manualFinished = { url, title ->
                if (lastVisibleHistory != url) {
                    lastVisibleHistory = url
                    try { com.openminis.app.browser.BrowserHistoryStore.getInstance(context).record(url, title) }
                    catch (_: Exception) { android.util.Log.w("DaiyuBrowser", "human:history-write-failed") }
                }
            })
        // No downloads/blob JS, new windows, external activities, or implicit tab mutation.
        view.setDownloadListener { url, userAgent, disposition, mime, _ ->
            if (!resourceLive()) return@setDownloadListener
            callbackFence {
                val listener = visibleDownload
                if (visibleIdentity != null && navigation.isManual && listener != null && OpenMinisNavigationPolicy.permits(url))
                    listener.request(url, userAgent.orEmpty(), disposition, mime)
                else if (!navigation.isManual) navigation.failed("BROWSER_OPENMINIS_DOWNLOAD_UNSUPPORTED")
            }
        }
        created.onNewWindow = null
        created.onCloseWindow = { navigation.failed("BROWSER_OPENMINIS_PAGE_CLOSE_UNSUPPORTED") }
    }

    private var nativeProfile = com.openminis.app.browser.UserAgentProfile.MOBILE_CHROME
    private var nativeViewport: Pair<Int, Int>? = null
    private var customUserAgent: String? = null

    fun configuration() = BrowserVisibleConfiguration(nativeProfile, customUserAgent,
        nativeViewport?.first ?: 0, nativeViewport?.second ?: 0)

    fun applyConfiguration(configuration: BrowserVisibleConfiguration) {
        if (this.configuration() == configuration) return
        val manager = ensureManager()
        nativeProfile = configuration.profile
        customUserAgent = configuration.customUserAgent
        nativeViewport = if (configuration.width > 0) configuration.width to configuration.height else null
        val dimensions = nativeViewport ?: nativeProfile.viewportSize
        view.settings.userAgentString = customUserAgent ?: nativeProfile.userAgentString
        manager.applyViewport(dimensions.first, dimensions.second)
        appliedVisibleConfiguration = null
    }

    // 正文脚本无需 await。每次只接受本次 WebView 求值的回调，不使用页面可见的共享桥。
    private suspend fun readBody(command: BrowserCommand): BrowserActionResult {
        val script = checkNotNull(OpenMinisCommandMapper.map(command).script)
        val started = System.nanoTime()
        var stage = "dispatch"
        try {
            val raw = kotlinx.coroutines.withTimeout(10_000L) {
                val reply = CompletableDeferred<String?>()
                try {
                    view.evaluateJavascript("(function(){\n$script\n})()") { value -> reply.complete(value) }
                    stage = "callback"
                    reply.await()
                } finally {
                    reply.cancel()
                }
            }
            stage = "ownership"
            check(!destroyed && live() && !navigation.isManual && navigation.phase == NavigationCallbacks.Phase.IDLE)
            stage = "decode"
            return BrowserActionResult(text = BrowserOutputBody.decodeCallback(raw))
        } catch (failure: Exception) {
            runCatching {
                android.util.Log.w("DaiyuBrowser", "body:${command.action}:$stage:${browserFailureKind(failure)}:" +
                    "elapsedMs=${(System.nanoTime() - started) / 1_000_000}")
            }
            throw failure
        }
    }

    override suspend fun executeCommand(command: BrowserCommand): BrowserActionResult {
        if (command.action !in OpenMinisCommandMapper.hostActions) return execute(OpenMinisCommandMapper.map(command))
        check(!destroyed && live() && navigation.phase == NavigationCallbacks.Phase.IDLE)
        OpenMinisCommandMapper.validate(command)
        val active = ensureManager()
        if (command.action in OpenMinisCommandMapper.bodyActions) return readBody(command)
        val args = command.arguments
        val sequence = navigation.manualSequence
        val hasPage = !view.url.isNullOrBlank()
        if (command.action == "go_back" && !hasNativeHistory(-1) || command.action == "go_forward" && !hasNativeHistory(1))
            return BrowserActionResult(text = "No further history entry")
        navigation.enterManual()
        val started = System.nanoTime()
        var stage = "dispatch"
        fun mark(next: String, failure: Exception? = null) {
            runCatching {
                android.util.Log.w("DaiyuBrowser", "host:${command.action}:$stage->$next:" +
                    "elapsedMs=${(System.nanoTime() - started) / 1_000_000}:attached=${view.isAttachedToWindow}:" +
                    "phase=${navigation.phase}:sequenceChanged=${navigation.manualSequence != sequence}:" +
                    "failure=${failure?.let(::browserFailureKind) ?: "none"}")
            }
            stage = next
        }
        try {
            mark("dispatch")
            when (command.action) {
                "go_back" -> {
                    val list = view.copyBackForwardList()
                    check(navigation.manualOverride(list.getItemAtIndex(list.currentIndex - 1).url, true)); view.goBackOrForward(-1)
                }
                "go_forward" -> {
                    val list = view.copyBackForwardList()
                    check(navigation.manualOverride(list.getItemAtIndex(list.currentIndex + 1).url, true)); view.goBackOrForward(1)
                }
                "reload" -> if (hasPage) { check(navigation.manualOverride(checkNotNull(view.url), true)); view.reload() }
                "set_user_agent" -> {
                    nativeProfile = checkNotNull(com.openminis.app.browser.UserAgentProfile.fromString(args["user_agent"] as String))
                    customUserAgent = null
                    view.settings.userAgentString = nativeProfile.userAgentString
                    val dimensions = nativeViewport ?: nativeProfile.viewportSize
                    active.applyViewport(dimensions.first, dimensions.second)
                    if (hasPage) { check(navigation.manualOverride(checkNotNull(view.url), true)); view.reload() }
                }
                "set_viewport" -> {
                    // A resize is not a navigation. The original response may be one-shot,
                    // and reloading would also discard unsaved page state.
                    val overrideSize = if (args["reset"] == true) null
                        else (args["viewport_width"] as Int) to (args["viewport_height"] as Int)
                    val (width, height) = overrideSize ?: nativeProfile.viewportSize
                    active.applyViewport(width, height)
                    val density = view.resources.displayMetrics.density
                    check(!destroyed && live() && view.width == (width * density).toInt().coerceAtLeast(1) &&
                        view.height == (height * density).toInt().coerceAtLeast(1))
                    nativeViewport = overrideSize
                }
            }
            if (hasPage && command.action != "set_viewport") {
                // Observe a real new start and matching finish, not an upstream timeout's Unit.
                mark("wait-finish")
                while (navigation.manualSequence == sequence || navigation.phase != NavigationCallbacks.Phase.IDLE) {
                    check(!destroyed && live() && navigation.phase != NavigationCallbacks.Phase.QUARANTINED)
                    kotlinx.coroutines.delay(16)
                }
                // A control command needs the matched page load, not a render callback from a detached view.
                // Screenshot capture separately waits for its own visual-state receipt.
                mark("history")
                val url = view.url.orEmpty()
                if (runCatching { history.allowUpstreamRecord(lease, url, view.title.orEmpty()) }.getOrDefault(false))
                    com.openminis.app.browser.BrowserHistoryStore.getInstance(context).record(url, view.title.orEmpty())
            }
            mark("publish")
            navigation.leaveManual()
            if (command.action == "set_user_agent" || command.action == "set_viewport") {
                appliedVisibleConfiguration = null
            }
            mark("completed")
            return BrowserActionResult(text = "${command.action} completed")
        } catch (failure: Exception) {
            mark(stage, failure)
            navigation.retire()
            throw failure
        }
    }

    override suspend fun execute(input: BrowserActionInput): BrowserActionResult {
        check(!destroyed && live()) { "BROWSER_OPENMINIS_RESOURCE_RETIRED" }
        val navigating = input.action == BrowserAction.NAVIGATE
        try {
            if (navigating) {
                check(navigation.begin(checkNotNull(input.url), operationTimeoutMillis)) { "BROWSER_OPENMINIS_NAVIGATION_NOT_ADMITTED" }
            }
            check(live()) { "BROWSER_OPENMINIS_RESOURCE_RETIRED" }
            val active = ensureManager()
            check(live()) { "BROWSER_OPENMINIS_RESOURCE_RETIRED" }
            if (input.action == BrowserAction.SCREENSHOT) awaitVisualState()
            // 导航使用匹配的主框架完成回调，其它动作仍交给固定版本管理器。
            val answer = if (navigating) {
                // Navigation is confirmed by the matched main-frame callback, not optional DOM metadata.
                view.loadUrl(checkNotNull(input.url))
                while (navigation.phase != NavigationCallbacks.Phase.FINISHED) {
                    check(!destroyed && live() && navigation.phase != NavigationCallbacks.Phase.QUARANTINED) {
                        "BROWSER_OPENMINIS_NAVIGATION_UNKNOWN"
                    }
                    kotlinx.coroutines.delay(16)
                }
                yield()
                check(navigation.returned(true)) { "BROWSER_OPENMINIS_NAVIGATION_UNKNOWN" }
                val url = view.url.orEmpty()
                BrowserActionResult(text = buildString {
                    append("Navigated to ").append(url)
                    view.title?.takeIf(String::isNotBlank)?.let { append("\n  Title: ").append(it) }
                }, pageURL = url)
            } else active.execute(input)
            // Manual browsing bypasses upstream's untokened finish callback. Screenshot labels
            // must describe the actual WebView, not the manager's last model-navigation state.
            val result = if (input.action == BrowserAction.SCREENSHOT) answer.copy(
                text = answer.text.lineSequence().filterNot { it.trimStart().startsWith("Title:") }
                    .flatMap { line ->
                        if (line.trimStart().startsWith("URL:")) sequenceOf("  URL: ${view.url.orEmpty()}", "  Title: ${view.title.orEmpty()}")
                        else sequenceOf(line)
                    }.joinToString("\n"),
                pageURL = view.url,
            ) else answer
            check(live()) { "BROWSER_OPENMINIS_RESOURCE_RETIRED" }
            val dialogs = active.drainInterceptedDialogReport()
            return if (dialogs == null) result else result.copy(text = result.text + "\n" + dialogs)
        } catch (failure: Exception) {
            // Includes coroutine cancellation and an upstream apparent success without finish.
            // Fixed manager deferreds have no token; never re-use after any unknown execution.
            navigation.retire()
            throw failure
        }
    }

    /** A detached WebView has no window traversal to drive its real visual-state callback. */
    private suspend fun awaitVisualState() {
        val ready = CompletableDeferred<Unit>()
        val request = ++visualRequest
        var bitmap: Bitmap? = null
        try {
            view.postVisualStateCallback(request, object : WebView.VisualStateCallback() {
                override fun onComplete(requestId: Long) {
                    if (requestId == request && ready.isActive && !destroyed && live()) {
                        ready.complete(Unit)
                    }
                }
            })
            if (!ready.isCompleted && !view.isAttachedToWindow) {
                kotlinx.coroutines.delay(16)
                check(!destroyed && live())
                if (!ready.isCompleted) {
                    check(view.width > 0 && view.height > 0)
                    val target = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
                    bitmap = target
                    val canvas = Canvas(target).apply { scale(1f / view.width, 1f / view.height) }
                    while (!ready.isCompleted) {
                        check(!destroyed && live())
                        view.draw(canvas)
                        kotlinx.coroutines.delay(16)
                    }
                }
            }
            ready.await()
        } finally {
            ready.cancel()
            bitmap?.recycle()
        }
    }

    override fun revokeAdmission() { admissionRevoked = true }

    override fun destroy() {
        if (destroyed) return
        destroyed = true
        visibleIdentity = null
        visibleLease = null
        visibleParent = null
        navigation.retire()
        view.disposed = true
        var failure: Exception? = null
        fun attempt(action: () -> Unit) {
            try { action() } catch (e: Exception) {
                if (failure == null) failure = e else failure?.addSuppressed(e)
            }
        }
        manager?.apply {
            onNewWindow = null
            onCloseWindow = null
            onDownloadStart = null
            onBlobDownloadData = null
        }
        manager = null
        attempt { view.removeJavascriptInterface("__minis__") }
        attempt { view.setDownloadListener(null) }
        attempt { view.stopLoading() }
        attempt { view.webViewClient = WebViewClient() }
        attempt { view.webChromeClient = null }
        attempt { (view.parent as? ViewGroup)?.removeView(view) }
        attempt { view.removeAllViews() }
        attempt { view.destroy() }
        failure?.let { throw it }
    }
}

/** 在直接加载请求到达 WebView 前，检查 URL 策略和导航授权。 */
private class GuardedWebView(
    context: Context,
    private val live: () -> Boolean,
    private val reject: (String) -> Unit,
    private val navigation: NavigationCallbacks,
    private val callbackFence: (() -> Unit) -> Unit,
) : WebView(context) {
    var disposed = false

    override fun loadUrl(url: String) {
        check(!disposed && live()) { "BROWSER_OPENMINIS_RESOURCE_RETIRED" }
        if (!OpenMinisNavigationPolicy.permits(url)) {
            navigation.failed("BROWSER_OPENMINIS_URL_BLOCKED")
            error("BROWSER_OPENMINIS_URL_BLOCKED")
        }
        val admitted = if (navigation.isManual) navigation.manualOverride(url, true) else navigation.directLoad(url)
        check(admitted) { "BROWSER_OPENMINIS_NAVIGATION_UNKNOWN" }
        super.loadUrl(url)
    }

    override fun evaluateJavascript(script: String, resultCallback: ValueCallback<String>?) {
        // Fixed upstream posts delayed resize JS; do not let it touch a destroyed WebView.
        if (!disposed && live() && !navigation.isManual) {
            try { callbackFence { if (!disposed && live()) super.evaluateJavascript(script, resultCallback) } }
            catch (failure: IllegalStateException) {
                if (live()) throw failure
            }
        }
    }
}

private class GuardedClient(
    private val upstream: WebViewClient,
    private val ui: UiDispatcher,
    private val live: () -> Boolean,
    private val reject: (String) -> Unit,
    private val navigation: NavigationCallbacks,
    private val requestOverride: ((WebResourceRequest) -> WebResourceResponse?)?,
    private val callbackFence: (() -> Unit) -> Unit,
    private val humanControl: () -> Boolean,
    private val rendererGone: () -> Unit,
    private val manualFinished: (String, String) -> Unit,
) : WebViewClient() {
    private fun blocked(url: String?, mainFrame: Boolean = false): Boolean {
        if (!live()) return true
        if (OpenMinisNavigationPolicy.permits(url)) return false
        if (humanControl()) {
            if (mainFrame) navigation.cancelManualLoad()
        } else if (mainFrame) navigation.failed("BROWSER_OPENMINIS_PAGE_URL_BLOCKED")
        return true
    }

    private fun fenced(action: () -> Unit) {
        if (!live()) return
        try { callbackFence(action) } catch (_: IllegalStateException) {
            if (live()) navigation.failed("BROWSER_OPENMINIS_CALLBACK_FAILED")
        }
    }

    // In model mode, the gate must see the pre-start override before any fallible
    // navigation callback checks: a rejected idle request never changes the page.
    private fun denyOverride(url: String, mainFrame: Boolean, forward: () -> Boolean): Boolean {
        var denied = true
        fenced {
            denied = if (navigation.isManual) {
                blocked(url, mainFrame) || !navigation.manualOverride(url, mainFrame)
            } else {
                !navigation.allowOverride(url, mainFrame) || !live() || forward()
            }
        }
        return denied
    }

    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
        denyOverride(request.url.toString(), request.isForMainFrame) { upstream.shouldOverrideUrlLoading(view, request) }

    @Suppress("DEPRECATION")
    override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean =
        denyOverride(url, true) { upstream.shouldOverrideUrlLoading(view, url) }

    // Request callbacks are not UI callbacks. Never take navigation's monitor on that thread:
    // UI owns registry -> navigation ordering, and a request must not invert it.
    private fun requestBlocked(url: String?, mainFrame: Boolean): Boolean =
        pageRequestBlocked(live(), url, mainFrame) { reason ->
            if (!humanControl()) postRequestFailure(reason)
        }
    private fun postRequestFailure(reason: String) {
        try { ui.post { fenced { navigation.failed(reason) } } } catch (_: Exception) { if (live()) reject(reason) }
    }

    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
        // Runs on WebView's request thread. Never approve history or touch native view here.
        if (requestBlocked(request.url.toString(), request.isForMainFrame)) return denied()
        val replacement = try { requestOverride?.invoke(request) } catch (_: Exception) {
            postRequestFailure("BROWSER_OPENMINIS_REQUEST_OVERRIDE_FAILED")
            return denied()
        }
        if (!live()) return denied()
        return replacement ?: upstream.shouldInterceptRequest(view, request)
    }

    @Suppress("DEPRECATION")
    override fun shouldInterceptRequest(view: WebView, url: String): WebResourceResponse? =
        if (requestBlocked(url, false)) denied() else upstream.shouldInterceptRequest(view, url)

    override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
        fenced {
            if (blocked(url, true)) { view.stopLoading(); return@fenced }
            if (!navigation.onStarted(url)) {
                if (!navigation.isManual) view.stopLoading()
                return@fenced
            }
            if (!navigation.isManual && live()) upstream.onPageStarted(view, url, favicon)
        }
    }

    override fun onPageFinished(view: WebView, url: String?) {
        fenced {
            if (blocked(url, true)) return@fenced
            val finished = navigation.onFinished(url, view.title.orEmpty(), view.url) {
                upstream.onPageFinished(view, url)
            }
            if (finished && humanControl()) manualFinished(checkNotNull(url), view.title.orEmpty())
        }
    }

    override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) = fenced {
        if (request.isForMainFrame) {
            if (humanControl()) navigation.cancelManualLoad() else navigation.failed("BROWSER_OPENMINIS_NAVIGATION_FAILED")
        } else upstream.onReceivedError(view, request, error)
    }

    @Suppress("DEPRECATION")
    override fun onReceivedError(view: WebView, errorCode: Int, description: String?, failingUrl: String?) = fenced {
        if (humanControl()) navigation.cancelManualLoad() else navigation.failed("BROWSER_OPENMINIS_NAVIGATION_FAILED")
    }

    override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) = fenced {
        if (request.isForMainFrame) {
            if (humanControl()) navigation.cancelManualLoad() else navigation.failed("BROWSER_OPENMINIS_HTTP_FAILED")
        } else upstream.onReceivedHttpError(view, request, response)
    }

    override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
        handler.cancel()
        fenced { if (humanControl()) navigation.cancelManualLoad() else navigation.failed("BROWSER_OPENMINIS_SSL_FAILED") }
    }

    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
        rendererGone()
        return true
    }

    private fun denied() = WebResourceResponse(
        "text/plain", "UTF-8", 403, "Forbidden", emptyMap(),
        ByteArrayInputStream("BROWSER_OPENMINIS_URL_BLOCKED".toByteArray(Charsets.UTF_8)),
    )
}
