package ch.emailrethink.transport

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class TransportContractTest {
    @Test
    fun plaintextPortRejectedThroughNativeAdapter() = runBlocking {
        val error = assertFailsWith<MailTransportException> {
            RustMailTransport().fetchInbox(ImapAccountConfig("example.invalid", 143, "test"), "test")
        }
        assertEquals(MailErrorKind.PLAINTEXT_PORT_REJECTED, error.kind)
    }

    @Test
    fun idleUsesSameTlsPolicyAsFetch() = runBlocking {
        val error = assertFailsWith<MailTransportException> {
            RustMailTransport().waitForInboxChange(ImapAccountConfig("example.invalid", 143, "test"), "test")
        }
        assertEquals(MailErrorKind.PLAINTEXT_PORT_REJECTED, error.kind)
    }
}
