package com.nearexpiry.manager.notifications

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.nearexpiry.manager.R
import com.nearexpiry.manager.utils.AppUpdater
import kotlinx.coroutines.CancellationException

/**
 * Downloads an app-update APK in the background, with a visible progress
 * notification, so it keeps going even if the user leaves the Settings
 * screen or backgrounds the app entirely. When a user requested an update,
 * success opens Android's package installer only while Settings remains visible
 * in a foreground app. If the user navigates away or backgrounds the app, an
 * update-ready notification provides Install Now and Install Later actions.
 * Android remains responsible for its mandatory installation confirmation and
 * any first-time "allow from this source" permission step.
 *
 * Not a HiltWorker — only needs a Context (AppUpdater/NotificationHelper are
 * plain objects), so the default WorkerFactory can build it, same as
 * [AutoBackupWorker].
 */
class UpdateDownloadWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val apkUrl = inputData.getString(KEY_APK_URL) ?: return Result.failure()
        val versionName = inputData.getString(KEY_VERSION_NAME) ?: return Result.failure()

        NotificationHelper.createChannels(applicationContext)
        // The download's own progress notification takes over from here —
        // clear the "Update Available" one immediately so they don't sit
        // side by side.
        NotificationHelper.cancelUpdateAvailableNotification(applicationContext)
        try {
            setForeground(foregroundInfo(0))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Android 12+ may forbid starting a foreground service from a
            // deferred background worker. Continue best-effort instead of
            // crashing the worker uncaught.
        }

        var lastNotifiedPercent = -1
        return try {
            AppUpdater.download(applicationContext, apkUrl, versionName) { fraction ->
                val percent = (fraction * 100).toInt()
                if (percent != lastNotifiedPercent) {
                    lastNotifiedPercent = percent
                    setProgressAsync(workDataOf(KEY_PROGRESS_PERCENT to percent))
                    NotificationHelper.notifyIfPermitted(
                        applicationContext,
                        PROGRESS_NOTIF_ID,
                        progressNotification(percent)
                    )
                }
            }
            applicationContext.getSystemService(android.app.NotificationManager::class.java)
                .cancel(PROGRESS_NOTIF_ID)
            val file = AppUpdater.downloadedApk(applicationContext, versionName)
                ?: throw IllegalStateException("Downloaded update APK was not found")
            if (shouldLaunchInstallerAutomatically()) {
                AppUpdater.install(applicationContext, file)
            } else {
                postCompleteNotification(versionName)
            }
            Result.success(workDataOf(KEY_VERSION_NAME to versionName))
        } catch (e: CancellationException) {
            // Don't post a spurious "Update failed" notification or race with
            // a replacement download's progress bar.
            throw e
        } catch (e: Exception) {
            applicationContext.getSystemService(android.app.NotificationManager::class.java)
                .cancel(PROGRESS_NOTIF_ID)
            postErrorNotification(e.message ?: "Download failed")
            Result.failure(workDataOf(KEY_ERROR to (e.message ?: "Download failed")))
        }
    }

    private fun foregroundInfo(percent: Int): ForegroundInfo {
        val notification = progressNotification(percent)
        return ForegroundInfo(
            PROGRESS_NOTIF_ID,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        )
    }

    private fun progressNotification(percent: Int) =
        NotificationCompat.Builder(applicationContext, NotificationHelper.CHANNEL_SOFT)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(applicationContext.getString(R.string.notif_downloading_update_title))
            .setContentText(applicationContext.getString(R.string.downloading_percent_format, percent))
            .setProgress(100, percent, false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

    private fun postCompleteNotification(versionName: String) {
        // Launch MainActivity directly so Android 12–15 notification
        // trampoline restrictions never block "Install Now".
        val installIntent = Intent(
            applicationContext,
            com.nearexpiry.manager.presentation.MainActivity::class.java
        ).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra("install_version_name", versionName)
        }
        val installPi = PendingIntent.getActivity(
            applicationContext, 802_001, installIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val dismissIntent = Intent(applicationContext, UpdateInstallReceiver::class.java).apply {
            action = UpdateInstallReceiver.ACTION_DISMISS
            putExtra(UpdateInstallReceiver.EXTRA_VERSION_NAME, versionName)
        }
        val dismissPi = PendingIntent.getBroadcast(
            applicationContext, 802_002, dismissIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = NotificationCompat.Builder(applicationContext, NotificationHelper.CHANNEL_SOFT)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(applicationContext.getString(R.string.notif_update_downloaded_title))
            .setContentText(applicationContext.getString(R.string.notif_update_downloaded_body_format, versionName))
            .setContentIntent(installPi)
            .setAutoCancel(true)
            .setDeleteIntent(dismissPi)
            .addAction(R.drawable.ic_launcher_foreground, applicationContext.getString(R.string.install_now), installPi)
            .addAction(R.drawable.ic_launcher_foreground, applicationContext.getString(R.string.install_later), dismissPi)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
        NotificationHelper.notifyIfPermitted(applicationContext, COMPLETE_NOTIF_ID, notification)
    }

    private fun shouldLaunchInstallerAutomatically(): Boolean =
        inputData.getBoolean(KEY_AUTO_INSTALL, true) && appInForeground && settingsScreenVisible

    private fun postErrorNotification(message: String) {
        val notification = NotificationCompat.Builder(applicationContext, NotificationHelper.CHANNEL_SOFT)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(applicationContext.getString(R.string.notif_update_failed_title))
            .setContentText(message)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
        NotificationHelper.notifyIfPermitted(applicationContext, COMPLETE_NOTIF_ID, notification)
    }

    companion object {
        const val WORK_NAME = "update_download"
        const val KEY_APK_URL = "apk_url"
        const val KEY_VERSION_NAME = "version_name"
        const val KEY_PROGRESS_PERCENT = "progress_percent"
        const val KEY_ERROR = "error"
        const val KEY_AUTO_INSTALL = "auto_install"
        const val PROGRESS_NOTIF_ID = Int.MAX_VALUE - 101
        const val COMPLETE_NOTIF_ID = Int.MAX_VALUE - 102

        @Volatile
        private var appInForeground = false

        @Volatile
        private var settingsScreenVisible = false

        internal fun setAppInForeground(inForeground: Boolean) { appInForeground = inForeground }

        internal fun setSettingsScreenVisible(visible: Boolean) { settingsScreenVisible = visible }

        /** Enqueues the background download. Replaces any prior attempt for a
         *  different version; a same-version retry just re-attaches. */
        fun enqueue(
            context: Context,
            apkUrl: String,
            versionName: String,
            autoInstall: Boolean = true
        ) {
            val request = OneTimeWorkRequestBuilder<UpdateDownloadWorker>()
                .setInputData(
                    Data.Builder()
                        .putString(KEY_APK_URL, apkUrl)
                        .putString(KEY_VERSION_NAME, versionName)
                        .putBoolean(KEY_AUTO_INSTALL, autoInstall)
                        .build()
                )
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                WORK_NAME, ExistingWorkPolicy.REPLACE, request
            )
        }
    }
}
