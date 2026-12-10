package ch.emailrethink.transport

/** First rule-based view of the mailbox, independent of the platform UI. */
enum class MailCategory(val label: String, val section: String, val hint: String) {
    IMPORTANT("Wichtig", "Korrespondenz", "Gespräch"),
    INVOICE("Rechnung", "Rechnungen", "Beleg"),
    CONTRACT("Vertrag", "Verträge", "Akte"),
    TICKET("Ticket", "Tickets", "Buchung"),
    CODE("Code", "Codes", "Authentifizierung"),
    NEWSLETTER("Newsletter", "Kiosk", "Ausgabe"),
    SYSTEM("Systemmail", "Status", "Anzeigetafel");

    companion object {
        fun fromLabel(label: String) = entries.firstOrNull { it.label == label } ?: IMPORTANT
    }
}

data class MailClassification(
    val category: MailCategory,
    val reason: String,
    val extractedCode: String? = null,
) {
    // Until deadlines and confidence are supported, never hide uncertain or
    // potentially security-relevant items from the priority view.
    val onPole: Boolean
        get() = category != MailCategory.NEWSLETTER && category != MailCategory.CONTRACT
}

enum class MailboxSection(val title: String, val category: MailCategory? = null) {
    POLE("Pole Position"),
    ALL("Alle Nachrichten"),
    IMPORTANT("Korrespondenz", MailCategory.IMPORTANT),
    INVOICES("Rechnungen", MailCategory.INVOICE),
    CONTRACTS("Verträge", MailCategory.CONTRACT),
    TICKETS("Tickets", MailCategory.TICKET),
    CODES("Codes", MailCategory.CODE),
    NEWSLETTERS("Kiosk", MailCategory.NEWSLETTER),
    SYSTEM("Status", MailCategory.SYSTEM);

    fun includes(classification: MailClassification): Boolean = when (this) {
        POLE -> classification.onPole
        ALL -> true
        else -> classification.category == category
    }
}

data class DemoMessage(val header: MailHeader, val body: MailBody)

/** Synthetic examples based on the repository's EML fixtures and type mockups. */
fun demoMailbox(now: Long): List<DemoMessage> {
    fun mail(uid: Long, sender: String, address: String, subject: String, text: String) =
        DemoMessage(
            MailHeader(uid, sender, address, subject, now - (7 - uid) * 60, null, false),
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
            "Newsletter: Die Highlights der Woche.\nAbmelden jederzeit möglich."),
        mail(1, "CI Server", "noreply@ci.example", "Build #421 fehlgeschlagen",
            "Der Build auf main ist fehlgeschlagen. Bitte prüfen."),
    )
}

/** Conservative copy window; an explicit shorter validity in the body wins. */
fun codeIsCurrent(receivedAt: Long, text: String?, now: Long): Boolean {
    val minutes = Regex("""(?i)(\d{1,3})\s*(?:minuten|minutes|min\b)""")
        .findAll(text.orEmpty().take(250_000)).mapNotNull { it.groupValues[1].toLongOrNull() }
        .minOrNull()?.coerceIn(0, 15) ?: 15L
    return receivedAt > 0 && now >= receivedAt && now - receivedAt < minutes * 60
}

data class MailFact(val label: String, val value: String)

/** Displays only explicitly present facts; no inferred deadlines or payment state. */
fun mailFacts(category: MailCategory, body: String?): List<MailFact> {
    val lines = body.orEmpty().take(250_000).lineSequence().map(String::trim).filter(String::isNotEmpty).toList()
    fun field(vararg labels: String): String? = lines.firstNotNullOfOrNull { line ->
        labels.firstNotNullOfOrNull { label ->
            if (line.startsWith("$label:", ignoreCase = true)) {
                line.substringAfter(':').trim().take(160).takeIf(String::isNotEmpty)
            } else null
        }
    }
    fun fact(label: String, value: String?) = value?.let { MailFact(label, it) }

    return when (category) {
        MailCategory.INVOICE -> listOfNotNull(
            fact("Betrag", field("Betrag", "Amount", "Total")),
            fact("Fälligkeit", field("Fällig am", "Fälligkeit", "Due date")),
        )
        MailCategory.CONTRACT -> listOfNotNull(
            fact("Laufzeit", field("Laufzeit", "Term")),
            fact("Kündigungsfrist", field("Kündigungsfrist", "Notice period")),
        )
        MailCategory.TICKET -> listOfNotNull(
            fact("Buchung", field("Buchungsnummer", "Booking reference")),
            fact("Datum", field("Datum", "Date")),
            fact("Sitz", field("Sitz", "Seat")),
        )
        else -> emptyList()
    }
}
