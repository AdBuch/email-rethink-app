//! Integrationstests gegen GreenMail (siehe `tests/greenmail/` im Repo-Wurzelverzeichnis).
//!
//! Start: `tests/greenmail/run.sh`. Die Zertifikatsprüfung wird nirgends
//! abgeschaltet; der Testserver verwendet ein Zertifikat einer frisch erzeugten
//! Test-CA, die nur über das Feature `test-ca` als Vertrauensanker zugelassen wird.

use mail_transport::{
    testing::{
        fetch_body_with, fetch_inbox_with, open_session, wait_for_inbox_change_with, TestOptions,
    },
    IdleOutcome, ImapAccount, MailError,
};
use std::time::Duration;
use tokio::{
    net::{TcpListener, TcpStream},
    sync::oneshot,
    time::{timeout, Instant},
};

// Zugangsdaten des lokalen Wegwerf-Testservers (tests/greenmail/compose.yaml).
const TEST_PASSWORD: &str = "nur-lokaler-test";

fn env_port(name: &str, default: u16) -> u16 {
    std::env::var(name)
        .ok()
        .and_then(|value| value.parse().ok())
        .unwrap_or(default)
}

fn imaps_port() -> u16 {
    env_port("GREENMAIL_IMAPS_PORT", 3993)
}

fn expired_port() -> u16 {
    env_port("GREENMAIL_EXPIRED_IMAPS_PORT", 4993)
}

fn plain_port() -> u16 {
    env_port("GREENMAIL_IMAP_PLAIN_PORT", 3143)
}

fn ca_pem() -> Vec<u8> {
    let path = std::env::var("GREENMAIL_CA_PEM")
        .unwrap_or_else(|_| "../../tests/greenmail/certs/ca.pem".to_owned());
    std::fs::read(&path).unwrap_or_else(|error| panic!("Test-CA {path} nicht lesbar: {error}"))
}

fn account(host: &str, port: u16, user: &str) -> ImapAccount {
    ImapAccount {
        host: host.to_owned(),
        port,
        username: user.to_owned(),
    }
}

fn trusted(mailbox: &str) -> TestOptions {
    TestOptions {
        ca_pem: Some(ca_pem()),
        timeout: Duration::from_secs(20),
        mailbox: mailbox.to_owned(),
    }
}

fn untrusted() -> TestOptions {
    TestOptions {
        ca_pem: None,
        timeout: Duration::from_secs(20),
        mailbox: "INBOX".to_owned(),
    }
}

async fn append(user: &str, mailbox: &str, message: &str) {
    let mut session = open_session(
        &account("localhost", imaps_port(), user),
        TEST_PASSWORD,
        trusted("INBOX"),
    )
    .await
    .expect("Sitzung zum Anlegen von Testdaten");
    session
        .append(mailbox, None, None, message.as_bytes())
        .await
        .expect("APPEND");
    let _ = session.logout().await;
}

fn plain_message(subject: &str, from: &str, text: &str) -> String {
    format!(
        "From: {from}\r\nTo: test@example.org\r\nSubject: {subject}\r\nMessage-ID: <{}@example.org>\r\nDate: Sun, 15 Nov 2026 10:00:00 +0100\r\nMIME-Version: 1.0\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Transfer-Encoding: 8bit\r\n\r\n{text}\r\n",
        subject.len() + text.len()
    )
}

