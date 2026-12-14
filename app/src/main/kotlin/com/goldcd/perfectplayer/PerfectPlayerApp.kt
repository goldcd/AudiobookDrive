package com.goldcd.perfectplayer

import android.app.Application
import com.goldcd.perfectplayer.data.LibraryRepository
import com.goldcd.perfectplayer.drive.GoogleAuthManager
import com.goldcd.perfectplayer.drive.GoogleDriveClient

class PerfectPlayerApp : Application() {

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
