package app.daiyu.android.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccountTree
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.delegation.CollaborationKind
import app.daiyu.android.ui.haptics.selectable

internal val CollaborationKind.presetLabel: String
    get() = if (this == CollaborationKind.PEER) "协作组" else "子代理组"

internal val CollaborationKind.presetIcon: ImageVector
    get() = if (this == CollaborationKind.PEER) Icons.Rounded.Hub else Icons.Rounded.AccountTree

@Composable
internal fun CollaborationModes(mode: CollaborationKind, select: (CollaborationKind) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().selectableGroup()
        .background(colors.surfaceVariant.copy(alpha = .46f), RoundedCornerShape(15.dp)).padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        for (item in CollaborationKind.entries) {
            val active = item == mode
            Surface(Modifier.weight(1f), shape = RoundedCornerShape(12.dp),
                color = if (active) colors.surface else Color.Transparent,
                contentColor = if (active) colors.primary else colors.onSurfaceVariant,
                shadowElevation = if (active) 1.dp else 0.dp) {
                Row(Modifier.fillMaxWidth().selectable(active, role = Role.Tab) { if (!active) select(item) }
                    .heightIn(min = 40.dp).padding(horizontal = 4.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(7.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically) {
                    Icon(item.presetIcon, null, Modifier.size(18.dp))
                    Text(item.title, fontSize = 14.sp, lineHeight = 20.sp,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}
