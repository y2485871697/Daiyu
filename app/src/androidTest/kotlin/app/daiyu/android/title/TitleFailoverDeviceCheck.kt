package app.daiyu.android.title

import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import android.os.Looper
import app.daiyu.android.domain.*
import app.daiyu.android.model.NativeCompletionModel
import app.daiyu.android.model.ProviderProtocol
import app.daiyu.android.storage.ModelSettings
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.lang.reflect.Proxy
import java.net.URL
import java.security.cert.Certificate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection

/** Standalone Android regression. Production timer, transport and SQLite; no network or installed stores. */
object TitleFailoverDeviceCheck {
    private enum class Case { TIMEOUT, EXHAUSTED, REVOKE, REVOKE_AT_TIMEOUT, INTERRUPT, INTERRUPT_AT_TIMEOUT, RENAME }

    @Suppress("DEPRECATION")
    @JvmStatic fun main(args: Array<String>) {
        if (Looper.getMainLooper() == null) Looper.prepareMainLooper()
        val cases = if (args.isEmpty()) Case.entries else args.map { Case.valueOf(it) }
        // Independent workers allow real deadlines to elapse together and isolate interrupt status.
        cases.map { mode -> FutureTask { exercise(mode) }.also { Thread(it, mode.name).start() } }
            .forEach { it.get(50, TimeUnit.SECONDS) }
    }

    private fun exercise(mode: Case) = SQLiteDatabase.create(null).use { db ->
        db.execSQL("CREATE TABLE conversations(id TEXT PRIMARY KEY,title TEXT)")
        db.execSQL("CREATE TABLE messages(seq INTEGER PRIMARY KEY,id TEXT,conversation_id TEXT,run_id TEXT,role TEXT,status TEXT,blocks TEXT,history_segments TEXT)")
        db.execSQL("INSERT INTO conversations VALUES('a','新会话')")
        db.execSQL("INSERT INTO messages VALUES(1,'u','a','r','user','COMPLETED',?,'[]')",
            arrayOf("""[{"type":"text","item":"u","text":"question"}]"""))
        db.beginTransaction()
        try { SqliteTitleCommitAdapter.installSchema(db); db.setTransactionSuccessful() } finally { db.endTransaction() }
        val receipts = mutableListOf<ParentTitleUsage>()
        val commits = SqliteTitleCommitAdapter({ db }, ParentTitleUsagePort { _, receipt -> receipts.add(receipt) })
        val prefs = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences::class.java)) { _, method, values ->
            check(method.name == "getString"); values!![1]
        } as SharedPreferences
        val settings = TitleModelSettingsStore(prefs, { error("offline") }, { _, _, _ -> error("read only") }, mode.name)
        val owner = ConversationId("a"); val run = RunId("r")
        val user = Message(MessageId("u"), owner, run, Message.USER_ROLE,
            listOf(MessageBlock.Text("u", "question")), RunStatus.COMPLETED)
        val primary = ModelSettings("https://title.invalid", "first", "fixture", false, protocol = ProviderProtocol.CHAT_COMPLETIONS)
        val calls = mutableListOf<String>()
        lateinit var job: TitleJob
        lateinit var coordinator: TitleModelCoordinator
        val release = CountDownLatch(1)
        var waited = false
        val connection = object : HttpsURLConnection(URL(primary.endpoint)) {
            override fun connect() = Unit
            override fun disconnect() = release.countDown()
            override fun usingProxy() = false
            override fun getCipherSuite() = "fixture"
            override fun getLocalCertificates(): Array<Certificate>? = null
            override fun getServerCertificates(): Array<Certificate> = emptyArray()
            override fun getOutputStream() = ByteArrayOutputStream()
            override fun getResponseCode(): Int {
                calls.add("first")
                if (mode == Case.REVOKE) coordinator.revoke(job)
                if (mode == Case.INTERRUPT) Thread.currentThread().interrupt() // await consumes the flag
                if (!release.await(42, TimeUnit.SECONDS)) throw AssertionError("deadline did not disconnect")
                waited = true
                when (mode) {
                    Case.REVOKE_AT_TIMEOUT -> coordinator.revoke(job)
                    Case.INTERRUPT_AT_TIMEOUT -> Thread.currentThread().interrupt()
                    Case.RENAME -> db.execSQL("UPDATE conversations SET title='手动标题'")
                    else -> Unit
                }
                throw IOException("disconnected") // NativeCompletionModel translates cancellation to InterruptedException.
            }
        }
        coordinator = TitleModelCoordinator(settings, commits) { frozen ->
            if (frozen.model == "first") NativeCompletionModel(TitleModelCoordinator.requestSnapshot(frozen).asModelSettings(),
                { connection }, ConversationTitleModel.INSTRUCTIONS)
            else ModelPort { object : ModelSession {
                override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                    calls.add(frozen.model)
                    sink(ModelEvent.TextFinal("t", "备用标题"))
                    sink(ModelEvent.Usage(7, 2, null))
                }
                override fun cancel() = Unit
            } }
        }
        try {
            val prepared = checkNotNull(coordinator.prepare(owner, run, primary.requestSnapshot()).job)
            // Supply a frozen offline queue directly, without a provider directory or any credentials.
            job = if (mode == Case.EXHAUSTED) prepared else TitleJob(prepared.coordinatorIdentity, prepared.original,
                prepared.attempts + TitleAttempt(null, primary.copy(model = "backup").requestSnapshot()), prepared.configurationRevision, run)
            val start = System.nanoTime()
            val outcome = coordinator.generate(job, user)
            val interrupt = Thread.currentThread().isInterrupted
            val elapsed = (System.nanoTime() - start) / 1_000_000
            val title = db.rawQuery("SELECT title FROM conversations", null).use { check(it.moveToFirst()); it.getString(0) }
            println("$mode outcome=$outcome calls=$calls receipts=${receipts.size} interrupt=$interrupt elapsed_ms=$elapsed")
            check(outcome == when (mode) {
                Case.TIMEOUT -> TitleOutcome.SAVED
                Case.EXHAUSTED -> TitleOutcome.MODEL_FAILED
                Case.RENAME -> TitleOutcome.STALE
                else -> TitleOutcome.OWNER_REVOKED
            })
            if (mode != Case.REVOKE && mode != Case.INTERRUPT) check(waited && elapsed >= ConversationTitleModel.TIMEOUT_MS - 100)
            check(interrupt == (mode == Case.INTERRUPT || mode == Case.INTERRUPT_AT_TIMEOUT || mode == Case.REVOKE))
            check(calls == if (mode == Case.TIMEOUT) listOf("first", "backup") else listOf("first"))
            check(receipts.map { it.requestId } == job.attempts.take(calls.size).map { it.request.requestId })
            check(receipts.first().usage == null)
            if (mode == Case.TIMEOUT) check(receipts.last().usage == ModelEvent.Usage(7, 2, null))
            check(title == when (mode) { Case.TIMEOUT -> "备用标题"; Case.RENAME -> "手动标题"; else -> "新会话" })
            println("PASS $mode")
        } finally { coordinator.close() }
    }
}
