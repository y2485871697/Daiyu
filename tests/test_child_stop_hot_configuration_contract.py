"""检查子任务停止与运行中配置变更的源码连接。"""
from pathlib import Path
import unittest
ROOT = Path(__file__).resolve().parents[1]
APP = ROOT / "app/src/main/kotlin/app/daiyu/android"
DOMAIN = ROOT / "core-domain/src/main/kotlin/app/daiyu/android/domain/delegation"
class ChildStopHotConfigurationContractTest(unittest.TestCase):
    def test_run_preparation_rejection_logs_bounded_frames_without_exception_payload(self):
        controller = (APP / "ChatController.kt").read_text()
        preparation = controller.split("val prepared = try {", 1)[1].split("val (owned, tools) = prepared", 1)[0]
        rejected = preparation.rsplit("} catch (failure: Exception) {", 1)[1]
        diagnostic = rejected.split("auxiliaryPort?.close()", 1)[0]
        self.assertIn('android.util.Log.e("DaiyuRunPreparation"', diagnostic)
        self.assertIn('failure.javaClass.name', diagnostic)
        self.assertIn('failure.stackTrace.take(12)', diagnostic)
        self.assertIn('${it.className}.${it.methodName}:${it.lineNumber}', diagnostic)
        for payload in ('failure.message', 'failure.toString()', 'stackTraceToString(', 'printStackTrace('):
            self.assertNotIn(payload, diagnostic)
        publish = controller.split('fun localProblem(details: String) {', 1)[1].split('}', 1)[0]
        self.assertIn('token.localSendError = details', publish)
        self.assertIn('problem = details', publish)
        self.assertIn('localProblem("运行准备失败");notifyChanged();return null', rejected)

    def test_three_action_menu_matches_preset_sheet_and_dismiss_preserves_pause(self):
        text = (APP / "MainActivity.kt").read_text().split("@Composable private fun ChildStopChoiceSurface()",1)[1].split("@Composable private fun UnknownBranchSurface()",1)[0]
        self.assertIn("ChildStopChoiceSheet(", text)
        self.assertNotIn("OptionSelectionItem(", text)
        self.assertNotIn("DaiyuAlertDialog(", text)
        self.assertIn("!choice.hasRunningChildren", text)
        self.assertIn("onDismiss = { finish(app.daiyu.android.domain.delegation.ChildTaskStopDisposition.PAUSE) }", text)
        sheet = (APP / "ui/components/ChildStopChoiceSheet.kt").read_text()
        for fragment in ('ModalBottomSheet(', 'RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)',
                         'BottomSheetDefaults.DragHandle()', 'heightIn(min = 64.dp)', 'Role.Button', '"子任务处理"'):
            self.assertIn(fragment, sheet)
        self.assertLess(sheet.index('ChildStopActionRow("继续"'), sheet.index('ChildStopActionRow("暂停"'))
        self.assertLess(sheet.index('ChildStopActionRow("暂停"'), sheet.index('ChildStopActionRow("停止"'))
        self.assertNotIn('selected =', sheet)

    def test_stop_menu_freezes_current_run_work_before_pause_capture(self):
        controller = (APP / "ChatController.kt").read_text()
        predicate = controller.split('private fun childNeedsStopChoice(', 1)[1].split('internal fun stopMain(', 1)[0]
        for fragment in ('!child.settled', '!child.stopRequested', '!child.journalUnconfirmed',
                         'ChildTaskStatus.QUEUED', 'ChildTaskStatus.RUNNING', 'ChildTaskPauseState.ACTIVE', 'ChildTaskPauseState.PENDING'):
            self.assertIn(fragment, predicate)
        self.assertNotIn('ChildTaskPauseState.PAUSED', predicate)
        stop = controller.split('internal fun stopMain(', 1)[1].split('// True acknowledges', 1)[0]
        self.assertLess(stop.index('snapshots()?.any(::childNeedsStopChoice)'), stop.index('capturePausedChildren(lifetime)'))
        self.assertIn('backgroundRuns[lifetime.initial.runId]', stop)
        self.assertLess(stop.index('tasks?.close()'), stop.index('snapshots()?.any(::childNeedsStopChoice)'))
        self.assertIn('it.parent.identity.runId == owner.runId', stop)
        self.assertIn('it.snapshot?.let(::childNeedsStopChoice) == true', stop)
        self.assertIn('capture.tasks.hasCaptured(capture.group)', stop)
        self.assertIn('if (choice.hasRunningChildren) childStopChoices.addLast(choice)', stop)
        self.assertIn('else capture?.tasks?.finishGroup(capture.group, false)', stop)

    def test_stop_choice_never_relooks_up_active_group(self):
        text = (APP / "ChatController.kt").read_text().split("internal fun finishChildStopChoice(",1)[1].split("private fun capturePausedChildren",1)[0]
        self.assertIn("childStopChoices.remove(choice)",text)
        for body in ["capture.tasks.resumeGroup(capture.group)","capture.tasks.finishGroup(capture.group, false)","capture.tasks.finishGroup(capture.group, true)","plan.finishPause(epoch, disposition)"]:
            self.assertIn(body,text)
    def test_fresh_dispatch_and_original_task_definitions_are_separate(self):
        text = (DOMAIN / "RetainedChildTasks.kt").read_text()
        self.assertIn("fun configure(binding: ChildTaskBinding",text)
        self.assertIn("val definition = task.definition",text)
        self.assertIn("definition = resources.models.getValue(inputTask.profileId)",text)
        self.assertIn("resources.poolKeys",text)
        tool = (APP / "integration/tools/RunChildTasks.kt").read_text()
        self.assertIn("supervisor.configure(binding, it())",tool)
        self.assertIn("currentProfiles?.invoke() ?: profiles",tool)
    def test_hot_request_claim_rechecks_selection_and_shares_actual_pool(self):
        text = (DOMAIN / "ChildModelBatch.kt").read_text()
        prepare = text.split("override fun prepareRequest() {", 1)[1].split("override fun open(", 1)[0]
        self.assertLess(prepare.index("val candidate = awaitSelection()"), prepare.index("childContext?.prepare(candidate)"))
        self.assertLess(prepare.index("childContext?.prepare(candidate)"), prepare.index("preparedModel = candidate"))
        self.assertIn("val selected = definition.current()", text)
        selection = text.split("fun awaitSelection(): ChildModelDefinition {", 1)[1].split("fun requireCurrentRole()", 1)[0]
        self.assertIn("sharedPool?.invoke(candidate)", selection)
        self.assertIn("ChildPoolLease.acquireBalanced(waitingLeases.values.toList())", selection)
        self.assertIn("current.sameSelection(currentDefinition())", selection)
        self.assertIn("if (!selected.sameSelection(currentDefinition())) continue", selection)
        self.assertIn("lease = null; poolSelection = null", selection)
        recording = text.split("fun recordSelection(selected: ChildModelDefinition) {", 1)[1].split("fun selectionReady(", 1)[0]
        self.assertIn("store?.selected(record, selected.display)", recording)
        opening = text.split(
            "override fun open(history: List<Message>, definitions: List<app.daiyu.android.domain.ToolDefinition>): ModelSession {", 1,
        )[1].split("val cleanup = java.util.concurrent.CompletableFuture<Unit>()", 1)[0]
        claim = opening.index("val selectedModel = checkNotNull(preparedModel)")
        self.assertLess(opening.index("awaitTransportCleanup()"), claim)
        create = opening.index("val port = selectedModel.create()", claim)
        recheck = "selectedModel.sameSelection(currentDefinition())"
        self.assertLess(opening.index(recheck, claim), create)
        self.assertLess(opening.index(recheck, create), opening.index("recordSelection(selectedModel)", create))
        self.assertLess(opening.index("recordSelection(selectedModel)", create), opening.index("port.open(history, definitions)"))
        release = text.split("fun releaseItemIfReady() {", 1)[1].split("fun closeWaitingLeases()", 1)[0]
        self.assertIn("if (!workerFinished || !cleanupFinished || !toolsDrained || itemReleased) false", release)
        self.assertIn("if (!release) return", release)
        self.assertIn("waitingLeases.values.forEach { it.second.close() }; waitingLeases.clear()", release)
        self.assertIn("lease?.close()", release)
        self.assertLess(release.index("if (!release) return"), release.index("lease?.close()"))
        self.assertLess(release.index("lease?.close()"), release.index("outstanding--"))
        self.assertIn("if (!first && assembly != null) awaitRequestBoundary()", text)
        self.assertIn("(transport as ResumableModelSession).resume(attemptSink)", text)

    def test_non_destructive_edits_hot_apply_and_destructive_edits_revoke(self):
        text = (APP / "delegation/SubAgentHotUpdatePolicy.kt").read_text()
        self.assertIn("profiles.all",text); self.assertIn("it.id == previous.id",text)
        self.assertIn("?.role == previous.role",text)
        binding = (APP / "delegation/SavedSubAgentRuntimeBindings.kt").read_text()
        self.assertIn("frozen.parallelLimit(binding.profile.id, model)",binding)
        self.assertIn("frozen.poolKey(owner, binding.profile.id)",binding)
        self.assertIn("profileCurrent(binding.profile.id)",binding)
        self.assertIn("val resolved = latestModel(profile.id)",binding)
        self.assertIn('"child_model_configuration_changed"',binding)
    def test_configuration_events_keep_destructive_epoch_and_independent_control_lane(self):
        prefs = (APP / "delegation/ConversationSubAgentPreferences.kt").read_text()
        transaction = prefs.split("private fun transaction(", 1)[1].split("fun isConfigurationResetComplete", 1)[0]
        self.assertLess(transaction.index("check(edit.commit())"), transaction.index("state.lifetimes[identity]"))
        self.assertIn("?.role != oldProfile.role", transaction)
        controller = (APP / "ChatController.kt").read_text()
        observer = controller.split("private val childConfigurationObserver", 1)[1].split("private fun conversationExists", 1)[0]
        self.assertIn("childConfigurationWorker.execute", observer)
        self.assertIn("supervisor.reconcile(owner.value)", observer)
        self.assertIn("batch.configurationChanged", observer)
        self.assertIn("profileCurrent = { id -> childPreferences.profileLifetime", controller)
        retained = (DOMAIN / "RetainedChildTasks.kt").read_text()
        reconcile = retained.split("fun reconcile(", 1)[1].split("fun command(", 1)[0]
        self.assertIn("bindings.values.filter", reconcile)
        self.assertIn("it.definition.isValid()", reconcile)
        self.assertIn("task.pause.pauseForConfiguration()", reconcile)
        self.assertNotIn("stop(it.binding", reconcile)

    def test_history_access_is_registered_independently_of_new_configuration(self):
        text = (APP / "integration/tools/RunChildTaskAccess.kt").read_text()
        for name in ["inspect_child_tasks", "get_child_task", "control_child_task"]: self.assertIn(name,text)
        self.assertIn("context.owner.conversationId.value != conversationId",text)
        self.assertIn("row.revision != revision",text)
        self.assertIn('put("new_request", false)',text)
        self.assertIn("next_text_offset",text)
        self.assertNotIn("enqueue(",text)
        catalog = (APP / "integration/tools/RunCatalogTools.kt").read_text()
        self.assertIn("childTaskAccess?.tools()?.forEach { registry.register(it) }",catalog)
    def test_profile_metadata_reaches_all_initial_and_current_advertisements(self):
        controller = (APP / "ChatController.kt").read_text()
        self.assertIn("currentProfileMetadata = { currentChildConfiguration()?.descriptors.orEmpty() }", controller)
        self.assertIn("initialProfiles = childPreparation?.descriptors.orEmpty()", controller)
        self.assertIn("initialProfiles = admittedConfiguration?.descriptors.orEmpty()", controller)
        bindings = (APP / "delegation/SavedSubAgentRuntimeBindings.kt").read_text()
        self.assertIn("descriptors = selected.map { binding ->", bindings)
        self.assertIn("binding.profile.tier.takeIf { binding.profile.supportsTaskTier }", bindings)
        for name in ("RunChildModels.kt", "RunChildTasks.kt", "RunChildTaskAccess.kt"):
            text = (APP / "integration/tools" / name).read_text()
            self.assertIn("SubAgentDescriptor.initialDescription(initialProfiles)", text)
        access = (APP / "integration/tools/RunChildTaskAccess.kt").read_text()
        self.assertIn('put("available_profile_metadata"', access)
        self.assertIn('put("configuration_scope", "current_new_text_requests")', access)
        generation = (APP / "integration/tools/RunOrdinaryGenerationTools.kt").read_text()
        self.assertIn('if (video) "video_generation" else "image_generation"', generation)
        self.assertIn("SubAgentDescriptor.initialDescription(profiles.map", generation)

    def test_runtime_store_forwards_actual_selection_through_owner_guard(self):
        text = (APP / "storage/SQLiteRuntimeStore.kt").read_text()
        wrapper = text.split("internal val childTasks: ChildTaskStore = object : ChildTaskStore", 1)[1].split("@Synchronized private fun <T> childAccess", 1)[0]
        self.assertIn("override fun selected(task: ChildTaskRecord, display: ChildTaskDisplay?)", wrapper)
        self.assertIn("childAccess { childStore.selected(task, display) }", wrapper)

    def test_browser_pause_never_cancels_or_replays_tools(self):
        text = (DOMAIN / "ToolEnabledChildRun.kt").read_text()
        pause = text.split("fun pause(): ChildTaskControlReceipt",1)[1].split("fun resume()",1)[0]
        self.assertIn("pauseControl.pause()",pause); self.assertNotIn("runner?.pause()",pause)
        self.assertIn("check(pauseControl.awaitBoundary() && !stopped() && !cancelled())",text)
        self.assertIn("pauseControl.terminate()",text)
        stop = (APP / "ChatController.kt").read_text().split("internal fun stopMain(",1)[1].split("// True acknowledges",1)[0]
        self.assertIn("plan.capturePause()",stop); self.assertNotIn("it.close()",stop)

    def test_single_profile_revision_check_does_not_read_added_profiles(self):
        text = (APP / "ChatController.kt").read_text().split("private fun freezeSavedChildModels",1)[1].split("internal fun savedSubAgentProviders",1)[0]
        self.assertLess(text.index("val selection ="), text.index("val catalogRevisions ="))
        self.assertIn("val catalogRevisions = selection.profiles",text)
    def test_transferred_browser_preparation_cannot_stop_owned_child(self):
        text = (APP / "ControllerBrowserPreparation.kt").read_text().split("fun cancel()",1)[1].split("fun retryCleanup",1)[0]
        self.assertLess(text.index("phase == State.TRANSFERRED"), text.index("child?.close()"))

    def test_new_dispatch_and_continue_share_hot_update_without_stale_fallback(self):
        policy = (APP / "delegation/SubAgentHotUpdatePolicy.kt").read_text()
        self.assertIn("?.role == previous.role", policy)
        bindings = (APP / "delegation/SavedSubAgentRuntimeBindings.kt").read_text()
        self.assertIn("fun forNewRequests()", bindings)
        dispatch = bindings.split("result = FrozenSubAgentModels(definitions, current, latest = {", 1)[1].split("}, descriptors =", 1)[0]
        self.assertIn("if (peerCurrent()) result else unavailable", dispatch.split("} else if (!roundCurrent())", 1)[0])
        self.assertNotIn("latestModels()", dispatch.split("} else if (!roundCurrent())", 1)[0])
        self.assertIn("else if (!roundCurrent()) unavailable", dispatch)
        self.assertIn("val refreshed = latestModels()", dispatch)
        check = 'check(roundCurrent() && latestConfig() == next) { "child_model_configuration_changed" }'
        self.assertLess(dispatch.index('val refreshed = latestModels()'), dispatch.index(check))
        self.assertLess(dispatch.index(check), dispatch.rindex('refreshed'))
        self.assertNotIn("else prepared", bindings)
        self.assertIn('check(latestConfig() == next)', bindings)
        controller = (APP / "ChatController.kt").read_text()
        callbacks = controller.split("val childPreparation = if (!withChildren)", 1)[1].split("val interactiveSnapshot =", 1)[0]
        self.assertIn("childPreparation?.forNewRequests()", callbacks)
        self.assertIn("currentChildConfiguration() ?: emptyMap()", callbacks)
        self.assertIn("currentChildProfiles: () -> Set<String> = { currentChildModels().keys }", callbacks)
        choice = controller.split("internal fun finishChildStopChoice(", 1)[1].split("private fun capturePausedChildren", 1)[0]
        self.assertIn("capture.tasks.resumeGroup(capture.group)", choice)
        self.assertNotIn("configure(", choice)
        self.assertNotIn("hotUpdates = false", choice)

    def test_isolated_child_stop_fixtures_inject_owned_shizuku_authorization(self):
        controller = (APP / "ChatController.kt").read_text()
        self.assertIn("shizukuAuthorizationOverride: app.daiyu.android.shizuku.ShizukuAuthorization? = null", controller)
        self.assertIn("shizukuAuthorizationOverride ?: checkNotNull((application as? ChatApplication)?.shizuku)", controller)
        self.assertIn('"shizuku_application_host_required"', controller)
        fixtures = APP.parents[4] / "androidTest/kotlin/app/daiyu/android"
        for name in ("RunControlFixture.kt", "ControllerChildRetentionTest.kt"):
            text = (fixtures / name).read_text()
            self.assertIn("import app.daiyu.android.shizuku.ShizukuAuthorization", text)
            self.assertIn("private val shizukuAuthorization = ShizukuAuthorization(", text)
            self.assertIn("shizukuAuthorizationOverride = shizukuAuthorization", text)
            self.assertIn("shizukuAuthorization.close()", text)
            self.assertLess(text.index("controller.close()"), text.index("shizukuAuthorization.close()"))
