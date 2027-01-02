package app.daiyu.android.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetState
import androidx.compose.material3.SheetValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.dismiss
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.delegation.SubAgentPreset
import app.daiyu.android.ui.haptics.clickable
import app.daiyu.android.ui.icons.DaiyuIcons
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Text

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SubAgentPresetActionsSheet(preset: SubAgentPreset, onDismiss: () -> Unit, onRename: () -> Unit, onDelete: () -> Unit) {
    val density = LocalDensity.current
    val colors = usagePalette()
    val shape = RoundedCornerShape(25.dp)
    // 从展开锚点开始，由 dialogEnterMotion 负责入场，避免叠加 Material 的位移动画。
    val sheetState = remember(preset.id, density) {
        SheetState(
            skipPartiallyExpanded = true,
            positionalThreshold = { with(density) { 56.dp.toPx() } },
            velocityThreshold = { with(density) { 125.dp.toPx() } },
            initialValue = SheetValue.Expanded,
        )
    }
    // 沿用附件面板的视觉样式，保留 Material 的下滑关闭和原有操作回调。
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        modifier = Modifier
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
            .padding(start = 10.dp, end = 10.dp, bottom = 10.dp),
        shape = RectangleShape,
        containerColor = Color.Transparent,
        contentColor = colors.text,
        scrimColor = Color.Black.copy(alpha = .6f),
        tonalElevation = 0.dp,
        dragHandle = null,
    ) {
        val scope = rememberCoroutineScope()
        val latestDismiss = rememberUpdatedState(onDismiss)
        val dismissFromHandle: () -> Unit = {
            scope.launch {
                sheetState.hide()
                if (!sheetState.isVisible) latestDismiss.value()
            }
        }
        val chevron = colors.muted.copy(alpha = .4f)
        // The content is already placed at the Material anchor; clipping the outer modifier
        // would clip the translated content at its original position.
        Column(Modifier.fillMaxWidth().dialogEnterMotion()
            .testTag("subagent-preset-actions-sheet").clip(shape)
            .previewGlassBlur(shape, 28f, 1.3f)
            .background(Brush.linearGradient(colors.sheet))
            .border(1.dp, colors.edge, shape)
            .padding(start = 15.dp, end = 15.dp, bottom = 15.dp)) {
            Box(Modifier.align(Alignment.CenterHorizontally)
                .clickable(role = Role.Button, interactionSource = remember { MutableInteractionSource() }, indication = null,
                    clickFeedback = false, onClick = dismissFromHandle)
                .semantics {
                    contentDescription = "关闭操作面板"
                    dismiss("关闭操作面板") { dismissFromHandle(); true }
                }
                .padding(top = 11.dp, bottom = 8.dp)) {
                Box(Modifier.size(29.dp, 3.dp).background(colors.toolbar.copy(alpha = .24f), CircleShape))
            }
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                .semantics { contentDescription = "${preset.config.mode.presetLabel}操作面板" }) {
                SubAgentPresetActionRow("重命名组", Icons.Rounded.Edit, colors.text, chevron, onRename)
                SubAgentPresetActionRow("删除组", Icons.Rounded.DeleteOutline, MaterialTheme.colorScheme.error, chevron, onDelete)
            }
        }
    }
}

@Composable
private fun SubAgentPresetActionRow(label: String, icon: ImageVector, tint: Color, chevron: Color, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).clip(RoundedCornerShape(12.dp))
        .clickable(role = Role.Button, interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onClick)
        .padding(horizontal = 12.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Icon(icon, null, Modifier.size(24.dp), tint = tint)
        Text(label, Modifier.weight(1f), fontSize = 16.sp, lineHeight = 24.sp, color = tint)
        Icon(DaiyuIcons.ChevronRight, null, Modifier.size(18.dp), tint = chevron)
    }
}
