package app.daiyu.android

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.os.Looper
import android.test.InstrumentationTestCase
import app.daiyu.android.domain.*
import app.daiyu.android.domain.tools.TaskAuthorization
import app.daiyu.android.integration.tools.TerminalJobPlan
import app.daiyu.android.integration.tools.TerminalJobSession
import app.daiyu.android.integration.tools.TerminalJobTransport
import java.io.File
import org.json.JSONObject
import app.daiyu.android.storage.*
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Real Controller + SQLite + credential store; no network and no reflected state gates. */
@Suppress("DEPRECATION")
class ControllerLifecycleTest:InstrumentationTestCase() {
    private class FixtureApplication(base:Context):Application() {
        init {attachBaseContext(base)}
        val balances = fixtureProviderBalances()
        var settingsRead:(()->Unit)?=null
        override fun getSharedPreferences(name:String,mode:Int):SharedPreferences {
            val raw=super.getSharedPreferences(name,mode)
            if(name!="model-settings") return raw
            return object:SharedPreferences by raw {
                override fun getAll():MutableMap<String,*> {
                    settingsRead?.also {settingsRead=null}?.invoke()
                    return raw.all
                }
            }
        }
    }
    private class Session(private val response: ((List<ToolOutput>, (ModelEvent)->Unit) -> Unit)? = null):ModelSession {
        val entered=CountDownLatch(1)
        val release=CountDownLatch(1)
        val sink=AtomicReference<((ModelEvent)->Unit)?>()
        override fun next(outputs:List<ToolOutput>,sink:(ModelEvent)->Unit) {
            this.sink.set(sink);entered.countDown()
            check(release.await(10,TimeUnit.SECONDS))
            if (response == null) sink(ModelEvent.TextDelta("body","answer")) else response.invoke(outputs, sink)
        }
        override fun cancel() {release.countDown()}
    }
    private data class Fixture(val app:FixtureApplication,val db:ConversationDatabase,
        val settings:ModelSettingsStore,val alias:String,val controller:ChatController,
        val calls:AtomicInteger,val sessions:MutableList<Session>)
    private val fixtures=mutableListOf<Fixture>()
    private fun main(work:()->Unit) {
        val failure=AtomicReference<Throwable?>()
        instrumentation.runOnMainSync {try {work()} catch(t:Throwable) {failure.set(t)}}
        failure.get()?.let {throw it}
    }
    private fun awaitState(f:Fixture,predicate:()->Boolean) {
        val done=CountDownLatch(1)
        val listener:()->Unit={if(predicate()) done.countDown()}
        main {f.controller.observe(listener);listener()}
        try {assertTrue("controller state timeout",done.await(10,TimeUnit.SECONDS));instrumentation.waitForIdleSync()}
        finally {main {f.controller.unobserve(listener)}}
    }
    private fun fresh(awaitRecovery:Boolean=true,
        approveJob: (Context, TerminalJobPlan, TaskAuthorization) -> TerminalJobSession =
            { app, plan, authorization -> TerminalJobSession.approve(app, plan, authorization) },
        beforeController:(ConversationDatabase)->Unit={}):Fixture {
        val id=UUID.randomUUID().toString()
        val app=FixtureApplication(testContext(instrumentation.targetContext,"controller-lifecycle-$id-"))
        val db=ConversationDatabase(app)
        val alias="app.daiyu.android.test.lifecycle.$id"
        val settings=ModelSettingsStore(app,alias)
        settings.save(ModelSettings("https://example.invalid","fixture-model","fixture-key",false))
        beforeController(db)
        val calls=AtomicInteger();val sessions=mutableListOf<Session>()
        val controller=ChatController(app,db,settings,app.getSharedPreferences("conversation-ui",0),{
            CatalogFixturePort {
                calls.incrementAndGet()
                synchronized(sessions) {sessions.removeAt(0)}
            }
        }, providerBalanceHost = { app.balances }, approveOrdinaryTerminalJob = approveJob)
        val f=Fixture(app,db,settings,alias,controller,calls,sessions)
        fixtures.add(f)
        if(awaitRecovery) awaitState(f) {controller.ready}
        return f
    }
    private fun session(f:Fixture)=Session().also {synchronized(f.sessions) {f.sessions.add(it)}}
    private fun rejects(work:()->Unit) {
        try {work();fail("runtime gate must reject")} catch(_:IllegalStateException) {}
    }
    override fun tearDown() {
        try {fixtures.forEach {f->
            synchronized(f.sessions) {f.sessions.forEach {it.release.countDown()}}
            f.controller.stop();f.controller.close();f.app.balances.close();f.db.close()
            f.app.deleteDatabase("conversations.db")
            f.app.getSharedPreferences("model-settings",0).edit().clear().commit()
            f.app.getSharedPreferences("conversation-ui",0).edit().clear().commit()
            val keys=java.security.KeyStore.getInstance("AndroidKeyStore").apply {load(null)}
            java.util.Collections.list(keys.aliases()).filter {it==f.alias || it.startsWith("${f.alias}.")}.forEach {keys.deleteEntry(it)}
        }} finally {super.tearDown()}
    }
    fun testModelAsyncDoesNotBlockTheNextReplyOrWorkspaceBinding() {
        val jobId = UUID.randomUUID().toString()
        val processDone = CountDownLatch(1)
        val watching = CountDownLatch(1)
        val launches = AtomicInteger()
        val closes = AtomicInteger()
        val backend = object : TerminalJobTransport {
            override fun execute(name: String, arguments: JSONObject): JSONObject = when (name) {
                "terminal_open" -> JSONObject().put("ok", true).put("session_id", "original")
                "terminal_exec" -> {
                    check(arguments.getString("mode") == "async")
                    launches.incrementAndGet()
                    JSONObject().put("ok", true).put("state", "dispatched").put("job_id", jobId)
                }
                else -> error("unexpected operation")
            }
            override fun inspect(id: String) = JSONObject().put("ok", id == jobId).put("job_id", id)
                .put("state", if (processDone.count == 0L) "exited" else "running")
            override fun stop(id: String): JSONObject = error("reply must not stop this job")
            override fun close() { closes.incrementAndGet() }
            override fun awaitOrdinaryTermination(timeoutMillis: Long): Boolean = processDone.count == 0L
            override fun awaitManagedAsyncTermination(id: String, timeoutMillis: Long): Boolean {
                check(id == jobId)
                watching.countDown()
                return processDone.await(timeoutMillis, TimeUnit.MILLISECONDS)
            }
        }
        val f = fresh(approveJob = { _, plan, approval -> TerminalJobSession.approved(plan, approval) { backend } })
        val c = f.db.create("default")
        val root = File(f.app.filesDir, "workspace").canonicalFile
        val original = File(root, "old")
        val future = File(root, "new")
        assertTrue(original.mkdirs()); assertTrue(future.mkdirs())
        try {
            assertTrue(f.controller.saveWorkspaceOnWorker(c.id, null, "private", original.path))
            val originalBinding = f.controller.workspaceEditorOnWorker(c.id).binding
            var round = 0
            val first = Session { _, sink ->
                if (round++ == 0) sink(ModelEvent.ToolReady(ToolInvocation(ToolCallId("async-once"), TerminalJobSession.START,
                    JSONObject().put("command", "printf test").put("environment", "android").put("mode", "async").toString())))
                else sink(ModelEvent.TextDelta("body", "job accepted"))
            }
            synchronized(f.sessions) { f.sessions.add(first) }
            first.release.countDown()
            assertNotNull(f.controller.send(c, "start background job"))
            assertTrue("background observer did not start", watching.await(10, TimeUnit.SECONDS))
            awaitState(f) { f.controller.activeFor(c.id) == null }
            val originalJob = f.controller.terminalJobRuns(c.id).single()
            assertEquals(jobId, originalJob.jobId)
            assertEquals(original.path, originalJob.plan.configuration.workingDirectory?.canonicalPath)
            assertEquals("running", f.controller.inspectTerminalJobOnWorker(c.id, originalJob).getString("state"))
            assertEquals(0, closes.get())
            assertTrue(f.controller.parallelTextAvailable(c.id))
            assertFalse(f.controller.taskConfigurationBusy(c.id))
            assertTrue(f.controller.saveWorkspaceOnWorker(c.id, originalBinding, "private", future.path))
            assertTrue(f.controller.conversationDeletionBlocked(c.id))
            val entry = f.controller.workspaceDirectoryOnWorker("private", root.path).entries.single { it.name == "old" }
            try {
                f.controller.modifyWorkspaceEntryOnWorker("private", root.path, entry, "moved") { false }
                fail("the original job still owns this workspace")
            } catch (_: ChatController.TerminalWorkspaceInUse) { }
            assertTrue(original.isDirectory)
            val second = session(f)
            second.release.countDown()
            assertNotNull(f.controller.send(c, "continue while collecting"))
            awaitState(f) { f.controller.activeFor(c.id) == null }
            assertEquals(1, launches.get())
            assertEquals(0, closes.get())
            processDone.countDown()
            awaitState(f) { !f.controller.conversationDeletionBlocked(c.id) }
            assertSame(originalJob, f.controller.terminalJobRuns(c.id).single())
            assertEquals("exited", f.controller.inspectTerminalJobOnWorker(c.id, originalJob).getString("state"))
        } finally {
            processDone.countDown()
        }
    }

