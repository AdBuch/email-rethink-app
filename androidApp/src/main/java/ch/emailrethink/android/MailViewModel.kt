package ch.emailrethink.android

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import ch.emailrethink.store.InboxEntry
import ch.emailrethink.store.InboxStore
import ch.emailrethink.store.StoredAccount
import ch.emailrethink.transport.ImapAccountConfig
import ch.emailrethink.transport.MailBody
import ch.emailrethink.classify.DemoMessage
import ch.emailrethink.classify.MailClassification
import ch.emailrethink.classify.classifyMail
import ch.emailrethink.classify.classificationRulesVersion
import ch.emailrethink.classify.demoAvailable
import ch.emailrethink.classify.demoMailbox
import ch.emailrethink.transport.MailErrorKind
import ch.emailrethink.transport.MailTransport
import ch.emailrethink.transport.MailTransportException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

sealed interface Screen {
    data object Loading : Screen
    data class Setup(val busy: Boolean = false, val error: String? = null) : Screen
    data class Inbox(
        val account: StoredAccount,
        val entries: List<InboxEntry> = emptyList(),
        val refreshing: Boolean = false,
        val error: String? = null,
        val classifications: Map<String, MailClassification> = emptyMap(),
        val demo: Boolean = false,
        val credentialsInvalid: Boolean = false,
    ) : Screen
    data class Message(
        val inbox: Inbox,
        val entry: InboxEntry,
        val body: MailBody? = null,
        val loading: Boolean = true,
        val error: String? = null,
    ) : Screen
}

data class SetupInput(
    val email: String,
    val host: String,
    val port: String,
    val username: String,
    val password: String,
)

class MailViewModel(application: Application) : AndroidViewModel(application) {
    private val secrets = SecretStore(application)
    private val transport: MailTransport = MailBackend.transport
    private var store: InboxStore? = null
    private var messageJob: Job? = null
    private var demoMessages = emptyMap<String, DemoMessage>()

    private val mutableScreen = MutableStateFlow<Screen>(Screen.Loading)
    val screen: StateFlow<Screen> = mutableScreen.asStateFlow()

    init {
        viewModelScope.launch {
            val opened = runCatching { MailBackend.store(application) }
            val current = opened.getOrNull()
            store = current
            if (current == null) {
                mutableScreen.value = Screen.Setup(
                    error = "Die verschlüsselte Datenbank konnte nicht geöffnet werden. Bitte die App neu starten.",
                )
                return@launch
            }
            val account = withContext(Dispatchers.IO) { current.account() }
            if (account == null || secrets.password(account.id) == null) {
                mutableScreen.value = Screen.Setup()
            } else {
                SyncScheduler.ensure(application)
                showInbox(account, refresh = true)
            }
        }
        // A background sync stored new mail: show it without a network round trip.
        viewModelScope.launch {
            MailBackend.changes.collect { accountId -> reloadFromStore(accountId) }
        }
    }

    private suspend fun reloadFromStore(accountId: String) {
        val current = store ?: return
        val (entries, classifications) = try {
            withContext(Dispatchers.IO) { loadInbox(current, accountId) }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            return
        }
        mutableScreen.update { shown ->
            when {
                shown is Screen.Inbox && !shown.demo && shown.account.id == accountId ->
                    shown.copy(entries = entries, classifications = classifications, credentialsInvalid = secrets.credentialsInvalid(accountId))
                shown is Screen.Message && !shown.inbox.demo && shown.inbox.account.id == accountId ->
                    shown.copy(inbox = shown.inbox.copy(entries = entries, classifications = classifications, credentialsInvalid = secrets.credentialsInvalid(accountId)))
                else -> shown
            }
        }
    }

