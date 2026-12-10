#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Category {
    Wichtig,
    Rechnung,
    Vertrag,
    Ticket,
    AuthCode,
    Newsletter,
    System,
}

impl Category {
    pub fn label(self) -> &'static str {
        match self {
            Category::Wichtig => "Wichtig",
            Category::Rechnung => "Rechnung",
            Category::Vertrag => "Vertrag",
            Category::Ticket => "Ticket",
            Category::AuthCode => "Code",
            Category::Newsletter => "Newsletter",
            Category::System => "Systemmail",
        }
    }

    pub fn pole_position(self) -> bool {
        matches!(
            self,
            Category::Wichtig | Category::Rechnung | Category::Ticket
        )
    }
}

pub struct MailInput<'a> {
    pub sender_address: Option<&'a str>,
    pub subject: Option<&'a str>,
    pub body_text: Option<&'a str>,
    pub has_list_unsubscribe: bool,
    pub attachment_names: &'a [String],
}

pub struct Classification {
    pub category: Category,
    pub reason: String,
    pub extracted_code: Option<String>,
}

fn haystack(input: &MailInput) -> String {
    let mut text = String::new();
    if let Some(subject) = input.subject {
        text.push_str(subject);
        text.push(' ');
    }
    if let Some(body) = input.body_text {
        text.push_str(body);
    }
    text.to_lowercase()
}

