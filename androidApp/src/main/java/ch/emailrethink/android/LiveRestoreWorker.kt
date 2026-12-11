package ch.emailrethink.android

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters

/** Boot broadcasts only schedule work. No service is started from the receiver. */
class LiveBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        LiveMode.initialize(context)
        val state = LiveMode.state.value
        if (state.accountId != null && !state.phase.terminal) {
            val request = OneTimeWorkRequestBuilder<LiveRestoreWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork("restore-live", ExistingWorkPolicy.KEEP, request)
        }
    }
}

class LiveRestoreWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        LiveMode.initialize(applicationContext)
        val state = LiveMode.state.value
        val accountId = state.accountId ?: return Result.success()
        SyncScheduler.ensure(applicationContext)
        if (state.phase.terminal) return Result.success()
        LiveMode.requestStart(applicationContext, accountId)
        // Android 12+ may reject an FGS start from a background worker.
        // The opt-in remains persisted and MainActivity resumes it when visible.
        if (LiveMode.state.value.phase == LivePhase.WaitingForApp) {
            offerResume(applicationContext)
        }
        return Result.success()
    }

    private fun offerResume(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val channel = "live-restore"
        manager.createNotificationChannel(NotificationChannel(channel, "Live-Modus fortsetzen", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        try {
            manager.notify(84622, NotificationCompat.Builder(context, channel)
                .setSmallIcon(android.R.drawable.ic_dialog_email)
                .setContentTitle("Live-Modus fortsetzen")
                .setContentText("App öffnen, um die direkte IMAP-Verbindung wieder aufzunehmen.")
                .setContentIntent(open)
                .setAutoCancel(true)
                .setSilent(true)
                .build())
        } catch (_: SecurityException) {
            // WorkManager remains active if notifications are unavailable.
        }
    }
}
