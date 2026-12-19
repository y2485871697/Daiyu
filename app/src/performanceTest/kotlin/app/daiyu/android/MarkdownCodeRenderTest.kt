package app.daiyu.android

import android.graphics.Bitmap
import android.os.Bundle
import android.util.Base64
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import app.daiyu.android.ui.screens.chat.conversation.MarkdownCodeScenarios
import java.io.ByteArrayOutputStream
import org.junit.Rule
import org.junit.Test

/** Only the local example's rendered layer can be exported, never the window or chat history. */
class MarkdownCodeRenderTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private fun scenarios(): MarkdownCodeScenarios {
        check(ui.activity.packageName == "app.daiyu.android.synthetic")
        return MarkdownCodeScenarios(ui, ui.activity) { bitmap ->
            if (InstrumentationRegistry.getArguments().getString("exportCodeFixture") == "true") {
                val png = ByteArrayOutputStream()
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, png))
                val runner = InstrumentationRegistry.getInstrumentation()
                Base64.encodeToString(png.toByteArray(), Base64.NO_WRAP).chunked(3000).forEachIndexed { i, part ->
                    runner.sendStatus(2, Bundle().apply { putString("code_fixture", "$i:$part") })
                }
            }
        }
    }

    @Test fun continuation() = scenarios().testListContinuationCodeUsesBodyWidthAndKeepsTextIndent()
    @Test fun numberAndReveal() = scenarios().testListCodeRespectsNumberAndRevealBudget()
    @Test fun spacingAndCopy() = scenarios().testClosedCodeHasCompactVerticalSpacingAndKeepsExactPayload()
    @Test fun sizeAndScroll() = scenarios().testCodeKeepsReadableWidthAndAdaptsHeightAcrossUpdates()
}
