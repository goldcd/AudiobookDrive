package com.goldcd.audiobookdrive.ui.library

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.CloudQueue
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.goldcd.audiobookdrive.model.AppSettings
import com.goldcd.audiobookdrive.model.AudiobookEntry
import com.goldcd.audiobookdrive.model.BookPlaybackState
import com.goldcd.audiobookdrive.model.ChapterSegmentationMode
import com.goldcd.audiobookdrive.model.LibraryMount
import com.goldcd.audiobookdrive.model.LibrarySortOption
import com.goldcd.audiobookdrive.model.MetadataSourceStatus
import com.goldcd.audiobookdrive.model.SyncStatus
import com.goldcd.audiobookdrive.multiformat.EditBookMetadataDialog
import com.goldcd.audiobookdrive.ui.LibraryFilterState
import com.goldcd.audiobookdrive.ui.components.BookCoverArtwork
import com.goldcd.audiobookdrive.ui.theme.LocalIsCompactScreen
import com.goldcd.audiobookdrive.ui.util.Formatters
import com.goldcd.audiobookdrive.ui.util.NetworkUtils
import java.io.File
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ManageLibraryScreen(
    books: List<AudiobookEntry>,
    totalBooksCount: Int,
    downloadedCount: Int,
    unlinkedLocalCount: Int,
    generatedMetadataCount: Int,
    editedMetadataCount: Int,
    localStorageBytes: Long,
    filterState: LibraryFilterState,
    bookStates: Map<String, BookPlaybackState>,
    downloadProgress: Map<String, Float>,
    settings: AppSettings,
    syncStatus: SyncStatus,
    activeBookId: String?,
    resolveCoverFile: (AudiobookEntry) -> File?,
    onOpenDrawer: () -> Unit,
    onSearchQueryChange: (String) -> Unit,
    onSelectLibraryFilter: (String) -> Unit,
    onSelectMetadataFilter: (MetadataSourceStatus?) -> Unit,
    onSelectSortOption: (LibrarySortOption) -> Unit,
    onToggleSortDirection: () -> Unit,
    onToggleLocalStorage: (AudiobookEntry, Boolean) -> Unit,
    onSaveBookOverride: (bookId: String, title: String, author: String, narrator: String, mode: ChapterSegmentationMode) -> Unit,
    onResetBookOverride: (bookId: String) -> Unit,
    onPlayLocalBook: (AudiobookEntry) -> Unit,
    onRefreshLibrary: () -> Unit,
    onOpenDrivePicker: () -> Unit
) {
    val context = LocalContext.current
    val isCompact = LocalIsCompactScreen.current
    val outerHorizontalPadding = if (isCompact) 10.dp else 16.dp
    val librariesById = remember(settings.libraries) {
        settings.libraries.associateBy { it.id }
    }
    val listState = rememberLazyListState()
    var expandedBookIds by remember { mutableStateOf(setOf<String>()) }
    var editingBookId by remember { mutableStateOf<String?>(null) }
    var pendingScrollToTopAfterRefresh by remember { mutableStateOf(false) }
    var pendingUnlinkedDeleteBook by remember { mutableStateOf<AudiobookEntry?>(null) }
    var pendingMobileDataDownloadBook by remember { mutableStateOf<AudiobookEntry?>(null) }

    val requestDownloadWithMobileCheck: (AudiobookEntry) -> Unit = { targetBook ->
        if (settings.warnOnMobileDataDownload && NetworkUtils.isOnMobileData(context)) {
            pendingMobileDataDownloadBook = targetBook
        } else {
            onToggleLocalStorage(targetBook, true)
        }
    }

    // Scroll to index 0 whenever sort/library/metadata filter changes so the top result is immediately visible
    LaunchedEffect(
        filterState.sortOption,
        filterState.sortAscending,
        filterState.selectedLibraryId,
        filterState.selectedMetadataFilter
    ) {
        if (books.isNotEmpty()) {
            listState.scrollToItem(0)
        }
    }

    // Compose LazyColumn anchors scroll by item key, which can hide newly inserted top items above
    // the viewport after Refresh. Scroll back to index 0 as new top items arrive or Refresh finishes!
    LaunchedEffect(syncStatus.isSyncing, books.firstOrNull()?.id, books.size) {
        if (pendingScrollToTopAfterRefresh) {
            if (books.isNotEmpty()) {
                listState.scrollToItem(0)
            }
            if (!syncStatus.isSyncing) {
                pendingScrollToTopAfterRefresh = false
            }
        }
    }

    val subtitleText = when {
        settings.libraries.size == 1 -> settings.libraries.first().displayName
        settings.libraries.size > 1 -> "${settings.libraries.size} libraries connected"
        unlinkedLocalCount > 0 -> "Local books only"
        else -> "No libraries connected"
    }

    Scaffold(
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            TopAppBar(
                windowInsets = TopAppBarDefaults.windowInsets.union(
                    WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal)
                ),
                navigationIcon = {
                    IconButton(onClick = onOpenDrawer) {
                        Icon(Icons.Default.Menu, contentDescription = "Open Menu")
                    }
                },
                title = {
                    Column {
                        Text(
                            text = "Manage Library",
                            style = if (isCompact) {
                                MaterialTheme.typography.titleMedium
                            } else {
                                MaterialTheme.typography.titleLarge
                            },
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = subtitleText,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                },
                actions = {
                    IconButton(
                        onClick = {
                            pendingScrollToTopAfterRefresh = true
                            onRefreshLibrary()
                        },
                        enabled = !syncStatus.isSyncing &&
                            (settings.hasConfiguredLibraries || !settings.accountEmail.isNullOrBlank())
                    ) {
                        Icon(Icons.Default.Refresh, contentDescription = "Sync Libraries")
                    }
                    IconButton(onClick = onOpenDrivePicker) {
                        Icon(Icons.Default.FolderOpen, contentDescription = "Add Google Drive Library")
                    }
                }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            // 1. Compact Storage & Sync Status Summary Card
            Card(
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = outerHorizontalPadding, vertical = if (isCompact) 2.dp else 4.dp)
            ) {
                Column(
                    modifier = Modifier.padding(
                        horizontal = if (isCompact) 10.dp else 12.dp,
                        vertical = if (isCompact) 7.dp else 9.dp
                    )
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Cloud,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = "$totalBooksCount total • $downloadedCount local (${Formatters.formatBytes(localStorageBytes)})",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                    }

                    AnimatedVisibility(visible = syncStatus.isSyncing) {
                        Column(modifier = Modifier.padding(top = 8.dp)) {
                            Text(
                                text = syncStatus.message.ifBlank { "Syncing metadata..." },
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Spacer(modifier = Modifier.height(5.dp))
                            if (syncStatus.totalCount > 0) {
                                LinearProgressIndicator(
                                    progress = {
                                        (syncStatus.completedCount.toFloat() / syncStatus.totalCount.toFloat())
                                            .coerceIn(0f, 1f)
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                )
                            } else {
                                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            }
                        }
                    }

                    if (!syncStatus.errorMessage.isNullOrBlank()) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = syncStatus.errorMessage,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            // 2. Compact Single-Line Search Bar
            OutlinedTextField(
                value = filterState.searchQuery,
                onValueChange = onSearchQueryChange,
                placeholder = {
                    Text(
                        text = "Search books, authors, or paths...",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                trailingIcon = {
                    if (filterState.searchQuery.isNotEmpty()) {
                        IconButton(onClick = { onSearchQueryChange("") }) {
                            Icon(Icons.Default.Clear, contentDescription = "Clear search")
                        }
                    }
                },
                singleLine = true,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = outerHorizontalPadding, vertical = if (isCompact) 2.dp else 3.dp)
            )

            // 3. Library Source Filter Chips (always shown when >=1 library or unlinked local books exist)
            if (settings.libraries.isNotEmpty() || unlinkedLocalCount > 0) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = outerHorizontalPadding, vertical = 0.dp)
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(if (isCompact) 6.dp else 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    FilterChip(
                        selected = filterState.selectedLibraryId == LibraryFilterState.FILTER_ALL_LIBRARIES &&
                            filterState.selectedMetadataFilter == null,
                        onClick = { onSelectLibraryFilter(LibraryFilterState.FILTER_ALL_LIBRARIES) },
                        label = { Text("All", maxLines = 1, softWrap = false) }
                    )

                    settings.libraries.forEach { lib ->
                        FilterChip(
                            selected = filterState.selectedLibraryId == lib.id,
                            onClick = {
                                val next = if (filterState.selectedLibraryId == lib.id) {
                                    LibraryFilterState.FILTER_ALL_LIBRARIES
                                } else {
                                    lib.id
                                }
                                onSelectLibraryFilter(next)
                            },
                            leadingIcon = {
                                Box(
                                    modifier = Modifier
                                        .size(10.dp)
                                        .clip(CircleShape)
                                        .background(Color(lib.colorArgb))
                                )
                            },
                            label = {
                                Text(
                                    text = lib.displayName,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            },
                            modifier = Modifier.widthIn(max = 220.dp)
                        )
                    }

                    if (unlinkedLocalCount > 0) {
                        FilterChip(
                            selected = filterState.selectedLibraryId == LibraryFilterState.FILTER_LOCAL_ONLY,
                            onClick = {
                                val next = if (filterState.selectedLibraryId == LibraryFilterState.FILTER_LOCAL_ONLY) {
                                    LibraryFilterState.FILTER_ALL_LIBRARIES
                                } else {
                                    LibraryFilterState.FILTER_LOCAL_ONLY
                                }
                                onSelectLibraryFilter(next)
                            },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Default.Smartphone,
                                    contentDescription = null,
                                    modifier = Modifier.size(14.dp)
                                )
                            },
                            label = {
                                Text(
                                    text = "Local only ($unlinkedLocalCount)",
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        )
                    }

                    FilterChip(
                        selected = filterState.selectedMetadataFilter == MetadataSourceStatus.GENERATED,
                        onClick = { onSelectMetadataFilter(MetadataSourceStatus.GENERATED) },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Default.AutoAwesome,
                                contentDescription = null,
                                modifier = Modifier.size(14.dp)
                            )
                        },
                        label = {
                            Text(
                                text = "Generated ($generatedMetadataCount)",
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    )

                    FilterChip(
                        selected = filterState.selectedMetadataFilter == MetadataSourceStatus.EDITED,
                        onClick = { onSelectMetadataFilter(MetadataSourceStatus.EDITED) },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Default.Edit,
                                contentDescription = null,
                                modifier = Modifier.size(14.dp)
                            )
                        },
                        label = {
                            Text(
                                text = "Edited ($editedMetadataCount)",
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    )

                    FilterChip(
                        selected = false,
                        onClick = onOpenDrivePicker,
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Default.Add,
                                contentDescription = "Add library",
                                modifier = Modifier.size(15.dp)
                            )
                        },
                        label = { Text("Add Library", maxLines = 1, softWrap = false) }
                    )
                }
            }

            // 4. Sort Chips + Direction Toggle
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = outerHorizontalPadding, vertical = 0.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = onToggleSortDirection,
                    modifier = Modifier.size(if (isCompact) 32.dp else 36.dp)
                ) {
                    Icon(
                        imageVector = if (filterState.sortAscending) {
                            Icons.Default.ArrowUpward
                        } else {
                            Icons.Default.ArrowDownward
                        },
                        contentDescription = if (filterState.sortAscending) "Ascending" else "Descending",
                        tint = MaterialTheme.colorScheme.primary
                    )
                }
                Spacer(modifier = Modifier.width(4.dp))
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(if (isCompact) 6.dp else 8.dp)
                ) {
                    LibrarySortOption.entries.forEach { option ->
                        FilterChip(
                            selected = filterState.sortOption == option,
                            onClick = { onSelectSortOption(option) },
                            label = { Text(option.label, maxLines = 1, softWrap = false) }
                        )
                    }
                }
            }

            // 5. Book List or Empty Prompt
            if (!settings.hasConfiguredLibraries && totalBooksCount == 0) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = "No Audiobook Libraries Linked Yet",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = "Add a folder from your Google Drive or a friend's shared library to browse and download M4B audiobooks.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(16.dp))
                        Button(onClick = onOpenDrivePicker, modifier = Modifier.fillMaxWidth()) {
                            Text("Add Google Drive Library")
                        }
                    }
                }
            } else if (books.isEmpty() && !syncStatus.isSyncing) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = if (filterState.searchQuery.isNotBlank()) {
                            "No books match \"${filterState.searchQuery}\"."
                        } else {
                            "No .m4b audiobooks found for the selected filter."
                        },
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                LazyColumn(
                    state = listState,
                    contentPadding = PaddingValues(
                        horizontal = outerHorizontalPadding,
                        vertical = if (isCompact) 6.dp else 8.dp
                    ),
                    verticalArrangement = Arrangement.spacedBy(if (isCompact) 8.dp else 10.dp),
                    modifier = Modifier.fillMaxSize()
                ) {
                    items(books, key = { it.id }) { book ->
                        val sourceMount = book.libraryId?.let { librariesById[it] }
                        val isExpanded = book.id in expandedBookIds
                        val toggleExpand = {
                            expandedBookIds = if (isExpanded) {
                                expandedBookIds - book.id
                            } else {
                                expandedBookIds + book.id
                            }
                        }
                        LibraryBookCard(
                            book = book,
                            sourceLibrary = sourceMount,
                            playbackState = bookStates[book.id],
                            downloadFraction = downloadProgress[book.id],
                            isActiveInPlayer = book.id == activeBookId,
                            isCompact = isCompact,
                            isExpanded = isExpanded,
                            coverFile = resolveCoverFile(book),
                            onToggleExpand = toggleExpand,
                            onEditMetadata = { editingBookId = book.id },
                            onToggleLocal = { desired ->
                                if (desired) {
                                    requestDownloadWithMobileCheck(book)
                                } else if (sourceMount == null && book.isDownloaded) {
                                    // Unlinked local book: warn user they cannot re-download it!
                                    pendingUnlinkedDeleteBook = book
                                } else {
                                    onToggleLocalStorage(book, false)
                                }
                            },
                            onClickCard = {
                                if (book.isDownloaded) {
                                    onPlayLocalBook(book)
                                } else {
                                    toggleExpand()
                                }
                            }
                        )
                    }
                }
            }
        }
    }

    val editingBook = remember(editingBookId, books) {
        editingBookId?.let { targetId -> books.firstOrNull { it.id == targetId } }
    }
    editingBook?.let { targetBook ->
        EditBookMetadataDialog(
            book = targetBook,
            generatedChapterMinutes = settings.generatedChapterMinutes,
            onDismiss = { editingBookId = null },
            onSave = { newTitle, newAuthor, newNarrator, newMode ->
                onSaveBookOverride(targetBook.id, newTitle, newAuthor, newNarrator, newMode)
            },
            onResetToAuto = {
                onResetBookOverride(targetBook.id)
            }
        )
    }

    pendingMobileDataDownloadBook?.let { mobileBook ->
        val sizeMbLabel = if (mobileBook.sizeBytes > 0L) {
            val mb = (mobileBook.sizeBytes.toDouble() / (1024.0 * 1024.0)).roundToInt().coerceAtLeast(1)
            "${mb}MB"
        } else {
            "this book"
        }
        AlertDialog(
            onDismissRequest = { pendingMobileDataDownloadBook = null },
            title = { Text("Mobile Data Download") },
            text = {
                Text("Download $sizeMbLabel over mobile?\nWarning can be turned off in settings.")
            },
            confirmButton = {
                Button(
                    onClick = {
                        onToggleLocalStorage(mobileBook, true)
                        pendingMobileDataDownloadBook = null
                    }
                ) {
                    Text("OK")
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingMobileDataDownloadBook = null }) {
                    Text("Cancel")
                }
            }
        )
    }

    pendingUnlinkedDeleteBook?.let { unlinkedBook ->
        AlertDialog(
            onDismissRequest = { pendingUnlinkedDeleteBook = null },
            title = { Text("Delete Local Copy?") },
            text = {
                Text(
                    "\"${unlinkedBook.title}\" is no longer linked to any connected library. " +
                        "If you turn off local storage, it will be deleted from this device and " +
                        "cannot be re-downloaded unless you add its library again."
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        onToggleLocalStorage(unlinkedBook, false)
                        pendingUnlinkedDeleteBook = null
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    )
                ) {
                    Text("Delete Local Copy")
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingUnlinkedDeleteBook = null }) {
                    Text("Keep Local")
                }
            }
        )
    }
}