fn contains_any<'a>(haystack: &str, needles: &'a [&'a str]) -> Option<&'a str> {
    needles
        .iter()
        .copied()
        .find(|needle| haystack.contains(*needle))
}

fn has_amount(haystack: &str) -> bool {
    let currencies = ["chf", "eur", "usd", "€", "$", "gbp"];
    if currencies.iter().any(|c| haystack.contains(c)) {
        return true;
    }
    let bytes = haystack.as_bytes();
    bytes.windows(4).any(|w| {
        w[0].is_ascii_digit()
            && w[1].is_ascii_digit()
            && (w[2] == b'.' || w[2] == b',')
            && w[3].is_ascii_digit()
    })
}

fn find_code(subject: Option<&str>, body: Option<&str>) -> Option<String> {
    let mut text = String::new();
    if let Some(subject) = subject {
        text.push_str(subject);
        text.push(' ');
    }
    if let Some(body) = body {
        text.push_str(body);
    }
    // Prefer a single unambiguous candidate. Words such as "Hallo" are
    // never codes; multiple distinct numbers require manual inspection.
    let mut candidates: Vec<&str> = text
        .split(|c: char| !c.is_ascii_alphanumeric())
        .filter(|token| {
            let len = token.len();
            (4..=8).contains(&len)
                && token.chars().any(|c| c.is_ascii_digit())
                && token
                    .chars()
                    .all(|c| c.is_ascii_digit() || c.is_ascii_uppercase())
        })
        .collect();
    candidates.sort_unstable();
    candidates.dedup();
    if candidates.len() == 1 {
        Some(candidates[0].to_owned())
    } else {
        None
    }
}

fn sender_local_part(sender_address: Option<&str>) -> String {
    sender_address
        .and_then(|address| address.split('@').next())
        .unwrap_or("")
        .to_lowercase()
}

pub fn classify(input: &MailInput) -> Classification {
    let hay = haystack(input);
    let attachments_lower: Vec<String> = input
        .attachment_names
        .iter()
        .map(|name| name.to_lowercase())
        .collect();

    let auth_keywords = [
        "anmeldecode",
        "bestätigungscode",
        "verifizierungscode",
        "verification code",
        "login-code",
        "login code",
        "ihr code",
        "your code",
        "otp",
        "two-factor",
        "2fa",
        "zweifaktor",
    ];
    if let Some(keyword) = contains_any(&hay, &auth_keywords) {
        if let Some(code) = find_code(input.subject, input.body_text) {
            return Classification {
                category: Category::AuthCode,
                reason: format!(
                    "Authentifizierung: Stichwort \"{keyword}\" und {}-stelliger Code erkannt",
                    code.len()
                ),
                extracted_code: Some(code),
            };
        }
        return Classification {
            category: Category::Wichtig,
            reason: "Authentifizierung vermutet; kein eindeutiger Code erkannt".to_owned(),
            extracted_code: None,
        };
    }

    let invoice_keywords = ["rechnung", "invoice", "facture", "fattura"];
    let invoice_signal = contains_any(&hay, &invoice_keywords).is_some()
        && (has_amount(&hay)
            || contains_any(
                &hay,
                &[
                    "fällig",
                    "faellig",
                    "due date",
                    "einzahlungsschein",
                    "qr-bill",
                    "qr-rechnung",
                ],
            )
            .is_some()
            || attachments_lower
                .iter()
                .any(|name| name.ends_with(".pdf") && name.contains("rechnung")));
    if invoice_signal {
        return Classification {
            category: Category::Rechnung,
            reason: "Rechnung: Rechnungs-Stichwort mit Betrag/Fälligkeit oder Rechnungs-PDF"
                .to_owned(),
            extracted_code: None,
        };
    }

    let contract_keywords = [
        "vertrag",
        "vertragsbestätigung",
        "police",
        "agb",
        "kündigung",
        "kuendigung",
        "kündigungsfrist",
        "laufzeit",
        "docusign",
        "adobe sign",
        "e-signatur",
    ];
    if let Some(keyword) = contains_any(&hay, &contract_keywords) {
        return Classification {
            category: Category::Vertrag,
            reason: format!("Vertrag: Stichwort \"{keyword}\""),
            extracted_code: None,
        };
    }

    let ticket_attachment = attachments_lower
        .iter()
        .any(|name| name.ends_with(".pkpass") || name.ends_with(".ics"));
    let ticket_keywords = [
        "buchungsbestätigung",
        "buchungsbestaetigung",
        "boarding pass",
        "bordkarte",
        "eintrittskarte",
        "buchungsnummer",
        "booking reference",
        "reservation",
    ];
    let ticket_signal = ticket_attachment
        || (contains_any(&hay, &ticket_keywords).is_some()
            && contains_any(
                &hay,
                &["ticket", "flug", "reservierung", "veranstaltung", "event"],
            )
            .is_some());
    if ticket_signal {
        return Classification {
            category: Category::Ticket,
            reason: if ticket_attachment {
                "Ticket: .pkpass/.ics-Anhang erkannt".to_owned()
            } else {
                "Ticket: Buchungs-Stichwörter erkannt".to_owned()
            },
            extracted_code: None,
        };
    }

    if input.has_list_unsubscribe {
        return Classification {
            category: Category::Newsletter,
            reason: "Newsletter: List-Unsubscribe-Header vorhanden (Massenversand)".to_owned(),
            extracted_code: None,
        };
    }
    if contains_any(&hay, &["newsletter"]).is_some()
        && contains_any(&hay, &["abmelden", "unsubscribe"]).is_some()
    {
        return Classification {
            category: Category::Newsletter,
            reason: "Newsletter: Newsletter-Inhalt mit Abmeldelink".to_owned(),
            extracted_code: None,
        };
    }

    let local = sender_local_part(input.sender_address);
    let system_senders = [
        "noreply",
        "no-reply",
        "donotreply",
        "no_reply",
        "mailer-daemon",
        "postmaster",
    ];
    let system_keywords = [
        "build fehlgeschlagen",
        "kontoaktivität",
        "login-hinweis",
        "automatisch generiert",
        "do not reply",
        "ci ",
        "pipeline",
    ];
    if system_senders.iter().any(|s| local.contains(s))
        || contains_any(&hay, &system_keywords).is_some()
    {
        return Classification {
            category: Category::System,
            reason: format!("Systemmail: Absender \"{local}\" oder System-Stichwort"),
            extracted_code: None,
        };
    }

    Classification {
        category: Category::Wichtig,
        reason: "Keine Massenversand-/System-Signale; als persönliche Korrespondenz angenommen"
            .to_owned(),
        extracted_code: None,
    }
}

/// Stable UniFFI projection of the shared classification rules.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct MailClassification {
    pub category: String,
    pub reason: String,
    pub extracted_code: Option<String>,
}

