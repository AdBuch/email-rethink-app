package ch.emailrethink.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.IBinder
import androidx.core.app.NotificationCompat
import ch.emailrethink.android.MailBackend.toConfig
import ch.emailrethink.transport.IdleOutcome
import ch.emailrethink.transport.MailErrorKind
import ch.emailrethink.transport.MailTransportException
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** One IDLE connection for the opted-in account, independent of the activity lifecycle. */
class LiveInboxService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    private var runningAccount: String? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        LiveMode.initialize(this)
        if (intent?.action == ACTION_STOP) {
            LiveMode.disable(this)
            job?.cancel()
            stopSelf()
            return START_NOT_STICKY
        }
        val state = LiveMode.state.value
        try {
            startForeground(NOTIFICATION_ID, notification(state.phase.label),
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0)
        } catch (_: IllegalStateException) {
            state.accountId?.let { LiveMode.serviceStopped(this, it) }
            stopSelf()
            return START_NOT_STICKY
        } catch (_: SecurityException) {
            state.accountId?.let { LiveMode.serviceStopped(this, it) }
            stopSelf()
            return START_NOT_STICKY
        }
        val accountId = state.accountId
        if (accountId == null || state.phase.terminal) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (job?.isActive == true && runningAccount == accountId) return START_STICKY
        job?.cancel()
        runningAccount = accountId
        job = scope.launch {
            val connectivity = getSystemService(ConnectivityManager::class.java)
            if (connectivity == null) {
                pause(accountId, LivePhase.Paused, "Netzwerkstatus nicht verfügbar")
                return@launch
            }
            try {
                connectedNetworks(connectivity).collectLatest { network ->
                    if (network == null) {
                        status(accountId, LivePhase.WaitingForNetwork)
                    } else {
                        runConnected(accountId)
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                pause(accountId, LivePhase.Paused, "Live-Modus konnte nicht gestartet werden.")
            }
        }
        return START_STICKY
    }

    private suspend fun runConnected(accountId: String) {
        var backoff = 5_000L
        var syncRequired = true
        while (currentCoroutineContext().isActive && LiveMode.state.value.accountId == accountId) {
            try {
                if (syncRequired) {
                    status(accountId, LivePhase.Syncing)
                    when (val outcome = InboxSync.run(this, accountId)) {
                        SyncOutcome.NoAccount -> {
                            LiveMode.disable(this, accountId)
                            stopSelf()
                            return
                        }
                        is SyncOutcome.NeedsAttention -> {
                            pause(accountId, LivePhase.NeedsAttention, outcome.kind.userMessage)
                            return
                        }
                        is SyncOutcome.Transient -> throw MailTransportException(outcome.kind)
                        is SyncOutcome.Synced -> {
                            currentCoroutineContext().ensureActive()
                            if (LiveMode.state.value.accountId != accountId) return
                            MailNotifier.notifyFresh(this, outcome.fresh)
                        }
                    }
                    syncRequired = false
                }

                // The long-lived IDLE socket never holds the sync lock. Read
                // credentials under the same lock as account removal/replacement.
                val credentials = MailBackend.syncLock.withLock {
                    withContext(Dispatchers.IO) {
                        val account = MailBackend.store(this@LiveInboxService).account()
                        if (account?.id != accountId) null
                        else if (SecretStore(applicationContext).credentialsInvalid(accountId)) throw MailTransportException(MailErrorKind.AUTHENTICATION_FAILED)
                        else account.toConfig() to (SecretStore(applicationContext).password(accountId)
                            ?: throw MailTransportException(MailErrorKind.AUTHENTICATION_FAILED))
                    }
                }
                if (credentials == null) {
                    LiveMode.disable(this, accountId)
                    stopSelf()
                    return
                }
                status(accountId, LivePhase.Waiting)
                when (MailBackend.withLogin(this, accountId) { password -> MailBackend.transport.waitForInboxChange(credentials.first, password) }) {
                    IdleOutcome.Changed, IdleOutcome.TimedOut -> {
                        // A timeout also reconciles changes arriving between two IDLE sessions.
                        syncRequired = true
                        backoff = 5_000L
                    }
                    IdleOutcome.Unsupported -> {
                        pause(accountId, LivePhase.Unsupported, null)
                        return
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: MailTransportException) {
                if (InboxSync.requiresAttention(error.kind)) {
                    pause(accountId, LivePhase.NeedsAttention, error.kind.userMessage)
                    return
                }
                status(accountId, LivePhase.Retrying, error.kind.userMessage)
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(300_000L)
                syncRequired = true
            } catch (_: Exception) {
                status(accountId, LivePhase.Retrying, "Synchronisation vorübergehend nicht verfügbar")
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(300_000L)
                syncRequired = true
            }
        }
    }

    private fun pause(accountId: String, phase: LivePhase, detail: String?) {
        LiveMode.update(this, accountId, phase, detail)
        // stopSelf() is asynchronous: cancel the collector immediately so a
        // queued network change cannot replace the terminal state or reconnect.
        scope.cancel()
        stopSelf()
    }

    private fun status(accountId: String, phase: LivePhase, detail: String? = null) {
        LiveMode.update(this, accountId, phase, detail)
        if (LiveMode.state.value.accountId == accountId) {
            try {
                getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification(phase.label))
            } catch (_: SecurityException) {
                // Notification permission can be revoked during a session.
            }
        }
    }

    private fun notification(text: String): Notification {
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(CHANNEL, "Live-Modus", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Dauerhafte, ruhige Anzeige für die direkte IMAP-Verbindung"
                setSound(null, null)
            },
        )
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop = PendingIntent.getService(this, 0,
            Intent(this, LiveInboxService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_email)
            .setContentTitle("Live: wartet auf neue Mails")
            .setContentText(text)
            .setContentIntent(open)
            .addAction(0, "Live beenden", stop)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .build()
    }

    // Android 14 exposes the short-service callback; Android 15 the typed callback.
    // Although specialUse has no dataSync quota, always honour either timeout.
    override fun onTimeout(startId: Int) = stopAfterTimeout()
    override fun onTimeout(startId: Int, fgsType: Int) = stopAfterTimeout()

    private fun stopAfterTimeout() {
        job?.cancel()
        runningAccount?.let { LiveMode.update(this, it, LivePhase.Paused, "Android hat den Dienst zeitlich begrenzt.") }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        runningAccount?.let { LiveMode.serviceStopped(this, it) }
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private companion object {
        const val CHANNEL = "live-inbox"
        const val NOTIFICATION_ID = 84621
        const val ACTION_STOP = "ch.emailrethink.android.STOP_LIVE"
    }
}

/** Changing the default network cancels the active connection via collectLatest. */
private fun connectedNetworks(manager: ConnectivityManager) = callbackFlow<Network?> {
    val current = AtomicReference(manager.activeNetwork)
    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (current.getAndSet(network) != network) trySend(null)
        }

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            if (current.get() == network) {
                trySend(network.takeIf { capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) })
            }
        }

        override fun onLost(network: Network) {
            if (current.compareAndSet(network, null)) trySend(null)
        }
    }
    manager.registerDefaultNetworkCallback(callback)
    trySend(current.get()?.takeIf {
        manager.getNetworkCapabilities(it)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    })
    awaitClose { manager.unregisterNetworkCallback(callback) }
}.distinctUntilChanged()
