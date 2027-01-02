package app.daiyu.android.ui.components

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import app.daiyu.android.ui.haptics.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import app.daiyu.android.ui.haptics.material.IconButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import app.daiyu.android.ui.icons.modelNameOpticalAlignment
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.delegation.*
import app.daiyu.android.ui.components.subagent.*

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun SubAgentProfileRow(profile: SubAgentProfile, providers: List<SubAgentProvider>, enabled: Boolean = true,
    settings: Boolean = false, draftAllowed: Boolean = enabled, draftRetry: (() -> Unit)? = null) {
    val editor = LocalConversationSubAgentEditor.current
    val modelRefreshing = editor?.modelRefreshing?.collectAsState()?.value ?: false
    val presentationProviders = editor?.modelDisplayProviders?.collectAsState()?.value ?: providers
    val usable = enabled && editor?.enabled == true && !modelRefreshing
    val currentUsable by rememberUpdatedState(usable)
    var modelPicker by remember(editor, profile.id) { mutableStateOf(false) }
    var thinkingPicker by remember(editor, profile.id) { mutableStateOf(false) }
    var rolePicker by remember(editor, profile.id, profile.isPeer) { mutableStateOf(false) }
    var tierPicker by remember(editor, profile.id, profile.role) { mutableStateOf(false) }
    var profileDraft by remember(editor, profile.id) { mutableStateOf<SubAgentProfileDraftSession?>(null) }
    var resolutionPicker by remember(editor, profile.id, profile.providerId, profile.modelId, profile.role) { mutableStateOf(false) }
    LaunchedEffect(usable, editor) {
        if (!usable) { modelPicker = false; thinkingPicker = false; rolePicker = false; tierPicker = false; resolutionPicker = false }
    }
    LaunchedEffect(profile.role) { tierPicker = false; thinkingPicker = false; modelPicker = false; resolutionPicker = false }
    val config = remember(profile.providerId, profile.modelId, profile.role, presentationProviders) {
        resolveSubAgentProfileConfig(profile, presentationProviders)
    }
    val modelLabel = config?.let { it.modelDisplayName.ifBlank { it.model } } ?: when {
        profile.modelId.isNotBlank() -> "模型不可用"
        settings || profile.isPeer -> "选择模型"
        else -> "无"
    }
    val speedProvider = presentationProviders.singleOrNull { it.id == profile.providerId && it.isEnabled }
    val speedModel = speedProvider?.models?.singleOrNull { it.id == profile.modelId && it.isEnabled }
    val showGptSpeed = supportsGptSpeedBinding(speedProvider, speedModel)
    val media = if (profile.isMedia && config != null) MediaReasoningSettings.resolve(config, profile.role) else null
    val canThink = config != null && (!profile.isMedia || media?.status == MediaReasoningSettings.Status.SUPPORTED)
    val thinking = config?.let { subAgentThinkingPreference(profile, it) }
    val effective = thinking?.effort
    val efforts = thinking?.options.orEmpty()
    val thinkingLabel = when {
        config == null -> "未选择模型"
        profile.isMedia && !canThink -> media?.label ?: "当前接口未适配"
        profile.isMedia && effective !in efforts -> "原档位不可用，请重选"
        else -> effective?.displayName ?: "未启用"
    }
    LaunchedEffect(profile.providerId, profile.modelId) { thinkingPicker = false }
    Column(verticalArrangement = Arrangement.spacedBy(if (settings) 0.dp else 12.dp)) {
        if (settings) {
            SubAgentSettingRow("模型", modelLabel,
                Icons.Rounded.ViewInAr, "${profile.name}模型", enabled = usable, badge = config?.providerName, stackedValue = true,
                onClick = { if (currentUsable) { modelPicker = true } },
                onLongClick = { if (currentUsable && canThink) { thinkingPicker = true } })
            SubAgentGptSpeedButton(profile, presentationProviders, usable, settings = true)
            if (!profile.isPeer) {
                Box(Modifier.fillMaxWidth()) {
                    SubAgentSettingRow("职责", profile.roleLabel, Icons.Rounded.Assignment,
                        "选择${profile.name}职责", enabled = usable,
                        onClick = { if (currentUsable) { rolePicker = !rolePicker } })
                    Box(Modifier.align(Alignment.CenterEnd).size(40.dp)) {
                        if (usable && rolePicker) OptionSelectionSheet("职责", { rolePicker = false }) {
                            listOf("implementation" to "执行", "review" to "审查／总结", "image_generation" to "图片生成", "video_generation" to "视频生成").forEach { (role, label) ->
                                SubAgentSelectionItem(label, profile.role == role) {
                                    if (currentUsable) editor?.updateProfile(profile.id) { latest ->
                                        if (latest.isPeer) latest else latest.withRole(role)
                                    }
                                }
                            }
                        }
                    }
                }
                if (profile.supportsTaskTier) {
                    Box(Modifier.fillMaxWidth()) {
                        SubAgentSettingRow("任务分工", profile.tier?.label ?: "未设置分工", Icons.Rounded.AccountTree,
                            "设置${profile.name}任务分工", enabled = usable,
                            onClick = { if (currentUsable) { tierPicker = !tierPicker } })
                        Box(Modifier.align(Alignment.CenterEnd).size(40.dp)) {
                            if (usable && tierPicker) OptionSelectionSheet("任务分工", { tierPicker = false }) {
                                (listOf<SubAgentTaskTier?>(null) + SubAgentTaskTier.entries).forEach { tier ->
                                    SubAgentSelectionItem(tier?.label ?: "未设置分工", profile.tier == tier) {
                                        if (currentUsable) editor?.updateProfile(profile.id) { latest -> if (latest.supportsTaskTier) latest.copy(tier = tier) else latest }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            if (profile.role == "image_generation") {
                SubAgentSettingRow("默认分辨率", profile.imageResolution?.let(ImageResolutionTier::label) ?: "跟随接口",
                    Icons.Rounded.ViewInAr, "设置${profile.name}分辨率", enabled = usable && config != null,
                    onClick = { if (currentUsable && config != null) { resolutionPicker = true } })
            }
            SubAgentSettingRow("思考深度", thinkingLabel, Icons.Rounded.AutoAwesome, "调整${profile.name}思考深度", enabled = usable && canThink,
                onClick = { if (currentUsable && canThink) { thinkingPicker = true } })
            SubAgentParallelLimitRow(profile, config, usable)
        } else if (LocalConversationAgentStyle.current) {
            val colors = conversationAgentColors()
            Surface(shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp),
                color = androidx.compose.ui.graphics.Color(if (colors.dark) 0x03ffffff else 0x1cffffff),
                border = androidx.compose.foundation.BorderStroke(1.dp, colors.line), modifier = Modifier.fillMaxWidth().testTag("subagent-card-${profile.id}")) {
                Column(Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (profile.isPeer) {
                            SubAgentPeerAvatar(profile)
                            Spacer(Modifier.width(9.dp))
                        }
                        Text(profile.name, Modifier.weight(1f), fontSize = 14.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Medium,
                            maxLines = 1, overflow = TextOverflow.Ellipsis, color = colors.text)
                        if (!profile.isPeer) SubAgentRoleIcon(profile)
                        app.daiyu.android.ui.components.subagent.ConversationAgentIconButton(
                            modifier = Modifier.size(48.dp), enabled = usable, onClick = {
                            if (currentUsable && editor != null) SubAgentProfileDraftSession.open(editor, profile)?.let { profileDraft = it }
                        }) { Icon(Icons.Rounded.MoreHoriz, "配置${profile.name}", Modifier.size(22.dp), tint = colors.accent) }
                    }
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics { contentDescription = "${profile.name}模型" }
                        .combinedClickable(interactionSource = remember { MutableInteractionSource() }, indication = null,
                            role = Role.Button, enabled = usable,
                            onClickLabel = "选择${profile.name}模型", onLongClickLabel = "调整${profile.name}思考深度",
                            onClick = { if (currentUsable) { modelPicker = true } },
                            onLongClick = { if (currentUsable && canThink) { thinkingPicker = true } })
                        .padding(top = 0.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        app.daiyu.android.ui.icons.ModelBrandIcon(config?.model.orEmpty(), Modifier.size(20.dp),
                            displayName = config?.modelDisplayName.orEmpty(), tint = colors.accent)
                        Text(modelLabel,
                            Modifier.weight(1f).modelNameOpticalAlignment().testTag("subagent-model-name-${profile.id}"), fontSize = 14.sp,
                            color = if (config == null) colors.muted else colors.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        config?.providerName?.takeIf { it.isNotBlank() }?.let { providerName ->
                            Text(providerName, Modifier.widthIn(max = 96.dp)
                                .testTag("subagent-model-provider-${profile.id}")
                                .background(colors.soft, androidx.compose.foundation.shape.RoundedCornerShape(6.dp))
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                                fontSize = 11.sp, lineHeight = 16.sp, color = colors.accent,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Icon(Icons.Rounded.ExpandMore, null,
                            Modifier.size(20.dp).testTag("subagent-model-arrow-${profile.id}"), tint = colors.accent)
                    }
                    if (showGptSpeed) {
                        HorizontalDivider(Modifier.testTag("subagent-gpt-divider-${profile.id}"), color = colors.line)
                        SubAgentGptSpeedButton(profile, presentationProviders, usable, Modifier.padding(top = 8.dp, bottom = 4.dp))
                    }
                }
            }
        } else {
            Row(Modifier.fillMaxWidth().heightIn(min = 88.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).heightIn(min = 64.dp).semantics { contentDescription = "${profile.name}模型" }
                    .combinedClickable(interactionSource = remember { MutableInteractionSource() }, indication = null,
                        role = Role.Button, enabled = usable,
                        onClickLabel = "选择${profile.name}模型", onLongClickLabel = "调整${profile.name}思考深度",
                        onClick = { if (currentUsable) { modelPicker = true } },
                        onLongClick = { if (currentUsable && canThink) { thinkingPicker = true } }),
                    verticalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterVertically)) {
                    Text(profile.name, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(modelLabel,
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (config != null) Text(config.providerName + " · 思考 $thinkingLabel", style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                SubAgentGptSpeedButton(profile, presentationProviders, usable)
                IconButton(modifier = Modifier.size(48.dp), enabled = usable, onClick = {
                    if (currentUsable && editor != null) SubAgentProfileDraftSession.open(editor, profile)?.let { profileDraft = it }
                }) { Icon(Icons.Rounded.MoreVert, "配置${profile.name}", Modifier.size(22.dp), tint = MaterialTheme.colorScheme.onSurface) }
            }
        }
    }
    profileDraft?.let { session ->
        SubAgentProfileConfigDialog(session, editor, providers, enabled = draftAllowed, onDismiss = {
            session.dismiss(); if (profileDraft === session) profileDraft = null
        }, onRetry = { if (draftRetry != null) draftRetry() else session.editor.retry() })
    }
    if (usable && resolutionPicker && config != null) {
        val verifiedGrok = config.grokImage
        OptionSelectionSheet("默认分辨率", onDismiss = { resolutionPicker = false },
            subtitle = "低、中、高、超高是分辨率档位，实际像素由服务商决定。可通过自然语言或本次子代理参数调整。" +
                if (verifiedGrok) "当前 Grok 实测端点仅验证低、高；中、超高不可选。" else "实际支持取决于端点映射。") {
            (listOf<String?>(null) + ImageResolutionTier.values).forEach { tier ->
                val allowed = !verifiedGrok || tier == null || tier in setOf("low", "high")
                OptionSelectionItem(tier?.let(ImageResolutionTier::label) ?: "跟随接口",
                    selected = profile.imageResolution == tier, enabled = usable && allowed, onClick = {
                    if (currentUsable) editor?.updateProfile(profile.id) { latest ->
                        if (latest.providerId == profile.providerId && latest.modelId == profile.modelId && latest.role == "image_generation") latest.copy(imageResolution = tier) else latest
                    }
                })
            }
        }
    }
    if (usable && modelPicker) {
        SubAgentProfileModelPicker(profile, providers, { modelPicker = false }) { selection ->
            if (currentUsable) editor?.saveModel(profile.id, selection, expected = profile)
        }
    }
    if (usable && thinkingPicker && config != null && canThink) {
        val effort = requireNotNull(effective)
        val options = efforts
        SubAgentThinkingEffortPickerDialog(true, effort, options.ifEmpty { listOf(effort) }, { thinkingPicker = false }, { next ->
            if (currentUsable && next in options) editor?.updateProfile(profile.id) { latest ->
                if (latest.role == profile.role && latest.providerId == profile.providerId && latest.modelId == profile.modelId) latest.copy(reasoning = next) else latest
            }
        })
    }
}

@Composable
internal fun SubAgentProfileModelPicker(profile: SubAgentProfile, providers: List<SubAgentProvider>,
    onDismiss: () -> Unit, onSelect: (ModelFeatureSelection) -> Unit) {
    val choices = remember(providers, profile.role, profile.providerId, profile.modelId) {
        // Filter before resolving the selected model, so an incompatible binding cannot stay selected.
        val compatible = providers.map { provider ->
            provider.copy(models = provider.models.filter { model ->
                profile.acceptsModel(model.supportsImageGeneration, model.supportsVideoGeneration)
            })
        }
        SubAgentModelPickerProjector.project(compatible, profile.providerId, profile.modelId)
    }
    SubAgentModelPickerDialog(choices, true, onDismiss, { provider, model ->
        onSelect(ModelFeatureSelection(true, provider, model))
    }, "选择${profile.name}模型")
}
