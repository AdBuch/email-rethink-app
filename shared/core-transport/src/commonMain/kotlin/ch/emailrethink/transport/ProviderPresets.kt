package ch.emailrethink.transport

/** Known IMAP settings for the first supported providers (Gmail, GMX). */
data class ProviderPreset(
    val name: String,
    val host: String,
    val port: Int,
    /** What the person has to do at the provider before the app can log in. */
    val hint: String,
)

private val gmail = ProviderPreset(
    "Gmail", "imap.gmail.com", 993,
    "Gmail: Im Google-Konto die Bestätigung in zwei Schritten aktivieren und ein App-Passwort erstellen. " +
        "Dieses App-Passwort hier eintragen. Die Anmeldung mit Google (OAuth) folgt.",
)

private const val GMX_HINT =
    "GMX: In den E-Mail-Einstellungen von GMX den Zugriff per POP3/IMAP erlauben. " +
        "Mit Zwei-Faktor-Authentifizierung ein anwendungsspezifisches Passwort verwenden."

private val gmxEurope = ProviderPreset("GMX", "imap.gmx.net", 993, GMX_HINT)
private val gmxInternational = ProviderPreset("GMX", "imap.gmx.com", 993, GMX_HINT)

private val presetsByDomain = mapOf(
    "gmail.com" to gmail,
    "googlemail.com" to gmail,
    "gmx.ch" to gmxEurope,
    "gmx.net" to gmxEurope,
    "gmx.de" to gmxEurope,
    "gmx.at" to gmxEurope,
    "gmx.com" to gmxInternational,
    "gmx.us" to gmxInternational,
    "gmx.co.uk" to gmxInternational,
    "gmx.fr" to gmxInternational,
    "gmx.es" to gmxInternational,
)

/** Preset for the address's domain, or null for unknown providers (manual setup). */
fun providerPreset(email: String): ProviderPreset? {
    val domain = email.trim().substringAfterLast('@', "").lowercase()
    return presetsByDomain[domain]
}
