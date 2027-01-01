from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
K = ROOT / 'app/src/main/kotlin/app/daiyu/android'

class OrdinaryToolWiringContract(unittest.TestCase):
    def test_normal_run_registers_real_scopes_and_capabilities(self):
        controller = (K / 'ChatController.kt').read_text()
        for name in ('RunOrdinaryPlatformTools', 'RunOrdinaryBrowserTools', 'RunOrdinaryGuiTools',
                     'RunOrdinaryShizukuTools', 'RunOrdinaryGenerationTools', 'RunOrdinaryJobTools'):
            self.assertIn(name + '(', controller)
        catalog = (K / 'integration/tools/RunCatalogTools.kt').read_text()
        self.assertIn('ordinary.filterNot { it is RunOrdinaryGenerationTools }.flatMap { it.tools }.forEach { registry.register(it) }', catalog)
        self.assertIn('ordinary.filterIsInstance<RunOrdinaryGenerationTools>().flatMap { it.tools }', catalog)
        self.assertIn('snapshot.withAdditional(additional)', catalog)
        self.assertIn('ordinary.forEach { scope -> observeResourceClose(scope, scope::observeClose) }', catalog)
        self.assertIn('TerminalJobSession.CAPABILITY', controller)
        self.assertIn('setOf(RunGenerationTools.CAPABILITY)', controller)

    def test_gui_target_is_validated_before_session_mutation(self):
        gui = (K / 'integration/tools/RunOrdinaryGuiTools.kt').read_text()
        self.assertIn('GuiUserActionRequest.validTargetPackage(requestedTarget)', gui)
        self.assertIn('session != null && admission == null && selectedTarget == target', gui)
        self.assertIn('observed.observationId != observationId', gui)
        self.assertIn('requested != null && requested != observed!!.packageName', gui)
        self.assertIn('visualTarget == null', gui)
        self.assertIn('requested != null && requested != visualTarget', gui)
        self.assertNotIn('requested == null || requested == target', gui)
        self.assertIn('current = null; observation = null', gui)
        self.assertIn('replacementRejection(owner, authorization)', gui)
        self.assertIn('backgroundSupported = virtual != null', gui)
        self.assertLess(gui.index('return screen.execute('), gui.index('when (foregroundOccupancy())'))
        self.assertIn('TASK_SURFACE_BACKGROUND_UNSUPPORTED', gui)

    def test_job_prepare_has_no_backend_open_and_retains_workspace(self):
        job = (K / 'integration/tools/RunOrdinaryJobTools.kt').read_text()
        prepare, execute = job.split('return write(effect)', 1)
        self.assertNotIn('launch(environment)', prepare)
        self.assertIn('TerminalJobPlan.effectFor(', prepare)
        self.assertIn('pinWorkspace()', execute)
        self.assertIn('it.effect == effect', execute)
        self.assertIn('session.start(context)', execute)

    def test_root_configuration_reaches_both_command_and_job_without_model_identity_override(self):
        controller = (K / 'ChatController.kt').read_text()
        command = (K / 'integration/tools/RunCommandTools.kt').read_text()
        job = (K / 'integration/tools/RunOrdinaryJobTools.kt').read_text()
        self.assertIn('RunCommandTools.androidConfiguration(application, workspace.resolved.hostDirectory, runMode)', controller)
        self.assertIn('mutableMapOf("android" to androidCommands)', controller)
        self.assertIn('androidConfiguration = androidCommands, shizukuUid = ordinaryShizuku?.uid', controller)
        self.assertIn('androidConfiguration = frozen.takeIf { environment == "android" }', job)
        self.assertIn('mode == app.daiyu.android.runningmode.RunningMode.ROOT', command)
        self.assertIn('.put("root", config?.root).put("root_executable", config?.rootExecutable)', command)
        self.assertNotIn('ArgumentField("root"', command)

    def test_selected_shizuku_uses_real_shared_backend_without_fallback(self):
        controller = (K / 'ChatController.kt').read_text()
        command = (K / 'integration/tools/RunCommandTools.kt').read_text()
        job = (K / 'integration/tools/RunOrdinaryJobTools.kt').read_text()
        plan = (K / 'integration/tools/TerminalJobSession.kt').read_text()
        scope = (K / 'integration/tools/RunOrdinaryShizukuTools.kt').read_text()
        self.assertIn('"shizuku" -> ShizukuCommandTransport(', command)
        self.assertIn('shizukuBackend = { ordinaryShizukuScope?.backendForCommands() }', controller)
        self.assertIn('backendForCommands()', scope)
        self.assertEqual(scope.count('runAccess.connect(uid)'), 1)
        self.assertIn('isolatedAccess?.invoke()?.let { retain(it) } ?: access', scope)
        self.assertIn('androidConfiguration = if (launch is TerminalPtyLaunch.Android)', controller)
        before = job.split('return write(effect)', 1)[0]
        self.assertIn('frozen.backend == "shizuku" -> "android_shizuku_jobs_not_supported"', before)
        self.assertIn('admit = { denial(it) ?: refused }', before)
        self.assertIn('require(it.backend != "shizuku")', plan)
        self.assertIn('.put("backend", config?.backend).put("shizuku_uid",', command)

    def test_selected_mode_gates_shizuku_refresh_advertisement_and_scope(self):
        controller = (K / 'ChatController.kt').read_text()
        scope = (K / 'integration/tools/RunOrdinaryShizukuTools.kt').read_text()
        self.assertIn('val runMode = app.daiyu.android.runningmode.AndroidRunningModeStore.get(application).mode.value', controller)
        self.assertIn('ordinaryRun && androidCommands.backend == "shizuku"', controller)
        self.assertIn('shizukuAccess, uid, runMode)', controller)
        self.assertIn('if (mode != app.daiyu.android.runningmode.RunningMode.SHIZUKU) emptyList()', scope)
        self.assertIn('mode != app.daiyu.android.runningmode.RunningMode.SHIZUKU || !live()', scope)

    def test_each_job_has_an_independent_transport_scope(self):
        job = (K / 'integration/tools/TerminalJobSession.kt').read_text()
        self.assertIn('transportScope = java.util.UUID.randomUUID().toString()', job)
        self.assertIn('registry.configure(plan.transportScope, plan.configuration', job)
        self.assertNotIn('registry.configure(plan.sessionId, plan.configuration', job)
        catalog = (K / 'integration/tools/RunCatalogTools.kt').read_text()
        self.assertRegex(catalog, r'ordinary = createResource\(TraceCode\.CLEANUP_ORDINARY\) \{\s*ordinaryFactory\?\.invoke\(')

    def test_image_edit_uses_only_verified_message_or_same_run_registered_sources(self):
        generation = (K / 'integration/tools/RunOrdinaryGenerationTools.kt').read_text()
        host = (K / 'ControllerImageSending.kt').read_text()
        self.assertIn('profile.protocol.isVideo == video && (profile.protocol !in setOf(', generation)
        self.assertIn('GenerationProtocol.OPENAI_IMAGE_EDIT_MULTIPART, GenerationProtocol.OPENAI_IMAGE_EDIT_JSON,', generation)
        self.assertIn('GenerationProtocol.OPENAI_IMAGE_REFERENCE_JSON) || sources.isNotEmpty())', generation)
        controller = (K / 'ChatController.kt').read_text()
        self.assertIn('val generationInputs by lazy { messageImages.generationInputs(user) }', controller)
        self.assertIn('currentInputs = { generationInputs }', controller)
        message = host.split('fun generationInputs(', 1)[1].split('fun freeze(', 1)[0]
        self.assertIn('require(message.role == Message.USER_ROLE)', message)
        self.assertIn('app.daiyu.android.domain.MessageImages.validate(message)', message)
        self.assertIn('MessageImageOwner(message.conversationId.value, message.id.value)', message)
        self.assertIn('GenerationInput(assets.resolver.read(expected, stored), ref.mime)', message)
        self.assertIn('private val inputs = inputAssets.toMap()', generation)
        self.assertIn('currentInputs?.invoke() ?: this.inputs', generation)

        generated = ' '.join(generation.split('private fun generatedSources(', 1)[1].split('private fun controlTools(', 1)[0].split())
        self.assertIn('calls.values.toList() }.flatMap { it.runtime.outcomes() }', generated)
        self.assertIn('if (ref.kind != GenerationKind.IMAGE || ref.accountScope != scope || ref.runId != owner.runId.value || '
                      'ref.conversationId != owner.conversationId.value || ref.assistantMessageId != owner.assistantMessageId.value || '
                      'ref.bytes !in 1L..GenerationRequestPlan.MAX_INPUT_BYTES.toLong()) continue', generated)
        self.assertIn('put(ref.receipt.assetId) { check(live() && current()) '
                      'val assetOwner = GenerationAssetOwner(scope, outcome.binding) '
                      'resourcesFor(scope).openOutputs(assetOwner).use { reader -> '
                      'GenerationInput(reader.readBackup(ref), ref.mimeType)', generated)
        self.assertIn('val generated = generatedSources(settings.accountScope)', generation)
        self.assertIn('val sources = inputs.keys + generated.keys', generation)
        self.assertIn('fun source(id: String) = inputs[id] ?: generated.getValue(id).invoke()', generation)
        for key, kind in (('source_asset_id', ''), ('source_asset_ids', 'ArgumentType.ArrayValue('), ('mask_asset_id', '')):
            self.assertIn(f'ArgumentField("{key}", {kind}ArgumentType.Text(128, sources)', generation)
        self.assertIn('require(!(arguments.contains("source_asset_id") && arguments.contains("source_asset_ids")))', generation)
        self.assertIn('arguments.array("source_asset_ids").map { it as String }', generation)
        self.assertIn('listOf(arguments.text("source_asset_id"))', generation)
        self.assertIn('require(settings.accountScope == selected.settings.accountScope)', generation)
        self.assertIn('val references = ids.map { source(it) }', generation)
        self.assertIn('val mask = if (arguments.contains("mask_asset_id")) source(arguments.text("mask_asset_id")) else null', generation)
        self.assertIn('references = references, mask = mask', generation)
        for forbidden in ('ArgumentField("path"', 'ArgumentField("url"', 'ArgumentField("base64"'):
            self.assertNotIn(forbidden, generation)

    def test_unknown_tool_fallback_does_not_match_known_dynamic_names(self):
        presentation = (K / 'ui/screens/chat/conversation/ToolCardPresentation.kt').read_text()
        for name in ('inspect_child_tasks', 'get_child_task', 'control_child_task', 'conversation_reference_read'):
            self.assertIn('"' + name + '"', presentation)
        self.assertIn('isMcpToolName(toolName)', presentation)

if __name__ == '__main__':
    unittest.main()
