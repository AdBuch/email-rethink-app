package ch.emailrethink.transport

import ch.emailrethink.transport.rust.HeaderSignals as RustHeaderSignals
import ch.emailrethink.transport.rust.ImapAccount
import ch.emailrethink.transport.rust.MailException
import ch.emailrethink.transport.rust.classifyMessage as rustClassifyMessage
import ch.emailrethink.transport.rust.fetchBody as rustFetchBody
import ch.emailrethink.transport.rust.fetchInbox as rustFetchInbox

/** JVM-Adapter für Android und Desktop: delegiert an den gemeinsamen Rust-Kern (UniFFI, ADR-006). */
class RustMailTransport : MailTransport {
    override suspend fun fetchInbox(account: ImapAccountConfig, secret: String, limit: Int): InboxSnapshot =
        translatingErrors {
            val snapshot = rustFetchInbox(account.toRust(), secret, limit.toUInt())
            InboxSnapshot(
                uidValidity = snapshot.uidValidity.toLong(),
                folders = snapshot.folders,
                headers = snapshot.headers.map {
                    MailHeader(
                        uid = it.uid.toLong(),
                        senderName = it.senderName,
                        senderAddress = it.senderAddress,
                        subject = it.subject,
                        internalDateEpochSeconds = it.internalDateEpochSeconds,
                        messageId = it.messageId,
                        seen = it.seen,
                        signals = HeaderSignals(
                            it.signals.listUnsubscribe, it.signals.listId, it.signals.precedence,
                            it.signals.autoSubmitted, it.signals.attachmentNames,
                        ),
                    )
                },
            )
        }

    override suspend fun fetchBody(account: ImapAccountConfig, secret: String, uidValidity: Long, uid: Long): MailBody =
        translatingErrors {
            val body = rustFetchBody(account.toRust(), secret, uidValidity.toUInt(), uid.toUInt())
            MailBody(text = body.text, html = body.html)
        }

    private fun ImapAccountConfig.toRust(): ImapAccount {
        if (port !in 1..65535) throw MailTransportException(MailErrorKind.INVALID_INPUT)
        return ImapAccount(host = host, port = port.toUShort(), username = username)
    }

    private inline fun <T> translatingErrors(block: () -> T): T =
        try {
            block()
        } catch (error: MailException) {
            throw MailTransportException(MailErrorKind.fromRustName(error::class.simpleName))
        }
}

/** Classifies the available header and optional decoded body locally. */
fun classifyMail(sender: String?, subject: String?, body: MailBody?, signals: HeaderSignals = HeaderSignals()): MailClassification {
    val result = rustClassifyMessage(sender, subject, body?.text?.take(250_000), RustHeaderSignals(
        signals.listUnsubscribe, signals.listId, signals.precedence, signals.autoSubmitted, signals.attachmentNames,
    ))
    return MailClassification(
        MailCategory.fromLabel(result.category),
        result.reason,
        result.extractedCode,
    )
}
