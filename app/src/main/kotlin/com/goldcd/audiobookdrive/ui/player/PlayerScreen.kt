package com.goldcd.audiobookdrive.ui.player

import android.content.res.Configuration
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
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.FormatListBulleted
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Bedtime
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Forward30
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay30
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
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
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.goldcd.audiobookdrive.model.AppSettings
import com.goldcd.audiobookdrive.model.AudiobookEntry
import com.goldcd.audiobookdrive.model.BookPlaybackState
import com.goldcd.audiobookdrive.model.ChapterInfo
import com.goldcd.audiobookdrive.model.LibrarySourceMode
import com.goldcd.audiobookdrive.model.SyncStatus
import com.goldcd.audiobookdrive.playback.PlaybackUiState
import com.goldcd.audiobookdrive.ui.components.BookCoverArtwork
import com.goldcd.audiobookdrive.ui.components.ElasticScrubber
import com.goldcd.audiobookdrive.ui.theme.LocalIsCompactScreen
import com.goldcd.audiobookdrive.ui.util.Formatters
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlayerScreen(
    playbackState: PlaybackUiState,
    downloadedBooks: List<AudiobookEntry>,
    allBooksCount: Int,
    bookStates: Map<String, BookPlaybackState>,
    settings: AppSettings,
    syncStatus: SyncStatus,
    resolveCoverFile: (AudiobookEntry) -> File?,
    onOpenDrawer: () -> Unit,
    onSelectDownloadedBook: (AudiobookEntry) -> Unit,
    onTogglePlayPause: () -> Unit,
    onSeekTo: (Long) -> Unit,
    onSkipBack: () -> Unit,
    onSkipForward: () -> Unit,
    onPreviousChapter: () -> Unit,
    onNextChapter: () -> Unit,
    onJumpToChapter: (ChapterInfo) -> Unit,
    onSetPlaybackSpeed: (Float) -> Unit,
    onStartSleepMinutes: (Int) -> Unit,
    onStartSleepEndOfChapter: () -> Unit,
    onCancelSleepTimer: () -> Unit,
    onToggleRemainingTimeMode: () -> Unit,
    onOpenManageLibrary: () -> Unit,
    onOpenDrivePicker: () -> Unit
) {
    var bookDropdownExpanded by remember { mutableStateOf(false) }
    var showChaptersSheet by remember { mutableStateOf(false) }
    var showSpeedSheet by remember { mutableStateOf(false) }
    var showSleepSheet by remember { mutableStateOf(false) }
    var showSynopsisDialog by remember { mutableStateOf(false) }

    val activeBook = playbackState.activeBook
    val isCompactScreen = LocalIsCompactScreen.current

    Scaffold(
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            TopAppBar(
                windowInsets = TopAppBarDefaults.windowInsets.union(
                    WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal)
                ),
                navigationIcon = {
                    IconButton(onClick = onOpenDrawer) {
                        Icon(
                            imageVector = Icons.Default.Menu,
                            contentDescription = "Open Menu"
                        )
                    }
                },
                title = {
                    // Top-bar local books dropdown selector
                    Box {
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.75f),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(end = 8.dp)
                                .clickable(enabled = downloadedBooks.isNotEmpty()) {
                                    bookDropdownExpanded = true
                                }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                if (activeBook != null) {
                                    BookCoverArtwork(
                                        book = activeBook,
                                        coverFile = resolveCoverFile(activeBook),
                                        cornerRadius = 6.dp,
                                        compact = true,
                                        modifier = Modifier.size(28.dp)
                                    )
                                    Spacer(modifier = Modifier.width(10.dp))
                                }
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = when {
                                            activeBook != null -> activeBook.title
                                            downloadedBooks.isNotEmpty() -> "Select Local Book"
                                            else -> "No Local Books Downloaded"
                                        },
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = if (downloadedBooks.isNotEmpty()) {
                                            "${downloadedBooks.size} local book${if (downloadedBooks.size == 1) "" else "s"} ready"
                                        } else {
                                            "Download books from Manage Library"
                                        },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                Icon(
                                    imageVector = Icons.Default.ArrowDropDown,
                                    contentDescription = "Select local book"
                                )
                            }
                        }

                        DropdownMenu(
                            expanded = bookDropdownExpanded,
                            onDismissRequest = { bookDropdownExpanded = false },
                            modifier = Modifier.fillMaxWidth(0.86f)
                        ) {
                            downloadedBooks.forEach { book ->
                                val pct = book.progressPercent(bookStates[book.id])
                                val isCurrent = book.id == activeBook?.id
                                DropdownMenuItem(
                                    leadingIcon = {
                                        BookCoverArtwork(
                                            book = book,
                                            coverFile = resolveCoverFile(book),
                                            cornerRadius = 6.dp,
                                            compact = true,
                                            modifier = Modifier.size(36.dp)
                                        )
                                    },
                                    text = {
                                        Column {
                                            Text(
                                                text = book.title,
                                                fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Medium,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Text(
                                                text = "${book.author} • $pct% listened",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    },
                                    trailingIcon = {
                                        if (isCurrent) {
                                            Icon(
                                                imageVector = Icons.Default.Check,
                                                contentDescription = "Loaded",
                                                tint = MaterialTheme.colorScheme.primary
                                            )
                                        }
                                    },
                                    onClick = {
                                        bookDropdownExpanded = false
                                        onSelectDownloadedBook(book)
                                    }
                                )
                            }
                        }
                    }
                }
            )
        }
    ) { innerPadding ->
        if (activeBook == null) {
            EmptyPlayerWelcomeState(
                sourceMode = settings.sourceMode,
                allBooksCount = allBooksCount,
                syncStatus = syncStatus,
                onOpenDrivePicker = onOpenDrivePicker,
                onOpenManageLibrary = onOpenManageLibrary,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            )
        } else {
            val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
            val currentChap = playbackState.currentChapter
            val totalChaps = activeBook.chapters.size
            val totalDur = playbackState.durationMs.takeIf { it > 0 } ?: activeBook.durationMs
            val pos = playbackState.positionMs.coerceIn(0L, totalDur.coerceAtLeast(1L))

            val chapStartMs = currentChap?.startMs ?: 0L
            val chapDurationMs = currentChap?.durationMs?.takeIf { it > 0L } ?: totalDur.coerceAtLeast(1L)
            val chapElapsedMs = (pos - chapStartMs).coerceIn(0L, chapDurationMs)
            val chapRemainingMs = (chapDurationMs - chapElapsedMs).coerceAtLeast(0L)
            val bookRemainingMs = (totalDur - pos).coerceAtLeast(0L)
            val bookPercent = if (totalDur > 0L) ((pos * 100L) / totalDur).coerceIn(0L, 100L) else 0L

            if (isLandscape) {
                // Non-scrolling 2-column landscape layout: Cover Art on left, Controls on right
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                        .padding(horizontal = 20.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(24.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .weight(0.40f)
                            .fillMaxHeight(),
                        contentAlignment = Alignment.Center
                    ) {
                        PlayerCoverArtCard(
                            activeBook = activeBook,
                            coverFile = resolveCoverFile(activeBook),
                            sleepTimerRemainingMs = playbackState.sleepTimerRemainingMs,
                            sleepEndOfChapter = playbackState.sleepEndOfChapter,
                            onClickSynopsis = { showSynopsisDialog = true },
                            modifier = Modifier
                                .fillMaxHeight(0.96f)
                                .aspectRatio(1f)
                        )
                    }

                    Column(
                        modifier = Modifier
                            .weight(0.60f)
                            .fillMaxHeight()
                            .verticalScroll(rememberScrollState()),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.SpaceEvenly
                    ) {
                        PlayerTitleAndChapterHeader(
                            activeBook = activeBook,
                            currentChap = currentChap,
                            totalChaps = totalChaps,
                            compact = true,
                            onOpenChapters = { showChaptersSheet = true }
                        )

                        PlayerScrubberSection(
                            chapElapsedMs = chapElapsedMs,
                            chapDurationMs = chapDurationMs,
                            chapStartMs = chapStartMs,
                            chapRemainingMs = chapRemainingMs,
                            bookPercent = bookPercent,
                            bookRemainingMs = bookRemainingMs,
                            totalChaps = totalChaps,
                            compact = true,
                            onSeekTo = onSeekTo
                        )

                        PlayerTransportControlsRow(
                            isPlaying = playbackState.isPlaying,
                            isBuffering = playbackState.isBuffering,
                            skipBackSec = settings.skipBackSec,
                            skipForwardSec = settings.skipForwardSec,
                            compact = true,
                            onPreviousChapter = onPreviousChapter,
                            onSkipBack = onSkipBack,
                            onTogglePlayPause = onTogglePlayPause,
                            onSkipForward = onSkipForward,
                            onNextChapter = onNextChapter
                        )

                        PlayerUtilityChipsRow(
                            playbackSpeed = playbackState.playbackSpeed,
                            chaptersCount = activeBook.chapters.size,
                            sleepTimerRemainingMs = playbackState.sleepTimerRemainingMs,
                            sleepEndOfChapter = playbackState.sleepEndOfChapter,
                            compact = true,
                            onOpenSpeed = { showSpeedSheet = true },
                            onOpenChapters = { showChaptersSheet = true },
                            onOpenSleep = { showSleepSheet = true }
                        )
                    }
                }
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                        .verticalScroll(rememberScrollState())
                        .padding(
                            horizontal = if (isCompactScreen) 14.dp else 24.dp,
                            vertical = if (isCompactScreen) 6.dp else 8.dp
                        ),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.SpaceBetween
                ) {
                    PlayerCoverArtCard(
                        activeBook = activeBook,
                        coverFile = resolveCoverFile(activeBook),
                        sleepTimerRemainingMs = playbackState.sleepTimerRemainingMs,
                        sleepEndOfChapter = playbackState.sleepEndOfChapter,
                        onClickSynopsis = { showSynopsisDialog = true },
                        modifier = Modifier
                            .fillMaxWidth(if (isCompactScreen) 0.66f else 0.74f)
                            .aspectRatio(1f)
                    )

                    Spacer(modifier = Modifier.height(14.dp))

                    PlayerTitleAndChapterHeader(
                        activeBook = activeBook,
                        currentChap = currentChap,
                        totalChaps = totalChaps,
                        compact = false,
                        onOpenChapters = { showChaptersSheet = true }
                    )

                    Spacer(modifier = Modifier.height(10.dp))

                    PlayerScrubberSection(
                        chapElapsedMs = chapElapsedMs,
                        chapDurationMs = chapDurationMs,
                        chapStartMs = chapStartMs,
                        chapRemainingMs = chapRemainingMs,
                        bookPercent = bookPercent,
                        bookRemainingMs = bookRemainingMs,
                        totalChaps = totalChaps,
                        compact = false,
                        onSeekTo = onSeekTo
                    )

                    Spacer(modifier = Modifier.height(14.dp))

                    PlayerTransportControlsRow(
                        isPlaying = playbackState.isPlaying,
                        isBuffering = playbackState.isBuffering,
                        skipBackSec = settings.skipBackSec,
                        skipForwardSec = settings.skipForwardSec,
                        compact = false,
                        onPreviousChapter = onPreviousChapter,
                        onSkipBack = onSkipBack,
                        onTogglePlayPause = onTogglePlayPause,
                        onSkipForward = onSkipForward,
                        onNextChapter = onNextChapter
                    )

                    Spacer(modifier = Modifier.height(14.dp))

                    PlayerUtilityChipsRow(
                        playbackSpeed = playbackState.playbackSpeed,
                        chaptersCount = activeBook.chapters.size,
                        sleepTimerRemainingMs = playbackState.sleepTimerRemainingMs,
                        sleepEndOfChapter = playbackState.sleepEndOfChapter,
                        compact = false,
                        onOpenSpeed = { showSpeedSheet = true },
                        onOpenChapters = { showChaptersSheet = true },
                        onOpenSleep = { showSleepSheet = true }
                    )
                }
            }
        }
    }

    // --- Chapters Bottom Sheet ---
    if (showChaptersSheet && activeBook != null) {
        ModalBottomSheet(onDismissRequest = { showChaptersSheet = false }) {
            val activeIdx = playbackState.currentChapter?.index ?: 0
            val listState = rememberLazyListState()
            LaunchedEffect(activeIdx) {
                if (activeIdx in activeBook.chapters.indices) {
                    listState.scrollToItem((activeIdx - 2).coerceAtLeast(0))
                }
            }

            Column(modifier = Modifier.padding(bottom = 24.dp)) {
                Text(
                    text = "Chapters (${activeBook.chapters.size})",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp)
                )
                HorizontalDivider()
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 420.dp)
                ) {
                    items(activeBook.chapters, key = { it.index }) { chap ->
                        val isCurrent = chap.index == activeIdx
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(
                                    if (isCurrent) {
                                        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                                    } else {
                                        MaterialTheme.colorScheme.surface
                                    }
                                )
                                .clickable {
                                    showChaptersSheet = false
                                    onJumpToChapter(chap)
                                }
                                .padding(horizontal = 20.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "${chap.index + 1}.",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Normal,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.width(36.dp)
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = chap.title,
                                    style = MaterialTheme.typography.bodyLarge,
                                    fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Medium,
                                    color = if (isCurrent) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = "Starts ${Formatters.formatDuration(chap.startMs)} • ${Formatters.formatDuration(chap.durationMs)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            if (isCurrent) {
                                Icon(
                                    imageVector = Icons.Default.Check,
                                    contentDescription = "Playing",
                                    tint = MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                        HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
                    }
                }
            }
        }
    }

    // --- Playback Speed Bottom Sheet ---
    if (showSpeedSheet) {
        ModalBottomSheet(onDismissRequest = { showSpeedSheet = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 12.dp)
                    .padding(bottom = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = String.format(Locale.US, "Playback Speed: %.2f×", playbackState.playbackSpeed),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold
                )
                Spacer(modifier = Modifier.height(14.dp))
                Slider(
                    value = playbackState.playbackSpeed,
                    onValueChange = { raw ->
                        val snapped = (raw * 20f).roundToInt() / 20f
                        onSetPlaybackSpeed(snapped)
                    },
                    valueRange = 0.5f..3.0f
                )
                Spacer(modifier = Modifier.height(12.dp))
                val presets = listOf(0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)
                ) {
                    presets.forEach { preset ->
                        FilterChip(
                            selected = kotlin.math.abs(playbackState.playbackSpeed - preset) < 0.03f,
                            onClick = { onSetPlaybackSpeed(preset) },
                            label = { Text("${preset}×", maxLines = 1, softWrap = false) }
                        )
                    }
                }
            }
        }
    }

    // --- Sleep Timer Bottom Sheet ---
    if (showSleepSheet) {
        ModalBottomSheet(onDismissRequest = { showSleepSheet = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 12.dp)
                    .padding(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "Sleep Timer",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = "Audio gently fades out over the final 5 seconds before pausing.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(4.dp))
                val options = listOf(15, 30, 45, 60, 90)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    options.forEach { mins ->
                        FilledTonalButton(
                            onClick = {
                                onStartSleepMinutes(mins)
                                showSleepSheet = false
                            },
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 8.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("${mins}m", maxLines = 1, softWrap = false)
                        }
                    }
                }
                OutlinedButton(
                    onClick = {
                        onStartSleepEndOfChapter()
                        showSleepSheet = false
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("End of Current Chapter")
                }
                if (playbackState.sleepTimerRemainingMs != null || playbackState.sleepEndOfChapter) {
                    TextButton(
                        onClick = {
                            onCancelSleepTimer()
                            showSleepSheet = false
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Turn Off Sleep Timer", color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
    }

    // --- Book Synopsis Dialog ---
    if (showSynopsisDialog && activeBook != null) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { showSynopsisDialog = false },
            title = { Text(activeBook.title) },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    Text(
                        text = activeBook.description,
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showSynopsisDialog = false }) {
                    Text("Close")
                }
            }
        )
    }
}

