package ch.emailrethink.classify

import ch.emailrethink.transport.MailBody
import ch.emailrethink.transport.MailHeader

/** First rule-based view of the mailbox, independent of the platform UI. */
enum class MailCategory(val label: String, val section: String, val hint: String) {
    IMPORTANT("Wichtig", "Korrespondenz", "Gespräch"),
    INVOICE("Rechnung", "Rechnungen", "Beleg"),
    CONTRACT("Vertrag", "Verträge", "Akte"),
    TICKET("Ticket", "Tickets", "Buchung"),
    CODE("Code", "Codes", "Authentifizierung"),
    NEWSLETTER("Newsletter", "Kiosk", "Ausgabe"),
    SYSTEM("Systemmail", "Status", "Anzeigetafel"),
    UNREADABLE("Nicht lesbar", "Status", "Nachricht nicht lesbar"),
}

data class MailClassification(
    val category: MailCategory,
    val reason: String,
    val extractedCode: String? = null,
    val onPole: Boolean,
) {
    val notificationEligible: Boolean get() = onPole && category != MailCategory.UNREADABLE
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
        POLE -> classification.notificationEligible
        ALL -> true
        else -> classification.category == category
    }
}

data class DemoMessage(val header: MailHeader, val body: MailBody)

/** Conservative copy window; an explicit shorter validity in the body wins. */
fun codeIsCurrent(receivedAt: Long, text: String?, now: Long): Boolean {
    val validity = Regex("""\b(?:gültig|valid|expires|läuft\b.*\bab)\b""", RegexOption.IGNORE_CASE)
    val duration = Regex("""\b(\d{1,3})\s*(?:minuten|minutes|min)\b""", RegexOption.IGNORE_CASE)
    val minutes = text.orEmpty().take(250_000).split('.', '!', '?', '\r', '\n')
        .asSequence()
        .filter { validity.containsMatchIn(it) }
        .flatMap { duration.findAll(it) }
        .mapNotNull { it.groupValues[1].toLongOrNull() }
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
