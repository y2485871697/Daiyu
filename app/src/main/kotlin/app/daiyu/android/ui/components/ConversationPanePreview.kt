package app.daiyu.android.ui.components

import app.daiyu.android.ui.app.LocalAppearanceDark
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/** 浅色采用「浅灰侧边栏」默认淡紫方案；深色与纯黑沿用原玻璃抽屉。 */
internal data class ConversationPanePreviewPalette(val dark: Boolean) {
    val text = if (dark) Color(0xFFE0DCE8) else Color(0xFF292932)
    val accent = if (dark) Color(0xFFC6B7D5) else Color(0xFF70558C)
    val toolbar = if (dark) Color(0xFFC0B4CD) else Color(0xFF5D596A)
    val muted = if (dark) Color(0xFF9890A3) else Color(0xFF656472)
    val secondary = if (dark) muted else Color(0xFF60606E)
    val pin = if (dark) accent.copy(alpha = .8f) else muted
    val selectionContainer = if (dark) Color(0x2AC0ACD7) else Color(0xFFEBE4F5)
    val selectionContent = if (dark) text else Color(0xFF573C73)
    val selectionBorder = if (dark) Color(0x40C3B0D9) else Color.Transparent
    val utilityContainer = if (dark) Color(0x1CC0ACD7) else Color.White
    val line = if (dark) Color(0x2BC3B0D9) else muted
    val action = if (dark) Color(0x17AC93C2) else Color.White
    val actionBorder = if (dark) Color(0x1FAC93C2) else Color.Transparent
    val actionIcon = if (dark) toolbar else accent
    val actionText = if (dark) accent else text
    val searchBorder = if (dark) actionBorder else Color(0xFFE0DCE9)

    val folderIdle = if (dark) Color(0x24C0ACD7) else Color.White
    val folderIdleText = if (dark) toolbar else Color(0xFF535361)
    val folderIdleIcon = if (dark) toolbar else Color(0xFF87719F)
    val folder = if (dark) Color(0xFF786A89) else Color(0xFFE8DFF5)
    val folderText = if (dark) Color(0xFFF5EFFA) else Color(0xFF603F80)
    val folderBorder = if (dark) Color(0x2BD4BEDE) else Color.Transparent
    val folderCreate = if (dark) toolbar else Color(0xFF69567C)

    val surface = if (dark) Color(0xFF1A1926) else Color.White
    val footerBorder = if (dark) Color(0x1AC8B5EB) else Color(0xFFE3E3EB)
    val fallbackSurface = if (dark) Color(0xFF24202F) else Color(0xFFF6F6F9)
    val danger = Color(0xFFBC6575)
    val paneBorder = if (dark) Color(0x26D7C5FF) else Color(0xFFD6D0E0)
    val glassGradient = listOf(Color(0xF22C2738), Color(0xEC211E2B), Color(0xF2242130))
}

private val lightPanePalette = ConversationPanePreviewPalette(dark = false)
private val darkPanePalette = ConversationPanePreviewPalette(dark = true)

@Composable internal fun conversationPanePreviewPalette() =
    if (LocalAppearanceDark.current) darkPanePalette else lightPanePalette

@Composable internal fun conversationPanePreviewScale() =
    1f
