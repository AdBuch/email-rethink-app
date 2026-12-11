package ch.emailrethink.classify

import ch.emailrethink.transport.MailHeader
import ch.emailrethink.transport.HeaderSignals
import ch.emailrethink.transport.MailBody

const val demoAvailable = true

/** Synthetic examples based on the repository's EML fixtures and type mockups. */
fun demoMailbox(now: Long): List<DemoMessage> {
    fun mail(uid: Long, sender: String, address: String, subject: String, text: String, signals: HeaderSignals = HeaderSignals()) =
        DemoMessage(
            MailHeader(uid, sender, address, subject, now - (7 - uid) * 60, null, false, signals.copy(senderAuth = ch.emailrethink.transport.SenderAuth.Pass)),
            MailBody(text, null),
        )

    return listOf(
        mail(7, "GitHub", "noreply@github.example", "Ihr Anmeldecode für GitHub",
            "Ihr Anmeldecode lautet 482913. Dieser Code ist 15 Minuten gültig."),
        mail(6, "Anna Beispiel", "anna@example.org", "Weekend planen?",
            "Hallo! Hast du Lust am Samstag wandern zu gehen?\nLiebe Grüsse, Anna"),
        mail(5, "Sunrise Rechnungen", "rechnung@sunrise.example", "Ihre Rechnung Nr. 2026-118",
            "Betrag: CHF 59.90\nFällig am: 05.12.2026"),
        mail(4, "Swiss", "info@swiss.example", "Buchungsbestätigung LX1234",
            "Ihre Buchungsbestätigung für den Flug LX1234.\nBuchungsnummer: ABC123"),
        mail(3, "Helsana", "kundendienst@versicherung.example", "Vertragsbestätigung",
            "Laufzeit: 12 Monate.\nKündigungsfrist: 3 Monate."),
        mail(2, "TechNews", "news@technews.example", "TechNews Weekly #87",
            "Newsletter: Die Highlights der Woche.\nAbmelden jederzeit möglich.", HeaderSignals(listUnsubscribe = "<mailto:leave@technews.example>")),
        mail(1, "CI Server", "noreply@ci.example", "Build #421 fehlgeschlagen",
            "Der Build auf main ist fehlgeschlagen. Bitte prüfen."),
    )
}