#[tokio::test]
async fn verbindung_login_list_uid_fetch_logout_und_wiederverbindung() {
    let user = "liste";
    append(
        user,
        "INBOX",
        &plain_message("Erste", "a@example.org", "eins"),
    )
    .await;
    append(
        user,
        "INBOX",
        &plain_message(
            "=?UTF-8?Q?Gr=C3=BC=C3=9Fe_aus_Z=C3=BCrich?=",
            "=?UTF-8?Q?J=C3=BCrg_M=C3=BCller?= <juerg@example.org>",
            "zwei",
        ),
    )
    .await;
    append(
        user,
        "INBOX",
        &plain_message("Dritte", "c@example.org", "drei"),
    )
    .await;

    let acc = account("localhost", imaps_port(), user);
    let snapshot = fetch_inbox_with(&acc, TEST_PASSWORD, 50, trusted("INBOX"))
        .await
        .expect("erster Abruf");

    assert!(snapshot.uid_validity > 0);
    assert!(snapshot
        .folders
        .iter()
        .any(|name| name.eq_ignore_ascii_case("INBOX")));
    assert_eq!(snapshot.headers.len(), 3);
    // Neueste zuerst, UIDs streng absteigend.
    assert!(snapshot
        .headers
        .windows(2)
        .all(|pair| pair[0].uid > pair[1].uid));
    assert_eq!(snapshot.headers[0].subject.as_deref(), Some("Dritte"));
    let middle = &snapshot.headers[1];
    assert_eq!(middle.subject.as_deref(), Some("Grüße aus Zürich"));
    assert_eq!(middle.sender_name.as_deref(), Some("Jürg Müller"));
    assert_eq!(middle.sender_address.as_deref(), Some("juerg@example.org"));
    assert!(middle.internal_date_epoch_seconds > 0);
    assert!(middle.message_id.is_some());
    assert!(
        !middle.seen,
        "EXAMINE/PEEK darf nichts als gelesen markieren"
    );

    // Wiederverbindung liefert dasselbe Bild (gleiche UIDVALIDITY, gleiche UIDs).
    let again = fetch_inbox_with(&acc, TEST_PASSWORD, 50, trusted("INBOX"))
        .await
        .expect("zweiter Abruf");
    assert_eq!(again, snapshot);

    // Begrenzung liefert die neuesten Nachrichten.
    let limited = fetch_inbox_with(&acc, TEST_PASSWORD, 2, trusted("INBOX"))
        .await
        .expect("begrenzter Abruf");
    assert_eq!(limited.headers.len(), 2);
    assert_eq!(limited.headers[0].uid, snapshot.headers[0].uid);
    assert_eq!(limited.headers[1].uid, snapshot.headers[1].uid);
}

#[tokio::test]
async fn header_signale_und_anhangsnamen_ohne_body_abrufen() {
    let user = "signale";
    let message = concat!(
        "From: Sender <a@example.org>\r\nTo: test@example.org\r\nSubject: Ausgabe\r\n",
        "List-Unsubscribe: <mailto:leave@example.org>\r\nList-Id: <list.example.org>\r\n",
        "Precedence: bulk\r\nAuto-Submitted: auto-generated\r\n",
        "MIME-Version: 1.0\r\nContent-Type: multipart/mixed; boundary=grenze\r\n\r\n",
        "--grenze\r\nContent-Type: text/plain\r\n\r\nInhalt\r\n",
        "--grenze\r\nContent-Type: application/pdf; name=beleg.pdf\r\n",
        "Content-Disposition: attachment; filename=beleg.pdf\r\n\r\nTest\r\n",
        "--grenze\r\nContent-Type: application/octet-stream; name=ticket.pkpass\r\n\r\nTest\r\n",
        "--grenze--\r\n"
    );
    append(user, "INBOX", message).await;
    let snapshot = fetch_inbox_with(
        &account("localhost", imaps_port(), user),
        TEST_PASSWORD,
        50,
        trusted("INBOX"),
    )
    .await
    .expect("Abruf mit Klassifizierungssignalen");
    let header = &snapshot.headers[0];
    assert_eq!(
        header.signals.list_unsubscribe.as_deref(),
        Some("<mailto:leave@example.org>")
    );
    assert_eq!(
        header.signals.list_id.as_deref(),
        Some("<list.example.org>")
    );
    assert_eq!(header.signals.precedence.as_deref(), Some("bulk"));
    assert_eq!(
        header.signals.auto_submitted.as_deref(),
        Some("auto-generated")
    );
    assert_eq!(
        header.signals.attachment_names,
        ["beleg.pdf", "ticket.pkpass"]
    );
    assert!(!header.seen);
}

#[tokio::test]
async fn leerer_posteingang() {
    let acc = account("localhost", imaps_port(), "leer");
    let snapshot = fetch_inbox_with(&acc, TEST_PASSWORD, 50, trusted("INBOX"))
        .await
        .expect("Abruf");
    assert!(snapshot.headers.is_empty());
}

