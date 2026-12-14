package ch.emailrethink.transport

import kotlin.coroutines.cancellation.CancellationException

/** Verbindungsdaten eines IMAP-Kontos. Das Passwort gehört bewusst nicht dazu. */
data class ImapAccountConfig(val host: String, val port: Int, val username: String)

enum class SenderAuth { Pass, Fail, Unknown }

enum class BodyStructureState { Pending, Loaded, Unavailable }

/** Pending entries are included only after the retry allowance is exhausted. */
data class KnownBodyStructure(val uid: Long, val state: BodyStructureState, val attachmentNames: List<String>)
data class KnownBodyStructures(val uidValidity: Long, val entries: List<KnownBodyStructure>)

data class HeaderSignals(
    val listUnsubscribe: String? = null,
    val listId: String? = null,
    val precedence: String? = null,
    val autoSubmitted: String? = null,
    val attachmentNames: List<String> = emptyList(),
    val senderAuth: SenderAuth = SenderAuth.Unknown,
    val headerUnreadable: Boolean = false,
)

data class MailHeader(
    val uid: Long,
    val senderName: String?,
    val senderAddress: String?,
    val subject: String?,
    /** INTERNALDATE als Unix-Zeit in Sekunden; 0 = unbekannt. */
    val internalDateEpochSeconds: Long,
    val messageId: String?,
    val seen: Boolean,
    val signals: HeaderSignals = HeaderSignals(),
    val bodyStructureState: BodyStructureState = BodyStructureState.Pending,
)

/** Momentaufnahme des Posteingangs; [headers] neueste zuerst. */
data class InboxSnapshot(
    val uidValidity: Long,
    val folders: List<String>,
    val headers: List<MailHeader>,
) {
    fun knownBodyStructures() = KnownBodyStructures(uidValidity, headers
        .filter { it.bodyStructureState != BodyStructureState.Pending }
        .map { KnownBodyStructure(it.uid, it.bodyStructureState, it.signals.attachmentNames) })
}

enum class IdleOutcome { Changed, TimedOut, Unsupported }

const val DEFAULT_IDLE_WAIT_SECONDS = 9 * 60

data class MailBody(val text: String?, val html: String?)

class MailTransportException(val kind: MailErrorKind) : Exception(kind.name)

/**
 * Fachliche Grenze zum Mail-Transport (ADR-006). Zustandslos: jeder Aufruf baut
 * eine eigene TLS-Verbindung auf. Der gemeinsame Rust-Kern implementiert sie –
 * auf Android über [ch.emailrethink.transport] `RustMailTransport`, auf iOS über
 * die Swift-Bindings desselben Kerns.
 */
interface LiveInboxConnection {
    val snapshot: InboxSnapshot
    suspend fun waitForChange(maxWaitSeconds: Int = DEFAULT_IDLE_WAIT_SECONDS): IdleOutcome
    fun close()
}

interface MailTransport {
    suspend fun openLiveInbox(account: ImapAccountConfig, secret: String, limit: Int = 50, known: KnownBodyStructures? = null): LiveInboxConnection

    @Throws(MailTransportException::class, CancellationException::class)
    suspend fun fetchInbox(account: ImapAccountConfig, secret: String, limit: Int = 50, known: KnownBodyStructures? = null): InboxSnapshot

    @Throws(MailTransportException::class, CancellationException::class)
    suspend fun waitForInboxChange(account: ImapAccountConfig, secret: String, maxWaitSeconds: Int = DEFAULT_IDLE_WAIT_SECONDS): IdleOutcome

    @Throws(MailTransportException::class, CancellationException::class)
    suspend fun fetchBody(account: ImapAccountConfig, secret: String, uidValidity: Long, uid: Long): MailBody
}
