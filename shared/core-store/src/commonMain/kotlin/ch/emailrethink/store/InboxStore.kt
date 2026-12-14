package ch.emailrethink.store

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import ch.emailrethink.store.db.MailDatabase
import ch.emailrethink.transport.InboxSnapshot
import ch.emailrethink.transport.BodyStructureState
import ch.emailrethink.transport.KnownBodyStructure
import ch.emailrethink.transport.KnownBodyStructures
import ch.emailrethink.transport.HeaderSignals
import ch.emailrethink.transport.SenderAuth
import ch.emailrethink.transport.MailBody
import ch.emailrethink.classify.MailCategory
import ch.emailrethink.classify.MailClassification

data class StoredAccount(
    val id: String,
    val email: String,
    val host: String,
    val port: Int,
    val username: String,
)

data class InboxEntry(
    val id: String,
    val uid: Long,
    val uidValidity: Long,
    val senderName: String?,
    val senderAddress: String?,
    val subject: String?,
    /** Unix-Zeit in Sekunden; 0 = unbekannt. */
    val receivedAtEpochSeconds: Long,
    val seen: Boolean,
    val signals: HeaderSignals = HeaderSignals(),
)

class DatabaseNotEncryptedException :
    IllegalStateException("Die Datenbank ist nicht mit SQLCipher verschlüsselt; Öffnen abgelehnt (ADR-007).")

/**
 * Zugriff auf die lokale, verschlüsselte Maildatenbank. Plattformunabhängig;
 * geöffnet wird sie über `MailDatabaseFactory` der jeweiligen Plattform.
 */
class InboxStore(private val database: MailDatabase, private val driver: SqlDriver) {
    private val queries get() = database.mailQueries

    /** v0.1 kennt genau ein Konto. */
    @Throws(Exception::class)
    fun account(): StoredAccount? =
        queries.selectAccounts().executeAsList().firstOrNull()?.let {
            StoredAccount(
                id = it.id,
                email = it.email,
                host = it.imap_host.orEmpty(),
                port = (it.imap_port ?: 993L).toInt(),
                username = it.username,
            )
        }

    @Throws(Exception::class)
    fun saveAccount(account: StoredAccount) {
        queries.upsertAccount(
            id = account.id,
            email = account.email,
            display_name = null,
            transport_kind = TRANSPORT_IMAP,
            imap_host = account.host,
            imap_port = account.port.toLong(),
            username = account.username,
        )
    }

    /** Löscht das Konto samt Ordnern, Nachrichten und Inhalten (Fremdschlüssel-Kaskade). */
    @Throws(Exception::class)
    fun deleteAccount(accountId: String) {
        queries.deleteAccount(accountId)
    }

