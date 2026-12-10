package ch.emailrethink.transport

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ProviderPresetsTest {
    @Test
    fun knownDomainsResolveCaseInsensitively() {
        assertEquals("imap.gmail.com", providerPreset("Adrian@GMail.com ")?.host)
        assertEquals("imap.gmail.com", providerPreset("a@googlemail.com")?.host)
        assertEquals("imap.gmx.net", providerPreset("a@gmx.ch")?.host)
        assertEquals("imap.gmx.com", providerPreset("a@gmx.com")?.host)
        assertEquals(993, providerPreset("a@gmx.de")?.port)
    }

    @Test
    fun unknownOrIncompleteAddressesHaveNoPreset() {
        assertNull(providerPreset("a@example.org"))
        assertNull(providerPreset("gmail.com"))
        assertNull(providerPreset(""))
        assertNull(providerPreset("a@sub.gmail.com"))
    }
}