#[tokio::test]
async fn mail_oeffnen_liefert_text_und_html() {
    let user = "inhalt";
    let multipart = concat!(
        "From: Shop <shop@example.org>\r\n",
        "To: test@example.org\r\n",
        "Subject: Multipart\r\n",
        "MIME-Version: 1.0\r\n",
        "Content-Type: multipart/alternative; boundary=\"grenze\"\r\n",
        "\r\n",
        "--grenze\r\n",
        "Content-Type: text/plain; charset=utf-8\r\n",
        "Content-Transfer-Encoding: quoted-printable\r\n",
        "\r\n",
        "Gr=C3=BCezi als Text\r\n",
        "--grenze\r\n",
        "Content-Type: text/html; charset=utf-8\r\n",
        "Content-Transfer-Encoding: quoted-printable\r\n",
        "\r\n",
        "<p>Gr=C3=BCezi als <b>HTML</b></p><img src=3D\"https://tracker.example/p.gif\">\r\n",
        "--grenze--\r\n"
    );
    append(
        user,
        "INBOX",
        &plain_message("Nur Text", "a@example.org", "Hallo Welt"),
    )
    .await;
    append(user, "INBOX", multipart).await;

    let acc = account("localhost", imaps_port(), user);
    let snapshot = fetch_inbox_with(&acc, TEST_PASSWORD, 50, trusted("INBOX"))
        .await
        .expect("Abruf");
    let multipart_uid = snapshot.headers[0].uid;
    let plain_uid = snapshot.headers[1].uid;

    let body = fetch_body_with(
        &acc,
        TEST_PASSWORD,
        snapshot.uid_validity,
        multipart_uid,
        trusted("INBOX"),
    )
    .await
    .expect("Multipart-Inhalt");
    assert_eq!(body.text.as_deref().map(str::trim), Some("Grüezi als Text"));
    assert!(body
        .html
        .as_deref()
        .unwrap_or_default()
        .contains("<p>Grüezi als <b>HTML</b></p>"));

    let body = fetch_body_with(
        &acc,
        TEST_PASSWORD,
        snapshot.uid_validity,
        plain_uid,
        trusted("INBOX"),
    )
    .await
    .expect("Text-Inhalt");
    assert_eq!(body.text.as_deref().map(str::trim), Some("Hallo Welt"));
    assert_eq!(body.html, None);

    // Lesen darf den Gelesen-Status nicht verändern (BODY.PEEK + EXAMINE).
    let after = fetch_inbox_with(&acc, TEST_PASSWORD, 50, trusted("INBOX"))
        .await
        .expect("Abruf danach");
    assert!(after.headers.iter().all(|header| !header.seen));

    let missing = fetch_body_with(
        &acc,
        TEST_PASSWORD,
        snapshot.uid_validity,
        multipart_uid + 1000,
        trusted("INBOX"),
    )
    .await;
    assert_eq!(missing, Err(MailError::MessageNotFound));
}

#[tokio::test]
async fn negativ_falsche_zugangsdaten() {
    let acc = account("localhost", imaps_port(), "liste");
    let result = fetch_inbox_with(&acc, "falsches-passwort", 10, trusted("INBOX")).await;
    assert_eq!(result, Err(MailError::AuthenticationFailed));
}

#[tokio::test]
async fn negativ_falscher_hostname() {
    // Das Serverzertifikat gilt nur für „localhost“, nicht für die IP-Adresse.
    let acc = account("127.0.0.1", imaps_port(), "liste");
    let result = fetch_inbox_with(&acc, TEST_PASSWORD, 10, trusted("INBOX")).await;
    assert_eq!(result, Err(MailError::TlsHostnameMismatch));
}

#[tokio::test]
async fn negativ_unbekannte_zertifizierungsstelle_ueber_die_produktive_schnittstelle() {
    // Genau die Funktion, die die Apps aufrufen: ohne Test-CA muss sie ablehnen.
    let acc = account("localhost", imaps_port(), "liste");
    let result = mail_transport::fetch_inbox(acc.clone(), TEST_PASSWORD.to_owned(), 10, None).await;
    assert_eq!(result, Err(MailError::TlsCertificateUntrusted));

    let result = fetch_inbox_with(&acc, TEST_PASSWORD, 10, untrusted()).await;
    assert_eq!(result, Err(MailError::TlsCertificateUntrusted));
}

