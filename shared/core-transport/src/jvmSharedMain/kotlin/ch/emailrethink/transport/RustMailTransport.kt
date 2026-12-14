package ch.emailrethink.transport

import ch.emailrethink.transport.rust.KnownBodyStructure as RustKnownBodyStructure
import ch.emailrethink.transport.rust.KnownBodyStructures as RustKnownBodyStructures
import ch.emailrethink.transport.rust.BodyStructureState as RustBodyStructureState
import ch.emailrethink.transport.rust.ImapAccount
import ch.emailrethink.transport.rust.MailException
import ch.emailrethink.transport.rust.fetchBody as rustFetchBody
import ch.emailrethink.transport.rust.fetchInbox as rustFetchInbox
import ch.emailrethink.transport.rust.IdleOutcome as RustIdleOutcome
import ch.emailrethink.transport.rust.waitForInboxChange as rustWaitForInboxChange

/** JVM-Adapter für Android und Desktop: delegiert an den gemeinsamen Rust-Kern (UniFFI, ADR-006). */
class RustMailTransport : MailTransport {
    override suspend fun fetchInbox(account: ImapAccountConfig, secret: String, limit: Int, known: KnownBodyStructures?): InboxSnapshot =
        translatingErrors {
            val snapshot = rustFetchInbox(account.toRust(), secret, limit.toUInt(), known?.toRust())
            snapshot.toKotlin()
        }

    override suspend fun openLiveInbox(account: ImapAccountConfig, secret: String, limit: Int, known: KnownBodyStructures?): LiveInboxConnection =
        translatingErrors {
            val native = ch.emailrethink.transport.rust.openLiveInbox(account.toRust(), secret, limit.toUInt(), known?.toRust())
            try {
                val loaded = native.snapshot().toKotlin()
                object : LiveInboxConnection {
                    override val snapshot = loaded
                    override suspend fun waitForChange(maxWaitSeconds: Int): IdleOutcome = translatingErrors {
                        if (maxWaitSeconds <= 0) throw MailTransportException(MailErrorKind.INVALID_INPUT)
                        native.waitForChange(maxWaitSeconds.toUInt()).toKotlin()
                    }
                    override fun close() = native.destroy()
                }
            } catch (error: Exception) {
                native.destroy()
                throw error
            }
        }

    private fun ch.emailrethink.transport.rust.InboxSnapshot.toKotlin(): InboxSnapshot =
        InboxSnapshot(
                uidValidity = uidValidity.toLong(),
                folders = folders,
                headers = headers.map {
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
                            SenderAuth.entries.first { auth -> auth.name.equals(it.signals.senderAuth.name, ignoreCase = true) },
                            it.signals.headerUnreadable,
                        ),
                        bodyStructureState = BodyStructureState.entries.first { state -> state.name.equals(it.bodyStructureState.name, ignoreCase = true) },
                    )
                },
            )

    private fun KnownBodyStructures.toRust() = RustKnownBodyStructures(uidValidity.toUInt(),
        entries.map { entry ->
            RustKnownBodyStructure(entry.uid.toUInt(), RustBodyStructureState.entries.first {
                it.name.equals(entry.state.name, ignoreCase = true)
            }, entry.attachmentNames)
        })

    private fun RustIdleOutcome.toKotlin() = when (this) {
        RustIdleOutcome.CHANGED -> IdleOutcome.Changed
        RustIdleOutcome.TIMED_OUT -> IdleOutcome.TimedOut
        RustIdleOutcome.UNSUPPORTED -> IdleOutcome.Unsupported
    }

    override suspend fun waitForInboxChange(account: ImapAccountConfig, secret: String, maxWaitSeconds: Int): IdleOutcome =
        translatingErrors {
            if (maxWaitSeconds <= 0) throw MailTransportException(MailErrorKind.INVALID_INPUT)
            when (rustWaitForInboxChange(account.toRust(), secret, maxWaitSeconds.toUInt())) {
                RustIdleOutcome.CHANGED -> IdleOutcome.Changed
                RustIdleOutcome.TIMED_OUT -> IdleOutcome.TimedOut
                RustIdleOutcome.UNSUPPORTED -> IdleOutcome.Unsupported
            }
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
        } catch (_: ch.emailrethink.transport.rust.InternalException) {
            throw MailTransportException(MailErrorKind.MESSAGE_UNREADABLE)
        } catch (error: MailException) {
            throw MailTransportException(MailErrorKind.fromRustName(error::class.simpleName))
        }
}
