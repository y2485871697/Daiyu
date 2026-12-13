package app.daiyu.android

import android.test.InstrumentationTestCase
import app.daiyu.android.assistants.AssistantProfile
import app.daiyu.android.browser.*
import app.daiyu.android.browser.bridge.*
import app.daiyu.android.browser.host.*
import app.daiyu.android.browser.network.BrowserCloseResult
import app.daiyu.android.browser.session.*
import app.daiyu.android.domain.*
import app.daiyu.android.integration.tools.CatalogBrowserBinding
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

@Suppress("DEPRECATION")
class ControllerBrowserVisualTest : InstrumentationTestCase() {
    private fun <T> main(block: () -> T): T {
        val task = FutureTask(block)
        instrumentation.runOnMainSync(task)
        return task.get(10, TimeUnit.SECONDS)
    }
    private class Fixture(initialTab: Boolean = true) : AutoCloseable {
        val identity = BrowserRunIdentity(ConversationId("visual-conversation"), RunId("visual-run"), "profile", MessageId("visual-message"))
        val grant = BrowserGrant(BrowserOwner(identity.runId.value, BrowserOwnerKind.MAIN), BrowserAccess.FULL)
        val registry = BrowserSessionRegistry()
        var allocations = 0
        var calls = 0
        var closes = 0
        var failCreate = false
        var failRebind = false
        var failBeforeRelease = false
        var releaseChecks = 0
        var loading = false
        var mounts = 0
        var detaches = 0
        var failDetach = false
        var failConfiguration = false
        val controls = mutableListOf<app.daiyu.android.browser.openminis.BrowserVisibleAction>()
        val configurations = mutableListOf<app.daiyu.android.browser.openminis.BrowserVisibleConfiguration>()
        val downloadListeners = mutableListOf<app.daiyu.android.browser.openminis.BrowserVisibleDownload?>()
        var onCreate: () -> Unit = {}
        var onBeforeRelease: () -> Unit = {}
        var pauseAccepted = true
        var paused = false
        var pauseEpoch = 0L
        var pauses = 0
        var resumes = 0
        var live = true
        val session = BrowserToolSession(grant, registry, object : BrowserTabLifecycle {
            override fun create(lease: BrowserTabLease) {
                allocations++
                onCreate()
                check(!failCreate) { "native creation uncertain" }
            }
            override fun close(lease: BrowserTabLease) { closes++ }
            override fun takeoverIdle(allocation: BrowserTabLease, lease: BrowserTabLease) = !loading
            override fun beforeReleaseTakeover(allocation: BrowserTabLease, lease: BrowserTabLease) {
                releaseChecks++
                onBeforeRelease()
                check(!failBeforeRelease) { "release state uncertain" }
            }
            override fun rebind(allocation: BrowserTabLease, lease: BrowserTabLease) {
                check(!failRebind) { "native rebind uncertain" }
            }
        }, object : BrowserExecutionPort {
            override fun execute(command: BrowserCommand, lease: BrowserTabLease): BrowserExecutionResult {
                calls++
                return BrowserExecutionResult("ok")
            }
        })
        val preparation = BrowserRunPreparation.prepare(identity, BrowserSettings(BrowserAccess.FULL), grant,
            setOf("new_tab", "list_tabs"), listOf("""{"action":"new_tab"}"""))
        val binding = CatalogBrowserBinding.create(AssistantProfile(identity.assistantId, "Test", ""),
            preparation.confirm(preparation.preview)) {
            object : CatalogBrowserBinding.Host {
                override val session get() = this@Fixture.session
                override fun closeWithResult(): BrowserCloseResult { session.close(); return BrowserCloseResult(true) }
                override fun closeStatus() = BrowserCloseResult(false)
            }
        }
        val owner = Message(identity.assistantMessageId, identity.conversationId, identity.runId,
            Message.ASSISTANT_ROLE, emptyList(), RunStatus.RUNNING)
        val controller = ControllerBrowserVisual(owner, binding, { live }, { pauses++; if (pauseAccepted) ++pauseEpoch else null },
            { paused }, { epoch -> if (epoch == pauseEpoch) { resumes++; true } else false }, { live = false; true }, attachVisible = { _, parent ->
                mounts++
                val child = android.view.View(parent.context)
                parent.addView(child)
                CatalogBrowserBinding.VisibleAttachment({ error("navigation not part of this fixture") },
                    { loading }, {
                        detaches++
                        check(!failDetach) { "detach uncertain" }
                        parent.removeView(child)
                    }, controlOriginal = { controls.add(it) }, configureOriginal = {
                        configurations.add(it)
                        check(!failConfiguration) { "configuration uncertain" }
                    }, downloadOriginal = { downloadListeners.add(it) })
            })
        init { if (initialTab) check(session.execute(mapOf("action" to "new_tab")) is BrowserOutcome.Confirmed) }
        override fun close() { controller.revoke(); binding.close() }
    }

