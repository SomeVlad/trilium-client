package ru.vlad.triliumnotes.editor

import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import org.json.JSONObject
import org.jsoup.Jsoup
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Saved HTML from the v0.108.0 heading, aside and reference serializers. */
class Trilium108ContentTest {
    @get:Rule val compose = createComposeRule()

    private fun js(expression: String): String {
        val latch = CountDownLatch(1)
        val result = AtomicReference<String>()
        compose.runOnIdle {
            fun find(view: View): WebView? = if (view is WebView) view else if (view is ViewGroup)
                (0 until view.childCount).firstNotNullOfOrNull { find(view.getChildAt(it)) } else null
            val activity = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).first()
            requireNotNull(find(activity.window.decorView)).evaluateJavascript(expression) {
                result.set(it); latch.countDown()
            }
        }
        assertTrue(latch.await(10, TimeUnit.SECONDS))
        return result.get()
    }

    private val html = """
        <p>Before</p>
        <h1 data-trilium-block-id="FirstHeading">Document title</h1>
        <h2 data-trilium-collapsed="true" data-trilium-block-id="SecondHeading">Section</h2>
        <p>Section body</p>
        <aside data-position="wrap-right" style="--aside-width:18em;background-color:#e64d4d;"><p>Aside one</p><p>Aside two</p></aside>
        <aside><p>Unpositioned aside</p></aside>
        <p><a id="named-anchor"></a>Anchor text</p>
        <p><a class="reference-link" href="#root/targetNote12?block=SecondHeading">Heading link</a></p>
        <p><a class="reference-link" href="#root/targetNote12?bookmark=named-anchor">Anchor link</a></p>
        <p><a class="reference-link" href="#root/document1234?heading=section-2&amp;page=3">Document heading</a></p>
    """.trimIndent()

    @Test fun headingsAsidesAndAnchorsSurviveTwoEditsToSurroundingText() {
        val saved = AtomicReference<String>()
        compose.setContent { MaterialTheme { RichNoteEditor("html108", html,
            modifier = Modifier.fillMaxSize(), onHtmlChanged = { saved.set(it) }) } }
        compose.waitUntil(30_000) { js("Boolean(window.pocket?.editor)") == "true" }
        assertNull("Opening the editor must not rewrite content", saved.get())
        repeat(2) { round ->
            if (round > 0) js("window.pocket.editor.setData(${JSONObject.quote(saved.get())})")
            js("window.pocket.editor.model.change(w => w.insertText('Edited ', window.pocket.editor.model.document.getRoot().getChild(0), 0))")
            compose.waitUntil(5_000) { saved.get()?.contains(if (round == 0) "Edited Before" else "Edited Edited Before") == true }
            val body = Jsoup.parseBodyFragment(saved.get()).body()
            assertEquals("Document title", body.selectFirst("h1[data-trilium-block-id=FirstHeading]")?.text())
            assertEquals("true", body.selectFirst("h2[data-trilium-block-id=SecondHeading]")?.attr("data-trilium-collapsed"))
            assertTrue(body.text().contains("Section body"))
            val asides = body.select("aside")
            assertEquals(2, asides.size)
            assertEquals("Aside one Aside two", asides[0].text())
            assertEquals("wrap-right", asides[0].attr("data-position"))
            assertTrue(asides[0].attr("style").replace(" ", "").contains("--aside-width:18em"))
            assertTrue("Aside color must survive", asides[0].attr("style").let {
                it.contains("#e64d4d", ignoreCase = true) || it.replace(" ", "").contains("rgb(230,77,77)")
            })
            assertEquals("Unpositioned aside", asides[1].text())
            assertEquals(1, body.select("a[id=named-anchor]").size)
            assertEquals(Jsoup.parseBodyFragment(html).select("a[href]").map { it.attr("href") },
                body.select("a[href]").map { it.attr("href") })
            assertFalse(saved.get().contains("data-pocket-"))
        }
    }

    @Test fun newReferenceLinksOpenTheirNotesWithoutSaving() {
        val opened = AtomicReference<String>()
        compose.setContent { MaterialTheme { RichNoteEditor("refs108", html, isEditing = false,
            modifier = Modifier.fillMaxSize(), onOpenNote = { opened.set(it) },
            onHtmlChanged = { fail("Reading a 0.108 note changed its content") }) } }
        compose.waitUntil(10_000) { js("Boolean(window.pocket?.ready)") == "true" }
        for (index in 0..2) {
            opened.set(null)
            js("document.querySelectorAll('#preview a[href]')[$index].click()")
            compose.waitUntil(5_000) { opened.get() == if (index == 2) "document1234" else "targetNote12" }
        }
        assertEquals("2", js("document.querySelectorAll('#preview aside').length"))
        assertEquals("1", js("document.querySelectorAll('#preview [data-trilium-collapsed=true]').length"))
    }
}
