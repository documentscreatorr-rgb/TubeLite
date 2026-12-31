package com.example

import android.app.Application
import androidx.appcompat.app.AppCompatDelegate
import com.example.data.local.AppDatabase
import com.example.data.repository.LibraryRepository
import com.example.download.VideoDownloadManager

class TubeLiteApp : Application() {

    lateinit var repository: LibraryRepository
        private set

    lateinit var downloadManager: VideoDownloadManager
        private set

    override fun onCreate() {
        super.onCreate()
        val database = AppDatabase.getInstance(this)
        repository = LibraryRepository(this, database.videoDao(), database.channelDao())
        downloadManager = VideoDownloadManager(this, repository)
        AppCompatDelegate.setDefaultNightMode(repository.themePreference.nightMode)
    }
}
