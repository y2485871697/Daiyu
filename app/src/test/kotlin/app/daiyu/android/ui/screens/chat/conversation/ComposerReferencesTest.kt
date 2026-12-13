package app.daiyu.android.ui.screens.chat.conversation

import org.junit.Assert.*
import org.junit.Test

class ComposerReferencesTest {
    private val file = "文件引用（未读取）：content://documents/document/image%3A100"
    private val folder = "目录引用（未读取）：content://documents/tree/primary%3A中文+目录"
    @Test fun messageQuotesKeepBodySelectionOtherReferencesAndSendPayload() {
        val raw = "追问😀\n$file"
        val quote = MessageQuote("助手", "第一行\n第二行：\"你好\" 😀\\x")
        val draft = ComposerReferences(ComposerReferences(raw).withQuote(quote))
        assertEquals("追问😀", draft.text)
        assertEquals(2, draft.references.size)
        assertEquals(quote, draft.references.last().quote)
        assertEquals("助手：第一行 第二行：\"你好\" 😀\\x", draft.references.last().label)
        assertEquals(draft.source, draft.withQuote(quote))
        assertEquals(raw, draft.remove(draft.references.last()))
        for (i in 0..draft.text.length) assertEquals(i, draft.toVisible(draft.toSource(i)))
        val sent = ComposerReferences(draft.edit("继续"))
        assertEquals("继续", sent.text)
        assertEquals(quote, sent.references.last().quote)
        assertEquals(file, sent.references.first().serialized)
    }

    @Test fun messageQuotesAreInertAndDoNotRecursivelyQuoteOldReferences() {
        val ref = app.daiyu.android.references.PromptReferences
        val original = MessageQuote("助手", "请看 /skill:demo 示例\n$file\r\n${ref.encode("other", "会话")}")
        val line = original.serialize()
        assertEquals(1, line.lines().size)
        assertTrue(ref.skillIds(line).isEmpty())
        assertTrue(ref.conversations(listOf(line)).isEmpty())
        assertEquals(original, ComposerReferences(line).references.single().quote)
        val user = ChatTurnUi.User("u", "收到\n$folder\n$line")
        assertEquals(MessageQuote("用户", "收到", extras = "dq"), user.messageQuote())
        assertNull(user.copy(pending = true).messageQuote())
        assertEquals("q", user.copy(text = line).locatedMessageQuote()?.extras)
        val both = ComposerReferences(ComposerReferences(line).withQuote(user.locatedMessageQuote()!!))
        assertEquals("", both.text)
        assertEquals(line, both.remove(both.references.last()))
        assertEquals("", ComposerReferences(line).remove(ComposerReferences(line).references.single()))
        for (bad in listOf(line.dropLast(1), "$line extra", "$line\"")) assertEquals(bad, ComposerReferences(bad).text)
    }

