# Email-Rethink – Implementierungsstand

Stand 13.12.2026 · Entwicklungsversion nach Phase-0-PR #1, Desktop/Android PR #2,
Hintergrund-Sync PR #3, IMAP IDLE, Security-Hardening (PR #6) und Security-Follow-ups (R1–R3, PR #19) und Fallback-Budget/koordinierte Updates (F1/F2, B1–B5).

## Implementiert

| Bereich | Stand |
| --- | --- |
| Rust/UniFFI | Implizites IMAPS, TLS-/Hostname-Prüfung, UID/UIDVALIDITY, Header-FETCH inkl. Authentication-Results, Panikisolation pro Header, separat begrenzte BODYSTRUCTURE mit UID-Fallback, Klassifizierungssignale, begrenzter Body-Abruf; GreenMail-Integrationstests. |
| Klassifizierung | Regelversion 5, gemeinsame typisierte Kategorien und Pole Position, Code-Erkennung, ausgewählte Fakten, Golden-Korpus. |
| Android | Native Compose-Inbox, manuelle Gmail-/GMX-Vorlagen (Passwort/App-Passwort), verschlüsselte SQLDelight-/SQLCipher-Datenbank mit Keystore und Klassifikationscache, Offline-Inbox, lokale Benachrichtigungen. |
| Android Sync | WorkManager (15-Minuten-Intervall, vom Betriebssystem zeitlich disponiert) und optionaler Live-Modus über IMAP IDLE (Snapshot und IDLE im Normalfall auf derselben Verbindung; bei BODYSTRUCTURE-Fehler neu verbunden) mit specialUse, Netzüberwachung, Backoff und Status; direkter Mailserver-Zugriff. |
| Desktop | Swing-Client für Windows/Linux mit derselben Rust-Bibliothek, direkter IMAPS-Lesezugriff, Live-Thread während geöffneter Sitzung, Demo nur mit --demo; native Bibliothek aus der Distribution. Maildaten nur im Arbeitsspeicher. |
| Builds | Gradle-Wrapper-Validierung, Gradle-Cache, Cargo.lock, cargo-deny, gruppierte Dependabot-Wochenupdates, Rust-Checks, GreenMail, Android Debug/Release-Compile, Windows-/Linux-Pakete und JVM-/Store-Tests in CI. |

Die Entscheidung zu Android specialUse steht in [ADR-010](adr/ADR-010-IMAP-IDLE-FOREGROUND-SERVICE.md).
Nach einem Neustart versucht WorkManager, Live wieder zu starten. Wenn Android
den Hintergrundstart verweigert, läuft der periodische Sync weiter und Live
startet beim Öffnen der App. Das Android-Geräteverhalten ist separat abzunehmen.

## Sicherheit

Die Befunde und der Abnahmestand sind im [Sicherheitsreview Dezember 2026](security/SECURITY-REVIEW-2026-12.md) dokumentiert. GMX bleibt bis zur Verifikation der authserv-id auf Unknown. Code-, Rechnungs- und Sicherheitsmail-Hervorhebungen erfordern Pass. Gmail-DKIM ohne DMARC akzeptiert neben `header.d` auch die exakt ausgerichtete Domain-Identität `header.i=@From-Domain`. Unlesbare Header bleiben als Platzhalter ohne Signale erhalten. Bei fehlerhaftem BODYSTRUCTURE-Batch werden Anhangsnamen einzeln wiedergewonnen: höchstens drei Neuverbindungen und 15 Sekunden optionales BODYSTRUCTURE-Budget innerhalb des Gesamt-Timeouts; fehlerhafte Sitzungen werden verworfen. Geladene, fehlgeschlagene und budgetbedingt ausgelassene UIDs werden pro UIDVALIDITY gespeichert, sodass der nächste Sync nicht denselben Fallback wiederholt. Unlesbare Header haben einen eigenen Zustand ohne Pole Position oder Benachrichtigung. Android sperrt weitere Anmeldungen nach einem Authentifizierungsfehler bis zur Passworteingabe. Tests mit echten Konten und Screenshot-/Keystore-Abnahme am Gerät stehen aus.

## Koordinierte Abhängigkeiten

| Baustein | Version / Abnahme |
| --- | --- |
| Kotlin/KMP, Android, JVM und Compose-Plugin | 2.5.0, AGP 8.13.2, compileSdk 36; targetSdk 35 unverändert |
| WorkManager | 2.12.0, Worker-Logik unverändert |
| SQLDelight | 2.4.1 für Plugin, Runtime, alle Driver und SQLite-Dialekt; Migrationen ab Schema 1 bis 6 |
| UniFFI | 0.33.0, generierte Bindings; enge Lizenz-Ausnahme für target-lexicon |
| Dependabot | Eine wöchentliche Versionsupdate-Gruppe und höchstens ein offener Versionsupdate-PR pro Ökosystem; Sicherheitsupdates behalten ihre Sofortbehandlung |

## Noch offen

- Gmail-OAuth (Google-Cloud-Projekt, OAuth2/PKCE und XOAUTH2), dann Microsoft-OAuth.
- iOS-Xcode-Projekt, Kotlin/Native-/UniFFI-/SQLCipher-Integration, Keychain und
  macOS-CI mit iOS-Simulator.
- Geräte- und reale Provider-Abnahme (Gmail, GMX, Android-Neustart/Netzwechsel,
  Windows/Linux-GUI), Play-Console-Deklaration für specialUse.
- Persistenter verschlüsselter Desktop-Speicher, SMTP/Antworten, mehrere Konten,
  inkrementelle Synchronisation über den begrenzten Inbox-Snapshot hinaus.
- Automatische Aktionen mit Undo, KI, Wallet/Banking, weitere Verlaufsdarstellungen.
  Swing-vs.-Compose-Desktop und die Mockup-Optik bleiben Produktentscheidungen.

## Nächste Bauabschnitte

1. Gmail-OAuth mit einem dedizierten Google-Cloud-Projekt vorbereiten und end-to-end testen.
2. iOS-CI-Job auf macOS mit Simulator-Smoke-Test und verschlüsseltem Speicher.
3. Geräte- und Provider-Abnahme des Live-Modus, danach SMTP und weitere MVP-Aktionen.

## Abnahme des Live-Modus

- Desktop: Testkonto verbinden, zweite Session liefert eine Mail; Liste aktualisiert
  sich ohne Klick. Fenster schliessen bzw. Demo öffnen beendet die IDLE-Verbindung.
- Android: echtes Konto verbinden, Live über Einstellungen einschalten, App
  schliessen und Testmail senden. Neue Pole-Position-Mail löst lokale
  Benachrichtigung aus; Dienst zeigt eine ruhige dauerhafte Benachrichtigung.
- WLAN/Mobilfunk wechseln: alte IDLE-Future wird abgebrochen; erst mit Netzwerk
  wird erneut verbunden, bei Fehlern mit Backoff. Passwort-/Zertifikatsfehler
  pausieren den Live-Modus.
- Ohne IDLE-Capability oder nach Deaktivieren: WorkManager bleibt aktiv.
- Gerät neu starten: WorkManager-Wiederanlauf und gegebenenfalls Wiederaufnahme
  nach sichtbarem App-Start prüfen. Kein garantierter Start aus dem Hintergrund.
