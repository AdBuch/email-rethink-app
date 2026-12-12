package ch.emailrethink.android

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
import ch.emailrethink.store.InboxEntry
import ch.emailrethink.classify.MailCategory
import ch.emailrethink.classify.MailClassification

/**
 * Local notifications only – nothing leaves the device. On the lock screen
 * only a neutral text is shown; sender, subject and codes stay hidden.
 */
object MailNotifier {
    private const val CHANNEL_POLE = "pole-position"
    private const val CHANNEL_CODES = "codes"

    fun notifyFresh(context: Context, fresh: List<Pair<InboxEntry, MailClassification>>) {
        val relevant = fresh.filter { (entry, classification) -> !entry.signals.headerUnreadable && classification.notificationEligible }
        if (relevant.isEmpty() || !allowed(context)) return
        ensureChannels(context)
        val manager = NotificationManagerCompat.from(context)
        relevant.take(MAX_SINGLE).forEach { (entry, classification) ->
            val isCode = classification.category == MailCategory.CODE
            val title = if (isCode) "Code von ${sender(entry)}" else sender(entry)
            // Never put a code into a notification: by default Android shows notification
            // text on the lock screen, and it reaches wearables and notification listeners.
            val text = if (isCode) "Tippen, um den Code in der App anzuzeigen"
            else entry.subject?.takeIf(String::isNotBlank) ?: "(kein Betreff)"
            val public = NotificationCompat.Builder(context, channel(isCode))
                .setSmallIcon(android.R.drawable.ic_dialog_email)
                .setContentTitle(if (isCode) "Neuer Code" else "Neue Mail auf der Pole Position")
                .build()
            val notification = NotificationCompat.Builder(context, channel(isCode))
                .setSmallIcon(android.R.drawable.ic_dialog_email)
                .setContentTitle(title)
                .setContentText(text)
                .setCategory(NotificationCompat.CATEGORY_EMAIL)
                .setVisibility(if (isCode) NotificationCompat.VISIBILITY_SECRET else NotificationCompat.VISIBILITY_PRIVATE)
                .setPublicVersion(public)
                .setContentIntent(openApp(context))
                .setAutoCancel(true)
                .apply { if (isCode) setTimeoutAfter(CODE_TIMEOUT_MS) }
                .build()
            notifySafely(manager, entry.id.hashCode(), notification)
        }
        if (relevant.size > MAX_SINGLE) {
            val summary = NotificationCompat.Builder(context, CHANNEL_POLE)
                .setSmallIcon(android.R.drawable.ic_dialog_email)
                .setContentTitle("${relevant.size} neue Mails auf der Pole Position")
                .setContentIntent(openApp(context))
                .setAutoCancel(true)
                .build()
            notifySafely(manager, SUMMARY_ID, summary)
        }
    }

    fun notifyAuthenticationFailed(context: Context) {
        if (!allowed(context)) return
        ensureChannels(context)
        val notification = NotificationCompat.Builder(context, CHANNEL_POLE)
            .setSmallIcon(android.R.drawable.ic_dialog_email)
            .setContentTitle("Anmeldung fehlgeschlagen – Passwort prüfen")
            .setContentIntent(openApp(context))
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .build()
        notifySafely(NotificationManagerCompat.from(context), 84622, notification)
    }

    private fun allowed(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun notifySafely(manager: NotificationManagerCompat, id: Int, notification: android.app.Notification) {
        // The person can revoke the permission at any time.
        try {
            manager.notify(id, notification)
        } catch (_: SecurityException) {
        }
    }

    private fun ensureChannels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_POLE, "Pole Position", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Neue wichtige Mails, Rechnungen und Tickets"
            },
        )
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_CODES, "Anmeldecodes", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Bestätigungs- und Anmeldecodes, verschwinden nach 15 Minuten"
                lockscreenVisibility = android.app.Notification.VISIBILITY_SECRET
            },
        )
    }

    private fun channel(isCode: Boolean) = if (isCode) CHANNEL_CODES else CHANNEL_POLE

    /**
     * Display names are chosen freely by the sender ("UBS <x@evil.example>"), so the
     * real domain is always shown next to them.
     */
    private fun sender(entry: InboxEntry): String {
        val domain = entry.senderAddress?.substringAfterLast('@', "")?.takeIf(String::isNotBlank)
        val name = entry.senderName?.takeIf(String::isNotBlank)
        return when {
            name != null && domain != null -> "$name · $domain"
            else -> name ?: entry.senderAddress ?: "Unbekannt"
        }
    }

    private fun openApp(context: Context): PendingIntent = PendingIntent.getActivity(
        context, 0,
        Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private const val MAX_SINGLE = 3
    private const val SUMMARY_ID = 1
    private const val CODE_TIMEOUT_MS = 15 * 60 * 1000L
}