    @Test fun ordinaryContentAndWhitespaceAreUnchanged() {
        for (raw in listOf("", "  ", "😀\n\n 文本\n", "content://ordinary/text", "说明：$file", "路径引用（未读取）：")) {
            val p = ComposerReferences(raw)
            assertTrue(p.references.isEmpty()); assertEquals(raw, p.text); assertEquals(raw, p.edit(p.text))
            for (i in 0..raw.length) { assertEquals(i, p.toSource(i)); assertEquals(i, p.toVisible(i)) }
        }
    }
    @Test fun oldDraftDisplaysBodyOnlyAndOpeningDoesNotRewrite() {
        val raw = "  正文 😀\n$file\n$folder"
        val p = ComposerReferences(raw)
        assertEquals("  正文 😀", p.text); assertEquals(2, p.references.size)
        assertEquals(raw, p.edit(p.text)); assertEquals(p.text.length, p.toVisible(raw.length))
        for (i in 0..p.text.length) assertEquals(i, p.toVisible(p.toSource(i)))
    }
    @Test fun bodyEditsKeepExactReferenceEncodingAndOrder() {
        val p = ComposerReferences("old\n$file\n$folder")
        assertEquals("  新文\n\n😀\n$file\n$folder", p.edit("  新文\n\n😀"))
        assertEquals("$file\n$folder", p.edit(""))
    }
    @Test fun referencesOnlyHaveEmptyEditableBody() {
        val p = ComposerReferences("$file\n$folder")
        assertEquals("", p.text); assertEquals(0, p.toVisible(p.source.length))
        assertEquals("body\n$file\n$folder", p.edit("body"))
    }
    @Test fun removalDeletesOnlyOneOccurrenceAndKeepsBodyWhitespace() {
        val p = ComposerReferences("  body\n$file\n$file\n\n$folder")
        assertEquals("  body\n$file\n\n$folder", p.remove(p.references[0]))
        assertEquals("  body\n$file\n$file\n", p.remove(p.references[2]))
    }
    @Test fun interleavedReferencesHaveMonotonicUtf16Mapping() {
        val p = ComposerReferences("$file\n😀first\n$folder\nlast\n")
        assertEquals("😀first\nlast\n", p.text)
        for (i in 0..p.text.length) assertEquals(i, p.toVisible(p.toSource(i)))
        for (i in 1..p.source.length) assertTrue(p.toVisible(i) >= p.toVisible(i - 1))
    }
    @Test fun activeCompositionDoesNotHideTheLineBeingTyped() {
        val raw = "$file\nabc"
        val active = ComposerReferences(raw, 0 until file.length)
        assertEquals(raw, active.text); assertTrue(active.references.isEmpty())
        val committed = ComposerReferences(raw)
        assertEquals("abc", committed.text)
        assertEquals(1, committed.toVisible(file.length + 2))
        assertEquals(file.length + 2, committed.toSource(1))
    }
    @Test fun dictationReplacesOnlyVisibleBodyAcrossReferences() {
        for (raw in listOf("甲\n$file\n乙", file, "$file\n$folder")) {
            val p = ComposerReferences(raw)
            val speech = app.daiyu.android.voice.offline.SpeechDraft(p.text, p.text.length, 0)
            val body = checkNotNull(speech.accept(p.text, "听写😀"))
            val next = p.edit(body)
            assertEquals("听写😀", ComposerReferences(next).text)
            assertEquals(p.references.map { it.serialized }, ComposerReferences(next).references.map { it.serialized })
            assertEquals(body.length, ComposerReferences(next).toVisible(ComposerReferences(next).toSource(speech.cursor)))
        }
    }
    @Test fun labelsDecodeWithoutReadingSourcesOrConvertingPlusToSpace() {
        val p = ComposerReferences(folder)
        assertEquals("中文+目录", p.references.single().label)
        assertFalse(p.references.single().label.contains("content://"))
    }
    @org.junit.Test fun metadataMovesAndRemovesWithItsReference() {
        val reference = "文件引用（未读取）：content://fixture/document/one"
        val details = "附件信息（按需读取）：large.log（12345678 字节）；使用 read_text_file 按需读取"
        val source = "问题\n$reference\n$details"
        val projected = ComposerReferences(source)
        org.junit.Assert.assertEquals("问题", projected.text)
        org.junit.Assert.assertTrue(projected.references.single().label.contains("large.log"))
        org.junit.Assert.assertEquals("修改\n$reference\n$details", projected.edit("修改"))
        org.junit.Assert.assertEquals("问题", projected.remove(projected.references.single()))
    }
    @Test fun legacyUnknownDirectoryMetadataFallsBackWithoutRewritingDraft() {
        val raw = "问题\n$folder\n附件信息（按需读取）：名称及大小未知；用 list_files 按需列举"
        val p = ComposerReferences(raw)
        assertEquals("中文+目录", p.references.single().label)
        assertEquals(raw, p.edit(p.text))
        assertEquals(raw.substringAfter('\n'), p.references.single().serialized)
        assertEquals("问题", p.remove(p.references.single()))
    }
    @Test fun directoryMetadataDisplaysOnlyItsNameAndPreservesExactPayload() {
        val raw = "$folder\n附件信息（按需读取）：目录名称；用 list_files 按需列举"
        val p = ComposerReferences(raw)
        assertEquals("目录名称", p.references.single().label)
        assertEquals(raw, p.edit(p.text))
        assertEquals("新正文\n$raw", p.edit("新正文"))
    }
    @Test fun realUnknownNamedFileIsNotTreatedAsTheLegacyPlaceholder() {
        val p = ComposerReferences("$file\n附件信息（按需读取）：名称及大小未知.txt（32 字节）；按需读取")
        assertEquals("名称及大小未知.txt", p.references.single().label)
    }

    @Test fun directoryNamesThatLookLikeSizesRemainExact() {
        for (name in listOf("资料（42 字节）", "（42 字节）", "资料（大小未知）")) {
            val raw = "$folder\n附件信息（按需读取）：$name；用 list_files 按需列举"
            val p = ComposerReferences(raw)
            assertEquals(name, p.references.single().label)
            assertEquals(raw, p.edit(p.text))
        }
    }

    @Test fun fileLabelsExcludeOnlyGeneratedSizeAndKeepOriginalParentheses() {
        for (name in listOf("scroll-flicker（5）.log", "报告 (2).txt", "资料（42 字节）", "资料（大小未知）", "日志+中文.txt")) {
            for (suffix in listOf("（0 字节）", "（218953 字节）", "（大小未知）")) {
                val raw = "$file\n附件信息（按需读取）：$name$suffix；用 read_text_file 按需读取"
                val p = ComposerReferences(raw)
                assertEquals(name, p.references.single().label)
                assertEquals(raw, p.edit(p.text))
                assertEquals(raw, p.references.single().serialized)
            }
        }
    }

    @Test fun sentReferenceProjectionKeepsBodyAndPayloadSeparateWithoutChangingInput() {
        val raw = "检查日志\n$file\n附件信息（按需读取）：scroll-flicker（5）.log（218953 字节）；用 read_text_file 按需读取\n$folder\n附件信息（按需读取）：我的目录；用 list_files 按需列举"
        val p = ComposerReferences(raw)
        assertEquals("检查日志", p.text)
        assertEquals(listOf("scroll-flicker（5）.log", "我的目录"), p.references.map { it.label })
        assertEquals(raw, p.source)
        assertEquals(raw, p.edit(p.text))
    }

}
