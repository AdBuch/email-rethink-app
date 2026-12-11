# Sicherheitsreview Dezember 2026

**Stand:** main nach PR #4 (`ec03e37`), 11.12.2026 · **Umfang:** Rust-Kern, Android-App, Desktop-Client, CI.
**Methode:** Code-Lesung entlang eines Bedrohungsmodells. Nichts davon wurde gegen echte Server ausgenutzt; die Befunde sind aus dem Code abgeleitet und sollen mit den genannten Tests belegt bzw. widerlegt werden.

## Bedrohungsmodell

| # | Angreifer | Kann | Wichtigstes Ziel |
|---|---|---|---|
| A1 | **Jeder, der eine Mail schickt** | Inhalt, MIME-Struktur, Header, Anzeigename frei wählen | Phishing (falsche Rechnung, falscher Code, falsche Sicherheitswarnung), App zum Absturz bringen |
| A2 | Netzwerk (WLAN, Mobilfunk) | Verkehr mitlesen/umleiten | Zugangsdaten, Mails |
| A3 | Andere Software auf dem Gerät/PC | Dateien ablegen, Benachrichtigungen lesen, Bildschirm aufnehmen | Codes, Passwort, Code-Ausführung im App-Prozess |
| A4 | Gerät in fremden Händen | gesperrtes Gerät ansehen, Backups ziehen | Codes, Mails |
| A5 | Lieferkette | kompromittierte Abhängigkeit/Action | alles |

A1 ist der wichtigste Angreifer: Die App hebt Mails automatisch hervor (Pole Position, Benachrichtigungen, „Teilen an Banking-App“). Jede automatische Hervorhebung ist auch ein Verstärker für Phishing.

## Was gut ist (beibehalten)

- Nur implizites TLS, Port 143 abgelehnt, Kette und Hostname immer geprüft; Test-CA nur hinter Feature `test-ca`.
- Eingaben vor jedem Netzwerkzugriff validiert (CR/LF im Passwort, Steuerzeichen im Benutzernamen).
- Passwort als `Zeroizing` im Rust-Kern; keine Logs mit Zugangsdaten gefunden.
- SQLCipher mit Keystore-Schlüssel, Ablehnung unverschlüsselter DB, kein Backup (`allowBackup=false`, `dataExtractionRules`), `usesCleartextTraffic=false`.
- WebView: kein JS, keine Netz-/Datei-/Content-Zugriffe, Ressourcen abgefangen, CSP, keine Navigation.
- Dienste/Receiver nicht exportiert, alle PendingIntents `FLAG_IMMUTABLE`, Boot-Receiver startet keinen Dienst.
- CI: Actions per SHA gepinnt, `--locked` für Cargo.

## Befunde

### 🔴 S1 – Absenderfälschung wird durch die Automatik verstärkt (A1)
**Wo:** `classify.rs` (Code, Rechnung, Sicherheitswarnung → `on_pole`), `MailNotifier`, Rechnungs-Stapel mit „Teilen an Banking-App“ (Spez.).
Absenderadresse und Anzeigename sind frei wählbar. Heute landet eine Mail „Sicherheitswarnung: neuer Login“ von *jeder* Domain auf der Pole Position (Golden-Fall `system-sicherheit`), eine gefälschte Rechnung mit Betrag ebenso, und eine gefälschte „Code“-Mail erzeugt eine Benachrichtigung. Gefälschte Rechnungen (geänderte IBAN/QR-Rechnung) sind der häufigste Betrug per Mail; die App macht das Bezahlen besonders bequem.
**Fix:**
1. Rust: `Authentication-Results` per `BODY.PEEK[HEADER.FIELDS (...)]` mitlesen. **Nur den obersten Header werten, dessen authserv-id zum Provider passt** (Gmail: `mx.google.com`; GMX: authserv-id per Testmail ermitteln und als Konstante hinterlegen; unbekannter Provider → „unbekannt“). Weiter unten stehende Header kann der Absender selbst einfügen. Ergebnis als `SenderAuth { Pass, Fail, Unknown }` aus `dmarc=` (ersatzweise `dkim=pass` mit Domain = From-Domain).
2. Klassifizierung: Code, Rechnung und Sicherheitswarnung nur mit `Pass` auf die Pole Position und in Benachrichtigungen; bei `Fail` Kategorie behalten, aber `on_pole=false` und Warnhinweis „Absender nicht bestätigt“. `Unknown` → wie heute, aber Hinweis anzeigen.
3. UI: überall die echte Domain neben dem Anzeigenamen (Benachrichtigungen: erledigt in diesem PR).
4. Später (Rechnungs-Stapel): IBAN/QR-Konto pro Rechnungssteller merken und bei Wechsel deutlich warnen, bevor „Teilen“ möglich ist.
**Tests:** Fixture-Mails mit (a) echtem Gmail-`Authentication-Results: mx.google.com; dmarc=pass`, (b) gefälschtem zweiten Header weiter unten, (c) `dmarc=fail`; Golden-Korpus um diese Fälle erweitern, `rules_version` erhöhen.