#[tokio::test]
async fn negativ_abgelaufenes_zertifikat() {
    let acc = account("localhost", expired_port(), "liste");
    let result = fetch_inbox_with(&acc, TEST_PASSWORD, 10, trusted("INBOX")).await;
    assert_eq!(result, Err(MailError::TlsCertificateExpired));
}

#[tokio::test]
async fn negativ_kein_klartext_fallback() {
    // Der Klartext-IMAP-Port des Testservers: Der Client muss am TLS-Handshake
    // scheitern und darf sich nicht im Klartext anmelden.
    let acc = account("localhost", plain_port(), "liste");
    let result = fetch_inbox_with(&acc, TEST_PASSWORD, 10, trusted("INBOX")).await;
    assert!(
        matches!(result, Err(MailError::TlsFailed) | Err(MailError::Network)),
        "unerwartet: {result:?}"
    );
}

#[tokio::test]
async fn negativ_timeout() {
    // Server nimmt die Verbindung an und schweigt.
    let listener = TcpListener::bind("127.0.0.1:0").await.expect("bind");
    let port = listener.local_addr().expect("addr").port();
    let silent = tokio::spawn(async move {
        let mut held = Vec::new();
        loop {
            if let Ok((socket, _)) = listener.accept().await {
                held.push(socket);
            }
        }
    });
    let options = TestOptions {
        ca_pem: Some(ca_pem()),
        timeout: Duration::from_secs(2),
        mailbox: "INBOX".to_owned(),
    };
    let result = fetch_inbox_with(
        &account("localhost", port, "liste"),
        TEST_PASSWORD,
        10,
        options,
    )
    .await;
    silent.abort();
    assert_eq!(result, Err(MailError::Timeout));
}

#[tokio::test]
async fn negativ_verbindungsabbruch() {
    // Server nimmt die Verbindung an und schliesst sie sofort.
    let listener = TcpListener::bind("127.0.0.1:0").await.expect("bind");
    let port = listener.local_addr().expect("addr").port();
    let closer = tokio::spawn(async move {
        loop {
            if let Ok((socket, _)) = listener.accept().await {
                drop(socket);
            }
        }
    });
    let result = fetch_inbox_with(
        &account("localhost", port, "liste"),
        TEST_PASSWORD,
        10,
        trusted("INBOX"),
    )
    .await;
    closer.abort();
    assert!(
        matches!(result, Err(MailError::Network) | Err(MailError::TlsFailed)),
        "unerwartet: {result:?}"
    );
}

#[tokio::test]
async fn negativ_uidvalidity_wechsel() {
    let user = "wechsel";
    let acc = account("localhost", imaps_port(), user);
    let folder = "Wechsel";

    let mut session = open_session(&acc, TEST_PASSWORD, trusted("INBOX"))
        .await
        .expect("Sitzung");
    session.create(folder).await.expect("CREATE");
    let _ = session.logout().await;
    append(user, folder, &plain_message("Alt", "a@example.org", "alt")).await;

    let before = fetch_inbox_with(&acc, TEST_PASSWORD, 10, trusted(folder))
        .await
        .expect("Abruf vor dem Wechsel");
    assert_eq!(before.headers.len(), 1);
    let old_uid = before.headers[0].uid;

    // Ordner umbenennen und unter dem alten Namen neu anlegen: Der Server muss
    // für den neuen Ordner eine neue UIDVALIDITY vergeben. (DELETE ist in
    // GreenMail 2.1.3 nicht verwendbar: NullPointerException in deleteMailbox.)
    let mut session = open_session(&acc, TEST_PASSWORD, trusted("INBOX"))
        .await
        .expect("Sitzung");
    session.rename(folder, "Wechsel-alt").await.expect("RENAME");
    tokio::time::sleep(Duration::from_millis(1100)).await;
    session.create(folder).await.expect("CREATE");
    let _ = session.logout().await;
    append(user, folder, &plain_message("Neu", "b@example.org", "neu")).await;

    let after = fetch_inbox_with(&acc, TEST_PASSWORD, 10, trusted(folder))
        .await
        .expect("Abruf nach dem Wechsel");
    assert_ne!(
        after.uid_validity, before.uid_validity,
        "Testserver hat die UIDVALIDITY nicht gewechselt"
    );
    assert_eq!(after.headers[0].subject.as_deref(), Some("Neu"));

    // Ein Abruf mit der alten UIDVALIDITY darf keine (falsche) Nachricht liefern.
    let stale = fetch_body_with(
        &acc,
        TEST_PASSWORD,
        before.uid_validity,
        old_uid,
        trusted(folder),
    )
    .await;
    assert_eq!(stale, Err(MailError::UidValidityChanged));
}

