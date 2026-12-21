package app.daiyu.android.model.generation

import app.daiyu.android.model.catalog.CatalogOutput
import app.daiyu.android.model.generation.MediaSearchResults.Candidate
import app.daiyu.android.storage.ModelSettings
import java.util.UUID
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Opaque hosts, model names, field paths, fragments and linked Markdown fixtures. */
class MediaTableEvidenceTest {
    private class Fixture(val image: Boolean, val issue: String = "") {
        val key = UUID.randomUUID().toString().take(7)
        val model = "scene-$key-v3"
        val size = "canvas$key"
        val time = "clip.t$key"
        val freq = "pace$key"
        val mode = mediaInputMode(true,image)
        val settings = ModelSettings("https://relay.example.org/v1",model,"fixture",false,generationOutput=CatalogOutput.VIDEO)
        val t = requireNotNull(MediaTarget.from("slot",settings,image))
        val api = "https://lab-$key.org/ref/$key".toHttpUrl()
        val spec = requireNotNull(api.resolve("/guides/$key"))
        val a = "periods-$key"
        val b = "framesizes-$key"
        val request = """# Official API $mode $model
            |## Request
            |### Body (application/json)
            |- `model` (string, required) — select `$model-alt` or `$model`.
            |- `$size` (string, required) — values by [geometry](/guides/$key#$b).
            |- `$time` (integer, nullable, optional) — seconds from [list](/guides/$key#$a). [More](/guides/$key#extra).
            |- `$freq` (integer, optional, default: 29) — timing option.
            |## Response
            |other field: 77
        """.trimMargin().let { text -> when (issue) {
            "offsite" -> text.replace("(/guides/", "(https://outside.example.org/guides/")
            "unbound" -> text.replace("#$a)","#extra)")
            "unlisted" -> text.replace(" or `$model`.",".")
            "type" -> text.replace("integer, nullable","string, nullable")
            "ambiguous" -> text.replace("- `$size`", "- `$size` (string, required)\n- `$size`")
            "missingDefault" -> text.replace("default: 29","default: 31")
            "otherPath" -> text.replace("`$time`", "`extra.$time`")
            "required" -> text.replace("optional, default","required, default")
            else -> text
        } }
        val matrix = """# $model · $mode API specification
            |These reference tables describe the supported combinations for this operation.
            |## Periods $key
            |${if (image) "image-to-video" else "text-to-video"} request choices
            |
            || Model | ${freq.uppercase()} | $time (seconds) | $size |
            || --- | --- | --- | --- |
            || `$model-alt` | 29 | 35, 57 | 640p |
            || `$model` | 29, 30 | 11, 13, 21 | 640p |
            || | 39 | 11, 13 | 640p |
            || | 29 | 11 | 2K |
            || `$model-test` | 29 | 11, 13 | 2K |
            |
            |## Framesizes $key
            || 7:5 (landscape) | $size | 5:7 |
            || --- | --- | --- |
            || `896x640` | **640p** | `640x896` |
            || `2016x1440` | 2K | `1440x2016` |
            |
            |## Extra
            |General notes, 2K and 13 are both mentioned in the separate sections above.
        """.trimMargin().let { text -> when (issue) {
            "unit" -> text.replace("(seconds)","(milliseconds)")
            "column" -> text.replace("$time (seconds)","other (seconds)")
            "owner" -> text.replace("| `$model` |", "| `$model-alt` |")
            "hole" -> text.replace("| | 29 | 11 | 2K |", "| | 29 | 11 |")
            "wrongMode" -> text.replace("text-to-video request choices","image-to-video only")
            "repeatHeading" -> text + "\n## Periods $key\nOther values."
            "duplicate" -> text.replace("| `896x640`", "| `875x625` | 640p | `625x875` |\n| `896x640`")
            "denied" -> text.replace("request choices","request choices except for 640p")
            "range" -> text.replace("11, 13, 21","11 - 21")
            "labels" -> text.replace("7:5 (landscape)","computed")
            "noCell" -> text.replace("`896x640`","`840x600`")
            "otherKey" -> text.replace("| 7:5 (landscape) | $size", "| 7:5 (landscape) | other")
            "conflict" -> text.replace("General notes", "Unsupported for 2K at 11 seconds. General notes")
            else -> text
        } }
        fun page(url: HttpUrl, text: String): MediaReading {
            val bytes = text.toByteArray()
            val links = MediaReferences(t).apply { markdown(url,bytes) }.results()
            return MediaReading(url,requireNotNull(MediaDocumentText.markdown(bytes)),links)
        }
        fun submit(): JSONObject {
            fun field(path: String, type: String) = JSONObject().put("path",path).put("type",type)
            val fields = JSONObject().put("duration",field(time,"integer")).put("size",field(size,"string"))
            val binding = JSONObject().put("model",model).put("input",mode).put("fields",fields)
            fun axes(res: List<String>, sec: List<Int>) = JSONObject().put("ratios",JSONArray(listOf("7:5")))
                .put("resolutions",JSONArray(res)).put("durations",JSONArray(sec))
            val n = when (issue) { "union" -> 21; "borrow" -> 57; "nearby" -> 29; else -> 13 }
            val groups = JSONArray().put(axes(listOf("640p"),listOf(11,n)).put("size",if (issue == "swapped") "2016x1440" else "896x640"))
                .put(axes(listOf("2K"),if (issue == "product") listOf(11,13) else listOf(11)).put("size","2016x1440"))
            val specId = if (issue == "missing") 0 else 1
            val evidence = JSONObject().put("model",0).put("duration",specId).put("size",specId).put("allow",if (issue=="wrongProof") 0 else specId)
            val caps = JSONObject().put("parameters",axes(listOf("640p","2K"),listOf(11,n))).put("binding",binding).put("allow",groups)
            return JSONObject().put("action","submit_capability").put("evidence",evidence).put("capability",caps)
        }
    }

