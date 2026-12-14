package com.goldcd.audiobookdrive

import android.app.Application
import com.goldcd.audiobookdrive.data.LibraryRepository
import com.goldcd.audiobookdrive.drive.GoogleAuthManager
import com.goldcd.audiobookdrive.drive.GoogleDriveClient

class AudiobookDriveApp : Application() {

    lateinit var authManager: GoogleAuthManager
        private set

    lateinit var driveClient: GoogleDriveClient
        private set

    lateinit var repository: LibraryRepository
        private set

    override fun onCreate() {
        super.onCreate()
        authManager = GoogleAuthManager(this)
        driveClient = GoogleDriveClient(authManager)
        repository = LibraryRepository(this, authManager, driveClient)
    }
}