    fun testRejectedPauseNeverChangesCurrentForSelectOrTakeover() = main {
        for (direct in listOf(false, true)) {
            val f = Fixture()
            try {
                val target = requireNotNull(f.session.currentTab)
                assertTrue(f.session.execute(mapOf("action" to "new_tab")) is BrowserOutcome.Confirmed)
                val original = requireNotNull(f.session.currentTab)
                val tabs = f.session.visibleTabs
                f.pauseAccepted = false
                val visit = requireNotNull(f.controller.openVisit())
                if (direct) visit.takeover(target) else visit.selectTab(target)
                val state = visit.snapshot()
                assertEquals(1, f.pauses)
                assertFalse(state.waiting)
                assertFalse(state.takenOver)
                assertFalse(state.unknown)
                assertFalse(f.controller.automationHeld)
                assertEquals(original, f.session.currentTab)
                assertEquals(tabs, f.session.visibleTabs)
                f.registry.assertCurrent(target)
                f.registry.assertCurrent(original)
                assertEquals(0, f.releaseChecks)
                assertEquals(0, f.resumes)
            } finally { f.close() }
        }
    }

    fun testAcceptedPauseSelectsTargetOnlyAfterActualPausedBoundary() = main {
        for (direct in listOf(false, true)) {
            val f = Fixture()
            try {
                val target = requireNotNull(f.session.currentTab)
                assertTrue(f.session.execute(mapOf("action" to "new_tab")) is BrowserOutcome.Confirmed)
                val original = requireNotNull(f.session.currentTab)
                var takeoverNotices = 0
                val visit = requireNotNull(f.controller.openVisit { takeoverNotices++ })
                if (direct) visit.takeover(target) else visit.selectTab(target)
                repeat(3) {
                    val waiting = visit.snapshot()
                    assertTrue(waiting.waiting)
                    assertFalse(waiting.takenOver)
                    assertEquals(0, takeoverNotices)
                    assertEquals(original, f.session.currentTab)
                    f.registry.assertCurrent(target)
                }
                assertEquals(1, f.pauses)
                assertTrue(f.session.execute(mapOf("action" to "get_text")) is BrowserOutcome.Confirmed)
                assertEquals(original, f.session.currentTab)
                assertEquals(1, f.calls)
                f.paused = true
                val acquired = visit.snapshot()
                assertFalse(acquired.waiting)
                assertTrue(acquired.takenOver)
                repeat(3) { assertTrue(visit.snapshot().takenOver) }
                assertEquals(1, takeoverNotices)
                assertFalse(acquired.unknown)
                val held = requireNotNull(f.session.currentTab)
                assertEquals(target.tabId, held.tabId)
                assertEquals(target.owner, held.owner)
                assertEquals(held, acquired.lease)
                val blocked = f.session.execute(mapOf("action" to "get_text"))
                assertTrue(blocked is BrowserOutcome.NotExecuted)
                assertEquals("BROWSER_TAKEN_OVER", (blocked as BrowserOutcome.NotExecuted).code)
                assertEquals(1, f.calls)
                assertEquals(0, f.resumes)
            } finally { f.close() }
        }
    }

