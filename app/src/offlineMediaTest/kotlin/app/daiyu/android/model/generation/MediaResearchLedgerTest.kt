package app.daiyu.android.model.generation

import app.daiyu.android.diagnostics.RuntimeDiagnostics.Code
import app.daiyu.android.model.generation.MediaSearchResults.Candidate
import java.util.UUID
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Synthetic navigation only. The script, not the ledger, chooses every network action. */
class MediaResearchLedgerTest {
    private val model = "paper-${UUID.randomUUID()}"
    private val t = MediaTarget(model,"relay.example.org","chat",false,false,"slot")
    private val strong = "$model text to image API reference"
    private fun lead(path: String, title: String = "Section") = Candidate(
        "https://manual.example.org/$path".toHttpUrl(),"manual.example.org/$path | $title")
    private fun select(name: String, id: Int) = JSONObject().put("action",name).put("id",id)
    private fun search(focus: String) = JSONObject().put("action","search_web").put("focus",focus)

    private class Index(val batches: List<List<Candidate>>,val menus: Map<HttpUrl,List<Candidate>>,
        val contents: Map<HttpUrl,String> = emptyMap()) : MediaResearchWeb {
        val queries = linkedSetOf<String>()
        val reads = mutableListOf<HttpUrl>()
        override suspend fun search(t: MediaTarget, query: String, progress: () -> Unit): List<Candidate> {
            check(queries.add(query))
            return batches[queries.size - 1]
        }
        override suspend fun read(t: MediaTarget, url: HttpUrl, visit: (HttpUrl) -> Boolean, progress: () -> Unit): MediaReading {
            check(visit(url) && url !in reads)
            reads.add(url)
            return MediaReading(url,contents[url] ?: "This is a directory. No specification here.",menus.getValue(url))
        }
    }

    private suspend fun untilEmpty(web: Index, choose: (Int,JSONObject) -> JSONObject): Int {
        var turns = 0
        try {
            MediaResearchAgent(t,web,{},{"private-marker" in it},{}).run(emptyList()) { _,payload,_ ->
                assertTrue(payload.length <= 56000)
                assertFalse("private-marker" in payload)
                val data = JSONObject(payload)
                assertEquals(0,data.getJSONArray("evidenceIds").length())
                assertEquals(0,data.getJSONArray("documents").length())
                val nav = data.getJSONArray("navigation")
                for (id in 0 until nav.length()) assertEquals(id,nav.getJSONObject(id).getInt("id"))
                choose(++turns,data)
            }
            fail("A directory cannot satisfy a lookup")
        } catch (failure: MediaLookupFailure) {
            assertEquals(Code.LOOKUP_DOCUMENT,failure.code)
        }
        return turns
    }

    @Test fun largeMenusRankTheWholeBoundedScanBeforeCuttingAtSixtyFour() {
        val root = lead("guide").url
        val detail = lead("reference").url
        val rows = (1..255).map { "section/$it" to "Section $it" } +
            listOf("reference" to strong,"too-late" to strong)
        for (html in listOf(false,true)) {
            val refs = MediaReferences(t)
            if (html) refs.html(root,org.jsoup.Jsoup.parse(rows.joinToString("\n") { (path,text) ->
                """<a href="/$path">$text</a>"""
            })) else refs.markdown(root,rows.joinToString("\n") { (path,text) -> "[$text](/$path)" }.toByteArray())
            val chosen = refs.results().map { it.url }
            assertEquals(64,chosen.distinct().size)
            assertEquals(detail,chosen.first())
            assertFalse(lead("too-late").url in chosen)
        }
    }

