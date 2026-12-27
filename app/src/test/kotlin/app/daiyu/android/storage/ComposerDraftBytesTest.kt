package app.daiyu.android.storage

import java.nio.charset.CharacterCodingException
import org.junit.Assert.*
import org.junit.Test

class ComposerDraftBytesTest {
    @Test fun pagesSplitUtf8AndKeepEmbeddedNuls() {
        for (text in listOf("", "中\u0000文", "x".repeat(65535) + "🙂" + "中".repeat(33000))) {
            val bytes = text.toByteArray()
            var consumed = 0
            assertEquals(text, decodeComposerDraft(bytes.size.toLong()) { start ->
                assertEquals(consumed + 1L, start)
                val end = minOf(bytes.size, consumed + 65536)
                bytes.copyOfRange(consumed, end).also { consumed = end }
            })
            assertEquals(bytes.size, consumed)
        }
    }

    @Test fun malformedOrMissingBytesNeverReturnAPartialDraft() {
        assertThrows(CharacterCodingException::class.java) { decodeComposerDraft(1) { byteArrayOf(-62) } }
        for (bad in listOf(byteArrayOf(), byteArrayOf(1, 2))) {
            assertThrows(IllegalStateException::class.java) { decodeComposerDraft(1) { bad } }
            assertThrows(IllegalStateException::class.java) {
                decodeComposerDraft(2) { if (it == 1L) byteArrayOf(65) else bad }
            }
        }
    }
}