    fun testSwitchReleaseFailureNeverReplaysEvenForKnownTakeoverErrors() = main {
        for (failure in listOf("BROWSER_STALE_TAB", "BROWSER_TAB_MISSING", "BROWSER_OPENMINIS_NATIVE_ACTIVE")) {
            val f = Fixture()
            try {
                val target = requireNotNull(f.session.currentTab)
                assertTrue(f.session.execute(mapOf("action" to "new_tab")) is BrowserOutcome.Confirmed)
                f.paused = true
                val visit = requireNotNull(f.controller.openVisit())
                visit.takeover(requireNotNull(f.session.currentTab))
                val held = f.session.currentTab
                f.onBeforeRelease = { error(failure) }
                visit.selectTab(target)
                assertTrue(visit.snapshot().unknown)
                assertEquals(1, f.releaseChecks)
                repeat(3) { visit.selectTab(target); visit.takeover(target); visit.restore(); visit.snapshot() }
                assertEquals(1, f.releaseChecks)
                assertEquals(held, f.session.currentTab)
                assertEquals(2, f.allocations)
                assertEquals(0, f.calls)
                assertEquals(0, f.resumes)
            } finally { f.close() }
        }
    }

    fun testVisibleCommandsForwardExactValuesAndConfigurationFailureIsNotReplayed() = main {
        val f = Fixture()
        try {
            f.paused = true
            val visit = requireNotNull(f.controller.openVisit())
            visit.takeover(requireNotNull(f.session.currentTab))
            assertTrue(visit.snapshot().takenOver)
            val parent = android.widget.FrameLayout(instrumentation.targetContext)
            visit.mount(parent)
            val config = app.daiyu.android.browser.openminis.BrowserVisibleConfiguration(
                com.openminis.app.browser.UserAgentProfile.DESKTOP_CHROME, null, 800, 600)
            val listener = app.daiyu.android.browser.openminis.BrowserVisibleDownload { _, _, _, _ -> }
            visit.control(app.daiyu.android.browser.openminis.BrowserVisibleAction.BACK)
            visit.configure(config)
            visit.downloads(listener)
            assertEquals(listOf(app.daiyu.android.browser.openminis.BrowserVisibleAction.BACK), f.controls)
            assertEquals(listOf(config), f.configurations)
            assertSame(listener, f.downloadListeners.last())
            f.failConfiguration = true
            visit.configure(config.copy(width = 900))
            assertTrue(visit.snapshot().unknown)
            val count = f.configurations.size
            visit.configure(config)
            visit.restore()
            assertEquals(count, f.configurations.size)
            assertEquals(0, f.resumes)
        } finally { f.close() }
    }

    fun testNewTabWaitsForPauseAndRetainsOriginalSessionAndAllocation() = main {
        val f = Fixture()
        try {
            val original = requireNotNull(f.session.currentTab)
            val visit = requireNotNull(f.controller.openVisit())
            visit.newTab()
            assertEquals(1, f.pauses)
            repeat(3) { assertTrue(visit.snapshot().waiting) }
            assertEquals(1, f.pauses)
            assertEquals(1, f.allocations)
            f.onCreate = {
                assertTrue(f.controller.automationHeld)
                assertTrue(visit.snapshot().waiting)
                visit.restore(); visit.closeTab(); visit.newTab()
                assertEquals(0, f.resumes)
                assertEquals(0, f.closes)
            }
            f.paused = true
            val state = visit.snapshot()
            assertTrue(state.takenOver)
            assertFalse(state.waiting)
            assertEquals(2, f.allocations)
            assertEquals(2, state.tabs.size)
            assertTrue(state.tabs.contains(original))
            assertEquals(original.owner, state.lease!!.owner)
            assertEquals(0, f.closes)
            assertEquals(0, f.calls)
            assertEquals(0, f.resumes)
            repeat(3) { visit.snapshot() }
            assertEquals(2, f.allocations)
            visit.restore()
            assertEquals(1, f.resumes)
        } finally { f.close() }
    }

    fun testNewTabFromEmptySessionAndLimitPreserveExistingTabs() = main {
        val f = Fixture(initialTab = false)
        try {
            val visit = requireNotNull(f.controller.openVisit())
            f.paused = true
            f.onCreate = { assertTrue(f.controller.automationHeld) }
            repeat(3) { visit.newTab(); assertTrue(visit.snapshot().takenOver) }
            val before = visit.snapshot().tabs
            visit.newTab()
            assertEquals(before, visit.snapshot().tabs)
            assertEquals(3, f.allocations)
            assertEquals(0, f.closes)
            assertEquals(0, f.calls)
            assertEquals(0, f.resumes)
            visit.restore()
            assertEquals(0, f.resumes)
        } finally { f.close() }
    }