/// Prüft Review-Befund B4 („`Fetch::header()` liefert für
/// `BODY[HEADER.FIELDS (...)]` nichts“). Der erste echte Lauf hat B4
/// widerlegt: async-imap 0.12 liefert die Felder über `header()`. Der Test hält
/// dieses Verhalten fest. Der Client nutzt trotzdem ENVELOPE (strukturiert,
/// ohne eigenes Header-Parsing).
#[tokio::test]
async fn review_b4_widerlegt_header_fields_sind_ueber_header_lesbar() {
    use futures_util::TryStreamExt;
    let user = "b4";
    append(
        user,
        "INBOX",
        &plain_message("Sichtbar?", "a@example.org", "x"),
    )
    .await;
    let mut session = open_session(
        &account("localhost", imaps_port(), user),
        TEST_PASSWORD,
        trusted("INBOX"),
    )
    .await
    .expect("Sitzung");
    session.examine("INBOX").await.expect("EXAMINE");
    let fetched: Vec<_> = session
        .fetch("1:*", "(UID BODY.PEEK[HEADER.FIELDS (FROM SUBJECT)])")
        .await
        .expect("FETCH")
        .try_collect()
        .await
        .expect("FETCH-Antworten");
    assert!(!fetched.is_empty());
    let header = fetched[0].header().expect("header() liefert HEADER.FIELDS");
    assert!(String::from_utf8_lossy(header).contains("Sichtbar?"));
    let _ = session.logout().await;
}

#[tokio::test]
async fn idle_meldet_append_unmittelbar() {
    let user = "idlechange";
    let (ready_tx, ready_rx) = oneshot::channel();
    let idle = tokio::spawn(async move {
        wait_for_inbox_change_with(
            &account("localhost", imaps_port(), user),
            TEST_PASSWORD,
            15,
            trusted("INBOX"),
            || {
                let _ = ready_tx.send(());
            },
        )
        .await
    });
    timeout(Duration::from_secs(10), ready_rx)
        .await
        .expect("IDLE bereit")
        .expect("IDLE fortgesetzt");
    let start = Instant::now();
    append(
        user,
        "INBOX",
        &plain_message("Neu während IDLE", "a@example.org", "Test"),
    )
    .await;
    let outcome = timeout(Duration::from_secs(5), idle)
        .await
        .expect("IDLE-Änderung binnen 5 Sekunden")
        .expect("IDLE-Task")
        .expect("IDLE-Antwort");
    assert_eq!(outcome, IdleOutcome::Changed);
    assert!(start.elapsed() < Duration::from_secs(5));
}

#[tokio::test]
async fn idle_ohne_aenderung_laeuft_in_timeout() {
    let start = Instant::now();
    let result = timeout(
        Duration::from_secs(10),
        wait_for_inbox_change_with(
            &account("localhost", imaps_port(), "idletimeout"),
            TEST_PASSWORD,
            2,
            trusted("INBOX"),
            || {},
        ),
    )
    .await
    .expect("IDLE beendet")
    .expect("IDLE-Antwort");
    assert_eq!(result, IdleOutcome::TimedOut);
    assert!(start.elapsed() >= Duration::from_secs(2));
}

