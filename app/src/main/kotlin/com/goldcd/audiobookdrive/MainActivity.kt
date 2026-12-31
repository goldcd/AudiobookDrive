package com.goldcd.audiobookdrive

import android.graphics.Color as AndroidColor
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Badge
import androidx.compose.material3.DrawerDefaults
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.NavigationDrawerItemDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.goldcd.audiobookdrive.model.ThemePreference
import com.goldcd.audiobookdrive.ui.AppDestination
import com.goldcd.audiobookdrive.ui.AppViewModel
import com.goldcd.audiobookdrive.ui.drive.DriveFolderPickerDialog
import com.goldcd.audiobookdrive.ui.library.ManageLibraryScreen
import com.goldcd.audiobookdrive.ui.player.PlayerScreen
import com.goldcd.audiobookdrive.ui.settings.SettingsScreen
import com.goldcd.audiobookdrive.ui.theme.AudiobookDriveTheme
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            AudiobookDriveRoot()
        }
    }
}

@Composable
fun AudiobookDriveRoot(viewModel: AppViewModel = viewModel()) {
    val syncedState by viewModel.syncedState.collectAsStateWithLifecycle()
    val playerState by viewModel.playerUiState.collectAsStateWithLifecycle()
    val allBooks by viewModel.allBooks.collectAsStateWithLifecycle()
    val downloadedBooks by viewModel.downloadedBooks.collectAsStateWithLifecycle()
    val unlinkedLocalCount by viewModel.unlinkedLocalBooksCount.collectAsStateWithLifecycle()
    val generatedMetadataCount by viewModel.generatedMetadataCount.collectAsStateWithLifecycle()
    val editedMetadataCount by viewModel.editedMetadataCount.collectAsStateWithLifecycle()
    val localStorageBytes by viewModel.localStorageBytes.collectAsStateWithLifecycle()
    val filteredBooks by viewModel.filteredAndSortedBooks.collectAsStateWithLifecycle()
    val filterState by viewModel.filterState.collectAsStateWithLifecycle()
    val syncStatus by viewModel.syncStatus.collectAsStateWithLifecycle()
    val downloadProgress by viewModel.downloadProgress.collectAsStateWithLifecycle()
    val destination by viewModel.currentDestination.collectAsStateWithLifecycle()
    val driveBrowser by viewModel.driveBrowser.collectAsStateWithLifecycle()

    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
    val scope = rememberCoroutineScope()

    LifecycleEventEffect(Lifecycle.Event.ON_START) {
        viewModel.onAppForegrounded()
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        viewModel.onAppBackgrounded()
    }

    val drawerSubtitle = when (val count = syncedState.settings.libraries.size) {
        0 -> "M4B Audiobook Player"
        1 -> syncedState.settings.libraries.first().displayName
        else -> "$count libraries connected"
    }

    BackHandler(enabled = drawerState.isOpen || destination != AppDestination.PLAYER) {
        if (drawerState.isOpen) {
            scope.launch { drawerState.close() }
        } else {
            viewModel.navigateTo(AppDestination.PLAYER)
        }
    }

    val context = LocalContext.current
    val systemDark = isSystemInDarkTheme()
    val useDarkBars = when (syncedState.settings.theme) {
        ThemePreference.SYSTEM -> systemDark
        ThemePreference.LIGHT -> false
        ThemePreference.DARK -> true
    }
    DisposableEffect(context, useDarkBars) {
        val activity = context as? ComponentActivity
        if (activity != null) {
            val barStyle = if (useDarkBars) {
                SystemBarStyle.dark(AndroidColor.TRANSPARENT)
            } else {
                SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT)
            }
            activity.enableEdgeToEdge(
                statusBarStyle = barStyle,
                navigationBarStyle = barStyle
            )
        }
        onDispose {}
    }

    AudiobookDriveTheme(themePreference = syncedState.settings.theme) {
        ModalNavigationDrawer(
            drawerState = drawerState,
            drawerContent = {
                ModalDrawerSheet(
                    windowInsets = DrawerDefaults.windowInsets.union(
                        WindowInsets.displayCutout.only(
                            WindowInsetsSides.Horizontal + WindowInsetsSides.Vertical
                        )
                    ),
                    modifier = Modifier
                        .fillMaxWidth(0.82f)
                        .widthIn(max = 300.dp)
                ) {
                    Column(modifier = Modifier.padding(horizontal = 20.dp, vertical = 20.dp)) {
                        Text(
                            text = "Audiobook Drive",
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = drawerSubtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    HorizontalDivider()
                    Spacer(modifier = Modifier.height(12.dp))

                    NavigationDrawerItem(
                        icon = { Icon(Icons.Default.Headphones, contentDescription = null) },
                        label = { Text("Player") },
                        selected = destination == AppDestination.PLAYER,
                        onClick = {
                            viewModel.navigateTo(AppDestination.PLAYER)
                            scope.launch { drawerState.close() }
                        },
                        modifier = Modifier.padding(NavigationDrawerItemDefaults.ItemPadding)
                    )

                    NavigationDrawerItem(
                        icon = { Icon(Icons.Default.LibraryMusic, contentDescription = null) },
                        label = { Text("Manage Library") },
                        badge = {
                            if (allBooks.isNotEmpty()) {
                                Badge(
                                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                                ) {
                                    Text("${downloadedBooks.size}/${allBooks.size}")
                                }
                            }
                        },
                        selected = destination == AppDestination.LIBRARY,
                        onClick = {
                            viewModel.navigateTo(AppDestination.LIBRARY)
                            scope.launch { drawerState.close() }
                        },
                        modifier = Modifier.padding(NavigationDrawerItemDefaults.ItemPadding)
                    )

                    NavigationDrawerItem(
                        icon = { Icon(Icons.Default.Settings, contentDescription = null) },
                        label = { Text("Settings") },
                        selected = destination == AppDestination.SETTINGS,
                        onClick = {
                            viewModel.navigateTo(AppDestination.SETTINGS)
                            scope.launch { drawerState.close() }
                        },
                        modifier = Modifier.padding(NavigationDrawerItemDefaults.ItemPadding)
                    )
                }
            }
        ) {
            when (destination) {
                AppDestination.PLAYER -> {
                    PlayerScreen(
                        playbackState = playerState,
                        downloadedBooks = downloadedBooks,
                        allBooksCount = allBooks.size,
                        bookStates = syncedState.bookStates,
                        settings = syncedState.settings,
                        syncStatus = syncStatus,
                        resolveCoverFile = viewModel::getCoverFile,
                        onOpenDrawer = { scope.launch { drawerState.open() } },
                        onSelectDownloadedBook = { book ->
                            viewModel.selectBookForPlayback(
                                book,
                                autoPlay = playerState.isPlaying,
                                switchToPlayer = false
                            )
                        },
                        onTogglePlayPause = viewModel::togglePlayPause,
                        onSeekTo = viewModel::seekTo,
                        onSkipBack = viewModel::skipBack,
                        onSkipForward = viewModel::skipForward,
                        onPreviousChapter = viewModel::previousChapter,
                        onNextChapter = viewModel::nextChapter,
                        onJumpToChapter = viewModel::jumpToChapter,
                        onSetPlaybackSpeed = viewModel::setPlaybackSpeed,
                        onStartSleepMinutes = viewModel::startSleepTimerMinutes,
                        onStartSleepEndOfChapter = viewModel::startSleepEndOfChapter,
                        onCancelSleepTimer = viewModel::cancelSleepTimer,
                        onToggleRemainingTimeMode = {
                            viewModel.updateAppSettings {
                                it.copy(showChapterRemainingTime = !it.showChapterRemainingTime)
                            }
                        },
                        onOpenManageLibrary = { viewModel.navigateTo(AppDestination.LIBRARY) },
                        onOpenDrivePicker = { viewModel.openDriveFolderPicker() }
                    )
                }

                AppDestination.LIBRARY -> {
                    ManageLibraryScreen(
                        books = filteredBooks,
                        totalBooksCount = allBooks.size,
                        downloadedCount = downloadedBooks.size,
                        unlinkedLocalCount = unlinkedLocalCount,
                        generatedMetadataCount = generatedMetadataCount,
                        editedMetadataCount = editedMetadataCount,
                        localStorageBytes = localStorageBytes,
                        filterState = filterState,
                        bookStates = syncedState.bookStates,
                        downloadProgress = downloadProgress,
                        settings = syncedState.settings,
                        syncStatus = syncStatus,
                        activeBookId = playerState.activeBook?.id,
                        resolveCoverFile = viewModel::getCoverFile,
                        onOpenDrawer = { scope.launch { drawerState.open() } },
                        onSearchQueryChange = viewModel::setSearchQuery,
                        onSelectLibraryFilter = viewModel::setLibraryFilter,
                        onSelectMetadataFilter = viewModel::setMetadataFilter,
                        onSelectSortOption = viewModel::setSortOption,
                        onToggleSortDirection = viewModel::toggleSortDirection,
                        onToggleLocalStorage = viewModel::toggleLocalStorage,
                        onSaveBookOverride = viewModel::saveBookMetadataOverride,
                        onResetBookOverride = viewModel::clearBookMetadataOverride,
                        onPlayLocalBook = { book ->
                            viewModel.selectBookForPlayback(book, autoPlay = true, switchToPlayer = true)
                        },
                        onRefreshLibrary = viewModel::refreshLibrary,
                        onOpenDrivePicker = { viewModel.openDriveFolderPicker() }
                    )
                }

                AppDestination.SETTINGS -> {
                    SettingsScreen(
                        settings = syncedState.settings,
                        onOpenDrawer = { scope.launch { drawerState.open() } },
                        onSelectTheme = viewModel::setThemePreference,
                        onUpdateSettings = viewModel::updateAppSettings,
                        onOpenDrivePicker = viewModel::openDriveFolderPicker,
                        onEditLibrary = viewModel::updateLibraryMount,
                        onRemoveLibrary = viewModel::removeLibraryMount
                    )
                }
            }

            DriveFolderPickerDialog(
                state = driveBrowser,
                onDismiss = viewModel::closeDriveFolderPicker,
                onRetryAuth = viewModel::startGoogleDriveAuth,
                onConsumePendingIntent = viewModel::consumePendingAuthIntent,
                onAuthResolutionResult = viewModel::onGoogleAuthResolutionResult,
                onSelectTab = viewModel::selectDrivePickerTab,
                onOpenFolder = viewModel::openDriveSubfolder,
                onSelectCurrentFolder = viewModel::confirmCurrentDriveFolder,
                onLinkInputChange = viewModel::setDriveLinkInput,
                onConfirmPastedLink = viewModel::resolveAndAddPastedDriveLink
            )
        }
    }
}
