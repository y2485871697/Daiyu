package app.daiyu.android.model.generation

/** A field may explicitly delegate its values to a labelled table. Only join two such
 * tables through a common, literal column. Never fetch a link, manufacture a group,
 * or derive a label from pixel geometry. Input pages have already passed the ordinary
 * host, operation, model, link, redaction and cumulative evidence checks. */
internal class MediaTableEvidence private constructor(
    private val seconds: Map<String, Set<Int>>,
    private val dimensions: Map<Pair<String, String>, String>,
) {
    fun documents(axes: MediaAxes) = axes.resolutions.all { it in seconds } &&
        axes.ratios.all { aspect -> axes.resolutions.any { (it to aspect) in dimensions } } &&
        axes.durations.all { n -> axes.resolutions.any { n in seconds[it].orEmpty() } }
    fun supports(ratio: String, level: String, n: Int, size: String?) =
        size != null && dimensions[level to ratio] == size && n in seconds[level].orEmpty()

    private class Table(val columns: List<String>, val rows: List<List<String>>) {
        fun index(name: String) = columns.indexOfFirst { it.equals(name,ignoreCase = true) }
    }

    companion object {
        private val heading = Regex("""^ {0,3}#{1,6}\s+(.+?)\s*$""")
        private val body = Regex("""(?i)^(?:request body|body|request parameters|请求体|请求参数)(?:\s*\(application/json\))?\s*[:：]?$""")
        private val declaration = Regex("""^\s*[-*+]\s+`([^`]{1,96})`\s*\(([^)]{1,96})\)(.*)$""")
        private val link = Regex("""\[[^\]]{1,100}]\(([^()#?%\\\s]{0,512})#([\p{L}\p{N}_-]{1,100})\)""")
        private val deny = Regex("""(?i)\b(?:except|unsupported|excluding|cannot|not|unless|deprecated|forbidden|invalid|unavailable|milliseconds?|minutes?)\b|不支持|无效|除外|禁止|不可|毫秒|分钟""")
        private val separator = Regex(":?-{3,}:?")
        private val ratio = Regex("""(?i)([1-9][0-9]{0,3}:[1-9][0-9]{0,3})(?:\s*\((?:portrait|landscape|square|vertical|horizontal|竖屏|横屏|方形)\))?""")
        private val pixels = Regex("[1-9][0-9]{1,4}x[1-9][0-9]{1,4}")
        private val number = Regex("[1-9][0-9]{0,2}")
        private val secondsUnit = Regex("""(?i)[ \t]{0,8}\((?:seconds?|secs?|s|秒)\)$""")
        private val decoration = Regex("""(?:`([^`]+)`|\*\*([^*]+)\*\*)""")

        private fun cells(line: String): List<String>? {
            val text = line.trim()
            if (text.length !in 3..3072 || text.first() != '|' || text.last() != '|') return null
            return text.drop(1).dropLast(1).split('|').map { raw ->
                val cell = raw.trim()
                val hit = decoration.matchEntire(cell)
                if (hit == null) cell else hit.groupValues[1].ifEmpty { hit.groupValues[2] }
            }.takeIf { it.size in 2..24 }
        }

        // Exactly one anchor and one complete rectangular table in that section.
        private fun table(lines: List<String>, anchor: String, image: Boolean): Table? {
            val start = lines.indices.singleOrNull { i ->
                heading.matchEntire(lines[i])?.groupValues?.get(1)?.lowercase()?.replace(' ','-') == anchor
            } ?: return null
            val section = listOf(lines[start]) + lines.drop(start+1).takeWhile { !heading.matches(it) }
            if (section.any { deny.containsMatchIn(it) }) return null
            val text = section.joinToString("\n")
            val other = if (image) textVideo else imageVideo
            val mode = if (image) imageVideo else textVideo
            if (other.containsMatchIn(text) && !mode.containsMatchIn(text)) return null
            val at = section.indexOfFirst { it.trimStart().startsWith('|') }
            if (at < 0 || at+2 >= section.size) return null
            val names = cells(section[at]) ?: return null
            if (names.any { it.isBlank() } || names.map { it.lowercase() }.distinct().size != names.size) return null
            val dividers = cells(section[at+1]) ?: return null
            if (dividers.size != names.size || !dividers.all(separator::matches)) return null
            val rows = mutableListOf<List<String>>()
            for (line in section.drop(at+2)) {
                if (line.isBlank()) break
                val row = cells(line) ?: return null
                if (rows.size >= 128 || row.size != names.size) return null
                rows.add(row)
            }
            if (rows.isEmpty() || section.drop(at+2+rows.size).any { '|' in it }) return null
            return Table(names,rows)
        }

        private val textVideo = Regex("""(?i)text[- _]?(?:to|2)[- _]?video|文生视频""")
        private val imageVideo = Regex("""(?i)image[- _]?(?:to|2)[- _]?video|图生视频""")

        private fun integers(cell: String): Set<Int>? {
            val values = cell.split(',', '，', '、').map { it.trim() }
            if (values.size !in 1..120 || !values.all(number::matches)) return null
            return values.map(String::toInt).toSet().takeIf { it.size == values.size }
        }

        // The allow page supplies both tables. The field declarations must themselves be
        // cited and link to those tables, not merely share a host or a name with them.
        fun resolve(t: MediaTarget, shape: PublisherShape, selected: List<MediaReading>,
            choices: MediaReading): MediaTableEvidence? {
            if (!t.video || selected.size !in 1..2 || "size" !in shape.fields) return null
            val request = if (selected.size == 1) choices else selected.singleOrNull { it.url != choices.url } ?: return null
            return read(t,shape,request,choices)
        }

        private fun read(t: MediaTarget, shape: PublisherShape, request: MediaReading, choices: MediaReading): MediaTableEvidence? {
            if (request.url.host != choices.url.host) return null
            if (request.url != choices.url && request.links.none { it.url == choices.url }) return null
            val duration = shape.fields["duration"] ?: return null
            val size = shape.fields["size"] ?: return null
            if (duration.type != "integer" || size.type != "string") return null
            val lines = request.text.lines()
            val start = lines.indices.singleOrNull { i ->
                heading.matchEntire(lines[i])?.groupValues?.get(1)?.let(body::matches) == true
            } ?: return null
            val block = lines.drop(start+1).takeWhile { !heading.matches(it) }
            val modelAt = block.indices.singleOrNull { declaration.matchEntire(block[it])?.groupValues?.get(1) == "model" } ?: return null
            val modelRows = listOf(block[modelAt]) + block.drop(modelAt+1).takeWhile { !declaration.matches(it) }
            if (modelRows.none { "`${t.model}`" in it } || modelRows.any { deny.containsMatchIn(it) }) return null
            val declarations = block.mapNotNull { declaration.matchEntire(it) }
            if (declarations.map { it.groupValues[1].lowercase() }.distinct().size != declarations.size) return null
            fun field(path: String, type: String): String? {
                val row = declarations.singleOrNull { it.groupValues[1] == path } ?: return null
                val parts = row.groupValues[2].lowercase().split(',').map { it.trim() }
                if (parts.first() != type || parts.drop(1).any {
                    it !in setOf("required","optional","nullable") && !it.startsWith("default:")
                }) return null
                return row.groupValues[3].takeUnless(deny::containsMatchIn)
            }
            val data = choices.text.lines()
            fun linked(description: String): Table? {
                val anchors = link.findAll(description).mapNotNull { hit ->
                    val path = hit.groupValues[1]
                    if (path.startsWith("//") || path.split('/').any { it in setOf(".","..") }) return@mapNotNull null
                    val destination = if (path.isEmpty()) request.url else request.url.resolve(path)
                    hit.groupValues[2].takeIf { destination == choices.url }
                }.distinct().take(9).toList()
                if (anchors.size > 8) return null
                // A field may also link to prose (for instance, nullable values).
                return anchors.mapNotNull { table(data,it,t.hasImage) }.singleOrNull()
            }
            val label = field(duration.path,"integer") ?: return null
            if (Regex("""(?i)\b(?:ms|frames?|fps|steps?|multiples?|increments?)\b|帧数|毫秒|步长|倍数""").containsMatchIn(label)) return null
            val times = linked(label) ?: return null
            val sizes = linked(field(size.path,"string") ?: return null) ?: return null
            val name = times.index("model")
            val level = times.index(size.path)
            val unit = times.columns.indices.singleOrNull { i ->
                val title = times.columns[i]
                secondsUnit.containsMatchIn(title) && title.replace(secondsUnit,"").equals(duration.path,true)
            } ?: return null
            if (name < 0 || level < 0 || name == level) return null
            // An unbound conditioning axis must be optional and numeric. Intersect its rows,
            // never borrow the union, fill in a default, or send an extra field.
            val extra = times.columns.indices.filter { it != name && it != level && it != unit }
            val defaults = extra.associateWith { i ->
                val f = declarations.singleOrNull { it.groupValues[1].equals(times.columns[i],true) } ?: return null
                if (field(f.groupValues[1],"integer") == null) return null
                val parts = f.groupValues[2].lowercase().split(',').map { it.trim() }
                if (parts.first() != "integer" || "optional" !in parts || "required" in parts) return null
                val value = parts.singleOrNull { it.startsWith("default:") }?.substringAfter(':')?.trim() ?: return null
                if (!number.matches(value)) return null
                value.toInt()
            }
            val defaultRows = mutableSetOf<String>()
            var owner = ""
            val supported = mutableMapOf<String, Set<Int>>()
            for (row in times.rows) {
                if (row[name].isNotEmpty()) owner = row[name]
                if (owner.isEmpty()) return null
                if (owner != t.model) continue
                val conditions = extra.associateWith { integers(row[it]) ?: return null }
                val set = integers(row[unit]) ?: return null
                if (set.any { it !in 1..120 }) return null
                val key = row[level]
                if (!MediaCapabilityRules.resolutionSyntax.matches(key) || 'x' in key) return null
                if (defaults.all { (i,value) -> value in conditions.getValue(i) }) defaultRows.add(key)
                supported[key] = supported[key]?.intersect(set) ?: set
            }
            supported.keys.retainAll(defaultRows)
            val pivot = sizes.index(size.path)
            if (pivot < 0 || supported.isEmpty()) return null
            val dimensions = mutableMapOf<Pair<String,String>,String>()
            for (i in sizes.columns.indices) {
                if (i == pivot) continue
                val aspect = ratio.matchEntire(sizes.columns[i])?.groupValues?.get(1) ?: return null
                for (row in sizes.rows) {
                    val key = row[pivot]
                    if (key !in supported) continue
                    if (!pixels.matches(row[i]) || dimensions.put(key to aspect,row[i]) != null) return null
                }
            }
            if (dimensions.isEmpty() || dimensions.values.distinct().size != dimensions.size) return null
            supported.keys.retainAll(dimensions.keys.map { it.first }.toSet())
            return MediaTableEvidence(supported,dimensions)
        }
    }
}
