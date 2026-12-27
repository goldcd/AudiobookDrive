package com.goldcd.audiobookdrive.multiformat

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.goldcd.audiobookdrive.model.AudiobookEntry
import com.goldcd.audiobookdrive.model.ChapterSegmentationMode
import com.goldcd.audiobookdrive.model.MetadataSourceStatus

/**
 * Self-contained dialog allowing the user to customize a book's Title, Author, Narrator, and
 * Chapter segmentation mode (`By File` vs `By Duration`, or `Embedded` when present).
 *
 * Overrides are stored strictly in the user's private `appDataFolder` state, leaving shared
 * Google Drive libraries untouched.
 */
@Composable
fun EditBookMetadataDialog(
    book: AudiobookEntry,
    generatedChapterMinutes: Int,
    onDismiss: () -> Unit,
    onSave: (title: String, author: String, narrator: String, chapterMode: ChapterSegmentationMode) -> Unit,
    onResetToAuto: () -> Unit
) {
    var title by remember(book.id) { mutableStateOf(book.title) }
    var author by remember(book.id) { mutableStateOf(book.author) }
    var narrator by remember(book.id) { mutableStateOf(book.narrator) }
    var selectedMode by remember(book.id) { mutableStateOf(book.activeChapterMode) }

    val availableModes = remember(book.id, book.embeddedChapters.size, book.tracks.size) {
        buildList {
            if (book.embeddedChapters.size >= 2) {
                add(ChapterSegmentationMode.EMBEDDED)
            }
            if (book.isMultiTrack || book.embeddedChapters.size < 2) {
                add(ChapterSegmentationMode.FILE)
            }
            add(ChapterSegmentationMode.DURATION)
        }.distinct()
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = "Edit Book Metadata",
                fontWeight = FontWeight.Bold
            )
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "Saved privately to your personal settings (never alters the Google Drive folder).",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("Title") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = author,
                    onValueChange = { author = it },
                    label = { Text("Author") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = narrator,
                    onValueChange = { narrator = it },
                    label = { Text("Narrator") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                Spacer(modifier = Modifier.height(2.dp))

                Text(
                    text = "Chapters",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    availableModes.forEach { mode ->
                        val chipLabel = when (mode) {
                            ChapterSegmentationMode.EMBEDDED -> "Embedded (${book.embeddedChapters.size})"
                            ChapterSegmentationMode.FILE -> {
                                val fileCount = book.tracks.size.coerceAtLeast(1)
                                "By File ($fileCount)"
                            }
                            ChapterSegmentationMode.DURATION -> "By Duration (${generatedChapterMinutes}m)"
                        }
                        FilterChip(
                            selected = selectedMode == mode,
                            onClick = { selectedMode = mode },
                            label = {
                                Text(
                                    text = chipLabel,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        )
                    }
                }

                Text(
                    text = when (selectedMode) {
                        ChapterSegmentationMode.FILE ->
                            "Each audio file acts as a chapter. Switching modes never loses your listening position."
                        ChapterSegmentationMode.DURATION ->
                            "Slices total book audio into ${generatedChapterMinutes}-minute chapters (adjustable in Settings)."
                        ChapterSegmentationMode.EMBEDDED ->
                            "Uses the chapter markers embedded inside the audio file."
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                if (book.metadataStatus == MetadataSourceStatus.EDITED) {
                    TextButton(
                        onClick = {
                            onResetToAuto()
                            onDismiss()
                        }
                    ) {
                        Text(
                            text = "Reset to Auto-Generated",
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val cleanTitle = title.trim().ifEmpty { book.baseTitle.ifBlank { book.title } }
                    val cleanAuthor = author.trim().ifEmpty { book.baseAuthor.ifBlank { book.author } }
                    onSave(cleanTitle, cleanAuthor, narrator.trim(), selectedMode)
                    onDismiss()
                }
            ) {
                Text("Save")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}
