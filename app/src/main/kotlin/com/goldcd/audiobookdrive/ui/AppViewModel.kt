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
import com.goldcd.audiobookdrive.model.ChapterSegmentationMode
import com.goldcd.audiobookdrive.model.DriveFolderItem
import com.goldcd.audiobookdrive.model.LibrarySortOption
import com.goldcd.audiobookdrive.model.MetadataSourceStatus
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
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File

enum class AppDestination(val title: String) {
    PLAYER("Player"),
    LIBRARY("Manage Library"),
    SETTINGS("Settings")
}

enum class DrivePickerTab(val label: String) {
    MY_DRIVE("My Drive"),
    SHARED_WITH_ME("Shared with me"),
    PASTE_LINK("Paste Link")
}

data class DriveBrowserUiState(
    val isOpen: Boolean = false,
    val activeTab: DrivePickerTab = DrivePickerTab.MY_DRIVE,
    val isAuthorizing: Boolean = false,
    val isAuthorized: Boolean = false,
    val signedInEmail: String? = null,
    val isLoadingFolders: Boolean = false,
    val breadcrumbs: List<DriveFolderItem> = listOf(DriveFolderItem(ROOT_MY_DRIVE_ID, "My Drive")),
    val folders: List<DriveFolderItem> = emptyList(),
    val linkInput: String = "",
    val isResolvingLink: Boolean = false,
    val errorMessage: String? = null,
    val pendingAuthIntent: PendingIntent? = null
) {
    companion object {
        const val ROOT_MY_DRIVE_ID = "root"
        const val VIRTUAL_SHARED_ROOT_ID = "__shared_with_me_root__"
    }

    val canConfirmCurrentFolder: Boolean
        get() = activeTab != DrivePickerTab.PASTE_LINK &&
            breadcrumbs.lastOrNull()?.id != VIRTUAL_SHARED_ROOT_ID
}

