use crate::{HeaderSignals, SenderAuth};

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum Category {
    Wichtig,
    Rechnung,
    Vertrag,
    Ticket,
    AuthCode,
    Newsletter,
    System,
    Unreadable,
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
            Category::Unreadable => "Nicht lesbar",
        }
    }
}

pub struct MailInput<'a> {
    pub sender_address: Option<&'a str>,
    pub subject: Option<&'a str>,
    pub body_text: Option<&'a str>,
    pub has_list_unsubscribe: bool,
    pub list_id: Option<&'a str>,
    pub precedence: Option<&'a str>,
    pub auto_submitted: Option<&'a str>,
    pub attachment_names: &'a [String],
}

pub struct Classification {
    pub category: Category,
    pub on_pole: bool,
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

fn word_matches<'a>(
    text: &'a str,
    keyword: &'a str,
) -> impl Iterator<Item = (usize, &'a str)> + 'a {
    text.match_indices(keyword).filter(move |(start, matched)| {
        let end = start + matched.len();
        let starts_with_word = keyword.chars().next().is_some_and(char::is_alphanumeric);
        let ends_with_word = keyword
            .chars()
            .next_back()
            .is_some_and(char::is_alphanumeric);
        (!starts_with_word
            || !text[..*start]
                .chars()
                .next_back()
                .is_some_and(char::is_alphanumeric))
            && (!ends_with_word
                || !text[end..]
                    .chars()
                    .next()
                    .is_some_and(char::is_alphanumeric))
    })
}

fn contains_any<'a>(haystack: &str, needles: &'a [&'a str]) -> Option<&'a str> {
    needles
        .iter()
        .copied()
        .find(|needle| word_matches(haystack, needle).next().is_some())
}

fn has_amount(haystack: &str) -> bool {
    let currencies = ["chf", "eur", "usd", "€", "$", "gbp"];
    if contains_any(haystack, &currencies).is_some() {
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

// A candidate in the subject wins over an equally plausible body candidate.
// Within a source prefer proximity to a code label; ambiguous best matches
// remain visible as ordinary mail without a copyable code.
fn find_code(subject: Option<&str>, body: Option<&str>) -> Option<String> {
    fn candidates(text: &str) -> Vec<(String, Option<usize>)> {
        let chars: Vec<char> = text.chars().collect();
        let mut found = Vec::new();
        let mut start = 0;
        while start < chars.len() {
            if !chars[start].is_alphanumeric() {
                start += 1;
                continue;
            }
            let mut end = start + 1;
            while end < chars.len() && chars[end].is_alphanumeric() {
                end += 1;
            }
            let token: String = chars[start..end].iter().collect();
            if (4..=8).contains(&token.len())
                && token.chars().any(|c| c.is_ascii_digit())
                && token
                    .chars()
                    .all(|c| c.is_ascii_digit() || c.is_ascii_uppercase())
                && !token
                    .parse::<u32>()
                    .is_ok_and(|year| (1900..=2099).contains(&year) && token.len() == 4)
            {
                let context: String = chars[start.saturating_sub(65)..start]
                    .iter()
                    .collect::<String>()
                    .to_lowercase();
                let distance = [
                    "code",
                    "anmeldecode",
                    "bestätigungscode",
                    "verifizierungscode",
                    "sicherheitscode",
                    "lautet",
                    "is",
                    "ist",
                    ":",
                ]
                .iter()
                .flat_map(|marker| word_matches(&context, marker))
                .map(|(offset, matched)| context[offset + matched.len()..].chars().count())
                .filter(|distance| *distance <= 40)
                .min();
                found.push((start, token, distance));
            }
            start = end;
        }
        // A company name may be part of the actual instruction. Only trim
        // markers after the first contextual candidate or in a separate last
        // paragraph (a single paragraph is never treated as a footer).
        let first_contextual = found
            .iter()
            .find(|(_, _, distance)| distance.is_some())
            .map(|(start, _, _)| *start);
        let mut offset = 0;
        let mut previous_nonempty = false;
        let mut after_blank = false;
        let mut last_paragraph = None;
        for line in text.split_inclusive('\n') {
            if line.trim().is_empty() {
                if previous_nonempty {
                    after_blank = true;
                }
            } else {
                if after_blank {
                    last_paragraph = Some(offset);
                }
                previous_nonempty = true;
                after_blank = false;
            }
            offset += line.chars().count();
        }
        // Lowercase individual characters and retain their source indices;
        // some Unicode characters expand when lowercased.
        let mut lower = String::new();
        let mut positions = Vec::new();
        for (index, ch) in chars.iter().enumerate() {
            for lower_ch in ch.to_lowercase() {
                positions.extend(std::iter::repeat_n(index, lower_ch.len_utf8()));
                lower.push(lower_ch);
            }
        }
        let cutoff = ["©", "impressum", "postfach", "gmbh", "llc"]
            .iter()
            .flat_map(|marker| word_matches(&lower, marker))
            .map(|(byte, _)| positions[byte])
            .filter(|marker| {
                first_contextual.is_some_and(|first| *marker > first)
                    || last_paragraph.is_some_and(|last| *marker >= last)
            })
            .min()
            .unwrap_or(usize::MAX);
        found
            .into_iter()
            .filter(|(start, _, _)| *start < cutoff)
            .map(|(_, token, distance)| (token, distance))
            .collect()
    }

    let subject_candidates = candidates(subject.unwrap_or_default());
    let body_candidates = candidates(body.unwrap_or_default());
    for (items, contextual) in [
        (&subject_candidates, true),
        (&body_candidates, true),
        (&subject_candidates, false),
        (&body_candidates, false),
    ] {
        let best = items
            .iter()
            .filter_map(|(_, distance)| if contextual { *distance } else { Some(0) })
            .min();
        if let Some(best) = best {
            let mut codes: Vec<_> = items
                .iter()
                .filter(|(_, distance)| !contextual || *distance == Some(best))
                .map(|(code, _)| code.as_str())
                .collect();
            codes.sort_unstable();
            codes.dedup();
            return (codes.len() == 1).then(|| codes[0].to_owned());
        }
    }
    None
}

fn sender_local_part(sender_address: Option<&str>) -> String {
    sender_address
        .and_then(|address| address.split('@').next())
        .unwrap_or("")
        .to_lowercase()
}

const AUTH_KEYWORDS: &[&str] = &[
    "anmeldecode",
    "bestätigungscode",
    "verifizierungscode",
    "sicherheitscode",
    "security code",
    "code:",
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
const INVOICE_KEYWORDS: &[&str] = &["rechnung", "invoice", "facture", "fattura"];
const SECURITY_KEYWORDS: &[&str] = &[
    "kontoaktivität",
    "login-hinweis",
    "neuer login",
    "unbekannter login",
    "neue anmeldung",
    "verdächtige anmeldung",
    "sicherheitswarnung",
    "security alert",
    "new sign-in",
    "new login",
    "unusual sign-in",
    "suspicious activity",
    "passwort geändert",
    "password changed",
    "password reset",
    "passwort zurücksetzen",
];

pub fn classify(input: &MailInput) -> Classification {
    let hay = haystack(input);
    let attachments_lower: Vec<String> = input
        .attachment_names
        .iter()
        .map(|name| name.to_lowercase())
        .collect();

    if let Some(keyword) = contains_any(&hay, AUTH_KEYWORDS) {
        if let Some(code) = find_code(input.subject, input.body_text) {
            return Classification {
                category: Category::AuthCode,
                on_pole: true,
                reason: format!(
                    "Authentifizierung: Stichwort \"{keyword}\" und {}-stelliger Code erkannt",
                    code.len()
                ),
                extracted_code: Some(code),
            };
        }
        return Classification {
            category: Category::Wichtig,
            on_pole: true,
            reason: "Authentifizierung vermutet; kein eindeutiger Code erkannt".to_owned(),
            extracted_code: None,
        };
    }

    let invoice_signal = contains_any(&hay, INVOICE_KEYWORDS).is_some()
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
                .any(|name| name.ends_with(".pdf") && contains_any(name, &["rechnung"]).is_some()));
    if invoice_signal {
        return Classification {
            category: Category::Rechnung,
            on_pole: true,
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
            on_pole: false,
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
            on_pole: true,
            reason: if ticket_attachment {
                "Ticket: .pkpass/.ics-Anhang erkannt".to_owned()
            } else {
                "Ticket: Buchungs-Stichwörter erkannt".to_owned()
            },
            extracted_code: None,
        };
    }

    let bulk = input
        .precedence
        .is_some_and(|value| matches!(value.trim().to_ascii_lowercase().as_str(), "bulk" | "list"));
    if input.has_list_unsubscribe || bulk {
        return Classification {
            category: Category::Newsletter,
            on_pole: false,
            reason: "Newsletter: List-Unsubscribe oder Precedence bulk/list vorhanden".to_owned(),
            extracted_code: None,
        };
    }
    if input.list_id.is_some() {
        return Classification {
            category: Category::Wichtig,
            on_pole: true,
            reason: "Mailingliste".to_owned(),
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
        "ci",
        "pipeline",
    ];
    let security = contains_any(&hay, SECURITY_KEYWORDS).is_some();
    let automated = input.auto_submitted.is_some_and(|value| {
        let token = value.split(';').next().unwrap_or_default().trim();
        !token.is_empty() && !token.eq_ignore_ascii_case("no")
    });
    if security
        || automated
        || contains_any(&local, &system_senders).is_some()
        || contains_any(&hay, &system_keywords).is_some()
    {
        return Classification {
            category: Category::System,
            on_pole: security,
            reason: format!(
                "Systemmail: Auto-Submitted, Absender \"{local}\" oder System-Stichwort"
            ),
            extracted_code: None,
        };
    }

    Classification {
        category: Category::Wichtig,
        on_pole: true,
        reason: "Keine Massenversand-/System-Signale; als persönliche Korrespondenz angenommen"
            .to_owned(),
        extracted_code: None,
    }
}

/// Increment whenever classification rules or their output change.
#[uniffi::export]
pub fn classification_rules_version() -> u32 {
    5
}

/// Stable UniFFI projection of the shared classification rules.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct MailClassification {
    pub category: Category,
    pub on_pole: bool,
    pub reason: String,
    pub extracted_code: Option<String>,
}

#[uniffi::export]
pub fn classify_message(
    sender_address: Option<String>,
    subject: Option<String>,
    body_text: Option<String>,
    signals: HeaderSignals,
) -> MailClassification {
    // This is an internal parser state, not a magic subject supplied by a sender.
    if signals.header_unreadable {
        return MailClassification {
            category: Category::Unreadable,
            on_pole: false,
            reason: "Kopfzeilen konnten nicht gelesen werden".to_owned(),
            extracted_code: None,
        };
    }
    let input = MailInput {
        sender_address: sender_address.as_deref(),
        subject: subject.as_deref(),
        body_text: body_text.as_deref(),
        has_list_unsubscribe: signals.list_unsubscribe.is_some(),
        list_id: signals.list_id.as_deref(),
        precedence: signals.precedence.as_deref(),
        auto_submitted: signals.auto_submitted.as_deref(),
        attachment_names: &signals.attachment_names,
    };
    let mut result = classify(&input);
    let text = haystack(&input);
    let sensitive = [AUTH_KEYWORDS, INVOICE_KEYWORDS, SECURITY_KEYWORDS]
        .iter()
        .any(|keywords| contains_any(&text, keywords).is_some());
    if signals.sender_auth == SenderAuth::Fail {
        result.on_pole = false;
        result.reason = "Absender nicht bestätigt".to_owned();
    } else if signals.sender_auth != SenderAuth::Pass
        && (sensitive
            || matches!(
                result.category,
                Category::AuthCode | Category::Rechnung | Category::System
            ))
    {
        result.on_pole = false;
    }
    MailClassification {
        category: result.category,
        on_pole: result.on_pole,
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
            list_id: None,
            precedence: None,
            auto_submitted: None,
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
            Some("Code 1234, Code 987654".to_owned()),
            HeaderSignals::default(),
        );
        assert_eq!(result.category, Category::Wichtig);
        assert_eq!(result.extracted_code, None);
    }

    #[test]
    fn firmenname_im_code_satz_ist_keine_fusszeile() {
        assert_eq!(
            find_code(Some("Ihr Code bei Muster GmbH lautet 482913"), None),
            Some("482913".to_owned())
        );
        assert_eq!(
            find_code(None, Some("Ihr Code bei Muster GmbH lautet 482913")),
            Some("482913".to_owned())
        );
        assert_eq!(
            find_code(
                None,
                Some("Ihr Code lautet 482913.\n\nMuster GmbH, Postfach 1180")
            ),
            Some("482913".to_owned())
        );
        assert_eq!(
            find_code(
                None,
                Some("Ihr Code steht noch aus.\n\nPostfach 1180, 56401 Montabaur")
            ),
            None
        );
    }

    #[test]
    fn code_mails_with_gmail_and_gmx_footers() {
        for (subject, body, expected) in [
            (
                "Ihr Bestätigungscode",
                "Ihr Bestätigungscode lautet 482913.\n\n© 2026 Google LLC",
                "482913",
            ),
            (
                "GMX Sicherheitscode",
                "Code: 739204\n… Postfach 1180, 56401 Montabaur",
                "739204",
            ),
        ] {
            let result = classify(&input(None, Some(subject), Some(body), false, &[]));
            assert_eq!(result.extracted_code.as_deref(), Some(expected));
        }
    }

    #[test]
    fn code_prefers_subject_and_context_and_ignores_years() {
        assert_eq!(
            find_code(Some("Code: 123456"), Some("Code: 654321")),
            Some("123456".to_owned())
        );
        assert_eq!(
            find_code(None, Some("Bestellnummer 1234, Code 987654")),
            Some("987654".to_owned())
        );
        assert_eq!(find_code(None, Some("Code: 2026. © 2025 Google LLC")), None);
        assert_eq!(find_code(None, Some("Code 1234, Code 987654")), None);
    }

    #[test]
    fn keyword_boundaries_prevent_hotpot_and_compound_false_positives() {
        for subject in [
            "Hotpot heute à la carte",
            "Despotie",
            "Pipelinebau",
            "Abrechnung ohne Betrag",
        ] {
            let result = classify(&input(None, Some(subject), Some("CHF 55"), false, &[]));
            assert_eq!(result.category, Category::Wichtig);
            assert!(!result.reason.contains("Authentifizierung"));
        }
        assert_eq!(contains_any("otp: 123456", &["otp"]), Some("otp"));
        assert_eq!(
            find_code(None, Some("Code 482913 postcode 56401")),
            Some("482913".to_owned())
        );
        assert_eq!(
            contains_any("die rechnung, bitte", &["rechnung"]),
            Some("rechnung")
        );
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
    fn header_signals_classify_without_body() {
        for signals in [
            HeaderSignals {
                list_unsubscribe: Some("<mailto:list@example.org>".to_owned()),
                ..Default::default()
            },
            HeaderSignals {
                precedence: Some("bulk".to_owned()),
                ..Default::default()
            },
            HeaderSignals {
                precedence: Some("LIST".to_owned()),
                ..Default::default()
            },
        ] {
            let result = classify_message(None, Some("Ausgabe".to_owned()), None, signals);
            assert_eq!(result.category, Category::Newsletter);
        }
        let auto = |value: &str| {
            classify_message(
                None,
                None,
                None,
                HeaderSignals {
                    auto_submitted: Some(value.to_owned()),
                    ..Default::default()
                },
            )
        };
        assert_eq!(
            auto("auto-generated; owner=mail").category,
            Category::System
        );
        assert_eq!(auto("no").category, Category::Wichtig);
    }

    #[test]
    fn list_id_allein_ist_menschliche_mailingliste() {
        let list = HeaderSignals {
            list_id: Some("<eltern.schule.example>".to_owned()),
            ..Default::default()
        };
        let result = classify_message(
            Some("eltern@example.org".to_owned()),
            Some("Treffen am Samstag".to_owned()),
            None,
            list.clone(),
        );
        assert_eq!(result.category, Category::Wichtig);
        assert!(result.on_pole);
        assert_eq!(result.reason, "Mailingliste");
        for signals in [
            HeaderSignals {
                list_unsubscribe: Some("<mailto:leave@example.org>".to_owned()),
                ..list.clone()
            },
            HeaderSignals {
                precedence: Some("list".to_owned()),
                ..list
            },
        ] {
            let result = classify_message(None, Some("Treffen".to_owned()), None, signals);
            assert_eq!(
                (result.category, result.on_pole),
                (Category::Newsletter, false)
            );
        }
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
        assert!(result.on_pole);
    }

    #[test]
    fn pole_position_is_decided_once_by_rust() {
        for (subject, expected, on_pole) in [
            ("Hallo", Category::Wichtig, true),
            ("Rechnung: CHF 55", Category::Rechnung, false),
            ("Vertragsbestätigung", Category::Vertrag, false),
            ("Buchungsbestätigung Flug", Category::Ticket, true),
            ("Ihr Code: 482913", Category::AuthCode, false),
            ("Ihr Code", Category::Wichtig, false),
            ("Ihre Rechnung", Category::Wichtig, false),
            ("Newsletter abmelden", Category::Wichtig, true),
            ("Build fehlgeschlagen", Category::System, false),
            ("Sicherheitswarnung: neuer Login", Category::System, false),
        ] {
            let result = classify_message(
                None,
                Some(subject.to_owned()),
                None,
                HeaderSignals::default(),
            );
            assert_eq!(
                (result.category, result.on_pole),
                (expected, on_pole),
                "{subject}"
            );
        }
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

#[cfg(test)]
mod property_tests {
    use super::*;
    use proptest::prelude::*;
    proptest! {
        #![proptest_config(ProptestConfig::with_cases(64))]
        #[test]
        fn classification_handles_arbitrary_text(subject in ".{0,512}", body in ".{0,1024}", sender in ".{0,128}") {
            let _ = find_code(Some(&subject), Some(&body));
            let _ = classify_message(Some(sender), Some(subject), Some(body), HeaderSignals::default());
        }
    }
}
