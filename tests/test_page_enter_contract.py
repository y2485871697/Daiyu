"""检查页面进入动画的源码连接。"""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
NAV = ROOT / 'app/src/main/kotlin/app/daiyu/android/ui/navigation'


class PageEnterContractTest(unittest.TestCase):
    def setUp(self):
        self.host = (NAV / 'PageBackGestures.kt').read_text()
        self.layers = (NAV / 'PageBackPreviewLayers.kt').read_text()

    def test_drawer_offset_does_not_drive_chat_composition_or_rebuild_the_panel_draw(self):
        pane = (NAV.parent / 'components/ConversationSidePaneScaffold.kt').read_text()
        chat = NAV.parent / 'screens/chat/conversation'
        screen = (chat / 'ChatScreen.kt').read_text().split('internal fun DaiyuChatScreen(', 1)[1]
        self.assertNotIn('LocalConversationDrawerBlocksIme.current', screen)
        self.assertIn('BindDrawerTraceInput(drawerTraceInput)', screen)
        media = (chat / 'MediaParameterMotion.kt').read_text().split('fun mediaParameterLayer(', 1)[1]
        self.assertLess(media.index('if (panel == null) return null'), media.index('LocalConversationDrawerBlocksIme.current'))
        self.assertIn('val exposed = derivedStateOf(structuralEqualityPolicy())', pane)
        self.assertIn('onDrawWithContent { if (exposed.value) drawContent() }', pane)

    def test_rebinding_settled_sections_skips_draw_subscription_and_timeline_copy(self):
        listing = (NAV.parent / 'screens/chat/conversation/ChatMessageList.kt').read_text()
        self.assertIn('paintEligible && !terminalDrawn && LocalChatPresentationActive.current', listing)
        self.assertIn('if (!last) imageOffset += remember(WorkflowSnapshotKey(section))', listing)
        self.assertNotIn('(ordered.leading + ordered.steps).count', listing)
        self.assertIn('imageOffset = imageOffset + leadingImages + stepImages', listing)

    def test_directory_entry_uses_prepared_brands_and_stable_lazy_row_keys(self):
        settings = NAV.parent / 'screens/settings'
        route = (settings / 'ProviderManagementRoute.kt').read_text().split('fun refresh()', 1)[1]
        page = (settings / 'ProviderDirectoryPage.kt').read_text()
        load = route.split('withContext(Dispatchers.IO)', 1)[1].split('Triple(value, detailCurrent, cards)', 1)[0]
        self.assertIn('summary.copy(preparedName = registration.name)', load)
        self.assertIn('if (preparedName == name) preparedBrand else brandFor(name)', page)
        self.assertIn('itemsIndexed(rows, key = { _, registration -> registration.slotId })', page)
        self.assertNotIn('.brandFor(', page.split('fun ProviderDirectoryPage(', 1)[1])

    def test_entry_requires_an_exact_predecessor_and_gives_pop_priority(self):
        transition = self.layers.split('fun transition(', 1)[1].split('fun freezeCurrent(', 1)[0]
        self.assertLess(transition.index('val departure = enter(key, contentKey, nextBackTarget = backTargetKey)'), transition.index('if (!animateEnter'))
        self.assertIn('if (departure != null) return@synchronousTrace departure', transition)
        self.assertIn('previous.sourceKey != backTargetKey || previous.childChangeCaptured == false', transition)
        self.assertIn('val source = frames[previous.sourceKey]?.takeIf', transition)
        self.assertIn('it.animateReturn && size != IntSize.Zero && it.size == size', transition)
        self.assertIn('forward = true', transition)
        self.assertIn('val forward: Boolean = false', self.layers)
        self.assertIn('layers.transition(visualRouteKey, visualBackTargetKey, animateEnter = animateBackEnabled && resumed, size = viewport, contentKey = contentKey)', self.host)
        self.assertIn('frame.sourceKey = if (visualRouteKey == routeKey) contentKey else visualRouteKey', self.host)

    def test_overlay_copy_is_elided_only_for_uncover_or_push_from_its_source(self):
        enter = self.layers.split('val uncoveringRoot = ', 1)[1].split('currentKey = key', 1)[0]
        for gate in ('!returning && pending == null && it.backTargetKey == null',
                     'nextBackTarget == null && key == it.sourceKey && contentKey == key',
                     'val pushingFromRoot = it.sourceKey == nextBackTarget && key != nextBackTarget',
                     'it.key != it.sourceKey && it.contentKey == it.sourceKey && (uncoveringRoot || pushingFromRoot)',
                     '!it.holdingForChild && it.childChangeCaptured == null',
                     'if (!discardedOverlay)', 'if (returning) freeze(it) else freezeForNavigation(it)'):
            self.assertIn(gate, enter)

    def test_open_drawer_scope_change_rebuilds_only_the_uncovered_chat_source(self):
        # Switching conversations can leave chat-sidebar as the first route of a fresh scope.
        overlay = self.host.split('val overlayRoot = if (', 1)[1].split('val target = layers.find', 1)[0]
        for token in ('retainedRootVisible && retainedRootActive', 'contentKey == retainedRootKey',
                      'visualRouteKey == routeKey', 'routeKey != retainedRootKey',
                      'layers.rootBehindOverlay(retainedRootKey)'):
            self.assertIn(token, overlay)
        self.assertIn('overlayRoot?.animateReturn = frame.animateReturn', self.host)
        self.assertIn('preview = overlayRoot ?: frame.takeIf { retainedRootVisible && captureFromContent }', self.host)
        self.assertIn('LocalPageBackPreviewFrame provides preview', self.host)
        self.assertIn('(frames[key] ?: frame(key)).takeUnless { it.frozen }', self.layers)
        self.assertIn('frame.key == current.sourceKey', self.layers.split('fun trim(', 1)[1])
        transition = self.layers.split('fun transition(', 1)[1].split('fun freezeCurrent(', 1)[0]
        self.assertLess(transition.index('previous.sourceKey != backTargetKey'), transition.index('freezeForNavigation(it)'))
        self.assertIn('!it.frozen && it.animateReturn && it.size == size && it.generation > 0L', transition)
        self.assertLess(transition.index('freezeForNavigation(it)'), transition.index('it.canDrawPreview'))

    def test_nested_content_holds_only_its_outgoing_visit_and_cold_children_do_not_push(self):
        self.assertIn('it.childChangeCaptured = it.animateReturn && it.size != IntSize.Zero', self.layers)
        self.assertIn('it.holdingForChild = it.childChangeCaptured == true', self.layers)
        self.assertIn('val pendingLayer = if (held == null && frame.holdingForChild && resumed && !showDeparture', self.host)
        self.assertIn('layers.pendingChildLayer(frame, IntSize(size.width.toInt(), size.height.toInt()))', self.host)
        self.assertIn('held != null -> drawImage(held) pendingLayer != null -> drawLayer(pendingLayer) '
                      'else -> { if (frame.holdingForChild) frame.childChangeCaptured = false drawContent()',
                      ' '.join(self.host.split()))
        self.assertIn('drawContent()', self.host)
        self.assertIn('var holdingForChild by mutableStateOf(false)', self.layers)
        self.assertIn('layers.frame(visualRouteKey, sourceKey = if (visualRouteKey == routeKey) contentKey else visualRouteKey, contentKey = contentKey)', self.host)

    def test_original_push_geometry_places_the_frozen_old_page_below_one_live_page(self):
        previous = self.host.index('testTag("page-enter-previous")')
        scrim = self.host.index('testTag("page-enter-scrim")')
        live = self.host.index('key(contentKey) {')
        self.assertLess(previous, scrim)
        self.assertLess(scrim, live)
        # Only the clock fixture may override placement. Pin both the exact raw
        # expression and the unmodified production fallback on the same layer.
        layer = self.host[:previous].rsplit('Box(Modifier.fillMaxSize().graphicsLayer {', 1)[1]
        self.assertIn('enterPreviewProbe: ((Float) -> Float)? = null', self.host)
        self.assertNotIn('enterPreviewProbe', (NAV.parent.parent / 'MainActivity.kt').read_text())
        self.assertIn('val offset = -departure.direction * size.width * 0.25f * exit.value '
                      'translationX = enterPreviewProbe?.invoke(offset) ?: offset '
                      'alpha = 1f - 0.1f * exit.value', ' '.join(layer.split()))
        self.assertEqual(1, layer.count('translationX ='))
        for token in ('alpha = 1f - 0.1f * exit.value',
                      'alpha = 0.5f * exit.value',
                      'kotlin.math.round(departure.direction * size.width * (1f - exit.value))',
                      '(showDeparture && departure?.forward == true)',
                      'if (departure != null && showDeparture && !departure.forward) Box('):
            self.assertIn(token, self.host)
        self.assertEqual(1, self.host.count('{ content() }'))
        self.assertNotIn('drawLayer(departure.frame.layer)', self.host)

    def test_dim_single_solid_layer_without_recording_animated_paint(self):
        for tag in ('page-back-scrim', 'page-enter-scrim', 'page-back-departure-scrim'):
            part = self.host.split('.testTag("' + tag + '")', 1)[0].rsplit('Box(Modifier.fillMaxSize()', 1)[1]
            self.assertIn('.graphicsLayer {', part)
            self.assertIn('compositingStrategy = CompositingStrategy.ModulateAlpha', part)
            self.assertIn('}.background(Color.Black)', part)
            self.assertNotIn('drawBehind', part)

    def test_entry_reuses_original_programmatic_curve_not_the_gesture_preference(self):
        self.assertIn('if (departure.progress == 0f) exit.animateTo(1f, tween(durationMillis = 500, easing = NavProgrammaticEasing))', self.host)
        self.assertIn('else exit.animateTo(1f, spring(dampingRatio = 1f, stiffness = 146f, visibilityThreshold = 0.0025f),', self.host)
        transition = self.layers.split('fun transition(', 1)[1].split('fun freezeCurrent(', 1)[0]
        for forbidden in ('swipeDismissEnabled', 'predictiveBackEnabled', 'back()', 'dispatchBack'):
            self.assertNotIn(forbidden, transition)

    def test_pending_capture_and_transition_input_have_explicit_gates(self):
        self.assertNotIn('departure.frame.capture?.join()', self.host)
        self.assertIn('departure.returnSkipped = true', self.host)
        self.assertIn('departing && departure.frame.canDrawPreview && !departure.returnSkipped && !departure.forwardSkipped && state.previewAllowed', self.host)
        self.assertIn('if (departure != null && showDeparture && departure.forward)', self.host)
        self.assertIn('departure.forwardSkipped = true', self.host)
        self.assertIn('departure?.forward == true && departing && !showDeparture', self.host)
        self.assertIn('LaunchedEffect(departure, departure?.forwardSkipped, resumed, pauseEpoch)', self.host)
        self.assertIn('var forwardSkipped by mutableStateOf(false)', self.layers)
        self.assertIn('if (frame.holdingForChild) frame.childChangeCaptured = false', self.host)
        self.assertNotIn('testTag("page-enter-blocker")', self.host)
        self.assertIn('state.transitionBlocked = (activeDeparture && departure?.forward != true) ||', self.host)
        self.assertIn('testTag("page-back-departure").pointerInput(departure)', self.host)

    def test_predictive_back_takes_over_the_forward_clock_before_updating_progress(self):
        handler = self.host.split('override fun handleOnBackStarted(', 1)[1].split('override fun handleOnBackProgressed(', 1)[0]
        self.assertLess(handler.index('activeState.interruptEnterMotion()'), handler.index('activeState.update(owner'))
        takeover = self.host.split('state.interruptEnterMotion = {', 1)[1].split('val diagnosticSettling', 1)[0]
        for token in ('departure?.forward == true', 'departure.forwardSkipped = true', 'departing = false'):
            self.assertIn(token, takeover)

    def test_frame_fixture_keeps_cold_clock_paused_and_samples_pixels_before_geometry(self):
        test = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/navigation/PageEnterActivityTest.kt').read_text()
        motion = test.split('private fun assertEntryMotion(', 1)[1].split('fun testEnteringPage', 1)[0]
        self.assertLess(motion.index('val pixels = captureScreenNode'), motion.index('val live ='))
        cold = test.split('fun testInitiallyMountedNestedPageHasNoInventedParentEntry()', 1)[1].split('fun testSidebar', 1)[0]
        self.assertLess(cold.index('ui.mainClock.autoAdvance = false'), cold.index('mount(local = true)'))
        for token in ('repeat(40)', 'first child covers blue settings', 'second child covers green first child',
                      'sidebar fixture was really drawn green', 'Build.VERSION.SDK_INT < 28'):
            self.assertIn(token, test)
        self.assertNotIn('.performClick()', test)

    def test_deferred_android_regressions_cover_entry_frames_and_exclusions(self):
        test = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/navigation/PageEnterActivityTest.kt').read_text()
        for method in ('testEnteringPageUsesOriginalMotionWithBothGesturesDisabled',
                       'testEnteringPageMirrorsTheOriginalMotionInRtl',
                       'testInitiallyMountedNestedPageHasNoInventedParentEntry',
                       'testNestedEntriesKeepOneLiveControllerAndDoNotReplayOnLoadingChanges',
                       'testSidebarContentAliasEntersARealPageAndEntryAcceptsDestinationTouch',
                       'testColdStartReplacementAndScopeChangeDoNotInventAnEntry',
                       'testDialogRoutesAndPreviewSuppressionDoNotMoveUnderlyingContent'):
            self.assertIn('fun ' + method + '(', test)
        for token in ('swipeDismissEnabled = false, predictiveBackEnabled = prediction',
                      'progress > 0f && progress < 1f', 'initial.width * .25f * progress',
                      'val alpha = 1f - .1f * progress', 'val light = 1f - .5f * progress',
                      'assertEquals(1, controllers)', 'assertEquals(0, disposed)',
                      'scopeId++; screen = "settings"', '.performTouchInput { click(',
                      'assertEquals(0, fixture.opens.get())', 'assertEquals("settings", clickedScreen)',
                      'testBackInterruptsForwardEntryWithoutWaitingForItsAnimation'):
            self.assertIn(token, test)


if __name__ == '__main__':
    unittest.main()
