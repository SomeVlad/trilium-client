package ru.vlad.triliumnotes.ui

import androidx.compose.ui.res.stringResource
import ru.vlad.triliumnotes.R

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CloudDone
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.CloudUpload
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import ru.vlad.triliumnotes.data.OfflineState
import ru.vlad.triliumnotes.data.SyncState

/** A quiet toolbar status; opening details never starts a refresh by itself. */
@Composable
internal fun SyncStatusControl(
    sync: SyncState,
    offline: OfflineState,
    networkAvailable: Boolean,
    fromCache: Boolean,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
    isViewBusy: Boolean = false,
    viewError: String? = null,
    onOpenConflict: (() -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    var showDetails by rememberSaveable { mutableStateOf(false) }
    val conflicts = sync.conflicts.size
    val queued = (sync.pendingCount - conflicts).coerceAtLeast(0)
    val errors = listOfNotNull(viewError, sync.error, offline.error).distinct()
    // Transfer failures stay available in details; a usable offline copy is not an alarm.
    val hasAlert = viewError != null || (errors.isNotEmpty() && (networkAvailable || !offline.available))
    val active = sync.isSyncing || offline.isRunning
    val icon = when {
        conflicts > 0 -> Icons.Outlined.WarningAmber
        hasAlert -> Icons.Outlined.ErrorOutline
        queued > 0 -> Icons.Outlined.CloudUpload
        !networkAvailable -> Icons.Outlined.CloudOff
        offline.available -> Icons.Outlined.CloudDone
        else -> Icons.Outlined.CloudDownload
    }
    val description = when {
        conflicts > 0 -> stringResource(R.string.conflict_count, conflicts)
        hasAlert -> stringResource(R.string.sync_error)
        queued > 0 && sync.isSyncing -> stringResource(R.string.sending_count, queued)
        queued > 0 -> stringResource(R.string.unsent_count, queued)
        !networkAvailable -> stringResource(R.string.no_internet)
        offline.initialDownload -> initialOfflineProgressText(offline)
        offline.available -> stringResource(R.string.available_offline)
        active -> stringResource(R.string.updating_notes)
        else -> stringResource(R.string.offline_not_ready)
    }
    val badgeCount = if (conflicts > 0) conflicts else queued
    val tint = when {
        conflicts > 0 || hasAlert -> colors.error
        queued > 0 -> colors.primary
        else -> colors.onSurfaceVariant
    }
    val statusLabel = stringResource(R.string.sync_status_description, description)
    IconButton(onClick = { showDetails = true },
        modifier = modifier.testTag("sync-status").semantics {
            contentDescription = statusLabel
        }) {
        BadgedBox(badge = {
            if (badgeCount > 0) Badge(Modifier.clearAndSetSemantics {},
                containerColor = if (conflicts > 0 || hasAlert) colors.error else colors.primary,
                contentColor = if (conflicts > 0 || hasAlert) colors.onError else colors.onPrimary) {
                Text(if (badgeCount > 99) "99+" else badgeCount.toString())
            }
        }) {
            // A ready copy can refresh in the background without looking like an unsent edit.
            // Pending uploads and downloads without a ready copy still show progress.
            val showProgress = networkAvailable && conflicts == 0 && !hasAlert &&
                (if (queued > 0) sync.isSyncing else active && !offline.available)
            if (showProgress) {
                CircularProgressIndicator(Modifier.size(22.dp).testTag("sync-status-progress"), strokeWidth = 2.dp, color = tint)
            } else Icon(icon, contentDescription = null, tint = tint)
        }
    }
    if (showDetails) {
        AlertDialog(onDismissRequest = { showDetails = false },
            modifier = Modifier.testTag("sync-status-dialog"),
            title = { Text(stringResource(R.string.sync)) },
            text = {
                Column(Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (!networkAvailable) Text(stringResource(R.string.no_internet_message))
                    if (offline.initialDownload) Text(initialOfflineProgressText(offline))
                    else if (offline.isRunning) Text(stringResource(R.string.updating_offline))
                    else if (offline.available) Text(stringResource(R.string.notes_available_offline))
                    else Text(stringResource(R.string.offline_not_downloaded))
                    if (fromCache && networkAvailable) Text(stringResource(R.string.showing_cached_notes))
                    if (queued > 0) {
                        Text(if (sync.isSyncing) stringResource(R.string.sending_count, queued) else stringResource(R.string.queued_count, queued))
                        Text(stringResource(R.string.changes_saved_message))
                    }
                    if (conflicts > 0) Text(stringResource(R.string.conflict_count_message, conflicts), color = colors.error)
                    errors.forEach { Text(it, color = colors.error) }
                }
            },
            confirmButton = {
                if (conflicts > 0 && onOpenConflict != null) {
                    TextButton(onClick = { showDetails = false; onOpenConflict() }) { Text(stringResource(R.string.open_note)) }
                } else if (conflicts == 0) {
                    TextButton(onClick = { showDetails = false; onRefresh() }, enabled = !active && !isViewBusy) { Text(stringResource(R.string.refresh)) }
                }
            },
            dismissButton = { TextButton(onClick = { showDetails = false }) { Text(stringResource(R.string.close)) } },
        )
    }
}

/** Only for a durable, pending note; local-save and conflict warnings remain in the editor. */
@Composable
internal fun PendingNoteStatusControl(
    sync: SyncState,
    networkAvailable: Boolean,
    onSync: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    var showDetails by rememberSaveable { mutableStateOf(false) }
    val hasAlert = networkAvailable && sync.error != null
    val sending = networkAvailable && sync.isSyncing
    val description = when {
        hasAlert -> stringResource(R.string.send_failed)
        sending -> stringResource(R.string.sending_changes)
        !networkAvailable -> stringResource(R.string.unsent_no_internet)
        else -> stringResource(R.string.changes_saved)
    }
    IconButton(onClick = { showDetails = true },
        modifier = modifier.testTag("pending-note-status").semantics { contentDescription = description }) {
        if (sending && !hasAlert) {
            CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
        } else Icon(if (hasAlert) Icons.Outlined.ErrorOutline else Icons.Outlined.CloudUpload,
            contentDescription = null, tint = if (hasAlert) colors.error else colors.onSurfaceVariant)
    }
    if (showDetails) {
        AlertDialog(onDismissRequest = { showDetails = false },
            modifier = Modifier.testTag("pending-note-status-dialog"),
            title = { Text(stringResource(R.string.note_changes)) },
            text = {
                Column(Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(R.string.changes_saved_message))
                    when {
                        !networkAvailable -> Text(stringResource(R.string.waiting_internet))
                        sending -> Text(stringResource(R.string.sending_changes_progress))
                        sync.error == null -> Text(stringResource(R.string.changes_send_automatically))
                    }
                    sync.error?.let { Text(it, color = if (hasAlert) colors.error else colors.onSurfaceVariant) }
                }
            },
            confirmButton = {
                TextButton(onClick = { showDetails = false; onSync() },
                    enabled = networkAvailable && !sync.isSyncing) { Text(stringResource(R.string.send)) }
            },
            dismissButton = { TextButton(onClick = { showDetails = false }) { Text(stringResource(R.string.close)) } },
        )
    }
}

/** Only the first offline copy takes a temporary line in the library. */
@Composable
internal fun InitialOfflineProgress(offline: OfflineState, modifier: Modifier = Modifier) {
    if (offline.initialDownload) {
        Text(initialOfflineProgressText(offline), modifier.testTag("offline-progress"),
            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun initialOfflineProgressText(offline: OfflineState): String =
    if (offline.completed == offline.total) stringResource(R.string.downloading_attachments)
    else stringResource(R.string.offline_progress, offline.completed, offline.total)