    fun testLeavingPendingNewTabAndChangedCurrentNeverAllocate() = main {
        val f = Fixture()
        try {
            val visit = requireNotNull(f.controller.openVisit())
            visit.newTab()
            visit.close()
            f.paused = true
            visit.newTab()
            assertFalse(visit.snapshot().live)
            assertEquals(1, f.allocations)
            assertEquals(1, f.resumes)
            val current = requireNotNull(f.controller.openVisit())
            f.paused = false
            current.newTab()
            assertTrue(f.session.execute(mapOf("action" to "new_tab")) is BrowserOutcome.Confirmed)
            f.paused = true
            assertFalse(current.snapshot().waiting)
            assertFalse(current.snapshot().takenOver)
            assertEquals(2, f.allocations)
        } finally { f.close() }
    }

    fun testUnknownCreationAndOldTabReleaseNeverRetryOrResume() = main {
        for (releaseFailure in listOf(false, true)) {
            val f = Fixture()
            try {
                f.paused = true
                val visit = requireNotNull(f.controller.openVisit())
                visit.takeover(requireNotNull(f.session.currentTab))
                f.failRebind = releaseFailure
                f.failCreate = !releaseFailure
                visit.newTab()
                assertTrue(visit.snapshot().unknown)
                val attempts = f.allocations
                repeat(3) { visit.newTab(); visit.restore(); visit.snapshot() }
                assertEquals(attempts, f.allocations)
                assertEquals(if (releaseFailure) 1 else 2, attempts)
                assertEquals(0, f.resumes)
                assertTrue(f.controller.automationHeld)
            } finally { f.close() }
        }
    }

    fun testUnknownBeforeReleaseDoesNotRetryStillValidToken() = main {
        val f = Fixture()
        try {
            f.paused = true
            val visit = requireNotNull(f.controller.openVisit())
            visit.takeover(requireNotNull(f.session.currentTab))
            val held = f.session.currentTab
            f.failBeforeRelease = true
            visit.newTab()
            assertTrue(visit.snapshot().unknown)
            repeat(3) { visit.newTab(); visit.restore(); visit.snapshot() }
            assertEquals(1, f.releaseChecks)
            assertEquals(held, f.session.currentTab)
            assertEquals(1, f.allocations)
            assertEquals(0, f.closes)
            assertEquals(0, f.resumes)
        } finally { f.close() }
    }

    fun testMountedLoadingPageWaitsThenDetachesBeforeCreatingNewTab() = main {
        val f = Fixture()
        val parent = android.widget.FrameLayout(instrumentation.targetContext)
        try {
            f.paused = true
            val original = requireNotNull(f.session.currentTab)
            val visit = requireNotNull(f.controller.openVisit())
            visit.takeover(original)
            visit.mount(parent)
            f.loading = true
            visit.newTab()
            repeat(3) { assertTrue(visit.snapshot().waiting) }
            assertEquals(1, f.allocations)
            assertEquals(1, parent.childCount)
            assertEquals(0, f.detaches)
            assertEquals(0, f.releaseChecks)
            f.onBeforeRelease = {
                assertEquals(0, parent.childCount)
                assertEquals(f.releaseChecks, f.detaches)
            }
            f.onCreate = {
                assertEquals(0, parent.childCount)
                assertEquals(1, f.detaches)
                assertEquals(1, f.releaseChecks)
                assertTrue(f.controller.automationHeld)
            }
            f.loading = false
            val state = visit.snapshot()
            assertTrue(state.takenOver)
            assertFalse(state.waiting)
            assertEquals(2, f.allocations)
            assertEquals(2, state.tabs.size)
            assertTrue(state.tabs.any { it.tabId == original.tabId })
            assertEquals(0, f.closes)
            assertEquals(0, f.resumes)
            visit.mount(parent)
            assertEquals(2, f.mounts)
            assertEquals(1, parent.childCount)
            visit.restore()
            assertEquals(0, parent.childCount)
            assertEquals(2, f.detaches)
            assertEquals(0, f.resumes)
        } finally { f.close(); parent.removeAllViews() }
    }

