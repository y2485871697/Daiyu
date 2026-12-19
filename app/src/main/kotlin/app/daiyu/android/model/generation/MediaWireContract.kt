package app.daiyu.android.model.generation

/** A document describes the locations of a small number of scalar controls. It cannot
 * supply an endpoint, request template, headers, prompts, tools or additional fields. */
internal data class PublisherField(val path: String, val type: String) {
    init {
        val segments = path.split('.')
        require(segments.size in 1..6 && segments.all { it.matches(IDENTIFIER) && !reserved(it) })
        require(type == "integer" || type == "string")
    }
    companion object {
        private val IDENTIFIER = Regex("[a-zA-Z][a-zA-Z0-9_-]{0,62}")
        private val sensitive = Regex("url|uri|callback|webhook|token|secret|credential|auth|header|password|apikey|endpoint|proxy|redirect|session|account|billing|upload|download|bucket|storage|batch|count|quantity|numimages|numvideos|numoutputs|copies|outputnumber|stream|tools?|prompt|instructions|system|function|metadata|safety|moderation|daiyu|prototype|constructor")
        private fun reserved(name: String): Boolean {
            val normalized = name.lowercase().replace("_", "").replace("-", "")
            return sensitive.containsMatchIn(normalized) || normalized in setOf("n", "model", "messages", "contents", "input",
                "user", "image", "images", "file", "data", "store", "background", "serviceTier".lowercase(), "key", "extraBody".lowercase())
        }
    }
}

internal data class PublisherShape(val fields: Map<String, PublisherField>, val tiers: Map<String, String> = emptyMap(),
    val ratioCodes: Map<String, String> = emptyMap()) {
    init {
        require(fields.isNotEmpty() && fields.keys.all { it in setOf("ratio", "resolution", "duration", "size") })
        val paths = fields.values.map { it.path }
        require(paths.distinct().size == paths.size && paths.none { p -> paths.any { it.startsWith("$p.") } })
        require(fields.all { (role, f) -> f.type == "string" || role == "duration" })
        require(if ("size" in fields) "ratio" !in fields && "resolution" !in fields else "resolution" in fields)
        for (codes in listOf(tiers, ratioCodes)) {
            require(codes.values.distinct().size == codes.size && codes.values.all { it.matches(Regex("[A-Za-z0-9][A-Za-z0-9_.:-]{0,31}")) })
        }
    }
}
