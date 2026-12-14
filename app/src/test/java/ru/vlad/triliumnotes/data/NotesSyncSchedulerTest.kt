package ru.vlad.triliumnotes.data

import android.content.Context
import android.content.ContextWrapper
import androidx.work.Configuration
import androidx.work.CoroutineWorker
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue

@RunWith(RobolectricTestRunner::class)
class NotesSyncSchedulerTest {
    private lateinit var directory: File
    private lateinit var context: Context
    private lateinit var services: NotesServices
    private lateinit var manager: WorkManager
    private val runs = ConcurrentLinkedQueue<Run>()
    private val singleton = NotesServices::class.java.getDeclaredField("instance").apply { isAccessible = true }
    private var previousServices: Any? = null
    private data class Run(val body: String?, val finish: CompletableDeferred<Unit> = CompletableDeferred())

    @Before fun start() {
        directory = Files.createTempDirectory("notes-scheduler-test").toFile()
        context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getFilesDir(): File = directory
        }
        services = NotesServices(context, TriliumApi("http://127.0.0.1:1", "test-token"), "http://127.0.0.1:1")
        previousServices = singleton.get(null)
        singleton.set(null, services)
        val factory = object : WorkerFactory() {
            override fun createWorker(appContext: Context, workerClassName: String,
                workerParameters: WorkerParameters): ListenableWorker? {
                if (workerClassName != NotesSyncWorker::class.java.name) return null
                return object : CoroutineWorker(appContext, workerParameters) {
                    override suspend fun doWork(): Result {
                        val run = Run(services.repository.cachedNote("draftAAA")?.html)
                        runs += run
                        // Model a worker that has taken its final outbox snapshot
                        // and is about to return success when another edit arrives.
                        run.finish.await()
                        return Result.success()
                    }
                }
            }
        }
        WorkManagerTestInitHelper.initializeTestWorkManager(context, Configuration.Builder()
            .setExecutor(SynchronousExecutor()).setTaskExecutor(SynchronousExecutor())
            .setWorkerFactory(factory).build())
        manager = WorkManager.getInstance(context)
    }

    @After fun stop() {
        runs.forEach { it.finish.complete(Unit) }
        manager.cancelAllWork().result.get()
        singleton.set(null, previousServices)
        directory.deleteRecursively()
    }

    @Test fun burstOfDurableEditsBehindARunningWorkerKeepsExactlyOneSuccessor() = runBlocking {
        services.repository.createWithId("root", "Draft", "<p>Initial</p>", "draftAAA", "branchAAA")
        NotesSyncScheduler.schedulePending(context).result.get()
        val first = active().single()
        driver().setAllConstraintsMet(first.id)
        awaitState(first.id, WorkInfo.State.RUNNING)
        withTimeout(5_000) { while (runs.isEmpty()) kotlinx.coroutines.yield() }
        assertEquals("<p>Initial</p>", runs.single().body)

        repeat(20) { index ->
            services.repository.saveDraft("draftAAA", "Draft", "<p>Durable $index</p>")
            NotesSyncScheduler.scheduleDraftPending(context).await()
            val queued = active()
            assertEquals(2, queued.size)
            assertEquals(1, queued.count { it.state == WorkInfo.State.RUNNING })
            assertEquals(1, queued.count { it.state == WorkInfo.State.BLOCKED })
        }
        val successor = active().single { it.id != first.id }
        runs.single().finish.complete(Unit)
        awaitState(first.id, WorkInfo.State.SUCCEEDED)
        driver().setInitialDelayMet(successor.id)
        driver().setAllConstraintsMet(successor.id)
        awaitState(successor.id, WorkInfo.State.RUNNING)
        withTimeout(5_000) { while (runs.size != 2) kotlinx.coroutines.yield() }
        assertEquals("<p>Durable 19</p>", runs.last().body)
        assertTrue(manager.getWorkInfosForUniqueWork(NotesSyncScheduler.PENDING_WORK_NAME).get()
            .none { it.state == WorkInfo.State.CANCELLED })
        runs.last().finish.complete(Unit)
        awaitState(successor.id, WorkInfo.State.SUCCEEDED)
        assertTrue(active().isEmpty())
    }

    @Test fun offlineTypingReusesTheQueuedJobAndItsNextExecutionReadsTheLatestDraft() = runBlocking {
        services.repository.createWithId("root", "Draft", "<p>Initial</p>", "draftAAA", "branchAAA")
        repeat(20) { index ->
            services.repository.saveDraft("draftAAA", "Draft", "<p>Offline $index</p>")
            NotesSyncScheduler.scheduleDraftPending(context).await()
            assertEquals(1, active().size)
        }
        val queued = active().single()
        assertEquals(WorkInfo.State.ENQUEUED, queued.state)
        driver().setInitialDelayMet(queued.id)
        driver().setAllConstraintsMet(queued.id)
        awaitState(queued.id, WorkInfo.State.RUNNING)
        withTimeout(5_000) { while (runs.isEmpty()) kotlinx.coroutines.yield() }
        assertEquals("<p>Offline 19</p>", runs.single().body)
        runs.single().finish.complete(Unit)
        awaitState(queued.id, WorkInfo.State.SUCCEEDED)
    }

    private fun active(): List<WorkInfo> = manager
        .getWorkInfosForUniqueWork(NotesSyncScheduler.PENDING_WORK_NAME).get().filter { !it.state.isFinished }
    private fun driver() = requireNotNull(WorkManagerTestInitHelper.getTestDriver(context))
    private suspend fun awaitState(id: java.util.UUID, state: WorkInfo.State) {
        withTimeout(5_000) { manager.getWorkInfoByIdFlow(id).first { it?.state == state } }
    }
}
