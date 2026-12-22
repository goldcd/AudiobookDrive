package com.goldcd.audiobookdrive.ui.drive

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderShared
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Link
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.goldcd.audiobookdrive.model.DriveFolderItem
import com.goldcd.audiobookdrive.ui.DriveBrowserUiState
import com.goldcd.audiobookdrive.ui.DrivePickerTab

@Composable
fun DriveFolderPickerDialog(
    state: DriveBrowserUiState,
    packageName: String,
    signingSha1: String,
    onDismiss: () -> Unit,
    onRetryAuth: () -> Unit,
    onConsumePendingIntent: () -> Unit,
    onAuthResolutionResult: (android.content.Intent?) -> Unit,
    onSelectTab: (DrivePickerTab) -> Unit,
    onOpenFolder: (DriveFolderItem) -> Unit,
    onSelectCurrentFolder: () -> Unit,
    onLinkInputChange: (String) -> Unit,
    onConfirmPastedLink: () -> Unit
) {
    if (!state.isOpen) return

    val clipboard = LocalClipboardManager.current
    var showOauthHelp by remember(state.errorMessage) {
        mutableStateOf(state.errorMessage?.contains("Google Cloud Console", ignoreCase = true) == true)
    }

    val authLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        onAuthResolutionResult(result.data)
    }

    LaunchedEffect(state.pendingAuthIntent) {
        val pi = state.pendingAuthIntent ?: return@LaunchedEffect
        onConsumePendingIntent()
        authLauncher.launch(IntentSenderRequest.Builder(pi).build())
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            tonalElevation = 6.dp,
            modifier = Modifier
                .fillMaxWidth(0.94f)
                .padding(vertical = 16.dp)
        ) {
            Column(modifier = Modifier.padding(20.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Cloud,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Add Google Drive Library",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold
                        )
                        if (!state.signedInEmail.isNullOrBlank()) {
                            Text(
                                text = "${state.signedInEmail} • Read-only library access",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

                when {
                    state.isAuthorizing -> {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(180.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                CircularProgressIndicator()
                                Spacer(modifier = Modifier.height(12.dp))
                                Text("Connecting to Google Drive...")
                            }
                        }
                    }

                    !state.isAuthorized -> {
                        if (!state.errorMessage.isNullOrBlank()) {
                            Card(
                                colors = CardDefaults.cardColors(
                                    containerColor = MaterialTheme.colorScheme.errorContainer
                                ),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    text = state.errorMessage,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                    modifier = Modifier.padding(12.dp)
                                )
                            }
                            Spacer(modifier = Modifier.height(10.dp))
                        }

                        Text(
                            text = "Sign in with Google to add an audiobook folder from My Drive or Shared with me. Audiobook folders are accessed strictly read-only; your private listening progress syncs separately via hidden app data.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        Spacer(modifier = Modifier.height(14.dp))

                        Button(
                            onClick = onRetryAuth,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Sign In with Google")
                        }

                        Spacer(modifier = Modifier.height(8.dp))

                        TextButton(onClick = { showOauthHelp = !showOauthHelp }) {
                            Icon(Icons.Default.Info, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(if (showOauthHelp) "Hide OAuth Setup Info" else "Need Google Cloud OAuth Client ID?")
                        }

                        AnimatedVisibility(visible = showOauthHelp) {
                            Card(
                                colors = CardDefaults.cardColors(
                                    containerColor = MaterialTheme.colorScheme.surfaceVariant
                                ),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(modifier = Modifier.padding(12.dp)) {
                                    Text(
                                        text = "In Google Cloud Console -> APIs & Services -> Enable Google Drive API -> Credentials -> Create OAuth Client ID (Android):",
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                    Spacer(modifier = Modifier.height(8.dp))
                                    CopyableFieldRow("Package", packageName) {
                                        clipboard.setText(AnnotatedString(packageName))
                                    }
                                    Spacer(modifier = Modifier.height(4.dp))
                                    CopyableFieldRow("SHA-1", signingSha1) {
                                        clipboard.setText(AnnotatedString(signingSha1))
                                    }
                                }
                            }
                        }
                    }

                    else -> {
                        // Source mode tabs: My Drive | Shared with me | Paste Link
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            DrivePickerTab.entries.forEach { tab ->
                                FilterChip(
                                    selected = state.activeTab == tab,
                                    onClick = { onSelectTab(tab) },
                                    leadingIcon = {
                                        val icon = when (tab) {
                                            DrivePickerTab.MY_DRIVE -> Icons.Default.Folder
                                            DrivePickerTab.SHARED_WITH_ME -> Icons.Default.FolderShared
                                            DrivePickerTab.PASTE_LINK -> Icons.Default.Link
                                        }
                                        Icon(icon, contentDescription = null, modifier = Modifier.size(16.dp))
                                    },
                                    label = { Text(tab.label) }
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(8.dp))

                        if (state.activeTab == DrivePickerTab.PASTE_LINK) {
                            Text(
                                text = "If a friend sent you a Google Drive folder link (e.g. \"Anyone with the link can view\"), paste it below to add their library directly:",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(modifier = Modifier.height(10.dp))

                            OutlinedTextField(
                                value = state.linkInput,
                                onValueChange = onLinkInputChange,
                                label = { Text("Google Drive folder URL or ID") },
                                placeholder = { Text("https://drive.google.com/drive/folders/...") },
                                singleLine = true,
                                trailingIcon = {
                                    IconButton(
                                        onClick = {
                                            val clip = clipboard.getText()?.text.orEmpty()
                                            if (clip.isNotBlank()) onLinkInputChange(clip)
                                        }
                                    ) {
                                        Icon(Icons.Default.ContentPaste, contentDescription = "Paste from clipboard")
                                    }
                                },
                                modifier = Modifier.fillMaxWidth()
                            )

                            if (!state.errorMessage.isNullOrBlank()) {
                                Spacer(modifier = Modifier.height(8.dp))
                                Text(
                                    text = state.errorMessage,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error
                                )
                            }

                            Spacer(modifier = Modifier.height(14.dp))

                            Button(
                                onClick = onConfirmPastedLink,
                                enabled = !state.isResolvingLink && state.linkInput.isNotBlank(),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                if (state.isResolvingLink) {
                                    CircularProgressIndicator(
                                        strokeWidth = 2.dp,
                                        modifier = Modifier.size(18.dp),
                                        color = MaterialTheme.colorScheme.onPrimary
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text("Verifying Folder...")
                                } else {
                                    Text("Add Shared Folder")
                                }
                            }
                        } else {
                            // Breadcrumb trail for My Drive or Shared with me
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                state.breadcrumbs.forEachIndexed { idx, crumb ->
                                    TextButton(onClick = { onOpenFolder(crumb) }) {
                                        Text(
                                            text = crumb.name,
                                            fontWeight = if (idx == state.breadcrumbs.lastIndex) {
                                                FontWeight.Bold
                                            } else {
                                                FontWeight.Normal
                                            }
                                        )
                                    }
                                    if (idx < state.breadcrumbs.lastIndex) {
                                        Icon(
                                            imageVector = Icons.Default.ChevronRight,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp)
                                        )
                                    }
                                }
                            }

                            HorizontalDivider()

                            if (state.isLoadingFolders) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(220.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    CircularProgressIndicator()
                                }
                            } else if (state.folders.isEmpty()) {
                                val atSharedRoot =
                                    state.breadcrumbs.lastOrNull()?.id == DriveBrowserUiState.VIRTUAL_SHARED_ROOT_ID
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(160.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = if (atSharedRoot) {
                                            "No folders appear under \"Shared with me\" yet.\nIf a friend sent a share link, switch to the \"Paste Link\" tab above."
                                        } else {
                                            "No subfolders inside \"${state.breadcrumbs.last().name}\".\nTap \"Add Library\" below to use this folder."
                                        },
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            } else {
                                LazyColumn(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 160.dp, max = 290.dp)
                                ) {
                                    items(state.folders, key = { it.id }) { folder ->
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clickable { onOpenFolder(folder) }
                                                .padding(vertical = 11.dp, horizontal = 8.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Icon(
                                                imageVector = if (folder.isShared) {
                                                    Icons.Default.FolderShared
                                                } else {
                                                    Icons.Default.Folder
                                                },
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.primary
                                            )
                                            Spacer(modifier = Modifier.width(12.dp))
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    text = folder.name,
                                                    style = MaterialTheme.typography.bodyLarge
                                                )
                                                val sharer = folder.ownerName ?: folder.ownerEmail
                                                if (folder.isShared && !sharer.isNullOrBlank()) {
                                                    Text(
                                                        text = "Shared by $sharer",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis
                                                    )
                                                }
                                            }
                                            Icon(
                                                imageVector = Icons.Default.ChevronRight,
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                        HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
                                    }
                                }
                            }

                            if (!state.errorMessage.isNullOrBlank()) {
                                Spacer(modifier = Modifier.height(6.dp))
                                Text(
                                    text = state.errorMessage,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error
                                )
                            }

                            Spacer(modifier = Modifier.height(12.dp))

                            if (state.canConfirmCurrentFolder) {
                                Button(
                                    onClick = onSelectCurrentFolder,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text("Add \"${state.breadcrumbs.last().name}\" as Library")
                                }
                            } else {
                                OutlinedButton(
                                    onClick = {},
                                    enabled = false,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text("Open a shared folder above to select it")
                                }
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(onClick = onDismiss) {
                        Text("Close")
                    }
                }
            }
        }
    }
}

@Composable
private fun CopyableFieldRow(label: String, value: String, onCopy: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = value,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace
            )
        }
        IconButton(onClick = onCopy) {
            Icon(
                imageVector = Icons.Default.ContentCopy,
                contentDescription = "Copy $label",
                modifier = Modifier.size(18.dp)
            )
        }
    }
}
