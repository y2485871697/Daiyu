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

    @Test fun adjacentValidatedLeavesKeepOnlyExactAliasesAndNeverLendProofs() {
        val encoder = PackedSqlBytes.Encoder()
        val result = "a".repeat(600_000) + "/"
        val output = "{\"output\":\"$result\"}"
        fun pack(id: String, prior: Message? = null, raw: String = output, text: String = result,
            owner: String = "one"): Message {
            val tool = MessageBlock.Tool(ToolInvocation(ToolCallId(id), "screen", "{}"), text)
            val items = listOf("call-$id", raw)
            val part = MessageHistorySegment(MessageId(id), "assistant", listOf(tool), items, createdAt = 4L)
            val row = Message(part.messageId, ConversationId(owner), RunId("run-$id"), "assistant", part.blocks,
                RunStatus.COMPLETED, protocolItems = items, historySegments = listOf(part), createdAt = 4L)
            val compact = SharedReceiptProtocol.compact(row)
            return checkNotNull((compact.protocolItems as SharedReceiptProtocol).packed(compact, encoder, prior)).also {
                assertEquals(row, it)
                assertEquals(raw, (it.protocolItems as SharedReceiptProtocol).reconstructed())
            }
        }
        val first = pack("first")
        val next = pack("next", first)
        val original = first.protocolItems as SharedReceiptProtocol
        val repeated = next.protocolItems as SharedReceiptProtocol
        assertTrue(original.sharesPackedBody(repeated) && original.sharesPackedOutput(repeated))
        assertNotSame(original, repeated)
        assertNotSame(next.blocks, first.blocks)
        assertNotSame(next.historySegments.single().protocolItems, repeated)
        val receipt = ScreenHistoryReceiptReuse()
        assertTrue(receipt.validate(first.protocolItems, first.blocks, 1) { true })
        val rebound = checkNotNull(receipt.compactCopy(first.historySegments.single()))
        assertFalse(rebound.provesSecond(next.historySegments.single()))
        assertNull(receipt.compactCopy(next.historySegments.single()))
        val escaped = pack("slash", next, output.replace("/", "\\/")).protocolItems as SharedReceiptProtocol
        assertTrue(repeated.sharesPackedBody(escaped))
        assertFalse(repeated.sharesPackedOutput(escaped))
        val copied = pack("copy", next, String(output.toCharArray())).protocolItems as SharedReceiptProtocol
        assertFalse(repeated.sharesPackedOutput(copied))
        for (unrelated in listOf(pack("foreign", next, owner = "two"),
            pack("distinct", next, text = String(result.toCharArray())),
            pack("different", next, output.replaceFirst('a','b'), result.replaceFirst('a','b')))) {
            val other = unrelated.protocolItems as SharedReceiptProtocol
            assertFalse(repeated.sharesPackedBody(other) || repeated.sharesPackedOutput(other))
        }
    }
}
