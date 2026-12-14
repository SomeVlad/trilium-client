package ru.vlad.triliumnotes.data

import android.content.ContextWrapper
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
class AttachmentReadConcurrencyTest {
    private val server = MockWebServer()
    private lateinit var directory: File
    private lateinit var context: ContextWrapper
    private lateinit var api: TriliumApi
    private val version = AtomicReference("A")
    private val catalogBlock = AtomicReference<Block?>(null)
    private val bytesBlock = AtomicReference<Block?>(null)
    private val workerRead = AtomicReference<CountDownLatch?>(null)
    private val downloads = AtomicInteger()

    private class Block {
        val arrived = CountDownLatch(1)
        val release = CountDownLatch(1)
        fun awaitRelease() { arrived.countDown(); check(release.await(10, TimeUnit.SECONDS)) }
    }

    @Before fun setup() {
        directory = Files.createTempDirectory("attachment-read-race").toFile()
        context = object : ContextWrapper(RuntimeEnvironment.getApplication()) { override fun getFilesDir() = directory }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl!!.encodedPath
                if (path == "/api/health-check") return json(JSONObject().put("status", "ok"))
                    .setHeader("trilium-max-entity-change-id", "120")
                if (path == "/etapi/branches/root_ownerAAA") return json(JSONObject()
                    .put("branchId", "root_ownerAAA").put("noteId", "ownerAAA").put("notePosition", 1))
                if (path == "/etapi/notes/root") return json(meta("root"))
                if (path == "/etapi/notes/ownerAAA") {
                    workerRead.get()?.countDown()
                    return json(meta("ownerAAA"))
                }
                if (path == "/etapi/notes/root/content") return MockResponse().setBody("")
                if (path == "/etapi/notes/ownerAAA/content") return MockResponse().setBody("{\"objects\":[]}")
                if (path == "/etapi/notes/root/attachments") return MockResponse().setBody("[]")
                if (path == "/etapi/notes/ownerAAA/attachments") {
                    val captured = version.get()
                    catalogBlock.getAndSet(null)?.awaitRelease()
                    return MockResponse().setBody(if (captured == "empty") "[]" else JSONArray().put(JSONObject()
                        .put("attachmentId", "exportAA").put("ownerId", "ownerAAA").put("role", "image")
                        .put("mime", "image/svg+xml").put("title", "handwriting-export.svg")
                        .put("position", 0).put("blobId", captured)).toString())
                }
                if (path == "/etapi/attachments/exportAA/content") {
                    val captured = version.get()
                    downloads.incrementAndGet()
                    bytesBlock.getAndSet(null)?.awaitRelease()
                    return MockResponse().setHeader("Content-Type", "image/svg+xml").setBody(svg(captured))
                }
                return MockResponse().setResponseCode(404)
            }
        }
        server.start()
        api = TriliumApi(server.url("/").toString(), "test-token")
    }

    @After fun cleanup() { api.close(); server.shutdown(); directory.deleteRecursively() }

    @Test fun delayedEmptyViewerCatalogCannotEraseWorkersExportAtTheSameCheckpoint() = runBlocking {
        raceViewerAgainstWorker(blockDownload = false)
    }

    @Test fun delayedViewerBlobCannotReplaceNewerWorkerBytesOrVersionAfterRestart() = runBlocking {
        raceViewerAgainstWorker(blockDownload = true)
    }

    private suspend fun raceViewerAgainstWorker(blockDownload: Boolean) = kotlinx.coroutines.coroutineScope {
        val repository = NotesRepository(context, api)
        val owner = repository.load("ownerAAA").note
        val viewerResources = NoteResources(context, api)
        val workerResources = NoteResources(context, api) // Even independent resource locks must be safe.
        val manager = AttachmentManager(context, api, repository)
        val block = Block()
        if (blockDownload) bytesBlock.set(block) else { version.set("empty"); catalogBlock.set(block) }
        val viewer = async(Dispatchers.IO) {
            manager.withCatalog(owner.id) { catalog ->
                viewerResources.handwritingPreview(owner, catalog)?.file?.readText()
            }
        }
        var worker: kotlinx.coroutines.Deferred<OfflineState>? = null
        try {
            assertTrue(block.arrived.await(5, TimeUnit.SECONDS))
            version.set("B")
            val reachedOwner = CountDownLatch(1)
            workerRead.set(reachedOwner)
            val offline = OfflineSync(repository, api, workerResources, context)
            val runningWorker = async(Dispatchers.IO) { offline.refreshAll() }
            worker = runningWorker
            assertTrue(reachedOwner.await(5, TimeUnit.SECONDS))
            // An undispatched probe deterministically verifies that the real viewer owns
            // the owner lock while either its catalog or its bytes are still in flight.
            val probe = async(start = CoroutineStart.UNDISPATCHED) { repository.withAttachmentRead(owner.id) { } }
            assertFalse("Viewer must hold the lock through catalog AND binary consumption", probe.isCompleted)
            block.release.countDown()
            if (blockDownload) assertEquals(svg("A"), viewer.await()) else assertNull(viewer.await())
            assertTrue(runningWorker.await().complete)
            probe.await()
            val checkpoint = JSONObject(File(directory, "offline-checkpoint.json").readText())
            assertEquals(120L, checkpoint.getLong("changeId"))
            val count = downloads.get()
            val restarted = NotesRepository(context, api)
            val restartedResources = NoteResources(context, api)
            assertTrue(OfflineSync(restarted, api, restartedResources, context).refreshAll(automatic = true).complete)
            assertEquals("Same checkpoint must not need a repair download", count, downloads.get())
            val disconnected = TriliumApi("http://127.0.0.1:1", "test-token")
            try {
                val offlineRepository = NotesRepository(context, disconnected)
                val catalog = requireNotNull(offlineRepository.cachedAttachments(owner.id))
                assertEquals("B", catalog.single().blobId)
                val cached = NoteResources(context, disconnected).handwritingPreview(owner, catalog, cacheOnly = true)
                assertEquals(svg("B"), cached!!.file.readText())
                assertEquals("B", cached.version)
                assertEquals("B", File(directory, "note-resources/attachment_exportAA.version").readText())
                assertEquals(catalog, AttachmentManager(context, disconnected, offlineRepository).list(owner.id))
            } finally { disconnected.close() }
        } finally {
            block.release.countDown()
            viewer.await()
            worker?.await()
        }
    }

    private fun meta(id: String) = JSONObject().put("noteId", id).put("title", id)
        .put("type", if (id == "root") "book" else "code")
        .put("mime", if (id == "root") "text/html" else "application/vnd.triliumnotes.handwriting+json")
        .put("blobId", "ownerBlob").put("utcDateModified", "unchanged").put("isProtected", false)
        .put("parentNoteIds", JSONArray(if (id == "root") emptyList<String>() else listOf("root")))
        .put("childBranchIds", JSONArray(if (id == "root") listOf("root_ownerAAA") else emptyList<String>()))

    private fun json(value: JSONObject) = MockResponse().setHeader("Content-Type", "application/json").setBody(value.toString())
    private fun svg(version: String) = "<svg xmlns=\"http://www.w3.org/2000/svg\"><text>$version</text></svg>"
}
