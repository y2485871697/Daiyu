package app.daiyu.android.model.generation

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class GrokImageProfileRetainedTest {
    private val empty = ImageGenerationOptions()
    @Test fun oldExplicitProfileUsesTheSameParametersAsEveryOtherModel() {
        val config = JSONObject("""{"daiyu_image_config":{"profile":"grok_verified_size"}}""")
        for (explicit in listOf(empty, ImageGenerationOptions(size="4096x4096"),
            ImageGenerationOptions(aspectRatio="4:3", resolution="low"))) {
            val legacy = ImageRequestParameters.prepare(config, empty, explicit)
            val ordinary = ImageRequestParameters.prepare(JSONObject(), empty, explicit)
            assertEquals(ordinary.options, legacy.options)
            assertEquals(ordinary.body.toString(), legacy.body.toString())
            assertNull(legacy.expectedSize)
            assertFalse(legacy.body.has("daiyu_image_config"))
        }
        assertFalse(ImageRequestParameters.prepare(config, empty, empty).body.has("size"))
        assertTrue(runCatching { ImageRequestParameters.prepare(JSONObject("""{"daiyu_image_config":1}"""), empty, empty) }.isFailure)
    }
    @Test fun chineseAndEnglishTiersNormalizeButLiteralWordsDoNot() {
        for ((text,value) in listOf("低" to "low","中" to "medium","高" to "high","超高" to "ultra")) {
            assertEquals(value, ImagePromptOptions.parse("生成一张${text}分辨率、9:16的猫").options.resolution)
            assertEquals(value, ImagePromptOptions.parse("画猫，分辨率设置为$text").options.resolution)
            assertEquals(value, ImagePromptOptions.parse("a cat, $value resolution").options.resolution)
        }
        assertNull(ImagePromptOptions.parse("画一个高个子和中年人").options.resolution)
        assertNull(ImagePromptOptions.parse("海报写着“高分辨率”").options.resolution)
        assertEquals("ultra", ImagePromptOptions.parse("不要高分辨率，改成超高分辨率，9:16").options.resolution)
        assertEquals("high", ImageGenerationOptions.fromJson(JSONObject("""{"resolution":"2K"}""")).resolution)
    }
}