@Composable
private fun LibraryBookCard(
    book: AudiobookEntry,
    sourceLibrary: LibraryMount?,
    playbackState: BookPlaybackState?,
    downloadFraction: Float?,
    isActiveInPlayer: Boolean,
    isCompact: Boolean,
    isExpanded: Boolean,
    coverFile: File?,
    onToggleExpand: () -> Unit,
    onEditMetadata: () -> Unit,
    onToggleLocal: (Boolean) -> Unit,
    onClickCard: () -> Unit
) {
    val isDownloading = downloadFraction != null
    val progressPct = book.progressPercent(playbackState)
    val metaParts = buildList {
        if (book.durationMs > 0) add(Formatters.formatHumanDurationShort(book.durationMs))
        if (book.chapters.size > 1) add("${book.chapters.size}\u00A0ch")
        if (book.sizeBytes > 0) add(Formatters.formatBytes(book.sizeBytes))
        val dt = Formatters.formatShortDate(book.dateAddedEpochMs)
        if (dt.isNotEmpty()) add(dt)
    }

    Card(
        shape = RoundedCornerShape(if (isCompact) 14.dp else 18.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (isActiveInPlayer) {
                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
            } else {
                MaterialTheme.colorScheme.surface
            }
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
        modifier = Modifier
            .fillMaxWidth()
            .animateContentSize()
            .clickable { onClickCard() }
    ) {
        Column(modifier = Modifier.padding(if (isCompact) 10.dp else 12.dp)) {
            Row(
                verticalAlignment = if (isExpanded) Alignment.Top else Alignment.CenterVertically
            ) {
                BookCoverArtwork(
                    book = book,
                    coverFile = coverFile,
                    cornerRadius = if (isCompact) 10.dp else 12.dp,
                    compact = true,
                    modifier = Modifier.size(if (isCompact) 48.dp else 58.dp)
                )

                Spacer(modifier = Modifier.width(if (isCompact) 10.dp else 12.dp))

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = book.title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        maxLines = if (isExpanded) Int.MAX_VALUE else 2,
                        overflow = if (isExpanded) TextOverflow.Clip else TextOverflow.Ellipsis
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        if (sourceLibrary != null) {
                            Box(
                                modifier = Modifier
                                    .size(if (isCompact) 8.dp else 9.dp)
                                    .clip(CircleShape)
                                    .background(Color(sourceLibrary.colorArgb))
                            )
                        }
                        Text(
                            text = book.author,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = if (isExpanded) Int.MAX_VALUE else 1,
                            overflow = if (isExpanded) TextOverflow.Clip else TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

                Spacer(modifier = Modifier.width(if (isCompact) 6.dp else 8.dp))

                // Local vs Remote Toggle Column
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    if (isDownloading) {
                        Box(contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(
                                progress = { downloadFraction },
                                strokeWidth = 3.dp,
                                modifier = Modifier.size(if (isCompact) 30.dp else 34.dp)
                            )
                        }
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = "${(downloadFraction * 100).toInt()}%",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                            softWrap = false
                        )
                    } else {
                        Box(
                            modifier = if (isCompact) {
                                Modifier.size(width = 44.dp, height = 28.dp)
                            } else {
                                Modifier
                            },
                            contentAlignment = Alignment.Center
                        ) {
                            Switch(
                                checked = book.isDownloaded,
                                onCheckedChange = onToggleLocal,
                                modifier = if (isCompact) Modifier.scale(0.82f) else Modifier
                            )
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Icon(
                                imageVector = if (book.isDownloaded) {
                                    Icons.Default.Smartphone
                                } else {
                                    Icons.Default.CloudQueue
                                },
                                contentDescription = null,
                                tint = if (book.isDownloaded) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                modifier = Modifier.size(if (isCompact) 11.dp else 13.dp)
                            )
                            Text(
                                text = if (book.isDownloaded) "Local" else "Remote",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = if (book.isDownloaded) FontWeight.Bold else FontWeight.Normal,
                                maxLines = 1,
                                softWrap = false,
                                color = if (book.isDownloaded) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                }
                            )
                        }
                    }
                }
            }

            // Full-width metadata line + Expand/Collapse drop-down button
            Spacer(modifier = Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = metaParts.joinToString(" • "),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = if (isExpanded) Int.MAX_VALUE else 1,
                    overflow = if (isExpanded) TextOverflow.Clip else TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )

                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f),
                    modifier = Modifier
                        .size(if (isCompact) 24.dp else 26.dp)
                        .clip(CircleShape)
                        .clickable { onToggleExpand() }
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = if (isExpanded) {
                                Icons.Default.ExpandLess
                            } else {
                                Icons.Default.ExpandMore
                            },
                            contentDescription = if (isExpanded) "Collapse details" else "Expand details",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(if (isCompact) 18.dp else 20.dp)
                        )
                    }
                }
            }

            // Expanded details Drawer: Metadata status + Edit pencil, Narrator, Source Library, Path, and Synopsis
            if (isExpanded) {
                Spacer(modifier = Modifier.height(8.dp))
                HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
                Spacer(modifier = Modifier.height(6.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    val statusText = when (book.metadataStatus) {
                        MetadataSourceStatus.GENERATED ->
                            "Generated metadata • Chapters: ${book.activeChapterMode.label}"
                        MetadataSourceStatus.EDITED ->
                            "Edited metadata • Chapters: ${book.activeChapterMode.label}"
                        MetadataSourceStatus.EMBEDDED ->
                            "Embedded M4B metadata"
                    }
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = if (book.metadataStatus != MetadataSourceStatus.EMBEDDED) {
                            FontWeight.SemiBold
                        } else {
                            FontWeight.Normal
                        },
                        color = when (book.metadataStatus) {
                            MetadataSourceStatus.EDITED -> MaterialTheme.colorScheme.primary
                            MetadataSourceStatus.GENERATED -> MaterialTheme.colorScheme.secondary
                            MetadataSourceStatus.EMBEDDED -> MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.weight(1f)
                    )

                    Surface(
                        shape = RoundedCornerShape(50),
                        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f),
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .clickable { onEditMetadata() }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Edit,
                                contentDescription = "Edit metadata",
                                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.size(14.dp)
                            )
                            Text(
                                text = "Edit",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(6.dp))

                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (book.narrator.isNotBlank() &&
                        !book.narrator.equals(book.author, ignoreCase = true)
                    ) {
                        Text(
                            text = "Narrator: ${book.narrator}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        if (sourceLibrary != null) {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(Color(sourceLibrary.colorArgb))
                            )
                        }
                        Text(
                            text = "Library: ${sourceLibrary?.displayName ?: "Local only (unlinked)"}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    val displayPath = book.relativePath.ifBlank { book.fileName }
                    if (displayPath.isNotBlank()) {
                        val fileCountSuffix = if (book.tracks.size > 1) {
                            " (${book.tracks.size} audio files)"
                        } else {
                            ""
                        }
                        Text(
                            text = "Path: $displayPath$fileCountSuffix",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    if (book.description.isNotBlank()) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = book.description.trim(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            // Listening progress bar & Play badge if started or local
            if (progressPct > 0 || book.isDownloaded) {
                Spacer(modifier = Modifier.height(10.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    LinearProgressIndicator(
                        progress = { book.progressFraction(playbackState) },
                        modifier = Modifier
                            .weight(1f)
                            .height(5.dp)
                    )
                    Text(
                        text = when {
                            playbackState?.isCompleted == true -> "Finished"
                            progressPct > 0 -> "$progressPct%"
                            else -> "Unplayed"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        softWrap = false
                    )
                    if (book.isDownloaded) {
                        Surface(
                            shape = RoundedCornerShape(50),
                            color = MaterialTheme.colorScheme.primaryContainer
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Default.PlayArrow,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.size(14.dp)
                                )
                                Text(
                                    text = if (isActiveInPlayer) "Loaded" else "Play",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