#[tokio::test]
async fn idle_abbruch_schliesst_tls_socket() {
    // The proxy forwards encrypted bytes unchanged and observes closure of the
    // client-side TCP stream; no credentials or TLS data are inspected.
    let listener = TcpListener::bind("127.0.0.1:0").await.expect("Proxy");
    let port = listener.local_addr().unwrap().port();
    let proxy = tokio::spawn(async move {
        let (client, _) = listener.accept().await.expect("IDLE-Client");
        let server = TcpStream::connect(("127.0.0.1", imaps_port()))
            .await
            .expect("GreenMail");
        let (mut client_read, mut client_write) = client.into_split();
        let (mut server_read, mut server_write) = server.into_split();
        tokio::select! {
            result = tokio::io::copy(&mut client_read, &mut server_write) =>
                result.is_ok() || result.is_err_and(|error| error.kind() == std::io::ErrorKind::ConnectionReset),
            _ = tokio::io::copy(&mut server_read, &mut client_write) => false,
        }
    });
    let (ready_tx, ready_rx) = oneshot::channel();
    let idle = tokio::spawn(async move {
        wait_for_inbox_change_with(
            &account("localhost", port, "idlecancel"),
            TEST_PASSWORD,
            60,
            trusted("INBOX"),
            || {
                let _ = ready_tx.send(());
            },
        )
        .await
    });
    timeout(Duration::from_secs(10), ready_rx)
        .await
        .expect("IDLE bereit")
        .expect("IDLE fortgesetzt");
    idle.abort();
    assert!(idle.await.unwrap_err().is_cancelled());
    assert!(timeout(Duration::from_secs(5), proxy)
        .await
        .expect("Socket wurde geschlossen")
        .expect("Proxy-Task"));
}

#[tokio::test]
async fn tief_verschachtelte_multipart_nachricht_beendet_prozess_nicht() {
    let user = "deepmime";
    let mut raw = String::from(
        "From: a@example.org\r\nTo: test@example.org\r\nSubject: Tief\r\nMIME-Version: 1.0\r\n",
    );
    for n in 0..2000 {
        raw.push_str(&format!(
            "Content-Type: multipart/mixed; boundary=b{n}\r\n\r\n--b{n}\r\n"
        ));
    }
    raw.push_str("Content-Type: text/plain\r\n\r\nHallo\r\n");
    for n in (0..2000).rev() {
        raw.push_str(&format!("--b{n}--\r\n"));
    }
    append(user, "INBOX", &raw).await;
    let _result = fetch_inbox_with(
        &account("localhost", imaps_port(), user),
        TEST_PASSWORD,
        50,
        trusted("INBOX"),
    )
    .await;
}

#[tokio::test]
async fn live_snapshot_und_idle_nutzen_dieselbe_sitzung() {
    let user = "livesession";
    append(
        user,
        "INBOX",
        &plain_message("Vorher", "a@example.org", "eins"),
    )
    .await;
    let session = mail_transport::testing::open_live_inbox_with(
        &account("localhost", imaps_port(), user),
        TEST_PASSWORD,
        50,
        trusted("INBOX"),
    )
    .await
    .expect("Live öffnen");
    assert_eq!(session.snapshot().headers.len(), 1);
    let (ready_tx, ready_rx) = oneshot::channel();
    let wait = session.clone();
    let task = tokio::spawn(async move {
        mail_transport::testing::wait_live_with(&wait, 10, || {
            let _ = ready_tx.send(());
        })
        .await
    });
    timeout(Duration::from_secs(10), ready_rx)
        .await
        .unwrap()
        .unwrap();
    append(
        user,
        "INBOX",
        &plain_message("Neu", "b@example.org", "zwei"),
    )
    .await;
    assert_eq!(task.await.unwrap().unwrap(), IdleOutcome::Changed);
    assert_eq!(
        session.wait_for_change(1).await,
        Err(MailError::InvalidInput)
    );
}

