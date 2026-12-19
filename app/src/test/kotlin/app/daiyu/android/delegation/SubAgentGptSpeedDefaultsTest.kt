package app.daiyu.android.delegation

import app.daiyu.android.model.GptSpeedMode
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SubAgentGptSpeedDefaultsTest {
    private val profile = SubAgentProfile("id", "Worker", providerId = "p", modelId = "a", reasoning = ReasoningEffort.HIGH)

    @Test fun onlyCurrentOverrideMigratesAndOldHistoryIsNotRewritten() {
        val legacy = profile.toJson().apply {
            remove("gpt_speed")
            put("gpt_speed_memory", JSONArray("""[{"provider":"p","model":"b","speed":"FAST"},{"provider":"p","model":"a","speed":"NORMAL"}]"""))
            put("reasoning_memory", JSONArray("""[{"provider":"p","model":"b","reasoning":"low"}]"""))
        }
        val migrated = SubAgentProfile.fromJson(legacy)
        assertEquals(profile.copy(gptSpeed = GptSpeedMode.NORMAL), migrated)
        assertFalse(migrated.toJson().has("gpt_speed_memory"))
        assertEquals(0, migrated.toJson().getJSONArray("reasoning_memory").length())
        assertNull(SubAgentProfile.fromJson(legacy.put("provider", "other")).gptSpeed)
    }

    @Test fun explicitSpeedIsProfileLocalAndNullRemainsInherited() {
        for (speed in GptSpeedMode.entries) {
            val explicit = profile.copy(gptSpeed = speed)
            assertEquals(explicit, SubAgentProfile.fromJson(explicit.toJson()))
            assertEquals(speed, SubAgentProfile.fromJson(profile.toJson()).gptSpeedForModel(fallback = speed))
            for (fallback in GptSpeedMode.entries) assertEquals(speed, explicit.copy(modelId = "b").gptSpeedForModel(fallback))
        }
        assertThrows(IllegalArgumentException::class.java) { SubAgentProfile.fromJson(profile.toJson().put("gpt_speed", "bad")) }
    }

    @Test fun legacyBackupSpeedStillRequiresKnownModeAndBooleanInheritance() {
        val legacy = JSONObject("""{"version":1,"models":[{"provider":"p","model":"a","enabled":true,"role":"review","tier":"","reasoning":"high","image_resolution":"","gpt_speed":"FAST","api_model":null,"parallel_limit":null}]}""")
        val item = legacy.getJSONArray("models").getJSONObject(0)
        SubAgentModelDefaults.validate(legacy.toString())
        item.put("gpt_speed_inherited", "false")
        assertThrows(IllegalArgumentException::class.java) { SubAgentModelDefaults.validate(legacy.toString()) }
        item.put("gpt_speed_inherited", true).put("gpt_speed", "invalid")
        assertThrows(IllegalArgumentException::class.java) { SubAgentModelDefaults.validate(legacy.toString()) }
    }
}