@Composable
private fun PlayerCoverArtCard(
    activeBook: AudiobookEntry,
    coverFile: File?,
    sleepTimerRemainingMs: Long?,
    sleepEndOfChapter: Boolean,
    onClickSynopsis: () -> Unit,
    modifier: Modifier = Modifier
) {
    val cornerRadius = 22.dp
    Box(
        contentAlignment = Alignment.TopEnd,
        modifier = modifier
            .shadow(16.dp, RoundedCornerShape(cornerRadius))
            .clickable(enabled = activeBook.description.isNotBlank()) {
                onClickSynopsis()
            }
    ) {
        BookCoverArtwork(
            book = activeBook,
            coverFile = coverFile,
            cornerRadius = cornerRadius,
            modifier = Modifier.fillMaxSize()
        )

        if (sleepTimerRemainingMs != null || sleepEndOfChapter) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.inverseSurface.copy(alpha = 0.86f),
                modifier = Modifier.padding(12.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Bedtime,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.inverseOnSurface,
                        modifier = Modifier.size(14.dp)
                    )
                    val label = if (sleepEndOfChapter) {
                        "End of Ch."
                    } else {
                        Formatters.formatDuration(sleepTimerRemainingMs ?: 0L)
                    }
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.inverseOnSurface,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }
    }
}

