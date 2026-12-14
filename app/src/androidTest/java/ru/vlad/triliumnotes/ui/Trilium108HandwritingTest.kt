package ru.vlad.triliumnotes.ui

import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import kotlinx.coroutines.CompletableDeferred
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import ru.vlad.triliumnotes.AppLanguage
import ru.vlad.triliumnotes.NotesScreenState
import ru.vlad.triliumnotes.data.CachedAttachment
import ru.vlad.triliumnotes.data.NoteDocument
import ru.vlad.triliumnotes.data.NoteMeta
import ru.vlad.triliumnotes.data.OfflineState
import ru.vlad.triliumnotes.data.SyncState
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/** Exercises the 0.108 handwriting MIME through the real screen and SVG WebView. */
class Trilium108HandwritingTest {
    @get:Rule val compose = createComposeRule()

    private val rawJson = """{"pages":[{"strokes":[]}],"privateMarker":"must-not-show-json"}"""

    @Before fun selectRussian() {
        AppLanguage.select(InstrumentationRegistry.getInstrumentation().targetContext, "ru")
    }

    @Test fun codeWithHandwritingMimeRendersActualSvgStrokeWithoutOfferingJsonEditing() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File(context.cacheDir, "handwriting-ui-108.svg")
        file.writeText("""<svg xmlns="http://www.w3.org/2000/svg" width="240" height="160" viewBox="0 0 240 160"><rect width="240" height="160" fill="white"/><path d="M20 80 L220 80" stroke="#e60000" stroke-width="20" stroke-linecap="round"/></svg>""")
        val loads = AtomicInteger()
        try {
            showNote { loads.incrementAndGet(); CachedAttachment(file, "image/svg+xml", "handwriting-export.svg") }
            compose.onNodeWithTag("handwriting-preview").assertIsDisplayed()
            compose.waitUntil(10_000) { loads.get() == 1 }
            compose.onNodeWithTag("attachment-svg").assertIsDisplayed()
            assertNoJsonEditor()
            // Inspect rendered pixels, not just the presence of a WebView or a fetched SVG file.
            compose.waitUntil(15_000) { redStrokePixels() > 200 }
            assertEquals(1, loads.get())
        } finally { file.delete() }
    }

    @Test fun alreadyOpenDrawingRefreshesFromDurableOfflineExportWithoutNetworkOrBlankingOnFailure() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File(context.cacheDir, "handwriting-ui-refresh-108.svg")
        fun svg(color: String) = """<svg xmlns="http://www.w3.org/2000/svg" width="240" height="160" viewBox="0 0 240 160"><rect width="240" height="160" fill="white"/><path d="M20 80 L220 80" stroke="$color" stroke-width="20"/></svg>"""
        file.writeText(svg("#e60000"))
        val refresh = mutableStateOf<OfflineState?>(OfflineState())
        val onlineLoads = AtomicInteger()
        val cachedLoads = AtomicInteger()
        var failCachedRead = true
        var version = "exportA"
        try {
            showNote(cacheRefreshKey = { refresh.value }, cachedLoader = {
                cachedLoads.incrementAndGet()
                if (failCachedRead) throw java.io.IOException("Incomplete synthetic offline download")
                CachedAttachment(file, "image/svg+xml", "handwriting-export.svg", version)
            }) {
                assertEquals("Background progress must never reissue the online lookup", 1, onlineLoads.incrementAndGet())
                CachedAttachment(file, "image/svg+xml", "handwriting-export.svg", "exportA")
            }
            compose.waitUntil(15_000) { redStrokePixels() > 200 }
            compose.runOnIdle { refresh.value = null } // Worker starts; keep drawing A mounted.
            compose.waitForIdle()
            assertEquals(0, cachedLoads.get())
            compose.runOnIdle { refresh.value = OfflineState(cacheRevision = 1) } // Partial/error completion; old drawing remains usable.
            compose.waitUntil(5_000) { cachedLoads.get() == 1 }
            assertTrue(redStrokePixels() > 200)
            compose.onNodeWithText("Не удалось загрузить изображение рукописной заметки.").assertDoesNotExist()
            // A collector can miss isRunning entirely between two identical progress totals.
            // Same owner blob and same file path. Only the successful durable export version changes.
            file.writeText(svg("#0000e6"))
            compose.runOnIdle { version = "exportB"; failCachedRead = false; refresh.value = OfflineState(cacheRevision = 2) }
            compose.waitUntil(15_000) { blueStrokePixels() > 200 && redStrokePixels() == 0 }
            val updatedViewer = currentSvgWebView()
            compose.runOnIdle { refresh.value = null }
            compose.waitForIdle()
            compose.runOnIdle { refresh.value = OfflineState(cacheRevision = 3) } // An unchanged later copy must not remount the SVG.
            compose.waitUntil(5_000) { cachedLoads.get() == 3 }
            compose.waitForIdle()
            assertTrue(updatedViewer === currentSvgWebView())
            assertEquals(1, onlineLoads.get())
            assertNoJsonEditor()
        } finally { file.delete() }
    }

    @Test fun delayedInitialExportCannotReplaceNewerAlreadyVisibleCachedDrawing() {
        delayedInitialResultCannotReplaceCachedDrawing(failInitial = false)
    }

    @Test fun delayedInitialErrorAndMissingPartialCatalogCannotBlankCachedDrawing() {
        delayedInitialResultCannotReplaceCachedDrawing(failInitial = true)
    }

    private fun delayedInitialResultCannotReplaceCachedDrawing(failInitial: Boolean) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val stale = File(context.cacheDir, "handwriting-race-old.svg")
        val fresh = File(context.cacheDir, "handwriting-race-new.svg")
        fun svg(color: String) = """<svg xmlns="http://www.w3.org/2000/svg" width="240" height="160"><rect width="240" height="160" fill="white"/><path d="M20 80 L220 80" stroke="$color" stroke-width="20"/></svg>"""
        stale.writeText(svg("#e60000")); fresh.writeText(svg("#0000e6"))
        val initial = CompletableDeferred<CachedAttachment?>()
        val initialFinished = AtomicInteger()
        val onlineLoads = AtomicInteger()
        val cachedLoads = AtomicInteger()
        val refresh = mutableStateOf<OfflineState?>(OfflineState())
        var catalogMissing = false
        try {
            showNote(cacheRefreshKey = { refresh.value }, cachedLoader = {
                cachedLoads.incrementAndGet()
                if (catalogMissing) null else CachedAttachment(fresh, "image/svg+xml", "handwriting-export.svg", "B")
            }) {
                onlineLoads.incrementAndGet()
                try { initial.await() }
                finally { initialFinished.incrementAndGet() }
            }
            compose.waitUntil(5_000) { onlineLoads.get() == 1 }
            compose.runOnIdle { refresh.value = null }
            compose.waitForIdle()
            compose.runOnIdle { refresh.value = OfflineState(cacheRevision = 1) }
            compose.waitUntil(15_000) { blueStrokePixels() > 200 }
            val viewer = currentSvgWebView()
            compose.runOnIdle {
                if (failInitial) initial.completeExceptionally(java.io.IOException("Late synthetic initial failure"))
                else initial.complete(CachedAttachment(stale, "image/svg+xml", "handwriting-export.svg", "A"))
            }
            compose.waitUntil(5_000) { initialFinished.get() == 1 }
            compose.waitForIdle()
            assertTrue("A late initial result cannot replace the newer mounted SVG", viewer === currentSvgWebView())
            assertTrue(blueStrokePixels() > 200 && redStrokePixels() == 0)
            compose.runOnIdle { refresh.value = null }
            compose.waitForIdle()
            compose.runOnIdle { catalogMissing = true; refresh.value = OfflineState(cacheRevision = 2) }
            compose.waitUntil(5_000) { cachedLoads.get() == 2 }
            compose.waitForIdle()
            assertTrue("Missing/unknown partial catalog must retain the readable SVG", viewer === currentSvgWebView())
            assertTrue(blueStrokePixels() > 200)
            // A known empty catalog after a successful full copy is authoritative deletion.
            compose.runOnIdle { refresh.value = null }
            compose.waitForIdle()
            compose.runOnIdle { refresh.value = OfflineState(complete = true, available = true) }
            compose.waitUntil(5_000) { cachedLoads.get() == 3 }
            compose.onNodeWithTag("attachment-svg").assertDoesNotExist()
            compose.onNodeWithText("У этой заметки пока нет изображения для просмотра. Откройте её в Trilium, чтобы создать предпросмотр.")
                .assertIsDisplayed()
            assertEquals(1, onlineLoads.get())
            assertNoJsonEditor()
        } finally { initial.cancel(); stale.delete(); fresh.delete() }
    }

    @Test fun missingExportExplainsHowToCreatePreviewAndNeverDisplaysRawJson() {
        val loads = AtomicInteger()
        showNote { loads.incrementAndGet(); null }
        compose.onNodeWithText("У этой заметки пока нет изображения для просмотра. Откройте её в Trilium, чтобы создать предпросмотр.")
            .assertIsDisplayed()
        compose.onNodeWithTag("attachment-svg").assertDoesNotExist()
        assertNoJsonEditor()
        compose.onNodeWithText("Повторить").performClick()
        compose.waitUntil(5_000) { loads.get() == 2 }
    }

    @Test fun protectedHandwritingNeverLoadsOrExposesPreviewOrJson() {
        val loads = AtomicInteger()
        showNote(isProtected = true) { loads.incrementAndGet(); error("Protected preview must not be loaded") }
        compose.onNodeWithTag("handwriting-preview").assertDoesNotExist()
        compose.onNodeWithTag("attachment-svg").assertDoesNotExist()
        compose.onNodeWithText("Чтобы прочитать эту заметку, откройте её в Trilium и разблокируйте.")
            .assertIsDisplayed()
        assertNoJsonEditor()
        compose.runOnIdle { assertEquals(0, loads.get()) }
    }

    private fun showNote(
        isProtected: Boolean = false,
        cacheRefreshKey: () -> OfflineState? = { null },
        cachedLoader: (suspend (NoteMeta) -> CachedAttachment?)? = null,
        loader: suspend (NoteMeta) -> CachedAttachment?,
    ) {
        val document = NoteDocument(NoteMeta("handwriting108", "Рукопись 0.108", "code",
            "application/vnd.triliumnotes.handwriting+json", isProtected, "strokeBlob108", null, emptyList()), rawJson)
        compose.setContent { NotesTheme {
            EditorScreen(NotesScreenState(document = document, networkAvailable = false), document, SyncState(),
                onBack = {}, onTitleChanged = { error("Handwriting title edited") },
                onHtmlChanged = { error("Handwriting JSON edited") }, onSync = {},
                onKeepConflictAsCopy = {}, handwritingLoader = loader,
                handwritingCachedLoader = cachedLoader, handwritingCacheRefreshKey = cacheRefreshKey())
        } }
    }

    private fun assertNoJsonEditor() {
        compose.onNodeWithContentDescription("Редактировать заметку").assertDoesNotExist()
        compose.onNodeWithTag("note-source-editor").assertDoesNotExist()
        compose.onNodeWithTag("note-source-reader").assertDoesNotExist()
        compose.onNodeWithText(rawJson).assertDoesNotExist()
        compose.onNodeWithText("must-not-show-json", substring = true).assertDoesNotExist()
    }

    private fun currentSvgWebView(): WebView {
        lateinit var result: WebView
        compose.runOnIdle {
            fun find(view: View): WebView? = if (view is WebView) view else if (view is ViewGroup)
                (0 until view.childCount).firstNotNullOfOrNull { find(view.getChildAt(it)) } else null
            val activity = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).first()
            result = requireNotNull(find(activity.window.decorView))
        }
        return result
    }

    private fun redStrokePixels(): Int = strokePixels(blue = false)
    private fun blueStrokePixels(): Int = strokePixels(blue = true)

    private fun strokePixels(blue: Boolean): Int {
        val bounds = Rect()
        compose.runOnIdle {
            fun find(view: View): WebView? = if (view is WebView) view else if (view is ViewGroup)
                (0 until view.childCount).firstNotNullOfOrNull { find(view.getChildAt(it)) } else null
            val activity = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).first()
            requireNotNull(find(activity.window.decorView)).getGlobalVisibleRect(bounds)
        }
        val bitmap = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot() ?: return 0
        return try {
            assertTrue("SVG viewer must have a visible drawing area", !bounds.isEmpty)
            var count = 0
            for (y in bounds.top.coerceAtLeast(0) until bounds.bottom.coerceAtMost(bitmap.height) step 2) {
                for (x in bounds.left.coerceAtLeast(0) until bounds.right.coerceAtMost(bitmap.width) step 2) {
                    val color = bitmap.getPixel(x, y)
                    val red = android.graphics.Color.red(color)
                    val green = android.graphics.Color.green(color)
                    val blueChannel = android.graphics.Color.blue(color)
                    if (green < 70 && (if (blue) blueChannel > 170 && red < 70 else red > 170 && blueChannel < 70)) count++
                }
            }
            count
        } finally { bitmap.recycle() }
    }
}
