# Email-Rethink-App

Native E-Mail-App für iPhone und Android, die das Postfach automatisch abarbeitet: Newsletter sammeln und entsorgen, Rechnungen erkennen und nach Rechnungssteller archivieren, Tickets ins Wallet, Codes zum Kopieren – und nur das Wichtige auf die **Pole Position**. Mit KI-Antwortassistent, neuer Verlaufsdarstellung und automatischer Verschlüsselung (OpenPGP/Autocrypt, S/MIME). Ohne eigenen Server.

## Dokumentation

- [Aktueller Stand](docs/STATUS.md)
- [Spezifikation](docs/SPEZIFIKATION.md)
- [Offene Punkte](docs/OFFENE-PUNKTE.md)
- [Architekturentscheidungen (ADR)](docs/adr/)
- [Standards-Referenz](docs/STANDARDS.md)
- [Brainstorming Verlaufsdarstellung](docs/konzepte/VERLAUF-BRAINSTORM.md)
- [Darstellung pro Mail-Typ](docs/konzepte/DARSTELLUNG-PRO-TYP.md)

## Eckdaten

- Kotlin Multiplatform + SwiftUI + Jetpack Compose
- IMAP/SMTP, Gmail API, Microsoft Graph, JMAP
- On-Device-KI, Cloud-KI nur per Opt-in
- Kein Hersteller-Server

## Desktop und Android – Entwicklungsversion

Die Oberflächen orientieren sich an den [Mockups pro Mail-Typ](docs/konzepte/DARSTELLUNG-PRO-TYP.md).
Beide Clients zeigen Pole Position, alle Nachrichten, typbezogene Ablagen, Suchfeld,
eine Mailansicht mit „Warum hier?“, explizite Rechnungs-/Vertrags-/Buchungsdaten
und Code-Karten. Ein Offline-Demo-Postfach mit sieben synthetischen Nachrichten
ist ohne Konto im Desktop-Client und in Android-Debug-Builds verfügbar.

Voraussetzungen: JDK 17 und die im Rust-Toolchain-File fixierte Rust-Version.
Für Android zusätzlich Bash, Android SDK 35, NDK 27.3.13750724 und cargo-ndk 3.5.4.
Unter Windows ist `gradlew.bat` der Einstieg für den Desktop-Build.

```sh
# Desktop auf dem jeweiligen Host bauen und starten
./gradlew :desktopApp:run
# Paket mit Startskripten und Host-Rust-Bibliothek (JDK 17 auf dem Zielgerät)
./gradlew :desktopApp:distZip
# Desktop-Integrationstest der tatsächlichen UniFFI-Bindings
./gradlew :shared:core-classify:jvmTest :desktopApp:run --args=--smoke-test
# Android-APK
./gradlew :androidApp:assembleDebug
```

Desktop startet im Demo-Modus. „Konto verbinden“ öffnet eine manuelle,
TLS-validierte IMAP-Verbindung. Maildaten und Passwort bleiben für die Dauer der
Sitzung im Arbeitsspeicher. Eine persistente Desktop-Datenbank benötigt einen
verifizierten verschlüsselten Treiber und eine sichere Schlüsselablage.
Android verwendet weiterhin den SQLCipher-/Keystore-Pfad für echte Konten.

Die Klassifikation verwendet lokale Rust-Regeln auf Absender und Betreff,
List-Unsubscribe, List-ID, Precedence, Auto-Submitted, Anhangsnamen aus
BODYSTRUCTURE und dem bereits geladenen Nachrichtentext. Android speichert
die Klassifikation verschlüsselt und berechnet sie nur bei veränderten Signalen
oder einer neuen Regelversion erneut. Alle Nachrichten bleiben in
„Alle Nachrichten“ sichtbar. Für Rechnungen und Verträge werden ausdrücklich
beschriftete Textfelder angezeigt; der volle Mailtext bleibt darunter sichtbar.
Die Code-Karte verwendet eine konservative Gültigkeitsprüfung (Android markiert
die Zwischenablage sensitiv). Automatisches Löschen, Versand, OAuth,
Wallet/Banking-Integration und KI sind spätere Schritte.

Android synchronisiert periodisch via WorkManager. Über **Live** lässt sich
zusätzlich IMAP IDLE einschalten (standardmässig aus); der normale Sync bleibt
aktiv. Desktop nutzt IDLE nach erfolgreicher Kontoanmeldung bis zum Schliessen
des Fensters oder Wechsel zum Demo-Modus. Die Zustellung erfolgt direkt über den
Mailserver, ohne zusätzlichen Push-Server.
