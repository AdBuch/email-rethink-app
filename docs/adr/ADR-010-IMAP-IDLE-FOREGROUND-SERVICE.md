# ADR-010 – IMAP IDLE auf Android mit specialUse

**Status:** entschieden · 11.12.2026

## Kontext

Gmail, GMX und andere IMAP-Anbieter mit IDLE können Änderungen direkt über eine
bestehende TLS-Verbindung signalisieren. Der Desktop wartet nur während einer
offenen Sitzung. Auf Android soll der ausdrücklich aktivierte Live-Modus auch
bei geschlossener Oberfläche laufen. Der normale WorkManager-Sync bleibt
unabhängig davon aktiv.

## Entscheidung

- Der Foreground-Service hat den Typ `specialUse` mit
  `FOREGROUND_SERVICE_SPECIAL_USE` und einem erklärenden Manifest-Property.
  Auf Android vor API 34 startet er ohne den neuen Typ.
- `dataSync` ist für kontinuierliches Warten ungeeignet: Android 15 begrenzt
  ihn auf sechs Stunden pro 24 Stunden und untersagt den Start aus
  BOOT_COMPLETED. `remoteMessaging` dient der Kontinuität von Textnachrichten
  beim Gerätewechsel; ein Client, der auf seinen IMAP-Server wartet, fällt
  nicht unter diesen beschriebenen Anwendungsfall.
- Thunderbird für Android verwendet für IMAP-Push ebenfalls `specialUse`.
  Das ist eine Referenzentscheidung, keine automatische Play-Freigabe.
- Standard aus; Opt-in pro Konto, ruhige sichtbare Benachrichtigung mit
  Stop-Aktion und Status in den Einstellungen. Netzwechsel bricht die
  laufende TLS-Future ab. Zugangsdaten-/Zertifikatsfehler und fehlende
  IDLE-Fähigkeit pausieren den Live-Modus. Beide `onTimeout`-Callbacks
  stoppen Dienst und Verbindung.
- Nach BOOT_COMPLETED plant der Receiver einen einmaligen WorkManager-Job
  mit Netzwerkbedingung. Der Worker versucht, den Dienst wieder anzustossen.
  Android 12+ kann einen Foreground-Service-Start aus dem Hintergrund auch
  bei specialUse verweigern. Dann bleibt der periodische Sync aktiv, der
  Status zeigt den ausstehenden Neustart, und eine ruhige Benachrichtigung
  ermöglicht das Öffnen der App. Der sichtbare Activity-Start setzt den
  gespeicherten Opt-in fort. WorkManager ist kein Freipass für die
  Hintergrundstartbeschränkungen und wird nicht als endloser Worker benutzt.

## Play-Veröffentlichung

Für Play Console ist der specialUse-Anwendungsfall mit Erklärung und
Nachweis des nutzerinitiierten, wahrnehmbaren und stoppbaren Verhaltens
zu deklarieren. Die Freigabe durch Google und die Laufzeit auf realen
Android-Geräten sind separat zu prüfen.

## Referenzen

- [Android Foreground-Service-Typen](https://developer.android.com/develop/background-work/services/fgs/service-types)
- [Android 15 – Foreground-Service-Änderungen](https://developer.android.com/about/versions/15/changes/foreground-service-types)
- [Android – Hintergrundstartbeschränkungen](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start)
- [Play Console – Foreground-Service-Anforderungen](https://support.google.com/googleplay/android-developer/answer/13392821)
- [Thunderbird für Android – RFC 0005: IMAP IDLE](https://thunderbird.github.io/thunderbird-android/docs/latest/engineering/rfcs/0005-imap-idle-push-on-new-account-inboxes.html)
- [WorkManager – Long-running workers und Job-Quota](https://developer.android.com/develop/background-work/background-tasks/persistent/how-to/long-running)
