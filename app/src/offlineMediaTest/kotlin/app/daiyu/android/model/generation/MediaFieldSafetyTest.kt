package app.daiyu.android.model.generation

import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject

class MediaFieldSafetyTest {
    @Test fun cannotReplaceProtocolFieldsOrRouteRequests() {
        for (path in listOf("n", "tools.x", "prompt", "model", "auth.key", "a.callback_url", "messages.0", "a..x", "a.b.c.d.e.f.g", "proxy", "num_images", "stream", "apiKey", "extra_body.x"))
            assertTrue(path,runCatching { PublisherField(path,"string") }.isFailure)
        assertTrue(runCatching { PublisherField("frame","array") }.isFailure)
    }
    @Test fun overlappingLocationsAreAlwaysInvalid() {
        for (path in listOf("canvas", "canvas.frame")) assertTrue(runCatching {
            PublisherShape(mapOf("ratio" to PublisherField(path,"string"), "resolution" to PublisherField("canvas","string")))
        }.isFailure)
    }
    @Test fun otherSettingsPreservedAndConflictsNeverOverwritten() {
        val placement = MediaPlacement(mapOf("a.b.c" to 7))
        val original = JSONObject("""{"a":{"b":{"c":8}}}""")
        assertTrue(runCatching { placement.write(original) }.isFailure)
        assertEquals(8,original.getJSONObject("a").getJSONObject("b").get("c"))
        val target = JSONObject("""{"a":{"z":4}}""")
        placement.write(target)
        assertEquals(4,target.getJSONObject("a").get("z"))
        assertEquals(7,target.getJSONObject("a").getJSONObject("b").get("c"))
    }
}
