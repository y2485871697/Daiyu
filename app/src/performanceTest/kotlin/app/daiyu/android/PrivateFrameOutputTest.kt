package app.daiyu.android

import android.content.pm.ApplicationInfo
import android.os.Build
import android.test.InstrumentationTestCase
import androidx.test.platform.app.InstrumentationRegistry

/** Cloud-only transport fixture. No conversation, collector, gesture or performance verdict. */
@Suppress("DEPRECATION")
class PrivateFrameOutputTest : InstrumentationTestCase() {
    fun testNumericTransport() {
        val target = instrumentation.targetContext
        check(target.packageName == "app.daiyu.android.synthetic" &&
            instrumentation.context.packageName == "${target.packageName}.test")
        check(Build.VERSION.SDK_INT == 34 && target.applicationInfo.isProfileableByShell)
        check(target.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0)
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("frameWireFixture") == "v1" && args.getString("privateChatDigest") == null)
        val actions = PrivateActionOutput(instrumentation)
        for (step in 1..11) {
            actions.row("iso_cost=$step iso_samples_action=2")
            actions.row("iso_step=$step iso_us=123 iso_front=-1")
        }
        actions.requireComplete()
        val output = PrivateFrameOutput(instrumentation)
        val columns = (0 until 240).joinToString("") { " k$it=12345678" }
        repeat(8192) { i ->
            val width = if (i % 32 == 0) columns.length else columns.indexOf(" k30=")
            output.row("fixture_i=$i" + columns.substring(0, width))
        }
        output.finish()
    }
}
