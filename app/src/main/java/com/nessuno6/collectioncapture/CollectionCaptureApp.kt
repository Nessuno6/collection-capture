package com.nessuno6.collectioncapture

import android.app.Application
import com.nessuno6.collectioncapture.updater.GitHubUpdater

class CollectionCaptureApp : Application() {
    override fun onCreate() {
        super.onCreate()
        GitHubUpdater.ensureNotificationChannel(this)
        GitHubUpdater.scheduleDailyUpdateCheck(this)
    }
}
