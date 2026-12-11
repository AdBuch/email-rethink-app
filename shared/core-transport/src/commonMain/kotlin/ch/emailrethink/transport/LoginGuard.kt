package ch.emailrethink.transport

/** Persistenz und Benachrichtigung werden vom jeweiligen Kontospeicher bereitgestellt. */
class LoginGuard(
    private val isInvalid: () -> Boolean,
    private val invalidate: () -> Unit,
) {
    suspend fun <T> run(operation: suspend () -> T): T {
        if (isInvalid()) throw MailTransportException(MailErrorKind.AUTHENTICATION_FAILED)
        try {
            return operation()
        } catch (error: MailTransportException) {
            if (error.kind == MailErrorKind.AUTHENTICATION_FAILED) invalidate()
            throw error
        }
    }
}
