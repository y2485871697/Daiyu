package app.daiyu.android.integration.tools

import android.view.ViewGroup
import app.daiyu.android.browser.host.BrowserToolTakeoverToken
import app.daiyu.android.browser.openminis.AndroidOpenMinisBrowserHost
import android.content.Context
import app.daiyu.android.assistants.AssistantProfile
import app.daiyu.android.browser.BrowserRunAuthorization
import app.daiyu.android.browser.BrowserRunHostDefaults
import app.daiyu.android.browser.host.BrowserToolSession
import app.daiyu.android.browser.network.BrowserCloseResult
import app.daiyu.android.browser.openminis.AndroidBrowserRunHost
import app.daiyu.android.browser.openminis.OpenMinisHistoryApproval
import app.daiyu.android.domain.runtime.RunExecutionOwner
import app.daiyu.android.domain.tools.TaskAuthorization
import app.daiyu.android.domain.tools.WriteEffect
import java.nio.file.Path

/**
 * One confirmed browser leaf, not a dispatcher. Construction never binds a synthetic runner
 * owner, creates a tab or navigates. The parent registers bound.tools in its existing registry
 * and passes bound.taskAuthorization (the identical object) to its one catalog/dispatcher.
 *
 * close() revokes admission synchronously, then requests nonblocking native teardown. Returning
 * from it is NOT a drain receipt: only a later successful closeStatus() proves successful close.
 */
