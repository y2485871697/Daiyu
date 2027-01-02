package app.daiyu.android.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccountTree
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.delegation.CollaborationKind
import app.daiyu.android.ui.app.DaiyuPalette
import app.daiyu.android.ui.app.LocalAppearanceDark
import app.daiyu.android.ui.haptics.selectable

internal val CollaborationKind.presetLabel: String
    get() = if (this == CollaborationKind.PEER) "协作组" else "子代理组"

internal val CollaborationKind.presetIcon: ImageVector
    get() = if (this == CollaborationKind.PEER) Icons.Rounded.Hub else Icons.Rounded.AccountTree

/** A single recessed track in both the conversation and the preset directory. */
@Composable
internal fun CollaborationModes(mode: CollaborationKind, enabled: Boolean = true, select: (CollaborationKind) -> Unit) {
    val dark = LocalAppearanceDark.current
    val track = RoundedCornerShape(15.dp)
    val pill = RoundedCornerShape(12.dp)
    val rail = if (dark) Color(0xff24212e) else Color(0xffece9f1)
    val edge = if (dark) Color(0xff484153) else Color(0xffe6e2eb)
    val fill = if (dark) Color(0xff483e56) else Color.White
    val stroke = if (dark) Color(0xff6c5d80) else Color(0xffdfd9e7)
    Row(Modifier.fillMaxWidth().testTag("collaboration-modes").selectableGroup()
        .alpha(if (enabled) 1f else .45f).clip(track).background(rail).border(1.dp, edge, track)) {
        for (item in CollaborationKind.entries) {
            val active = item == mode
            val ink = if (dark) {
                if (active) Color(0xfff4eaff) else Color(0xffc6bfd2)
            } else if (active) Color(0xff6c577f) else Color(0xff695e77)
            // The inset belongs to the painted pill, not the hit area.
            Row(Modifier.weight(1f).testTag("collaboration-mode:${item.name}")
                .selectable(active, enabled = enabled, role = Role.Tab) { if (!active) select(item) }
                .heightIn(min = 48.dp).padding(top = 4.dp, bottom = 4.dp,
                    start = if (item == CollaborationKind.DELEGATE) 4.dp else 1.dp,
                    end = if (item == CollaborationKind.PEER) 4.dp else 1.dp)
                .then(if (active) Modifier.background(fill, pill).border(1.dp, stroke, pill) else Modifier)
                .padding(horizontal = 2.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically) {
                Icon(item.presetIcon, null, Modifier.size(18.dp), tint = ink)
                Text(item.title, fontSize = 14.sp, lineHeight = 20.sp, color = ink,
                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/** Passive indicator; the full auto row owns the only switch action. */
@Composable
internal fun CollaborationSwitch(checked: Boolean, enabled: Boolean) {
    val off = if (LocalAppearanceDark.current) Color(0xff625b6d) else Color(0xffd5d2da)
    Box(Modifier.size(38.dp, 23.dp).testTag("collaboration-switch-track").alpha(if (enabled) 1f else .45f)
        .background(if (checked) DaiyuPalette.switchTrack else off, CircleShape).padding(3.dp),
        contentAlignment = if (checked) Alignment.CenterEnd else Alignment.CenterStart) {
        Box(Modifier.size(17.dp).testTag("collaboration-switch-thumb").background(DaiyuPalette.switchThumb, CircleShape))
    }
}