#[tokio::test]
async fn bodystructure_batchfehler_isoliert_uid_und_idle_bleibt_funktionsfaehig() {
    use futures_util::TryStreamExt;
    use std::sync::{
        atomic::{AtomicUsize, Ordering},
        Arc,
    };

    let user = "bodyfallback";
    let invoice = concat!(
        "From: Shop <shop@example.org>\r\nTo: test@example.org\r\nSubject: Rechnung\r\n",
        "MIME-Version: 1.0\r\nContent-Type: multipart/mixed; boundary=beleg\r\n\r\n",
        "--beleg\r\nContent-Type: text/plain\r\n\r\nRechnung\r\n",
        "--beleg\r\nContent-Type: application/pdf; name=rechnung.pdf\r\n",
        "Content-Disposition: attachment; filename=rechnung.pdf\r\n\r\nPDF\r\n",
        "--beleg--\r\n"
    );
    append(user, "INBOX", invoice).await;
    // Above the parser's 32-level bound, but small enough for GreenMail to
    // build and return the actual BODYSTRUCTURE. Newest UID fails first.
    let mut deep = String::from(
        "From: a@example.org\r\nTo: test@example.org\r\nSubject: Tief\r\nMIME-Version: 1.0\r\n",
    );
    for n in 0..48 {
        deep.push_str(&format!(
            "Content-Type: multipart/mixed; boundary=b{n}\r\n\r\n--b{n}\r\n"
        ));
    }
    deep.push_str("Content-Type: text/plain\r\n\r\nHallo\r\n");
    for n in (0..48).rev() {
        deep.push_str(&format!("--b{n}--\r\n"));
    }
    append(user, "INBOX", &deep).await;

    // Prove the fixture exercises the actual batch-error path (not just a
    // successful FETCH with an empty structure).
    let mut raw = open_session(
        &account("localhost", imaps_port(), user),
        TEST_PASSWORD,
        trusted("INBOX"),
    )
    .await
    .unwrap();
    raw.examine("INBOX").await.unwrap();
    let batch_failed = timeout(Duration::from_secs(10), async {
        match raw.uid_fetch("1:*", "(UID BODYSTRUCTURE)").await {
            Ok(stream) => stream.try_collect::<Vec<_>>().await.is_err(),
            Err(_) => true,
        }
    })
    .await
    .expect("Batch muss antworten");
    assert!(
        batch_failed,
        "Die tiefe Nachricht muss den Parserfehler auslösen"
    );
    drop(raw);

    // A transparent TCP relay counts every opened TLS connection, without
    // inspecting traffic. A failed batch AND failed individual UID require
    // distinct replacement sockets before the good invoice and subsequent IDLE.
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let port = listener.local_addr().unwrap().port();
    let connects = Arc::new(AtomicUsize::new(0));
    let counter = connects.clone();
    let relay = tokio::spawn(async move {
        while let Ok((mut client, _)) = listener.accept().await {
            counter.fetch_add(1, Ordering::SeqCst);
            tokio::spawn(async move {
                let mut server = TcpStream::connect(("127.0.0.1", imaps_port()))
                    .await
                    .unwrap();
                let _ = tokio::io::copy_bidirectional(&mut client, &mut server).await;
            });
        }
    });

    let live = mail_transport::testing::open_live_inbox_with(
        &account("localhost", port, user),
        TEST_PASSWORD,
        50,
        trusted("INBOX"),
    )
    .await
    .expect("Fallback muss einen vollständigen Header-Snapshot liefern");
    let snapshot = live.snapshot();
    assert_eq!(snapshot.headers.len(), 2);
    assert_eq!(snapshot.headers[0].subject.as_deref(), Some("Tief"));
    assert!(snapshot.headers[0].signals.attachment_names.is_empty());
    assert_eq!(snapshot.headers[1].subject.as_deref(), Some("Rechnung"));
    assert_eq!(
        snapshot.headers[1].signals.attachment_names,
        ["rechnung.pdf"]
    );
    assert_eq!(connects.load(Ordering::SeqCst), 3);

    let (ready_tx, ready_rx) = oneshot::channel();
    let task = tokio::spawn(async move {
        mail_transport::testing::wait_live_with(&live, 10, || {
            let _ = ready_tx.send(());
        })
        .await
    });
    timeout(Duration::from_secs(10), ready_rx)
        .await
        .expect("IDLE bereit")
        .unwrap();
    tokio::time::sleep(Duration::from_millis(100)).await;
    assert!(
        !task.is_finished(),
        "IDLE muss auf eine neue Änderung warten"
    );
    append(
        user,
        "INBOX",
        &plain_message("Neu nach Fallback", "b@example.org", "Neu"),
    )
    .await;
    assert_eq!(
        timeout(Duration::from_secs(5), task)
            .await
            .expect("IDLE meldet Änderung")
            .unwrap()
            .unwrap(),
        IdleOutcome::Changed
    );
    assert_eq!(
        connects.load(Ordering::SeqCst),
        3,
        "IDLE nutzt die neue saubere Sitzung"
    );
    relay.abort();
}

