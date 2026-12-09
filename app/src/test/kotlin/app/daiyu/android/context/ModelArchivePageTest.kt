package app.daiyu.android.context

import app.daiyu.android.domain.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ModelArchivePageTest {
    private fun row(index: Int, text: String) = Message(MessageId("history-$index"), ConversationId("owner"),
        RunId("run-$index"), Message.USER_ROLE, listOf(MessageBlock.Text("body", text)), RunStatus.COMPLETED)

    @Test fun largePageReturnsOnlyCompleteRowsThatFitAndContinuesWithoutSkipping() {
        val rows = (0 until 44).map { row(it, "x".repeat(100_000)) }
        val local = ArchivePage(rows, null, rows.size, mapOf(rows[0].id.value to "sidecar-0", rows[1].id.value to "sidecar-1"))
        assertTrue(ArchiveCodec.encode(rows).size > ArchiveCodec.MAX_FIELD_BYTES)
        val first = ModelArchivePage.encode("archive", 0, 0, local)
        assertEquals(1, first.getInt("next_offset"))
        assertEquals(rows[0].id.value, first.getJSONArray("messages").getJSONObject(0).getString("id"))
        assertEquals(setOf(rows[0].id.value), first.getJSONObject("video_sidecars").keys().asSequence().toSet())
        assertFalse(first.has("message_fragment"))
        assertTrue(first.toString().toByteArray(Charsets.UTF_8).size <= ModelArchivePage.MAX_RECEIPT_BYTES)
        val second = ModelArchivePage.encode("archive", 1, 0, local.copy(messages = rows.drop(1)))
        assertEquals(rows[1].id.value, second.getJSONArray("messages").getJSONObject(0).getString("id"))
        assertEquals(2, second.getInt("next_offset"))
    }

    @Test fun largeIndividualMessageRoundTripsEscapedTextAndSucceedsAtExactNextRow() {
        val large = row(4, "中文 😀 \\\"\n\u0000".repeat(12_000))
        val page = ArchivePage(listOf(large), 5, 7)
        val joined = StringBuilder()
        var cursor = 0
        do {
            val result = ModelArchivePage.encode("archive", 4, cursor, page)
            assertTrue(result.toString().toByteArray(Charsets.UTF_8).size <= ModelArchivePage.MAX_RECEIPT_BYTES)
            assertEquals(0, result.getJSONArray("messages").length())
            val fragment = result.getJSONObject("message_fragment")
            assertEquals(cursor, fragment.getInt("fragment_offset"))
            val text = fragment.getString("text")
            assertFalse(Character.isHighSurrogate(text.last()))
            joined.append(text)
            if (result.isNull("next_fragment_offset")) {
                assertEquals(5, result.getInt("next_offset"))
                break
            }
            assertEquals(4, result.getInt("next_offset"))
            val next = result.getInt("next_fragment_offset")
            assertEquals(cursor + text.length, next)
            assertTrue(next > cursor)
            cursor = next
        } while (true)
        val decoded = ArchiveCodec.decode("[$joined]".toByteArray(Charsets.UTF_8)).single()
        assertEquals(large, decoded)
        assertEquals(large.id.value, JSONObject(joined.toString()).getString("id"))
    }
}
