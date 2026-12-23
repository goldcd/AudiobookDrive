package com.goldcd.audiobookdrive.model

import com.goldcd.audiobookdrive.data.LibraryRepository
import com.goldcd.audiobookdrive.drive.GoogleDriveClient
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MultiLibraryStateTest {

    @Test
    fun `migrates legacy v1 single driveFolderId settings into LibraryMount list`() {
        val legacy = SyncedPlayerState(
            schemaVersion = 1,
            settings = AppSettings(
                sourceMode = LibrarySourceMode.GOOGLE_DRIVE,
                driveFolderId = "1AbCdEfGhIjKlMnOpQrSt",
                driveFolderName = "My Audiobooks",
                accountEmail = "user@example.com"
            )
        )

        val migrated = legacy.migratedIfNeeded()
        assertEquals(2, migrated.schemaVersion)
        assertNull(migrated.settings.driveFolderId)
        assertEquals(1, migrated.settings.libraries.size)

        val mount = migrated.settings.libraries.first()
        assertEquals(LibraryProvider.GOOGLE_DRIVE, mount.provider)
        assertEquals("1AbCdEfGhIjKlMnOpQrSt", mount.remoteFolderId)
        assertEquals("My Audiobooks", mount.displayName)
        assertEquals(LibraryColorPalette.DEFAULT_COLOR, mount.colorArgb)
    }

    @Test
    fun `restores remote appDataFolder libraries onto fresh device with empty local state`() {
        val freshLocal = SyncedPlayerState()
        val remoteSaved = SyncedPlayerState(
            schemaVersion = 2,
            updatedAtEpochMs = 50_000L,
            settings = AppSettings(
                libraries = listOf(
                    LibraryMount(
                        id = "google_drive_folderA",
                        remoteFolderId = "folderA",
                        displayName = "My Books",
                        colorArgb = LibraryColorPalette.OCEAN_BLUE
                    ),
                    LibraryMount(
                        id = "google_drive_folderB",
                        remoteFolderId = "folderB",
                        displayName = "Sarah's Audiobooks",
                        colorArgb = LibraryColorPalette.EMERALD,
                        isSharedWithMe = true
                    )
                ),
                settingsUpdatedEpochMs = 45_000L
            )
        )

        val merged = LibraryRepository.mergePlayerStates(freshLocal, remoteSaved)
        assertEquals(2, merged.settings.libraries.size)
        assertEquals("Sarah's Audiobooks", merged.settings.libraries[1].displayName)
    }

    @Test
    fun `extracts Drive folder IDs from share URLs and raw IDs`() {
        assertEquals(
            "1xYz9876543210AbCdEfG",
            GoogleDriveClient.extractFolderIdFromInput(
                "https://drive.google.com/drive/folders/1xYz9876543210AbCdEfG?usp=sharing"
            )
        )
        assertEquals(
            "1xYz9876543210AbCdEfG",
            GoogleDriveClient.extractFolderIdFromInput(
                "https://drive.google.com/drive/u/1/folders/1xYz9876543210AbCdEfG"
            )
        )
        assertEquals(
            "1xYz9876543210AbCdEfG",
            GoogleDriveClient.extractFolderIdFromInput(
                "https://drive.google.com/open?id=1xYz9876543210AbCdEfG"
            )
        )
        assertEquals(
            "1xYz9876543210AbCdEfG",
            GoogleDriveClient.extractFolderIdFromInput("1xYz9876543210AbCdEfG")
        )
        assertNull(GoogleDriveClient.extractFolderIdFromInput("not a valid url or id"))
    }

    @Test
    fun `suggests sharer-aware display names and distinct colours`() {
        val sharedGeneric = DriveFolderItem(
            id = "f1",
            name = "Audiobooks",
            ownerName = "Sarah Jenkins",
            ownerEmail = "sarah@example.com",
            isShared = true
        )
        val sharedSpecific = DriveFolderItem(
            id = "f2",
            name = "Sci-Fi Classics",
            ownerName = "Alex",
            ownerEmail = "alex@example.com",
            isShared = true
        )
        val ownFolder = DriveFolderItem(
            id = "f3",
            name = "Audiobooks",
            ownerName = "Me",
            ownerEmail = "me@example.com",
            isShared = false
        )

        assertEquals(
            "Sarah Jenkins's Audiobooks",
            GoogleDriveClient.suggestLibraryDisplayName(sharedGeneric, "Audiobooks", "me@example.com")
        )
        assertEquals(
            "Alex — Sci-Fi Classics",
            GoogleDriveClient.suggestLibraryDisplayName(sharedSpecific, "Sci-Fi Classics", "me@example.com")
        )
        assertEquals(
            "Audiobooks",
            GoogleDriveClient.suggestLibraryDisplayName(ownFolder, "My Drive / Audiobooks", "me@example.com")
        )

        val c1 = LibraryColorPalette.pickNextColor(emptyList())
        val c2 = LibraryColorPalette.pickNextColor(listOf(c1))
        assertNotEquals(c1, c2)
    }

    @Test
    fun `warnOnMobileDataDownload defaults to true on fresh and legacy JSON and persists false`() {
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        assertTrue(AppSettings().warnOnMobileDataDownload)

        // Older state JSON without warnOnMobileDataDownload key should default to true
        val legacySettingsJson = """{"skipForwardSec":30,"skipBackSec":30}"""
        val decodedLegacy = json.decodeFromString<AppSettings>(legacySettingsJson)
        assertTrue(decodedLegacy.warnOnMobileDataDownload)

        val disabled = decodedLegacy.copy(warnOnMobileDataDownload = false)
        val roundTripped = json.decodeFromString<AppSettings>(json.encodeToString(AppSettings.serializer(), disabled))
        assertFalse(roundTripped.warnOnMobileDataDownload)
    }
}