#[tokio::test]
async fn fallback_budget_und_cache_begrenzen_60_defekte_strukturen() {
    use mail_transport::{BodyStructureState, KnownBodyStructure, KnownBodyStructures};
    use std::sync::{
        atomic::{AtomicUsize, Ordering},
        Arc,
    };

    let user = "budgetfallback";
    let mut seed = open_session(
        &account("localhost", imaps_port(), user),
        TEST_PASSWORD,
        trusted("INBOX"),
    )
    .await
    .unwrap();
    let invoice = concat!(
        "From: Shop <shop@example.org>\r\nTo: test@example.org\r\nSubject: Rechnung\r\n",
        "MIME-Version: 1.0\r\nContent-Type: multipart/mixed; boundary=beleg\r\n\r\n",
        "--beleg\r\nContent-Type: text/plain\r\n\r\nRechnung\r\n",
        "--beleg\r\nContent-Type: application/pdf; name=rechnung.pdf\r\n",
        "Content-Disposition: attachment; filename=rechnung.pdf\r\n\r\nPDF\r\n--beleg--\r\n",
    );
    // Oldest invoice; the limited fallback must prioritise this attachment hint.
    seed.append("INBOX", None, None, invoice.as_bytes())
        .await
        .unwrap();
    let mut deep = String::from(
        "From: a@example.org\r\nTo: test@example.org\r\nSubject: Tief\r\nMIME-Version: 1.0\r\n",
    );
    for n in 0..48 {
        deep.push_str(&format!(
            "Content-Type: multipart/mixed; boundary=b{n}\r\n\r\n--b{n}\r\n"
        ));
    }
    deep.push_str("Content-Type: text/plain\r\n\r\nHallo\r\n");
    for n in (0..48).rev() {
        deep.push_str(&format!("--b{n}--\r\n"));
    }
    for _ in 0..60 {
        seed.append("INBOX", None, None, deep.as_bytes())
            .await
            .unwrap();
    }
    let _ = seed.logout().await;

    // Each new TLS socket is one possible new LOGIN; no traffic inspection.
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let port = listener.local_addr().unwrap().port();
    let connects = Arc::new(AtomicUsize::new(0));
    let counter = connects.clone();
    let relay = tokio::spawn(async move {
        while let Ok((mut client, _)) = listener.accept().await {
            counter.fetch_add(1, Ordering::SeqCst);
            tokio::spawn(async move {
                let mut server = TcpStream::connect(("127.0.0.1", imaps_port()))
                    .await
                    .unwrap();
                let _ = tokio::io::copy_bidirectional(&mut client, &mut server).await;
            });
        }
    });
    let acc = account("localhost", port, user);
    let start = Instant::now();
    let live =
        mail_transport::testing::open_live_inbox_with(&acc, TEST_PASSWORD, 61, trusted("INBOX"))
            .await
            .expect("Header bleiben auch bei ausgeschöpftem Budget erhalten");
    assert!(start.elapsed() < Duration::from_secs(20));
    let before = connects.load(Ordering::SeqCst);
    assert!(
        (2..=4).contains(&before),
        "maximal 4 Logins, tatsächlich {before}"
    );
    let snapshot = live.snapshot();
    assert_eq!(snapshot.headers.len(), 61);
    let invoice = snapshot
        .headers
        .iter()
        .find(|h| h.subject.as_deref() == Some("Rechnung"))
        .unwrap();
    assert_eq!(invoice.signals.attachment_names, ["rechnung.pdf"]);
    assert_eq!(invoice.body_structure_state, BodyStructureState::Loaded);
    assert_eq!(
        snapshot
            .headers
            .iter()
            .filter(|h| h.body_structure_state == BodyStructureState::Unavailable)
            .count(),
        60
    );
    // The caller's persisted cache is represented here by its exact wire record.
    let known = KnownBodyStructures {
        uid_validity: snapshot.uid_validity,
        entries: snapshot
            .headers
            .iter()
            .map(|h| KnownBodyStructure {
                uid: h.uid,
                state: h.body_structure_state,
                attachment_names: h.signals.attachment_names.clone(),
            })
            .collect(),
    };
    drop(live);
    let second = mail_transport::testing::open_live_inbox_cached_with(
        &acc,
        TEST_PASSWORD,
        61,
        &known,
        trusted("INBOX"),
    )
    .await
    .unwrap();
    assert_eq!(second.snapshot(), snapshot);
    assert_eq!(
        connects.load(Ordering::SeqCst),
        before + 1,
        "kein neuer Fallback für bekannte UIDs"
    );
    drop(second);
    relay.abort();
}
