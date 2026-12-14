package ru.vlad.triliumnotes.data

import ru.vlad.triliumnotes.AppLanguage
import ru.vlad.triliumnotes.R
import android.content.Context
import android.util.AtomicFile
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import ru.vlad.triliumnotes.diagrams.DiagramPackages

data class OfflineState(
    val isRunning: Boolean = false,
    val completed: Int = 0,
    val total: Int = 0,
    val resources: Int = 0,
    val error: String? = null,
    val complete: Boolean = false,
    val available: Boolean = false,
    val packagesOnly: Boolean = false,
    val repairing: Boolean = false,
    // Distinguish two cache walks with identical counts even if the UI missed isRunning.
    val cacheRevision: Long = 0,
) {
    val initialDownload get() = isRunning && !available && !repairing
}

/** One sequential crawl shared by the foreground and the background worker. */
class OfflineSync(
    private val repository: NotesRepository,
    private val api: TriliumApi,
    private val resources: NoteResources,
    private val context: Context,
    private val diagrams: DiagramPackages = DiagramPackages.get(context),
) {
    private fun text(id: Int) = AppLanguage.get(context, id)
    private val mutex = Mutex()
    private val checkpoint = AtomicFile(File(context.filesDir, "offline-checkpoint.json"))

    val hasCheckpoint get() = checkpoint.baseFile.isFile

    // Store the change ID observed BEFORE the walk. An edit during the walk must trigger another pass.
    // An empty retry set only certifies a copy with its own durable completion marker.
    private data class Retry(val notes: Set<String>, val subtrees: Set<String>)
    private fun remaining(changeId: Long): Retry? = try {
        val saved = JSONObject(checkpoint.readFully().toString(Charsets.UTF_8))
        fun ids(key: String): Set<String> = saved.getJSONArray(key).let { array ->
            (0 until array.length()).map { array.getString(it) }.toSet()
        }
        if (saved.getLong("changeId") == changeId) Retry(ids("notes"), ids("subtrees")) else null
    } catch (_: IOException) { null }
    catch (_: org.json.JSONException) { null }

    private fun saveCheckpoint(changeId: Long, notes: Set<String>, subtrees: Set<String>) {
        val output = checkpoint.startWrite()
        try {
            output.write(JSONObject().put("changeId", changeId).put("notes", JSONArray(notes)).put("subtrees", JSONArray(subtrees)).toString().toByteArray())
            checkpoint.finishWrite(output)
        } catch (error: Throwable) {
            checkpoint.failWrite(output)
            throw error
        }
    }
    private fun missingPackages() = diagrams.needsFor(repository.cachedVisibleNotes()).filterNot { diagrams.isReady(it) }
    private fun copyAvailable() = repository.offlineCopyAvailable && missingPackages().isEmpty()
    private fun packageUpgradeNeeded() = repository.offlineCopyAvailable && missingPackages().isNotEmpty()
    private val mutable = MutableStateFlow(OfflineState(available = copyAvailable(), packagesOnly = packageUpgradeNeeded()))
    val state = mutable.asStateFlow()

    /** Recheck local files on resume without refetching notes or contacting the package host. */
    fun refreshReadiness() {
        if (state.value.isRunning) return
        val previous = state.value
        val missing = packageUpgradeNeeded()
        val available = copyAvailable()
        val recovered = previous.packagesOnly && available
        // A viewer can finish installing the only missing part of an offline copy.
        // Keep genuine note/resource failures visible and scheduled for a full retry.
        mutable.value = previous.copy(available = available,
            packagesOnly = missing && (previous.error == null || previous.packagesOnly),
            complete = if (recovered) true else previous.complete,
            error = if (recovered) null else previous.error)
    }

    suspend fun refreshAll(packagesOnly: Boolean = false, automatic: Boolean = false): OfflineState {
        if (!mutex.tryLock()) return state.value.copy(isRunning = true)
        var notesPhaseComplete = packagesOnly && repository.offlineCopyAvailable
        try {
            // Old APKs saved a complete note copy while keeping renderers inside the APK.
            // Upgrading that copy needs only the missing packages, not another ETAPI crawl.
            if (packagesOnly && repository.offlineCopyAvailable) {
                mutable.value = state.value.copy(isRunning = true)
                for (kind in missingPackages()) diagrams.ensure(kind)
                mutable.value = OfflineState(complete = true, available = copyAvailable(), cacheRevision = state.value.cacheRevision)
                return state.value
            }
            val sync = repository.syncPending()
            val changeId = api.databaseChangeId()
            // Partial retries also require the cache that the checkpoint refers to.
            val retry = if (automatic && changeId != null && repository.cachedChildren("root") != null)
                remaining(changeId) else null
            if (retry != null && retry.notes.isEmpty() && retry.subtrees.isEmpty() && sync.error == null && copyAvailable()) {
                mutable.value = state.value.copy(complete = true, available = true, error = null, repairing = false, packagesOnly = false)
                return state.value
            }
            val repairIds = retry?.let { it.notes + it.subtrees }.orEmpty()
            val repairing = repairIds.isNotEmpty()
            val walkChildren = (if (repairing) retry?.subtrees.orEmpty() else setOf("root")).toMutableSet()
            val queue = ArrayDeque((walkChildren + repairIds).toList())
            val discovered = queue.toMutableSet()
            mutable.value = OfflineState(isRunning = true, total = queue.size, available = copyAvailable(), repairing = repairing,
                cacheRevision = state.value.cacheRevision + 1)
            val failedIds = mutableSetOf<String>()
            val failedTrees = mutableSetOf<String>()
            var failures = if (sync.error != null) 1 else 0
            val validatedAttachmentIds = mutableSetOf<String>()
            val inlineBodies = mutableListOf<NoteDocument>()
            val deferred = mutableSetOf<String>()
            while (queue.isNotEmpty()) {
                val id = queue.removeFirst()
                if (repository.isHidden(id)) continue
                try {
                    val note = if (id in walkChildren) {
                        failedTrees += id // Keep retry scope until child discovery has succeeded.
                        val tree = repository.listChildrenResult(id)
                        if (tree.fromCache) {
                            if (changeId != null) {
                                val unfinishedTrees = failedTrees + queue.filter { it in walkChildren }
                                val unfinishedNotes = failedIds + deferred + inlineBodies.map { it.note.id } + queue
                                saveCheckpoint(changeId, unfinishedNotes - unfinishedTrees, unfinishedTrees)
                            }
                            mutable.value = mutable.value.copy(isRunning = false, complete = false,
                                packagesOnly = false, error = text(R.string.msg_offline_disconnected))
                            return state.value
                        }
                        if (tree.failedBranchIds.isEmpty()) failedTrees -= id else failures++
                        tree.items.forEach { item ->
                            if (!repository.isHidden(item.note) && walkChildren.add(item.note.id)) {
                                if (discovered.add(item.note.id) || item.note.id !in queue) queue.add(item.note.id)
                            }
                        }
                        mutable.value = mutable.value.copy(total = discovered.size)
                        tree.parent
                    } else api.getNote(id)
                    val document = repository.prefetch(note)
                        ?: throw IOException("This note has not been saved for offline access yet")
                    // The open editor or an unsent draft can retain an older body. Revisit it on the next check.
                    if (document.pending || document.note != note)
                        deferred += id
                    if (!note.isProtected) {
                        if (note.type in setOf("image", "file") || !note.hasTextContent) {
                            resources.prefetchNote(note)
                            mutable.value = mutable.value.copy(resources = state.value.resources + 1)
                        }
                        // Attachments can exist even when they are not linked from the body.
                        repository.withAttachmentRead(id) {
                            val catalog = api.getAttachments(id)
                            repository.rememberAttachments(id, catalog)
                            catalog.forEach { attachment ->
                                resources.prefetchAttachment(attachment, note)
                                validatedAttachmentIds += attachment.id
                                mutable.value = mutable.value.copy(resources = state.value.resources + 1)
                            }
                        }
                        if (note.hasTextContent) inlineBodies += document
                    }
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    failures++
                    failedIds += id
                }
                mutable.value = mutable.value.copy(completed = state.value.completed + 1)
            }
            // Resolve cross-note references after every owner's catalog has validated
            // its attachment versions, so inline TTLs cannot redownload unchanged bytes.
            for (document in inlineBodies) {
                try {
                    val mime = document.note.mime.substringBefore(';').trim().lowercase()
                    val count = resources.prefetchInline(document.html, validatedAttachmentIds, mime.startsWith("text/") && mime.endsWith("markdown"))
                    mutable.value = mutable.value.copy(resources = state.value.resources + count)
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    failures++
                    failedIds += document.note.id
                }
            }
            // This marker records the note/resource copy. Public readiness below also
            // requires every renderer, allowing a failed package to retry on its own.
            if (failures == 0) {
                repository.markOfflineCopyAvailable()
                notesPhaseComplete = true
            }
            if (changeId != null && sync.error == null) {
                saveCheckpoint(changeId, (failedIds + deferred) - failedTrees, failedTrees)
            } else checkpoint.delete()
            for (kind in diagrams.needsFor(repository.cachedVisibleNotes())) {
                try { diagrams.ensure(kind) }
                catch (error: Exception) {
                    if (error is CancellationException) throw error
                    failures++
                }
            }
            mutable.value = mutable.value.copy(isRunning = false, complete = failures == 0, available = copyAvailable(),
                packagesOnly = notesPhaseComplete && packageUpgradeNeeded(),
                error = if (failures == 0) null else text(R.string.msg_offline_partial))
            return state.value
        } catch (cancelled: CancellationException) {
            mutable.value = mutable.value.copy(isRunning = false, complete = false,
                available = copyAvailable(), packagesOnly = notesPhaseComplete && packageUpgradeNeeded())
            throw cancelled
        } catch (_: Exception) {
            mutable.value = mutable.value.copy(isRunning = false, complete = false,
                available = copyAvailable(), packagesOnly = notesPhaseComplete && packageUpgradeNeeded(), error = text(R.string.msg_offline_failed))
            return state.value
        } finally {
            mutex.unlock()
        }
    }
}
