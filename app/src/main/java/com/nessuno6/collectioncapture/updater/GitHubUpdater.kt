package com.nessuno6.collectioncapture.updater

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.nessuno6.collectioncapture.BuildConfig
import com.nessuno6.collectioncapture.R
import com.nessuno6.collectioncapture.SetupActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit

@Serializable
data class GitHubRelease(
    @SerialName("tag_name") val tagName: String = "",
    val body: String = "",
    @SerialName("html_url") val htmlUrl: String = "",
    val assets: List<GitHubAsset> = emptyList(),
)

@Serializable
data class GitHubAsset(
    val name: String = "",
    @SerialName("browser_download_url") val downloadUrl: String = "",
)

data class UpdateInfo(
    val latestVersion: String,
    val currentVersion: String,
    val releaseNotes: String,
    val apkDownloadUrl: String?,
    val htmlUrl: String,
    val hasUpdate: Boolean,
)

object GitHubUpdater {
    private const val UPDATE_WORK_NAME = "collection_capture_daily_update_check"
    private const val CHANNEL_UPDATES = "collection_capture_updates"
    private const val NOTIF_ID = 4401
    private const val PREFS = "collection_capture_prefs"
    private const val KEY_LAST_CHECK = "last_update_check_ms"

    private val json = Json { ignoreUnknownKeys = true }

    fun ensureNotificationChannel(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_UPDATES, "Updates", NotificationManager.IMPORTANCE_DEFAULT),
        )
    }

    fun scheduleDailyUpdateCheck(context: Context) {
        val request = PeriodicWorkRequestBuilder<UpdateCheckWorker>(24, TimeUnit.HOURS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
            UPDATE_WORK_NAME,
            ExistingPeriodicWorkPolicy.KEEP,
            request,
        )
    }

    suspend fun checkForUpdateIfStale(context: Context): Result<UpdateInfo>? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val last = prefs.getLong(KEY_LAST_CHECK, 0L)
        if (System.currentTimeMillis() - last < 24L * 60L * 60L * 1000L) return null
        return checkForUpdate(context)
    }

    suspend fun checkForUpdate(context: Context): Result<UpdateInfo> = withContext(Dispatchers.IO) {
        runCatching {
            val apiUrl = "https://api.github.com/repos/${BuildConfig.GITHUB_OWNER}/${BuildConfig.GITHUB_REPO}/releases/latest"
            val conn = (URL(apiUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 10_000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "CollectionCapture/${BuildConfig.VERSION_NAME}")
            }
            val code = conn.responseCode
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (code == 404) {
                prefs.edit().putLong(KEY_LAST_CHECK, System.currentTimeMillis()).apply()
                return@runCatching UpdateInfo(
                    latestVersion = BuildConfig.VERSION_NAME,
                    currentVersion = BuildConfig.VERSION_NAME,
                    releaseNotes = "",
                    apkDownloadUrl = null,
                    htmlUrl = "https://github.com/${BuildConfig.GITHUB_OWNER}/${BuildConfig.GITHUB_REPO}/releases",
                    hasUpdate = false,
                )
            }
            if (code !in 200..299) throw IllegalStateException("HTTP $code")
            val release = json.decodeFromString<GitHubRelease>(conn.inputStream.bufferedReader().use { it.readText() })
            val latest = release.tagName.trimStart('v', 'V')
            val apk = release.assets.firstOrNull { it.name.endsWith(".apk", ignoreCase = true) }
            prefs.edit().putLong(KEY_LAST_CHECK, System.currentTimeMillis()).apply()
            UpdateInfo(
                latestVersion = latest.ifBlank { BuildConfig.VERSION_NAME },
                currentVersion = BuildConfig.VERSION_NAME,
                releaseNotes = release.body,
                apkDownloadUrl = apk?.downloadUrl,
                htmlUrl = release.htmlUrl,
                hasUpdate = isNewerVersion(latest, BuildConfig.VERSION_NAME),
            )
        }
    }

    suspend fun downloadAndInstallApk(
        context: Context,
        apkUrl: String,
        onProgress: (Float) -> Unit,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val dir = File(context.cacheDir, "updates").apply { mkdirs() }
            val apkFile = File(dir, "collection-capture-update.apk")
            val conn = (URL(apkUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 30_000
                setRequestProperty("User-Agent", "CollectionCapture/${BuildConfig.VERSION_NAME}")
            }
            val total = conn.contentLengthLong
            conn.inputStream.use { input ->
                FileOutputStream(apkFile).use { output ->
                    val buf = ByteArray(16 * 1024)
                    var downloaded = 0L
                    var read: Int
                    while (input.read(buf).also { read = it } != -1) {
                        output.write(buf, 0, read)
                        downloaded += read
                        if (total > 0L) onProgress((downloaded.toFloat() / total.toFloat()).coerceIn(0f, 1f))
                    }
                }
            }
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(intent)
        }
    }

    fun postUpdateNotification(context: Context, info: UpdateInfo) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        ensureNotificationChannel(context)
        val pi = PendingIntent.getActivity(
            context,
            0,
            Intent(context, SetupActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notif = NotificationCompat.Builder(context, CHANNEL_UPDATES)
            .setSmallIcon(R.drawable.ic_launcher_mc_notif)
            .setContentTitle("Save to Collection ${info.latestVersion}")
            .setContentText("Update available")
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        NotificationManagerCompat.from(context).notify(NOTIF_ID, notif)
    }

    fun isNewerVersion(candidate: String, current: String): Boolean {
        val a = candidate.trimStart('v', 'V').split('.').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
        val b = current.trimStart('v', 'V').split('.').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(a.size, b.size)) {
            val av = a.getOrElse(i) { 0 }
            val bv = b.getOrElse(i) { 0 }
            if (av != bv) return av > bv
        }
        return false
    }
}

class UpdateCheckWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        GitHubUpdater.checkForUpdate(applicationContext).getOrNull()?.let { info ->
            if (info.hasUpdate) GitHubUpdater.postUpdateNotification(applicationContext, info)
        }
        return Result.success()
    }
}