    fun testMountedDetachFailurePreventsReleaseCreateAndRetry() = main {
        val f = Fixture()
        val parent = android.widget.FrameLayout(instrumentation.targetContext)
        try {
            f.paused = true
            val visit = requireNotNull(f.controller.openVisit())
            visit.takeover(requireNotNull(f.session.currentTab))
            visit.mount(parent)
            f.failDetach = true
            visit.newTab()
            assertTrue(visit.snapshot().unknown)
            repeat(3) { visit.newTab(); visit.restore(); visit.mount(parent); visit.snapshot() }
            assertEquals(1, f.mounts)
            assertEquals(1, f.detaches)
            assertEquals(0, f.releaseChecks)
            assertEquals(1, f.allocations)
            assertEquals(0, f.resumes)
        } finally { f.close(); parent.removeAllViews() }
    }

    fun testTabSnapshotListsOnlyOriginalSessionWithoutOpeningOrExecuting() = main {
        val f = Fixture()
        try {
            val visit = requireNotNull(f.controller.openVisit())
            assertEquals(listOf(f.session.currentTab), visit.snapshot().tabs)
            assertNull(visit.snapshot().page)
            repeat(3) { visit.snapshot() }
            assertEquals(1, f.allocations)
            assertEquals(0, f.calls)
            assertEquals(0, f.pauses)
            visit.close()
            assertTrue(visit.snapshot().tabs.isEmpty())
        } finally { f.close() }
    }

    fun testTakeoverWaitsForOriginalPausedBoundaryWithoutReplacingOrExecutingPage() = main {
        val f = Fixture()
        try {
            val original = requireNotNull(f.session.currentTab)
            val visit = requireNotNull(f.controller.openVisit())
            visit.takeover(original)
            assertEquals(1, f.pauses)
            assertTrue(visit.snapshot().waiting)
            assertFalse(visit.snapshot().takenOver)
            assertTrue(f.controller.automationHeld)
            f.registry.assertCurrent(original)
            assertEquals(1, f.allocations)
            assertEquals(0, f.calls)
            f.paused = true
            assertTrue(visit.snapshot().takenOver)
            assertFalse(visit.snapshot().waiting)
            assertNotSame(original, f.session.currentTab)
            assertEquals(1, f.allocations)
            visit.restore()
            assertEquals(1, f.resumes)
            assertFalse(f.controller.automationHeld)
        } finally { f.close() }
    }

    fun testLeavingPendingVisitCancelsOnlyItsOwnPauseWithoutAcquiringTab() = main {
        val f = Fixture()
        try {
            val original = requireNotNull(f.session.currentTab)
            val visit = requireNotNull(f.controller.openVisit())
            visit.takeover(original)
            visit.close()
            f.paused = true
            assertFalse(visit.snapshot().live)
            assertFalse(f.controller.automationHeld)
            f.registry.assertCurrent(original)
            assertEquals(1, f.resumes)
            assertFalse(requireNotNull(f.controller.openVisit()).snapshot().takenOver)
        } finally { f.close() }
    }

    fun testOpeningTaskUiWithEmptyOrExistingTabsNeverPausesOrCreates() = main {
        for (initialTab in listOf(false, true)) {
            val f = Fixture(initialTab)
            try {
                val original = f.session.currentTab
                val visit = requireNotNull(f.controller.openVisit())
                val pool = app.daiyu.android.browser.ui.BrowserUiPool(instrumentation.targetContext, visit)
                repeat(3) { pool.ensureTabForUI(); pool.refresh() }
                assertEquals(if (initialTab) 1 else 0, f.allocations)
                assertEquals(0, f.pauses)
                assertEquals(0, f.calls)
                assertEquals(original, f.session.currentTab)
                assertFalse(f.controller.automationHeld)
                pool.takeControl()
                assertEquals(1, f.pauses)
                assertTrue(visit.snapshot().waiting)
                f.paused = true
                pool.refresh()
                assertTrue(visit.snapshot().takenOver)
                assertEquals(1, f.allocations)
                visit.close()
                assertFalse(f.controller.automationHeld)
                assertEquals(1, f.resumes)
                assertEquals(0, f.calls)
            } finally { f.close() }
        }
    }

