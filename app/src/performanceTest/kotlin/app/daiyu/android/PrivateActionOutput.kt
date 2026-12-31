package app.daiyu.android

import android.app.Instrumentation
import android.os.Bundle
import android.os.Looper

/** Live boundary receipts for the single-lane replay only. Not the frame ledger.
 * One synchronous send in place of each live log, after the action timer and
 * counters stop. No sleep, queue, second source or replay of lost statuses. */
internal class PrivateActionOutput(private val driver: Instrumentation) {
    private val field = Regex("iso_[a-z][a-z0-9_]{0,75}=-?[0-9]{1,20}")
    private var sent = 0

    fun row(line: String) {
        check(Thread.currentThread() !== Looper.getMainLooper().thread)
        val step = sent / 2 + 1
        val lead = if (sent % 2 == 0) "iso_cost" else "iso_step"
        check(step <= 11 && line.length <= 1024 && line.startsWith("$lead=$step "))
        check(line.split(' ').all(field::matches))
        driver.sendStatus(2, Bundle().apply { putString("dy_action", line) })
        sent++
    }

    fun requireComplete() = check(sent == 22)
}