internal class CatalogBrowserBinding private constructor(
    private val host: Host,
    private val assistant: AssistantProfile,
    private val confirmed: BrowserRunAuthorization,
) : AutoCloseable {
    /** Deterministic lifecycle seam; production always wraps the actual Android run host below. */
    internal interface Host {
        val session: BrowserToolSession
        val screenshotStore: app.daiyu.android.media.BrowserScreenshotStore? get() = null
        val webHost: AndroidOpenMinisBrowserHost? get() = null
        fun closeWithResult(): BrowserCloseResult
        fun closeStatus(): BrowserCloseResult
    }

    private class AndroidHost(private val original: AndroidBrowserRunHost,
        override val screenshotStore: app.daiyu.android.media.BrowserScreenshotStore? = null) : Host {
        override val session: BrowserToolSession get() = original.session
        override val webHost: AndroidOpenMinisBrowserHost get() = original.webHost
        override fun closeWithResult() = original.closeWithResult()
        override fun closeStatus() = original.closeStatus()
    }

    val session: BrowserToolSession get() = host.session
    internal val screenshotStore get() = host.screenshotStore

    internal val visibleSupported: Boolean get() = synchronized(lock) { !closed && host.webHost != null }

    internal class VisibleAttachment(
        private val navigateOriginal: (String) -> Unit,
        private val loadingOriginal: () -> Boolean,
        private val closeOriginal: () -> Unit,
        private val pageOriginal: () -> app.daiyu.android.browser.openminis.BrowserVisiblePage = { app.daiyu.android.browser.openminis.BrowserVisiblePage("", "", emptyList()) },
        private val controlOriginal: (app.daiyu.android.browser.openminis.BrowserVisibleAction) -> Unit = {},
        private val configureOriginal: (app.daiyu.android.browser.openminis.BrowserVisibleConfiguration) -> Unit = {},
        private val downloadOriginal: (app.daiyu.android.browser.openminis.BrowserVisibleDownload?) -> Unit = {},
    ) : AutoCloseable {
        private var closed = false
        fun navigate(url: String) {
            check(!closed) { "browser_visible_attachment_closed" }
            navigateOriginal(url)
        }
        val isLoading: Boolean get() {
            check(!closed) { "browser_visible_attachment_closed" }
            return loadingOriginal()
        }
        fun page(): app.daiyu.android.browser.openminis.BrowserVisiblePage {
            check(!closed) { "browser_visible_attachment_closed" }
            return pageOriginal()
        }
        fun control(action: app.daiyu.android.browser.openminis.BrowserVisibleAction) { check(!closed); controlOriginal(action) }
        fun configure(configuration: app.daiyu.android.browser.openminis.BrowserVisibleConfiguration) { check(!closed); configureOriginal(configuration) }
        fun downloads(listener: app.daiyu.android.browser.openminis.BrowserVisibleDownload?) { check(!closed); downloadOriginal(listener) }
        override fun close() {
            if (closed) return
            closed = true
            closeOriginal()
        }
    }

    /** Read-only metadata for tabs that still belong to this exact run. Never mounts a WebView. */
    internal fun modelPage(lease: app.daiyu.android.browser.session.BrowserTabLease): app.daiyu.android.browser.openminis.BrowserVisiblePage? {
        val webHost = synchronized(lock) { if (closed || owner == null) null else host.webHost } ?: return null
        return webHost.modelPage(lease)
    }

    internal fun attachVisible(token: BrowserToolTakeoverToken, parent: ViewGroup): VisibleAttachment {
        val originalWebHost = synchronized(lock) {
            check(!closed && owner != null) { "browser_visible_owner_unavailable" }
            checkNotNull(host.webHost) { "browser_visible_unsupported" }
        }
        val original = originalWebHost.attach(token, parent)
        return VisibleAttachment(original::navigate, { original.isLoading }, original::close, original::page,
            original::control, original::configure, original::downloads)
    }
    val requiredWrites: Set<WriteEffect> = java.util.Collections.unmodifiableSet(
        confirmed.preview.writes.map { it.effect }.toSet())
    /** Inherited task session for CHILD, not the resource pool/effect namespace. */
    val sessionId: String get() = confirmed.taskSessionId
    val browserOwnerId: String get() = confirmed.preview.grant.owner.sessionId
    val runId: String get() = confirmed.preview.identity.runId.value
    private val lock = Any()
    private var closed = false
    private var owner: RunExecutionOwner? = null
    private var bound: RunBrowserTools.ConfirmedCatalog? = null
    private var closeRequests = 0
    private var requestFailed = false
    private var statusFailed = false

    /** Only call from the parent's actual bindOwner callback, with its original opaque owner.
     * For a mixed catalog, authorization is the parent's final union, NOT a per-leaf copy.
     * Token admission still pins owner/session/profile and checks each exact browser effect.
     */
    fun bindOwner(
        owner: RunExecutionOwner,
        authorization: TaskAuthorization? = null,
    ): RunBrowserTools.ConfirmedCatalog = synchronized(lock) {
        check(!closed) { "browser_binding_closed" }
        check(this.owner == null || this.owner === owner) { "browser_owner_already_bound" }
        bound?.let {
            require(authorization == null || authorization === it.taskAuthorization) {
                "browser_task_authorization_mismatch"
            }
            return@synchronized it
        }
        RunBrowserTools.createConfirmed(session, owner, assistant, confirmed, authorization, host.screenshotStore).also {
            this.owner = owner
            bound = it
        }
    }

    /** Idempotent admission fence. Does not wait for active execution, a Looper or native I/O. */
    fun revoke() = synchronized(lock) {
        closed = true
        confirmed.revoke()
    }

    override fun close() {
        synchronized(lock) {
            closed = true
            confirmed.revoke()
            closeRequests++
        }
        // No lifecycle call under the binding lock. The Android API is a nonblocking request;
        // keeping the returned snapshot out of drain decisions also avoids stale receipts.
        var failed = true
        try {
            host.closeWithResult()
            failed = false
        } catch (_: Exception) {
            // Keep the cleanup handle for explicit retry; never report a thrown request drained.
        } finally {
            synchronized(lock) {
                requestFailed = requestFailed || failed
                closeRequests--
            }
        }
    }

    /** Observation only: no retry, thread creation, dispatcher, Future wait or Looper pumping. */
    fun closeStatus(): BrowserCloseResult {
        val native = try { host.closeStatus() } catch (_: Exception) {
            synchronized(lock) { statusFailed = true }
            BrowserCloseResult(false, pending = setOf("BROWSER_CLOSE_STATUS"))
        }
        return synchronized(lock) {
            BrowserCloseResult(closed,
                pending = buildSet {
                    if (closeRequests != 0 || requestFailed) add("BROWSER_CLOSE_REQUEST")
                    if (statusFailed) add("BROWSER_CLOSE_STATUS")
                },
                failures = if (requestFailed || statusFailed) setOf("BROWSER_CLOSE_OBSERVATION") else emptySet())
                .merge(native)
        }
    }

    /** Parent polling adapter: pending stays pending; failed teardown must never become Drained. */
    fun closeResult(): RunCatalogCloseResult? {
        val status = closeStatus()
        return when {
            status.successful -> RunCatalogCloseResult.Drained
            status.failures.isNotEmpty() -> RunCatalogCloseResult.Unknown("browser_close_failed")
            else -> null
        }
    }

    companion object {
        /** Own the ORIGINAL host and its session, including tabs already owned by that host. */
        fun attach(
            host: AndroidBrowserRunHost,
            assistant: AssistantProfile,
            confirmed: BrowserRunAuthorization,
        ): CatalogBrowserBinding = CatalogBrowserBinding(AndroidHost(host), assistant, confirmed)

        /** Android-main-Looper operation AFTER trusted confirmation, never during preview.
         * MAIN/CHILD capability comes only from the run-owned token. Product-default tokens
         * bind history/name permission and private offloads explicitly; legacy tokens stay denied.
         * The actual constructor's BrowserRunConstructionException is deliberately rethrown
         * unchanged: its closeWithResult() owns partial cleanup and must remain with the parent.
         */
        fun open(
            context: Context,
            privateRoot: Path,
            assistant: AssistantProfile,
            confirmed: BrowserRunAuthorization,
            onDownloadCompleted: (app.daiyu.android.browser.download.BrowserCompletedDownload) -> Unit = {},
        ): CatalogBrowserBinding = create(assistant, confirmed) {
            val defaults = if (confirmed.preview.defaultPermission != null)
                BrowserRunHostDefaults.prepare(confirmed, privateRoot) else null
            AndroidHost(AndroidBrowserRunHost(context, confirmed.preview.grant, defaults?.root ?: privateRoot,
                cookieEnvPath = { lease, file -> checkNotNull(defaults) { "browser_cookie_offload_disabled" }.cookieEnvPath(lease, file) },
                cookieAuthorizeName = { lease, url, name -> defaults?.authorizeCookieName(lease, url, name) == true },
                historyApproval = OpenMinisHistoryApproval { lease, url, _ -> defaults?.allowHistory(lease, url) == true },
                onDownloadCompleted = onDownloadCompleted),
                app.daiyu.android.media.BrowserScreenshotStore(context.filesDir, context.cacheDir))
        }

        internal fun create(
            assistant: AssistantProfile,
            confirmed: BrowserRunAuthorization,
            factory: () -> Host,
        ): CatalogBrowserBinding = try {
            require(assistant.id == confirmed.preview.identity.assistantId) { "browser_assistant_changed" }
            CatalogBrowserBinding(factory(), assistant, confirmed)
        } catch (failure: Exception) {
            confirmed.revoke()
            throw failure // In particular, retain BrowserRunConstructionException's capability.
        }
    }
}
