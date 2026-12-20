"""检查返回聊天时 Markdown 缓存和渲染的源码连接。"""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
BASE = ROOT / "app/src/main/kotlin/app/daiyu/android/ui/screens/chat/conversation"


class MarkdownReturnContract(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.ui = (BASE / "MessageMarkdown.kt").read_text()
        cls.projection = (BASE / "MarkdownProjection.kt").read_text()
        cls.cache = (BASE / "MarkdownProjectionCache.kt").read_text()

    def test_first_composition_uses_exact_cached_ast_before_producer_runs(self):
        ui = self.ui.split("internal fun rememberMarkdownProjection(", 1)[1].split("\n@Composable", 1)[0]
        self.assertIn("markdownProjectionCache.get(sources, parser, requestedWindows) ?: if (requestedWindows.isEmpty())", ui)
        self.assertLess(ui.index("markdownProjectionCache.getPrepared(sources, parser)"), ui.index("produceState<MarkdownProjection?>"))
        self.assertIn("produceState<MarkdownProjection?>(cached, parserIdentity)", ui)
        self.assertIn("collectMarkdownRequests(snapshotFlow { requested }, parser) { value = it }", ui)
        self.assertIn("markdownWindowsAppend(it.windows, requestedWindows)", ui)
        self.assertNotIn("MarkdownParser.parse", ui)
        self.assertNotIn("runBlocking", ui)
        self.assertIn("remember(sources, requestedWindows, parserIdentity)", ui)
        self.assertIn("remember(MarkdownParserIdentity(parser))", self.ui)

    def test_cache_has_source_parser_identity_and_two_memory_limits(self):
        budget = (ROOT / "app/src/main/kotlin/app/daiyu/android/storage/ChatCacheBudget.kt").read_text()
        self.assertRegex(budget, r"(?m)^    private const val MIB = 1024 \* 1024$")
        self.assertRegex(budget, r"(?m)^    const val MARKDOWN_CHARS = MIB / 4$")  # 262,144
        for token in ["maxEntries: Int = 64", "maxSourceChars: Int = app.daiyu.android.storage.ChatCacheBudget.MARKDOWN_CHARS,",
                      "parser === other.parser",
                      "private data class Key(val sources: List<String>, val parser: MarkdownParserIdentity, val windows: List<MarkdownSourceWindow?> = emptyList())",
                      "System.identityHashCode(parser)", "@Synchronized",
                      "LinkedHashMap<Key, Entry>(16, .75f, true)", "it.length.toLong()",
                      "if (chars > maxSourceChars) return", "entries.remove(key)",
                      "entries.size > maxEntries || sourceChars > maxSourceChars", "iterator.remove()"]:
            self.assertIn(token, self.cache)
        for token in ["Context", "View", "UriHandler", "AnnotatedString", "SharedPreferences", "File("]:
            self.assertNotIn(token, self.cache)

    def test_only_successful_active_background_parse_is_cached(self):
        self.assertIn("internal class MarkdownProjection(", self.projection)
        self.assertNotIn("data class MarkdownProjection(", self.projection)
        self.assertIn("Dispatchers.Default.limitedParallelism(1)", self.projection)
        self.assertIn("val cached = cache.get(sources, parser, windows) ?: if (windowed) null else cache.getPrepared(sources, parser)", self.projection)
        self.assertIn("if (predecessor == null) cached?.let { return it }", self.projection)
        self.assertIn("withContext(dispatcher)", self.projection)
        self.assertIn("parser(source)", self.projection)
        self.assertIn("currentCoroutineContext().ensureActive()\n    cache.put(projection)", self.projection)
        self.assertLess(self.projection.index("parser(source)"), self.projection.index("cache.put(projection)"))
        self.assertNotIn("catch (", self.projection)

    def test_uncached_streaming_geometry_and_current_readiness_are_not_replaced_by_plaintext(self):
        for token in ["val body = rememberMarkdownBodySnapshot(text, blocks, sourceWindow)", "markdownBodySnapshot(text, blocks, published.body, sourceWindow)", "if (body == null) Box(Modifier.height(with(LocalDensity.current) { geometry.heightPx.toDp() }).then(modifier))",
                      "ParsedMessageMarkdown(body.text, body.blocks, modifier,\n            visibleCharacters, generationComplete && body.text == text, visibility)",
                      "else previous?.takeIf { text.startsWith(it.text) && markdownWindowsAppend(listOf(it.window), listOf(window)) }"]:
            self.assertIn(token, self.ui + self.projection)
        self.assertIn('else Box(Modifier.onSizeChanged { geometry.heightPx = it.height }, propagateMinConstraints = true)', self.ui)
        self.assertIn("messageBodyStyle()", self.ui)
        self.assertIn("remember(uriHandler, feedbackView, textClearance)", self.ui)
        self.assertNotIn("rememberSaveable", self.cache)

    def test_kotlin_sources_cover_limits_identity_and_cancelled_work(self):
        test = (ROOT / "app/src/test/kotlin/app/daiyu/android/ui/screens/chat/conversation/MarkdownProjectionCacheTest.kt").read_text()
        for token in ["exactCompletedProjectionReturnsWithoutReparsing", "parserIdentityDoesNotBorrowAnEqualParsersAst",
                      "entryLimitEvictsLeastRecentlyUsedProjection", "sourceBudgetCountsReplacementOnceAndRejectsOversizedProjection",
                      "retainedSourceListIsASnapshot", "cancelledOrFailedParseCannotPublishIntoCache"]:
            self.assertIn(token, test)

    def test_android_sources_hold_worker_and_assert_first_return_composition(self):
        test = (ROOT / "app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/MessageMarkdownTest.kt").read_text()
        for token in ["testRemountUsesCachedProjectionInFirstCompositionWhileParserWorkerIsBlocked",
                      "firstCompositions.all { it?.sources == listOf(source) }", "assertEquals(1, sourceParses.get())",
                      "assertEquals(1L, release.count)", "testCachedChatReturnIsFormattedAndReadReadyWithoutWaitingForAnotherParse",
                      "confirmed.any { turn.listKey in it }", "testBlockedOldParseCannotReplaceCurrentPendingOrFormattedBody",
                      "testPendingAppendCannotConfirmReadUsingPreviouslyPublishedBody", "testDifferentTurnWithAppendedTextCannotReusePublishedBody",
                      "testCachedAstUsesCurrentThemeAndFontAfterRemount", 'Column(Modifier.testTag("return-theme"))']:
            self.assertIn(token, test)


if __name__ == "__main__":
    unittest.main()
