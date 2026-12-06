package app.koma

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import app.koma.data.ChapterDownloadProgress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

private const val CHANNEL = "downloads"

internal enum class DownloadTarget(val openAction: String) {
    Chapter("app.koma.OPEN_DOWNLOADS"),
    Apk("app.koma.OPEN_UPDATE"),
}

/** One progress notice per transfer kind, with cancellation bound to the displayed attempt. */
internal class DownloadNotifications(private val context: Context) {
    private val manager = context.getSystemService(NotificationManager::class.java)

    private class Active(val attempt: String, val cancel: suspend () -> Unit)

    private val active = mutableMapOf<DownloadTarget, Active>()

    init {
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Downloads", NotificationManager.IMPORTANCE_LOW)
        )
        // The transfer jobs do not survive a process restart, but ordinary notifications can.
        DownloadTarget.entries.forEach { manager.cancel(it.name, 0) }
    }

    fun observeChapters(cancel: suspend (String) -> Unit): (ChapterDownloadProgress?) -> Unit {
        var attempt: String? = null
        return { progress ->
            val next = progress?.attempt
            // A conflated progress flow can skip null. The next attempt needs a fresh notice.
            if (attempt != next) attempt?.let { clear(DownloadTarget.Chapter, it) }
            attempt = next
            if (progress != null) {
                show(
                    DownloadTarget.Chapter,
                    progress.attempt,
                    progress.request.title,
                    progress.request.chapterName,
                    progress.storedPages.toLong(),
                    progress.totalPages?.toLong(),
                    "pages",
                ) {
                    cancel(progress.attempt)
                }
            }
        }
    }

    fun apk(
        attempt: String,
        version: String,
        done: Long,
        total: Long?,
        cancel: suspend () -> Unit,
    ) =
        show(
            DownloadTarget.Apk,
            attempt,
            "Koma update",
            "Koma $version",
            done,
            total,
            "bytes",
            cancel,
        )

    @Synchronized
    private fun show(
        target: DownloadTarget,
        attempt: String,
        title: String,
        detail: String,
        done: Long,
        total: Long?,
        unit: String,
        cancel: suspend () -> Unit,
    ) {
        active[target] = Active(attempt, cancel)
        if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                    PackageManager.PERMISSION_GRANTED
        )
            return

        val open =
            PendingIntent.getActivity(
                context,
                0,
                Intent(context, MainActivity::class.java).setAction(target.openAction),
                PendingIntent.FLAG_IMMUTABLE,
            )
        // Extras don't distinguish PendingIntents. Put the attempt in the intent's identity.
        val cancelTransfer =
            PendingIntent.getBroadcast(
                context,
                0,
                Intent(context, CancelDownloadReceiver::class.java)
                    .setData(
                        Uri.Builder()
                            .scheme("koma-download")
                            .authority(target.name)
                            .appendPath(attempt)
                            .build()
                    ),
                PendingIntent.FLAG_IMMUTABLE,
            )
        val count = if (total == null) "$done $unit" else "$done of $total $unit"
        val max = total?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt() ?: 0
        val value =
            when {
                total == null -> 0
                total <= Int.MAX_VALUE -> done.coerceAtMost(total).toInt()
                else -> (done.toDouble() / total * max).toInt()
            }
        manager.notify(
            target.name,
            0,
            NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_koma)
                .setContentTitle(title)
                .setContentText("$detail · $count")
                .setContentIntent(open)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(NotificationCompat.CATEGORY_PROGRESS)
                .setProgress(max, value, total == null)
                .addAction(0, "Cancel", cancelTransfer)
                .build(),
        )
    }

    @Synchronized
    fun clear(target: DownloadTarget, attempt: String) {
        if (active[target]?.attempt != attempt) return
        active.remove(target)
        manager.cancel(target.name, 0)
    }

    suspend fun cancel(target: DownloadTarget, attempt: String) {
        val cancel = synchronized(this) { active[target]?.takeIf { it.attempt == attempt }?.cancel }
        cancel?.invoke()
    }
}

class CancelDownloadReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val transfer = intent.data ?: return
        val target = DownloadTarget.entries.firstOrNull { it.name == transfer.host } ?: return
        val attempt = transfer.lastPathSegment ?: return
        val notifications = (context.applicationContext as KomaApplication).downloadNotifications
        val result = goAsync()
        CoroutineScope(Dispatchers.Main.immediate).launch {
            try {
                notifications.cancel(target, attempt)
            } finally {
                result.finish()
            }
        }
    }
}
