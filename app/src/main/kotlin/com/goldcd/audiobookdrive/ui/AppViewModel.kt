package com.goldcd.audiobookdrive.ui

import android.app.Application
import android.app.PendingIntent
import android.content.Intent
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.goldcd.audiobookdrive.AudiobookDriveApp
import com.goldcd.audiobookdrive.data.LibraryRepository
import com.goldcd.audiobookdrive.drive.DriveAuthOutcome
import com.goldcd.audiobookdrive.model.AppSettings
import com.goldcd.audiobookdrive.model.AudiobookEntry
import com.goldcd.audiobookdrive.model.ChapterInfo
import com.goldcd.audiobookdrive.model.DriveFolderItem
import com.goldcd.audiobookdrive.model.LibrarySortOption
import com.goldcd.audiobookdrive.model.SyncStatus
import com.goldcd.audiobookdrive.model.SyncedPlayerState
import com.goldcd.audiobookdrive.model.ThemePreference
import com.goldcd.audiobookdrive.playback.PlaybackUiState
import com.goldcd.audiobookdrive.playback.PlayerControllerManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File

enum class AppDestination(val title: String) {
    PLAYER("Player"),
    LIBRARY("Manage Library"),
    SETTINGS("Settings")
}

data class DriveBrowserUiState(
    val isOpen: Boolean = false,
    val isAuthorizing: Boolean = false,
    val isAuthorized: Boolean = false,
    val signedInEmail: String? = null,
    val isLoadingFolders: Boolean = false,
    val breadcrumbs: List<DriveFolderItem> = listOf(DriveFolderItem("root", "My Drive")),
    val folders: List<DriveFolderItem> = emptyList(),
    val errorMessage: String? = null,
    val pendingAuthIntent: PendingIntent? = null
)

data class LibraryFilterState(
    val searchQuery: String = "",
    val sortOption: LibrarySortOption = LibrarySortOption.DATE_ADDED,
    val sortAscending: Boolean = false
)

class AppViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application as AudiobookDriveApp
    val repository: LibraryRepository = app.repository
    val playerManager = PlayerControllerManager(application, repository)

    val playerUiState: StateFlow<PlaybackUiState> = playerManager.uiState
    val syncedState: StateFlow<SyncedPlayerState> = repository.playerState
    val allBooks: StateFlow<List<AudiobookEntry>> = repository.books
    val syncStatus: StateFlow<SyncStatus> = repository.syncStatus
    val downloadProgress: StateFlow<Map<String, Float>> = repository.downloadProgress

    private val _currentDestination = MutableStateFlow(AppDestination.PLAYER)
    val currentDestination: StateFlow<AppDestination> = _currentDestination.asStateFlow()

    private val _filterState = MutableStateFlow(
        LibraryFilterState(
            sortOption = repository.playerState.value.settings.defaultSort,
            sortAscending = repository.playerState.value.settings.sortAscending
        )
    )
    val filterState: StateFlow<LibraryFilterState> = _filterState.asStateFlow()

    private val _driveBrowser = MutableStateFlow(DriveBrowserUiState())
    val driveBrowser: StateFlow<DriveBrowserUiState> = _driveBrowser.asStateFlow()

    val downloadedBooks: StateFlow<List<AudiobookEntry>> = allBooks
        .combine(syncedState) { books, state ->
            books.filter { it.isDownloaded && it.localFilePath != null }
                .sortedWith(
                    compareByDescending<AudiobookEntry> {
                        state.bookStates[it.id]?.lastPlayedEpochMs ?: 0L
                    }.thenBy { it.title.lowercase() }
                )
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val filteredAndSortedBooks: StateFlow<List<AudiobookEntry>> = combine(
        allBooks,
        _filterState,
        downloadProgress
    ) { books, filter, dlProgress ->
        val q = filter.searchQuery.trim().lowercase()
        val matched = if (q.isEmpty()) {
            books
        } else {
            books.filter { b ->
                b.title.lowercase().contains(q) ||
                    b.author.lowercase().contains(q) ||
                    b.narrator.lowercase().contains(q) ||
                    b.relativePath.lowercase().contains(q) ||
                    b.fileName.lowercase().contains(q)
            }
        }

        val comparator: Comparator<AudiobookEntry> = when (filter.sortOption) {
            LibrarySortOption.DATE_ADDED -> compareBy<AudiobookEntry> { it.dateAddedEpochMs }
                .thenBy { it.title.lowercase() }
            LibrarySortOption.NAME -> compareBy<AudiobookEntry> { it.title.lowercase() }
            LibrarySortOption.AUTHOR -> compareBy<AudiobookEntry> { it.author.lowercase() }
                .thenBy { it.title.lowercase() }
            LibrarySortOption.SIZE -> compareBy<AudiobookEntry> { it.sizeBytes }
                .thenBy { it.title.lowercase() }
            LibrarySortOption.DOWNLOADED_STATUS -> compareBy<AudiobookEntry> {
                when {
                    it.isDownloaded -> 2
                    dlProgress.containsKey(it.id) -> 1
                    else -> 0
                }
            }.thenBy { it.title.lowercase() }
        }

        if (filter.sortAscending) matched.sortedWith(comparator) else matched.sortedWith(comparator.reversed())
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    fun navigateTo(destination: AppDestination) {
        _currentDestination.value = destination
    }

    fun getCoverFile(book: AudiobookEntry): File? = repository.getCoverFile(book)

    fun getSigningSha1(): String = app.authManager.getSigningSha1Fingerprint()

    fun getPackageName(): String = app.packageName

    fun getLocalStorageBytes(): Long = repository.getLocalStorageUsedBytes()

    fun exportStateJson(): String = repository.exportPlayerStateJsonString()

    // --- Library Filtering & Sorting ---

    fun setSearchQuery(query: String) {
        _filterState.update { it.copy(searchQuery = query) }
    }

    fun setSortOption(option: LibrarySortOption) {
        val defaultAsc = when (option) {
            LibrarySortOption.NAME, LibrarySortOption.AUTHOR -> true
            LibrarySortOption.DATE_ADDED, LibrarySortOption.SIZE, LibrarySortOption.DOWNLOADED_STATUS -> false
        }
        val nextAsc = if (_filterState.value.sortOption == option) {
            !_filterState.value.sortAscending
        } else {
            defaultAsc
        }
        _filterState.update { it.copy(sortOption = option, sortAscending = nextAsc) }
        viewModelScope.launch {
            repository.updateSettings { it.copy(defaultSort = option, sortAscending = nextAsc) }
        }
    }

    fun toggleSortDirection() {
        val nextAsc = !_filterState.value.sortAscending
        _filterState.update { it.copy(sortAscending = nextAsc) }
        viewModelScope.launch {
            repository.updateSettings { it.copy(sortAscending = nextAsc) }
        }
    }

    // --- Library Actions ---

    fun activateSampleLibrary() {
        _driveBrowser.update { it.copy(isOpen = false) }
        viewModelScope.launch {
            repository.activateDemoLibrary()
        }
    }

    fun refreshLibrary() {
        viewModelScope.launch {
            repository.syncLibraryWithRemote(pushOnly = false)
        }
    }

    fun backupProgressJsonNow() {
        viewModelScope.launch {
            repository.syncLibraryWithRemote(pushOnly = true)
        }
    }

    fun toggleLocalStorage(book: AudiobookEntry, storeLocally: Boolean) {
        repository.setBookLocalStorage(book, storeLocally)
    }

    fun selectBookForPlayback(book: AudiobookEntry, autoPlay: Boolean, switchToPlayer: Boolean = true) {
        if (!book.isDownloaded) return
        playerManager.loadBook(book, autoPlay = autoPlay)
        if (switchToPlayer) {
            _currentDestination.value = AppDestination.PLAYER
        }
    }

    // --- Playback Controls ---

    fun togglePlayPause() = playerManager.togglePlayPause()
    fun seekTo(posMs: Long) = playerManager.seekTo(posMs)
    fun skipBack() = playerManager.skipRelative(-syncedState.value.settings.skipBackSec * 1000L)
    fun skipForward() = playerManager.skipRelative(syncedState.value.settings.skipForwardSec * 1000L)
    fun previousChapter() = playerManager.previousChapter()
    fun nextChapter() = playerManager.nextChapter()
    fun jumpToChapter(chapter: ChapterInfo) = playerManager.jumpToChapter(chapter)
    fun setPlaybackSpeed(speed: Float) = playerManager.setPlaybackSpeed(speed)
    fun startSleepTimerMinutes(minutes: Int) = playerManager.startSleepTimerMinutes(minutes)
    fun startSleepEndOfChapter() = playerManager.startSleepEndOfChapter()
    fun cancelSleepTimer() = playerManager.cancelSleepTimer()

    // --- Settings Updates ---

    fun setThemePreference(theme: ThemePreference) {
        viewModelScope.launch {
            repository.updateSettings { it.copy(theme = theme) }
        }
    }

    fun updateAppSettings(transform: (AppSettings) -> AppSettings) {
        viewModelScope.launch {
            repository.updateSettings(transform)
        }
    }

    // --- Google Drive OAuth & Folder Picker Flow ---

    fun openDriveFolderPicker() {
        _driveBrowser.update {
            it.copy(
                isOpen = true,
                errorMessage = null,
                breadcrumbs = listOf(DriveFolderItem("root", "My Drive"))
            )
        }
        startGoogleDriveAuth()
    }

    fun closeDriveFolderPicker() {
        _driveBrowser.update { it.copy(isOpen = false, pendingAuthIntent = null, errorMessage = null) }
    }

    fun startGoogleDriveAuth() {
        viewModelScope.launch {
            _driveBrowser.update { it.copy(isAuthorizing = true, errorMessage = null, pendingAuthIntent = null) }
            when (val outcome = app.authManager.authorizeInteractiveOrSilent()) {
                is DriveAuthOutcome.Authorized -> {
                    val email = outcome.email ?: runCatching { app.driveClient.fetchSignedInEmail() }.getOrNull()
                    _driveBrowser.update {
                        it.copy(isAuthorizing = false, isAuthorized = true, signedInEmail = email)
                    }
                    loadDriveSubfolders("root")
                }
                is DriveAuthOutcome.NeedsResolution -> {
                    _driveBrowser.update {
                        it.copy(isAuthorizing = false, pendingAuthIntent = outcome.pendingIntent)
                    }
                }
                is DriveAuthOutcome.Failed -> {
                    _driveBrowser.update {
                        it.copy(isAuthorizing = false, isAuthorized = false, errorMessage = outcome.message)
                    }
                }
            }
        }
    }

    fun consumePendingAuthIntent() {
        _driveBrowser.update { it.copy(pendingAuthIntent = null) }
    }

    fun onGoogleAuthResolutionResult(resultData: Intent?) {
        viewModelScope.launch {
            when (val outcome = app.authManager.handleResolutionIntent(resultData)) {
                is DriveAuthOutcome.Authorized -> {
                    val email = outcome.email ?: runCatching { app.driveClient.fetchSignedInEmail() }.getOrNull()
                    _driveBrowser.update {
                        it.copy(isAuthorizing = false, isAuthorized = true, signedInEmail = email, errorMessage = null)
                    }
                    loadDriveSubfolders(_driveBrowser.value.breadcrumbs.lastOrNull()?.id ?: "root")
                }
                is DriveAuthOutcome.NeedsResolution -> {
                    _driveBrowser.update { it.copy(pendingAuthIntent = outcome.pendingIntent) }
                }
                is DriveAuthOutcome.Failed -> {
                    _driveBrowser.update { it.copy(isAuthorizing = false, errorMessage = outcome.message) }
                }
            }
        }
    }

    fun openDriveSubfolder(folder: DriveFolderItem) {
        _driveBrowser.update { state ->
            val existingIdx = state.breadcrumbs.indexOfFirst { it.id == folder.id }
            val nextCrumbs = if (existingIdx >= 0) {
                state.breadcrumbs.subList(0, existingIdx + 1)
            } else {
                state.breadcrumbs + folder
            }
            state.copy(breadcrumbs = nextCrumbs, errorMessage = null)
        }
        loadDriveSubfolders(folder.id)
    }

    private fun loadDriveSubfolders(parentId: String) {
        viewModelScope.launch {
            _driveBrowser.update { it.copy(isLoadingFolders = true, errorMessage = null) }
            runCatching {
                app.driveClient.listFolders(parentId)
            }.onSuccess { list ->
                _driveBrowser.update { it.copy(isLoadingFolders = false, folders = list) }
            }.onFailure { err ->
                _driveBrowser.update {
                    it.copy(
                        isLoadingFolders = false,
                        errorMessage = err.localizedMessage ?: "Failed to load Google Drive folders."
                    )
                }
            }
        }
    }

    fun createNewDriveFolder(name: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return
        val parentId = _driveBrowser.value.breadcrumbs.lastOrNull()?.id ?: "root"
        viewModelScope.launch {
            _driveBrowser.update { it.copy(isLoadingFolders = true, errorMessage = null) }
            runCatching {
                app.driveClient.createFolder(trimmed, parentId)
            }.onSuccess { created ->
                openDriveSubfolder(created)
            }.onFailure { err ->
                _driveBrowser.update {
                    it.copy(
                        isLoadingFolders = false,
                        errorMessage = err.localizedMessage ?: "Could not create folder."
                    )
                }
            }
        }
    }

    fun confirmCurrentDriveFolder() {
        val currentFolder = _driveBrowser.value.breadcrumbs.lastOrNull() ?: return
        val email = _driveBrowser.value.signedInEmail
        _driveBrowser.update { it.copy(isOpen = false) }
        _currentDestination.value = AppDestination.LIBRARY
        viewModelScope.launch {
            repository.selectGoogleDriveFolder(currentFolder.id, currentFolder.name, email)
        }
    }

    override fun onCleared() {
        playerManager.release()
        super.onCleared()
    }
}
