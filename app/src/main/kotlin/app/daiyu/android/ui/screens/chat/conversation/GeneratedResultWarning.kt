package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.daiyu.android.model.generation.MediaResultRegistry
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

// Bind only at a generated card. Never infer ownership from a URL or the current composer.
internal val LocalGeneratedReplyKey = compositionLocalOf<String?> { null }

@Composable
internal fun generatedReplyOption(video: Boolean) = LocalGeneratedReplyKey.current.let { key ->
    remember(key, video) { MediaResultRegistry.chat.option(key, video) }
}

@Composable
internal fun GeneratedResultWarning(warning: String) {
    Text(warning, Modifier.padding(top = 6.dp), color = MiuixTheme.colorScheme.error,
        style = MiuixTheme.textStyles.footnote1)
}
