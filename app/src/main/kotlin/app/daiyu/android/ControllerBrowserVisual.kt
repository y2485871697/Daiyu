package app.daiyu.android

import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import app.daiyu.android.browser.bridge.BrowserOutcome
import app.daiyu.android.browser.host.BrowserToolTakeoverToken
import app.daiyu.android.browser.session.BrowserTabLease
import app.daiyu.android.domain.Message
import app.daiyu.android.integration.tools.CatalogBrowserBinding
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Holds only the original run browser. Opening a visit neither sends nor acquires a tab. */
internal class ControllerBrowserVisual(
    val owner: Message,
    private val binding: CatalogBrowserBinding,
    private val ownerCurrent: () -> Boolean,
    private val pauseOriginal: () -> Long?,
    private val originalPaused: () -> Boolean,
    private val resumeOriginal: (Long) -> Boolean,
    private val stopOriginal: () -> Boolean,
    private val attachVisible: (BrowserToolTakeoverToken, ViewGroup) -> CatalogBrowserBinding.VisibleAttachment =
        binding::attachVisible,
) {
    internal data class State(
        val live: Boolean = false, val lease: BrowserTabLease? = null,
        val takenOver: Boolean = false, val waiting: Boolean = false, val mounted: Boolean = false,
        val unknown: Boolean = false, val notice: String = "",
        val tabs: List<BrowserTabLease> = emptyList(),
        val page: app.daiyu.android.browser.openminis.BrowserVisiblePage? = null,
        val modelPages: Map<Int, app.daiyu.android.browser.openminis.BrowserVisiblePage> = emptyMap(),
    )
    internal class Visit internal constructor(
        private val controller: ControllerBrowserVisual,
        internal val onTakeoverConfirmed: () -> Unit,
    ) : BrowserVisualVisit {
        internal val active = AtomicBoolean(true)
        val owner: Message get() = controller.owner
        override val conversationId get() = owner.conversationId
        override val memory get() = controller.uiMemory
        override val taskOwned: Boolean get() = true
        override fun snapshot() = controller.snapshot(this)
        override fun takeover(lease: BrowserTabLease) = controller.takeover(this, lease)
        override fun mount(parent: ViewGroup) = controller.mount(this, parent)
        override fun unmount(parent: ViewGroup) = controller.unmount(this, parent)
        override fun navigate(url: String) = controller.navigate(this, url)
        override fun newTab() = controller.newTab(this)
        override fun restore() = controller.restore(this)
        override fun closeTab() = controller.closeTab(this)
        override fun stop() = controller.stop(this)
        override fun selectTab(lease: BrowserTabLease) = controller.selectTab(this, lease)
        override fun control(action: app.daiyu.android.browser.openminis.BrowserVisibleAction) = controller.control(this, action)
        override fun configure(configuration: app.daiyu.android.browser.openminis.BrowserVisibleConfiguration) = controller.configure(this, configuration)
        override fun downloads(listener: app.daiyu.android.browser.openminis.BrowserVisibleDownload?) = controller.downloads(this, listener)
        override fun close() = controller.leave(this)
    }
    private class Mount(val visit: Visit, val token: BrowserToolTakeoverToken, val parent: ViewGroup) {
        var attachment: CatalogBrowserBinding.VisibleAttachment? = null
        var closeStarted = false
    }
    private class Pending(
        val visit: Visit, val lease: BrowserTabLease?, val create: Boolean = false,
        val expectedCurrent: BrowserTabLease? = lease,
    ) {
        var admitted = false
    }
    private val uiMemory = app.daiyu.android.browser.ui.BrowserUiMemory("task:${owner.runId.value}")
    private val pending = AtomicReference<Pending?>()
    private val main = Handler(Looper.getMainLooper())
    private val revoked = AtomicBoolean()
    private val currentVisit = AtomicReference<Visit?>()
    private val mounted = AtomicReference<Mount?>()
    @Volatile private var token: BrowserToolTakeoverToken? = null
    @Volatile private var unknown = false
    private var pauseEpoch: Long? = null
    private var restoreWaiting: BrowserToolTakeoverToken? = null
    @Volatile private var notice = "打开页面不会发送消息。接管只使用本会话原浏览器；网站登录状态可能共享。"
    private var configuration: app.daiyu.android.browser.openminis.BrowserVisibleConfiguration? = null
    private var downloadListener: app.daiyu.android.browser.openminis.BrowserVisibleDownload? = null
    private val failedAttachments = mutableListOf<CatalogBrowserBinding.VisibleAttachment>()
    val automationHeld: Boolean get() = pending.get() != null || token != null || unknown

    private fun requireMain() = check(Looper.myLooper() == Looper.getMainLooper()) { "browser_visible_main_required" }
    private fun current(visit: Visit) = !revoked.get() && visit.active.get() && currentVisit.get() === visit && ownerCurrent()
    fun openVisit(onTakeoverConfirmed: () -> Unit = {}): Visit? {
        requireMain()
        if (revoked.get() || !ownerCurrent()) return null
        val opened = Visit(this, onTakeoverConfirmed)
        currentVisit.getAndSet(opened)?.close()
        return if (current(opened)) opened else { opened.close(); null }
    }
    private fun snapshot(visit: Visit): State {
        requireMain()
        if (!current(visit)) return State(unknown = unknown, notice = "原浏览器访问已卸载或运行已结束；不会自动恢复或重开。")
        advanceTakeover(visit)
        val held = token
        val mount = mounted.get()
        val page = if (!unknown && mount?.visit === visit && !mount.closeStarted) try {
            mount.attachment?.page()
        } catch (_: Exception) { markUnknown("页面状态读取未确认，请停止原任务后检查。"); null } else null
        val tabs = binding.session.visibleTabs
        val modelPages = if (unknown) emptyMap() else tabs.mapNotNull { lease ->
            if (lease == held?.lease) null else binding.modelPage(lease)?.let { lease.tabId to it }
        }.toMap()
        return State(true, held?.lease ?: binding.session.currentTab, held != null, pending.get()?.visit === visit,
            mount?.visit === visit && mount.token === held && mount.attachment != null && !mount.closeStarted,
            unknown, notice, tabs, page, modelPages)
    }
    private fun takeover(visit: Visit, lease: BrowserTabLease) {
        requireMain()
        if (!current(visit) || unknown || pending.get() != null || token?.lease == lease) return
        if (lease !in binding.session.visibleTabs) { notice = "原标签已变化；未接管。"; return }
        val request = Pending(visit, lease, expectedCurrent = binding.session.currentTab)
        pending.set(request)
        val accepted = try { originalPaused() || pauseOriginal()?.also { pauseEpoch = it } != null } catch (_: Exception) { false }
        if (!accepted) {
            pending.compareAndSet(request, null)
            notice = "原任务暂停未受理；未接管。"
            return
        }
        notice = "等待原任务到达暂停边界；尚未接管，原工具批次允许正常收尾。"
        advanceTakeover(visit)
    }
    private fun newTab(visit: Visit) {
        requireMain()
        if (!current(visit) || unknown || pending.get() != null) return
        if (binding.session.visibleTabs.size >= 3) { notice = "最多打开三个标签；未新建。"; return }
        val request = Pending(visit, binding.session.currentTab, create = true)
        pending.set(request)
        val accepted = try { originalPaused() || pauseOriginal()?.also { pauseEpoch = it } != null } catch (_: Exception) { false }
        if (!accepted) {
            pending.compareAndSet(request, null)
            notice = "原任务暂停未受理；未新建标签。"
            return
        }
        notice = "等待原任务暂停后新建空白标签；归还后自动继续本次浏览器暂停的任务。"
        advanceTakeover(visit)
    }

    private fun createTakenOverTab(visit: Visit) {
        if (binding.session.visibleTabs.size >= 3) { notice = "最多打开三个标签；未新建。"; return }
        val old = token
        if (old != null) {
            mounted.get()?.let(::detach)
            if (!current(visit) || unknown) return
            val released = binding.session.releaseTakeover(old)
            if (token === old) token = null
            check(binding.session.currentTab == released) { "BROWSER_STALE_TAB" }
        }
        if (!current(visit) || unknown) return
        val before = binding.session.visibleTabs.toSet()
        when (val outcome = binding.session.execute(mapOf("action" to "new_tab"))) {
            is BrowserOutcome.NotExecuted -> notice = "新建标签未执行；原任务保持暂停。"
            BrowserOutcome.Unknown -> markUnknown("新建标签结果 UNKNOWN；不重试或恢复自动化。")
            is BrowserOutcome.Confirmed -> {
                if (!current(visit)) return
                val created = checkNotNull(binding.session.currentTab)
                check(created !in before && created.owner == binding.session.grant.owner)
                check(org.json.JSONObject(outcome.result.text).getInt("tabId") == created.tabId)
                val acquired = binding.session.takeover(created)
                token = acquired
                if (acquired.cleanupFailure != null) markUnknown("新标签接管 UNKNOWN；保留原会话清理链，不重试。")
                else {
                    notice = "已在本会话新建空白标签；旧标签保留，任务未自动继续。"
                    if (old == null) notifyTakeover(visit)
                }
            }
        }
    }

    private fun advanceTakeover(visit: Visit) {
        val request = pending.get()?.takeIf { it.visit === visit } ?: return
        if (!current(visit) || unknown) { pending.compareAndSet(request, null); return }
        if (request.admitted || !originalPaused()) return
        if (pending.get() !== request) return
        if (binding.session.currentTab != request.expectedCurrent) {
            pending.compareAndSet(request, null)
            notice = "暂停期间原标签已变化；未接管。请明确重新选择。"
            return
        }
        if (request.create && token != null) {
            try {
                if (mounted.get()?.attachment?.isLoading == true) {
                    notice = "原标签仍在加载；加载结束后才新建。"
                    return
                }
            } catch (_: Exception) {
                pending.compareAndSet(request, null)
                markUnknown("原标签状态未确认；未新建标签。")
                return
            }
        }
        request.admitted = true
        try {
            if (request.create) {
                createTakenOverTab(visit)
                return
            }
            val old = token
            if (old != null) {
                try {
                    mounted.get()?.let(::detach)
                    if (!current(visit) || unknown) return
                    binding.session.releaseTakeover(old)
                } catch (_: Exception) {
                    markUnknown("标签切换未确认；未恢复自动化。")
                    return
                }
                if (token === old) token = null
                if (!current(visit) || unknown) return
            }
            val acquired = binding.session.takeover(requireNotNull(request.lease), selectOnSuccess = true)
            token = acquired
            if (acquired.cleanupFailure != null) markUnknown("接管失效处理 UNKNOWN；保留原资源，请停止原任务核实。")
            else {
                notice = "已接管原标签。归还后自动继续；主代理将先重新观察页面。"
                if (old == null) notifyTakeover(visit)
            }
        } catch (failure: Exception) {
            if (!request.create && failure is IllegalStateException && failure.message in setOf(
                    "BROWSER_TAB_ACTIVE", "BROWSER_OPENMINIS_NATIVE_ACTIVE", "BROWSER_STALE_TAB",
                    "BROWSER_TAB_MISSING", "BROWSER_TAKEOVER_UNSUPPORTED")) {
                notice = "原标签未满足接管条件；未接管，原任务保持暂停。"
            } else markUnknown("接管结果 UNKNOWN；保留原绑定，不重试或创建替代标签。")
        } finally { pending.compareAndSet(request, null) }
    }
    private fun notifyTakeover(visit: Visit) {
        if (current(visit)) runCatching { visit.onTakeoverConfirmed() } // Feedback cannot change control state.
    }

    private fun mount(visit: Visit, parent: ViewGroup) {
        requireMain()
        val held = token ?: return
        if (!current(visit) || unknown) return
        val previous = mounted.get()
        if (previous?.visit === visit && previous.parent === parent && previous.token === held) return
        previous?.let(::detach)
        if (!current(visit) || unknown) return
        val attempt = Mount(visit, held, parent)
        mounted.set(attempt)
        try {
            attempt.attachment = attachVisible(held, parent)
            configuration?.let { attempt.attachment?.configure(it) }
            attempt.attachment?.downloads(downloadListener)
            if (!current(visit) || mounted.get() !== attempt) detach(attempt)
        } catch (_: Exception) { markUnknown("原标签挂载 UNKNOWN；不重试或创建替代 WebView。") }
    }
    private fun unmount(visit: Visit, parent: ViewGroup) {
        requireMain()
        mounted.get()?.takeIf { it.visit === visit && it.parent === parent }?.let(::detach)
    }
    private fun detach(original: Mount) {
        requireMain()
        mounted.compareAndSet(original, null)
        if (original.closeStarted) return
        val attachment = original.attachment ?: return
        original.closeStarted = true
        try { attachment.close() } catch (_: Exception) {
            failedAttachments.add(attachment)
            markUnknown("卸载结果 UNKNOWN；禁止恢复或重新挂载，请停止原任务。")
        }
    }
    private fun navigate(visit: Visit, input: String) {
        requireMain()
        if (!current(visit) || unknown || pending.get() != null) return
        val original = mounted.get()?.takeIf { it.visit === visit && it.token === token && !it.closeStarted } ?: return
        val url = input.trim()
        if (url.isEmpty() || url.length > 4096 || url.any { it.code < 32 || it.code == 127 } ||
            !app.daiyu.android.browser.openminis.OpenMinisNavigationPolicy.permits(url)) {
            notice = "请输入允许的完整 HTTP(S) 地址；未导航。"; return
        }
        try { original.attachment?.navigate(url); notice = "已请求导航；不代表加载完成，未发送聊天消息。" }
        catch (_: Exception) { markUnknown("人工导航 UNKNOWN；不会重发或恢复自动化。") }
    }
    private fun selectTab(visit: Visit, lease: BrowserTabLease) = takeover(visit, lease)
    private fun control(visit: Visit, action: app.daiyu.android.browser.openminis.BrowserVisibleAction) {
        requireMain()
        if (!current(visit) || unknown || pending.get() != null) return
        try { mounted.get()?.takeIf { it.visit === visit && !it.closeStarted }?.attachment?.control(action) }
        catch (_: Exception) { markUnknown("浏览器操作结果未确认；未重放操作。") }
    }
    private fun configure(visit: Visit, value: app.daiyu.android.browser.openminis.BrowserVisibleConfiguration) {
        requireMain()
        if (!current(visit) || unknown) return
        configuration = value
        try { mounted.get()?.takeIf { it.visit === visit && !it.closeStarted }?.attachment?.configure(value) }
        catch (_: Exception) { markUnknown("浏览器设置结果未确认；请关闭面板后重新打开。") }
    }
    private fun downloads(visit: Visit, listener: app.daiyu.android.browser.openminis.BrowserVisibleDownload?) {
        requireMain()
        if (!current(visit) || unknown) return
        downloadListener = listener
        try { mounted.get()?.takeIf { it.visit === visit && !it.closeStarted }?.attachment?.downloads(listener) }
        catch (_: Exception) { markUnknown("下载监听绑定未确认；未重试或恢复任务。") }
    }
    private fun restore(visit: Visit) {
        requireMain()
        if (!current(visit) || unknown || pending.get() != null) return
        val held = token ?: return
        try {
            if (!binding.session.takeoverIdle(held)) {
                notice = "原标签仍在加载；加载结束后自动归还。"
                if (restoreWaiting !== held) {
                    restoreWaiting = held
                    main.postDelayed({
                        if (restoreWaiting === held) restoreWaiting = null
                        if (token === held) restore(visit)
                    }, 100)
                }
                return
            }
        } catch (_: Exception) { markUnknown("原标签状态未确认；未归还，请停止原任务核实。"); return }
        mounted.get()?.let(::detach)
        if (!current(visit) || unknown) return
        try { binding.session.releaseTakeover(held); if (token === held) token = null }
        catch (_: Exception) { markUnknown("浏览器归还未确认；未继续原任务，不重试旧工具。可停止原任务核实。"); return }
        if (!current(visit)) return
        resumeBrowserPause()
    }
    private fun resumeBrowserPause() {
        val epoch = pauseEpoch.also { pauseEpoch = null } ?: return
        if (unknown || revoked.get() || !ownerCurrent()) return
        val resumed = try { resumeOriginal(epoch) } catch (_: Exception) { false }
        notice = if (resumed) "原浏览器已归还，已继续同一任务；主代理先重新观察页面。"
            else "原浏览器已归还；任务的手动暂停、停止或运行变化保持不变。"
    }
    private fun closeTab(visit: Visit) {
        requireMain()
        if (!current(visit) || unknown || pending.get() != null) return
        val held = token ?: return
        try {
            // Explicit close accepts a loading attachment; it never makes the tab model-ready.
            binding.session.closeTab(held)
            if (token === held) token = null
            mounted.get()?.let(::detach)
            notice = "已请求关闭原标签；不是物理排空证明，任务未自动继续。"
        } catch (_: Exception) { markUnknown("关闭标签 UNKNOWN；保留原资源，不重试或替换。") }
    }
    private fun stop(visit: Visit) {
        requireMain()
        if (!current(visit)) return
        pauseEpoch = null
        val accepted = try { stopOriginal() } catch (_: Exception) { false }
        if (!accepted) notice = "原任务停止未确认；原资源仍由原清理链持有。"
    }
    private fun markUnknown(value: String) { unknown = true; notice = value }
    private fun onMain(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) action()
        else if (!main.post { action() }) markUnknown("卸载队列未受理；保留原 attachment，由原 host 清理。")
    }
    private fun leave(visit: Visit) {
        if (!visit.active.getAndSet(false)) return
        pending.get()?.takeIf { it.visit === visit }?.let { pending.compareAndSet(it, null) }
        val leaving = currentVisit.compareAndSet(visit, null)
        val original = mounted.get()?.takeIf { it.visit === visit }
        if (!leaving && original == null) return
        val held = token
        onMain {
            original?.let(::detach)
            if (held == null && leaving && currentVisit.get() == null) { resumeBrowserPause(); return@onMain }
            if (held == null || token !== held || currentVisit.get() != null ||
                unknown || revoked.get() || !ownerCurrent()) return@onMain
            returnClosedVisit(held, android.os.SystemClock.uptimeMillis() + 60_000)
        }
    }
    private fun returnClosedVisit(held: BrowserToolTakeoverToken, deadline: Long) {
        if (token !== held || currentVisit.get() != null || unknown || revoked.get() || !ownerCurrent()) return
        try {
            if (!binding.session.takeoverIdle(held)) {
                if (android.os.SystemClock.uptimeMillis() >= deadline) {
                    markUnknown("页面加载尚未结束；未归还或继续任务，请停止原任务核实。")
                } else main.postDelayed({ returnClosedVisit(held, deadline) }, 100)
                return
            }
            binding.session.releaseTakeover(held)
            if (token === held) token = null
            notice = "原浏览器已归还，原有手动暂停保持不变。"
            resumeBrowserPause()
        } catch (_: Exception) { markUnknown("浏览器归还未确认；请停止原任务核实。") }
    }
    fun revoke() {
        revoked.set(true)
        pauseEpoch = null
        pending.set(null)
        currentVisit.getAndSet(null)?.active?.set(false)
        val original = mounted.get() ?: return
        onMain { detach(original) }
    }
}
