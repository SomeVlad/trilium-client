package ru.vlad.triliumnotes.data

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.Operation
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import androidx.work.WorkInfo
import androidx.work.WorkQuery
import androidx.work.workDataOf
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

object NotesSyncScheduler {
    internal const val ONE_TIME_WORK_NAME = "notes-sync-now"
    internal const val PENDING_WORK_NAME = "notes-sync-pending"
    internal const val PERIODIC_WORK_NAME = "notes-sync-periodic"
    internal const val SESSION_ID = "session-id"
    internal const val SESSION_TAG_PREFIX = "notes-session-"
    internal const val UPLOAD_ONLY = "upload-only"
    internal const val MANUAL = "manual-refresh"
    internal const val CHECK_WORK_NAME = "check-offline-copy"
    internal const val PACKAGES_ONLY = "packages-only"
    internal const val PACKAGES_WORK_NAME = "diagram-packages"
    internal const val DRAFT_DEBOUNCE_MILLIS = 1_200L
    // Finish durable scheduling even when the editor's ViewModel is cleared.
    private val pendingScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pendingMutex = Mutex()
    private val connected = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    /** Explicit full refresh. Keep the original name for work queued by older versions. */
    fun scheduleOneTime(context: Context): Operation = enqueueCheck(context, ONE_TIME_WORK_NAME, manual = true)

    fun checkForChanges(context: Context): Operation = enqueueCheck(context, CHECK_WORK_NAME, manual = false)

    private fun enqueueCheck(context: Context, name: String, manual: Boolean): Operation = WorkManager.getInstance(context.applicationContext)
        .enqueueUniqueWork(workName(context, name), ExistingWorkPolicy.KEEP,
            OneTimeWorkRequest.Builder(NotesSyncWorker::class.java).setConstraints(connected)
                .setInputData(workDataOf(SESSION_ID to sessionId(context), MANUAL to manual)).addTag(sessionTag(context)).build())

    /** A completed copy survives activity stop/start; only a missing or failed copy needs a crawl. */
    fun ensureOfflineCopy(context: Context, state: OfflineState): Operation? =
        if (!state.isRunning && (!state.available || state.error != null)) {
            if (state.packagesOnly) WorkManager.getInstance(context.applicationContext)
                .enqueueUniqueWork(workName(context, PACKAGES_WORK_NAME), ExistingWorkPolicy.KEEP,
                    OneTimeWorkRequest.Builder(NotesSyncWorker::class.java).setConstraints(connected)
                        .setInputData(workDataOf(SESSION_ID to sessionId(context), PACKAGES_ONLY to true))
                        .addTag(sessionTag(context)).build())
            else checkForChanges(context)
        } else null

    /** Durable edits have their own job and never reset offline download progress. */
    fun schedulePending(context: Context): Operation = WorkManager.getInstance(context.applicationContext)
        .enqueueUniqueWork(workName(context, PENDING_WORK_NAME), ExistingWorkPolicy.KEEP,
            OneTimeWorkRequest.Builder(NotesSyncWorker::class.java).setConstraints(connected)
                .setInputData(sessionData(context, uploadOnly = true)).addTag(sessionTag(context)).build())

    /** Call only after the draft is durable. Keep at most one future upload behind a running one. */
    fun scheduleDraftPending(context: Context): Deferred<Unit> {
        val app = context.applicationContext
        val session = sessionId(context)
        val name = session?.let { "$PENDING_WORK_NAME-$it" } ?: PENDING_WORK_NAME
        return pendingScope.async<Unit> {
            pendingMutex.withLock {
                val manager = WorkManager.getInstance(app)
                val active = manager.getWorkInfos(WorkQuery.Builder.fromUniqueWorkNames(listOf(name))
                    .addStates(listOf(WorkInfo.State.RUNNING, WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED))
                    .build()).get()
                // This query starts after the disk write. An ENQUEUED job is safe
                // even if it transitions to RUNNING while the result is delivered:
                // that execution cannot have taken its outbox snapshot before our write.
                if (active.any { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED })
                    return@withLock
                val policy = if (active.any { it.state == WorkInfo.State.RUNNING })
                    ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.KEEP
                manager.enqueueUniqueWork(name, policy,
                    OneTimeWorkRequest.Builder(NotesSyncWorker::class.java).setConstraints(connected)
                        .setInitialDelay(DRAFT_DEBOUNCE_MILLIS, TimeUnit.MILLISECONDS)
                        .setInputData(workDataOf(SESSION_ID to session, UPLOAD_ONLY to true))
                        .addTag(SESSION_TAG_PREFIX + (session ?: "legacy")).build())
                    .result.get()
                // Await the transaction under the mutex: a second edit must see
                // the newly queued successor rather than append another one.
            }
        }
    }

    /** Android can defer this reconciliation independently of the durable edit queue. */
    fun ensurePeriodic(context: Context): Operation = WorkManager.getInstance(context.applicationContext)
        .enqueueUniquePeriodicWork(workName(context, PERIODIC_WORK_NAME), ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequest.Builder(NotesSyncWorker::class.java, 15, TimeUnit.MINUTES)
                .setInitialDelay(15, TimeUnit.MINUTES).setConstraints(connected)
                .setInputData(sessionData(context)).addTag(sessionTag(context)).build())

    private fun sessionId(context: Context): String? = NotesServices.current(context)?.sessionId
    private fun sessionData(context: Context, uploadOnly: Boolean = false) =
        workDataOf(SESSION_ID to sessionId(context), UPLOAD_ONLY to uploadOnly)
    private fun sessionTag(context: Context) = SESSION_TAG_PREFIX + (sessionId(context) ?: "legacy")
    private fun workName(context: Context, name: String) = sessionId(context)?.let { "$name-$it" } ?: name

    internal fun cancelSession(context: Context, sessionId: String?) {
        // WorkManager need not be configured in isolated previews/tests. There are no jobs there.
        val manager = try { WorkManager.getInstance(context.applicationContext) }
            catch (_: IllegalStateException) { return }
        manager.cancelAllWorkByTag(SESSION_TAG_PREFIX + (sessionId ?: "legacy"))
        // Pre-login versions did not tag their work; those jobs are never adopted by a new session.
        manager.cancelUniqueWork(ONE_TIME_WORK_NAME)
        manager.cancelUniqueWork(PENDING_WORK_NAME)
        manager.cancelUniqueWork(PERIODIC_WORK_NAME)
    }
}
