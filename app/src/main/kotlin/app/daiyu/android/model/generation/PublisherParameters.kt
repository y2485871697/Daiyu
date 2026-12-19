package app.daiyu.android.model.generation

/** Adopt the publisher's parameter names on the configured chat transport. This never
 * selects a different host or claims that a relay enforces the selected values. */
internal object PublisherParameters {
    private const val LABEL = "按原厂格式发送，未实测中转兼容性"
    fun resolve(t: MediaTarget, o: MediaOption, example: PublisherShape?,
        policy: MediaDocumentPolicy = MediaDocumentPolicy()): MediaPlacement? {
        fun root(vararg entries: Pair<String, Any>) = MediaPlacement("", mapOf(*entries), LABEL)
        val follows = o.ratio == MediaOption.FOLLOW_IMAGE
        val duration = o.duration
        val catalog = MediaDocumentCatalog.entries.singleOrNull { it.matches(t.model, t.video) }
        return when {
            HappyWan.matches(t) -> HappyWan.placement(t, o, policy)
            ArkParameters.matches(t) -> if (t.video) {
                root("ratio" to if (follows) "adaptive" else o.ratio, "resolution" to o.resolution.lowercase(),
                    "duration" to requireNotNull(duration))
            } else root("size" to requireNotNull(o.size))
            catalog == MediaDocumentCatalog.X_VIDEO -> {
                // Omit the field only when the document actually selected input geometry.
                require(!follows || t.hasImage)
                MediaPlacement("", buildMap<String, Any> {
                    if (!follows) put("aspect_ratio", o.ratio)
                    put("resolution", o.resolution); put("duration", requireNotNull(duration))
                }, LABEL)
            }
            catalog == MediaDocumentCatalog.X_IMAGE -> root("aspect_ratio" to o.ratio, "resolution" to o.resolution)
            catalog == MediaDocumentCatalog.GEMINI -> MediaPlacement("generationConfig.imageConfig",
                mapOf("aspectRatio" to o.ratio, "imageSize" to o.resolution), LABEL)
            catalog == MediaDocumentCatalog.VEO -> MediaPlacement("parameters", mapOf("aspectRatio" to o.ratio,
                "resolution" to o.resolution.lowercase(), "durationSeconds" to requireNotNull(duration)), LABEL)
            catalog == MediaDocumentCatalog.GPT_IMAGE -> root("size" to requireNotNull(o.size))
            catalog == MediaDocumentCatalog.RUNWAY && o.ratio.replace(':','x') == o.resolution ->
                if (duration == null) root("ratio" to o.ratio) else root("ratio" to o.ratio, "duration" to duration)
            !t.video && catalog == MediaDocumentCatalog.MINIMAX -> root("aspect_ratio" to o.ratio, "area" to o.resolution)
            else -> example?.bind(o)
        }
    }

    private fun PublisherShape.bind(o: MediaOption): MediaPlacement? {
        if (path !in MediaFields.containers) return null
        val keys = types.keys
        val values = linkedMapOf<String, Any>()
        if ("size" in keys) values["size"] = o.size ?: return null
        val ratio = keys.intersect(MediaFields.ratios).singleOrNull()
        val res = keys.intersect(MediaFields.resolutions + "mode").singleOrNull()
        if (o.ratio == MediaOption.FOLLOW_IMAGE) {
            if (ratio != null || "size" in keys) return null
        } else if (ratio != null) values[ratio] = o.ratio else if ("size" !in keys) return null
        if (res != null) {
            values[res] = if (tiers.isEmpty() && res != "mode") o.resolution else tiers[o.resolution] ?: return null
        } else if ("size" !in keys) return null
        o.duration?.let { seconds ->
            val field = keys.intersect(MediaFields.durations).singleOrNull() ?: return null
            values[field] = if (types[field] == "integer") seconds else seconds.toString()
        }
        if (values.keys != keys || values.any { (k,v) -> types[k] != if (v is Int) "integer" else "string" }) return null
        return MediaPlacement(path, values, LABEL)
    }
}