    @Test fun qualifiedOverviewStillPointsToExistingAndNewReferencesButNeverReadsThem() = runBlocking {
        val root = lead("guide")
        val existing = lead("api",strong)
        val extra = lead("more","Request parameters")
        val unlinked = lead("other",strong)
        val hidden = lead("omit")
        val outside = Candidate("https://outside.example.org/api".toHttpUrl(),strong)
        val entries = listOf(root,existing,unlinked,hidden,outside)
        val links = listOf(existing,extra,root,hidden.copy(description="private-marker"),outside)
        val body = "$strong. Overview of this operation. Consult the request documentation for the allowed options."
        for (native in listOf(false,true)) {
            val web = Index(listOf(entries),mapOf(root.url to links,existing.url to emptyList()),mapOf(root.url to body))
            var turns = 0
            val failure = runCatching {
                MediaResearchAgent(t,web,{},{"private-marker" in it},{}).run(if (native) entries else emptyList(),native) { prompt,payload,_ ->
                    val data = JSONObject(payload)
                    assertFalse("private-marker" in payload)
                    if (++turns == 1) {
                        assertFalse(data.has("linkedUnread"))
                        select("read_page",0)
                    } else {
                        assertTrue("linkedUnread" in prompt)
                        assertEquals("[0]",data.getJSONArray("evidenceIds").toString())
                        assertEquals(1,data.getJSONArray("documents").length())
                        assertEquals(if (turns < 4) "[1,2,4]" else "[2,4]",data.getJSONArray("matchedUnread").toString())
                        assertEquals(when(turns) { 2 -> "[1]"; 3 -> "[1,5]"; else -> "[5]" },
                            data.getJSONArray("linkedUnread").toString())
                        when (turns) {
                            2 -> select("list_links",0)
                            3 -> select("read_page",1)
                            else -> JSONObject()
                        }
                    }
                }
            }.exceptionOrNull()
            assertEquals(Code.LOOKUP_DOCUMENT,(failure as MediaLookupFailure).code)
            assertEquals(4,turns)
            assertEquals(if (native) 0 else 1,web.queries.size)
            assertEquals(listOf(root.url,existing.url),web.reads)
        }
    }

    @Test fun lastUsefulReadCannotBeReplacedByAnotherSearch() = runBlocking {
        val rows = (0..7).map { lead("part/$it") }
        val web = Index(listOf(rows.take(1)),(0..6).associate { rows[it].url to listOf(rows[it+1]) })
        var calls = 0
        val failure = runCatching {
            MediaResearchAgent(t,web,{},{false},{}).run(emptyList()) { _,_,_ ->
                val n = calls++
                if (n == 14) search("limits") else select(if (n%2 == 0) "read_page" else "list_links",n/2)
            }
        }.exceptionOrNull()
        assertEquals(Code.LOOKUP_RECEIPT,(failure as MediaLookupFailure).code)
        assertEquals(15,calls); assertEquals(7,web.reads.size); assertEquals(1,web.queries.size)
    }

    @Test fun thirtyFiveLeadsAndSixtyFourLinksStillAdmitTheLastSearch() = runBlocking {
        val initial = (0..34).map { lead("start/$it",if (it in 28..29) strong else "Index") }
        val late = lead("topic/last",strong)
        val links = (0..62).map { lead("topic/$it") } + late
        val extra = (0..5).map { lead("more/$it") }
        val web = Index(listOf(initial.take(14),initial.subList(14,28),initial.drop(28) + initial.first(),extra),
            mapOf(initial.first().url to links,late.url to listOf(late,extra.first(),lead("old","private-marker"))))
        val turns = untilEmpty(web) { turn,data ->
            val nav = data.getJSONArray("navigation")
            assertEquals(listOf(14,28,35,35,51,57,57)[turn-1],nav.length())
            if (turn >= 3) {
                assertEquals(if (turn in 5..6) "[28,29,35]" else "[28,29]",data.getJSONArray("matchedUnread").toString())
                assertEquals(initial[28].description,nav.getJSONObject(28).getString("candidate"))
            }
            when (turn) {
                1 -> search("overview")
                2 -> search("limits")
                3 -> select("read_page",0)
                4 -> {
                    assertEquals(16,nav.getJSONObject(0).getInt("links"))
                    select("list_links",0)
                }
                5 -> {
                    assertEquals(0,nav.getJSONObject(0).getInt("links"))
                    assertEquals(late.description,nav.getJSONObject(35).getString("candidate"))
                    search("local")
                }
                6 -> {
                    extra.forEachIndexed { i,c -> assertEquals(c.description,nav.getJSONObject(i+51).getString("candidate")) }
                    select("read_page",35)
                }
                else -> {
                    assertEquals(0,nav.getJSONObject(35).getInt("links"))
                    assertFalse(nav.getJSONObject(35).getBoolean("eligible"))
                    JSONObject() // No automatic read of any other match after an empty reply.
                }
            }
        }
        assertEquals(7,turns)
        assertEquals(4,web.queries.size)
        assertEquals(listOf(initial.first().url,late.url),web.reads)
    }

