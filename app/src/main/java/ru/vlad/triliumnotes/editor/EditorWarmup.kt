package ru.vlad.triliumnotes.editor

import android.app.ActivityManager
import android.content.Context
import android.os.Looper
import android.os.MessageQueue
import android.webkit.WebView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

// Only an unused view may cross the library/editor boundary. Never recycle a view
// with an existing JS bridge, note history, selection or outstanding requests.
internal class EditorWarmup {
    private var spare: WebView? = null
    fun prepare(context: Context) {
        if (spare == null) spare = WebView(context)
    }
    fun take(): WebView? = spare.also { spare = null }
    fun clear() { take()?.destroy() }
}

internal val LocalEditorWarmup = staticCompositionLocalOf<EditorWarmup?> { null }

@Composable
internal fun rememberEditorWarmup(inLibrary: Boolean): EditorWarmup {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val warmup = remember(context) { EditorWarmup() }
    DisposableEffect(warmup, lifecycle, inLibrary) {
        val queue = Looper.myQueue()
        val idle = MessageQueue.IdleHandler {
            if (inLibrary && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                context.getSystemService(ActivityManager::class.java)?.isLowRamDevice == false) {
                try { warmup.prepare(context) } catch (_: RuntimeException) {
                    // A missing WebView provider must not prevent use of the library.
                }
            }
            false
        }
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> if (inLibrary) queue.addIdleHandler(idle)
                Lifecycle.Event.ON_PAUSE -> { queue.removeIdleHandler(idle); warmup.clear() }
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            queue.removeIdleHandler(idle)
            lifecycle.removeObserver(observer)
        }
    }
    DisposableEffect(warmup) { onDispose { warmup.clear() } }
    return warmup
}
