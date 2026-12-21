package app.daiyu.android.model.generation

import org.json.JSONArray
import org.json.JSONObject

/** A research submission may quote an enum verbatim instead of translating it into
 * display labels. This form carries its own wire strings, not a guessed mapping.
 * Reject partial translations, ambiguous evidence and collisions. Ordinary capability
 * decoding, persisted data, arbitrary codes, pixels and combination checks stay strict. */
internal object MediaLiteralTiers {
    fun prepare(t: MediaTarget, root: JSONObject, cited: MediaPublicGuide?, all: String) {
        val resolutions = root.optJSONObject("parameters")?.optJSONArray("resolutions") ?: return
        val count = resolutions.length()
        if (count !in 1..32) return
        val raw = List(count) { resolutions.get(it) as String }
        if (raw.all { MediaCapabilityRules.resolutionSyntax.matches(it) }) return
        val binding = root.getJSONObject("binding")
        val fields = binding.getJSONObject("fields")
        require(!fields.has("size") && !binding.has("tiers"))
        val field = fields.getJSONObject("resolution")
        require(field.opt("type") == "string")
        val path = PublisherField(field.get("path") as String,"string")
        val tokens = MediaCapabilityRules.tierSpellings(all,includeCanonical=true)
        val labels = tokens.entries.associate { it.value to it.key }
        // All codes must be whole, uniquely spelled tokens AND attributable to the
        // cited request field. This scan alone never establishes field membership.
        require(raw.distinct().size == count && raw.all { it in labels })
        val display = raw.associateWith { labels.getValue(it) }
        requireNotNull(cited).checkLiteralTiers(t,path,raw.toSet())
        fun translated(values: JSONArray): JSONArray {
            require(values.length() in 1..count)
            return JSONArray(List(values.length()) { display.getValue(values.get(it) as String) })
        }
        root.getJSONObject("parameters").put("resolutions",translated(resolutions))
        if (root.has("allow")) {
            val groups = root.getJSONArray("allow")
            require(groups.length() in 1..120)
            for (i in 0 until groups.length()) {
                val group = groups.getJSONObject(i)
                require(!group.has("size"))
                group.put("resolutions",translated(group.getJSONArray("resolutions")))
            }
        }
        root.optJSONObject("defaults")?.let {
            if (it.has("resolution")) it.put("resolution",display.getValue(it.get("resolution") as String))
        }
        binding.put("tiers",JSONObject(display.entries.associate { it.value to it.key }))
    }
}