@Composable
private fun PlayerTitleAndChapterHeader(
    activeBook: AudiobookEntry,
    currentChap: ChapterInfo?,
    totalChaps: Int,
    compact: Boolean,
    onOpenChapters: () -> Unit
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.fillMaxWidth()
    ) {
        Text(
            text = activeBook.title,
            style = if (compact) MaterialTheme.typography.titleLarge else MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
            maxLines = if (compact) 1 else 2,
            overflow = TextOverflow.Ellipsis
        )
        Spacer(modifier = Modifier.height(if (compact) 2.dp else 4.dp))
        val byline = if (activeBook.narrator.isNotBlank() && activeBook.narrator != activeBook.author) {
            "${activeBook.author} • Narrated by ${activeBook.narrator}"
        } else {
            activeBook.author
        }
        Text(
            text = byline,
            style = if (compact) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )

        if (currentChap != null) {
            Spacer(modifier = Modifier.height(if (compact) 6.dp else 10.dp))
            Surface(
                shape = RoundedCornerShape(50),
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f),
                modifier = Modifier.clickable(enabled = totalChaps > 0) {
                    onOpenChapters()
                }
            ) {
                Row(
                    modifier = Modifier.padding(
                        horizontal = if (compact) 12.dp else 14.dp,
                        vertical = if (compact) 4.dp else 6.dp
                    ),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val chapPrefix = if (totalChaps > 1) {
                        "Ch. ${currentChap.index + 1}/$totalChaps • "
                    } else {
                        ""
                    }
                    Text(
                        text = "$chapPrefix${currentChap.title}",
                        style = if (compact) MaterialTheme.typography.labelMedium else MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (totalChaps > 1) {
                        Icon(
                            imageVector = Icons.Default.ArrowDropDown,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PlayerScrubberSection(
    chapElapsedMs: Long,
    chapDurationMs: Long,
    chapStartMs: Long,
    chapRemainingMs: Long,
    bookPercent: Long,
    bookRemainingMs: Long,
    totalChaps: Int,
    compact: Boolean,
    onSeekTo: (Long) -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        ElasticScrubber(
            positionMs = chapElapsedMs,
            durationMs = chapDurationMs,
            baseOffsetMs = chapStartMs,
            compact = compact,
            onScrubCommit = onSeekTo
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = Formatters.formatDuration(chapElapsedMs),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                softWrap = false
            )

            Text(
                text = if (totalChaps > 1) {
                    "$bookPercent% • ${Formatters.formatHumanDurationShort(bookRemainingMs)} left"
                } else {
                    "Pull finger away for fine scrub"
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f),
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 6.dp)
            )

            Text(
                text = "-${Formatters.formatDuration(chapRemainingMs)}",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                softWrap = false
            )
        }
    }
}

@Composable
private fun PlayerTransportControlsRow(
    isPlaying: Boolean,
    isBuffering: Boolean,
    skipBackSec: Int,
    skipForwardSec: Int,
    compact: Boolean,
    onPreviousChapter: () -> Unit,
    onSkipBack: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onSkipForward: () -> Unit,
    onNextChapter: () -> Unit
) {
    val outerBtnSize = if (compact) 42.dp else 48.dp
    val outerIconSize = if (compact) 26.dp else 30.dp
    val skipBtnSize = if (compact) 46.dp else 54.dp
    val skipIconSize = if (compact) 24.dp else 28.dp
    val playBtnSize = if (compact) 60.dp else 74.dp
    val playIconSize = if (compact) 32.dp else 38.dp

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(
            onClick = onPreviousChapter,
            modifier = Modifier.size(outerBtnSize)
        ) {
            Icon(
                imageVector = Icons.Default.SkipPrevious,
                contentDescription = "Previous Chapter",
                modifier = Modifier.size(outerIconSize)
            )
        }

        FilledIconButton(
            onClick = onSkipBack,
            colors = IconButtonDefaults.filledIconButtonColors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant,
                contentColor = MaterialTheme.colorScheme.onSurface
            ),
            modifier = Modifier.size(skipBtnSize)
        ) {
            Icon(
                imageVector = Icons.Default.Replay30,
                contentDescription = "Jump $skipBackSec seconds back",
                modifier = Modifier.size(skipIconSize)
            )
        }

        FilledIconButton(
            onClick = onTogglePlayPause,
            shape = CircleShape,
            colors = IconButtonDefaults.filledIconButtonColors(
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary
            ),
            modifier = Modifier.size(playBtnSize)
        ) {
            if (isBuffering) {
                CircularProgressIndicator(
                    color = MaterialTheme.colorScheme.onPrimary,
                    strokeWidth = 3.dp,
                    modifier = Modifier.size(26.dp)
                )
            } else {
                Icon(
                    imageVector = if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                    contentDescription = if (isPlaying) "Pause" else "Play",
                    modifier = Modifier.size(playIconSize)
                )
            }
        }

        FilledIconButton(
            onClick = onSkipForward,
            colors = IconButtonDefaults.filledIconButtonColors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant,
                contentColor = MaterialTheme.colorScheme.onSurface
            ),
            modifier = Modifier.size(skipBtnSize)
        ) {
            Icon(
                imageVector = Icons.Default.Forward30,
                contentDescription = "Jump $skipForwardSec seconds forward",
                modifier = Modifier.size(skipIconSize)
            )
        }

        IconButton(
            onClick = onNextChapter,
            modifier = Modifier.size(outerBtnSize)
        ) {
            Icon(
                imageVector = Icons.Default.SkipNext,
                contentDescription = "Next Chapter",
                modifier = Modifier.size(outerIconSize)
            )
        }
    }
}

