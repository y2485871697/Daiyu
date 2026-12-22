package app.daiyu.android.model.generation

import app.daiyu.android.domain.*
import app.daiyu.android.model.ResponsesImageOutput
import app.daiyu.android.model.ResponsesStream
import app.daiyu.android.references.MessageQuote
import org.junit.Assert.*
import org.junit.Test

class MediaRegistryResultTest {
    @Test fun choiceIsScopedToTheAcceptedAssistantAndKind() {
        val registry = MediaResultRegistry()
        val reply = Message(MessageId("a"), ConversationId("c"), RunId("r"), "assistant", emptyList(), RunStatus.RUNNING)
        val target = MediaTarget("model", "host", "protocol", true, false, "key")
        val choice = MediaOption("16:9", "720p", 4)
        val key = MessageQuote.turnKey("c", "r", "a", 0)
        assertNull(registry.option(key, true))
        registry.accepted(reply, MediaSelection(target, choice))
        registry.accepted(reply.copy(id = MessageId("b")), MediaSelection(target, choice.copy(duration = 8)))
        assertEquals(choice, registry.option(key, true))
        assertNull(registry.option(key, false))
        assertNull(registry.option(MessageQuote.turnKey("c", "other", "a", 0), true))
        assertNull(registry.option(MessageQuote.turnKey("other", "r", "a", 0), true))
    }

    @Test fun presetsVerifyGeometryNotTheTemporaryToolCanvas() {
        val fields = requireNotNull(RegistryFields.read(mapOf("image_size" to org.json.JSONObject(
            """{"type":"enum","enum":["portrait_16_9","landscape_16_9","square","square_hd"]}""")),false))
        fun option(label: String) = requireNotNull(fields.choice(null,label,null))
        val portrait = option("竖版 9:16")
        assertNull(portrait.size)
        assertEquals("与所选参数不符：画幅 9:16，实际 2880×2880",portrait.resultWarning(2880,2880,null))
        assertNull(portrait.resultWarning(1080,1920,0))
        assertNull(portrait.resultWarning(1920,1080,90))
        assertNull(portrait.resultWarning(1920,1080,null))
        assertNull(portrait.resultWarning(0,0,0))
        assertNotNull(portrait.resultWarning(1920,1080,0))
        assertNull(option("横版 16:9").resultWarning(1366,768,0))
        for (label in listOf("高清正方形","正方形")) {
            assertNull(option(label).resultWarning(2880,2880,null))
            assertNotNull(option(label).resultWarning(1920,1080,null))
        }
        assertNull(ImagePreset.parse("portrait_9_16"))
        assertThrows(IllegalArgumentException::class.java) { requireNotNull(ImagePreset.parse("landscape_4_1")).canvas() }
    }

    @Test fun fixedSizesRespectRotationAndUnknownOrientation() {
        val option = MediaOption("3:2", "1536x1024", size = "1536x1024")
        assertNull(option.resultWarning(1024, 1536, 270))
        assertNull(option.resultWarning(1024, 1536, null))
        assertNotNull(option.resultWarning(1024, 1536, 180))
        assertTrue(option.resultWarning(768, 512, 0)!!.contains("768×512"))
    }

    @Test fun onlyProvenAxesWarnAndTimeHasAnInclusiveTolerance() {
        val option = MediaOption("9:16", "720p", 4)
        assertNull(option.resultWarning(1280, 720, 90, 3500))
        assertNull(option.resultWarning(720, 1280, 0, 4500))
        assertNull(option.resultWarning(0, 0, null, 0))
        assertTrue(option.resultWarning(1280, 720, 0, 4000)!!.contains("画幅"))
        assertTrue(option.resultWarning(1080, 1920, 0, 4000)!!.contains("720p"))
        assertTrue(option.resultWarning(0, 0, null, 6000)!!.contains("时长"))
        assertNull(MediaOption(MediaOption.FOLLOW_IMAGE, "2K").resultWarning(800, 600, 0))
        assertNull(MediaOption("16:9", "").resultWarning(1366, 768, 0))
        assertNotNull(MediaOption("16:9", "").resultWarning(768, 768, 0))
        assertNull(MediaOption("", "", 4).resultWarning(720, 1280, null, 4000))
    }

    @Test fun unavailableOptionalImageDoesNotDiscardText() {
        val item = """{"type":"image_generation_call","id":"img","status":"completed","result":"AQI="}"""
        val text = """{"type":"message","id":"msg","role":"assistant","content":[{"type":"output_text","text":"hello"}]}"""
        val frames = """data: {"type":"response.completed","response":{"status":"completed","output":[$item,$text]}}""" + "\n\n"
        val output = ResponsesImageOutput(hosted = false) { error("cache unavailable") }
        val events = mutableListOf<ModelEvent>()
        ResponsesStream.readBuffered(frames.reader().buffered(), { false }, { events.add(it) }, imageOutput = output)
        assertEquals(ModelEvent.TextFinal("msg", "hello"), events.filterIsInstance<ModelEvent.TextFinal>().single())
    }

    @Test fun passiveImageReceiptPublishesOnceAndKeepsBytesOutOfHistory() {
        val item = """{"type":"image_generation_call","id":"img","status":"completed","result":"AQI="}"""
        val frames = """data: {"type":"response.output_item.done","item":$item}""" + "\n\n" +
            """data: {"type":"response.completed","response":{"status":"completed","output":[$item]}}""" + "\n\n"
        var published = 0
        val output = ResponsesImageOutput(hosted = false) { bytes ->
            assertArrayEquals(byteArrayOf(1, 2), bytes)
            published++
            "cached"
        }
        val events = mutableListOf<ModelEvent>()
        val history = ResponsesStream.readBuffered(frames.reader().buffered(), { false }, { events.add(it) }, imageOutput = output)
        assertEquals(1, published)
        assertTrue(history.isEmpty())
        assertEquals(ModelEvent.TextFinal("cached", ResponsesImageOutput.LABEL), events.filterIsInstance<ModelEvent.TextFinal>().single())
    }
}
