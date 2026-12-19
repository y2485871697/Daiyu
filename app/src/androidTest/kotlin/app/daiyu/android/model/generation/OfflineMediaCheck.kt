package app.daiyu.android.model.generation

import java.io.File
import java.io.FileOutputStream
import java.io.PrintStream
import org.junit.runner.JUnitCore

/** Physical-device entry point. Local fixtures only, no Context, installed app or credentials. */
object OfflineMediaCheck {
    @JvmStatic fun main(args: Array<String>) {
        require(args.size == 1)
        val file = File(File(args.single()).canonicalFile.parentFile, "offline-result.txt")
        require(file.createNewFile())
        val out = PrintStream(FileOutputStream(file), true)
        out.println("OFFLINE_MEDIA_START")
        System.setOut(out)
        System.setErr(out)
        val classes = listOf(MediaOutputRecognitionTest::class.java, MediaFieldTableTest::class.java, MediaFieldSafetyTest::class.java, ChatMediaParametersTest::class.java,
            GrokImageProfileRetainedTest::class.java, MediaCapabilityRulesTest::class.java,
            MediaCitationPathTest::class.java, MediaLookupDocumentTest::class.java,
            MediaLookupCatalogDeviceTest::class.java, MediaUnseenPublisherTest::class.java, MediaDiscoveryTest::class.java)
        var failures = 0
        for (suite in classes) {
            val result = JUnitCore.runClasses(suite)
            out.println("${suite.simpleName} tests=${result.runCount} failures=${result.failureCount} skipped=${result.ignoreCount}")
            for (f in result.failures) {
                out.println("${f.description.methodName}: ${f.exception.javaClass.simpleName}")
                f.exception.stackTrace.filter { it.className.startsWith("app.daiyu.") }.take(5).forEach { out.println(it) }
            }
            if (!result.wasSuccessful() || result.runCount < 1 || result.ignoreCount != 0) failures++
        }
        try {
            MediaOutputDeviceCheck.main(args)
        } catch (e: Throwable) {
            out.println("MediaOutputDeviceCheck: ${e.javaClass.simpleName}")
            e.stackTrace.filter { it.className.startsWith("app.daiyu.") }.take(6).forEach { out.println(it) }
            failures++
        }
        check(failures == 0)
        out.println("OFFLINE_MEDIA_OK")
    }
}
