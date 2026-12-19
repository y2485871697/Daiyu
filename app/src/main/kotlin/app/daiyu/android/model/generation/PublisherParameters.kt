package app.daiyu.android.model.generation

/** Only values derived from the selected option enter the configured transport. */
internal object PublisherParameters {
    fun resolve(t: MediaTarget, o: MediaOption, shape: PublisherShape): MediaPlacement {
        val follows = o.ratio == MediaOption.FOLLOW_IMAGE
        require(!follows || t.hasImage)
        require(("duration" in shape.fields) == t.video)
        require("size" in shape.fields || "ratio" in shape.fields || follows || (t.hasImage && o.ratio.isEmpty()))
        if (o.ratio.isEmpty()) require(t.hasImage && "ratio" !in shape.fields && "size" !in shape.fields)
        val values = shape.fields.map { (role, field) ->
            val value: Any = when (role) {
                "ratio" -> if (shape.ratioCodes.isNotEmpty()) shape.ratioCodes.getValue(o.ratio) else o.ratio.also { require(!follows) }
                "resolution" -> if (shape.tiers.isEmpty()) o.resolution else shape.tiers.getValue(o.resolution)
                "size" -> requireNotNull(o.size)
                "duration" -> requireNotNull(o.duration).let { if (field.type == "integer") it else it.toString() }
                else -> error("unknown role")
            }
            field.path to value
        }.toMap()
        return MediaPlacement(values)
    }
}