@Composable
private fun PlayerUtilityChipsRow(
    playbackSpeed: Float,
    chaptersCount: Int,
    sleepTimerRemainingMs: Long?,
    sleepEndOfChapter: Boolean,
    compact: Boolean,
    onOpenSpeed: () -> Unit,
    onOpenChapters: () -> Unit,
    onOpenSleep: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(bottom = if (compact) 0.dp else 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)
    ) {
        AssistChip(
            onClick = onOpenSpeed,
            leadingIcon = {
                Icon(Icons.Default.Speed, contentDescription = null, modifier = Modifier.size(18.dp))
            },
            label = {
                val sp = if ((playbackSpeed * 100f).roundToInt() % 10 == 0) {
                    String.format(Locale.US, "%.1f×", playbackSpeed)
                } else {
                    String.format(Locale.US, "%.2f×", playbackSpeed)
                }
                Text(sp, maxLines = 1, softWrap = false)
            }
        )

        AssistChip(
            onClick = onOpenChapters,
            leadingIcon = {
                Icon(
                    Icons.AutoMirrored.Filled.FormatListBulleted,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
            },
            label = {
                Text("Chapters ($chaptersCount)", maxLines = 1, softWrap = false)
            }
        )

        val hasSleep = sleepTimerRemainingMs != null || sleepEndOfChapter
        AssistChip(
            onClick = onOpenSleep,
            leadingIcon = {
                Icon(
                    Icons.Default.Bedtime,
                    contentDescription = null,
                    tint = if (hasSleep) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp)
                )
            },
            label = {
                val sleepText = when {
                    sleepEndOfChapter -> "End of Ch."
                    sleepTimerRemainingMs != null -> Formatters.formatDuration(sleepTimerRemainingMs)
                    else -> "Sleep"
                }
                Text(sleepText, maxLines = 1, softWrap = false)
            }
        )
    }
}