    fun testReentrantSendAndDataTaskCannotReserveTwiceDuringSettingsRead() {
        val f=fresh();val c=f.db.create("default");f.db.draft(c.id,"retained until accepted")
        val s=session(f);var checks=0
        f.app.settingsRead={
            assertNull(f.controller.send(c,"duplicate"))
            rejects {f.controller.dataTask {fail("must not queue during prepare");"unexpected"}}
            rejects {f.controller.previewImportedConfiguration()}
            checks++
        }
        assertNotNull(f.controller.send(c,"first"))
        assertEquals(1,checks);assertTrue(s.entered.await(5,TimeUnit.SECONDS))
        assertEquals(2,f.db.messages(c.id).size);assertEquals("",f.db.conversations().single().draft)
        assertNull(f.controller.send(c,"duplicate after receipt"))
        assertEquals(1,f.calls.get());s.release.countDown();awaitState(f) {f.controller.active==null}
        assertEquals(2,f.db.messages(c.id).size)
    }
    fun testConcurrentSendRechecksGateBeforeSecondPersistentReceipt() {
        val f=fresh();val c=f.db.create("default");val s=session(f)
        val reading=CountDownLatch(1);val release=CountDownLatch(1)
        val firstResult=AtomicReference<Conversation?>();val secondResult=AtomicReference<Conversation?>()
        val secondStarted=CountDownLatch(1);val secondFinished=CountDownLatch(1)
        val failure=AtomicReference<Throwable?>()
        f.app.settingsRead={reading.countDown();check(release.await(10,TimeUnit.SECONDS))}
        val first=Thread {try {firstResult.set(f.controller.send(c,"first"))} catch(t:Throwable) {failure.set(t)}}
        val second=Thread {
            secondStarted.countDown()
            try {secondResult.set(f.controller.send(c,"second"))} catch(t:Throwable) {failure.set(t)}
            finally {secondFinished.countDown()}
        }
        first.start()
        try {
            assertTrue(reading.await(5,TimeUnit.SECONDS));second.start()
            assertTrue(secondStarted.await(5,TimeUnit.SECONDS))
            // Reservation is a short gate, never a monitor held over settings/model I/O.
            assertTrue("second send must reject while the first preparation is still blocked",
                secondFinished.await(5,TimeUnit.SECONDS))
            release.countDown();first.join(5000);second.join(5000)
            assertFalse(first.isAlive);assertFalse(second.isAlive);failure.get()?.let {throw it}
            assertNotNull(firstResult.get());assertNull(secondResult.get())
            assertTrue(s.entered.await(5,TimeUnit.SECONDS));assertEquals(2,f.db.messages(c.id).size)
            assertEquals(1,f.calls.get())
        } finally {release.countDown();s.release.countDown();first.join(5000);if(second.state!=Thread.State.NEW) second.join(5000)}
        awaitState(f) {f.controller.active==null}
    }
    fun testBusyFailureRetainsDraftAndReleasesGateOnMainThread() {
        val f=fresh();val c=f.db.create("default");f.db.draft(c.id,"unsent")
        val entered=CountDownLatch(1);val release=CountDownLatch(1);val threads=AtomicInteger()
        val listener:()->Unit={if(Looper.myLooper()!=Looper.getMainLooper()) threads.incrementAndGet()}
        main {f.controller.observe(listener);f.controller.dataTask(importing=true) {
            entered.countDown();check(release.await(10,TimeUnit.SECONDS));throw java.io.IOException("synthetic")
        }}
        try {
            assertTrue(entered.await(5,TimeUnit.SECONDS))
            assertNull(f.controller.send(c,"unsent"))
            main {
                rejects {f.controller.dataTask {"must not run"}}
                rejects {f.controller.previewImportedConfiguration()}
            }
            assertEquals("unsent",f.db.conversations().single().draft);assertTrue(f.db.messages(c.id).isEmpty())
        } finally {release.countDown()}
        awaitState(f) {!f.controller.dataBusy}
        main { assertEquals("备份读取或附件写入失败", f.controller.dataNotice) }
        assertEquals(0L,f.controller.dataRevision);assertEquals(0,threads.get());assertEquals(0,f.calls.get())
        main {f.controller.unobserve(listener)}
        val s=session(f);assertNotNull(f.controller.send(c,"unsent"))
        assertTrue(s.entered.await(5,TimeUnit.SECONDS));s.release.countDown();awaitState(f) {f.controller.active==null}
    }
    fun testCredentialHistoryAndTransactionFailuresPreserveDraftWithoutModelOpen() {
        val f=fresh();val c=f.db.create("default");f.db.draft(c.id,"keep draft");f.db.draft("keep composer")
        f.app.getSharedPreferences("model-settings",0).edit().putBoolean("credential-rebind-required",true).commit()
        assertNull(f.controller.send(c,"keep draft"))
        assertTrue(f.controller.problem?.contains("已保存密钥不可用")==true)
        assertTrue(f.app.getSharedPreferences("model-settings",0).edit()
            .remove("credential-rebind-required").commit())
        // A real transaction failure must roll back clearing the conversation draft.
        f.db.writableDatabase.execSQL("CREATE TRIGGER reject_send BEFORE INSERT ON messages BEGIN SELECT RAISE(ABORT,'fixture'); END")
        assertNull(f.controller.send(c,"keep draft"));assertNull(f.controller.send(null,"keep composer"))
        assertEquals("keep draft",f.db.conversations().single().draft);assertEquals("keep composer",f.db.draft())
        assertEquals(1,f.db.conversations().size);assertTrue(f.db.messages(c.id).isEmpty());assertNull(f.controller.active)
        assertEquals(0,f.calls.get())
        f.db.writableDatabase.execSQL("DROP TRIGGER reject_send")
        // Corrupt a historical row only after accepting and finishing a normal run.
        val s=session(f)
        val accepted = f.controller.send(c,"accepted")
        assertNotNull("post-rollback send denied: ready=${f.controller.ready} busy=${f.controller.dataBusy} " +
            "run=${f.controller.active != null} mutationsAvailable=${f.controller.messageMutationsAvailable(c.id)} " +
            "modelOpens=${f.calls.get()}", accepted)
        assertTrue(s.entered.await(5,TimeUnit.SECONDS));s.release.countDown();awaitState(f) {f.controller.active==null}
        f.db.draft(c.id,"history read failure");f.db.writableDatabase.execSQL("UPDATE messages SET blocks='not-json'")
        assertNull(f.controller.send(c,"history read failure"))
        assertEquals("上下文或摘要准备失败",f.controller.problem)
        assertEquals("history read failure",f.db.conversations().single().draft);assertEquals(1,f.calls.get())
        assertEquals("keep composer",f.db.draft());assertNull(f.controller.active)
        f.db.readableDatabase.rawQuery("SELECT blocks FROM messages WHERE conversation_id=?",
            arrayOf(c.id.value)).use { rows ->
            assertEquals(2,rows.count)
            while(rows.moveToNext()) assertEquals("not-json",rows.getString(0))
        }
    }
    fun testStartupGateWaitsForRealRecoveryAndNeverReplaysInterruptedRun() {
        val f=fresh(awaitRecovery=false) {db->
            val c=db.create("default");val run=RunId("interrupted")
            val user=Message(MessageId("interrupted-user"),c.id,run,"user",listOf(MessageBlock.Text("u","old request")),RunStatus.COMPLETED)
            val reply=Message(MessageId("interrupted-reply"),c.id,run,"assistant",emptyList(),RunStatus.RUNNING)
            db.send(user,reply);db.draft("pending draft")
            // Hold the writable SQLite connection on this instrumentation thread.
            // The Controller recovery worker cannot finish until endTransaction below.
            db.writableDatabase.beginTransaction()
        }
        try {
            assertFalse(f.controller.ready)
            f.app.settingsRead={fail("startup gate must precede settings read")}
            assertNull(f.controller.send(null,"pending draft"))
            main {
                rejects {f.controller.dataTask {"unexpected"}}
                rejects {f.controller.previewImportedConfiguration()}
            }
        } finally {f.db.writableDatabase.endTransaction();f.app.settingsRead=null}
        awaitState(f) {f.controller.ready}
        assertNull(f.controller.problem);assertNull(f.controller.active);assertEquals(0,f.calls.get())
        assertEquals("pending draft",f.db.draft())
        val messages=f.db.messages(f.db.conversations().single().id)
        assertEquals(RunStatus.INTERRUPTED,messages.last().second.status)
    }
    fun testCloseWhileRecoveryIsPendingCannotPublishReadyAfterShutdown() {
        val f=fresh(awaitRecovery=false) {db->db.draft("pending close");db.writableDatabase.beginTransaction()}
        val closing=CountDownLatch(1);val failure=AtomicReference<Throwable?>()
        val closer=Thread {closing.countDown();try {f.controller.close()} catch(t:Throwable) {failure.set(t)}}
        closer.start()
        try {
            assertTrue(closing.await(5,TimeUnit.SECONDS))
            val deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5)
            while(closer.state!=Thread.State.TIMED_WAITING && closer.isAlive && System.nanoTime()<deadline) Thread.yield()
            // awaitTermination is reached only after closing the Controller's admission gate.
            assertEquals(Thread.State.TIMED_WAITING,closer.state)
        } finally {f.db.writableDatabase.endTransaction();closer.join(5000)}
        assertFalse(closer.isAlive);failure.get()?.let {throw it}
        instrumentation.waitForIdleSync();assertFalse(f.controller.ready);assertNull(f.controller.active)
        assertNull(f.controller.send(null,"pending close"))
        main {rejects {f.controller.dataTask {"unexpected"}}}
        assertEquals(0,f.calls.get())
    }
    fun testRecoveryFailureRejectsAllIdleOperationsWithoutReadingSettings() {
        val f=fresh {db->db.draft("preserved");db.writableDatabase.execSQL("DROP TABLE messages")}
        assertTrue(f.controller.problem?.startsWith("会话恢复失败")==true)
        f.app.settingsRead={fail("recovery gate must precede credential read")}
        assertNull(f.controller.send(null,"preserved"))
        main {
            rejects {f.controller.dataTask {"unexpected"}}
            rejects {f.controller.previewImportedConfiguration()}
        }
        assertEquals("preserved",f.db.draft());assertFalse(f.controller.dataBusy);assertEquals(0,f.calls.get())
    }
    fun testRemovedObserverIsSkippedInSameDispatchAndFailureDoesNotSuppressOthers() {
        val f=fresh();val removed=AtomicInteger();val delivered=CountDownLatch(1)
        val second:()->Unit={removed.incrementAndGet()}
        val first:()->Unit={f.controller.unobserve(second);throw IllegalStateException("observer failure")}
        val third:()->Unit={delivered.countDown()}
        main {
            f.controller.observe(first);f.controller.observe(second);f.controller.observe(third)
            f.controller.dataTask {"done"}
        }
        assertTrue(delivered.await(5,TimeUnit.SECONDS));awaitState(f) {!f.controller.dataBusy}
        assertEquals(0,removed.get())
        main {f.controller.unobserve(first);f.controller.unobserve(third)}
    }
    fun testCloseInvalidatesQueuedDataCompletionAndCannotReopenDatabaseThroughSend() {
        val f=fresh();f.db.draft("closed draft");val notices=AtomicInteger()
        main {
            f.controller.observe {notices.incrementAndGet()}
            f.controller.dataTask(importing=true) {"queued completion"}
            // Main looper cannot consume the completion before this close drains the worker.
            f.controller.close()
            assertFalse(f.controller.ready);assertFalse(f.controller.dataBusy);assertNull(f.controller.active)
            rejects {f.controller.dataTask {"unexpected"}}
            rejects {f.controller.previewImportedConfiguration()}
            f.controller.close()
        }
        instrumentation.waitForIdleSync()
        assertNull(f.controller.send(null,"closed draft"))
        assertEquals(0,notices.get());assertNull(f.controller.dataNotice);assertEquals(0L,f.controller.dataRevision)
        assertEquals(0,f.calls.get())
        val reopened=ConversationDatabase(f.app)
        try {assertEquals("closed draft",reopened.draft());assertTrue(reopened.conversations().isEmpty())}
        finally {reopened.close()}
    }
    fun testOldSessionCallbacksCannotPolluteNextConversationOrClosedController() {
        val f=fresh();val a=f.db.create("default");val b=f.db.create("default");f.db.draft(b.id,"B draft")
        val old=session(f);assertNotNull(f.controller.send(a,"A"))
        assertTrue(old.entered.await(5,TimeUnit.SECONDS))
        assertNull(f.controller.send(b,"B draft"));main {f.controller.stop()}
        awaitState(f) {f.controller.active==null}
        assertEquals("B draft",f.db.conversations().first {it.id==b.id}.draft)
        val next=session(f);assertNotNull(f.controller.send(b,"B draft"))
        assertTrue(next.entered.await(5,TimeUnit.SECONDS));val active=f.controller.active
        old.sink.get()!!.invoke(ModelEvent.TextDelta("late","must not appear"))
        assertEquals(active,f.controller.active);assertEquals(2,f.db.messages(b.id).size)
        val closingOwner = checkNotNull(active)
        main {
            f.controller.close()
            assertFalse(f.controller.ready)
            assertFalse(f.controller.isRunUnfenced(closingOwner))
            next.sink.get()!!.invoke(ModelEvent.TextDelta("late","closed"))
        }
        f.controller.close() // Off-main close waits for the already-fenced run to drain.
        assertNull(f.controller.active)
        assertEquals(2,f.calls.get())
    }
    private fun awaitController(controller:ChatController) {
        val ready=CountDownLatch(1);val listener:()->Unit={if(controller.ready) ready.countDown()}
        main {controller.observe(listener);listener()}
        try {assertTrue(ready.await(10,TimeUnit.SECONDS));instrumentation.waitForIdleSync()}
        finally {main {controller.unobserve(listener)}}
    }
    private fun another(f:Fixture):ChatController = ChatController(f.app,ConversationDatabase(f.app),f.settings,
        f.app.getSharedPreferences("conversation-ui",0),{error("replacement must not replay")},
        providerBalanceHost = { f.app.balances })
    fun testSecondControllerRejectsWithoutInterruptingActiveOwner() {
        val f=fresh();val session=session(f)
        assertNotNull(f.controller.send(null,"active"))
        assertTrue(session.entered.await(5,TimeUnit.SECONDS));val active=f.controller.active!!
        val before=f.db.messages(active.conversationId)
        val blocked=another(f)
        try {
            awaitController(blocked);assertTrue(blocked.problem!!.startsWith("会话恢复失败"))
            assertNull(blocked.send(null,"must not send"))
            main {rejects {blocked.dataTask {"no"}}}
            assertEquals(before,f.db.messages(active.conversationId));assertEquals(1,f.calls.get())
            blocked.close()
            assertEquals(before,f.db.messages(active.conversationId))
            session.release.countDown();awaitState(f) {f.controller.active==null}
            assertEquals(RunStatus.COMPLETED,f.db.messages(active.conversationId).last().second.status)
        } finally {session.release.countDown();blocked.close()}
    }
    private fun memorySession(f: Fixture): Session = Session { _, sink ->
        sink(ModelEvent.TextDelta("body", "saved before memory stop"))
        throw OutOfMemoryError("fixture: after checkpoint")
    }.also { synchronized(f.sessions) { f.sessions.add(it) } }

    private fun sendDraftAfterStop(f: Fixture): ChatController.TextSendResult {
        val owner = f.db.conversations().single()
        val ticket = ChatController.TextSendTicket()
        val result = AtomicReference<ChatController.TextSendResult>()
        val done = CountDownLatch(1)
        main {
            assertTrue(f.controller.sendText(owner, 1, 1, owner.draft, ticket) {
                result.set(it); f.controller.acknowledgeTextSend(ticket); done.countDown()
            })
            assertFalse(f.controller.sendText(owner, 1, 1, owner.draft) { fail("double admission") })
        }
        assertTrue(done.await(10, TimeUnit.SECONDS))
        return result.get()
    }

    fun testMemoryStopReleasesOnlyAfterCheckpointAndAllowsAnExplicitNewTurn() {
        val f = fresh(); val failed = memorySession(f)
        val saved = checkNotNull(f.controller.send(null, "first"))
        assertTrue(failed.entered.await(5, TimeUnit.SECONDS))
        f.db.draft(saved.id, "continue")
        val screen = Any()
        f.controller.replyAdmission.surface(screen, saved.id)
        f.controller.replyAdmission.publish(checkNotNull(f.controller.activeFor(saved.id)).copy(
            blocks = listOf(MessageBlock.Text("body", "unconfirmed progress"))))
        assertTrue(f.controller.replyAdmission.pending(saved.id))
        failed.release.countDown()
        awaitState(f) { f.controller.activeFor(saved.id) == null }
        assertFalse(f.controller.replyAdmission.pending(saved.id))
        f.controller.replyAdmission.detach(screen)
        val interrupted = f.db.messages(saved.id).last().second
        assertEquals(RunStatus.INTERRUPTED, interrupted.status)
        assertTrue(interrupted.error.orEmpty().contains("内存不足"))
        assertEquals("saved before memory stop", (interrupted.blocks.single() as MessageBlock.Text).text)
        assertEquals(interrupted, SQLiteRuntimeStore.readCheckpointSnapshot(f.db.readableDatabase, interrupted.id.value)!!.message)
        assertEquals("continue", f.db.conversations().single().draft)
        assertEquals(1, f.calls.get()); assertTrue(f.controller.parallelTextAvailable(saved.id))
        val next = session(f)
        try {
            assertTrue(sendDraftAfterStop(f) is ChatController.TextSendResult.Accepted)
            assertTrue(next.entered.await(5, TimeUnit.SECONDS))
        } finally { next.release.countDown() }
        awaitState(f) { f.controller.activeFor(saved.id) == null }
        val rows = f.db.messages(saved.id).map { it.second }
        assertEquals(4, rows.size); assertEquals(interrupted, rows[1])
        assertEquals(RunStatus.COMPLETED, rows.last().status); assertEquals(2, f.calls.get())
    }

    fun testFailedMemorySealRollsBackKeepsDraftAndRetriesOnlyOnNewSend() {
        val f = fresh(); val failed = memorySession(f)
        val saved = checkNotNull(f.controller.send(null, "first"))
        assertTrue(failed.entered.await(5, TimeUnit.SECONDS))
        f.db.draft(saved.id, "continue")
        f.db.writableDatabase.execSQL("CREATE TRIGGER block_seal BEFORE UPDATE ON runtime_checkpoints WHEN NEW.phase='TERMINAL' BEGIN SELECT RAISE(ABORT,'injected'); END")
        failed.release.countDown()
        awaitState(f) { f.controller.activeFor(saved.id)?.error.orEmpty().contains("暂时无法核对历史") }
        assertFalse(f.controller.parallelTextAvailable(saved.id))
        assertTrue(sendDraftAfterStop(f) is ChatController.TextSendResult.Rejected)
        val running = f.db.messages(saved.id).last().second
        assertEquals(RunStatus.RUNNING, running.status)
        assertEquals(running, SQLiteRuntimeStore.readCheckpointSnapshot(f.db.readableDatabase, running.id.value)!!.message)
        assertEquals(2, f.db.messages(saved.id).size); assertEquals(1, f.calls.get())
        assertEquals("continue", f.db.conversations().single().draft)
        assertTrue(f.controller.localSendFailure(saved.id)!!.details.contains("暂时无法核对历史"))
        f.db.writableDatabase.execSQL("DROP TRIGGER block_seal")
        val next = session(f)
        try {
            assertTrue(sendDraftAfterStop(f) is ChatController.TextSendResult.Accepted)
            assertTrue(next.entered.await(5, TimeUnit.SECONDS))
        } finally { next.release.countDown() }
        awaitState(f) { f.controller.activeFor(saved.id) == null }
        assertEquals(RunStatus.INTERRUPTED, f.db.messages(saved.id)[1].second.status)
        assertEquals(4, f.db.messages(saved.id).size); assertEquals(2, f.calls.get())
        assertNull(f.controller.localSendFailure(saved.id))
    }

    fun testUncertainTerminalInterruptsUiButRetainsCheckpointAndBlocksNewWork() {
        val f=fresh();val session=session(f)
        assertNotNull(f.controller.send(null,"accepted"))
        assertTrue(session.entered.await(5,TimeUnit.SECONDS));val active=f.controller.active!!
        f.db.writableDatabase.execSQL("CREATE TRIGGER reject_terminal BEFORE UPDATE ON runtime_checkpoints WHEN NEW.phase='TERMINAL' BEGIN SELECT RAISE(ABORT,'injected'); END")
        session.release.countDown();awaitState(f) {f.controller.active?.error?.startsWith("保存失败")==true}
        assertEquals(RunStatus.INTERRUPTED, f.controller.active?.status)
        assertNull(f.controller.runState(checkNotNull(f.controller.active)))
        val persisted=f.db.messages(active.conversationId).last().second
        assertEquals(RunStatus.RUNNING,persisted.status);assertEquals("answer",(persisted.blocks.single() as MessageBlock.Text).text)
        assertNull(f.controller.send(null,"must not send"))
        main {rejects {f.controller.dataTask {"no"}}}
        assertEquals(1,f.calls.get())
        f.db.writableDatabase.execSQL("DROP TRIGGER reject_terminal")
        f.controller.close()
        val replacement=another(f)
        try {
            awaitController(replacement);assertNull(replacement.problem);assertNull(replacement.active)
            val recovered=replacement.database.messages(active.conversationId).last().second
            assertEquals(RunStatus.INTERRUPTED,recovered.status);assertEquals(persisted.blocks,recovered.blocks)
            assertEquals(1,f.calls.get())
        } finally {replacement.close()}
    }
    fun testCloseTimeoutKeepsLeaseUntilWorkerActuallyExitsAndCloseCanRetry() {
        val f=fresh();val entered=CountDownLatch(1);val release=CountDownLatch(1)
        main {f.controller.dataTask {entered.countDown();check(release.await(25,TimeUnit.SECONDS));"finished"}}
        assertTrue(entered.await(5,TimeUnit.SECONDS))
        val failure=AtomicReference<Throwable?>();val closer=Thread {try {f.controller.close()} catch(t:Throwable) {failure.set(t)}}
        closer.start();closer.join(12_000)
        try {
            assertFalse(closer.isAlive);assertTrue(failure.get() is IllegalStateException)
            val blocked=another(f)
            try {awaitController(blocked);assertTrue(blocked.problem!!.startsWith("会话恢复失败"))}
            finally {blocked.close()}
        } finally {release.countDown();closer.join(5000);f.controller.close()}
        val replacement=another(f)
        try {awaitController(replacement);assertNull(replacement.problem)} finally {replacement.close()}
    }

}
