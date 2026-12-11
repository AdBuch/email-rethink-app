package ch.emailrethink.android

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException

/**
 * Periodic inbox sync without a server (Android allows at most every
 * 15 minutes). New Pole-Position mails and codes become local notifications.
 * This schedule also runs while Live is active. InboxSync serialises both
 * paths and determines new unread messages from the shared store.
 */
class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = try {
        when (val outcome = InboxSync.run(applicationContext)) {
            SyncOutcome.NoAccount -> {
                SyncScheduler.cancel(applicationContext)
                Result.success()
            }
            is SyncOutcome.Synced -> {
                MailNotifier.notifyFresh(applicationContext, outcome.fresh)
                Result.success()
            }
            is SyncOutcome.Transient -> Result.retry()
            // Wrong password or certificate: retrying won't help, the next
            // periodic run tries again and the app shows the error when opened.
            is SyncOutcome.NeedsAttention -> Result.success()
        }
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        Result.retry()
    }
}

object SyncScheduler {
    private const val WORK_NAME = "inbox-sync"

    /** Idempotent: keeps an existing schedule instead of restarting its timer. */
    fun ensure(context: Context) {
        val request = PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, request,
        )
    }

    fun cancel(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
    }
}
