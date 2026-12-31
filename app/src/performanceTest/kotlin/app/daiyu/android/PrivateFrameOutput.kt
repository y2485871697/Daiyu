package app.daiyu.android

import android.app.Instrumentation
import android.os.Bundle
import android.os.Looper
import java.util.zip.CRC32

/** Only reduced, numeric one-lane records, after all measurement and owner drain.
 * One status per record. No copy in logcat, retry, raw frame page or file on the device.
 * The receiver checks order and the LF-terminated byte stream before reading the costs. */
internal class PrivateFrameOutput(private val driver: Instrumentation) {
    private val checksum = CRC32()
    private var bytes = 0L
    private var rows = 0
    private var finished = false
    private val field = Regex("[a-z][a-z0-9_]{0,80}=-?[0-9]{1,20}")

    init { check(Thread.currentThread() !== Looper.getMainLooper().thread) }

    private fun send(value: String) {
        driver.sendStatus(2, Bundle().apply { putString("dy_frame", value) })
    }

    fun row(line: String) {
        check(!finished && line.length in 1..3450)
        check(line.split(' ').all { field.matches(it) && !it.startsWith("dy_") })
        val record = "$line dy_seq=${++rows}"
        val data = (record + "\n").toByteArray(Charsets.US_ASCII)
        checksum.update(data)
        bytes += data.size
        send(record)
        // Limit queued watcher callbacks, never on the UI thread or during collection.
        if (rows % 8 == 0) Thread.sleep(8L)
    }

    fun finish() {
        check(!finished && rows > 0)
        finished = true
        send("dy_rows=$rows dy_bytes=$bytes dy_crc=${checksum.value}")
    }
}