@Composable
private fun EmptyPlayerWelcomeState(
    sourceMode: LibrarySourceMode,
    allBooksCount: Int,
    syncStatus: SyncStatus,
    onOpenDrivePicker: () -> Unit,
    onOpenManageLibrary: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Card(
            shape = RoundedCornerShape(24.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
            ),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Icon(
                    imageVector = if (sourceMode == LibrarySourceMode.UNCONFIGURED) {
                        Icons.Default.Cloud
                    } else {
                        Icons.Default.LibraryMusic
                    },
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(54.dp)
                )
                Spacer(modifier = Modifier.height(14.dp))

                if (syncStatus.isSyncing) {
                    CircularProgressIndicator(modifier = Modifier.size(34.dp))
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = syncStatus.message.ifBlank { "Syncing audiobook library..." },
                        style = MaterialTheme.typography.bodyMedium,
                        textAlign = TextAlign.Center
                    )
                } else if (sourceMode == LibrarySourceMode.UNCONFIGURED) {
                    Text(
                        text = "Welcome to Audiobook Drive",
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "Add a Google Drive audiobook folder (from My Drive or Shared with me) to browse your catalog and sync listening progress privately across devices.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                    Spacer(modifier = Modifier.height(20.dp))
                    Button(
                        onClick = onOpenDrivePicker,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Default.Cloud, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Add Google Drive Library")
                    }
                } else {
                    Text(
                        text = "No Local Books Downloaded Yet",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = if (allBooksCount > 0) {
                            "Your library has $allBooksCount M4B book${if (allBooksCount == 1) "" else "s"} synced. Toggle any book to Local in Manage Library to start listening."
                        } else {
                            "No .m4b files found in the selected folder yet. Open Manage Library to refresh or pick another folder."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                    Spacer(modifier = Modifier.height(18.dp))
                    Button(
                        onClick = onOpenManageLibrary,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Open Manage Library")
                    }
                }
            }
        }
    }
}