### 🔴 S2 – Eine präparierte Mail kann die App bei jedem Sync abstürzen lassen (A1)
**Wo:** `Cargo.toml` `[profile.release] panic = "abort"`; `imap.rs` `collect_attachment_names` (unbegrenzte Rekursion); Parser `imap-proto`/`mail-parser` auf fremden Daten.
Mit `panic = "abort"` beendet jede Panik im Rust-Kern den ganzen App-Prozess; UniFFI kann sie nicht in eine Exception umwandeln. Eine tief verschachtelte MIME-Struktur führt ausserdem zu unbegrenzter Rekursion (Stack-Overflow, unabhängig vom Panic-Modus). Da die Mail bei jedem Sync wieder abgerufen wird, entsteht eine dauerhafte Absturzschleife, auch im Live-Modus und im Hintergrund.
**Fix:** `panic = "unwind"` im Release-Profil (UniFFI liefert dann einen Fehler statt Absturz; in Kotlin als „Nachricht nicht lesbar“ behandeln und die Mail überspringen). Rekursionstiefe in `collect_attachment_names` auf 32 begrenzen. Prüfen, ob der Server (GreenMail) und `imap-proto` tiefe BODYSTRUCTUREs überhaupt liefern bzw. parsen; falls `imap-proto` rekursiv abstürzt, BODYSTRUCTURE nur bei ausreichendem Stack oder in einem separaten Fetch mit Fallback holen.
**Tests:** GreenMail-Test mit 2000-fach verschachteltem `multipart/mixed` → `fetch_inbox` liefert ein Ergebnis oder einen Fehler, aber kein Abbruch. Fuzz-/Property-Test (`proptest`, kurze Laufzeit in CI) für `classify`, `find_code`, `decode_header_text`, `extract_body` mit beliebigen Bytes/Strings.

### 🔴 S3 – Falsches Passwort führt zu Dauer-Fehlanmeldungen (A2/Betrieb)
**Wo:** `SyncWorker` (`NeedsAttention → Result.success()`, Zeitplan läuft weiter), Desktop-Live-Thread.
Nach einer Passwortänderung meldet sich die App alle 15 Minuten erneut mit dem alten Passwort an (~96 Fehlversuche/Tag). GMX und Google werten das als Angriff und können das Konto sperren oder die IP drosseln.
**Fix:** Bei `AUTHENTICATION_FAILED` einen persistenten Zustand „Zugangsdaten ungültig“ setzen; `SyncWorker` und Live-Modus prüfen ihn und melden sich nicht mehr an, bis das Passwort in der App neu eingegeben wurde. Eine einzige Benachrichtigung „Anmeldung fehlgeschlagen – Passwort prüfen“. Desktop: Live-Thread nach Auth-Fehler beenden.
**Tests:** Unit-Test: nach Auth-Fehler führt der nächste Worker-Lauf keinen Transport-Aufruf aus.

### 🟠 S4 – Codes in Benachrichtigungen (A3/A4) · ✅ in diesem PR behoben
Code stand im Benachrichtigungstext. Android zeigt diesen standardmässig auch auf dem Sperrbildschirm; Wearables und Apps mit Benachrichtigungszugriff lesen mit. Jetzt: kein Code im Text, Code-Kanal und -Benachrichtigung `VISIBILITY_SECRET`, Domain neben dem Anzeigenamen.