    /**
     * Übernimmt eine Momentaufnahme des Posteingangs.
     * - Geänderte UIDVALIDITY: alle bisherigen Nachrichten des Ordners werden verworfen.
     * - Gleiche UIDVALIDITY: Nachrichten im abgerufenen UID-Bereich, die fehlen, wurden
     *   auf dem Server gelöscht und verschwinden lokal.
     */
    @Throws(Exception::class)
    fun applySnapshot(accountId: String, snapshot: InboxSnapshot) {
        val folderId = folderId(accountId)
        database.transaction {
            val known = queries.selectFolder(accountId, INBOX).executeAsOneOrNull()
            if (known != null && known.uid_validity != snapshot.uidValidity) {
                queries.deleteMessagesOfFolder(folderId)
            }
            queries.upsertFolder(
                id = folderId,
                account_id = accountId,
                remote_name = INBOX,
                display_name = "Posteingang",
                uid_validity = snapshot.uidValidity,
            )
            val uids = snapshot.headers.map { it.uid }
            if (uids.isEmpty()) {
                queries.deleteMessagesOfFolder(folderId)
            } else {
                queries.deleteVanishedMessages(folderId, uids.min(), uids)
            }
            snapshot.headers.forEach { header ->
                val id = messageId(accountId, snapshot.uidValidity, header.uid)
                val signals = header.signals
                val names = encodeAttachmentNames(signals.attachmentNames)
                val previous = queries.selectMessage(id).executeAsOneOrNull()
                if (previous != null && (
                        previous.sender_address != header.senderAddress || previous.subject != header.subject ||
                        previous.list_unsubscribe != signals.listUnsubscribe || previous.list_id != signals.listId ||
                        previous.precedence != signals.precedence || previous.auto_submitted != signals.autoSubmitted ||
                        previous.attachment_names != names || previous.sender_auth != signals.senderAuth.name ||
                        (previous.header_unreadable != 0L) != signals.headerUnreadable
                    )) {
                    queries.deleteClassification(id)
                }
                queries.upsertMessage(
                    id = id,
                    folder_id = folderId,
                    remote_uid = header.uid,
                    message_id_header = header.messageId,
                    sender = header.senderName,
                    sender_address = header.senderAddress,
                    subject = header.subject,
                    sent_at = null,
                    received_at = header.internalDateEpochSeconds.takeIf { it > 0 },
                    is_read = if (header.seen) 1L else 0L,
                    snippet = null,
                    list_unsubscribe = header.signals.listUnsubscribe,
                    list_id = header.signals.listId,
                    precedence = header.signals.precedence,
                    auto_submitted = header.signals.autoSubmitted,
                    attachment_names = names,
                    sender_auth = signals.senderAuth.name,
                    body_structure_state = header.bodyStructureState.name,
                    header_unreadable = if (signals.headerUnreadable) 1L else 0L,
                )
                if (header.bodyStructureState == BodyStructureState.Pending) {
                    queries.incrementStructureAttempts(id)
                }
            }
        }
    }

    /** Persist both positive and negative attachment metadata for this mailbox generation. */
    fun knownBodyStructures(accountId: String): KnownBodyStructures? {
        val validity = queries.selectFolder(accountId, INBOX).executeAsOneOrNull()?.uid_validity
            ?: return null
        val entries = queries.selectInbox(accountId, INBOX, 200L).executeAsList().mapNotNull { row ->
            val state = BodyStructureState.entries.firstOrNull { it.name == row.body_structure_state }
                ?: BodyStructureState.Pending
            if (state == BodyStructureState.Pending && row.body_structure_attempts < 3L) null
            else KnownBodyStructure(row.remote_uid, state, decodeAttachmentNames(row.attachment_names))
        }
        return KnownBodyStructures(validity, entries)
    }

    /** An empty but already synchronised inbox still has a snapshot. */
    fun hasInboxSnapshot(accountId: String): Boolean =
        queries.selectFolder(accountId, INBOX).executeAsOneOrNull() != null

    /** Posteingang aus der Datenbank (auch offline), neueste zuerst. */
    @Throws(Exception::class)
    fun inbox(accountId: String, limit: Int): List<InboxEntry> =
        queries.selectInbox(accountId, INBOX, limit.toLong()).executeAsList().map {
            InboxEntry(
                id = it.id,
                uid = it.remote_uid,
                uidValidity = it.uid_validity ?: 0L,
                senderName = it.sender,
                senderAddress = it.sender_address,
                subject = it.subject,
                receivedAtEpochSeconds = it.received_at ?: 0L,
                seen = it.is_read != 0L,
                signals = HeaderSignals(it.list_unsubscribe, it.list_id, it.precedence,
                    it.auto_submitted, decodeAttachmentNames(it.attachment_names), senderAuth(it.sender_auth), it.header_unreadable != 0L),
            )
        }

    @Throws(Exception::class)
    fun body(messageId: String): MailBody? =
        queries.selectBody(messageId).executeAsOneOrNull()?.let {
            MailBody(text = it.text_content, html = it.html_content)
        }

