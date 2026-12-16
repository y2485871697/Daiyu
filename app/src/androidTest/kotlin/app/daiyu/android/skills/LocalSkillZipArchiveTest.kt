package app.daiyu.android.skills

import android.test.InstrumentationTestCase
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class LocalSkillZipArchiveTest : InstrumentationTestCase() {
    private fun zip(vararg paths: String): ByteArray = ByteArrayOutputStream().also { bytes ->
        ZipOutputStream(bytes).use { out -> paths.forEach { path ->
            out.putNextEntry(ZipEntry(path))
            if (path.substringAfterLast('/') == "SKILL.md") {
                out.write("---\nname: demo\ndescription: >-\n  Sample\n  skill\n---\nInstructions".toByteArray())
            } else if (!path.endsWith('/')) out.write("hello".toByteArray())
            out.closeEntry()
        } }
    }.toByteArray()
    private fun rejects(block: () -> Unit) {
        try { block(); fail("archive accepted") } catch (_: IllegalArgumentException) { }
    }
    fun testRootAndSingleWrapperRetainOnlyExactSkillResources() {
        assertEquals(setOf("SKILL.md", "references/a.md"), SkillZipArchive.readLocal(zip("SKILL.md", "references/a.md")).keys)
        assertEquals(setOf("SKILL.md", "references/a.md"), SkillZipArchive.readLocal(zip("demo/", "demo/SKILL.md", "demo/references/a.md")).keys)
    }
    fun testLocalGitFilesAreSkippedOnlyAfterLayoutTreeAndCountChecks() {
        val root = zip("SKILL.md", ".gitignore", ".gitattributes", "sample.gitignore")
        assertEquals(setOf("SKILL.md", "sample.gitignore"), SkillZipArchive.readLocal(root).keys)
        rejects { SkillZipArchive.readLocal(zip("demo/SKILL.md", ".gitignore")) }
        rejects { SkillZipArchive.readLocal(zip("SKILL.md", ".gitattributes", ".gitattributes/child")) }
        val files = Array(SkillStore.MAX_FILES - 1) { "file$it" }
        rejects { SkillZipArchive.readLocal(zip("SKILL.md", ".gitignore", *files)) }
    }
    fun testWrappedLocalGitFilesDoNotChangeInstalledRevisionOrBecomeResources() {
        SkillInstallFixture(instrumentation.targetContext).use { f ->
            val clean = zip("SKILL.md", "examples/minimal.py", "reference/guide.md")
            val raw = zip("demo/", "demo/.gitattributes", "demo/.gitignore", "demo/SKILL.md",
                "demo/examples/minimal.py", "demo/reference/guide.md")
            val expected = f.manager.previewLocalZip { clean.inputStream() }.change.candidate.incomingRevision
            val preview = f.manager.previewLocalZip { raw.inputStream() }
            assertEquals(SkillFiles.hash(raw), preview.archiveSha256)
            assertEquals(expected, preview.change.candidate.incomingRevision)
            assertTrue(f.user.list().isEmpty())
            assertTrue(f.manager.installLocalZip(preview, emptyMap()) is SkillManagement.InstallResult.Installed)
            val skill = f.user.captureForRun(SkillRunSession.MAX_CAPTURE_BYTES).single()
            assertEquals(expected, skill.revision)
            assertEquals(setOf("SKILL.md", "examples/minimal.py", "reference/guide.md"), skill.resources.keys)
            assertEquals("hello", f.user.readResource(skill.name, "reference/guide.md", skill.revision))
        }
    }
    fun testOtherHiddenLocalResourcesStillFailPreview() {
        SkillInstallFixture(instrumentation.targetContext).use { f ->
            for (path in listOf(".env", ".skill.json", ".git/config", ".gitignore.bak", "reference/.gitignore", ".gitattributes/child")) {
                val raw = zip("demo/SKILL.md", "demo/.gitignore", "demo/$path")
                try {
                    f.manager.previewLocalZip { raw.inputStream() }
                    fail("accepted $path")
                } catch (failure: IllegalArgumentException) { assertEquals("unsafe_resource", failure.message) }
            }
            assertTrue(f.user.list().isEmpty())
        }
    }
    fun testZeroMultipleNestedAndAmbiguousLayoutsReject() {
        for (paths in listOf(arrayOf("readme.md"), arrayOf("a/SKILL.md", "b/SKILL.md"),
            arrayOf("SKILL.md", "nested/SKILL.md"), arrayOf("a/b/SKILL.md"), arrayOf("a/SKILL.md", "outside.txt"))) {
            rejects { SkillZipArchive.readLocal(zip(*paths)) }
        }
    }
    fun testUnsafePathsFileAncestorsAndTruncationReject() {
        for (paths in listOf(arrayOf("../SKILL.md"), arrayOf("/SKILL.md"), arrayOf("a\\SKILL.md"),
            arrayOf("SKILL.md", "a", "a/b"), arrayOf("SKILL.md", "a/b", "a"), arrayOf("SKILL.md", "a", "a/"))) {
            rejects { SkillZipArchive.readLocal(zip(*paths)) }
        }
        rejects { SkillZipArchive.readLocal(zip("SKILL.md").dropLast(1).toByteArray()) }
    }
    fun testPinnedGithubContractIsUnchanged() {
        val commit = "a".repeat(40)
        rejects { SkillZipArchive.read(zip("SKILL.md"), commit) }
        rejects { SkillZipArchive.read(zip("repo-${"b".repeat(40)}/SKILL.md"), commit) }
        assertEquals(setOf("SKILL.md"), SkillZipArchive.read(zip("repo-$commit/SKILL.md"), commit).keys)
        val repository = zip("repo-$commit/SKILL.md", "repo-$commit/.gitignore", "repo-$commit/.gitattributes")
        assertEquals(setOf("SKILL.md", ".gitignore", ".gitattributes"), SkillZipArchive.read(repository, commit).keys)
    }
    fun testStreamFailureAndOversizeAlwaysClose() {
        var closed = false
        val broken = object : java.io.InputStream() {
            override fun read(): Int = throw java.io.IOException("injected")
            override fun close() { closed = true }
        }
        try { LocalSkillZipImport.read { broken }; fail("broken read accepted") } catch (_: java.io.IOException) { }
        assertTrue(closed)
        closed = false
        val oversized = object : java.io.InputStream() {
            override fun read(): Int = 0
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int { bytes.fill(0); return length }
            override fun close() { closed = true }
        }
        rejects { LocalSkillZipImport.read { oversized } }
        assertTrue(closed)
    }
}
