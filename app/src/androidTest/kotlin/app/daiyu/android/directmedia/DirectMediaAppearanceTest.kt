package app.daiyu.android.directmedia

import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import app.daiyu.android.MainActivity
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.data.model.AppearanceThemeMode
import app.daiyu.android.domain.*
import app.daiyu.android.media.DirectMediaReceipts
import app.daiyu.android.media.video.MessageVideoOwner
import app.daiyu.android.media.video.MessageVideoReference
import app.daiyu.android.ui.app.AgentAppTheme
import app.daiyu.android.ui.screens.chat.attachments.ComposerVideoAttachmentChip
import app.daiyu.android.ui.screens.chat.conversation.*
import java.io.File
import java.util.UUID
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class DirectMediaAppearanceTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    @Test fun testOnlyAcceptedMessageAttachmentsChangeAndHistoryDoesNotReplay() {
        fun user() = Message(MessageId(UUID.randomUUID().toString()), ConversationId("room"), RunId("run"),
            Message.USER_ROLE, emptyList(), RunStatus.COMPLETED)
        var row by mutableStateOf(user())
        var dark by mutableStateOf(false)
        val refs = ComposerReferences(audioRef(byteArrayOf(1)) + "\n文件引用（未读取）：/storage/notes.txt").references
        val id = UUID.randomUUID().toString()
        ui.runOnUiThread { ui.activity.setContent {
            AgentAppTheme(AppearanceSettings(themeMode = if (dark) AppearanceThemeMode.DARK else AppearanceThemeMode.LIGHT), false) {
                Column(Modifier.safeDrawingPadding().width(322.dp).testTag("media-scene")
                    .background(if (dark) Color(0xff19181e) else Color.White).padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    ComposerReferenceChips(refs, true) {}
                    ComposerVideoAttachmentChip(1, "视频 1 · 8 秒", true, {}) {
                        Box(Modifier.fillMaxSize().background(Color(0xff86859a)))
                    }
                    CompositionLocalProvider(LocalDirectMediaMessageKey provides DirectMediaReceipts.messageKey(row)) {
                        MessageReferenceChips(refs)
                        val owner = MessageVideoOwner("room", row.id.value)
                        val clip = MessageVideoReference(owner, id, "video/mp4", 200L, "a".repeat(64), 8000, 100, 100)
                        MessageVideo(MessageVideoUi(owner, clip), 1, Modifier.size(72.dp), MessageImageLoadResult.Loading)
                    }
                }
            }
        } }
        for (night in listOf(false, true)) {
            val current = user()
            ui.runOnUiThread { dark = night; row = current }
            ui.waitForIdle()
            fun pixels(tag: String = "media-scene") = ui.onNodeWithTag(tag, true).captureToImage()
                .asAndroidBitmap().copy(android.graphics.Bitmap.Config.ARGB_8888, false)
            val before = pixels()
            val ordinary = pixels("message-reference:1")
            val draft = pixels("chat-reference:0")
            val eligible = pixels("message-reference:0")
            val play = pixels("message-video-play:1")
            DirectMediaReceipts.record(ui.activity, current, setOf(id), setOf(audioRef(byteArrayOf(1))))
            ui.waitForIdle()
            ui.mainClock.advanceTimeBy(450L)
            ui.waitForIdle()
            ui.onAllNodesWithText("直传", substring = true).assertCountEquals(0)
            val after = pixels()
            assertEquals(before.width, after.width); assertEquals(before.height, after.height)
            assertFalse(eligible.sameAs(pixels("message-reference:0")))
            assertFalse(play.sameAs(pixels("message-video-play:1")))
            assertTrue(ordinary.sameAs(pixels("message-reference:1")))
            assertTrue(draft.sameAs(pixels("chat-reference:0")))
            ui.runOnUiThread { row = user() }; ui.waitForIdle()
            assertTrue(eligible.sameAs(pixels("message-reference:0")))
            ui.runOnUiThread { row = current }; ui.waitForIdle()
            assertTrue(after.sameAs(pixels()))
            val out = File(checkNotNull(ui.activity.getExternalFilesDir(null)), "visual-diagnostics/direct-media")
            check(out.mkdirs() || out.isDirectory)
            val theme = if (night) "dark" else "light"
            for ((name, bitmap) in listOf("ordinary" to before, "direct" to after)) {
                File(out, "$theme-$name.png").outputStream().use {
                    check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
                }
            }
        }
    }
}