    /** Speichert den Inhalt; ohne Wirkung, wenn die Nachricht inzwischen entfernt wurde. */
    @Throws(Exception::class)
    fun saveBody(messageId: String, body: MailBody, nowEpochSeconds: Long) {
        database.transaction {
            if (queries.selectMessage(messageId).executeAsOneOrNull() != null) {
                if (queries.selectBody(messageId).executeAsOneOrNull()?.text_content != body.text) {
                    queries.deleteClassification(messageId)
                }
                queries.upsertBody(messageId, body.text, body.html, nowEpochSeconds)
            }
        }
    }

    /** Reuse the encrypted classification cache until the inputs or rule version change. */
    fun getOrClassify(
        messageId: String,
        rulesVersion: Long,
        classifier: (InboxEntry, MailBody?) -> MailClassification,
    ): MailClassification? = database.transactionWithResult {
        val cached = queries.selectClassification(messageId).executeAsOneOrNull()
        if (cached != null && cached.rules_version == rulesVersion) {
            val category = MailCategory.entries.firstOrNull { it.name == cached.category }
            if (category != null) {
                return@transactionWithResult MailClassification(
                    category, cached.reason, cached.extracted_code, cached.on_pole != 0L,
                )
            }
            queries.deleteClassification(messageId)
        }
        val row = queries.selectMessage(messageId).executeAsOneOrNull()
            ?: return@transactionWithResult null
        val entry = InboxEntry(
            row.id, row.remote_uid, row.uid_validity ?: 0L, row.sender, row.sender_address, row.subject,
            row.received_at ?: 0L, row.is_read != 0L,
            HeaderSignals(row.list_unsubscribe, row.list_id, row.precedence, row.auto_submitted,
                decodeAttachmentNames(row.attachment_names), senderAuth(row.sender_auth), row.header_unreadable != 0L),
        )
        val result = classifier(entry, body(messageId))
        queries.upsertClassification(
            messageId, result.category.name, result.reason, result.extractedCode,
            if (result.onPole) 1L else 0L, rulesVersion,
        )
        result
    }

    fun close() {
        driver.close()
    }

    companion object {
        const val INBOX = "INBOX"
        const val DATABASE_NAME = "mail.db"
        private const val TRANSPORT_IMAP = "imap"

        fun folderId(accountId: String): String = "$accountId:$INBOX"

        fun messageId(accountId: String, uidValidity: Long, uid: Long): String =
            "$accountId:$INBOX:$uidValidity:$uid"

        /**
         * Öffnen wird abgelehnt, wenn die Verbindung nicht von SQLCipher stammt.
         * Eine unverschlüsselte SQLite würde `PRAGMA key` stillschweigend ignorieren.
         */
        fun requireCipher(driver: SqlDriver) {
            // Normales SQLite kann das unbekannte PRAGMA mit einer SQLException
            // beantworten. Auch dieser Fall muss kontrolliert als unsicher gelten.
            val version = try {
                driver.executeQuery(
                    identifier = null,
                    sql = "PRAGMA cipher_version",
                    mapper = { cursor ->
                        QueryResult.Value(if (cursor.next().value) cursor.getString(0) else null)
                    },
                    parameters = 0,
                ).value
            } catch (_: Exception) {
                null
            }
            if (version.isNullOrBlank()) {
                driver.close()
                throw DatabaseNotEncryptedException()
            }
        }
    }
}

private fun senderAuth(value: String): SenderAuth = SenderAuth.entries.firstOrNull { it.name == value } ?: SenderAuth.Unknown

// Length prefixes preserve all filename characters, including delimiters and Unicode.
private fun encodeAttachmentNames(names: List<String>): String =
    names.distinct().sorted().joinToString("") { "${it.length}:$it" }

private fun decodeAttachmentNames(encoded: String): List<String> = buildList {
    var offset = 0
    while (offset < encoded.length) {
        val separator = encoded.indexOf(':', offset)
        require(separator >= offset)
        val length = encoded.substring(offset, separator).toInt()
        val start = separator + 1
        require(length in 0..(encoded.length - start))
        add(encoded.substring(start, start + length))
        offset = start + length
    }
}
