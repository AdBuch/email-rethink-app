package ch.emailrethink.android

import android.content.Context
import ch.emailrethink.store.DatabaseNotEncryptedException
import ch.emailrethink.store.InboxStore
import ch.emailrethink.store.MailDatabaseFactory
import ch.emailrethink.store.StoredAccount
import ch.emailrethink.transport.ImapAccountConfig
import ch.emailrethink.transport.MailTransport
import ch.emailrethink.transport.RustMailTransport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Process-wide access to the encrypted store, shared by the UI and the
 * background sync. One connection per process; [syncLock] serialises every
 * IMAP sync so that a manual refresh and a scheduled run never overlap.
 */
object MailBackend {
    private val openLock = Mutex()
    val syncLock = Mutex()

    @Volatile
    private var store: InboxStore? = null

    val transport: MailTransport by lazy { RustMailTransport() }

    private val mutableChanges = MutableSharedFlow<String>(extraBufferCapacity = 1)

    /** Emits the account id after a background sync changed the stored inbox. */
    val changes: SharedFlow<String> = mutableChanges.asSharedFlow()

    fun notifyChanged(accountId: String) {
        mutableChanges.tryEmit(accountId)
    }

    suspend fun store(context: Context): InboxStore = openLock.withLock {
        store ?: withContext(Dispatchers.IO) { open(context.applicationContext) }.also { store = it }
    }

    /**
     * Opens the database with the Keystore key. If the key is lost (new device,
     * Keystore reset) the old file can no longer be read: it is deleted and the
     * app starts over with account setup – never with an unencrypted database (ADR-007).
     */
    private fun open(context: Context): InboxStore {
        val secrets = SecretStore(context)
        val key = secrets.databaseKey()
        if (key.created) MailDatabaseFactory.delete(context)
        return try {
            MailDatabaseFactory.open(context, key.bytes).also { it.account() }
        } catch (error: Exception) {
            if (error is DatabaseNotEncryptedException) throw error
            MailDatabaseFactory.delete(context)
            secrets.reset()
            MailDatabaseFactory.open(context, secrets.databaseKey().bytes)
        }
    }

    fun StoredAccount.toConfig() = ImapAccountConfig(host, port, username)

    /** Aufrufer halten syncLock während des Login-Versuchs. */
    suspend fun <T> withLogin(context: Context, accountId: String, operation: suspend (String) -> T): T {
        val secrets = SecretStore(context)
        return ch.emailrethink.transport.LoginGuard(
            { secrets.credentialsInvalid(accountId) },
            {
                if (secrets.markCredentialsInvalid(accountId)) {
                    MailNotifier.notifyAuthenticationFailed(context)
                    notifyChanged(accountId)
                }
            },
        ).run {
            operation(secrets.password(accountId)
                ?: throw ch.emailrethink.transport.MailTransportException(ch.emailrethink.transport.MailErrorKind.AUTHENTICATION_FAILED))
        }
    }

    const val INBOX_LIMIT = 50
}
