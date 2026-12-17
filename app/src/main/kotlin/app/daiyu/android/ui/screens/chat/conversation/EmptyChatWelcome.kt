package app.daiyu.android.ui.screens.chat.conversation

import android.os.SystemClock
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.appearance.TerminalMark

// Drafts and IME changes are not sends. A pending text/media bubble is already content,
// even before persistence assigns the first message ID. Never greet over a restoring page.
internal fun ChatScreenState.showChatWelcome(): Boolean = historyReady && turns.isEmpty() &&
    indexedPrefixSize == 0 && indexedHistory?.index?.rows.isNullOrEmpty() && timeline.isEmpty() &&
    submissionPreview == null && acceptedMediaPreviews.isEmpty() && localSendFailure == null &&
    compressionActivity == null && compressionActivities.isEmpty() && progressText == null &&
    composer.phase == ComposerPhase.IDLE

@Composable
internal fun EmptyChatWelcome(visible: Boolean, topInset: Dp, bottomInset: Dp, preview: app.daiyu.android.domain.appearance.IconAppearance? = null) {
    var exiting by remember { mutableStateOf(false) }
    if (!visible && !exiting) return
    val exit = remember { Animatable(0f) }
    LaunchedEffect(visible) {
        if (visible) {
            exiting = true
            exit.snapTo(0f)
        } else {
            exit.animateTo(1f, tween(340, easing = LinearEasing))
            exiting = false
        }
    }
    // Keep the round even if the IME temporarily leaves too little room for the welcome.
    val greetings = remember { WelcomeGreetings() }
    val line = greetings.greeting
    val lift = remember(line) { Animatable(if (line.previous == null) 1f else 0f) }
    LaunchedEffect(line) {
        if (line.previous != null) lift.animateTo(1f, tween(if (line.fast) 195 else 350, easing = LinearEasing))
    }
    val colors = conversationColors()
    BoxWithConstraints(Modifier.fillMaxSize().padding(top = topInset, bottom = bottomInset),
        contentAlignment = Alignment.Center) {
        if (maxHeight < 136.dp) return@BoxWithConstraints
        val emblem = (maxWidth * .29f).coerceIn(86.dp, 122.dp).coerceAtMost(maxHeight - 50.dp)
        Column(Modifier.testTag("chat-welcome"), horizontalAlignment = Alignment.CenterHorizontally) {
            val iconTarget = if (visible) Modifier.testTag("chat-welcome-icon")
                .semantics { contentDescription = "代鱼图标" }
                .conversationClickable(onClickLabel = "换一句", onClick = greetings::next)
            else Modifier
            TerminalMark(Modifier.size(emblem).then(iconTarget).graphicsLayer {
                val t = FastOutSlowInEasing.transform(((exit.value - .12f) / .88f).coerceIn(0f, 1f))
                val bounce = 4f * t * (1f - t)
                scaleX = 1f + .085f * bounce - .25f * t
                scaleY = scaleX
                val pulse = 4f * lift.value * (1f - lift.value)
                translationY = -28.dp.toPx() * t - 3.dp.toPx() * pulse * (1f - t)
                rotationZ = -5f * bounce
                alpha = 1f - t * t
            }, preview)
            Spacer(Modifier.height(4.dp))
            WelcomeText(greetings, visible, colors.text, Modifier.graphicsLayer {
                val t = FastOutSlowInEasing.transform((exit.value / .64f).coerceIn(0f, 1f))
                alpha = 1f - t
                translationY = -12.dp.toPx() * t
                scaleX = 1f - .045f * t
                scaleY = scaleX
            })
        }
    }
}

private val welcomeLines = listOf(
    "你好，我是代鱼", "嗨，今天过得怎么样？", "又见面了，真好",
    "今天想聊点什么？", "有什么新鲜事吗？", "我在，慢慢说",
    "很高兴见到你", "今天有什么好消息？", "来，聊两句吧",
    "有什么想一起做的？", "你好，今天也请多指教", "最近在忙什么？",
    "今天从哪儿开始？", "有什么好奇的事吗？", "嗨，有新点子了？",
    "说说你刚才的想法吧", "想先聊聊，还是动手试试？", "今天想学点什么？",
    "最近有什么新发现？", "有什么想弄明白的？", "想一起琢磨点什么？",
    "今天打算做点什么？", "有难题？一起拆开看看", "先挑件小事开始吧",
    "你好，代鱼在听", "今天想写点什么？", "刚才在想什么？",
    "有什么值得记下来的？", "要不要一起想个办法？", "想听个有趣的故事吗？",
    "最近迷上什么了？", "想试试什么新东西？", "今天有什么小目标？",
    "随便说说也好", "想从一个问题开始吗？", "我在，你来挑话题",
    "今天最想搞定哪件事？", "来，给我出道题", "想一起做个小实验吗？",
    "有什么想分享的？", "今天想换个思路吗？", "代鱼就位，等你开场",
    "想看看别的可能吗？", "今天有什么灵感？", "想歇一会儿，聊聊天吗？",
    "从一句话开始吧", "说吧，今天听你的", "你好，很高兴你来了",
)

