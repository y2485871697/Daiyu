package app.daiyu.android.context

import app.daiyu.android.domain.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ArchiveVideoCodecTest {
    private val row = Message(MessageId("video-user"), ConversationId("c"), RunId("r"),
        Message.USER_ROLE, listOf(MessageBlock.Text("text", "original")), RunStatus.COMPLETED)
    private val owner = app.daiyu.android.media.video.MessageVideoOwner("c", "video-user")
    private val input = app.daiyu.android.model.videos.MessageVideoInput(owner, listOf(
        app.daiyu.android.media.video.MessageVideoReference(owner, "12345678-1234-1234-1234-123456789abc",
            "video/mp4", 987654, "ab".repeat(32), 1000, 32, 24)))
    private val sidecar = app.daiyu.android.storage.MessageVideoInputCodec.encode(row, listOf(input))

    @Test fun versionThreeRoundTripsSidecarsAndVersionTwoRemainsCompatible() {
        val bytes = ArchiveCodec.encodeDocument(listOf(row), 1, mapOf(row.id.value to sidecar))
        assertEquals(3, JSONObject(String(bytes, Charsets.UTF_8)).getInt("version"))
        val decoded = ArchiveCodec.decodeDocument(bytes)
        assertEquals(listOf(row), decoded.messages)
        assertEquals(1, decoded.logicalPrefixCount)
        assertEquals(mapOf(row.id.value to sidecar), decoded.videoSidecars)
        assertArrayEquals(bytes, ArchiveCodec.encodeDocument(decoded.messages, 1, decoded.videoSidecars))
        val legacy = ArchiveCodec.decodeDocument(ArchiveCodec.encodeDocument(listOf(row), 1))
        assertEquals(listOf(row), legacy.messages)
        assertTrue(legacy.videoSidecars.isEmpty())
        assertEquals(listOf(row), ArchiveCodec.decode(ArchiveCodec.encode(listOf(row))))
    }

    @Test fun sidecarsCannotMoveToAnotherOwnerOrHideMalformedMetadata() {
        val bytes = ArchiveCodec.encodeDocument(listOf(row), 1, mapOf(row.id.value to sidecar))
        for (invalid in listOf(mapOf("missing-owner" to sidecar), mapOf(row.id.value to "{}"),
            mapOf(row.id.value to sidecar.replace("video-user", "forged-owner")))) {
            assertThrows(Exception::class.java) { ArchiveCodec.encodeDocument(listOf(row), 1, invalid) }
            val wire = JSONObject(String(bytes, Charsets.UTF_8)).put("video_sidecars", JSONObject(invalid))
            assertThrows(Exception::class.java) { ArchiveCodec.decodeDocument(wire.toString().toByteArray(Charsets.UTF_8)) }
        }
        val missing = JSONObject(String(bytes, Charsets.UTF_8)).apply { remove("video_sidecars") }
        assertThrows(Exception::class.java) { ArchiveCodec.decodeDocument(missing.toString().toByteArray(Charsets.UTF_8)) }
    }
}
