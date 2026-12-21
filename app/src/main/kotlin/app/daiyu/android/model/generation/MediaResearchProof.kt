package app.daiyu.android.model.generation

import java.security.MessageDigest
import org.json.JSONObject

/** Commit only a complete, request-scoped set of body evidence. Never concatenate search labels,
 * link text, response sections, or the agent's own words into a guide. */
internal object MediaResearchProof {
    private val operation = Regex("""(?i)\bPOST[ \t]+(/[\w./:{}-]+)""")
    private val independent = Regex("""(?i)\b(?:independently|any combination|all combinations)\b|任意组合|可自由搭配|互相独立""")
    private val denied = Regex("""(?i)\b(?:except|not|unsupported|cannot|excluding)\b|不支持|不可|除外|禁止""")
    private fun token(s: String) = Regex("""(?<![\w.+-])${Regex.escape(s)}(?![\w+-]|\.\d)""")

    fun submit(t: MediaTarget, action: JSONObject, pages: Map<Int, MediaReading>, secret: (String) -> Boolean): MediaLookupEvidence {
        val proof = action.getJSONObject("evidence")
        val ids = proof.keys().asSequence().associateWith { proof.get(it) as Int }
        val primary = pages.getValue(ids.getValue("model"))
        val selected = ids.values.distinct().map(pages::getValue)
        val name = requireNotNull(MediaPublicGuide.printedName(t))
        val guide = MediaPublicGuide.rendered(t, primary.url.toString(), primary.text, secret)
        val routes = selected.map { page -> operation.findAll(page.text).map { it.groupValues[1] }.toSet() }
        require(routes.flatten().distinct().size <= 1)
        val guides = selected.associate { page ->
            require(page.url.host == primary.url.host)
            require(page.text.isNotBlank())
            require(name.containsMatchIn(page.text))
            // A shared host or a hyperlink alone does not prove matching model, mode or API.
            val doc = MediaPublicGuide.rendered(t, page.url.toString(), page.text, secret)
            if (page != primary) require(routes.all { it.size == 1 } ||
                primary.links.any { it.url == page.url } || page.links.any { it.url == primary.url })
            page.url to doc
        }
        val root = action.getJSONObject("capability")
        require(!root.has("source") && root.has("parameters"))
        val all = selected.joinToString("\n") { it.text }
        require(all.length <= 24000)
        val resolutionPage = ids["resolution"]?.let { guides.getValue(pages.getValue(it).url) }
        MediaLiteralTiers.prepare(t,root,resolutionPage,all)
        val raw = root.remove("binding")
        root.put("source",guide.source)
        val caps = MediaCapabilities.parse(root.toString(), t)
        val shape = MediaDiscovery.binding(raw,t,caps)
        val rules = MediaCapabilityRules.read(root,t.video,t.hasImage)
        val required = shape.fields.keys + "model" + if (rules.allowed.isEmpty()) emptySet() else setOf("allow")
        require(ids.keys == required)
        val durationPage = if (t.video) guides.getValue(pages.getValue(ids.getValue("duration")).url) else null
        val tables = ids["allow"]?.let { id ->
            // Keep the declaration and the values attributable to the actual cited pages.
            val cited = pages.getValue(id)
            if (selected.any { guides.getValue(it.url).excerpt != it.text }) null
            else MediaTableEvidence.resolve(t,shape,selected,cited)
        }
        MediaPublicGuide.rendered(t,guide.source,all,secret).check(root,caps,shape,t,durationPage,tables,research=true)
        val versions = selected.associate { page ->
            val digest = MessageDigest.getInstance("SHA-256").digest(page.text.toByteArray())
            page.url to (page.url.toString() + "#" + digest.joinToString("") { "%02x".format(it) })
        }
        fun source(role: String) = pages.getValue(ids.getValue(role)).text
        for ((role, field) in shape.fields) {
            // The linked-table path already checked the exact declaration, scalar type,
            // model and units on the referenced pages. Every allowed tuple is checked below.
            if (tables != null && role in setOf("duration","size")) continue
            val body = source(role)
            val values = when (role) {
                "resolution" -> rules.parameters.resolutions.map { shape.tiers[it] ?: it }
                "ratio" -> rules.parameters.ratios.map { shape.ratioCodes[it] ?: it }
                "size" -> rules.allowed.mapNotNull { it.size }.ifEmpty { rules.parameters.resolutions }
                else -> emptyList()
            }
            // No invented types or field paths. Preserve nested JSON membership when the evidence is a request example.
            val lines = body.lineSequence().filter { token(field.path).containsMatchIn(it) }.toList()
            val example = body.contains("\"${field.path.substringAfterLast('.')}\"") &&
                field.path.split('.').all { body.contains("\"$it\"") }
            val type = if (field.type == "integer") Regex("(?i)\\b(?:int|integer)\\b|整数") else Regex("(?i)\\bstring\\b|字符串")
            if (!example && lines.none { type.containsMatchIn(it) }) MediaLookupFailure.fieldFailure(role,field,
                MediaLookupFailure.FieldGap.CITED_DECLARATION,root.has("allow"))
            if (values.any { !token(it).containsMatchIn(body) }) MediaLookupFailure.fieldFailure(role,field,
                MediaLookupFailure.FieldGap.CITED_VALUE,root.has("allow"))
            if (role == "size" && caps.fixedSizeOnly) {
                // A single wire scalar is already one complete choice. It needs its own
                // field-scoped evidence, not a guessed second axis or arbitrary page digits.
                val sizePage = guides.getValue(pages.getValue(ids.getValue(role)).url)
                require(!t.video && shape.fields.size == 1 && field.type == "string")
                sizePage.checkFixedSizes(t,field,values)
            }
        }
        if (rules.allowed.isNotEmpty()) {
            val allowPage = pages.getValue(ids.getValue("allow"))
            val examples = guides.getValue(allowPage.url).requestExamples().filter { it.opt("model") == t.model }
            // All transmitted fields must exist with the exact types and values in ONE
            // complete object on the cited page, regardless of how the JSON is wrapped.
            fun together(ratio: String, res: String, seconds: Int?, size: String?): Boolean {
                if ("size" !in shape.fields && ("resolution" !in shape.fields ||
                    (ratio.isNotEmpty() && ratio != MediaOption.FOLLOW_IMAGE && "ratio" !in shape.fields))) return false
                if (t.video && "duration" !in shape.fields) return false
                return examples.any { obj -> shape.fields.all { (role,field) ->
                    val parts = field.path.split('.')
                    var node: JSONObject? = obj
                    for (key in parts.dropLast(1)) node = node?.optJSONObject(key)
                    val expected: Any? = when (role) {
                        "resolution" -> shape.tiers[res] ?: res
                        "ratio" -> shape.ratioCodes[ratio] ?: ratio
                        "duration" -> if (field.type == "integer") seconds else seconds?.toString()
                        "size" -> size ?: res
                        else -> null
                    }
                    expected != null && node?.opt(parts.last()) == expected
                } }
            }
            val lines = source("allow").lines().filterNot { it.contains('"') && it.contains(':') }
            val freely = lines.any { independent.containsMatchIn(it) && !denied.containsMatchIn(it) }
            val restrictions = all.lineSequence().filter { denied.containsMatchIn(it) }.toList()
            val inventory = rules.parameters
            val levels = inventory.resolutions.associateWith { token(shape.tiers[it] ?: it) }
            val ratios = inventory.ratios.associateWith { token(shape.ratioCodes[it] ?: it) }
            val times = inventory.durations.associateWith { MediaPublicGuide.secondsToken(it) to token("$it") }
            // Keep membership together. Two rows for one tier must not imply their Cartesian product.
            var work = 0
            for (group in rules.allowed) {
                val axes = group.axes
                for (res in axes.resolutions) {
                    val level = levels.getValue(res)
                    val rows = lines.filter { level.containsMatchIn(it) || token(res).containsMatchIn(it) }
                    val blocked = restrictions.filter { level.containsMatchIn(it) || token(res).containsMatchIn(it) }
                    for (r in axes.ratios.ifEmpty { listOf("") }) {
                        val ratio = ratios[r]
                        val matches = rows.filter { (ratio == null || r == MediaOption.FOLLOW_IMAGE || ratio.containsMatchIn(it)) &&
                            (group.size == null || token(group.size).containsMatchIn(it)) && !denied.containsMatchIn(it) }
                        if (!t.video) {
                            require(freely || matches.isNotEmpty() || together(r,res,null,group.size))
                            require(blocked.none { ratio == null || ratio.containsMatchIn(it) })
                        }
                        for (n in axes.durations) {
                            require(++work <= 24000)
                            val (number, deniedNumber) = times.getValue(n)
                            fun supports(row: String) = number.containsMatchIn(row) || inRange(n,row)
                            // Never weaken a negative restriction because a positive row needs stricter tokens.
                            require(blocked.none { deniedNumber.containsMatchIn(it) || inRange(n,it) })
                            if (tables != null) require(tables.supports(r,res,n,group.size))
                            else require(freely || matches.any(::supports) || together(r,res,n,group.size))
                        }
                    }
                }
            }
        }
        return MediaLookupEvidence(t,caps,false,true,shape,ids.mapValues { versions.getValue(pages.getValue(it.value).url) })
    }

    private val interval = Regex("""\b(\d{1,3})\s*(?:-|–|~|至|to)\s*(\d{1,3})\b""")
    private fun inRange(n: Int, line: String) = interval.findAll(line).any {
        n in it.groupValues[1].toInt()..it.groupValues[2].toInt()
    }
}