data class LibraryFilterState(
    val searchQuery: String = "",
    val sortOption: LibrarySortOption = LibrarySortOption.DATE_ADDED,
    val sortAscending: Boolean = false,
    val selectedLibraryId: String = FILTER_ALL_LIBRARIES,
    val selectedMetadataFilter: MetadataSourceStatus? = null
) {
    companion object {
        const val FILTER_ALL_LIBRARIES = "__all_libraries__"
        const val FILTER_LOCAL_ONLY = "__local_only__"
    }
}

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
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val unlinkedLocalBooksCount: StateFlow<Int> = combine(allBooks, syncedState) { books, state ->
        val mountedIds = state.settings.libraries.map { it.id }.toSet()
        books.count { b -> b.isDownloaded && (b.libraryId == null || b.libraryId !in mountedIds) }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, 0)

    val generatedMetadataCount: StateFlow<Int> = allBooks
        .map { books -> books.count { it.metadataStatus == MetadataSourceStatus.GENERATED } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, 0)

    val editedMetadataCount: StateFlow<Int> = allBooks
        .map { books -> books.count { it.metadataStatus == MetadataSourceStatus.EDITED } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, 0)

    val localStorageBytes: StateFlow<Long> = combine(allBooks, downloadProgress) { _, _ ->
        repository.getLocalStorageUsedBytes()
    }.stateIn(viewModelScope, SharingStarted.Eagerly, repository.getLocalStorageUsedBytes())

    val filteredAndSortedBooks: StateFlow<List<AudiobookEntry>> = combine(
        allBooks,
        _filterState,
        downloadProgress,
        syncedState
    ) { books, filter, dlProgress, state ->
        val mountedIds = state.settings.libraries.map { it.id }.toSet()

        // Filter by selected library chip (All, specific LibraryMount, or unlinked Local-only)
        val effectiveFilterId = when (filter.selectedLibraryId) {
            LibraryFilterState.FILTER_ALL_LIBRARIES -> LibraryFilterState.FILTER_ALL_LIBRARIES
            LibraryFilterState.FILTER_LOCAL_ONLY -> {
                val hasAnyUnlinked = books.any { it.isDownloaded && (it.libraryId == null || it.libraryId !in mountedIds) }
                if (hasAnyUnlinked) LibraryFilterState.FILTER_LOCAL_ONLY else LibraryFilterState.FILTER_ALL_LIBRARIES
            }
            else -> if (filter.selectedLibraryId in mountedIds) {
                filter.selectedLibraryId
            } else {
                LibraryFilterState.FILTER_ALL_LIBRARIES
            }
        }

        val byLibrary = when (effectiveFilterId) {
            LibraryFilterState.FILTER_ALL_LIBRARIES -> books
            LibraryFilterState.FILTER_LOCAL_ONLY ->
                books.filter { it.isDownloaded && (it.libraryId == null || it.libraryId !in mountedIds) }
            else -> books.filter { it.libraryId == effectiveFilterId }
        }

        val byMetadata = if (filter.selectedMetadataFilter == null) {
            byLibrary
        } else {
            byLibrary.filter { it.metadataStatus == filter.selectedMetadataFilter }
        }

        val q = filter.searchQuery.trim().lowercase()
        val matched = if (q.isEmpty()) {
            byMetadata
        } else {
            byMetadata.filter { b ->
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
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    fun navigateTo(destination: AppDestination) {
        _currentDestination.value = destination
    }

    fun onAppForegrounded() {
        playerManager.setUiVisible(true)
        repository.onAppForegrounded()
    }

    fun onAppBackgrounded() {
        playerManager.setUiVisible(false)
    }

    fun getCoverFile(book: AudiobookEntry): File? = repository.getCoverFile(book)

    fun isBookUnlinked(book: AudiobookEntry): Boolean = repository.isBookUnlinked(book)

    // --- Library Filtering & Sorting ---

    fun setSearchQuery(query: String) {
        _filterState.update { it.copy(searchQuery = query) }
    }

    fun setLibraryFilter(libraryId: String) {
        _filterState.update { cur ->
            if (libraryId == LibraryFilterState.FILTER_ALL_LIBRARIES) {
                cur.copy(selectedLibraryId = libraryId, selectedMetadataFilter = null)
            } else {
                cur.copy(selectedLibraryId = libraryId)
            }
        }
    }

    fun setMetadataFilter(status: MetadataSourceStatus?) {
        _filterState.update { cur ->
            val next = if (cur.selectedMetadataFilter == status) null else status
            cur.copy(selectedMetadataFilter = next)
        }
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

    fun refreshLibrary() {
        viewModelScope.launch {
            repository.syncLibraryWithRemote(pushOnly = false)
        }
    }

    fun updateLibraryMount(libraryId: String, displayName: String, colorArgb: Long) {
        viewModelScope.launch {
            repository.updateLibraryMount(libraryId, displayName, colorArgb)
        }
    }

    fun saveBookMetadataOverride(
        bookId: String,
        title: String,
        author: String,
        narrator: String,
        chapterMode: ChapterSegmentationMode
    ) {
        viewModelScope.launch {
            repository.saveBookMetadataOverride(bookId, title, author, narrator, chapterMode)
        }
    }

    fun clearBookMetadataOverride(bookId: String) {
        viewModelScope.launch {
            repository.clearBookMetadataOverride(bookId)
        }
    }

    fun removeLibraryMount(libraryId: String) {
        if (_filterState.value.selectedLibraryId == libraryId) {
            _filterState.update { it.copy(selectedLibraryId = LibraryFilterState.FILTER_ALL_LIBRARIES) }
        }
        viewModelScope.launch {
            repository.removeLibraryMount(libraryId)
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

    fun openDriveFolderPicker(initialTab: DrivePickerTab = DrivePickerTab.MY_DRIVE) {
        val initialRoot = rootBreadcrumbForTab(initialTab)
        _driveBrowser.update {
            it.copy(
                isOpen = true,
                activeTab = initialTab,
                errorMessage = null,
                linkInput = "",
                isResolvingLink = false,
                breadcrumbs = listOf(initialRoot),
                folders = emptyList()
            )
        }
        startGoogleDriveAuth()
    }

    fun closeDriveFolderPicker() {
        _driveBrowser.update {
            it.copy(
                isOpen = false,
                pendingAuthIntent = null,
                errorMessage = null,
                isResolvingLink = false
            )
        }
    }

    fun selectDrivePickerTab(tab: DrivePickerTab) {
        val rootCrumb = rootBreadcrumbForTab(tab)
        _driveBrowser.update {
            it.copy(
                activeTab = tab,
                breadcrumbs = listOf(rootCrumb),
                folders = emptyList(),
                errorMessage = null
            )
        }
        if (_driveBrowser.value.isAuthorized && tab != DrivePickerTab.PASTE_LINK) {
            loadDriveFoldersForCrumb(rootCrumb.id)
        }
    }

    fun setDriveLinkInput(input: String) {
        _driveBrowser.update { it.copy(linkInput = input, errorMessage = null) }
    }

    private fun rootBreadcrumbForTab(tab: DrivePickerTab): DriveFolderItem {
        return when (tab) {
            DrivePickerTab.SHARED_WITH_ME ->
                DriveFolderItem(DriveBrowserUiState.VIRTUAL_SHARED_ROOT_ID, "Shared with me", isShared = true)
            else ->
                DriveFolderItem(DriveBrowserUiState.ROOT_MY_DRIVE_ID, "My Drive")
        }
    }

    fun startGoogleDriveAuth() {
        viewModelScope.launch {
            _driveBrowser.update { it.copy(isAuthorizing = true, errorMessage = null, pendingAuthIntent = null) }
            when (val outcome = app.authManager.authorizeInteractiveOrSilent()) {
                is DriveAuthOutcome.Authorized -> {
                    onDriveAuthorized(outcome.email)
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
                    onDriveAuthorized(outcome.email)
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

    private suspend fun onDriveAuthorized(initialEmail: String?) {
        val email = initialEmail ?: runCatching { app.driveClient.fetchSignedInEmail() }.getOrNull()
        _driveBrowser.update {
            it.copy(isAuthorizing = false, isAuthorized = true, signedInEmail = email, errorMessage = null)
        }
        // Automatically sync/restore any existing appDataFolder config & libraries on sign-in
        viewModelScope.launch {
            repository.syncAccountAndRestoreFromAppData(email)
        }
        val state = _driveBrowser.value
        if (state.activeTab != DrivePickerTab.PASTE_LINK) {
            loadDriveFoldersForCrumb(
                state.breadcrumbs.lastOrNull()?.id ?: DriveBrowserUiState.ROOT_MY_DRIVE_ID
            )
        }
    }

    fun openDriveSubfolder(folder: DriveFolderItem) {
        _driveBrowser.update { state ->
            val existingIdx = state.breadcrumbs.indexOfFirst { it.id == folder.id }
            val nextCrumbs = if (existingIdx >= 0) {
                state.breadcrumbs.subList(0, existingIdx + 1)
            } else {
                // Inherit top-level sharer/owner metadata when drilling into subfolders of a shared root
                val parentOwnerName = state.breadcrumbs.lastOrNull()?.ownerName
                val parentOwnerEmail = state.breadcrumbs.lastOrNull()?.ownerEmail
                val parentShared = state.breadcrumbs.lastOrNull()?.isShared == true
                val enriched = folder.copy(
                    ownerName = folder.ownerName ?: parentOwnerName,
                    ownerEmail = folder.ownerEmail ?: parentOwnerEmail,
                    isShared = folder.isShared || parentShared
                )
                state.breadcrumbs + enriched
            }
            state.copy(breadcrumbs = nextCrumbs, errorMessage = null)
        }
        loadDriveFoldersForCrumb(folder.id)
    }

    private fun loadDriveFoldersForCrumb(crumbId: String) {
        viewModelScope.launch {
            _driveBrowser.update { it.copy(isLoadingFolders = true, errorMessage = null) }
            runCatching {
                if (crumbId == DriveBrowserUiState.VIRTUAL_SHARED_ROOT_ID) {
                    app.driveClient.listSharedWithMeFolders()
                } else {
                    app.driveClient.listFolders(crumbId)
                }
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

    fun confirmCurrentDriveFolder() {
        val state = _driveBrowser.value
        if (!state.canConfirmCurrentFolder) return
        val currentFolder = state.breadcrumbs.lastOrNull() ?: return
        val pathParts = state.breadcrumbs
            .filterNot { it.id == DriveBrowserUiState.VIRTUAL_SHARED_ROOT_ID }
            .map { it.name }
        val displayPath = pathParts.joinToString(" / ").ifBlank { currentFolder.name }
        val email = state.signedInEmail

        _driveBrowser.update { it.copy(isOpen = false) }
        _currentDestination.value = AppDestination.LIBRARY
        viewModelScope.launch {
            repository.addGoogleDriveLibrary(
                folder = currentFolder,
                folderPath = displayPath,
                accountEmail = email
            )
        }
    }

    fun resolveAndAddPastedDriveLink() {
        val raw = _driveBrowser.value.linkInput.trim()
        if (raw.isEmpty()) {
            _driveBrowser.update { it.copy(errorMessage = "Please paste a Google Drive folder link or ID.") }
            return
        }
        val email = _driveBrowser.value.signedInEmail
        viewModelScope.launch {
            _driveBrowser.update { it.copy(isResolvingLink = true, errorMessage = null) }
            runCatching {
                app.driveClient.resolveFolderFromLinkOrId(raw)
            }.onSuccess { resolvedFolder ->
                _driveBrowser.update { it.copy(isResolvingLink = false, isOpen = false, linkInput = "") }
                _currentDestination.value = AppDestination.LIBRARY
                repository.addGoogleDriveLibrary(
                    folder = resolvedFolder,
                    folderPath = resolvedFolder.name,
                    accountEmail = email
                )
            }.onFailure { err ->
                _driveBrowser.update {
                    it.copy(
                        isResolvingLink = false,
                        errorMessage = err.localizedMessage ?: "Unable to open shared folder link."
                    )
                }
            }
        }
    }

    override fun onCleared() {
        playerManager.release()
        super.onCleared()
    }
}