    fun submitSetup(input: SetupInput) {
        val current = store ?: return
        val port = input.port.trim().toIntOrNull()
        val host = input.host.trim()
        val email = input.email.trim()
        val username = input.username.trim().ifEmpty { email }
        if (email.isEmpty() || host.isEmpty() || port == null || port !in 1..65535 || input.password.isEmpty()) {
            mutableScreen.value = Screen.Setup(error = MailErrorKind.INVALID_INPUT.userMessage)
            return
        }
        mutableScreen.value = Screen.Setup(busy = true)
        viewModelScope.launch {
            val account = StoredAccount(UUID.randomUUID().toString(), email, host, port, username)
            try {
                // Erst prüfen, dann speichern: Ein Konto wird nur nach erfolgreicher Anmeldung angelegt.
                val snapshot = transport.fetchInbox(account.toConfig(), input.password, INBOX_LIMIT)
                MailBackend.syncLock.withLock {
                    withContext(Dispatchers.IO) {
                        current.account()?.let { old ->
                            LiveMode.disable(getApplication(), old.id)
                            current.deleteAccount(old.id)
                            secrets.deletePassword(old.id)
                        }
                        secrets.savePassword(account.id, input.password)
                        current.saveAccount(account)
                        current.applySnapshot(account.id, snapshot)
                    }
                }
                SyncScheduler.ensure(getApplication())
                showInbox(account, refresh = false)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                mutableScreen.value = Screen.Setup(error = describe(error))
            }
        }
    }

    fun openDemo() {
        val setup = mutableScreen.value as? Screen.Setup ?: return
        if (setup.busy || !demoAvailable) return
        val account = StoredAccount("demo", "Demo-Postfach", "", 993, "")
        val samples = demoMailbox(System.currentTimeMillis() / 1000)
        val entries = samples.map { sample ->
            val header = sample.header
            InboxEntry("demo:${header.uid}", header.uid, 0, header.senderName, header.senderAddress,
                header.subject, header.internalDateEpochSeconds, header.seen, header.signals)
        }
        demoMessages = entries.zip(samples).associate { (entry, sample) -> entry.id to sample }
        val classifications = entries.associate { entry ->
            entry.id to classifyMail(entry.senderAddress, entry.subject, demoMessages.getValue(entry.id).body, entry.signals)
        }
        mutableScreen.value = Screen.Inbox(account, entries, classifications = classifications, demo = true)
    }

    fun refresh() {
        val inbox = mutableScreen.value as? Screen.Inbox ?: return
        if (inbox.refreshing || inbox.demo || inbox.credentialsInvalid) return
        val current = store ?: return
        mutableScreen.value = inbox.copy(refreshing = true, error = null)
        viewModelScope.launch {
            val account = inbox.account
            val error = try {
                MailBackend.syncLock.withLock {
                    val structures = withContext(Dispatchers.IO) { current.knownBodyStructures(account.id) }
                    val snapshot = MailBackend.withLogin(getApplication(), account.id) { password ->
                        transport.fetchInbox(account.toConfig(), password, INBOX_LIMIT, structures)
                    }
                    withContext(Dispatchers.IO) { current.applySnapshot(account.id, snapshot) }
                }
                null
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                describe(error)
            }
            val (entries, classifications) = try {
                withContext(Dispatchers.IO) { loadInbox(current, account.id) }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                mutableScreen.update { shown ->
                    when (shown) {
                        is Screen.Inbox -> shown.copy(refreshing = false, error = describe(failure))
                        is Screen.Message -> shown.copy(inbox = shown.inbox.copy(refreshing = false, error = describe(failure)))
                        else -> shown
                    }
                }
                return@launch
            }
            mutableScreen.update { shown ->
                when (shown) {
                    is Screen.Inbox -> shown.copy(entries = entries, classifications = classifications, refreshing = false, error = error, credentialsInvalid = secrets.credentialsInvalid(account.id))
                    is Screen.Message -> shown.copy(inbox = shown.inbox.copy(entries = entries,
                        classifications = classifications, refreshing = false, error = error, credentialsInvalid = secrets.credentialsInvalid(account.id)))
                    else -> shown
                }
            }
        }
    }

    fun open(entry: InboxEntry) {
        val inbox = mutableScreen.value as? Screen.Inbox ?: return
        if (inbox.refreshing) return
        if (inbox.demo) {
            mutableScreen.value = Screen.Message(inbox, entry, demoMessages[entry.id]?.body, loading = false)
            return
        }
        val current = store ?: return
        mutableScreen.value = Screen.Message(inbox, entry)
        messageJob?.cancel()
        messageJob = viewModelScope.launch {
            try {
                val cached = withContext(Dispatchers.IO) { current.body(entry.id) }
                if (cached != null) {
                    applyBody(entry, cached)
                    return@launch
                }
                val account = inbox.account
                val body = MailBackend.syncLock.withLock {
                    MailBackend.withLogin(getApplication(), account.id) { password ->
                        transport.fetchBody(account.toConfig(), password, entry.uidValidity, entry.uid)
                    }
                }
                withContext(Dispatchers.IO) {
                    current.saveBody(entry.id, body, System.currentTimeMillis() / 1000)
                }
                applyBody(entry, body)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                updateMessage(entry) { it.copy(loading = false, error = describe(error)) }
            }
        }
    }

