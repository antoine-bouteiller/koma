package app.koma

import android.Manifest
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.koma.data.AutoUpdate
import app.koma.data.ChapterUpdate
import app.koma.data.FoundChapters
import app.koma.data.UpdateInterval
import app.koma.data.UpdateStep
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.sync.Mutex

private const val WORK = "library-update"
private const val PERIODIC_WORK = "library-update-periodic"
private const val CHANNEL = "library-update"
private const val UNMATCHED_CHANNEL = "library-unmatched"
private const val FOUND_CHANNEL = "library-chapters"
private const val NOTIFICATION = 1
private const val UNMATCHED_NOTIFICATION = 2
private const val FOUND_NOTIFICATION = 3
private const val FLEX_MINUTES = 10L

/**
 * Syncs the library, then updates its chapters, in a foreground service whose notification shows
 * each step and names each title; then notifies the chapters found and the titles no source bound.
 */
class LibraryUpdateWorker(context: Context, params: WorkerParameters) :
    CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        // The started and the scheduled update are distinct unique works, which may overlap.
        if (!running.tryLock()) return Result.success()
        return try {
            update()
        } finally {
            running.unlock()
        }
    }

    // Android before 12 runs expedited work as a foreground service from the start.
    override suspend fun getForegroundInfo(): ForegroundInfo {
        createProgressChannel()
        return foregroundInfo(progress(UpdateStep.Sync))
    }

    private fun createProgressChannel() {
        NotificationManagerCompat.from(applicationContext)
            .createNotificationChannel(
                NotificationChannelCompat.Builder(CHANNEL, NotificationManagerCompat.IMPORTANCE_LOW)
                    .setName("Library updates")
                    .build()
            )
    }

    private suspend fun update(): Result {
        val notifications = NotificationManagerCompat.from(applicationContext)
        createProgressChannel()
        notifications.createNotificationChannel(
            NotificationChannelCompat.Builder(
                    UNMATCHED_CHANNEL,
                    NotificationManagerCompat.IMPORTANCE_DEFAULT,
                )
                .setName("Titles without a source")
                .build()
        )
        notifications.createNotificationChannel(
            NotificationChannelCompat.Builder(
                    FOUND_CHANNEL,
                    NotificationManagerCompat.IMPORTANCE_DEFAULT,
                )
                .setName("New chapters")
                .build()
        )
        val report = container.updater.refresh(::show) { notifyFound(notifications, it) }
        if (report.unmatched.isNotEmpty()) notifyUnmatched(notifications, report.unmatched)
        return Result.success()
    }

    private fun post(
        notifications: NotificationManagerCompat,
        id: Int,
        notification: Notification,
    ): Boolean {
        if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                applicationContext.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                    PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        notifications.notify(id, notification)
        return true
    }

    private fun open(): PendingIntent? =
        applicationContext.packageManager
            .getLaunchIntentForPackage(applicationContext.packageName)
            ?.let {
                PendingIntent.getActivity(applicationContext, 0, it, PendingIntent.FLAG_IMMUTABLE)
            }

    private fun notifyFound(
        notifications: NotificationManagerCompat,
        found: List<FoundChapters>,
    ): Boolean {
        if (
            !notifications.areNotificationsEnabled() ||
                notifications.getNotificationChannelCompat(FOUND_CHANNEL)?.importance ==
                    NotificationManagerCompat.IMPORTANCE_NONE
        )
            return false
        val total = found.sumOf { it.chapters.size }
        val count = if (total == 1) "1 new chapter" else "$total new chapters"
        val lines = found.joinToString("\n") { "${it.title}: ${it.chapters.joinToString(", ")}" }
        val notification =
            NotificationCompat.Builder(applicationContext, FOUND_CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_koma)
                .setContentTitle(count)
                .setContentText(found.joinToString(", ") { it.title })
                .setStyle(NotificationCompat.BigTextStyle().bigText(lines))
                .setContentIntent(open())
                .setAutoCancel(true)
                .build()
        return post(notifications, FOUND_NOTIFICATION, notification)
    }

    private fun notifyUnmatched(notifications: NotificationManagerCompat, titles: List<String>) {
        val count = if (titles.size == 1) "1 title" else "${titles.size} titles"
        val notification =
            NotificationCompat.Builder(applicationContext, UNMATCHED_CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_koma)
                .setContentTitle("No source found for $count")
                .setContentText(titles.joinToString(", "))
                .setStyle(NotificationCompat.BigTextStyle().bigText(titles.joinToString("\n")))
                .setContentIntent(open())
                .setAutoCancel(true)
                .setCategory(NotificationCompat.CATEGORY_ERROR)
                .build()
        post(notifications, UNMATCHED_NOTIFICATION, notification)
    }

    private val container: AppContainer
        get() = (applicationContext as KomaApplication).container

    private fun progress(step: UpdateStep): Notification {
        val builder =
            NotificationCompat.Builder(applicationContext, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_koma)
                .setContentIntent(open())
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(NotificationCompat.CATEGORY_PROGRESS)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        when (step) {
            UpdateStep.Sync ->
                builder
                    .setContentTitle("Syncing library")
                    .setContentText("Getting your changes from ${container.account.backendName}")
                    .setProgress(0, 0, true)
            is ChapterUpdate ->
                builder
                    .setContentTitle("Checking for new chapters (${step.position}/${step.total})")
                    .setContentText(step.title)
                    .setProgress(step.total, step.position - 1, false)
        }
        return builder.build()
    }

    private fun foregroundInfo(notification: Notification): ForegroundInfo =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(
                NOTIFICATION,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            ForegroundInfo(NOTIFICATION, notification)
        }

    private suspend fun show(step: UpdateStep) {
        try {
            setForeground(foregroundInfo(progress(step)))
        } catch (_: IllegalStateException) {
            // Android refuses a foreground service started from the background; the update runs on
            // without its notification.
        }
    }

    companion object {
        private val running = Mutex()

        /** Starts an update unless one runs. */
        fun start(context: Context) {
            WorkManager.getInstance(context)
                .enqueueUniqueWork(
                    WORK,
                    ExistingWorkPolicy.KEEP,
                    OneTimeWorkRequestBuilder<LibraryUpdateWorker>()
                        .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                        .build(),
                )
        }

        /**
         * Runs an update every [AutoUpdate.interval], once the device meets its restrictions, or
         * stops when the interval is off. Changing only the restrictions keeps the next run's time.
         */
        fun schedule(context: Context, settings: AutoUpdate) {
            val work = WorkManager.getInstance(context)
            if (settings.interval == UpdateInterval.Off) {
                work.cancelUniqueWork(PERIODIC_WORK)
                return
            }
            val constraints =
                Constraints.Builder()
                    .setRequiredNetworkType(
                        if (settings.wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED
                    )
                    .setRequiresCharging(settings.charging)
                    .setRequiresBatteryNotLow(settings.batteryNotLow)
                    .build()
            // The flex window puts the first run an interval after turning it on, not right away.
            val request =
                PeriodicWorkRequestBuilder<LibraryUpdateWorker>(
                        settings.interval.hours,
                        TimeUnit.HOURS,
                        FLEX_MINUTES,
                        TimeUnit.MINUTES,
                    )
                    .setConstraints(constraints)
                    .build()
            work.enqueueUniquePeriodicWork(
                PERIODIC_WORK,
                ExistingPeriodicWorkPolicy.UPDATE,
                request,
            )
        }
    }
}
