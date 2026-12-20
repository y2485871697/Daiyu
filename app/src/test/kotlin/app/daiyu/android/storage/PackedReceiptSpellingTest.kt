package app.daiyu.android.storage

import app.daiyu.android.context.SharedReceiptProtocol
import app.daiyu.android.domain.*
import org.junit.Assert.*
import org.junit.Test

// Independent correctness fixtures; changing these must not change the pressure corpus.
class PackedReceiptSpellingTest {
    @Test fun packedProtocolRestoresExactEnvelopeAndEscapesWithoutAliasingTheLoan() {
        fun rebuild(text: String, extra: String): Pair<String, String> {
            val tool = MessageBlock.Tool(ToolInvocation(ToolCallId("tool"), "screen", "{}"), text)
            val escaped = text.replace("\\", "\\\\").replace("\"", "\\\"").replace("/", "\\/")
            val raw = "{\"output\":\"$escaped\",\"extra\":\"$extra\"}"
            val items = listOf("call", raw)
            val part = MessageHistorySegment(MessageId("m"), "assistant", listOf(tool), items, createdAt = 4L)
            val row = Message(part.messageId, ConversationId("c"), RunId("r"), "assistant", part.blocks, RunStatus.COMPLETED,
                protocolItems = items, historySegments = listOf(part), createdAt = 4L)
            val compact = SharedReceiptProtocol.compact(row)
            val packed = checkNotNull((compact.protocolItems as SharedReceiptProtocol).packed(compact, PackedSqlBytes.Encoder()))
            val view = packed.protocolItems as SharedReceiptProtocol
            val decoded = view.reconstructed()
            assertEquals(raw, decoded)
            assertEquals(raw, (packed.historySegments.single().protocolItems as SharedReceiptProtocol).reconstructed())
            assertSame((packed.blocks.single() as MessageBlock.Tool).result,
                (packed.historySegments.single().blocks.single() as MessageBlock.Tool).result)
            return raw to decoded
        }
        val first = rebuild("\"\\/" + "a".repeat(600000) + "/", "edge")
        rebuild("b".repeat(600000), "no escapes")
        rebuild(("c".repeat(130) + "\\\"/").repeat(4200), "dense")
        rebuild("d".repeat(600000) + "中🙂/", "tail")
        rebuild("e".repeat(600000), "界🙂")
        assertEquals(first.first, first.second)
    }

    @Test fun restoreAtLeavesBothSidesUntouchedForFoldedAndDeflatedData() {
        val encoder = PackedSqlBytes.Encoder()
        for (fold in listOf(false, true)) {
            val raw = ByteArray(600_017) { if (fold) 71.toByte() else (it % 131).toByte() }
            val packed = checkNotNull(encoder.pack(raw, 128 * 1024))
            assertEquals(!fold, packed.deflated)
            val target = ByteArray(raw.size + 307) { 97 }
            val expected = target.copyOf()
            raw.copyInto(expected, 203)
            packed.restoreAt(target, 203)
            assertArrayEquals(expected, target)
            assertTrue(runCatching { packed.restoreAt(target, 308) }.isFailure)
            assertTrue(runCatching { packed.restoreAt(target, -1) }.isFailure)
            assertArrayEquals(expected, target)
        }
    }
}
