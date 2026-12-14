"""Source wiring checks only; Android position assertions live in androidTest."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / 'app/src/main/kotlin/app/daiyu/android'


def source(path):
    return (SOURCE / path).read_text()


class PagePositionContract(unittest.TestCase):
    def test_rootfs_reloads_current_directory_without_clearing_visible_rows(self):
        panel = source('ui/screens/settings/LinuxRootfsPanel.kt')
        pause = panel.split('Lifecycle.Event.ON_PAUSE)', 1)[1].split('\n', 1)[0]
        self.assertIn('request?.set(true)', pause)
        self.assertNotIn('listing = null', pause)
        self.assertIn('Lifecycle.Event.ON_RESUME && !busy) load()', panel)

    def test_shared_position_is_separate_from_loading_and_revoked_data(self):
        page = source('ui/screens/settings/WorkspaceSettingsScreen.kt')
        self.assertIn('listState = if (showShared && (!loaded || restoringDirectory)) loadingListState else listState', page)
        self.assertIn('listing = null; shownTree = null', page)
        self.assertIn('callbackEpoch = epoch.incrementAndGet()', page)
        self.assertIn('if (tree != null && tree in values) browse(tree, restoring = true)', page)
        self.assertIn('listing = result; shownTree = uri; lastTree = uri', page)
        self.assertNotIn('lastTree = uri; request', page)

    def test_provider_model_topbar_stays_with_retained_page_and_loading_is_isolated(self):
        route = source('ui/screens/settings/ProviderManagementRoute.kt')
        self.assertIn('val modelScrollOwner = detail?.pageUi ?: pausedDraft?.pageUi', route)
        self.assertIn('key(modelScrollOwner) { MiuixScrollBehavior() }', route)
        self.assertLess(route.index('key(modelScrollOwner)'), route.index('key(d.pageUi)'))
        self.assertIn('pageUi = d.pageUi, modelScrollBehavior = modelScrollBehavior', route)
        catalog = source('ui/screens/settings/ProviderCatalogSettingsScreen.kt')
        self.assertEqual(catalog.count('scrollBehavior = modelScrollBehavior'), 2)
        page = source('ui/screens/settings/LocalCatalogModelsScreen.kt')
        self.assertIn('scrollBehavior = if (snapshot == null) loadingScrollBehavior else scrollBehavior', page)
        scaffold = source('ui/screens/settings/SettingsScaffold.kt')
        self.assertIn('scrollBehavior: ScrollBehavior = MiuixScrollBehavior()', scaffold)
        self.assertIn('containerColor = settingsPageBackground(), scrollBehavior = scrollBehavior', scaffold)

    def test_gateway_keeps_view_but_renews_save_admission(self):
        host = source('MainActivity.kt')
        stop = host.split('override fun onStop() {', 1)[1].split('override fun onDestroy()', 1)[0]
        self.assertNotIn('retainedPage = "settings"', stop)
        self.assertIn('gatewayOwner?.revoke()', stop)
        self.assertIn('gatewayReloadPending = true; gatewayReplacementAuthorized = false', host)
        self.assertIn('gatewayReloadPending) loadSessionGateway(restore = true)', host)
        self.assertIn('if (owner != null && value != null) {\n                            SessionGatewaySettingsScreen', host)
        self.assertIn('oldEditor == editor && oldEditing == editing', host)
        self.assertIn('gatewayOwner !== owner', host)
        self.assertIn('gatewayOwner === owner && !gatewayReloadPending', host)

    def test_history_search_keeps_navigation_but_expires_old_callbacks(self):
        host = source('MainActivity.kt')
        pause = host.split('override fun onPause() {', 1)[1].split('override fun onStop()', 1)[0]
        self.assertNotIn('searchPage = null', pause)
        self.assertIn('historySearchEpoch++', pause)
        self.assertIn('epoch == historySearchEpoch && searchPage === page', host)
        dialog = source('ui/app/SearchHistoryDialog.kt')
        self.assertIn('visit === renderedVisit && currentOwner()', dialog)
        self.assertIn('if (resumed && !nextResumed) {\n                visit = Any()', dialog)
        self.assertIn('now.generation == generation', dialog)
        self.assertIn('LaunchedEffect(request, query, searchAll, resumed)', dialog)

    def test_history_search_preserves_only_a_read_only_render_frame_while_restoring_fresh_pages(self):
        dialog = source('ui/app/SearchHistoryDialog.kt')
        self.assertIn('state = if (useResultsPosition) listState else loadingListState', dialog)
        self.assertIn('val renderFrame = if (phase == SearchPhase.Results) DisplayedHistoryResults(', dialog)
        self.assertIn('snapshot.results, snapshot.appendPhase, snapshot.nextCursor != null', dialog)
        self.assertIn('val useResultsPosition = renderFrame != null', dialog)
        self.assertIn('itemsIndexed(renderFrame.rows,', dialog)
        self.assertIn('when (renderFrame.appendPhase)', dialog)
        self.assertIn('if (renderFrame.hasMore)', dialog)
        self.assertIn('val renderReadOnly = !resumed', dialog)
        frame = dialog.split('private data class DisplayedHistoryResults(', 1)[1].split('\n)', 1)[0]
        for forbidden in ('Cursor', 'generation', 'reader', 'permit', 'onClick'):
            self.assertNotIn(forbidden, frame)
        self.assertIn('DisposableEffect(requests, lifecycle)', dialog)
        self.assertIn('onDispose { lifecycle.removeObserver(observer); requests.cancel() }', dialog)
        self.assertIn('.then(if (!renderReadOnly) Modifier', dialog)
        self.assertEqual(1, dialog.count('if (!renderReadOnly && available() && now.generation == generation && now.request == request &&'))
        self.assertNotIn('search_load_more', dialog)
        self.assertIn('fun retryPage() { if (requestCurrent()) requests.loadMore() }', dialog)
        self.assertIn('SearchAppendPhase.Idle -> Unit', dialog)
        self.assertIn('now.phase == SearchPhase.Results && (searchAll || hit.conversationId == conversationId)', dialog)
        device = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/SearchHistoryDialogTest.kt').read_text()
        case = device.split('fun testResumeKeepsPagedResultsAndPositionWithoutAnotherReadAndRejectsOldClicks()',1)[1].split('\n    fun ',1)[0]
        for oracle in ('mainThread { oldClick() }', 'assertNull(opened)', 'assertEquals(1, reads.get())',
                       'assertEquals(bounds, node(target).fetchSemanticsNode().boundsInRoot)', 'assertEquals(scroll,'):
            self.assertIn(oracle, case)


if __name__ == '__main__':
    unittest.main()
