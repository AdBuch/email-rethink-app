# Sicherheitsreview Dezember 2026

**Stand:** Review-Basis main nach PR #4 (`ec03e37`), 11.12.2026; Umsetzungsstatus aktualisiert am 13.12.2026 nach PR #6, PR #19 und F1/F2 · **Umfang:** Rust-Kern, Android-App, Desktop-Client, CI.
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

## Umsetzungsstatus – Security-Hardening

| Befund | Umsetzung und Verifikation | Status |
| --- | --- | --- |
| S1 | SenderAuth, Gmail-Header-Fixtures inkl. DKIM-Identität (R3), Golden v5, Migration und Cache-Invalidierung | Implementiert inkl. R3; GMX bleibt Unknown bis Header vorliegt |
| S2 | Unwind, Tiefenlimit 32 im eigenen Traversal und im lokal gepatchten imap-proto; proptest, 2000 MIME-Ebenen in GreenMail; R1/R2 | Implementiert inkl. R1/R2 und F1/F2: begrenztes Budget, UID-Cache, eigener Nicht-lesbar-Zustand |
| S3 | Persistente Anmeldesperre auf Android, einmalige Meldung, Passwortdialog; Desktop stoppt Live und verwirft das Sitzungspasswort; LoginGuardTest | Implementiert; JVM/Android-CI und Geräteabnahme |
| S4 | Codefreie Benachrichtigungen, geheimer Kanal und echte Domain | Bereits auf main (1bddbf7) |
| S5 | Gesamte App ohne Recents-Screenshot (API 33+), FLAG_SECURE bei sichtbarer Code-Karte | Implementiert; Geräteabnahme offen |
| S6 | Absoluter Bibliothekspfad, JNA-Override und Pfadprüfung, Demo nur mit --demo | Implementiert; Distributions-Smoke-Test in CI |
| S7 | cargo-deny, gruppierter Dependabot, Gradle-Cache, Wrapper-Validierung, stillgelegten Workflow entfernt, Image-Digest; verwundbare/zurückgezogene Rust-Pakete aktualisiert | Koordinierte Updates B1–B5; Freigabe nur für spezifische LLVM-Ausnahme |
| S8 | EXAMINE für IDLE | GreenMail lokal grün |
| S9 | Fehlende RFC822.SIZE-Angabe als Protocol-Fehler; Grössenprüfung auch nach Abruf | Rust-Test und GreenMail lokal grün |
| S10 | HTML-Allowlist über ammonia, Autor-CSS entfernt, auch bereits gespeicherte HTML-Inhalte vor Anzeige bereinigt | Rust-Phishing-Test grün |
| S11 | Ein authentifizierter Snapshot- und IDLE-Socket je normalem Live-Zyklus; R2 verwirft fehlerhafte Sitzungen; GreenMail-Live-Sitzungstests | Implementiert inkl. R2/F1; bei Budgetende ohne sauberen Socket neuer Sync statt IDLE; Geräteabnahme offen |
| S12 | Prozessweite Keystore-Sperre, auch für Datenbankschlüssel und Reset | Implementiert; Android-Geräteabnahme offen |

### Review-Nachzügler aus PR #6

| Punkt | Umsetzung und Verifikation | Status |
| --- | --- | --- |
| R1 | Panik pro FETCH-Header isoliert; Platzhalter behält UID, INTERNALDATE und Seen ohne Signale; Test mit Panik bei mittlerer UID | Implementiert; Unit-Test lokal grün |
| R2 | Fehlerhafte BODYSTRUCTURE-Sitzung verworfen, neu verbunden und pro UID abgerufen (höchstens 50, gemeinsamer Gesamt-Timeout, UIDVALIDITY geprüft); GreenMail mit tiefer MIME-Mail, Rechnung und anschliessendem IDLE | Implementiert; GreenMail lokal grün |
| R3 | Gmail-DKIM header.i=@From-Domain zusätzlich zu header.d; Tests für exakte Domain, fremde Identität, DMARC-Vorrang und Golden v4 | Implementiert; Unit- und Golden-Tests lokal grün |

### Follow-ups aus PR #19

| Punkt | Umsetzung und Verifikation | Status |
| --- | --- | --- |
| F1 | Optionales BODYSTRUCTURE-Budget: 15 Sekunden, maximal drei Neuverbindungen pro Snapshot; bekannte, fehlgeschlagene und ausgelassene UIDs pro UIDVALIDITY gespeichert. GreenMail mit 60 defekten Mails + Rechnung, zweiter Sync ohne Fallback; Store-Test | Implementiert; GreenMail-Test lokal grün |
| F2 | Eigener Nicht-lesbar-Zustand (DB-Migration), keine Pole Position/Benachrichtigung, sichtbarer Listenhinweis; Golden v5 und JVM-Test | Implementiert; Rust-Golden lokal grün |
| B1–B5 | Kotlin 2.5, AGP 8.13.2, compileSdk 36, WorkManager 2.12, SQLDelight 2.4.1 mit Migrationsverifikation, UniFFI 0.33, gruppierte Updates und Cache | Implementiert; Plattform-Abnahme über CI |

### Abweichungen und verbleibende Abnahme

- S1: Unknown sperrt sensible Hervorhebungen genauso wie Fail (Auftrag für diesen Branch). Ein nicht passender oberster Authentication-Results-Header wird niemals durch einen tieferen ersetzt. Gmail-DKIM akzeptiert mit R3 auch die exakt ausgerichtete Domain-Identität header.i=@From-Domain. DMARC hat Vorrang. GMX-authserv-id bleibt bewusst unkonfiguriert.
- S2: imap-proto 0.17.0 parst rekursiv vor dem Anwendungscode. Deshalb lokale, lizenzierte Version mit enger Tiefenbegrenzung und separatem BODYSTRUCTURE-Abruf. R1 erhält bei Header-Paniken einen signalfreien Platzhalter. R2 und F1 isolieren fehlerhafte BODYSTRUCTUREs per UID und verwerfen jede fehlerhafte Sitzung. Maximal drei Neuverbindungen und 15 Sekunden Budget für optionale Strukturen (innerhalb des 45-Sekunden-Gesamt-Timeouts). Die Header bleiben erhalten, auch wenn Anhangsnamen fehlen; erfolglose und ausgelassene UIDs werden bis UIDVALIDITY-Wechsel nicht erneut angefragt. F2 verhindert die Hervorhebung unlesbarer Header.
- S6: Demo-Code bleibt für den expliziten Startparameter verfügbar.
- S7: Gradle-Dependency-Verification (Prüfsummen aller Artefakte) und ein separater Gradle-Vulnerability-Scan bleiben zusätzlich zum beauftragten Wrapper- und Rust-Check offen.
- S9: Fehlende Grösse führt zum Protocol-Fehler. Auf die partielle Anfrage wird verzichtet, da GreenMail 2.1.3 diese für den bestehenden Multipart-Test nicht zuverlässig beantwortet. Die deklarierte und die tatsächlich geladene Grösse werden begrenzt.
- S10: Alle vom Absender gesetzten CSS-Stile werden entfernt, um auch verschleierte Fixed-Position-Overlays zu verhindern. Links bleiben deaktiviert.
- Echte Konten erst nach Abnahme der Pflichtbefunde S1–S3. In diesem Branch wurden ausschliesslich synthetische Testdaten verwendet.

## Reihenfolge

S1–S3 vor dem ersten Test mit echten Konten, S4 erledigt, S5–S7 vor einer Weitergabe an andere Personen, S8–S12 im selben Zug, wenn es passt.
