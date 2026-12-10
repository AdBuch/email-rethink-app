use mail_transport::classify::{classify, Classification, MailInput};
use std::path::{Path, PathBuf};

struct Entry {
    source: String,
    sender: Option<String>,
    subject: Option<String>,
    classification: Classification,
}

fn default_samples_dir() -> PathBuf {
    Path::new(env!("CARGO_MANIFEST_DIR")).join("examples/samples")
}

fn parse_args() -> (bool, PathBuf) {
    let mut greenmail = false;
    let mut samples = default_samples_dir();
    let mut args = std::env::args().skip(1);
    while let Some(arg) = args.next() {
        match arg.as_str() {
            "--greenmail" => greenmail = true,
            "--samples" => {
                if let Some(dir) = args.next() {
                    samples = PathBuf::from(dir);
                }
            }
            other if other.starts_with("--samples=") => {
                samples = PathBuf::from(&other["--samples=".len()..]);
            }
            "--help" | "-h" => {
                println!("Aufruf: poc [--greenmail] [--samples <verzeichnis>]");
                println!("  ohne --greenmail: liest .eml-Dateien aus <verzeichnis> (offline)");
                println!("  mit --greenmail:   spielt die Beispieldateien in GreenMail ein und");
                println!(
                    "                    liest sie per IMAPS zurueck (braucht Feature test-ca)"
                );
                std::process::exit(0);
            }
            other => {
                eprintln!("unbekanntes Argument: {other}");
                std::process::exit(2);
            }
        }
    }
    (greenmail, samples)
}

fn sample_files(dir: &Path) -> Vec<PathBuf> {
    let mut files: Vec<PathBuf> = std::fs::read_dir(dir)
        .unwrap_or_else(|error| panic!("Beispielverzeichnis {dir:?} nicht lesbar: {error}"))
        .map(|entry| entry.expect("Lesefehler").path())
        .filter(|path| path.extension().is_some_and(|ext| ext == "eml"))
        .collect();
    files.sort();
    files
}

fn classify_eml(bytes: &[u8], source: &str) -> Entry {
    let message = mail_parser::MessageParser::default()
        .parse(bytes)
        .unwrap_or_else(|| panic!("{source} ist keine parsebare Mail"));
    let sender = message
        .from()
        .and_then(|from| from.mailboxes().next())
        .and_then(|mailbox| mailbox.address().map(str::to_owned));
    let subject = message.subject().map(str::to_owned);
    let body = message.body_text(0).map(|text| text.into_owned());
    let has_list_unsubscribe = message.headers().get("list-unsubscribe").is_some();
    let attachments: Vec<String> = message
        .attachments()
        .filter_map(|part| part.attachment_name().map(str::to_owned))
        .collect();
    let input = MailInput {
        sender_address: sender.as_deref(),
        subject: subject.as_deref(),
        body_text: body.as_deref(),
        has_list_unsubscribe,
        list_id: message
            .headers()
            .value("list-id")
            .and_then(|value| value.as_text()),
        precedence: message
            .headers()
            .value("precedence")
            .and_then(|value| value.as_text()),
        auto_submitted: message
            .headers()
            .value("auto-submitted")
            .and_then(|value| value.as_text()),
        attachment_names: &attachments,
    };
    let classification = classify(&input);
    Entry {
        source: source.to_owned(),
        sender,
        subject,
        classification,
    }
}

fn run_offline(samples_dir: &Path) -> Vec<Entry> {
    sample_files(samples_dir)
        .iter()
        .map(|path| {
            let bytes = std::fs::read(path)
                .unwrap_or_else(|error| panic!("{path:?} nicht lesbar: {error}"));
            classify_eml(&bytes, &path.file_name().unwrap().to_string_lossy())
        })
        .collect()
}