    @Test fun linkedCellsAssembleWithRandomNamesOnEitherRoute() = runBlocking {
        for (seeded in listOf(false,true)) for (image in listOf(false,true)) {
            val f = Fixture(image)
            var searches = 0
            val reads = mutableListOf<HttpUrl>()
            val leads = listOf(Candidate(f.api,"Official reference for ${f.model}"))
            val web = object : MediaResearchWeb {
                override suspend fun search(t: MediaTarget, query: String, progress: () -> Unit): List<Candidate> {
                    searches++; return leads
                }
                override suspend fun read(t: MediaTarget, url: HttpUrl, visit: (HttpUrl) -> Boolean, progress: () -> Unit): MediaReading {
                    assertTrue(visit(url)); reads.add(url)
                    return f.page(url,if (url==f.api) f.request else f.matrix)
                }
            }
            var calls = 0
            val result = MediaResearchAgent(f.t,web,{},{false},{}).run(if (seeded) leads else emptyList(),seeded) { prompt,input,_ ->
                assertEquals(calls > 0,"两表只按明确的共同档位" in prompt)
                when (calls++) {
                    0 -> JSONObject().put("action","read_page").put("id",0)
                    1 -> JSONObject().put("action","list_links").put("id",0)
                    2 -> JSONObject().put("action","read_page").put("id",1)
                    else -> { assertEquals(2,JSONObject(input).getJSONArray("evidenceIds").length()); f.submit() }
                }
            }
            assertEquals(4,calls); assertEquals(if (seeded) 0 else 1,searches); assertEquals(listOf(f.api,f.spec),reads)
            assertEquals(2,result.provenance.values.toSet().size)
            val caps = requireNotNull(result.resolve(f.t,true))
            assertNull(caps.choice("7:5","2K",13)); assertNull(caps.choice("7:5","640p",21))
            val choice = requireNotNull(caps.choice("7:5","640p",13))
            val input = JSONArray().put(JSONObject().put("text",choice.instruction))
            if (image) input.put(JSONObject().put("type","input_image"))
            val body = JSONObject().put("model",f.model).put("input",JSONArray().put(JSONObject().put("role","user").put("content",input)))
            val permit = MediaWirePlan.resolve(f.t,choice,f.settings,result.publisher).newSend(f.settings)
            permit.apply(f.settings,body)
            assertEquals("896x640",body.get(f.size)); assertEquals(13,body.getJSONObject("clip").get(f.time.substringAfter('.')))
            assertFalse(body.has(f.freq)); assertEquals(4,body.length())
            assertThrows(IllegalArgumentException::class.java) { permit.apply(f.settings,body) }
        }
    }

    @Test fun rowsCannotLendDurationsSizesConditionsOrUnits() {
        for (issue in listOf("union","borrow","nearby","product","swapped","unit","column","owner","hole","range","labels","noCell","otherKey","duplicate","conflict")) reject(issue)
    }

    @Test fun linksRequireCitedTypedFieldsAndUniqueMatchingSections() {
        for (issue in listOf("offsite","unbound","unlisted","type","ambiguous","missingDefault","otherPath","required","wrongMode","repeatHeading","denied","missing","wrongProof")) reject(issue)
    }

    private fun reject(issue: String) {
        val f = Fixture(false,issue)
        val pages = mapOf(0 to f.page(f.api,f.request),1 to f.page(f.spec,f.matrix))
        val failure = runCatching { MediaResearchProof.submit(f.t,f.submit(),pages) { false } }.exceptionOrNull()
        assertTrue(issue,failure is IllegalArgumentException || failure is MediaLookupFailure)
    }
}
