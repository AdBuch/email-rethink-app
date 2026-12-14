use mail_transport::{
    classify::{classification_rules_version, classify_message},
    HeaderSignals, SenderAuth,
};

// Update the version and create a new versioned fixture whenever rules change.
const GOLDEN: &str = include_str!("fixtures/classification-v5.tsv");

#[test]
fn klassifizierung_golden_korpus() {
    let version: u32 = GOLDEN
        .lines()
        .next()
        .unwrap()
        .strip_prefix("# rules_version=")
        .unwrap()
        .parse()
        .unwrap();
    assert_eq!(
        classification_rules_version(),
        version,
        "Regelversion und Golden-Fixture müssen gemeinsam angepasst werden"
    );
    fn optional(value: &str) -> Option<String> {
        (!value.is_empty() && value != "-").then(|| value.replace("\\n", "\n"))
    }
    for line in GOLDEN
        .lines()
        .filter(|line| !line.starts_with('#') && !line.is_empty())
    {
        let row: Vec<_> = line.split('\t').collect();
        assert_eq!(row.len(), 14, "Ungültige Fixture: {}", row[0]);
        let result = classify_message(
            optional(row[1]),
            optional(row[2]),
            optional(row[3]),
            HeaderSignals {
                list_unsubscribe: optional(row[4]),
                list_id: optional(row[5]),
                precedence: optional(row[6]),
                auto_submitted: optional(row[7]),
                attachment_names: row[8]
                    .split('|')
                    .filter(|name| !name.is_empty())
                    .map(str::to_owned)
                    .collect(),
                sender_auth: match row[12] {
                    "Pass" => SenderAuth::Pass,
                    "Fail" => SenderAuth::Fail,
                    "Unknown" => SenderAuth::Unknown,
                    _ => panic!("Ungültige Absenderprüfung"),
                },
                header_unreadable: row[13].parse().unwrap(),
            },
        );
        assert_eq!(
            (
                result.category.label(),
                result.on_pole,
                result.extracted_code.as_deref()
            ),
            (
                row[9],
                row[10].parse::<bool>().unwrap(),
                optional(row[11]).as_deref()
            ),
            "Golden-Regression: {} (Regelversion {version})",
            row[0]
        );
    }
}
