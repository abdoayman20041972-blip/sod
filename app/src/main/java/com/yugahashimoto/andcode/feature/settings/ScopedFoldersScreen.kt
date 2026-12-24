package com.yugahashimoto.andcode.feature.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.yugahashimoto.andcode.BuildConfig
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.core.storage.DeviceStorageAccess
import com.yugahashimoto.andcode.core.storage.ScopedFolder
import com.yugahashimoto.andcode.core.storage.ScopedFolderStatus
import com.yugahashimoto.andcode.core.storage.ScopedFolderStore

/**
 * Phase 7 management screen: scoped folders only by default.
 *
 * Each folder the user picks (SAF, persistable grant) is bound live at `/mnt/<name>` for new
 * agent sessions when a real host path can be derived and opened; otherwise its row says why
 * it is not bound. Read-only is the default; turning write on asks first. All-files access is
 * a separately labelled opt-in at the bottom, off by default, and needs the system grant too.
 * Changes apply to new sessions; running processes keep the mounts they started with.
 */
@Suppress("LongMethod") // One management screen: folder list, write warning, all-files opt-in.
@Composable
fun ScopedFoldersScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val store = remember(context) { ScopedFolderStore(context) }
    val access = remember(context) { DeviceStorageAccess(context, store) }
    var revision by remember { mutableIntStateOf(0) }
    var pendingWrite by remember { mutableStateOf<ScopedFolder?>(null) }
    var showAllFilesWarning by remember { mutableStateOf(false) }

    val picker =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) {
                store.add(uri)
                revision++
            }
        }
    val allFilesSettings =
        rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            revision++
        }

    // Re-read on every revision so add/remove/toggle and returning from system settings show.
    val folders = remember(revision) { store.folders() }
    val allFilesEnabled = remember(revision) { store.allFilesEnabled }
    val allFilesGranted = remember(revision) { access.isGranted() }

    SettingsScaffold(title = stringResource(R.string.scoped_folders_title), onBack = onBack) { padding ->
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(horizontal = 20.dp)
                    .verticalScroll(rememberScrollState()),
        ) {
            Spacer(Modifier.height(8.dp))
            Text(
                stringResource(R.string.scoped_folders_intro),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(16.dp))
            Button(onClick = { picker.launch(null) }, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.scoped_folders_add))
            }
            Spacer(Modifier.height(16.dp))

            if (folders.isEmpty()) {
                Text(
                    stringResource(R.string.scoped_folders_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            folders.forEach { folder ->
                val status = store.statusOf(folder)
                Column(modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
                    Text(folder.displayName, fontWeight = FontWeight.SemiBold)
                    Text(
                        folder.guestPath,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        stringResource(
                            when (status) {
                                ScopedFolderStatus.AVAILABLE -> R.string.scoped_folders_status_available
                                ScopedFolderStatus.NO_REAL_PATH -> R.string.scoped_folders_status_no_path
                                ScopedFolderStatus.NO_RAW_ACCESS -> R.string.scoped_folders_status_no_access
                                ScopedFolderStatus.NOT_WRITABLE -> R.string.scoped_folders_status_not_writable
                                ScopedFolderStatus.WHOLE_VOLUME -> R.string.scoped_folders_status_whole_volume
                            },
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color =
                            if (status == ScopedFolderStatus.AVAILABLE) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.error
                            },
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            stringResource(R.string.scoped_folders_allow_write),
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Switch(
                            checked = !folder.readOnly,
                            onCheckedChange = { write ->
                                if (write) {
                                    pendingWrite = folder
                                } else {
                                    store.setReadOnly(folder.guestName, true)
                                    revision++
                                }
                            },
                        )
                        TextButton(onClick = {
                            store.remove(folder.guestName)
                            revision++
                        }) {
                            Text(stringResource(R.string.scoped_folders_remove))
                        }
                    }
                }
            }

            Spacer(Modifier.height(12.dp))
            Text(
                stringResource(R.string.scoped_folders_readonly_limit),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Spacer(Modifier.height(28.dp))
            Text(
                stringResource(R.string.scoped_folders_all_files_title),
                fontWeight = FontWeight.SemiBold,
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                stringResource(R.string.scoped_folders_all_files_body),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (BuildConfig.HAS_ALL_FILES_ACCESS) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        stringResource(R.string.scoped_folders_all_files_toggle),
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Switch(
                        checked = allFilesEnabled,
                        onCheckedChange = { enabled ->
                            if (enabled) {
                                showAllFilesWarning = true
                            } else {
                                store.allFilesEnabled = false
                                revision++
                            }
                        },
                    )
                }
                if (allFilesEnabled && !allFilesGranted) {
                    Text(
                        stringResource(R.string.scoped_folders_all_files_needs_grant),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    TextButton(onClick = {
                        runCatching { allFilesSettings.launch(access.settingsIntent()) }
                            .onFailure {
                                runCatching { allFilesSettings.launch(access.settingsFallbackIntent()) }
                            }
                    }) {
                        Text(stringResource(R.string.scoped_folders_all_files_grant))
                    }
                }
            } else {
                Text(
                    stringResource(R.string.scoped_folders_all_files_unavailable),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(28.dp))
        }
    }

    pendingWrite?.let { folder ->
        AlertDialog(
            onDismissRequest = { pendingWrite = null },
            title = { Text(stringResource(R.string.scoped_folders_write_warning_title)) },
            text = {
                Text(
                    stringResource(
                        R.string.scoped_folders_write_warning_body,
                        folder.displayName,
                        folder.guestPath,
                    ),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    store.setReadOnly(folder.guestName, false)
                    pendingWrite = null
                    revision++
                }) { Text(stringResource(R.string.scoped_folders_write_warning_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { pendingWrite = null }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    if (showAllFilesWarning) {
        AlertDialog(
            onDismissRequest = { showAllFilesWarning = false },
            title = { Text(stringResource(R.string.risk_warning_all_files_title)) },
            text = { Text(stringResource(R.string.risk_warning_all_files_body)) },
            confirmButton = {
                TextButton(onClick = {
                    store.allFilesEnabled = true
                    showAllFilesWarning = false
                    revision++
                    if (!access.isGranted()) {
                        runCatching { allFilesSettings.launch(access.settingsIntent()) }
                            .onFailure {
                                runCatching { allFilesSettings.launch(access.settingsFallbackIntent()) }
                            }
                    }
                }) { Text(stringResource(R.string.scoped_folders_write_warning_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { showAllFilesWarning = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}
