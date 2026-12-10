package ch.emailrethink.android

import android.content.Context
import ch.emailrethink.android.MailBackend.toConfig
import ch.emailrethink.classify.MailClassification
import ch.emailrethink.classify.classificationRulesVersion
import ch.emailrethink.classify.classifyMail
import ch.emailrethink.store.InboxEntry
import ch.emailrethink.transport.MailErrorKind
import ch.emailrethink.transport.MailTransportException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Result of one background sync run. */
sealed interface SyncOutcome {
    /** No account set up (or demo only): nothing to do, stop scheduling. */
    data object NoAccount : SyncOutcome
    data class Synced(val fresh: List<Pair<InboxEntry, MailClassification>>) : SyncOutcome
    /** Worth retrying later (network, server, timeout). */
    data class Transient(val kind: MailErrorKind) : SyncOutcome
    /** Needs the person (wrong password, certificate): don't hammer the server. */
    data class NeedsAttention(val kind: MailErrorKind) : SyncOutcome
}

object InboxSync {
    /**
     * Fetches the inbox once and returns unread messages that were not stored
     * before this run. The very first sync of an account reports nothing, so
     * setting up an account never fires a burst of notifications.
     */
    suspend fun run(context: Context): SyncOutcome {
        val store = MailBackend.store(context)
        val secrets = SecretStore(context.applicationContext)
        val account = withContext(Dispatchers.IO) { store.account() } ?: return SyncOutcome.NoAccount
        val password = secrets.password(account.id) ?: return SyncOutcome.NoAccount

        val fresh = try {
            MailBackend.syncLock.withLock {
                val before = withContext(Dispatchers.IO) {
                    store.inbox(account.id, MailBackend.INBOX_LIMIT).mapTo(HashSet()) { it.id }
                }
                val snapshot = MailBackend.transport.fetchInbox(account.toConfig(), password, MailBackend.INBOX_LIMIT)
                val after = withContext(Dispatchers.IO) {
                    store.applySnapshot(account.id, snapshot)
                    store.inbox(account.id, MailBackend.INBOX_LIMIT)
                }
                if (before.isEmpty()) emptyList() else after.filter { it.id !in before && !it.seen }
            }
        } catch (error: MailTransportException) {
            return if (error.kind in NEEDS_PERSON) SyncOutcome.NeedsAttention(error.kind) else SyncOutcome.Transient(error.kind)
        }
        MailBackend.notifyChanged(account.id)

        // Uses the stored classification cache; header signals (List-Unsubscribe,
        // Auto-Submitted, attachment names) are available without fetching bodies.
        val version = classificationRulesVersion
        val classified = withContext(Dispatchers.IO) {
            fresh.mapNotNull { entry ->
                store.getOrClassify(entry.id, version) { header, body ->
                    classifyMail(header.senderAddress, header.subject, body, header.signals)
                }?.let { entry to it }
            }
        }
        return SyncOutcome.Synced(classified)
    }

    private val NEEDS_PERSON = setOf(
        MailErrorKind.INVALID_INPUT,
        MailErrorKind.PLAINTEXT_PORT_REJECTED,
        MailErrorKind.AUTHENTICATION_FAILED,
        MailErrorKind.TLS_CERTIFICATE_UNTRUSTED,
        MailErrorKind.TLS_CERTIFICATE_EXPIRED,
        MailErrorKind.TLS_HOSTNAME_MISMATCH,
        MailErrorKind.TLS_FAILED,
    )
}