### 🟠 S5 – Codes und Mails in App-Vorschau und Screenshots (A3/A4)
**Wo:** `MainActivity` – kein `setRecentsScreenshotEnabled(false)`/`FLAG_SECURE`.
Die Übersicht „Zuletzt verwendet“ speichert ein Bild der Mailansicht inkl. Code; Bildschirmaufnahme-Apps sehen alles.
**Fix:** `setRecentsScreenshotEnabled(false)` (API 33+) app-weit; `FLAG_SECURE` mindestens solange eine Code-Karte sichtbar ist (danach wieder entfernen, damit normale Screenshots möglich bleiben).

### 🟠 S6 – Desktop: Bibliothek kann aus fremden Pfaden geladen werden (A3)
**Wo:** JNA-Laden von `mail_transport` (Desktop).
JNA sucht die native Bibliothek zuerst in System- und Suchpfaden (unter Windows u. a. `PATH`/Arbeitsverzeichnis) und erst danach in der eigenen JAR. Eine dort abgelegte `mail_transport.dll` würde im App-Prozess laufen und sähe das Mailpasswort.
**Fix:** Vor dem ersten UniFFI-Aufruf die Bibliothek selbst aus der eigenen Distribution laden (absoluter Pfad, `System.load`/`jna.library.path` auf das App-Verzeichnis, `jna.nosys=true`) und beim Start prüfen, dass sie aus diesem Pfad kam. Demo-Quellen (`demoMain`) nicht in die Desktop-Distribution packen bzw. hinter `--demo` stellen.

### 🟠 S7 – Lieferkette (A5)
- Keine Prüfung auf bekannte Schwachstellen: `cargo-deny` (advisories, sources, licenses) und `./gradlew dependencies`-basierte Prüfung fehlen.
- Kein Dependabot/Renovate (cargo, gradle, github-actions). `webpki-roots` ist eingebacken → ohne Updates veralten Vertrauensanker und Sperrungen.
- Keine Gradle-Wrapper-Validierung (`gradle/actions/wrapper-validation`), keine Gradle-Dependency-Verification.
- `review-baseline.yml` nutzt ungepinnte Actions (`actions/checkout@v4`) und hat keinen `permissions`-Block → entfernen, falls stillgelegt, sonst pinnen und `permissions: contents: read`.
- GreenMail-Image per Digest statt Tag pinnen.

### 🟡 S8 – IDLE nutzt `SELECT` statt `EXAMINE`
`wait_for_inbox_change` öffnet die Inbox schreibend. IDLE funktioniert auch mit `EXAMINE`; Grundsatz „nur lesend“ wie bei Snapshot und Body. Test: GreenMail-IDLE-Tests laufen mit `EXAMINE` weiter grün.

### 🟡 S9 – Fehlende Grössenangabe hebelt das Body-Limit aus
`read_body`: `RFC822.SIZE` fehlt → `unwrap_or(0)` → beliebig grosse Nachricht wird geladen. Fehlt die Grösse, `Protocol` liefern oder per `BODY.PEEK[]<0.MAX>` partiell laden.

### 🟡 S10 – HTML: gefälschte Eingabeformulare und Weiterleitungen
CSP und WebView-Einstellungen verhindern Abfluss, aber Mail-HTML kann Formulare („Passwort bestätigen“) und Vollbild-Overlays darstellen. Vor der Anzeige mit einer Allowlist bereinigen (`ammonia` im Rust-Kern: `form`, `input`, `button`, `meta`, `base`, `iframe`, `object`, `embed`, `svg`-Scripts entfernen, `position: fixed` neutralisieren). Sobald Links aktiviert werden: echtes Ziel anzeigen und bei abweichender Anzeige warnen.

### 🟡 S11 – Zwei Anmeldungen pro Live-Zyklus
Live-Modus: alle ≤ 9 Min. ein Login für den Sync und einer für IDLE. Sync auf derselben Verbindung vor dem IDLE ausführen (halbiert Logins, weniger Drosselungsrisiko bei GMX/Gmail).

### 🟡 S12 – Gleichzeitige Erzeugung des Keystore-Schlüssels
`SecretStore.wrappingKey()` ist nicht synchronisiert. Erzeugen zwei Threads gleichzeitig den Schlüssel, überschreibt der zweite den ersten, und mit dem ersten verschlüsselte Geheimnisse sind verloren. `@Synchronized` bzw. prozessweite Sperre.

## Reihenfolge

S1–S3 vor dem ersten Test mit echten Konten, S4 erledigt, S5–S7 vor einer Weitergabe an andere Personen, S8–S12 im selben Zug, wenn es passt.