    @Test fun multipleDirectoriesCannotConsumeThreeReservedBatchesOrRenumberRows() = runBlocking {
        val batches = (0..3).map { group -> (0..15).map { lead("index/$group/$it") } }
        val roots = batches.first().take(3).map { it.url }
        val web = Index(batches,roots.associateWith { url -> (0..63).map { lead("chapters/${url.pathSegments.last()}/$it") } })
        val turns = untilEmpty(web) { turn,data ->
            val nav = data.getJSONArray("navigation")
            assertEquals(listOf(16,16,32,32,48,48,64,80,96,96)[turn-1],nav.length())
            if (turn >= 6) assertEquals(0,nav.getJSONObject(2).getInt("links"))
            when (turn) {
                1,3,5 -> select("read_page",(turn-1)/2)
                2,4 -> select("list_links",turn/2-1)
                6 -> search("overview")
                7 -> search("limits")
                8 -> search("local")
                9 -> select("list_links",2)
                else -> {
                    assertEquals(1,data.getInt("stale"))
                    assertEquals(batches.last().last().description,nav.getJSONObject(95).getString("candidate"))
                    JSONObject()
                }
            }
        }
        assertEquals(10,turns)
        assertEquals(4,web.queries.size)
        assertEquals(roots,web.reads)
    }

    @Test fun shortPagesOnlySuggestLinksWhenTheyCanBeListed() = runBlocking {
        val initial = (0..15).map { lead("root/$it") }
        val menus = initial.take(3).associate { root ->
            root.url to (0..15).map { lead("menu/${root.url.pathSegments.last()}/$it") }
        } + (initial[3].url to emptyList<Candidate>()) + (initial[4].url to initial)
        val web = Index(listOf(initial,listOf(initial.first(),lead("new"))),menus)
        val turns = untilEmpty(web) { turn,data ->
            val nav = data.getJSONArray("navigation")
            val note = data.getString("last")
            when (turn) {
                1,3,5 -> select("read_page",(turn-1)/2)
                2,4 -> {
                    assertTrue("查同站链接" in note)
                    assertEquals(16,nav.getJSONObject(turn/2-1).getInt("links"))
                    select("list_links",turn/2-1)
                }
                6 -> {
                    // All 48 remaining slots are reserved; the third menu is not lost.
                    assertEquals(48,nav.length())
                    assertEquals(0,nav.getJSONObject(2).getInt("links"))
                    assertTrue("当前无可新增链接" in note)
                    search("overview")
                }
                7 -> {
                    assertEquals(49,nav.length())
                    assertEquals(15,nav.getJSONObject(2).getInt("links"))
                    assertFalse(nav.getJSONObject(2).getBoolean("listed"))
                    select("list_links",2)
                }
                8 -> {
                    assertEquals(64,nav.length())
                    assertTrue(nav.getJSONObject(2).getBoolean("listed"))
                    select("read_page",3)
                }
                9 -> {
                    assertEquals(0,nav.getJSONObject(3).getInt("links"))
                    assertTrue("正文过短" in note && "无可用链接" in note)
                    select("read_page",4)
                }
                else -> {
                    assertEquals(0,nav.getJSONObject(4).getInt("links"))
                    assertTrue("正文过短" in note && "当前无可新增链接" in note)
                    JSONObject()
                }
            }
        }
        assertEquals(10,turns)
        assertEquals(2,web.queries.size)
        assertEquals(initial.take(5).map { it.url },web.reads)
    }

    @Test fun hintsNeverExposeHiddenTruncatedOrUnrelatedLabels() = runBlocking {
        val long = (1..7).map { lead("card/$it","intro ".repeat(215) + strong) }
        val lookalikes = listOf(lead("alt","$model-alt text to image API reference"),lead("other","$strong third-party"))
        val web = Index(listOf(lookalikes + long),emptyMap())
        val turns = untilEmpty(web) { _,data ->
            val nav = data.getJSONArray("navigation")
            val visible = (2 until nav.length()).filter { nav.getJSONObject(it).getString("candidate").endsWith(strong) }
            assertTrue(visible.isNotEmpty() && visible.size < long.size)
            val ids = data.getJSONArray("matchedUnread")
            assertEquals(visible,(0 until ids.length()).map { ids.getInt(it) })
            JSONObject()
        }
        assertEquals(1,turns)
        assertTrue(web.reads.isEmpty())
    }
}
