package app.daiyu.android.ui.components

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.ui.haptics.clickable
import app.daiyu.android.ui.icons.DaiyuIcons
import app.daiyu.android.ui.icons.DaiyuFeatureColor
import app.daiyu.android.ui.screens.chat.conversation.DeliveryMenuOption
import app.daiyu.android.ui.screens.chat.conversation.ChatSelectionSheet
import app.daiyu.android.workspace.WorkspaceEntryPolicy
import top.yukonga.miuix.kmp.basic.Text

/** The same full-width icon/text/chevron rows as the voice settings action sheet. */
@Composable
internal fun WorkspaceEntryDialogs(name: String, directory: Boolean, enabled: () -> Boolean,
    onRename: (String) -> Unit, onDelete: () -> Unit, onDismiss: () -> Unit,
    onExport: (() -> Unit)? = null, fileOptions: List<DeliveryMenuOption> = emptyList()) {
    var stage by remember { mutableStateOf("actions") }
    var invalidName by remember { mutableStateOf(false) }
    val colors = usagePalette()
    when (stage) {
        "rename" -> WorkspaceNameDialog(if (invalidName) "名称无效，请重新输入" else "重命名", name, "文件夹名称", "保存",
            onConfirm = { value ->
                if (runCatching { WorkspaceEntryPolicy.requireName(value) }.isFailure) invalidName = true
                else { stage = "submitted"; onRename(value) }
            }, onDismiss = onDismiss, enabled = enabled)
        "delete" -> DaiyuDeleteConfirmDialog(
            title = if (directory) "删除这个文件夹？" else "删除这个文件？",
            onDismiss = { if (enabled()) onDismiss() },
            confirmEnabled = enabled(),
            onConfirm = { if (enabled()) { stage = "submitted"; onDelete() } },
        )
        "actions" -> ChatSelectionSheet(name, onDismiss = onDismiss, showCloseButton = false, titleFontSize = 20.sp) {
            val finishSelection = rememberBottomSheetAction()
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                .testTag("workspace-entry-action-sheet")) {
                val actions = buildList {
                    add(DeliveryMenuOption("rename", "重命名", DaiyuIcons.Edit, DaiyuFeatureColor.BLUE) { stage = "rename" })
                    if (!directory) {
                        if (onExport != null) add(DeliveryMenuOption("export", "导出文件", DaiyuIcons.Import, DaiyuFeatureColor.TEAL, onExport))
                        addAll(fileOptions)
                    }
                    add(DeliveryMenuOption("delete", "删除", DaiyuIcons.Delete, DaiyuFeatureColor.ROSE) { stage = "delete" })
                }
                actions.forEach { option ->
                    val id = option.id
                    val active = enabled()
                    Row(Modifier.fillMaxWidth().testTag("workspace-entry-action:$id").heightIn(min = 56.dp)
                        .clip(RoundedCornerShape(12.dp)).alpha(if (active) 1f else .38f)
                        .clickable(enabled = active, interactionSource = remember { MutableInteractionSource() },
                            indication = null, role = Role.Button) {
                            finishSelection {
                                if (enabled()) {
                                    stage = "submitted"
                                    option.onSelect()
                                }
                            }
                        }.padding(horizontal = 12.dp, vertical = 14.dp),
                        horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        val tint = if (id == "delete") app.daiyu.android.ui.app.destructiveColors().container
                            else if (colors.dark) option.tint.dark else option.tint.light
                        Icon(option.icon, null, Modifier.size(24.dp).testTag("workspace-entry-icon:$id"), tint = tint)
                        Text(option.label, Modifier.weight(1f).testTag("workspace-entry-label:$id"), fontSize = 16.sp, lineHeight = 24.sp, color = colors.text)
                        Icon(DaiyuIcons.ChevronRight, null, Modifier.size(18.dp).testTag("workspace-entry-chevron:$id").alpha(.4f), tint = colors.muted)
                    }
                }
            }
        }
    }
}
