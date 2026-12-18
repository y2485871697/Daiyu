package app.daiyu.android.model.generation

import org.json.JSONObject

/** Only compact, mode-specific sections are exposed to the text model. The same section
 * is the upper bound for its output, not proof that a relay implements the API. */
internal class MediaDocumentFacts(
    val excerpt: String,
    private val ratios: Set<String> = emptySet(), private val resolutions: Set<String> = emptySet(),
    private val seconds: Set<Int> = emptySet(), private val defaults: Map<String, String> = emptyMap(),
    private val pair: (String, String, String?) -> Boolean = { _, _, size -> size == null },
    private val duration: (String, Int) -> Boolean = { _, _ -> true },
) {
    init {
        require(excerpt.length in 32..16_384 && listOf("```", "~~~", "<", "://").none { it in excerpt })
        require(ratios.isNotEmpty() || resolutions.isNotEmpty() || seconds.isNotEmpty())
    }

    fun supports(body: JSONObject, t: MediaTarget): Boolean {
        val rules = MediaCapabilityRules.read(body, t.video, t.hasImage)
        val axes = rules.parameters
        if (!ratios.containsAll(axes.ratios) || !resolutions.containsAll(axes.resolutions) || !seconds.containsAll(axes.durations)) return false
        body.optJSONObject("defaults")?.let { values ->
            if (!values.keys().asSequence().all { defaults[it] == values.get(it).toString() }) return false
        }
        return rules.allowed.all { group -> group.axes.resolutions.all { res ->
            group.axes.ratios.all { pair(it, res, group.size) } && group.axes.durations.all { duration(res, it) }
        } }
    }
}

internal object MediaDocumentSections {
    private val pixels = Regex("[1-9][0-9]{1,4}x[1-9][0-9]{1,4}")
    private val ratio = Regex("(?<![0-9.:])[1-9][0-9]{0,3}:[1-9][0-9]{0,3}(?![0-9.:])")
    private val tier = Regex("(?i)(?<![a-z0-9.])[1-9][0-9]*(?:[.][0-9])?[kp]\\b")
    private fun String.tiers() = tier.findAll(this).map { it.value.replace('k', 'K').replace('P', 'p') }.toSet()
    private fun String.ratios() = ratio.findAll(this).map { it.value }.toSet()
    private fun String.cells() = trim().removeSurrounding("|").split('|').map { it.trim().replace("**", "") }
    private fun List<String>.section(heading: String): List<String> {
        val start = indices.single { this[it].substringBefore(" {#") == heading }
        val level = heading.takeWhile { it == '#' }.length
        return drop(start + 1).takeWhile { it.takeWhile { c -> c == '#' }.length !in 1..level }
    }
    private fun String.containsId(id: String) = Regex("(?i)(?<![a-z0-9._-])${Regex.escape(id)}(?![a-z0-9._-])").containsMatchIn(this)
    private fun List<String>.mode(name: String) = single { it.substringBefore(" {#") == name }

    fun read(catalog: MediaDocumentCatalog, t: MediaTarget, text: String): MediaDocumentFacts {
        val id = t.model.substringAfterLast('/').lowercase()
        if (catalog == MediaDocumentCatalog.X_VIDEO) return video(t, id, text.lines())
        // Never send snippets, embedded images, links to examples, or arbitrary page bodies.
        var fence: String? = null
        val lines = text.lineSequence().map { it.trim() }.filter { line ->
            val marker = line.take(3)
            if (marker == "```" || marker == "~~~") {
                if (fence == null) fence = marker else if (marker == fence) fence = null
                false
            } else fence == null && line.isNotBlank()
        }.toList()
        return when (catalog) {
            MediaDocumentCatalog.X_VIDEO -> error("unreachable")
            MediaDocumentCatalog.X_IMAGE -> {
                val heading = lines.mode(if (t.hasImage) "# Image editing" else "# Image generation")
                val config = lines.section("## Configuration")
                val r = config.section("### Aspect ratio").filter { it.startsWith("| `") }
                val res = config.section("### Resolution").filter { it.startsWith("* `") }
                // Only an exact, unique model in the configuration examples can bind the shared table.
                val examples = text.substringAfter("\n## Configuration\n", "").substringBefore("\n## ")
                val ids = Regex("grok-imagine-image[a-z0-9.-]*").findAll(examples).map { it.value }.toSet()
                require(ids == setOf(id) && r.isNotEmpty() && res.isNotEmpty())
                val defaults = res.singleOrNull { "(default" in it }?.tiers()?.singleOrNull()?.let { mapOf("resolution" to it) }.orEmpty()
                MediaDocumentFacts("$heading\n$id\n### Aspect ratio\n${r.joinToString("\n")}\n### Resolution\n${res.joinToString("\n")}",
                    r.joinToString("\n").ratios(), res.joinToString("\n").tiers(), defaults = defaults)
            }
            MediaDocumentCatalog.GEMINI -> gemini(t, id, lines)
            MediaDocumentCatalog.VEO -> veo(t, id, lines)
            MediaDocumentCatalog.GPT_IMAGE -> gptImage(t, id, lines)
            MediaDocumentCatalog.RUNWAY -> runway(t, id, lines)
            MediaDocumentCatalog.MINIMAX -> miniMax(t, id, lines)
        }
    }

