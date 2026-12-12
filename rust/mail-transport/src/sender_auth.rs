//! Ausschliesslich der oberste Authentication-Results-Header ist vertrauenswürdig.
use crate::SenderAuth;

// Erst nach Verifikation eines echten GMX-Headers konfigurieren.
const GMX_AUTHSERV_ID: Option<&str> = None;

pub(crate) fn evaluate(host: &str, raw: &[u8], from: Option<&str>) -> SenderAuth {
    let trusted = match host.to_ascii_lowercase().as_str() {
        "imap.gmail.com" => Some("mx.google.com"),
        "imap.gmx.net" | "imap.gmx.com" => GMX_AUTHSERV_ID,
        _ => None,
    };
    let Some(trusted) = trusted else {
        return SenderAuth::Unknown;
    };
    let Some(domain) = from.and_then(|address| address.rsplit_once('@').map(|(_, domain)| domain))
    else {
        return SenderAuth::Unknown;
    };
    let raw = String::from_utf8_lossy(raw);
    let mut header = String::new();
    for line in raw.lines() {
        if line.is_empty() {
            break;
        }
        if !header.is_empty() {
            if line.starts_with([' ', '\t']) {
                header.push(' ');
                header.push_str(line.trim());
                continue;
            }
            break;
        }
        if let Some((name, value)) = line.split_once(':') {
            if name.eq_ignore_ascii_case("Authentication-Results") {
                header = format!(" {}", value.trim());
            }
        }
    }
    // Kommentare entfernen, damit eingebettete Methoden keine Resultate vortäuschen.
    let mut clean = String::new();
    let mut depth: usize = 0;
    let mut escaped = false;
    for c in header.chars() {
        if escaped {
            escaped = false;
            continue;
        }
        match c {
            '\\' if depth > 0 => escaped = true,
            '(' => depth += 1,
            ')' if depth > 0 => depth -= 1,
            '"' | ')' if depth == 0 => return SenderAuth::Unknown,
            _ if depth == 0 => clean.push(c),
            _ => {}
        }
    }
    if depth != 0 {
        return SenderAuth::Unknown;
    }
    let mut clauses = clean.split(';');
    if !clauses
        .next()
        .is_some_and(|id| id.trim().eq_ignore_ascii_case(trusted))
    {
        return SenderAuth::Unknown;
    }
    let mut dkim_pass = false;
    let mut dmarc = None;
    for clause in clauses {
        let mut tokens = clause.split_whitespace();
        let method = tokens.next().unwrap_or_default().to_ascii_lowercase();
        if let Some(result) = method.strip_prefix("dmarc=") {
            let auth = match result {
                "pass" => SenderAuth::Pass,
                "fail" => SenderAuth::Fail,
                _ => SenderAuth::Unknown,
            };
            if dmarc.replace(auth).is_some() {
                return SenderAuth::Unknown;
            }
        } else if method == "dkim=pass" {
            dkim_pass |= tokens.any(|token| {
                token.split_once('=').is_some_and(|(key, value)| {
                    (key.eq_ignore_ascii_case("header.d") && value.eq_ignore_ascii_case(domain))
                        || (key.eq_ignore_ascii_case("header.i")
                            && value
                                .strip_prefix('@')
                                .is_some_and(|identity| identity.eq_ignore_ascii_case(domain)))
                })
            });
        }
    }
    dmarc.unwrap_or(if dkim_pass {
        SenderAuth::Pass
    } else {
        SenderAuth::Unknown
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn gmail_dkim_identity_ohne_dmarc_ist_aligned() {
        let raw = concat!(
            "Authentication-Results: mx.google.com; dkim=pass header.i=@example.org ",
            "header.s=s1 header.b=AbC123; spf=pass ",
            "(google.com: domain of a@example.org designates 192.0.2.1 as permitted sender) ",
            "smtp.mailfrom=a@example.org"
        );
        let from = Some("a@example.org");
        let auth = evaluate("imap.gmail.com", raw.as_bytes(), from);
        assert_eq!(auth, SenderAuth::Pass);
        assert_eq!(
            evaluate("imap.gmail.com", raw.as_bytes(), Some("a@EXAMPLE.ORG")),
            SenderAuth::Pass
        );
        assert_eq!(
            evaluate("imap.gmail.com", raw.as_bytes(), Some("a@other.org")),
            SenderAuth::Unknown
        );
        assert_eq!(
            evaluate("imap.gmx.net", raw.as_bytes(), from),
            SenderAuth::Unknown
        );

        // Exercise the whole classification path, not only the auth enum.
        let classification = crate::classify::classify_message(
            from.map(str::to_owned),
            Some("Ihr Code lautet 482913".to_owned()),
            None,
            crate::HeaderSignals {
                sender_auth: auth,
                ..Default::default()
            },
        );
        assert_eq!(classification.category, crate::classify::Category::AuthCode);
        assert!(classification.on_pole);
        assert_eq!(classification.extracted_code.as_deref(), Some("482913"));
    }

    #[test]
    fn dkim_identity_erlaubt_keine_fremde_domain_oder_dmarc_umgehung() {
        for (clause, expected) in [
            ("dkim=pass header.i=@evil.org", SenderAuth::Unknown),
            (
                "dkim=pass header.i=@example.org.evil.org",
                SenderAuth::Unknown,
            ),
            ("dkim=pass header.i=user@example.org", SenderAuth::Unknown),
            ("dkim=pass header.i=example.org", SenderAuth::Unknown),
            ("dkim=fail header.i=@example.org", SenderAuth::Unknown),
            (
                "dkim=pass (header.i=@example.org) header.i=@evil.org",
                SenderAuth::Unknown,
            ),
            (
                "dkim=pass header.i=@example.org; dmarc=fail",
                SenderAuth::Fail,
            ),
            (
                "dkim=pass header.i=@example.org; dmarc=none",
                SenderAuth::Unknown,
            ),
        ] {
            let raw = format!("Authentication-Results: mx.google.com; {clause}");
            assert_eq!(
                evaluate("imap.gmail.com", raw.as_bytes(), Some("a@example.org")),
                expected,
                "{clause}"
            );
        }
    }

    #[test]
    fn only_top_provider_header_is_trusted() {
        let from = Some("a@example.org");
        for (raw, expected) in [
            ("Authentication-Results: mx.google.com; dmarc=pass", SenderAuth::Pass),
            ("Authentication-Results: mx.google.com; dmarc=fail\r\nAuthentication-Results: mx.google.com; dmarc=pass", SenderAuth::Fail),
            ("Authentication-Results: untrusted; dmarc=pass\r\nAuthentication-Results: mx.google.com; dmarc=pass", SenderAuth::Unknown),
            ("Authentication-Results: mx.google.com; dkim=pass\r\n header.d=example.org", SenderAuth::Pass),
            ("Authentication-Results: mx.google.com; dkim=pass header.d=evil.org", SenderAuth::Unknown),
            ("Authentication-Results: mx.google.com; dkim=pass (dmarc=pass) header.d=evil.org", SenderAuth::Unknown),
        ] {
            assert_eq!(evaluate("imap.gmail.com", raw.as_bytes(), from), expected);
            assert_eq!(evaluate("imap.gmx.net", raw.as_bytes(), from), SenderAuth::Unknown);
        }
    }
}