#[cfg(feature = "test-ca")]
async fn run_greenmail(samples_dir: &Path) -> Vec<Entry> {
    use mail_transport::testing::{fetch_body_with, fetch_inbox_with, open_session, TestOptions};
    use mail_transport::ImapAccount;
    use std::time::Duration;

    const TEST_PASSWORD: &str = "nur-lokaler-test";

    let port: u16 = std::env::var("GREENMAIL_IMAPS_PORT")
        .ok()
        .and_then(|value| value.parse().ok())
        .unwrap_or(3993);
    let user = std::env::var("GREENMAIL_POC_USER").unwrap_or_else(|_| "poc".to_owned());
    let ca_path = std::env::var("GREENMAIL_CA_PEM")
        .unwrap_or_else(|_| "../../tests/greenmail/certs/ca.pem".to_owned());
    let ca_pem = std::fs::read(&ca_path)
        .unwrap_or_else(|error| panic!("Test-CA {ca_path} nicht lesbar: {error}"));

    let account = ImapAccount {
        host: "localhost".to_owned(),
        port,
        username: user.clone(),
    };
    let options = TestOptions {
        ca_pem: Some(ca_pem),
        timeout: Duration::from_secs(20),
        mailbox: "INBOX".to_owned(),
    };

    {
        let mut session = open_session(&account, TEST_PASSWORD, options.clone())
            .await
            .expect("Sitzung zum Anlegen der Beispieldaten");
        for path in sample_files(samples_dir) {
            let bytes = std::fs::read(&path)
                .unwrap_or_else(|error| panic!("{path:?} nicht lesbar: {error}"));
            session
                .append("INBOX", None, None, &bytes)
                .await
                .unwrap_or_else(|error| panic!("APPEND {path:?}: {error}"));
        }
        let _ = session.logout().await;
    }

    let snapshot = fetch_inbox_with(&account, TEST_PASSWORD, 50, options.clone())
        .await
        .expect("Abruf des Posteingangs");

    let mut entries = Vec::new();
    for header in &snapshot.headers {
        let body = fetch_body_with(
            &account,
            TEST_PASSWORD,
            snapshot.uid_validity,
            header.uid,
            options.clone(),
        )
        .await
        .expect("Abruf des Inhalts");
        let input = MailInput {
            sender_address: header.sender_address.as_deref(),
            subject: header.subject.as_deref(),
            body_text: body.text.as_deref(),
            has_list_unsubscribe: header.signals.list_unsubscribe.is_some(),
            list_id: header.signals.list_id.as_deref(),
            precedence: header.signals.precedence.as_deref(),
            auto_submitted: header.signals.auto_submitted.as_deref(),
            attachment_names: &header.signals.attachment_names,
        };
        entries.push(Entry {
            source: format!("uid {}", header.uid),
            sender: header.sender_address.clone(),
            subject: header.subject.clone(),
            classification: classify(&input),
        });
    }
    entries
}

fn print_report(entries: &[Entry]) {
    let pole: Vec<&Entry> = entries
        .iter()
        .filter(|entry| entry.classification.category.pole_position())
        .collect();
    let ablage: Vec<&Entry> = entries
        .iter()
        .filter(|entry| !entry.classification.category.pole_position())
        .collect();

    println!("================ POLE POSITION ================");
    if pole.is_empty() {
        println!("(leer)");
    }
    for entry in &pole {
        let c = &entry.classification;
        println!(
            "[{}] {} <{}>",
            c.category.label(),
            entry.subject.as_deref().unwrap_or("(ohne Betreff)"),
            entry.sender.as_deref().unwrap_or("?")
        );
        println!("    Warum hier? {}", c.reason);
        if let Some(code) = &c.extracted_code {
            println!("    Code: {code}");
        }
    }
    println!();
    println!("=================== ABLAGE =====================");
    if ablage.is_empty() {
        println!("(leer)");
    }
    for entry in &ablage {
        let c = &entry.classification;
        println!(
            "[{}] {} <{}>  ({})",
            c.category.label(),
            entry.subject.as_deref().unwrap_or("(ohne Betreff)"),
            entry.sender.as_deref().unwrap_or("?"),
            entry.source
        );
        println!("    Warum hier? {}", c.reason);
    }
    println!();
    println!(
        "{} Mails klassifiziert: {} Pole Position, {} Ablage",
        entries.len(),
        pole.len(),
        ablage.len()
    );
}

#[tokio::main]
async fn main() {
    let (greenmail, samples_dir) = parse_args();
    let entries = if greenmail {
        #[cfg(feature = "test-ca")]
        {
            run_greenmail(&samples_dir).await
        }
        #[cfg(not(feature = "test-ca"))]
        {
            eprintln!("--greenmail braucht das Cargo-Feature test-ca:");
            eprintln!("  cargo run --features test-ca --example poc -- --greenmail");
            eprintln!("(ohne Docker: offline-Modus mit --samples <dir> nutzen)");
            std::process::exit(2);
        }
    } else {
        run_offline(&samples_dir)
    };
    print_report(&entries);
}