    fun closeMessage() {
        val message = mutableScreen.value as? Screen.Message ?: return
        messageJob?.cancel()
        messageJob = null
        mutableScreen.value = message.inbox
    }

    fun reenterPassword(password: String) {
        val inbox = mutableScreen.value as? Screen.Inbox ?: return
        if (inbox.demo || inbox.refreshing || password.isEmpty()) return
        viewModelScope.launch {
            MailBackend.syncLock.withLock {
                withContext(Dispatchers.IO) { secrets.savePassword(inbox.account.id, password) }
            }
            mutableScreen.value = inbox.copy(credentialsInvalid = false, error = null)
            val live = LiveMode.state.value
            if (live.accountId == inbox.account.id && live.phase == LivePhase.NeedsAttention) {
                LiveMode.enable(getApplication(), inbox.account.id)
            }
            refresh()
        }
    }

    fun removeAccount() {
        val inbox = mutableScreen.value as? Screen.Inbox ?: return
        if (inbox.demo) {
            demoMessages = emptyMap()
            mutableScreen.value = Screen.Setup()
            return
        }
        if (inbox.refreshing) return
        val current = store ?: return
        mutableScreen.value = Screen.Setup(busy = true)
        viewModelScope.launch {
            try {
                LiveMode.disable(getApplication(), inbox.account.id)
                SyncScheduler.cancel(getApplication())
                MailBackend.syncLock.withLock {
                    withContext(Dispatchers.IO) {
                        current.deleteAccount(inbox.account.id)
                        secrets.deletePassword(inbox.account.id)
                    }
                }
                mutableScreen.value = Screen.Setup()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                mutableScreen.value = inbox.copy(error = describe(error))
            }
        }
    }

    private suspend fun showInbox(account: StoredAccount, refresh: Boolean) {
        val current = store ?: return
        // Zuerst der gespeicherte Stand – das funktioniert auch offline.
        val (entries, classifications) = withContext(Dispatchers.IO) { loadInbox(current, account.id) }
        mutableScreen.value = Screen.Inbox(account, entries, classifications = classifications,
            credentialsInvalid = secrets.credentialsInvalid(account.id))
        if (refresh) refresh()
    }

    private fun loadInbox(current: InboxStore, accountId: String): Pair<List<InboxEntry>, Map<String, MailClassification>> {
        val entries = current.inbox(accountId, INBOX_LIMIT)
        val version = classificationRulesVersion
        val classifications = entries.mapNotNull { entry ->
            current.getOrClassify(entry.id, version) { header, body ->
                classifyMail(header.senderAddress, header.subject, body, header.signals)
            }?.let { entry.id to it }
        }.toMap()
        return entries to classifications
    }

    private suspend fun applyBody(entry: InboxEntry, body: MailBody) {
        val current = store ?: return
        val classification = withContext(Dispatchers.IO) {
            current.getOrClassify(entry.id, classificationRulesVersion) { header, content ->
                classifyMail(header.senderAddress, header.subject, content, header.signals)
            }
        } ?: return
        mutableScreen.update { shown ->
            when (shown) {
                is Screen.Message -> {
                    val updated = shown.inbox.copy(classifications = shown.inbox.classifications + (entry.id to classification))
                    if (shown.entry.id == entry.id) shown.copy(inbox = updated, body = body, loading = false)
                    else shown.copy(inbox = updated)
                }
                is Screen.Inbox -> if (shown.entries.any { it.id == entry.id }) {
                    shown.copy(classifications = shown.classifications + (entry.id to classification))
                } else shown
                else -> shown
            }
        }
    }

    private fun updateMessage(entry: InboxEntry, change: (Screen.Message) -> Screen.Message) {
        mutableScreen.update { shown ->
            if (shown is Screen.Message && shown.entry.id == entry.id) change(shown) else shown
        }
    }

    private fun describe(error: Exception): String =
        (error as? MailTransportException)?.kind?.userMessage ?: MailErrorKind.UNKNOWN.userMessage

    private fun StoredAccount.toConfig() = ImapAccountConfig(host, port, username)

    // The store is process-wide (MailBackend) and shared with the background sync: don't close it here.

    private companion object {
        const val INBOX_LIMIT = MailBackend.INBOX_LIMIT
    }
}
