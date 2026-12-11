package ch.emailrethink.android

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.content.Intent
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class LivePhase(val label: String) {
    Off("Aus"),
    Starting("Wird gestartet …"),
    WaitingForNetwork("Wartet auf Netzwerk"),
    Waiting("Wartet auf neue Mails"),
    Syncing("Synchronisiert …"),
    Retrying("Verbindung unterbrochen – neuer Versuch folgt"),
    NeedsAttention("Pausiert – Zugangsdaten oder Zertifikat prüfen"),
    Unsupported("Server unterstützt kein IMAP IDLE – normaler Sync aktiv"),
    WaitingForApp("Normaler Sync aktiv – Live startet beim Öffnen der App"),
    Paused("Pausiert – manuell erneut starten"),
    ;

    val terminal: Boolean get() = this == NeedsAttention || this == Unsupported || this == Paused
    val active: Boolean get() = this in setOf(Starting, WaitingForNetwork, Waiting, Syncing, Retrying)
}

data class LiveState(val accountId: String? = null, val phase: LivePhase = LivePhase.Off, val detail: String? = null)

/** Account-bound opt-in and pause state survive a process restart; running state does not. */
object LiveMode {
    private const val PREFS = "live-mode"
    private val mutableState = MutableStateFlow(LiveState())
    val state = mutableState.asStateFlow()
    private var initialized = false

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Synchronized
    fun initialize(context: Context) {
        if (initialized) return
        initialized = true
        val preferences = prefs(context)
        val id = preferences.getString("account", null)
        if (id != null) {
            val phase = LivePhase.entries.firstOrNull { it.name == preferences.getString("pause", null) && it.terminal }
                ?: LivePhase.WaitingForApp
            mutableState.value = LiveState(id, phase, preferences.getString("detail", null))
        }
    }

    @Synchronized
    fun enable(context: Context, accountId: String) {
        initialize(context)
        // The regular polling schedule is independent of IDLE and recovers
        // changes during reconnects, server limitations or process downtime.
        SyncScheduler.ensure(context)
        prefs(context).edit().putString("account", accountId).remove("pause").remove("detail").apply()
        mutableState.value = LiveState(accountId, LivePhase.WaitingForApp)
        requestStart(context, accountId)
    }

    @Synchronized
    fun disable(context: Context, accountId: String? = null) {
        initialize(context)
        if (accountId != null && state.value.accountId != accountId) return
        prefs(context).edit().clear().apply()
        mutableState.value = LiveState()
        context.stopService(Intent(context, LiveInboxService::class.java))
    }

    /** May be called from a visible activity or the boot restoration worker. */
    @Synchronized
    fun requestStart(context: Context, accountId: String) {
        initialize(context)
        val current = state.value
        if (SecretStore(context).credentialsInvalid(accountId)) return
        if (current.accountId != accountId || current.phase.terminal || current.phase.active) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            update(context, accountId, LivePhase.WaitingForApp, "Bitte Benachrichtigungen erlauben.")
            return
        }
        mutableState.value = LiveState(accountId, LivePhase.Starting)
        try {
            ContextCompat.startForegroundService(context, Intent(context, LiveInboxService::class.java))
        } catch (_: IllegalStateException) {
            update(context, accountId, LivePhase.WaitingForApp)
        } catch (_: SecurityException) {
            update(context, accountId, LivePhase.WaitingForApp)
        }
    }

    @Synchronized
    fun update(context: Context, accountId: String, phase: LivePhase, detail: String? = null) {
        if (state.value.accountId != accountId) return
        mutableState.value = LiveState(accountId, phase, detail)
        if (phase.terminal) {
            prefs(context).edit().putString("pause", phase.name).putString("detail", detail).apply()
        }
    }

    @Synchronized
    fun serviceStopped(context: Context, accountId: String) {
        val current = state.value
        if (current.accountId == accountId && !current.phase.terminal) {
            update(context, accountId, LivePhase.WaitingForApp)
        }
    }
}
