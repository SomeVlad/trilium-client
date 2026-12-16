package ru.vlad.triliumnotes

import androidx.compose.ui.res.stringResource
import android.content.Intent
import ru.vlad.triliumnotes.capture.CaptureInbox
import ru.vlad.triliumnotes.capture.QuickNoteRequest
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.ReportDrawnWhen
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ru.vlad.triliumnotes.ui.ConnectionScreen
import ru.vlad.triliumnotes.ui.ConnectionSettingsScreen
import ru.vlad.triliumnotes.ui.NotesApp
import ru.vlad.triliumnotes.ui.NotesTheme

class MainActivity : ComponentActivity() {
    private val connection: ConnectionViewModel by viewModels()
    private var model: NotesViewModel? = null
    private val captureInbox by lazy { CaptureInbox(applicationContext) }
    private var quickNoteRequest by mutableStateOf<String?>(null)
    private var contentIntentRevision by mutableIntStateOf(0)
    private var captureIdsAtLastIntent = emptySet<String>()
    private val connectivity by lazy { getSystemService(ConnectivityManager::class.java) }
    private var callbackRegistered = false
    private val connectionState = ConnectionState()
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            runOnUiThread {
                if (!callbackRegistered || isDestroyed) return@runOnUiThread
                val available = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                if (connectionState.update(network.networkHandle, available)) model?.connectionAvailable()
                else if (!hasValidatedInternet()) model?.connectionUnavailable()
            }
        }
        override fun onLost(network: Network) {
            runOnUiThread {
                if (callbackRegistered && !isDestroyed && connectionState.lost(network.networkHandle) && !hasValidatedInternet())
                    model?.connectionUnavailable()
            }
        }
    }

    private fun selectLanguage(language: String) {
        AppLanguage.select(this, language)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Only a retained model can hold an error in the previous language.
        if (savedInstanceState != null) connection.refreshLanguage()
        quickNoteRequest = QuickNoteRequest.restore(intent, savedInstanceState)
        captureIdsAtLastIntent = captureInbox.entries.value.map { it.id }.toSet()
        enableEdgeToEdge()
        setContent {
            NotesTheme {
                val state by connection.state.collectAsStateWithLifecycle()
                ReportDrawnWhen { !state.restoring }
                val services = state.services
                when {
                    state.restoring -> Surface { Box(Modifier.fillMaxSize()) }
                    services == null -> ConnectionScreen(state.busy, state.error, state.storageFailed,
                        onResetStorage = connection::disconnect, onConnect = connection::connect,
                        totpRequired = state.totpRequired, onCredentialsChanged = connection::credentialsChanged,
                        onLanguageSelected = ::selectLanguage)
                    else -> key(services.sessionId ?: services.serverUrl) {
                        val notes = remember { connection.notesModel(services) }
                        var settings by rememberSaveable { mutableStateOf(false) }
                        LaunchedEffect(contentIntentRevision, quickNoteRequest) {
                            if (contentIntentRevision > 0 || quickNoteRequest != null) settings = false
                        }
                        val sync by notes.syncState.collectAsStateWithLifecycle()
                        val uploads by notes.uploadState.collectAsStateWithLifecycle()
                        val attachmentEdits by services.attachments.state.collectAsStateWithLifecycle()
                        DisposableEffect(notes) {
                            model = notes
                            notes.appStarted()
                            onDispose { if (model === notes) model = null }
                        }
                        if (settings) ConnectionSettingsScreen(services.serverUrl, sync.pendingCount + uploads.pendingCount + attachmentEdits.pendingCount,
                            state.busy, state.error, onBack = { settings = false }, onDisconnect = connection::disconnect,
                            onLanguageSelected = ::selectLanguage)
                        else NotesApp(notes, onConnectionSettings = { settings = true },
                            captureInbox = captureInbox, quickNoteRequest = quickNoteRequest,
                            onQuickNoteHandled = { quickNoteRequest = null })
                    }
                }
                state.legacySession?.let { session ->
                    AlertDialog(onDismissRequest = {}, title = { Text(stringResource(R.string.legacy_title)) },
                        text = { Text(stringResource(R.string.legacy_message, session.serverUrl) +
                            (state.legacyPendingCount?.let { "\n\n" + stringResource(R.string.legacy_pending, it) } ?: "") +
                            (state.error?.let { "\n\n$it" } ?: "")) },
                        confirmButton = { TextButton(onClick = { connection.finishLegacyImport(true) }, enabled = !state.busy) {
                            Text(stringResource(R.string.legacy_confirm))
                        } },
                        dismissButton = { TextButton(onClick = { connection.finishLegacyImport(false) }, enabled = !state.busy) {
                            Text(stringResource(R.string.legacy_skip))
                        } })
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        captureInbox.refresh()
        val request = QuickNoteRequest.fromIntent(intent)
        request?.let { quickNoteRequest = it }
        val captureIds = captureInbox.entries.value.map { it.id }.toSet()
        if (request != null || captureIds.any { it !in captureIdsAtLastIntent }) contentIntentRevision++
        captureIdsAtLastIntent = captureIds
    }

    override fun onSaveInstanceState(outState: Bundle) {
        QuickNoteRequest.save(outState, quickNoteRequest)
        super.onSaveInstanceState(outState)
    }

    override fun onStart() {
        super.onStart()
        captureInbox.refresh()
        if (!callbackRegistered) {
            callbackRegistered = true
            connectivity.registerDefaultNetworkCallback(networkCallback)
        }
        model?.appStarted()
    }

    override fun onStop() {
        model?.syncNow()
        super.onStop()
    }

    override fun onDestroy() {
        // Keep observing real network changes while this activity is stopped.
        // Re-registering on every resume invents a reconnection to the same network.
        if (callbackRegistered) connectivity.unregisterNetworkCallback(networkCallback)
        callbackRegistered = false
        super.onDestroy()
    }

}
