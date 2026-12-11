package ch.emailrethink.transport

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class LoginGuardTest {
    @Test
    fun noTransportCallAfterAuthenticationFailureUntilPasswordReplacement() = runBlocking {
        var invalid = false
        var calls = 0
        var notifications = 0
        fun guard() = LoginGuard({ invalid }) { invalid = true; notifications++ }
        assertFailsWith<MailTransportException> {
            guard().run { calls++; throw MailTransportException(MailErrorKind.AUTHENTICATION_FAILED) }
        }
        assertFailsWith<MailTransportException> { guard().run { calls++ } }
        assertEquals(1, calls)
        assertEquals(1, notifications)
        invalid = false
        guard().run { calls++ }
        assertEquals(2, calls)
    }
}