    private fun video(t: MediaTarget, id: String, lines: List<String>): MediaDocumentFacts {
        val start = lines.indices.single { lines[it] == "## Configuration" }
        val end = (start + 1 until lines.size).first { lines[it].startsWith("## ") }
        require(lines.indexOf("# Video generation") in 0 until start)
        val config = lines.subList(start, end).takeWhile { it != "### Audio" && it != "### Example" }
        val block = config.joinToString("\n").trim()
        require(block.length >= 100 && block.containsId(id) && block.contains(if (t.hasImage) "image-to-video" else "text-to-video", true))
        val d = config.section("### Duration").joinToString("\n")
        val r = config.section("### Aspect ratio").joinToString("\n")
        val res = config.section("### Resolution")
        val range = requireNotNull(Regex("(?i)\\bduration`? from (\\d+) to (\\d+) seconds").find(d)).groupValues
        val ratios = if (t.hasImage && r.contains("matches the input image", true)) {
            setOf(MediaOption.FOLLOW_IMAGE)
        } else if (t.hasImage) {
            r.lines().single { it.contains("image-to-video", true) && it.contains("supports", true) }.ratios()
        } else Regex("`([0-9]+:[0-9]+)`").findAll(r).map { it.groupValues[1] }.toSet()
        val ceiling = Regex("`${Regex.escape(id)}` supports up to ([0-9]+)p").find(block)?.groupValues?.get(1)?.toInt()
        val resolutions = res.filter { it.startsWith("| `") && "` |" in it }.map { it.substringAfter('`').substringBefore('`') }
            .map { it.replace('k', 'K').replace('P', 'p') }
            .filter { ceiling == null || it.endsWith('p') && it.dropLast(1).toInt() <= ceiling }.toSet()
        require(resolutions.isNotEmpty() && ratios.isNotEmpty())
        val defaults = buildMap {
            Regex("default is (\\d+)").find(d)?.let { put("duration", it.groupValues[1]) }
            Regex("default: `([0-9]+:[0-9]+)`").find(r)?.let { put("ratio", it.groupValues[1]) }
            res.singleOrNull { it.startsWith("| `") && "(default)" in it }?.let { put("resolution", it.substringAfter('`').substringBefore('`')) }
        }
        return MediaDocumentFacts("# Video generation\n$block", ratios, resolutions, seconds(range[1], range[2]), defaults)
    }

    private fun seconds(a: String, b: String): Set<Int> {
        val low = a.toInt(); val high = b.toInt()
        require(low in 1..120 && high in low..120)
        return (low..high).toSet()
    }

    private fun gemini(t: MediaTarget, id: String, lines: List<String>): MediaDocumentFacts {
        val mode = lines.mode(if (t.hasImage) "## Image editing (text-and-image-to-image)" else "## Image generation (text-to-image)")
        require(lines.section("## Model selection").any { "`$id`" in it })
        val section = lines.section("### Aspect ratios and image size")
        val row = section.indices.single { i -> i > 0 && section[i].startsWith("| Aspect ratio |") &&
            section[i-1].lowercase().removePrefix("gemini ").replace(' ', '-') == id.removePrefix("gemini-") }
        val table = section.drop(row).takeWhile { it.startsWith('|') }
        val columns = table.first().cells()
        val pairs = mutableMapOf<Pair<String, String>, String>()
        for (line in table.drop(2)) {
            val cells = line.cells()
            val r = cells.first()
            require(cells.size == columns.size && ratio.matches(r))
            for (i in 1 until cells.size) {
                if (!pixels.matches(cells[i])) continue
                val res = columns[i].tiers().singleOrNull() ?: cells[i]
                require(pairs.put(r to res, cells[i]) == null)
            }
        }
        return MediaDocumentFacts("$mode\n`$id`\n${section[row-1]}\n${table.joinToString("\n")}",
            pairs.keys.map { it.first }.toSet(), pairs.keys.map { it.second }.toSet(), pair = { r, res, size ->
                val px = pairs[r to res]; px != null && (size == null || size == px)
            })
    }