#[uniffi::export]
pub fn classify_message(
    sender_address: Option<String>,
    subject: Option<String>,
    body_text: Option<String>,
    has_list_unsubscribe: bool,
    attachment_names: Vec<String>,
) -> MailClassification {
    let result = classify(&MailInput {
        sender_address: sender_address.as_deref(),
        subject: subject.as_deref(),
        body_text: body_text.as_deref(),
        has_list_unsubscribe,
        attachment_names: &attachment_names,
    });
    MailClassification {
        category: result.category.label().to_owned(),
        reason: result.reason,
        extracted_code: result.extracted_code,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn input<'a>(
        sender: Option<&'a str>,
        subject: Option<&'a str>,
        body: Option<&'a str>,
        list_unsubscribe: bool,
        attachments: &'a [String],
    ) -> MailInput<'a> {
        MailInput {
            sender_address: sender,
            subject,
            body_text: body,
            has_list_unsubscribe: list_unsubscribe,
            attachment_names: attachments,
        }
    }

    #[test]
    fn code_mail_wird_erkannt_und_code_extrahiert() {
        let result = classify(&input(
            Some("noreply@github.example"),
            Some("Ihr Anmeldecode für GitHub"),
            Some("Ihr Code lautet 482913. Gültig für 15 Minuten."),
            false,
            &[],
        ));
        assert_eq!(result.category, Category::AuthCode);
        assert_eq!(result.extracted_code.as_deref(), Some("482913"));
    }

    #[test]
    fn ambiguous_authentication_stays_visible_without_copyable_code() {
        let result = classify_message(
            Some("noreply@example.org".to_owned()),
            Some("Ihr Code".to_owned()),
            Some("Bestellnummer 1234, Code 987654".to_owned()),
            false,
            vec![],
        );
        assert_eq!(result.category, "Wichtig");
        assert_eq!(result.extracted_code, None);
    }

    #[test]
    fn rechnung_mit_betrag_und_faelligkeit() {
        let result = classify(&input(
            Some("rechnung@sunrise.example"),
            Some("Ihre Rechnung Nr. 2026-118"),
            Some("Betrag: CHF 59.90, fällig am 05.12.2026."),
            false,
            &["rechnung-2026-118.pdf".to_owned()],
        ));
        assert_eq!(result.category, Category::Rechnung);
    }

    #[test]
    fn vertrag_mit_kuendigungsfrist() {
        let result = classify(&input(
            Some("kundendienst@versicherung.example"),
            Some("Vertragsbestätigung Police 4711"),
            Some("Kündigungsfrist: 3 Monate. Laufzeit: 12 Monate."),
            false,
            &[],
        ));
        assert_eq!(result.category, Category::Vertrag);
    }

    #[test]
    fn ticket_mit_pkpass_anhang() {
        let result = classify(&input(
            Some("info@swiss.example"),
            Some("Buchungsbestätigung LX1234"),
            Some("Buchungsnummer ABC123."),
            false,
            &["boarding-pass.pkpass".to_owned()],
        ));
        assert_eq!(result.category, Category::Ticket);
    }

    #[test]
    fn newsletter_mit_list_unsubscribe() {
        let result = classify(&input(
            Some("news@technews.example"),
            Some("TechNews Weekly #87"),
            Some("Die neueste Ausgabe. Abmelden jederzeit möglich."),
            true,
            &[],
        ));
        assert_eq!(result.category, Category::Newsletter);
    }

    #[test]
    fn systemmail_von_noreply() {
        let result = classify(&input(
            Some("noreply@ci.example"),
            Some("Build #421 fehlgeschlagen"),
            Some("Der Build auf main ist fehlgeschlagen."),
            false,
            &[],
        ));
        assert_eq!(result.category, Category::System);
    }

    #[test]
    fn persoenliche_mail_landet_auf_pole_position() {
        let result = classify(&input(
            Some("anna@example.org"),
            Some("Weekend planen?"),
            Some("Hast du Lust am Samstag wandern zu gehen?"),
            false,
            &[],
        ));
        assert_eq!(result.category, Category::Wichtig);
        assert!(result.category.pole_position());
    }

    #[test]
    fn code_hat_prioritaet_vor_system_absender() {
        let result = classify(&input(
            Some("no-reply@bank.example"),
            Some("Bestätigungscode für die Anmeldung"),
            Some("Code: 9917"),
            false,
            &[],
        ));
        assert_eq!(result.category, Category::AuthCode);
    }
}
