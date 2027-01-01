"""检查页面返回手势的源码连接。"""
from pathlib import Path
import xml.etree.ElementTree as ET
import unittest

ROOT = Path(__file__).resolve().parents[1]
APP = ROOT / 'app/src/main/kotlin/app/daiyu/android'
HOST = APP / 'ui/navigation/PageBackGestures.kt'


class PageBackGestureContractTest(unittest.TestCase):
    def setUp(self):
        self.host = HOST.read_text(encoding='utf-8')
        self.main = (APP / 'MainActivity.kt').read_text(encoding='utf-8')

    def test_chat_return_refresh_only_invalidates_changed_configuration(self):
        reload = self.main.split('    private fun reloadConfirmedModelLabel(', 1)[1].split('    private fun refreshAutomaticCompression()', 1)[0]
        self.assertIn('retainBalanceForProvider ?: confirmedGptSpeed?.editor?.slotId', reload)
        self.assertIn('controller.providerBalances.cached(balanceProvider) !== balanceRuntime', reload)
        self.assertIn('modelLabelRead === request && selected?.id == conversation && editorGeneration == generation', reload)
        self.assertIn('if (it is kotlinx.coroutines.CancellationException) throw it', reload)
        self.assertIn('!previous.hasSameConfiguration(next)', reload)
        self.assertIn('if (previous != next) confirmedGptSpeed = next', reload)
        self.assertIn('if (configurationChanged) contextModelRevision++', reload)
        self.assertIn('if (presentationChanged)', reload)
        self.assertLess(reload.index('balanceRuntime = saved?.third'), reload.index('publishChat(rowsChanged = false)'))

    def test_production_host_consumes_both_existing_preferences(self):
        for field in ('swipeDismissEnabled', 'predictiveBackEnabled'):
            self.assertIn(f'{field} = appearance.{field}', self.main)
        self.assertIn('dispatchBack = { onBackPressedDispatcher.onBackPressed() }', self.main)
        self.assertIn('canNavigateBack = retainedPage != "chat"', self.main)

    def test_root_registration_precedes_page_content_and_native_prompts_stay_outside(self):
        start = self.main.index('app.daiyu.android.ui.navigation.PageBackGestureHost(')
        handler = self.main.index('BackHandler(enabled = retainedPage != "chat")', start)
        route = self.main.index('\n                when (if (retainedPage == \"assistant-edit\") assistantEditReturnPage else retainedPage) {', handler)
        prompts = self.main.index('\n                TerminalTasksSurface()', route)
        self.assertLess(start, handler)
        self.assertLess(handler, route)
        self.assertIn('\n                }\n                TerminalTasksSurface()', self.main[route:prompts + 60])

    def test_nested_pages_share_the_same_wrapper_without_rewriting_their_back_actions(self):
        for file in ('VoiceSettingsPanel.kt', 'ProductionVoiceAccountPage.kt', 'VoiceAccountPanel.kt',
                     'ui/SubAgentSettingsScreen.kt', 'ui/screens/settings/SettingsHomeScreen.kt',
                     'ui/screens/settings/ProviderManagementRoute.kt', 'ui/screens/settings/LinuxRootfsPanel.kt'):
            self.assertIn('import app.daiyu.android.ui.navigation.PageBackHandler as BackHandler',
                          (APP / file).read_text(encoding='utf-8'))

    def test_dialog_and_menu_callbacks_keep_their_own_dispatch(self):
        for file in ('ui/screens/assistants/AvatarCropDialog.kt',
                     'ui/screens/chat/conversation/ChatMenuLayer.kt'):
            self.assertIn('import androidx.activity.compose.BackHandler',
                          (APP / file).read_text(encoding='utf-8'))

    def test_prediction_runs_only_on_supported_resumed_pages(self):
        self.assertIn('predictiveBackEnabled && Build.VERSION.SDK_INT >= 34', self.host)
        self.assertIn('if (callback.isEnabled != currentEnabled) callback.isEnabled = currentEnabled', self.host)
        self.assertIn('if (!activeState.predictiveEnabled) return', self.host)
        self.assertIn('BackHandler(enabled, onBack)', self.host)
        self.assertIn('val currentEnabled by rememberUpdatedState(enabled && state.resumed)', self.host)

    def test_predictive_completion_is_synchronous_and_cancellation_resets(self):
        handler = self.host.split('internal fun PageBackHandler(', 1)[1].split('internal fun PageBackGestureHost(', 1)[0]
        started = handler.split('override fun handleOnBackStarted(', 1)[1].split('override fun handleOnBackProgressed(', 1)[0]
        progressed = handler.split('override fun handleOnBackProgressed(', 1)[1].split('override fun handleOnBackCancelled(', 1)[0]
        cancelled = handler.split('override fun handleOnBackCancelled()', 1)[1].split('override fun handleOnBackPressed()', 1)[0]
        pressed = handler.split('override fun handleOnBackPressed()', 1)[1].split('    SideEffect {', 1)[0]
        for part in (started, progressed, cancelled, pressed):
            self.assertNotIn('launch', part)
            self.assertNotIn('events.collect', part)
        for part in (started, progressed):
            self.assertIn('activeState.alive', part)
            self.assertIn('!currentEnabled', part)
            self.assertIn('activeState.transitionBlocked', part)
            self.assertIn('activeState.committing', part)
            self.assertIn('session.rejected = true', part)
            self.assertIn('direction = activeState.returnDirection', part)
            self.assertNotIn('commitBack', part)
        self.assertIn('activeState !== currentState', progressed)
        self.assertIn('activeState.reset(owner)', progressed)
        self.assertIn('if (currentPreview) backEvent.progress else 0f', progressed)
        self.assertIn('session.clear()', cancelled)
        self.assertIn('gesture = null', self.host)
        self.assertNotIn('commitBack', cancelled)
        self.assertIn('if (!session.rejected && activeState.alive && currentEnabled)', pressed)
        self.assertEqual(1, pressed.count('activeState.commitBack { currentBack() }'))
        self.assertIn('finally {\n                    handleOnBackCancelled()', pressed)
        self.assertIn('val callback = remember(dispatcher)', handler)
        self.assertIn('val currentState by rememberUpdatedState(state)', handler)
        self.assertIn('val currentBack by rememberUpdatedState(onBack)', handler)
        registration = handler.split('DisposableEffect(dispatcher, lifecycleOwner, callback)', 1)[1]
        self.assertIn('dispatcher.addCallback(lifecycleOwner, callback)', registration)
        self.assertIn('lifecycleOwner.lifecycle.addObserver(observer)', registration)
        disposal = registration.split('onDispose {', 1)[1]
        for required in ('lifecycleOwner.lifecycle.removeObserver(observer)',
                         'callback.handleOnBackCancelled()', 'callback.remove()'):
            self.assertIn(required, disposal)
        self.assertLess(disposal.index('callback.handleOnBackCancelled()'), disposal.index('callback.remove()'))
        self.assertIn('DisposableEffect(state, callback)', handler)
        self.assertIn('onDispose { session.invalidate() }', handler)
        self.assertIn('if (!callback.isEnabled) session.invalidate()', handler)
        self.assertIn('val rejectCompletion = started || rejected', self.host)
        self.assertIn('rejected = rejectCompletion', self.host)
        self.assertNotIn('PredictiveBackHandler(', handler)

    def test_route_preferences_and_lifecycle_revoke_the_old_gesture_not_page_state(self):
        self.assertIn('remember(visualRouteKey, swipeDismissEnabled, predictiveBackEnabled, resumed, layers, visualBackTargetKey)', self.host)
        lifecycle_effect = self.host.split('DisposableEffect(state, lifecycle)', 1)[1].split('    SideEffect {', 1)[0]
        self.assertIn('state.reset(immediate = true)', lifecycle_effect)
        self.assertIn('lifecycle.addObserver(observer)', lifecycle_effect)
        disposal = lifecycle_effect.split('onDispose {', 1)[1]
        for required in ('lifecycle.removeObserver(observer)', 'state.alive = false', 'state.reset()'):
            self.assertIn(required, disposal)
        self.assertLess(disposal.index('state.alive = false'), disposal.index('state.reset()'))
        self.assertIn('if (owner != null && this.owner !== owner) return', self.host)
        self.assertNotIn('animateFloatAsState', self.host)
        self.assertIn('private var dragProgress by ReplayFrameProbe.tag(ReplayFrameProbe.Source.MOTION, mutableFloatStateOf(0f))', self.host)
        self.assertIn('var gestureVisualActive by ReplayFrameProbe.tag(ReplayFrameProbe.Source.GESTURE, mutableStateOf(false))', self.host)
        self.assertIn('val value = state.visualProgress', self.host)
        self.assertIn('settle.animateTo(0f, spring', self.host)
        self.assertNotIn('key(predictiveBackEnabled)', self.host)

    def test_navigation_boundary_copies_current_descendants_not_the_warm_bitmap(self):
        layers = (APP / 'ui/navigation/PageBackPreviewLayers.kt').read_text()
        boundary = layers.split('    private fun freezeForNavigation(', 1)[1].split('    private fun capture(', 1)[0]
        for value in ('if (frame.navigationFrozen) return', 'frame.navigationFrozen = true',
                      'frame.captures.toList().forEach { it.cancel() }', 'frame.frozen = true',
                      'frame.image = inherited', 'frame.ready = null', 'frame.readyGeneration = -1L',
                      'capture(frame, captureBackPerformanceToken())'):
            self.assertIn(value, boundary)
        self.assertNotIn('frame.ready?.takeIf', boundary)
        self.assertNotIn('delay(', boundary)
        self.assertIn('if (returning) freeze(it) else freezeForNavigation(it)', layers)
        self.assertIn('frame.frozen && frame.generation == generation', layers)
        self.assertIn('frame.image = image', layers)
        self.assertIn('frame.captures.any { !it.isCompleted && !it.isCancelled }) return', layers)
        self.assertIn('if (frame.frozen) drawContent()', self.host)
        self.assertIn('if (captureFromContent || frame.frozen) drawContent()', self.host)
        tests = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/navigation/PageBackStackActivityTest.kt').read_text()
        for method in ('testNavigationCopiesFinalDescendantPositionEvenWithoutAnotherOuterRecording',
                       'testNavigationFinalCopyNeverQueuesBehindWarmCopyAndRespectsPauseEpoch',
                       'testNestedLayerMovementThenImmediateEntryKeepsTargetAndLiveVerticalPosition'):
            self.assertIn('fun ' + method + '()', tests)
        self.assertIn('recorded, parent.generation', tests)
        self.assertIn('explicit baseline bitmap is still at A', tests)
        self.assertIn('commit must not change the vertical band', tests)

    def test_drag_motion_stays_in_layer_properties_and_cancel_keeps_a_settle_spring(self):
        self.assertNotIn('animateFloatAsState', self.host)
        self.assertIn('visualProgress = nextProgress', self.host)
        self.assertNotIn('var progress by mutableFloatStateOf', self.host)
        move = self.host.split('fun update(owner: Any, value: Float', 1)[1].split('fun reset(owner:', 1)[0]
        self.assertIn('val newOwner = this.owner !== owner', move)
        self.assertIn('progress = nextProgress', move)
        self.assertIn('if (newOwner) {', move)
        self.assertLess(move.rindex('if (newOwner) {'), move.index('settleJob?.cancel()'))
        self.assertIn('val value = state.visualProgress', self.host)
        self.assertIn('alpha = 0.5f * (1f - state.visualProgress)', self.host)
        self.assertIn('state.gestureVisualActive', self.host)
        self.assertIn('settle.animateTo(0f, spring', self.host)
        self.assertIn('if (settleJob === kotlinx.coroutines.currentCoroutineContext()[Job])', self.host)
        self.assertIn('if (immediate || !alive || start <= 0f || !previewAllowed)', self.host)
        self.assertIn('state.reset(immediate = true)', self.host)
        self.assertIn('if (event == Lifecycle.Event.ON_PAUSE) session.invalidate()', self.host)
        regressions = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/navigation/PageBackGesturesActivityTest.kt').read_text()
        for method in ('testPauseClearsCancelSpringBeforeAnyPausedComposition',
                       'testRealPauseClearsUnfinishedCancelSpringSynchronously',
                       'testPredictiveCompletionAfterUncomposedPauseIsRejected'):
            self.assertIn('fun ' + method + '()', regressions)

    def test_ordinary_system_back_prepares_pixels_and_bridges_nested_publication(self):
        commit = self.host.split('    fun commitBack(', 1)[1].split('    private class SwipeCommit', 1)[0]
        self.assertIn('visual == null && progress == 0f && !predictive && previewAllowed', commit)
        self.assertLess(commit.index('ordinaryReturn?.let { it(back); return }'), commit.index('committing = true'))
        self.assertIn('state.ordinaryReturn = toolbarBack', self.host)
        self.assertIn('val pendingReturn = layers.pendingReturnImage(frame)', self.host)
        self.assertIn('pendingReturn != null -> pendingReturn', self.host)
        self.assertIn('!toolbarDispatching', commit)
        self.assertIn('(toolbarPending && !toolbarDispatching)', commit)
        self.assertIn('try { back() } finally { state.toolbarDispatching = false }', self.host)
        reset = self.host.split('    fun reset(', 1)[1].split('private class PageBackCallbackSession', 1)[0]
        self.assertIn('predictive = false', reset)
        layers = (APP / 'ui/navigation/PageBackPreviewLayers.kt').read_text()
        bridge = layers.split('    fun pendingReturnImage(', 1)[1].split('    suspend fun awaitToolbarReturn', 1)[0]
        for guard in ('active && !closed', 'pending?.frame === frame', 'frames[currentKey] === frame', 'frame.canDrawPreview'):
            self.assertIn(guard, bridge)
        source = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/navigation/PageBackStackActivityTest.kt').read_text()
        for method in ('testOrdinarySystemReturnWaitsForFinalChildCopy',
                       'testOrdinaryNestedSystemReturnKeepsEveryHandoffFrame',
                       'testOrdinarySystemFailedCopyNeverReintroducesDeparture'):
            self.assertIn('fun ' + method + '()', source)
        self.assertIn('every handoff frame keeps the departing child visible', source)
        self.assertIn('0, unshieldedParentDraws', source)

    def test_toolbar_final_copy_excludes_predictive_and_preexisting_pointer_claims(self):
        started = self.host.split('override fun handleOnBackStarted', 1)[1].split('override fun handleOnBackProgressed', 1)[0]
        progressed = self.host.split('override fun handleOnBackProgressed', 1)[1].split('override fun handleOnBackCancelled', 1)[0]
        self.assertIn('activeState.toolbarPending', started)
        self.assertIn('activeState.toolbarPending', progressed)
        self.assertIn('if (!alive || toolbarPending || transitionBlocked || committing || dispatching) return', self.host)
        self.assertIn('!state.alive || state.toolbarPending || state.predictiveGeneration', self.host)
        source = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/navigation/PageBackStackActivityTest.kt').read_text()
        for method in ('testToolbarFinalCopyRejectsSwipeThatWasDownBeforeToolbar',
                       'testToolbarFinalCopyRejectsPredictiveStartAndProgress'):
            self.assertIn('fun ' + method + '()', source)
        self.assertIn('if (contention == 1) toolbar.performSemanticsAction(SemanticsActions.OnClick)', source)

    def test_swipe_is_full_page_and_lets_children_arbitrate_before_claiming(self):
        for guard in ('canNavigateBack && swipeDismissEnabled && resumed && !imeVisible',
                      'if (state.active || entering || state.committing || state.dispatching || state.toolbarPending) return@awaitEachGesture', 'event.changes.size != 1',
                      'if (change.id != down.id) break', 'if (consumedMovement) break',
                      'change.position == change.previousPosition',
                      'viewConfiguration.longPressTimeoutMillis',
                      'dy > viewConfiguration.touchSlop', 'dx <= dy * 1.5f',
                      'if (claimed || interruptingReturn) PointerEventPass.Initial else PointerEventPass.Final', 'LayoutDirection.Ltr'):
            self.assertIn(guard, self.host)
        for obsolete in ('edgeWidth', 'fromEdge', 'down.isConsumed',
                         'change.id != down.id || change.isConsumed'):
            self.assertNotIn(obsolete, self.host)
        self.assertNotIn('systemGestureExclusion', self.host)

    def test_horizontal_intent_is_not_cancelled_by_minor_vertical_jitter(self):
        self.assertIn('dy > viewConfiguration.touchSlop && dx <= dy * 1.5f', self.host)
        self.assertNotIn('if (dy > viewConfiguration.touchSlop || dx < -viewConfiguration.touchSlop)', self.host)
        regressions = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/navigation/PageBackGesturesActivityTest.kt').read_text()
        self.assertIn('fun testHorizontalDominantFirstMoveSurvivesVerticalJitterAcrossTouchSlop()', regressions)
        self.assertIn('start + Offset(slop * 8f, verticalDrift)', regressions)
        self.assertIn('for (predictionEnabled in listOf(false, true))', regressions)
        self.assertIn('for (verticalDirection in listOf(-1f, 1f))', regressions)

    def test_predictive_platform_opt_in_is_explicit_and_scoped_to_main_activity(self):
        manifest = ET.parse(ROOT / 'app/src/main/AndroidManifest.xml').getroot()
        android = '{http://schemas.android.com/apk/res/android}'
        application = manifest.find('application')
        main = next(e for e in application.findall('activity') if e.get(android + 'name') == '.MainActivity')
        self.assertEqual('true', main.get(android + 'enableOnBackInvokedCallback'))
        self.assertIsNone(application.get(android + 'enableOnBackInvokedCallback'))
        self.assertNotIn('HiddenApiBypass', self.host)

    def test_android_regressions_cover_real_clickable_rows_and_competing_controls(self):
        test = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/navigation/PageBackGesturesActivityTest.kt').read_text()
        for method in ('testMiddleOfPageSwipeNavigatesWithPredictionDisabled',
                       'testClickableSettingRowYieldsItsPressToPageSwipeWithoutFiringClick',
                       'testVerticalSettingListScrollStaysWithTheList',
                       'testSliderMovementStaysWithTheControl',
                       'testLongPressTextSelectionDoesNotBecomePageBack',
                       'testDisablingSwipeCancelsAnInFlightDrag',
                       'testPointerCancellationBeyondThresholdDoesNotNavigate',
                       'testHorizontalChildHasFirstRefusalOverPageBack',
                       'testPredictiveProgressCancellationCommitAndLowApiFallback',
                       'testPreviousPagePreviewCancelAndCommittedDeparture',
                       'testLocalPreviewSuppressionUnregistersWhenNestedHandlerLeaves',
                       'testHorizontalSwipeCommitsTheRecordedDepartureWithPredictionDisabled',
                       'testHorizontalSwipeWithPredictionEnabledKeepsItsCommitUntilDispatch'):
            self.assertIn('fun ' + method + '(', test)
        for control in ('LazyColumn(', '.clickable { rowClicks++ }', 'material.Slider(', 'BasicTextField('):
            self.assertIn(control, test)

    def test_each_swipe_samples_current_width_and_only_dispatches_on_committed_up(self):
        gesture = self.host.index('awaitEachGesture {')
        width = self.host.index('val gestureWidth = size.width', gesture)
        down = self.host.index('val down = awaitFirstDown', gesture)
        self.assertLess(down, width)
        self.assertIn('gestureWidth * 0.5f + viewConfiguration.touchSlop', self.host)
        self.assertIn('screensPerSecond >= 1f -> true', self.host)
        self.assertIn('screensPerSecond <= -1f -> false', self.host)
        self.assertIn('VelocityTracker().also { it.addPointerInputChange(down) }', self.host)
        self.assertIn('velocity.addPointerInputChange(change)', self.host)
        self.assertNotIn('velocity.addPosition(change.uptimeMillis, change.position)', self.host)
        self.assertIn('if (commit && state.alive) state.dispatchBack(screensPerSecond) { currentBack() }', self.host)
        self.assertIn('state.dispatchBack(screensPerSecond) { currentBack() }', self.host)
        handoff = self.host.split('fun dispatchBack(velocity: Float = 0f, back:', 1)[1].split('private var owner:', 1)[0]
        self.assertIn('try { synchronousTrace("daiyu.back.custom-up-dispatch") { back() } }', handoff)
        self.assertIn('finally { swipeCommit = null; dispatching = false }', handoff)
        self.assertNotIn('withFrameNanos', handoff)
        self.assertIn('if (claimed && change.changedToUp()) {\n                                    state.releaseDiagnostic()\n                                    change.consume()', self.host)
        self.assertNotIn('retainedPage =', self.host)

    def test_content_key_only_controls_the_live_composition(self):
        self.assertIn('contentKey: Any = routeKey,', self.host)
        self.assertIn('key(contentKey) {', self.host)
        self.assertNotIn('key(routeKey) {', self.host)
        self.assertIn('layers.transition(visualRouteKey, visualBackTargetKey, animateEnter = animateBackEnabled && resumed, size = viewport, contentKey = contentKey)', self.host)
        self.assertIn('layers.frame(visualRouteKey, sourceKey = if (visualRouteKey == routeKey) contentKey else visualRouteKey, contentKey = contentKey)', self.host)
        self.assertIn('remember(visualRouteKey, swipeDismissEnabled, predictiveBackEnabled, resumed, layers, visualBackTargetKey)', self.host)
        self.assertIn('routeKey = if (retainedPage == "chat" && sidebarVisible) "chat-sidebar" else retainedPage,', self.main)
        self.assertIn('contentKey = when (retainedPage) {', self.main)
        self.assertIn('"assistant-edit" -> assistantEditReturnPage', self.main)
        self.assertIn('"context-management" -> "chat"', self.main)
        regressions = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/navigation/PageBackGesturesActivityTest.kt').read_text()
        for method in ('testExplicitContentKeyKeepsLiveCompositionUntilContentActuallyChanges',
                       'testDefaultContentKeyStillFollowsRouteKey'):
            self.assertIn('fun ' + method + '()', regressions)

    def test_chat_preview_records_drawer_content_not_its_overlay_before_open_settles(self):
        self.assertIn('captureFromContent = retainedPage == "chat" && !sidebarVisible', self.main)
        self.assertIn('captureFromContent: Boolean = false', self.host)
        self.assertIn('LocalPageBackPreviewFrame provides frame.takeIf { captureFromContent }', self.host)
        self.assertIn('if (captureFromContent || frame.frozen) drawContent()', self.host)
        source = self.host.split('internal fun Modifier.pageBackPreviewSource()', 1)[1].split('internal val LocalPageBackGesture', 1)[0]
        self.assertIn('LocalPageBackPreviewFrame.current ?: return this', source)
        self.assertIn('frame.layer.record { this@drawWithContent.drawContent() }', source)
        self.assertIn('drawLayer(frame.layer)', source)
        drawer = (APP / 'ui/components/ConversationSidePaneScaffold.kt').read_text()
        self.assertIn('import app.daiyu.android.ui.navigation.pageBackPreviewSource', drawer)
        self.assertIn('.captureForTopBar(backdrop).pageBackPreviewSource()) { content() }', drawer)
        test = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/navigation/PageBackStackActivityTest.kt').read_text()
        self.assertIn('fun testDrawerOverlayPaintedBeforeRouteChangeNeverPollutesChatBackPreview()', test)
        self.assertLess(test.index('mainThread { drawerPainted = true }'), test.index('changeScreen("chat-sidebar")', test.index('fun testDrawerOverlayPaintedBeforeRouteChange')))

    def test_previous_page_is_readonly_recorded_content_not_a_second_composition(self):
        layers = (APP / 'ui/navigation/PageBackPreviewLayers.kt').read_text()
        self.assertNotIn('placeWithLayer', self.host)
        self.assertIn('frame.layer.record { this@drawWithContent.drawContent() }', self.host)
        self.assertIn('drawPreview(target)', self.host)
        self.assertIn('drawPreview(departure.frame, NavigationPhase.ENTRY_PREVIEW_DRAW)', self.host)
        self.assertIn('if (drawPreview(departure.frame, NavigationPhase.RETURN_PREVIEW_DRAW)) departure.recordReturnDraw()', self.host)
        self.assertIn('if (target != null && state.previewAllowed) state.visualProgress else 0f', self.host)
        self.assertIn('it.size == size', layers)
        self.assertIn('it.canDrawPreview', layers)
        self.assertIn('frame.layer.toImageBitmap()', layers)
        self.assertIn('scope.launch(start = CoroutineStart.UNDISPATCHED)', layers)
        enter = layers.split('    fun enter(key: Any, contentKey: Any = key, nextBackTarget: Any? = null): Departure? {', 1)[1].split('    fun transition(', 1)[0]
        self.assertIn('if (currentKey != key) frames[currentKey]?.let {', enter)
        self.assertIn('JankDiagnostics.section("daiyu.back-preview=route-change")', enter)
        self.assertIn('if (returning) freeze(it) else freezeForNavigation(it)', enter)
        self.assertLess(enter.index('freeze(it)'), enter.index('currentKey = key'))
        self.assertIn('if (frame.releaseRequested && frame.captures.isEmpty() && frame.hasRecordingLayer) context.releaseGraphicsLayer(frame.layer)', layers)
        self.assertIn('val previous = frames.remove(key)', layers)
        self.assertIn('previous?.let { release(it) }', layers)
        self.assertNotIn('drawLayer(target.layer)', self.host)
        self.assertNotIn('drawLayer(departure.frame.layer)', self.host)
        self.assertIn('frames.size > 8', layers)
        self.assertIn('context.releaseGraphicsLayer(frame.layer)', layers)
        self.assertIn('onDispose { layers.close() }', self.host)
        self.assertEqual(1, self.host.count('{ content() }'))
        surface = self.host.split('key(if (retainedRootContent == null) contentKey else RetainedRootSurface) {', 1)[1].split('testTag("page-back-departure-scrim")', 1)[0]
        self.assertIn('testTag("page-back-surface")', surface)
        self.assertIn('frame.recorded(IntSize(size.width.toInt(), size.height.toInt()))', surface)
        self.assertIn('frame.layer.record { this@drawWithContent.drawContent() }', surface)
        self.assertIn('drawLayer(frame.layer)', surface)
        self.assertIn('key(retainedRootIdentityKey, retainedRootScopeKey)', surface)
        self.assertIn('retainedRootIdentityKey: Any? = previewScopeKey', self.host)
        self.assertNotIn('key(layers, previewScopeKey, retainedRootScopeKey)', surface)
        self.assertIn('if (retainedRootContent != null && retainedRootVisible) null else departure.targetImage', surface)
        self.assertIn('held != null -> drawImage(held)', surface)
        self.assertLess(surface.index('held != null -> drawImage(held)'),
                        surface.index('pendingLayer != null -> drawLayer(pendingLayer)'))
        self.assertIn('drawContent()', surface)
        self.assertEqual(1, surface.count('{ content() }'))
        self.assertNotIn('drawPreview(target)', surface)
        for tag in ('page-back-target', 'page-back-departure'):
            self.assertIn('testTag("' + tag + '")', self.host)

    def test_prepared_pixels_and_single_retained_root_have_explicit_guards(self):
        layers = (APP / 'ui/navigation/PageBackPreviewLayers.kt').read_text()
        retained = (APP / 'ui/navigation/PageRetainedContent.kt').read_text()
        self.assertNotIn('retainedDisplayList', layers + self.host)
        preview = self.host.split('private fun DrawScope.drawPreview(', 1)[1].split('\n}', 1)[0]
        self.assertNotIn('drawLayer(', preview)
        self.assertEqual(2, preview.count('drawImage('))
        # A missing frozen bitmap must neither report a draw nor enter the replay timing hook.
        self.assertIn(
            'val image = frame.image ?: return false\n'
            '    if (phase == null) drawImage(image)\n'
            '    else NavigationFrameWork.timed(phase) { drawImage(image) }\n'
            '    return true',
            preview,
        )
        for guard in ('frame.readyGeneration = generation', 'frame.size == size',
                      'previewEpoch == epoch', 'frames[frame.key] === frame',
                      '!frame.releaseRequested', 'frame.captureEpoch == captureEpoch',
                      'withContext(NonCancellable) { snapshot(frame) }',
                      'frame.captures.toList().forEach { it.cancel() }'):
            self.assertIn(guard, layers)
        self.assertEqual(2, self.host.count('frame.recorded(IntSize(size.width.toInt(), size.height.toInt()))'))
        self.assertIn('layers.setActive(resumed)', self.host)
        self.assertIn('var ready: ImageBitmap? = null', layers)
        self.assertIn('previewEpoch == epoch', layers)
        self.assertIn('frame.frozen && frame.generation == generation', layers)
        self.assertNotIn('if (frame.frozen) frame.image = image', layers)
        freeze = layers.split('private fun freeze(frame: Frame)', 1)[1].split('private fun freezeForNavigation(', 1)[0]
        self.assertIn('freezeForNavigation(frame)', freeze)
        self.assertNotIn('frame.ready?.takeIf', freeze)
        self.assertIn('frame.key != currentKey && frame.navigationFrozen', layers)
        self.assertIn('frame.captures.any { !it.isCompleted && !it.isCancelled }', layers)
        self.assertIn('retainedRootKey = "chat"', self.main)
        self.assertEqual(1, self.main.count('chatPageState.SaveableStateProvider('))
        self.assertIn('backHandlerEnabled = routeActive', self.main)
        self.assertIn('Lifecycle.State.CREATED', retained)
        self.assertIn('if (!visible) {', retained)
        self.assertIn('layout(maxOf(constraints.minWidth, page.width), maxOf(constraints.minHeight, page.height))', retained)
        self.assertIn('page.placeRelative(0, 0)', retained)
        self.assertIn('layout(width, height) { ReplayFrameProbe.timed(ReplayFrameProbe.Area.PAGE_PLACE) '
                      '{ pages.forEach { it.placeRelative(0, 0) } } }', ' '.join(retained.split()))
        self.assertIn('SideEffect { if (visible) visited = true }', retained)
        self.assertIn('if (!visible && !visited) return', retained)
        self.assertNotIn('!resumed', retained)
        self.assertIn('PageRetainedContent(retainedRootVisible, rootActive, inputOwned = retainedRootActive)', self.host)
        test = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/navigation/PageRetainedContentActivityTest.kt').read_text()
        for method in ('testHiddenRootRetainsItsStoppedInstanceAcrossPauseAndResume',
                       'testRealChatHiddenPauseResumeReturnsWithoutRemountOrContentShift',
                       'testRealChatHiddenHomeResumeReturnsWithoutRemountOrContentShift'):
            self.assertIn('fun ' + method + '()', test)
        self.assertIn('returnFrames.forEachIndexed', test)
        self.assertIn('answer!!.positionInRoot() - root!!.positionInRoot()', test)
        self.assertIn('originalSize, frame.size', test)
        self.assertIn('Modifier.clearAndSetSemantics {}', retained)
        self.assertNotIn('delay(', retained)

    def test_dynamic_navigation_locals_track_only_their_readers(self):
        retained = (APP / 'ui/navigation/PageRetainedContent.kt').read_text()
        stack = (APP / 'ui/navigation/PageBackStack.kt').read_text()
        for name, source in (('LocalPageContentActive', retained),
                             ('LocalPageBackGesture', self.host),
                             ('LocalPageBackStackPath', stack),
                             ('LocalPageBackPreviewFrame', self.host)):
            declaration = next(line for line in source.splitlines() if f'val {name} =' in line)
            self.assertIn('compositionLocalOf', declaration)
            self.assertNotIn('staticCompositionLocalOf', declaration)
        self.assertIn('compositionLocalOf { true }', retained)
        self.assertIn('compositionLocalOf<PageBackGestureState?> { null }', self.host)
        self.assertIn('compositionLocalOf<PageBackStackPath?> { null }', stack)
        self.assertIn('compositionLocalOf<PageBackPreviewLayers.Frame?> { null }', self.host)
        test = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/navigation/PageRetainedContentActivityTest.kt').read_text()
        self.assertIn('fun testDynamicNavigationLocalsOnlyRecomposeTheirSeparateConsumerScopes()', test)
        for probe in ('ActiveLocalProbe', 'GestureLocalProbe', 'StackLocalProbe',
                      'PreviewLocalProbe', 'UnreadLocalProbe'):
            self.assertIn(f'private fun {probe}()', test)
        self.assertIn('before[scope], localCompositions[scope]', test)
        self.assertIn('localCompositions[scope] > before[scope]', test)

    def test_release_sync_traces_have_fixed_names_and_do_not_wrap_suspension(self):
        helper = (APP / 'diagnostics/SynchronousTrace.kt').read_text()
        self.assertIn('Trace.beginSection(name)', helper)
        self.assertIn('return try { block() } finally {', helper)
        self.assertIn('if (tracing) try { Trace.endSection() } catch (_: Throwable)', helper)
        self.assertIn('BackPerformance.recorder.complete(sample)', helper)
        self.assertNotIn('BuildConfig', helper)
        self.assertNotIn('JANK_DIAGNOSTICS', helper)
        self.assertNotIn('Log.', helper)
        layers = (APP / 'ui/navigation/PageBackPreviewLayers.kt').read_text()
        retained = (APP / 'ui/navigation/PageRetainedContent.kt').read_text()
        chat = (APP / 'ui/screens/chat/conversation/ChatMessageList.kt').read_text()
        for name in ('custom-up-dispatch', 'callback-commit', 'business-handler', 'reset'):
            self.assertIn(f'synchronousTrace("daiyu.back.{name}")', self.host)
        prepare = layers.split('    fun prepare(', 1)[1].split('    fun abandon(', 1)[0]
        self.assertIn('synchronousTrace("daiyu.back.prepare")', prepare)
        self.assertIn('freeze(frame)', prepare)
        self.assertNotIn('launch', prepare)
        self.assertNotIn('withFrameNanos', prepare)
        freeze = layers.split('private fun freeze(frame: Frame)', 1)[1].split('private fun freezeForNavigation(', 1)[0]
        self.assertIn('if (frame.frozen) return', freeze)
        for name in ('lifecycle-set', 'lifecycle-close'):
            self.assertIn(f'synchronousTrace("daiyu.retained.{name}")', retained)
        self.assertIn('synchronousTrace("daiyu.chat.retained-compose-entry") {}', self.host)
        for name in ('layers.transition', 'layers.frame', 'layers.find'):
            self.assertIn(f'synchronousTrace("daiyu.back.{name}")', layers)
        self.assertNotIn('try { retainedRootContent(active)', self.host)
        correction = (APP / 'ui/screens/chat/conversation/ChatFollowCorrection.kt').read_text()
        self.assertIn('synchronousTrace("daiyu.chat.position-seed")', chat)
        self.assertIn('synchronousTrace("daiyu.chat.restore-clearance")', correction)
        self.assertIn('latestCorrection.correctFollowClearance()', chat)
        self.assertIn('scrollIntent.bindLifecycle(lifecycle, activePage)', chat)
        intent = (APP / 'ui/screens/chat/conversation/ChatScrollIntent.kt').read_text()
        binding = intent.split('fun ChatScrollIntent.bindLifecycle(', 1)[1]
        observer = binding.split('val observer = LifecycleEventObserver', 1)[1].split('lifecycle.addObserver(observer)', 1)[0]
        trace = 'synchronousTrace("daiyu.chat.restore-lifecycle")'
        self.assertNotIn(trace, chat)
        self.assertEqual(intent.count(trace), 1)
        self.assertIn(trace + ' { when (event) {', ' '.join(observer.split()))
        for forbidden in ('launch', 'withFrameNanos', 'scrollToItem', 'scrollBy('):
            self.assertNotIn(forbidden, observer)
        clearance = correction.split('    fun correctFollowClearance()', 1)[1].split('\n    }\n', 1)[0]
        self.assertNotIn('withFrameNanos', clearance)
        self.assertNotIn('scrollToItem', clearance)
        self.assertIn('remeasurement.forceRemeasure()', clearance)

    def test_release_compose_names_use_existing_android_trace(self):
        source = (APP / 'diagnostics/ComposeSystemTrace.kt').read_text()
        application = (APP / 'ChatController.kt').read_text()
        for expected in (
            'Composer.setTracer(SystemTracer)',
            'private object SystemTracer : CompositionTracer',
            'Build.VERSION.SDK_INT >= 29 && Trace.isEnabled()',
            'Trace.beginSection(info.takeLast(BackPerformanceRecorder.MAX_COMPOSE_NAME))',
            'if (back.hasCompositionBudget()) samples.start(back.compositionToken(), info)',
            'if (back.hasCompositionBudget()) samples.end(back.compositionToken())',
            'if (popup.hasCompositionBudget()) popupSamples.start(popup.compositionToken(), info)',
            'if (popup.hasCompositionBudget()) popupSamples.end(popup.compositionToken())',
            'Trace.endSection()',
        ):
            self.assertIn(expected, source)
        progress = source.split('override fun isTraceInProgress()', 1)[1].split('override fun traceEventStart', 1)[0]
        self.assertIn(
            'events.get()?.pending==true||systemEnabled()||'
            '(onMainThread()&&(ReplayFrameProbe.sink!=null||back.hasCompositionBudget()&&samples.enabled(back.compositionToken())||'
            'popup.hasCompositionBudget()&&popupSamples.enabled(popup.compositionToken())))',
            ''.join(progress.split()),
        )
        self.assertIn('ComposeSystemTrace.install()', application)
        self.assertNotIn('JANK_DIAGNOSTICS', source + application.split('class ChatApplication', 1)[1].split('class ChatController', 1)[0])
        self.assertNotIn('runtime-tracing', source)
        self.assertNotIn('Build.VERSION.SDK_INT < 29', source)
        collector = (APP / 'diagnostics/BackCompositionSamples.kt').read_text()
        self.assertIn('MAX_CALLS = 4096', collector)
        self.assertIn('MAX_DEPTH = 128', collector)
        self.assertIn('stopped = true', collector)
        self.assertNotIn('Trace.', collector)
        recorder = (APP / 'diagnostics/BackPerformanceRecorder.kt').read_text()
        self.assertIn('info.takeLast(MAX_COMPOSE_NAME)', recorder)

    def test_production_has_no_live_page_warm_snapshot_scheduler(self):
        layers = (APP / 'ui/navigation/PageBackPreviewLayers.kt').read_text()
        for removed in ('warmup', 'private fun schedule(', 'setMotionActive', 'withFrameNanos', 'delay('):
            self.assertNotIn(removed, layers)
        self.assertNotIn('layers.setMotionActive(', self.host)
        recorded = layers.split('fun recorded(size: IntSize)', 1)[1].split('internal class Departure', 1)[0]
        self.assertIn('generation++', recorded)
        self.assertNotIn('capture(', recorded)
        resume = layers.split('fun resume(frame: Frame)', 1)[1].split('private fun freeze(', 1)[0]
        self.assertNotIn('capture(', resume)
        capture = layers.split('private fun capture(frame: Frame, sourceToken:', 1)[1].split('fun frame(', 1)[0]
        self.assertIn('!frame.frozen || frame.generation == 0L', capture)
        self.assertIn('withContext(NonCancellable) { snapshot(frame) }', capture)
        self.assertIn('frame.frozen && frame.generation == generation', capture)
        self.assertIn('frame.captureEpoch == captureEpoch', capture)
        self.assertIn('frame.releaseRequested && frame.captures.isEmpty()', capture)

    def test_continuous_redraw_uses_throttled_same_size_last_good_pixels(self):
        layers = (APP / 'ui/navigation/PageBackPreviewLayers.kt').read_text()
        recorded = layers.split('fun recorded(size: IntSize)', 1)[1].split('internal class Departure', 1)[0]
        self.assertNotIn('capture(', recorded)
        capture = layers.split('private fun capture(frame: Frame, sourceToken:', 1)[1].split('fun frame(', 1)[0]
        self.assertIn('frame.frozen && frame.generation == generation', capture)
        self.assertIn('image.width == size.width && image.height == size.height', capture)
        test = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/navigation/PageBackStackActivityTest.kt').read_text()
        self.assertIn('fun testContinuousRedrawStillPreparesAndRefreshesPixels()', test)
        retained = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/navigation/PageRetainedContentActivityTest.kt').read_text()
        for method in ('testRealChatOrdinaryReturnDrawsLiveContentWithoutRemount',
                       'testRealChatSwipeReturnDrawsLiveContentWithoutRemount'):
            self.assertIn('fun ' + method + '()', retained)
        for content in ('ChatConversationLayers(', 'ChatMessageList(', 'ChatComposer(',
                        'liveDraws', 'originalMessage', 'page-back-departure'):
            self.assertIn(content, retained)

    def test_returning_visit_keeps_only_compatible_prepared_pixels_for_rapid_back(self):
        layers = (APP / 'ui/navigation/PageBackPreviewLayers.kt').read_text()
        replacement = layers.split('fun frame(key: Any', 1)[1].split('private fun release(', 1)[0]
        for guard in ('!previous.releaseRequested', 'previous.sourceKey == sourceKey',
                      'previous.contentKey == contentKey', 'previous.readySize == previous.size',
                      'it.width == previous.size.width && it.height == previous.size.height',
                      'frame.ready = image', 'context.createGraphicsLayer()', 'previous?.let { release(it) }'):
            self.assertIn(guard, replacement)
        self.assertLess(replacement.index('frame.ready = image'), replacement.index('release(it)'))
        self.assertNotIn('frame.generation =', replacement)
        self.assertNotIn('frame.readyGeneration =', replacement)
        capture = layers.split('private fun capture(frame: Frame, sourceToken:', 1)[1].split('fun frame(', 1)[0]
        self.assertIn('frame.generation == 0L', capture)
        test = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/navigation/PageBackStackActivityTest.kt').read_text()
        self.assertIn('fun testReturningVisitInheritsOnlyMatchingPreparedPixelsNotItsLayerOrGeneration()', test)
        retained = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/navigation/PageRetainedContentActivityTest.kt').read_text()
        for method in ('testRealChatRapidNestedSwipeReturnsKeepBothAnimations',
                       'testRealChatRapidNestedSwipeReturnsKeepBothAnimationsInRtl',
                       'testRealChatRapidTopLevelSwipeReturnsKeepBothAnimations'):
            self.assertIn('fun ' + method + '()', retained)
        for assertion in ('second down hits the running departure', 'second gesture immediately owns visible motion',
                          'second departure owns blue settings pixels, not yellow child'):
            self.assertIn(assertion, retained)

    def test_preview_matches_root_return_target_and_invalidates_sensitive_context(self):
        for wiring in ('backTargetKey = pageBackPreviewTarget()', 'previewScopeKey = selected?.id'):
            self.assertIn(wiring, self.main)
        target = self.main.split('private fun pageBackPreviewTarget(): String? = when (retainedPage) {', 1)[1]
        target = target.split('\n    }', 1)[0]
        for wiring in ('"terminal" -> terminalReturnPage', '"providers" -> providersReturnPage',
                       '"usage" -> usageReturnPage',
                       '"assistant-edit" -> if (assistantEditReturnPage == "chat" && assistantEditReturnToSidebar)',
                       '"chat-sidebar" else assistantEditReturnPage',
                       '"generation-settings" -> "settings"',
                       '"legacy-library" -> "backup"'):
            self.assertIn(wiring, target)
        self.assertIn('remember(graphics, themeKey, configuration, density, layoutDirection, previewScopeKey)', self.host)
        self.assertIn('Unit, density, layoutDirection, previewScopeKey)', self.host)
        self.assertNotIn('insetsKey', self.host)
        self.assertNotIn('WindowInsets.systemBars', self.host)
        self.assertIn('onSizeChanged { viewport = it }', self.host)
        layers = (APP / 'ui/navigation/PageBackPreviewLayers.kt').read_text()
        self.assertIn('it.size == size && it.canDrawPreview', layers)
        self.assertIn('initialVelocity = pageBackInitialVelocity(departure.progress, departure.velocity)', self.host)
        self.assertIn('if (stack.routeKey(routeKey) == visualRouteKey) {', self.host)

    def test_zero_progress_returns_follow_the_departing_visits_exact_predecessor(self):
        layers = (APP / 'ui/navigation/PageBackPreviewLayers.kt').read_text()
        for wiring in ('frame.backTargetKey = visualBackTargetKey',
                       'frame.returnDirection = state.returnDirection',
                       'frame.animateReturn = animateBackEnabled && resumed && state.previewAllowed'):
            self.assertIn(wiring, self.host)
        for wiring in ('val previous = frames[currentKey]?.takeIf { currentKey != key }',
                       'it.animateReturn && it.backTargetKey == key && it.size != IntSize.Zero',
                       'Departure(it, key, 0f, predictive = false, direction = it.returnDirection, targetImage = frames[key]?.image)'):
            self.assertIn(wiring, layers)
        enter = layers.split('fun enter(key: Any, contentKey: Any = key, nextBackTarget: Any? = null): Departure?', 1)[1].split('fun freezeCurrent(', 1)[0]
        self.assertLess(enter.index('departure?.takeIf'), enter.index('previous?.takeIf'))
        for forbidden in ('back()', 'dispatchBack', 'launch', 'predictiveBackEnabled', 'swipeDismissEnabled'):
            self.assertNotIn(forbidden, enter)

    def test_shared_toolbar_captures_the_current_child_before_business_pop(self):
        layers = (APP / 'ui/navigation/PageBackPreviewLayers.kt').read_text()
        button = (APP / 'ui/components/MiuixBackButton.kt').read_text()
        self.assertIn('LocalPageBackToolbarReturn.current', button)
        self.assertIn('pageReturn(onClick)', button)
        prepare = layers.split('    fun prepareToolbarReturn(', 1)[1].split('    fun ownsToolbarReturn(', 1)[0]
        self.assertLess(prepare.index('pending = it'), prepare.index('freeze(frame)'))
        self.assertNotIn('PageBackCompletionMotion', prepare)
        self.assertIn('departure.frame.capture?.join()', layers)
        self.assertIn('layers.ownsToolbarReturn(request)', self.host)
        self.assertIn('lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)', self.host)
        self.assertIn('state.toolbarReturnJob?.cancel()', self.host)
        test = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/navigation/PageBackStackActivityTest.kt').read_text()
        for name in ('testToolbarWaitsForFinalChildCopyAndCoalescesRepeatedTaps',
                     'testToolbarPauseDiscardsPrecommitAndNewTapCanReturn',
                     'testToolbarNestedPopKeepsFinalCopyUntilRegistryConsumesTicket',
                     'testToolbarVetoReleasesPrecommitPixels',
                     'testToolbarFailedFinalCopyReturnsOnceWithoutLatePreview'):
            self.assertIn(name, test)

    def test_button_returns_use_original_500ms_curve_and_keep_gesture_spring(self):
        self.assertIn('import top.yukonga.miuix.kmp.nav.runtime.NavProgrammaticEasing', self.host)
        self.assertIn('if (departure.progress == 0f) exit.animateTo(1f, tween(durationMillis = 500, easing = NavProgrammaticEasing))', self.host)
        self.assertIn('else exit.animateTo(1f, spring(dampingRatio = 1f, stiffness = 146f, visibilityThreshold = 0.0025f),', self.host)
        gradle = (ROOT / 'app/build.gradle.kts').read_text()
        self.assertIn('implementation("top.yukonga.miuix.kmp:miuix-nav-android:0.9.4-rc01")', gradle)

    def test_overlay_routes_and_failed_capture_do_not_animate_a_blank_parent(self):
        self.assertIn('animateBackEnabled = retainedPage != "assistant-edit" && retainedPage != "history-search"', self.main)
        self.assertIn('"conversation-search", "message-search" -> searchPage?.returnPage', self.main)
        self.assertIn('"history-search" -> null', self.main)
        self.assertIn('val showDeparture = resumed && !departureInterrupted && departure != null && departing && departure.frame.canDrawPreview && !departure.returnSkipped && !departure.forwardSkipped && state.previewAllowed', self.host)
        effect = self.host.split('LaunchedEffect(departure, departure?.forwardSkipped, resumed, pauseEpoch)', 1)[1].split('SideEffect { layers.trim', 1)[0]
        self.assertNotIn('.join()', effect)
        self.assertIn('departure.returnSkipped = true', self.host)
        self.assertIn('departure?.forward == false && departing && !showDeparture', self.host)
        self.assertNotIn('if (departure.frame.canDrawPreview', effect)
        self.assertIn('if (departure != null && showDeparture && !departure.forward)', self.host)
        layers = (APP / 'ui/navigation/PageBackPreviewLayers.kt').read_text()
        self.assertIn('it.target == key && it.frame === previous', layers)

    def test_button_return_motion_has_deferred_root_nested_system_rtl_and_suppression_regressions(self):
        test = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/navigation/PageBackStackActivityTest.kt').read_text()
        for method in ('testReturnButtonAnimatesWithBothGesturePreferencesDisabled',
                       'testOrdinarySystemBackAnimatesWithoutPredictiveProgress',
                       'testReturnButtonUsesRtlDirection',
                       'testNestedReturnButtonsAnimateOneLevelWithoutRemountingController',
                       'testPreviewSuppressionAlsoSuppressesOrdinaryReturnDeparture',
                       'testNonPageRouteDoesNotAnimateUnderlyingContent'):
            self.assertIn('fun ' + method + '(', test)
        self.assertIn('val parallax = initial.width * .25f * (1f - progress)', test)
        self.assertIn('progress > 0f && progress < 1f', test)
        self.assertIn('private fun awaitDepartureCapture()', test)
        self.assertIn('ui.onAllNodesWithTag("page-back-departure").fetchSemanticsNodes().isNotEmpty()', test)
        self.assertIn('ui.onNodeWithTag("page-return-button").performClick()', test)
        self.assertIn('assertEquals(0, disposed)', test)

    def test_local_visual_routes_keep_ancestors_and_cancel_never_adds_a_pop(self):
        stack = (APP / 'ui/navigation/PageBackStack.kt').read_text()
        for wiring in ('fun attached(', 'parentPath', 'freezeCurrent(path)',
                       'entry.child = active && routeKey != null', 'entry.path = path', 'entry.target = target'):
            self.assertIn(wiring, stack)
        self.assertIn('stack.ancestorKeys(routeKey, backTargetKey)', self.host)
        self.assertIn('predictiveGeneration', self.host)
        test = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/navigation/PageBackStackActivityTest.kt').read_text()
        for wiring in ('testBothPredictionEdgesRevealClosedChatAtOriginalQuarterHalfAndThreeQuarterProgress',
                       'testLocalTwoLevelStackFreezesRealPredecessorsWithoutRemountingController',
                       'testHorizontalIntermediateFramesUseOriginalDimmingAndCancelWithoutPop',
                       'progress in (fraction - .1f)..(fraction - .02f + .005f)',
                       'assertEquals(1, localPage)', 'assertEquals(1, backCount)'):
            self.assertIn(wiring, test)

    def test_provider_directory_primary_visit_keeps_its_own_return_chain(self):
        route = (APP / 'ui/screens/settings/ProviderManagementRoute.kt').read_text()
        self.assertIn('if (success && initialSlot == ProviderRegistry.PRIMARY && d.editor.slotId == ProviderRegistry.PRIMARY)', route)
        self.assertIn('if (initialSlot == ProviderRegistry.PRIMARY && d.editor.slotId == ProviderRegistry.PRIMARY)', route)
        self.assertIn('BackHandler(previewEnabled = selectedSlots == null && !dirty && !authentication && creating?.stSignup != true)', route)
        self.assertEqual(route.count('ProviderDirectoryPage('), 1)
        self.assertLess(route.index('creating?.stSignup == true -> null'), route.index('creating != null -> "create-provider"'))

    def test_provider_detail_reserves_visual_route_before_async_loading(self):
        route = (APP / 'ui/screens/settings/ProviderManagementRoute.kt').read_text()
        opening = route[route.index('    fun open(slot:'):route.index('    fun mutate(')]
        self.assertLess(opening.index('openingSlot = slot'), opening.index('scope.launch'))
        self.assertIn('(detail != null || openingSlot != null) && initialSlot != ProviderRegistry.PRIMARY', route)
        self.assertIn('"provider:${detail?.editor?.slotId ?: openingSlot}"', route)
        self.assertIn('openingSlot = null', route[route.index('fun closeDetail()'):route.index('    fun refresh()')])
        self.assertIn('onFailure = { openingSlot = null;', opening)
        visual = route[route.index('    PageBackStack(when {'):route.index('        BackHandler(previewEnabled')]
        self.assertLess(visual.index('creating != null'), visual.index('(detail != null || openingSlot != null)'))
        self.assertLess(visual.index('(detail != null || openingSlot != null)'), visual.index('else -> null'))
        self.assertNotIn('directory.gallery', visual)
        self.assertNotIn('authentication ->', visual)
        self.assertIn('directory.showTemplates = true; refresh(); return', route)
        test = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/navigation/PageBackStackActivityTest.kt').read_text()
        self.assertIn('testLoadingAndReadyDetailShareOneRouteAndPreserveDirectoryPredecessor', test)
        self.assertIn('localLoading = true; localPage = 1', test)

    def test_nested_preview_owners_unregister_and_commit_is_guarded(self):
        for guard in ('if (enabled && !previewEnabled) DisposableEffect(state)', 'state.blockPreview()',
                      'onDispose { state.unblockPreview() }', 'gesturePreviewReady && previewBlockers == 0',
                      'previewBlockers++; refreshPreview()', 'fun unblockPreview() { previewBlockers-- }',
                      'if (!alive || (toolbarPending && !toolbarDispatching) || (transitionBlocked && swipeCommit == null) || committing) return', 'committing = true',
                      'state.transitionBlocked = (activeDeparture && departure?.forward != true) ||',
                      '(state.previewAllowed && !state.active && state.gestureVisualActive)'):
            self.assertIn(guard, self.host)
        for file in ('VoiceSettingsPanel.kt', 'VoiceAccountPanel.kt', 'ui/SubAgentSettingsScreen.kt',
                     'ui/screens/settings/SettingsHomeScreen.kt',
                     'ui/screens/settings/McpSettingsScreen.kt', 'ui/screens/settings/ProviderManagementRoute.kt',
                     'ui/screens/settings/ProviderCatalogSettingsScreen.kt'):
            self.assertIn('PageBackStack(', (APP / file).read_text())
        self.assertIn('previewEnabled = !choosingSection', (APP / 'VoiceSettingsPanel.kt').read_text())
        self.assertIn('previewEnabled = !editing', (APP / 'ui/screens/settings/McpSettingsScreen.kt').read_text())
        self.assertIn('previewEnabled = false', (APP / 'ui/screens/settings/LinuxRootfsPanel.kt').read_text())

    def test_local_stack_freezes_before_replacing_content_and_validates_ancestors(self):
        stack = (APP / 'ui/navigation/PageBackStack.kt').read_text()
        self.assertLess(stack.index('checkNotNull(parent).registry.freezeCurrent(path)'), stack.index('    CompositionLocalProvider'))
        for token in ('attached(it) && it.path == entry.parentPath', 'registry?.entries?.remove(entry)',
                      'entry.child = active && routeKey != null', 'PageBackRouteKey(root, path)', 'ancestorKeys'):
            self.assertIn(token, stack)
        self.assertNotIn('key(routeKey)', stack)
        self.assertIn('stack.freezeCurrent = { path -> layers.freezeCurrent(if (path.isEmpty()) routeKey else PageBackRouteKey(routeKey, path)) }', self.host)

    def test_drag_preview_alpha_avoids_a_fullscreen_offscreen_buffer(self):
        start = self.host.index('if (target != null && state.previewAllowed && state.gestureVisualActive)')
        end = self.host.index('.testTag("page-back-scrim")', start)
        target_layer = self.host[start:end]
        self.assertIn('alpha = 1f - 0.1f * (1f - value)', target_layer)
        self.assertIn('compositingStrategy = CompositingStrategy.ModulateAlpha', target_layer)
        self.assertIn('drawPreview(target)', target_layer)
        self.assertNotIn('drawContent()', target_layer)

    def test_return_alpha_fast_path_only_for_a_single_bitmap(self):
        block = self.host.split('} else if (departure != null && showDeparture) {', 1)[1].split('} else translationX', 1)[0]
        self.assertIn('if (departure.targetImage != null && !(retainedRootContent != null && retainedRootVisible))\n                            compositingStrategy = CompositingStrategy.ModulateAlpha', block)
        self.assertIn('if (retainedRootContent != null && retainedRootVisible) null else departure.targetImage', self.host)

    def test_live_return_uses_uniform_host_tint_below_original_black_scrim(self):
        self.assertIn('background.alpha == 1f &&', self.host)
        self.assertIn('retainedRootContent != null && retainedRootVisible && !(target != null && state.gestureVisualActive)', self.host)
        self.assertIn('if (!tintLiveReturn) alpha = 1f - 0.1f * (1f - value)', self.host)
        tint = self.host.split('if (tintLiveReturn) Box(', 1)[1].split('testTag("page-back-departure-scrim")', 1)[0]
        self.assertLess(tint.index('alpha = 0.1f * (1f - exit.value)'), tint.index('alpha = 0.5f * (1f - exit.value)'))
        self.assertIn('}.background(background)', tint)

    def test_pixel_alignment_is_confined_to_opaque_retained_live_return(self):
        self.assertEqual(1, self.host.count('liveReturnPixels('))
        block = self.host.split('} else if (departure != null && showDeparture) {', 1)[1].split('if (!tintLiveReturn) alpha', 1)[0]
        self.assertIn('val offset = -departure.direction * size.width * 0.25f * (1f - value)', block)
        self.assertIn('translationX = if (tintLiveReturn) {', block)
        self.assertIn('val pixels = liveReturnPixels(offset)', block)
        self.assertIn('liveReturnProbe?.invoke(offset, pixels) ?: pixels', block)
        self.assertTrue(block.strip().endswith('} else offset'))
        self.assertIn('translationX = enterPreviewProbe?.invoke(offset) ?: offset', self.host)
        self.assertIn('translationX = -state.direction * size.width * 0.25f * (1f - value)', self.host)
        self.assertIn('translationX = kotlin.math.round(departure.direction * size.width * value)', self.host)

    def test_original_miuix_motion_is_full_width_with_parallax_and_independent_dimming(self):
        for token in ('kotlin.math.round(state.direction * size.width * visibleProgress)',
                      'size.width * 0.25f * (1f - value)', 'alpha = 1f - 0.1f * (1f - value)',
                      'alpha = 0.5f * (1f - state.visualProgress)', 'absoluteSquircleClip',
                      'POSITION_BOTTOM_LEFT', 'page-back-scrim', 'page-back-departure-scrim',
                      'state.predictiveGeneration != predictiveGeneration'):
            self.assertIn(token, self.host)
        for obsolete in ('0.12f', '0.06f', 'scaleX =', 'scaleY =', 'tween(180)'):
            self.assertNotIn(obsolete, self.host)

    def test_existing_persistent_keys_are_unchanged(self):
        store = (APP / 'data/model/AppearanceSettingsStore.kt').read_text(encoding='utf-8')
        for key in ('swipe_dismiss', 'predictive_back'):
            self.assertIn(f'getBoolean("{key}"', store)
            self.assertIn(f'putBoolean("{key}"', store)
        self.assertIn('.commit()', store)


    def test_release_motion_carries_velocity_without_restarting_from_zero(self):
        self.assertIn('state.dispatchBack(screensPerSecond) { currentBack() }', self.host)
        self.assertIn('SwipeCommit(progress, predictive, direction, velocity)', self.host)
        self.assertIn('value, predictive, direction, velocity, previewAllowed, back ->', self.host)
        self.assertIn('layers.prepare(frame, visualBackTargetKey, value, predictive, direction, velocity)', self.host)
        self.assertIn('Animatable(if (departure?.forward == false) departure.progress else 0f)', self.host)
        self.assertIn('val value = exit.value', self.host)
        self.assertNotIn('departure.progress + (1f - departure.progress) * exit.value', self.host)

    def test_only_natural_uncommitted_swipe_seeds_cancel_velocity(self):
        reset = self.host.split('    fun reset(', 1)[1].split('private class PageBackCallbackSession', 1)[0]
        self.assertIn('releaseVelocity: Float = 0f', reset)
        self.assertIn('initialVelocity = releaseVelocity.coerceAtLeast(0f)', reset)
        self.assertNotIn('pageBackInitialVelocity', reset)
        pointer = self.host.split('var cancelVelocity = 0f', 1)[1].split('state.reset(owner, releaseVelocity = cancelVelocity)', 1)[0]
        self.assertIn('if (claimed && change.changedToUp())', pointer)
        self.assertIn('if (!commit) cancelVelocity = screensPerSecond', pointer)
        self.assertIn('if (commit && state.alive) state.dispatchBack(screensPerSecond)', pointer)
        self.assertLess(pointer.index('if (claimed && change.changedToUp())'), pointer.index('if (!commit) cancelVelocity'))

    def test_release_cleanup_does_not_start_a_second_clock(self):
        self.assertIn('get() = releaseMotion?.animation?.value ?: dragProgress', self.host)
        reset = self.host.split('    fun reset(', 1)[1].split('private class PageBackCallbackSession', 1)[0]
        self.assertLess(reset.index('if (owner != null && releaseMotion != null'), reset.index('settle.animateTo(0f'))
        self.assertIn('request?.motion?.let { followRelease(it) }', self.host)
        self.assertIn('request.motion?.let { rollBackRelease(it) }', self.host)

    def test_completion_clock_is_owned_by_prepared_request_not_destination_effect(self):
        layers = (APP / 'ui/navigation/PageBackPreviewLayers.kt').read_text()
        motion = (APP / 'ui/navigation/PageBackMotion.kt').read_text()
        prepare = layers.split('fun prepare(', 1)[1].split('fun abandon(', 1)[0]
        self.assertIn('motion = PageBackCompletionMotion(scope, progress, velocity)', prepare)
        self.assertIn('val animation = Animatable(progress)', motion)
        self.assertIn('scope.launch(start = CoroutineStart.UNDISPATCHED)', motion)
        self.assertIn('initialVelocity = pageBackInitialVelocity(progress, velocity)', motion)
        self.assertIn('suspend fun awaitCompletion() = job.join()', motion)
        self.assertIn('departure?.motion?.animation ?: Animatable', self.host)
        effect = self.host.split('LaunchedEffect(departure, departure?.forwardSkipped, resumed, pauseEpoch)', 1)[1].split('SideEffect { layers.trim', 1)[0]
        self.assertIn('if (departure.motion != null)', effect)
        self.assertIn('departure.motion.awaitCompletion()', effect)
        self.assertIn('} else if (!departure.forwardSkipped)', effect)
        self.assertIn('onDispose { departure?.motion?.cancel() }', self.host)
        claim = self.host.split('val claimSwipe by rememberUpdatedState {', 1)[1].split('CompositionLocalProvider', 1)[0]
        self.assertIn('departure?.motion?.cancel()', claim)
        abandon = layers.split('fun abandon(', 1)[1].split('fun trim(', 1)[0]
        self.assertIn('if (pending === departure)', abandon)
        self.assertIn('departure.motion?.cancel()', abandon)
        self.assertIn('if (accepted == null) departure?.motion?.cancel()', layers)
        for operation in ('fun clearPreviews()', 'fun close()'):
            self.assertIn('pending?.motion?.cancel()', layers.split(operation, 1)[1])
        for forbidden in ('System.nanoTime', 'SystemClock', 'delay(', 'withFrameNanos'):
            self.assertNotIn(forbidden, motion)
        android = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/navigation/PageBackGesturesActivityTest.kt').read_text()
        for name in ('testReleaseVelocityContinuesIntoDepartureInRtl',
                     'testVetoedCommitDoesNotPublishCompletionAndNextSwipeCanReturn',
                     'testAsyncPopDoesNotAdoptAnAbandonedGestureClock'):
            self.assertIn('fun ' + name + '()', android)
        self.assertNotIn('the spring t=0 keeps the release position', android)
        self.assertIn('predictive completion advances on the first positive-time frame', android)
        regression = android.split('private fun assertReleaseClockContinuity(', 1)[1].split('fun testVetoedCommit', 1)[0]
        first = regression.split('release position stays continuous', 1)[1].split('val next =', 1)[0]
        self.assertEqual(1, first.count('advanceTimeByFrame()'))
        self.assertIn('delta > remaining * .08f', regression)
        self.assertIn('fun edge(bounds: androidx.compose.ui.geometry.Rect) = if (rtl) bounds.right else bounds.left', regression)
        for sample in ('edge(released)', 'edge(start)', 'edge(next)', 'edge(initial)'):
            self.assertIn(sample, regression)
        predictive = android.split('val release = ui.onNodeWithTag("page-back-surface")', 1)[1].split('predictive release position stays continuous', 1)[0]
        self.assertIn('mainThread { activity.onBackPressedDispatcher.onBackPressed() }', predictive)
        self.assertNotIn('advanceTimeByFrame()', predictive)
        jvm = (ROOT / 'app/src/test/kotlin/app/daiyu/android/ui/navigation/PageBackMotionTest.kt').read_text()
        self.assertIn('BroadcastFrameClock()', jvm)
        self.assertIn('commit registers a frame without destination composition', jvm)
        self.assertIn('first positive time must preserve momentum', jvm)
        self.assertIn('abandonedMotionCannotAdvanceOrAffectTheNextRequest', jvm)

    def test_pause_cancels_capture_but_keeps_covered_target_pixels(self):
        layers = (APP / 'ui/navigation/PageBackPreviewLayers.kt').read_text()
        pause = layers.split('fun setActive(value: Boolean)', 1)[1].split('private fun observeCaptures(', 1)[0]
        self.assertIn('if (active == value) return', pause)
        self.assertNotIn('clearPreviews()', pause)
        self.assertNotIn('previewEpoch++', pause)
        self.assertIn('if (frame.key == currentKey || !frame.navigationFrozen)', pause)
        self.assertIn('frame.captureEpoch++', pause)
        self.assertIn('frame.captureEpoch == captureEpoch', layers)
        self.assertIn('active || coveredFinalRead', layers)
        self.assertIn('frame.key != currentKey && frame.navigationFrozen', layers)
        clear = layers.split('fun clearPreviews()', 1)[1].split('fun close()', 1)[0]
        self.assertIn('previewEpoch++', clear)
        self.assertIn('frame.captures.toList().forEach { it.cancel() }', pause)
        reset = pause.split('frames[currentKey]?.let { frame ->', 1)[1]
        self.assertIn('frame.image = null', reset)
        self.assertIn('frame.ready = null', reset)
        self.assertNotIn('capture(', pause)
        self.assertNotIn('schedule(', pause)
        self.assertIn('if (event == Lifecycle.Event.ON_PAUSE) {', self.host)
        self.assertIn('layers.setActive(false)', self.host)
        self.assertIn('pauseEpoch++', self.host)
        self.assertIn('departurePauseEpoch != pauseEpoch', self.host)
        test = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/navigation/PageBackGesturesActivityTest.kt').read_text()
        for name in ('testCustomSwipeAfterPauseKeepsHistoricalTargetAndDeparture',
                     'testCustomSwipeAfterHomeKeepsHistoricalTargetAndDeparture',
                     'testPredictiveBackAfterHomeKeepsHistoricalTargetAndDeparture'):
            self.assertIn('fun ' + name + '(', test)
        self.assertIn('assertSame("HOME must not erase a covered target", image, target.image)', test)
        self.assertIn('assertTrue("resumed gesture moves before commit", release.left > initial.left)', test)

    def test_pending_historical_read_has_pause_and_destructive_invalidation_counterexamples(self):
        test = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/navigation/PageBackStackActivityTest.kt').read_text()
        case = test.split('fun testCoveredFinalCopySurvivesPauseBeforeOrAfterResumeWithoutWeakeningInvalidation()', 1)[1].split('fun testNestedLayerMovementThenImmediateEntryKeepsTargetAndLiveVerticalPosition()', 1)[0]
        for required in ('for (boundary in 0..7)', 'layers.freezeCurrent()', 'layers.enter("settings")', 'layers.setActive(false)',
                         '1 -> layers.setActive(true)', '2 -> layers.clearPreviews()', '3 -> layers.close()',
                         '4 -> layers.frame("chat")', '5 -> target.size = IntSize(3, 2)',
                         '6 -> target.recorded(size)', 'if (boundary == 7) layers.setActive(false)',
                         'a submitted source layer must not release before its read drains',
                         'copies[0].complete(finalPixels)', 'assertSame(target, layers.find("chat", size))',
                         'assertNull(target.ready)',
                         'target.layer.isReleased', 'assertEquals("resume never submits another read for the covered page", 1, copies.size)'):
            self.assertIn(required, case)

    def test_preview_gate_evidence_uses_fixed_bounded_events_not_routes_or_pixels(self):
        layers = (APP / 'ui/navigation/PageBackPreviewLayers.kt').read_text()
        begin = layers.split('fun beginGesture(frame: Frame, target: Frame?, missingTargetReason: Int = 0): Boolean {', 1)[1].split('fun resume(', 1)[0]
        for event in ('PREVIEW_AFTER_RESUME', 'PREVIEW_READY', 'PREVIEW_TARGET_MISSING',
                      'PREVIEW_SOURCE_MISSING', 'PREVIEW_TARGET_STALE', 'PREVIEW_SOURCE_STALE'):
            self.assertIn('Event.' + event, begin)
        self.assertIn('if (target == null)', begin)
        self.assertIn('return beginGesture(frame)', begin)
        self.assertIn('fun beginGesture(frame: Frame): Boolean {', begin)
        self.assertNotIn('toString()', begin)
        recorder = (APP / 'diagnostics/BackPerformanceRecorder.kt').read_text()
        self.assertIn('if (!window.previewIssue && window.slow == 0', recorder)
        self.assertIn('window.previewIssue = true', recorder)

    def test_gesture_pins_prepared_pixels_before_motion_and_unlocks_at_rest(self):
        layers = (APP / 'ui/navigation/PageBackPreviewLayers.kt').read_text()
        begin = layers.split('fun beginGesture(frame: Frame, target: Frame?, missingTargetReason: Int = 0): Boolean {', 1)[1].split('fun resume(', 1)[0]
        self.assertNotIn('hasFreshImage', begin)
        self.assertIn('freeze(frame)', begin)
        self.assertIn('return canBegin', begin)
        self.assertIn('if (frame.frozen) return', layers)
        self.assertIn('gesturePreviewReady = beginPreview()', self.host)
        self.assertIn('val destination = layers.find(visualBackTargetKey, currentViewport)', self.host)
        self.assertIn('layers.beginGesture(frame, destination,', self.host)
        self.assertIn('if (destination == null) layers.missingTargetReason(visualBackTargetKey, currentViewport) else 0', self.host)
        self.assertIn('layers.missingTargetReason(visualBackTargetKey, viewport)', self.host)
        self.assertIn('PREVIEW_CONTEXT_CHANGED, token, contextChangeReason', layers)
        self.assertIn('contextChangeReason = changed, snapshot = previewCapture', self.host)
        self.assertIn('if (!previewAllowed) frame.animateReturn = false', self.host)
        self.assertIn('state.previewAllowed && (state.active || state.gestureVisualActive) -> frame.imageForGesture', self.host)
        self.assertIn('if (gestureRedraw == null) image else null', layers)
        self.assertIn('if (frame.generation == request.generation) return', layers)
        self.assertIn('frame.captureEpoch == epoch && frame.gestureRedraw != null', layers)
        self.assertIn('departure != null && showDeparture && !departure.forward ->', self.host)
        self.assertIn('if (retainedRootContent != null && retainedRootVisible) null else departure.targetImage', self.host)
        self.assertIn('layers.resume(frame)', self.host)
        self.assertIn('state.restorePreview()', self.host)

    def test_continuity_has_native_velocity_pending_copy_and_pixel_regressions(self):
        base = ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/navigation'
        gestures = (base / 'PageBackGesturesActivityTest.kt').read_text()
        stack = (base / 'PageBackStackActivityTest.kt').read_text()
        for name in ('testReleaseVelocityContinuesIntoDeparture', 'testPinnedPixelsSurviveContentUpdateUntilCommit', 'testCancelledGestureRestoresCurrentLivePixels', 'testPointerProgressUpdatesDoNotRecomposePageContentPerFrame',
                     'testCancelSpringKeepsPositiveVelocityAndClampsNegative',
                     'testNaturalCancelUpKeepsMomentumButPointerCancelDoesNot',
                     'testNaturalCancelUpKeepsMomentumButPointerCancelDoesNotInRtl'):
            self.assertIn('fun ' + name + '()', gestures)
        self.assertIn('afterFirstFrame <= beforeGesture + 1', gestures)
        self.assertIn('afterFirstFrame, pageCompositions', gestures)
        for name in ('testUncoordinatedReturnAdvancesWhileCaptureIsPending', 'testColdUncoordinatedReturnDoesNotEnableLatePreview', 'testFrozenPreviewRejectsSameGenerationLateCopy'):
            self.assertIn('fun ' + name + '()', stack)
        self.assertIn('assertFalse(gate.isCompleted)', stack)
        self.assertIn('cancelled final pixels never become visible', stack)
        self.assertIn('even same-generation prepared pixels cannot replace the current tab', stack)
        for name in ('testUsageModelsImmediateGestureAndCancelKeepSelectedTabPixels',
                     'testUsageModelsDelayedGestureAndCancelKeepSelectedTabPixels',
                     'testPauseNeverRestoresAcceptedDepartureOnResume'):
            self.assertIn('fun ' + name + '()', gestures)


if __name__ == '__main__':
    unittest.main()