private data class Greeting(val current: String, val previous: String? = null, val fast: Boolean = false, val motion: Int = 0)

private class WelcomeGreetings {
    private val remaining = welcomeLines.drop(1).toMutableList()
    private val recent = ArrayDeque(listOf(welcomeLines.first()))
    private var lastTap = 0L
    var greeting by mutableStateOf(Greeting(welcomeLines.first()))
        private set

    fun next() {
        if (remaining.isEmpty()) remaining.addAll(welcomeLines)
        val next = remaining.filterNot { it in recent }.random()
        remaining.remove(next)
        recent.addLast(next)
        if (recent.size > 8) recent.removeFirst()
        val now = SystemClock.uptimeMillis()
        greeting = Greeting(next, greeting.current, fast = now - lastTap < 330L,
            motion = (greeting.motion + (1..5).random()) % 6)
        lastTap = now
    }
}

private val arrive = CubicBezierEasing(.21f, .88f, .27f, 1f)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WelcomeText(greetings: WelcomeGreetings, visible: Boolean, color: Color, modifier: Modifier) {
    val line = greetings.greeting
    val delay = if (line.fast) 12 else 62
    val stagger = if (line.fast) 5 else 14
    val fadeIn = if (line.fast) 175 else 305
    val fadeOut = if (line.fast) 95 else 170
    val duration = delay + stagger * line.current.lastIndex + fadeIn
    // One cancellable clock for both layers. A tap replaces the transition, never queues one.
    val elapsed = remember(line) { Animatable(if (line.previous == null) duration.toFloat() else 0f) }
    LaunchedEffect(line) {
        if (line.previous != null) elapsed.animateTo(duration.toFloat(), tween(duration, easing = LinearEasing))
    }
    val departing by remember(elapsed) { derivedStateOf { elapsed.value < fadeOut } }
    Box(modifier, contentAlignment = Alignment.Center) {
        if (line.previous != null && departing) {
            Text(line.previous, color = color, fontSize = 23.sp, lineHeight = 32.sp,
                fontWeight = FontWeight.SemiBold, modifier = Modifier.clearAndSetSemantics {}.graphicsLayer {
                    val t = FastOutLinearInEasing.transform((elapsed.value / fadeOut).coerceIn(0f, 1f))
                    alpha = 1f - t
                    translationY = -12.sp.toPx() * t
                    scaleX = 1f - .02f * t
                    scaleY = scaleX
                })
        }
        // The outgoing line is never a target. Drop both handlers during send exit.
        val target = if (visible) Modifier.conversationClickable(onClickLabel = "换一句", onClick = greetings::next)
            else Modifier
        FlowRow(target.clearAndSetSemantics {
            if (visible) {
                text = AnnotatedString(line.current)
                liveRegion = LiveRegionMode.Polite
            }
        }, horizontalArrangement = Arrangement.Center) {
            line.current.forEachIndexed { index, char ->
                Text(char.toString(), color = color, fontSize = 23.sp, lineHeight = 32.sp,
                    fontWeight = FontWeight.SemiBold, modifier = Modifier.graphicsLayer {
                        val t = arrive.transform(((elapsed.value - delay - index * stagger) / fadeIn).coerceIn(0f, 1f))
                        alpha = t
                        val distance = (8 + line.motion).sp.toPx() * (1f - t)
                        translationY = distance
                        translationX = when (line.motion) {
                            1 -> distance * .45f
                            2 -> -distance * .45f
                            3 -> if (index % 2 == 0) distance * .25f else -distance * .25f
                            else -> 0f
                        }
                        scaleX = if (line.motion == 4) .86f + .14f * t else 1f
                        scaleY = scaleX
                        rotationZ = if (line.motion == 5) (1f - t) * -8f else 0f
                    })
            }
        }
    }
}
