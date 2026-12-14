package ch.emailrethink.classify

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MailPresentationTest {
    @Test
    fun demoExercisesTheNativeClassifierAndEveryCategory() {
        val classified = demoMailbox(10_000).map {
            classifyMail(it.header.senderAddress, it.header.subject, it.body, it.header.signals)
        }
        assertEquals(MailCategory.entries.filter { it != MailCategory.UNREADABLE }.toSet(), classified.map { it.category }.toSet())
        assertEquals("482913", classified.first { it.category == MailCategory.CODE }.extractedCode)
        assertEquals(7, classified.count(MailboxSection.ALL::includes))
        assertEquals(1, classified.count(MailboxSection.NEWSLETTERS::includes))
        assertFalse(MailboxSection.POLE.includes(classified.first { it.category == MailCategory.NEWSLETTER }))
    }

    @Test
    fun unreadableHeaderIsVisibleButNeverOnPoleOrNotified() {
        val classification = classifyMail(null, "Nachricht nicht lesbar",
            ch.emailrethink.transport.MailBody("Ihr Code lautet 123456", null),
            ch.emailrethink.transport.HeaderSignals(headerUnreadable = true))
        assertEquals(MailCategory.UNREADABLE, classification.category)
        assertTrue(MailboxSection.ALL.includes(classification))
        assertFalse(MailboxSection.POLE.includes(classification))
        assertFalse(classification.notificationEligible)
        assertFalse(classification.copy(onPole = true).notificationEligible)
        assertEquals(null, classification.extractedCode)
    }

    @Test
    fun explicitShorterCodeValidityWinsAndUnknownDatesAreRejected() {
        assertTrue(codeIsCurrent(100, "Gültig für 2 Minuten.", 219))
        assertFalse(codeIsCurrent(100, "Gültig für 2 Minuten.", 220))
        assertFalse(codeIsCurrent(0, null, 10))
        assertFalse(codeIsCurrent(100, null, 1_000))
    }

    @Test
    fun onlyValiditySentencesSetCodeWindow() {
        assertTrue(codeIsCurrent(100, "Lesezeit 3 Min. Ihr Code ist 10 Minuten gültig.", 699))
        assertFalse(codeIsCurrent(100, "Lesezeit 3 Min. Ihr Code ist 10 Minuten gültig.", 700))
        assertTrue(codeIsCurrent(100, "Lesezeit 3 Min.", 999))
        assertFalse(codeIsCurrent(100, "The code expires in 2 minutes.", 220))
        assertTrue(codeIsCurrent(100, "Der Code läuft in 4 Minuten ab.", 339))
        assertFalse(codeIsCurrent(100, "Der Code läuft in 4 Minuten ab.", 340))
    }

    @Test
    fun invoiceFactsRequireExplicitValues() {
        assertEquals(listOf(MailFact("Betrag", "CHF 59.90"), MailFact("Fälligkeit", "05.12.2026")),
            mailFacts(MailCategory.INVOICE, "Betrag: CHF 59.90\nFällig am: 05.12.2026"))
        assertTrue(mailFacts(MailCategory.INVOICE, "Eine neue Rechnung liegt vor.").isEmpty())
    }
}
