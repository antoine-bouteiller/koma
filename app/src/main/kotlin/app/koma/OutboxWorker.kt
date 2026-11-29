package app.koma

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkRequest
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.withContext

private const val WORK = "outbox"

/** Sends the writes queued while offline, once a network is back, even after the process died. */
class OutboxWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    // The flush blocks on OkHttp and SQLite, so it leaves CoroutineWorker's Default dispatcher.
    override suspend fun doWork(): Result {
        val container = (applicationContext as KomaApplication).container
        return if (withContext(container.work) { container.flushOutbox() }) {
            Result.success()
        } else {
            Result.retry()
        }
    }

    companion object {
        /**
         * REPLACE, not KEEP: a queueing racing the previous worker's completion must not lose its
         * wakeup.
         */
        fun schedule(context: Context) {
            WorkManager.getInstance(context)
                .enqueueUniqueWork(
                    WORK,
                    ExistingWorkPolicy.REPLACE,
                    OneTimeWorkRequestBuilder<OutboxWorker>()
                        .setConstraints(
                            Constraints.Builder()
                                .setRequiredNetworkType(NetworkType.CONNECTED)
                                .build()
                        )
                        .setBackoffCriteria(
                            BackoffPolicy.EXPONENTIAL,
                            WorkRequest.MIN_BACKOFF_MILLIS,
                            TimeUnit.MILLISECONDS,
                        )
                        .build(),
                )
        }
    }
}