    private fun veo(t: MediaTarget, id: String, lines: List<String>): MediaDocumentFacts {
        val mode = lines.mode(if (t.hasImage) "## Image to video generation" else "## Text to video generation")
        require(lines.section("## Model versions").count { it == "`$id`" } == 1)
        val name = id.substringBefore("-generate-").replace('-', ' ')
        val section = lines.section("## Veo API parameters and specifications")
        val header = section.single { it.startsWith("| Parameter |") }.cells()
        val column = header.indices.single { header[it].lowercase().split(" & ").contains(name) }
        fun cell(field: String) = section.single { it.startsWith("| `$field`:") }.cells()[column]
        require(cell(if (t.hasImage) "image" else "prompt").let { it.isNotBlank() && "n/a" !in it })
        val r = cell("aspectRatio"); val res = cell("resolution"); val d = cell("durationSeconds")
        val seconds = Regex("`\"(\\d+)\"`").findAll(d).map { it.groupValues[1].toInt() }.toSet()
        val limits = Regex("`\"(\\d+[pk])\"` \\(only supports (\\d+)s duration\\)", RegexOption.IGNORE_CASE)
            .findAll(res).associate { it.groupValues[1].lowercase() to it.groupValues[2].toInt() }
        require(seconds.isNotEmpty() && r.ratios().isNotEmpty() && res.tiers().isNotEmpty())
        require(res.tiers().all { it.lowercase() in limits || "`\"${it.lowercase()}\"` (default)" in res })
        val defaults = buildMap {
            r.substringBefore("(default)", "").ratios().singleOrNull()?.let { put("ratio", it) }
            res.substringBefore("(default)", "").tiers().singleOrNull()?.let { put("resolution", it) }
        }
        return MediaDocumentFacts("$mode\n`$id` ${header[column]}\naspectRatio: $r\nresolution: $res\ndurationSeconds: $d",
            r.ratios(), res.tiers(), seconds, defaults, duration = { resolution, s -> limits[resolution.lowercase()]?.let { it == s } ?: true })
    }

    private fun gptImage(t: MediaTarget, id: String, lines: List<String>): MediaDocumentFacts {
        val mode = lines.mode(if (t.hasImage) "## Edit Images" else "## Generate Images")
        val sizes = if (lines.section("## Overview").any { it.containsId(id) }) {
            lines.section("### Size and quality options").single { it.startsWith("| Recommended sizes |") }
        } else {
            val earlier = lines.section("## Earlier GPT Image models")
            val marker = earlier.indices.single { earlier[it].startsWith("`$id` accepts any resolution") }
            val rows = earlier.drop(marker + 1).takeWhile { it != "</ul>" }
            require("<td>Popular sizes</td>" in rows)
            rows.filter { it.startsWith('`') }.joinToString("\n")
        }
        // Pixel dimensions alone are not permission to invent a ratio or a group.
        return MediaDocumentFacts("$mode\n`$id`\nOutput sizes:\n$sizes", resolutions = pixels.findAll(sizes).map { it.value }.toSet())
    }

    private fun runway(t: MediaTarget, id: String, lines: List<String>): MediaDocumentFacts {
        val path = if (!t.video) "text_to_image" else if (t.hasImage) "image_to_video" else "text_to_video"
        val heading = "#### POST /v1/$path - model `$id`"
        val section = lines.section(heading)
        if (!t.video && t.hasImage) require(section.any { it.startsWith("- `referenceImages`") })
        val r = section.single { it.startsWith("- `ratio` ") && "one of" in it }
        val d = if (t.video) section.single { it.startsWith("- `duration` (integer") } else ""
        val range = Regex("integer, required\\) - (\\d+)-(\\d+)[.]").find(d)?.groupValues
        val ratios = r.ratios().filter { it.split(':').all { n -> n.toInt() >= 32 } }.toSet()
        require(ratios.isNotEmpty())
        return MediaDocumentFacts("$heading\n$r\n$d", ratios, ratios.map { it.replace(':', 'x') }.toSet(),
            if (range == null) emptySet() else seconds(range[1], range[2]), pair = { a, b, size -> a.replace(':','x') == b && (size == null || size == b) })
    }

    private fun miniMax(t: MediaTarget, id: String, lines: List<String>): MediaDocumentFacts {
        if (t.video) {
            val name = if (t.hasImage) "Image-to-Video" else "Text-to-Video"
            val heading = lines.single { it.equals("### $id", true) }
            val mode = lines.section("## Supported Generation Modes").section(heading)
                .single { it.startsWith("| $name |") }
            val spec = lines.section("### Output Specs").single { it.startsWith("| `$id` |", true) }
            val range = requireNotNull(Regex("(\\d+)[–-](\\d+) seconds").find(spec)).groupValues
            require(lines.any { "Output duration accepts integer values only" in it })
            return MediaDocumentFacts("$mode\nOutput resolution | Output duration\n$spec", resolutions = spec.tiers(), seconds = seconds(range[1], range[2]))
        }
        val mode = lines.mode(if (t.hasImage) "## Image Edit" else "## Text-to-Image")
        val model = lines.first { it.containsId(id) && ("supports text-to-image and image editing" in it || "takes the same parameters" in it) }
        val size = lines.section("## Output Size")
        val r = size.filter { it.startsWith("> | ") }.joinToString("\n")
        val area = size.single { it.startsWith("> * `area`:") }
        val defaults = Regex("`([0-9]+K)` \\(default\\)").find(area)?.let { mapOf("resolution" to it.groupValues[1]) }.orEmpty()
        return MediaDocumentFacts("$mode\n$model\n$area\n$r", r.ratios(), area.tiers(), defaults = defaults)
    }
}