    fun testClosingTakenOverVisitReturnsExactTabWithoutResumingOrRecreating() = main {
        val f = Fixture()
        val parent = android.widget.FrameLayout(instrumentation.targetContext)
        try {
            f.paused = true
            val visit = requireNotNull(f.controller.openVisit())
            val original = requireNotNull(f.session.currentTab)
            visit.takeover(original)
            visit.mount(parent)
            val held = requireNotNull(f.session.currentTab)
            assertTrue(f.controller.automationHeld)
            visit.close()
            val returned = requireNotNull(f.session.currentTab)
            assertEquals(held.owner, returned.owner)
            assertEquals(held.tabId, returned.tabId)
            assertFalse(held == returned)
            f.registry.assertCurrent(returned)
            assertFalse(f.controller.automationHeld)
            assertTrue(f.paused)
            assertEquals(0, f.resumes)
            assertEquals(1, f.detaches)
            assertEquals(0, parent.childCount)
            assertEquals(1, f.allocations)
            assertEquals(1, f.releaseChecks)
            visit.close()
            assertEquals(1, f.releaseChecks)
            val reopened = requireNotNull(f.controller.openVisit())
            visit.close()
            assertTrue(reopened.snapshot().live)
            assertFalse(reopened.snapshot().takenOver)
            assertEquals(returned, f.session.currentTab)
            assertEquals(0, f.calls)
        } finally { f.close(); parent.removeAllViews() }
    }

    fun testClosingWithUnknownDetachOrReleaseNeverResumesOrRetries() = main {
        for (detachFailure in listOf(false, true)) {
            val f = Fixture()
            val parent = android.widget.FrameLayout(instrumentation.targetContext)
            try {
                f.paused = true
                val visit = requireNotNull(f.controller.openVisit())
                visit.takeover(requireNotNull(f.session.currentTab))
                visit.mount(parent)
                f.failDetach = detachFailure
                f.failBeforeRelease = !detachFailure
                visit.close()
                assertTrue(f.controller.automationHeld)
                assertEquals(0, f.resumes)
                val releaseChecks = f.releaseChecks
                repeat(3) { visit.close(); visit.restore() }
                assertEquals(releaseChecks, f.releaseChecks)
                assertEquals(1, f.detaches)
                assertEquals(1, f.allocations)
                assertTrue(requireNotNull(f.controller.openVisit()).snapshot().unknown)
            } finally { f.close(); parent.removeAllViews() }
        }
    }

    fun testKnownBusyPrecheckDoesNotPermanentlyPoisonOriginalBrowser() = main {
        val f = Fixture()
        try {
            val original = requireNotNull(f.session.currentTab)
            val reservation = f.registry.reserveOperation(original)
            try {
                f.paused = true
                val visit = requireNotNull(f.controller.openVisit())
                visit.takeover(original)
                assertFalse(visit.snapshot().unknown)
                assertFalse(visit.snapshot().takenOver)
                assertFalse(f.controller.automationHeld)
                f.registry.assertCurrent(original)
            } finally { reservation.close() }
            assertEquals(1, f.allocations)
            assertEquals(0, f.calls)
        } finally { f.close() }
    }

    fun testBrowserPauseReturnsAutomaticallyButManualPauseAndStopNeverResume() = main {
        for (kind in listOf("browser", "manual-before", "manual-after", "stop")) {
            val f = Fixture()
            try {
                if (kind == "manual-before") f.paused = true
                val visit = requireNotNull(f.controller.openVisit())
                visit.takeover(requireNotNull(f.session.currentTab))
                f.paused = true
                assertTrue(visit.snapshot().takenOver)
                if (kind == "manual-after") f.pauseEpoch++
                if (kind == "stop") visit.stop()
                visit.close()
                assertEquals(if (kind == "browser") 1 else 0, f.resumes)
                visit.close()
                assertEquals(if (kind == "browser") 1 else 0, f.resumes)
                assertEquals(0, f.calls)
            } finally { f.close() }
        }
    }

