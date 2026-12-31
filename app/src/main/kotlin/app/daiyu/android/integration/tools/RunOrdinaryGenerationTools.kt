package app.daiyu.android.integration.tools

import app.daiyu.android.delegation.SubAgentDescriptor
import app.daiyu.android.ControllerGenerationResources
import app.daiyu.android.media.GenerationAssetOwner
import org.json.JSONObject
import app.daiyu.android.domain.runtime.RunExecutionOwner
import app.daiyu.android.domain.tools.*
import app.daiyu.android.model.generation.*

/** Dynamic prompts use independent configured generation profiles, never the chat model. */
internal class RunOrdinaryGenerationTools(owner: RunExecutionOwner, authorization: TaskAuthorization,
    private val settings: GenerationSettingsSnapshot?, resources: ControllerGenerationResources?,
    inputAssets: Map<String, GenerationInput> = emptyMap(),
    private val captureAdmission: () -> (() -> Boolean) = { { true } },
    private val latestConfiguration: (() -> OrdinaryGenerationConfiguration?)? = null,
    private val resourcesFor: (String) -> ControllerGenerationResources = { checkNotNull(resources) },
    private val currentInputs: (() -> Map<String, GenerationInput>)? = null,
    private val current: () -> Boolean) : RunOwnedToolScope(owner, authorization) {
    private val inputs = inputAssets.toMap()
    private val calls = linkedMapOf<String, MediaTaskControl>()
    // The catalogue is fetched only by an explicit read, never while listing tools or reserving a write.
    private val choices = java.util.concurrent.ConcurrentHashMap<Pair<String, Boolean>, AgentMediaChoices>()
    private fun lookup(configuration: OrdinaryGenerationConfiguration): List<RegisteredTool> {
        val ids = configuration.connections.keys
        if (ids.isEmpty()) return emptyList()
        return listOf(object : RegisteredTool {
            override val definition = ToolDefinition("get_generation_options", 1,
                "主代理先按媒体角色选 profile_id，按参考图有无选 input=text/image，查询本次可选组合。" +
                    "由主代理选参、写提示词，按组传 generation_options。换档案或模式须重查。先图后视频时先取得图片 asset_id。" +
                    "查不到或不满足要求就说明限制，不提交默认值试错。主代理负责跟踪和交付。",
                RunGenerationTools.CAPABILITY, ToolEffect.READ_ONLY, ToolSchema(listOf(
                    ArgumentField("profile_id", ArgumentType.Text(128, ids)),
                    ArgumentField("input", ArgumentType.Text(8, setOf("image", "text"))),
                )))
            override fun prepare(arguments: ToolArguments) = read { context ->
                val id = arguments.text("profile_id")
                val image = arguments.text("input") == "image"
                val key = id to image
                choices.remove(key)
                val profile = configuration.settings.profiles.single { it.id == id }
                val admission = configuration.bind(profile)
                if (!current() || !admission.admitted()) return@read ExecutionReceipt.NotExecuted("generation_configuration_changed")
                try {
                    val connection = configuration.connections.getValue(id)
                    val options = AgentMediaChoices.resolve(id, connection, profile.protocol.isVideo, image) {
                        requireNotNull(configuration.registry).invoke()
                    }
                    val result = options.describe().put("profile_id", id).put("model", profile.model).toString()
                    if (!current() || !admission.admitted() || context.cancelled())
                        return@read ExecutionReceipt.NotExecuted("generation_configuration_changed")
                    choices[key] = options
                    ExecutionReceipt.Confirmed(result)
                } catch (_: MediaConfigurationConflict) {
                    ExecutionReceipt.NotExecuted("generation_configuration_conflict")
                } catch (_: Exception) { ExecutionReceipt.NotExecuted("generation_options_unavailable") }
            }
        })
    }

    // Expose only IDs already registered by this live run. Re-open the original under its own
    // owner and revalidate DB registration and bytes only when the parent actually selects it.
    private fun generatedSources(scope: String): Map<String, () -> GenerationInput> = buildMap {
        val completed = synchronized(calls) { calls.values.toList() }.flatMap { it.runtime.outcomes() }
        for (outcome in completed) for (item in outcome.items) for (ref in item.references) {
            if (ref.kind != GenerationKind.IMAGE || ref.accountScope != scope || ref.runId != owner.runId.value ||
                ref.conversationId != owner.conversationId.value || ref.assistantMessageId != owner.assistantMessageId.value ||
                ref.bytes !in 1L..GenerationRequestPlan.MAX_INPUT_BYTES.toLong()) continue
            put(ref.receipt.assetId) {
                check(live() && current())
                val assetOwner = GenerationAssetOwner(scope, outcome.binding)
                resourcesFor(scope).openOutputs(assetOwner).use { reader ->
                    GenerationInput(reader.readBackup(ref), ref.mimeType)
                }
            }
        }
    }

    private fun controlTools(): List<RegisteredTool> = if (synchronized(calls) { calls.isEmpty() }) emptyList() else listOf(object : RegisteredTool {
        override val definition = ToolDefinition("control_generation_task", 1,
            "查看或停止本主任务已发起的原媒体调用，按原tool_call_id定位。inspect保留已得结果引用，不暴露供应商URL或凭据。" +
                "配置暂停不可继续或接手；放弃暂停调用而新派时先stop并确认stop_confirmed=true，再在生成工具中指定replaces_call_id。" +
                "停止未确认不能新派；停止不代表撤回远端已受理的付费请求，UNKNOWN仍受原防重复付费门禁限制。",
            RunGenerationTools.CAPABILITY, ToolEffect.READ_ONLY, ToolSchema(listOf(
                ArgumentField("tool_call_id", ArgumentType.Text(200, minimumLength = 1)),
                ArgumentField("action", ArgumentType.Text(16, setOf("inspect", "stop"))),
            )))
        override fun prepare(arguments: ToolArguments): PreparedTool = diagnosticRead {
            val callId = arguments.text("tool_call_id")
            val call = synchronized(calls) { calls[callId] }
                ?: return@diagnosticRead ExecutionReceipt.NotExecuted("generation_source_not_found")
            if (arguments.text("action") == "stop") call.stop()
            val items = org.json.JSONArray()
            call.runtime.outcomes().flatMap { it.items }.forEach { item ->
                items.put(org.json.JSONObject().put("item_id", item.identity.itemId)
                    .put("status", when (item.submission) {
                        is Submission.Completed -> "completed"
                        is Submission.Pending -> "pending"
                        is Submission.Unknown -> "unknown"
                        is Submission.NotExecuted -> "not_executed"
                    }).put("summary", item.summary).put("assets", org.json.JSONArray().also { assets ->
                        item.references.forEach { reference -> assets.put(org.json.JSONObject()
                            .put("asset_id", reference.receipt.assetId).put("output_index", reference.outputIndex)
                            .put("kind", reference.kind.name.lowercase()).put("mime_type", reference.mimeType)) }
                    }))
            }
            ExecutionReceipt.Confirmed(org.json.JSONObject().put("tool_call_id", callId)
                .put("profile_id", call.profileId).put("role", call.role)
                .put("configuration_paused", call.runtime.isConfigurationPaused).put("stop_confirmed", call.stopConfirmed)
                .put("replacement_call_id", call.replacementCallId ?: org.json.JSONObject.NULL)
                .put("items", items).toString())
        }
    })
    override val tools: List<RegisteredTool> get() {
        val configuration = if (latestConfiguration != null) latestConfiguration.invoke() else settings?.let {
            OrdinaryGenerationConfiguration(it) { MediaTaskAdmission(captureAdmission()) }
        }
        val selected = configuration ?: return controlTools()
        val settings = selected.settings
        val inputs = if (settings.profiles.any { it.protocol != GenerationProtocol.NOVELAI_IMAGE_JSON })
            currentInputs?.invoke() ?: this.inputs else emptyMap()
        val generated = generatedSources(settings.accountScope)
        return controlTools() + lookup(selected) + listOf(false, true).mapNotNull { video ->
        val sources = inputs.keys + generated.keys
        fun source(id: String) = inputs[id] ?: generated.getValue(id).invoke()
        val profiles = settings.profiles.filter { profile ->
            profile.protocol.isVideo == video && (profile.protocol !in setOf(
                GenerationProtocol.OPENAI_IMAGE_EDIT_MULTIPART, GenerationProtocol.OPENAI_IMAGE_EDIT_JSON,
                GenerationProtocol.OPENAI_IMAGE_REFERENCE_JSON) || sources.isNotEmpty())
        }
        if (profiles.isEmpty()) null else object : RegisteredTool {
            override val definition = ToolDefinition(if (video) RunGenerationTools.VIDEO_TOOL else RunGenerationTools.IMAGE_TOOL, 1,
                (if (selected.connections.isEmpty()) "" else "媒体子代理由主代理先查 get_generation_options，按返回组合传 generation_options，不与 image_options 混用。source_asset_ids 可按顺序传本轮已生成图片的 asset_id。") +
                "使用已配置的图片/视频生成模型，不使用聊天模型。独立图片档案支持日常语言的比例（如9:16）、2K/4K、精确像素、张数和并发；" +
                    "也可用image_options覆盖本次设置，不修改保存配置。source_asset_ids传本次消息参考图，mask_asset_id只能传同尺寸PNG遮罩；" +
                    "所选协议不支持输入或参数时明确失败，不丢弃、不换端点。视频参数按已配置协议发送。" +
                    "成功只给实际分辨率、比例/时长和asset引用；不要复述请求体。未知付费请求禁止重发。" +
                    "若替代暂停的旧媒体调用，先control_generation_task停止并确认，再提供replaces_call_id；新调用不接手或复用旧付费请求。" +
                    SubAgentDescriptor.initialDescription(profiles.map { profile ->
                        SubAgentDescriptor(profile.id, profile.label,
                            if (video) "video_generation" else "image_generation", null, mediaModel = profile.model)
                    }),
                RunGenerationTools.CAPABILITY, ToolEffect.WRITE, ToolSchema(buildList {
                    add(ArgumentField("prompt", ArgumentType.Text(32768, minimumLength = 1)))
                    add(ArgumentField("replaces_call_id", ArgumentType.Text(200, minimumLength = 1), required = false))
                    add(ArgumentField("profile_id", ArgumentType.Text(128, profiles.map { it.id }.toSet()), required = profiles.size > 1))
                    if (profiles.any { it.id in selected.connections }) add(ArgumentField("generation_options",
                        ArgumentType.ObjectValue(ToolSchema(buildList {
                            add(ArgumentField("aspect_ratio", ArgumentType.Text(64), false))
                            add(ArgumentField("resolution", ArgumentType.Text(128), false))
                            if (video) add(ArgumentField("duration", ArgumentType.Integer(1, 999), false))
                        })), required = profiles.all { it.id in selected.connections }))
                    if (!video && profiles.any { it.id !in selected.connections }) add(ArgumentField("image_options", ArgumentType.ObjectValue(ToolSchema(listOf(
                        ArgumentField("aspect_ratio", ArgumentType.Text(32), false),
                        ArgumentField("resolution", ArgumentType.Text(32), false),
                        ArgumentField("size", ArgumentType.Text(64), false),
                        ArgumentField("n", ArgumentType.Integer(1, 10), false),
                        ArgumentField("quality", ArgumentType.Text(64), false),
                        ArgumentField("response_format", ArgumentType.Text(16, setOf("url", "b64_json")), false),
                        ArgumentField("concurrency", ArgumentType.Integer(1, 8), false),
                    ))), false))
                    if (sources.isNotEmpty()) {
                        add(ArgumentField("source_asset_id", ArgumentType.Text(128, sources), required = false))
                        add(ArgumentField("source_asset_ids", ArgumentType.ArrayValue(ArgumentType.Text(128, sources),
                            minimumItems = 1, maximumItems = 16, unique = true), required = false))
                        if (!video)
                            add(ArgumentField("mask_asset_id", ArgumentType.Text(128, sources), required = false))
                    }
                }))
            override fun prepare(arguments: ToolArguments): PreparedTool {
                val initialProfile = if (arguments.contains("profile_id")) profiles.single { it.id == arguments.text("profile_id") } else profiles.single()
                val admission = selected.bind(initialProfile)
                val admitted = admission::admitted
                fun snapshot(configuration: OrdinaryGenerationConfiguration): PreparedTool {
                val settings = configuration.settings
                val profile = settings.profiles.single { it.id == initialProfile.id && it.protocol.isVideo == video }
                require(!(arguments.contains("source_asset_id") && arguments.contains("source_asset_ids")))
                val ids = when {
                    arguments.contains("source_asset_ids") -> arguments.array("source_asset_ids").map { it as String }
                    arguments.contains("source_asset_id") -> listOf(arguments.text("source_asset_id"))
                    else -> emptyList()
                }
                val image = ids.isNotEmpty()
                val connection = configuration.connections[profile.id]
                require((connection != null) == arguments.contains("generation_options"))
                require(connection == null || !arguments.contains("image_options"))
                val selection = connection?.let {
                    requireNotNull(choices[profile.id to image]).also { menu ->
                        require(menu.matches(profile.id, it, video, image) && ids.size <= menu.maxInputs)
                    }
                }
                val options = when {
                    selection != null -> JSONObject(arguments.objectValue("generation_options").canonicalJson())
                    arguments.contains("image_options") -> JSONObject(arguments.objectValue("image_options").canonicalJson())
                    else -> JSONObject()
                }
                val parameters = selection?.parameters(options) ?: options.keys().asSequence().associateWith { options.get(it).toString() }
                val station = selection?.station(requireNotNull(connection), options)
                require(connection == null || initialProfile.model == profile.model && initialProfile.endpoint == profile.endpoint)
                require(settings.accountScope == selected.settings.accountScope)
                val references = ids.map { source(it) }
                val mask = if (arguments.contains("mask_asset_id")) source(arguments.text("mask_asset_id")) else null
                require(if (station != null) mask == null else app.daiyu.android.GenerationFormInputs.supported(profile.protocol, references, mask)) {
                    "generation_reference_not_supported"
                }
                val batch = profile.freeze("dynamic", listOf(GenerationRunConfig.Item("item_0", arguments.text("prompt"),
                    references = references, mask = mask, parameters = parameters)))
                val config = GenerationRunConfig(listOf(batch), maxPolls = settings.maxPolls)
                val effect = RunGenerationTools.writeEffect(settings.accountScope, owner, config, batch)
                fun configurationDenial(): ExecutionReceipt.NotExecuted? {
                    if (!admitted()) return ExecutionReceipt.NotExecuted("generation_configuration_paused_redispatch_required")
                    return synchronized(calls) {
                        if (!arguments.contains("replaces_call_id") && calls.values.any {
                                it.runtime.isConfigurationPaused && it.replacementCallId == null })
                            ExecutionReceipt.NotExecuted("generation_paused_source_requires_stop_and_replacement")
                        else null
                    }
                }
                return PreparedTool.approvedWrite(effect, approve = { context ->
                    if (denial(context) != null || configurationDenial() != null) null
                    else TaskAuthorization(authorization.sessionId, authorization.taskId, setOf(effect))
                }, admit = { denial(it) ?: configurationDenial() },
                    repeatConfirmed = arguments.contains("replaces_call_id")) execute@ { context ->
                    denial(context, original = false)?.let { return@execute it }
                    configurationDenial()?.let { return@execute it }
                    if (context.authorization.sessionId != authorization.sessionId || context.authorization.taskId != authorization.taskId ||
                        context.authorization.allowedWrites != setOf(effect)) return@execute ExecutionReceipt.NotExecuted("task_write_not_authorized")
                    if (arguments.contains("replaces_call_id")) {
                        val previous = synchronized(calls) { calls[arguments.text("replaces_call_id")] }
                            ?: return@execute ExecutionReceipt.NotExecuted("generation_source_not_found")
                        if (!previous.stopConfirmed) return@execute ExecutionReceipt.NotExecuted("generation_source_stop_required")
                        if (!previous.claimReplacement(context.invocation.id.value))
                            return@execute ExecutionReceipt.NotExecuted("generation_source_already_replaced")
                    }
                    beginCreation()
                    val runtime: RunGenerationTools
                    try {
                    val resources = resourcesFor(settings.accountScope)
                    val network = resources.generationNetwork(GenerationDownloadAuthorization { assetOwner, url ->
                        current() && admitted() && resources.validateOwner(assetOwner) &&
                            (station?.permitsContent(url) ?: settings.downloads.allows(url))
                    })
                    runtime = RunGenerationTools(config, owner, context.authorization, settings.accountScope,
                        resources::database, resources::assets,
                        validateOwner = { assetOwner -> live() && current() && resources.validateOwner(assetOwner) },
                        approval = GenerationRunApproval { review ->
                            if (live() && current() && admitted() && review.context === context && review.effect == effect &&
                                context.authorization.allowedWrites == setOf(effect)) GenerationRunDecision.APPROVED else GenerationRunDecision.DENIED
                        }, downloadAuthorization = network.authorization, http = network.http,
                        fenceFactory = resources::createFence, configurationCurrent = admitted)
                    val leaf = GenerationCatalogLeaf(runtime)
                    retain(leaf, leaf::observeClose)
                    synchronized(calls) {
                        calls[context.invocation.id.value] = MediaTaskControl(profile.id,
                            if (video) "video_generation" else "image_generation", runtime, leaf)
                    }
                    } finally { endCreation() }
                    val observation = admission.observePause(runtime::pauseForConfiguration)
                    try {
                        if (!live() || !current()) ExecutionReceipt.NotExecuted("generation_run_closed")
                        else runtime.executeApproved(context, batch, station)
                    } finally { observation.close() }
                }
                }
                return snapshot(selected).refreshBeforeReservation {
                    snapshot(if (latestConfiguration != null) checkNotNull(latestConfiguration.invoke()) else selected)
                }
            }
        }
        }
    }
}
