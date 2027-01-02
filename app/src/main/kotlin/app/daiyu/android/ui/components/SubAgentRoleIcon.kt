package app.daiyu.android.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.FactCheck
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.delegation.SubAgentProfile
import app.daiyu.android.ui.components.subagent.conversationAgentColors

@Composable
internal fun SubAgentRoleIcon(profile: SubAgentProfile, slotSize: Dp = 24.dp) {
    val icon = when (profile.role) {
        "implementation" -> Icons.Rounded.Build
        "review" -> Icons.Rounded.FactCheck
        "image_generation" -> Icons.Rounded.Image
        "video_generation" -> Icons.Rounded.Videocam
        else -> return
    }
    Box(Modifier.size(slotSize).testTag("subagent-role-${profile.id}"), contentAlignment = Alignment.Center) {
        Icon(icon, "${profile.name}职责：${profile.roleLabel}", Modifier.size(16.dp).testTag("subagent-role-glyph-${profile.id}"), tint = conversationAgentColors().accent)
    }
}

@Composable
internal fun SubAgentPeerAvatar(profile: SubAgentProfile) {
    val colors = conversationAgentColors()
    val name = profile.name.trimStart()
    Box(Modifier.size(26.dp).background(colors.soft, CircleShape).clearAndSetSemantics {},
        contentAlignment = Alignment.Center) {
        Text(name.substring(0, name.offsetByCodePoints(0, 1)), color = colors.accent,
            fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}
