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
    data class Synced(
        val fresh: List<Pair<InboxEntry, MailClassification>>,
        val connection: ch.emailrethink.transport.LiveInboxConnection? = null,
    ) : SyncOutcome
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
    suspend fun run(context: Context, expectedAccountId: String? = null, live: Boolean = false): SyncOutcome {
        val store = MailBackend.store(context)
        // Account/password are read under the same lock as setup/removal. A
        // stale IDLE callback must never sync a different or deleted account.
        var connection: ch.emailrethink.transport.LiveInboxConnection? = null
        val synced = try {
            MailBackend.syncLock.withLock {
                val account = withContext(Dispatchers.IO) { store.account() } ?: return SyncOutcome.NoAccount
                if (expectedAccountId != null && account.id != expectedAccountId) return SyncOutcome.NoAccount
                val (known, before) = withContext(Dispatchers.IO) {
                    store.hasInboxSnapshot(account.id) to store.inbox(account.id, MailBackend.INBOX_LIMIT).mapTo(HashSet()) { it.id }
                }
                val structures = withContext(Dispatchers.IO) { store.knownBodyStructures(account.id) }
                val snapshot = MailBackend.withLogin(context, account.id) { password ->
                    if (live) {
                        MailBackend.transport.openLiveInbox(account.toConfig(), password, MailBackend.INBOX_LIMIT, structures)
                            .also { connection = it }.snapshot
                    } else MailBackend.transport.fetchInbox(account.toConfig(), password, MailBackend.INBOX_LIMIT, structures)
                }
                val fresh = withContext(Dispatchers.IO) {
                    store.applySnapshot(account.id, snapshot)
                    if (!known) emptyList()
                    else store.inbox(account.id, MailBackend.INBOX_LIMIT).filter { it.id !in before && !it.seen }
                }
                val version = classificationRulesVersion
                val classified = withContext(Dispatchers.IO) {
                    fresh.mapNotNull { entry ->
                        store.getOrClassify(entry.id, version) { header, body ->
                            classifyMail(header.senderAddress, header.subject, body, header.signals)
                        }?.let { entry to it }
                    }
                }
                account.id to classified
            }
        } catch (error: MailTransportException) {
            connection?.close()
            return if (requiresAttention(error.kind)) SyncOutcome.NeedsAttention(error.kind) else SyncOutcome.Transient(error.kind)
        } catch (error: Exception) {
            connection?.close()
            throw error
        }
        MailBackend.notifyChanged(synced.first)
        return SyncOutcome.Synced(synced.second, connection)
    }

    internal fun requiresAttention(kind: MailErrorKind) = kind.requiresAttention
}