    fun testExplicitReturnPreservesPreexistingManualPauseAndUnmountDoesNotResume() = main {
        for (manuallyPaused in listOf(false, true)) {
            val f = Fixture()
            val parent = android.widget.FrameLayout(instrumentation.targetContext)
            try {
                f.paused = manuallyPaused
                val visit = requireNotNull(f.controller.openVisit())
                visit.takeover(requireNotNull(f.session.currentTab))
                f.paused = true
                assertTrue(visit.snapshot().takenOver)
                visit.mount(parent)
                visit.unmount(parent)
                assertEquals(0, f.resumes)
                visit.restore()
                assertEquals(if (manuallyPaused) 0 else 1, f.resumes)
                assertTrue(f.session.controlState().requiresObservation)
                visit.close()
                assertEquals(if (manuallyPaused) 0 else 1, f.resumes)
            } finally { f.close(); parent.removeAllViews() }
        }
    }


    fun testDelayedReturnIsBoundToOriginalTokenAndNeverReturnsLaterTakeover() {
        lateinit var f: Fixture
        lateinit var visit: ControllerBrowserVisual.Visit
        val parent = main { android.widget.FrameLayout(instrumentation.targetContext) }
        try {
            main {
                f = Fixture()
                visit = requireNotNull(f.controller.openVisit())
                visit.takeover(requireNotNull(f.session.currentTab))
                f.paused = true
                assertTrue(visit.snapshot().takenOver)
                visit.mount(parent)
                f.loading = true
                visit.restore()
                assertEquals(0, f.resumes)
                f.loading = false
                visit.restore()
                assertEquals(1, f.resumes)
                f.paused = false
                visit.takeover(requireNotNull(f.session.currentTab))
                f.paused = true
                assertTrue(visit.snapshot().takenOver)
            }
            Thread.sleep(200)
            main {
                assertTrue(visit.snapshot().takenOver)
                assertEquals(1, f.releaseChecks)
                assertEquals(1, f.resumes)
            }
        } finally { main { f.close(); parent.removeAllViews() } }
    }

    fun testClosingLoadingPageReturnsOnceAfterIdleWithoutAnotherUserAction() {
        lateinit var f: Fixture
        lateinit var visit: ControllerBrowserVisual.Visit
        val parent = main { android.widget.FrameLayout(instrumentation.targetContext) }
        try {
            main {
                f = Fixture()
                visit = requireNotNull(f.controller.openVisit())
                visit.takeover(requireNotNull(f.session.currentTab))
                f.paused = true
                assertTrue(visit.snapshot().takenOver)
                visit.mount(parent)
                f.loading = true
                visit.close()
                assertTrue(f.controller.automationHeld)
                assertEquals(0, f.releaseChecks)
                assertEquals(0, f.resumes)
                f.loading = false
            }
            Thread.sleep(200)
            main {
                assertFalse(f.controller.automationHeld)
                assertEquals(1, f.releaseChecks)
                assertEquals(1, f.resumes)
                visit.close()
                assertEquals(1, f.resumes)
            }
        } finally { main { f.close(); parent.removeAllViews() } }
    }

    fun testBrowserOwnedPauseNeverResumesAfterUncertainDetachOrRelease() = main {
        for (detachFailure in listOf(false, true)) {
            val f = Fixture()
            val parent = android.widget.FrameLayout(instrumentation.targetContext)
            try {
                val visit = requireNotNull(f.controller.openVisit())
                visit.takeover(requireNotNull(f.session.currentTab))
                f.paused = true
                assertTrue(visit.snapshot().takenOver)
                visit.mount(parent)
                f.failDetach = detachFailure
                f.failBeforeRelease = !detachFailure
                visit.close()
                assertTrue(f.controller.automationHeld)
                assertEquals(0, f.resumes)
                val releases = f.releaseChecks
                repeat(3) { visit.close(); visit.restore() }
                assertEquals(releases, f.releaseChecks)
                assertEquals(0, f.resumes)
            } finally { f.close(); parent.removeAllViews() }
        }
    }

}
