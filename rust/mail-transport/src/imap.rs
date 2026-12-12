//! IMAP-Ablauf: verbinden, anmelden, Kopfdaten und Inhalte per UID lesen.

use crate::{
    mime, tls, BodyStructureState, HeaderSignals, IdleOutcome, ImapAccount, InboxSnapshot,
    KnownBodyStructures, MailBody, MailError, MailHeader, MAX_BODY_BYTES, MAX_HEADERS,
    MAX_IDLE_WAIT_SECONDS,
};
use async_imap::{
    error::Error as ImapError,
    imap_proto::{BodyStructure, MailboxDatum, Response, Status},
    types::{Capability, Fetch, Flag, UnsolicitedResponse},
    Session,
};
use futures_util::{StreamExt, TryStreamExt};
use std::{future::Future, time::Duration};
use tokio::{
    net::TcpStream,
    time::{timeout_at, Instant},
};
use tokio_rustls::{client::TlsStream, rustls::pki_types::ServerName};

pub(crate) type ImapSession = Session<TlsStream<TcpStream>>;

const MAX_FALLBACK_RECONNECTS: usize = 3;
const STRUCTURE_BUDGET: Duration = Duration::from_secs(15);
const BODYSTRUCTURE_QUERY: &str = "(UID BODYSTRUCTURE)";
const HEADER_QUERY: &str = "(UID FLAGS INTERNALDATE ENVELOPE BODY.PEEK[HEADER.FIELDS (LIST-UNSUBSCRIBE LIST-ID PRECEDENCE AUTO-SUBMITTED AUTHENTICATION-RESULTS)])";

/// Interne Stellschrauben. Die Apps verwenden immer [`Options::production`].
#[derive(Debug, Clone)]
pub(crate) struct Options {
    pub timeout: Duration,
    pub mailbox: String,
    #[cfg(feature = "test-ca")]
    pub extra_roots_pem: Option<Vec<u8>>,
}

impl Options {
    pub(crate) fn production() -> Self {
        Options {
            timeout: Duration::from_secs(45),
            mailbox: "INBOX".to_owned(),
            #[cfg(feature = "test-ca")]
            extra_roots_pem: None,
        }
    }
}

pub(crate) fn validate(account: &ImapAccount, password: &str) -> Result<(), MailError> {
    let host = account.host.as_str();
    if host.is_empty()
        || host.len() > 253
        || host
            .chars()
            .any(|c| c.is_whitespace() || c.is_control() || c == '/' || c == '@')
        || account.username.trim().is_empty()
        || account.username.chars().any(|c| c.is_control())
        || password.is_empty()
        || password.chars().any(|c| c == '\r' || c == '\n')
        || account.port == 0
    {
        return Err(MailError::InvalidInput);
    }
    // Implizites TLS ist auf jedem Port erlaubt; die Sicherheit kommt aus dem
    // TLS-Handshake. Port 143 ist der Klartext-/STARTTLS-Port und wird abgelehnt,
    // bevor irgendetwas gesendet wird.
    if account.port == 143 {
        return Err(MailError::PlaintextPortRejected);
    }
    Ok(())
}

pub(crate) async fn with_timeout<T>(
    limit: Duration,
    work: impl Future<Output = Result<T, MailError>>,
) -> Result<T, MailError> {
    tokio::time::timeout(limit, work)
        .await
        .unwrap_or(Err(MailError::Timeout))
}

fn map_imap(error: ImapError) -> MailError {
    match error {
        ImapError::Io(_) | ImapError::ConnectionLost => MailError::Network,
        _ => MailError::Protocol,
    }
}

/// TCP → TLS (mit Prüfung) → Begrüssung → LOGIN. Vor dem erfolgreichen
/// TLS-Handshake wird kein einziges IMAP-Byte gesendet.
pub(crate) async fn connect(
    account: &ImapAccount,
    password: &str,
    options: &Options,
) -> Result<ImapSession, MailError> {
    let connector = tls::connector(options)?;
    let server_name =
        ServerName::try_from(account.host.clone()).map_err(|_| MailError::InvalidInput)?;
    let tcp = TcpStream::connect((account.host.as_str(), account.port))
        .await
        .map_err(|_| MailError::Network)?;
    let stream = connector
        .connect(server_name, tcp)
        .await
        .map_err(|error| tls::classify(&error))?;

    let mut client = async_imap::Client::new(stream);
    match client.read_response().await {
        Ok(Some(_greeting)) => {}
        Ok(None) | Err(_) => return Err(MailError::Network),
    }
    client
        .login(&account.username, password)
        .await
        .map_err(|(error, _client)| match error {
            ImapError::No(_) | ImapError::Bad(_) => MailError::AuthenticationFailed,
            other => map_imap(other),
        })
}

pub(crate) async fn fetch_inbox(
    account: &ImapAccount,
    password: &str,
    limit: u32,
    known: Option<&KnownBodyStructures>,
    options: &Options,
) -> Result<InboxSnapshot, MailError> {
    validate(account, password)?;
    if limit == 0 || limit > MAX_HEADERS {
        return Err(MailError::InvalidInput);
    }
    let deadline = Instant::now() + options.timeout;
    let (session, snapshot) = read_snapshot(account, password, limit, known, options).await?;
    if let Some(mut session) = session {
        // Never discard already loaded headers because LOGOUT stalled.
        let _ = timeout_at(deadline, session.logout()).await;
    }
    Ok(snapshot)
}

/// The connection belongs to this future; no detached task survives cancellation.
pub(crate) async fn wait_for_inbox_change(
    account: &ImapAccount,
    password: &str,
    max_wait_seconds: u32,
    options: &Options,
    on_ready: impl FnOnce(),
) -> Result<IdleOutcome, MailError> {
    validate(account, password)?;
    if max_wait_seconds == 0 {
        return Err(MailError::InvalidInput);
    }

    let session = with_timeout(options.timeout, connect(account, password, options)).await?;
    idle_on_session(session, options, max_wait_seconds, false, on_ready).await
}

/// IDLE reuses the authenticated session and selected mailbox of a snapshot.
pub(crate) async fn idle_on_session(
    mut session: ImapSession,
    options: &Options,
    max_wait_seconds: u32,
    selected: bool,
    on_ready: impl FnOnce(),
) -> Result<IdleOutcome, MailError> {
    if max_wait_seconds == 0 {
        return Err(MailError::InvalidInput);
    }
    let supports_idle = with_timeout(options.timeout, async {
        let capabilities = session.capabilities().await.map_err(map_imap)?;
        Ok(capabilities.iter().any(|capability| {
            matches!(capability,
            Capability::Atom(name) if name.eq_ignore_ascii_case("IDLE"))
        }))
    })
    .await?;
    let close_timeout = options.timeout.min(Duration::from_secs(3));
    if !supports_idle {
        let _ = tokio::time::timeout(close_timeout, session.logout()).await;
        return Ok(IdleOutcome::Unsupported);
    }

    let unsolicited = session.unsolicited_responses.clone();
    if !selected {
        // EXAMINE opens the inbox read-only even when waiting for changes.
        with_timeout(options.timeout, async {
            session
                .examine(&options.mailbox)
                .await
                .map_err(map_imap)
                .map(|_| ())
        })
        .await?;
        while unsolicited.try_recv().is_ok() {}
    }
    // On a reused session, retain changes received during/after the snapshot.
    let mut idle = session.idle();
    with_timeout(options.timeout, async {
        idle.init().await.map_err(map_imap)
    })
    .await?;
    on_ready();

    // Updates received between IDLE and the continuation are queued by init().
    let mut changed = false;
    while let Ok(response) = unsolicited.try_recv() {
        changed |= match response {
            UnsolicitedResponse::Exists(_) | UnsolicitedResponse::Expunge(_) => true,
            UnsolicitedResponse::Other(data) => is_inbox_change(data.parsed()),
            _ => false,
        };
    }
    let outcome = if changed {
        IdleOutcome::Changed
    } else {
        let wait = Duration::from_secs(max_wait_seconds.min(MAX_IDLE_WAIT_SECONDS).into());
        // Hard wall-clock timeout: keepalives cannot extend the IDLE session indefinitely.
        match tokio::time::timeout(wait, async {
            while let Some(response) = idle.next().await {
                let response = response.map_err(|_| MailError::Network)?;
                match response.parsed() {
                    response if is_inbox_change(response) => return Ok(IdleOutcome::Changed),
                    Response::Data {
                        status: Status::Bye,
                        ..
                    } => return Err(MailError::Network),
                    Response::Done { .. } => return Err(MailError::Protocol),
                    _ => {}
                }
            }
            Err(MailError::Network)
        })
        .await
        {
            Ok(result) => result?,
            Err(_) => IdleOutcome::TimedOut,
        }
    };
    // A normal completion sends DONE and LOGOUT. If either fails, dropping the
    // owning handle/session still releases the socket and preserves the change.
    let _ = tokio::time::timeout(close_timeout, async {
        if let Ok(mut session) = idle.done().await {
            let _ = session.logout().await;
        }
    })
    .await;
    Ok(outcome)
}

fn is_inbox_change(response: &Response<'_>) -> bool {
    matches!(
        response,
        Response::MailboxData(MailboxDatum::Exists(_)) | Response::Expunge(_) | Response::Fetch(..)
    )
}

pub(crate) async fn fetch_body(
    account: &ImapAccount,
    password: &str,
    uid_validity: u32,
    uid: u32,
    options: &Options,
) -> Result<MailBody, MailError> {
    validate(account, password)?;
    if uid == 0 {
        return Err(MailError::InvalidInput);
    }
    with_timeout(options.timeout, async {
        let mut session = connect(account, password, options).await?;
        let result = read_body(&mut session, &options.mailbox, uid_validity, uid).await;
        let _ = session.logout().await;
        result
    })
    .await
}

/// First obtain the mandatory header snapshot. Optional enrichment is separately
/// bounded and may only return a clean selected session or no session at all.
pub(crate) async fn read_snapshot(
    account: &ImapAccount,
    password: &str,
    limit: u32,
    known: Option<&KnownBodyStructures>,
    options: &Options,
) -> Result<(Option<ImapSession>, InboxSnapshot), MailError> {
    let deadline = Instant::now() + options.timeout;
    let (session, mut snapshot) = timeout_at(
        deadline,
        read_headers_snapshot(account, password, limit, options),
    )
    .await
    .unwrap_or(Err(MailError::Timeout))?;
    if let Some(known) = known.filter(|known| known.uid_validity == snapshot.uid_validity) {
        let cached: std::collections::HashMap<_, _> = known
            .entries
            .iter()
            .filter(|entry| entry.state != BodyStructureState::Pending)
            .map(|entry| (entry.uid, entry))
            .collect();
        for header in &mut snapshot.headers {
            if header.body_structure_state == BodyStructureState::Pending {
                if let Some(entry) = cached.get(&header.uid) {
                    header.body_structure_state = entry.state;
                    if entry.state == BodyStructureState::Loaded {
                        header.signals.attachment_names = entry.attachment_names.clone();
                    }
                }
            }
        }
    }
    let structure_deadline = deadline.min(Instant::now() + STRUCTURE_BUDGET);
    let session = enrich_structures(
        session,
        &mut snapshot,
        account,
        password,
        options,
        structure_deadline,
    )
    .await;
    // Suppress even unattempted UIDs after budget exhaustion. Otherwise every
    // sync would retry the same hostile batch indefinitely. UIDVALIDITY resets
    // the cache; ordinary headers (including flags and auth) still refresh.
    for header in &mut snapshot.headers {
        if header.body_structure_state == BodyStructureState::Pending {
            header.body_structure_state = BodyStructureState::Unavailable;
        }
    }
    Ok((session, snapshot))
}

async fn read_headers_snapshot(
    account: &ImapAccount,
    password: &str,
    limit: u32,
    options: &Options,
) -> Result<(ImapSession, InboxSnapshot), MailError> {
    let mut session = connect(account, password, options).await?;
    let folders = {
        let names = session.list(Some(""), Some("*")).await.map_err(map_imap)?;
        names
            .map_ok(|name| name.name().to_owned())
            .try_collect::<Vec<_>>()
            .await
            .map_err(map_imap)?
    };
    let mailbox = session.examine(&options.mailbox).await.map_err(map_imap)?;
    let uid_validity = mailbox.uid_validity.ok_or(MailError::Protocol)?;
    while session.unsolicited_responses.try_recv().is_ok() {}
    let mut headers = Vec::new();
    if mailbox.exists > 0 {
        if let Some((lowest, highest)) =
            newest_uid_range(&mut session, mailbox.exists, limit).await?
        {
            let stream = session
                .uid_fetch(format!("{lowest}:{highest}"), HEADER_QUERY)
                .await
                .map_err(map_imap)?;
            let fetched = stream.try_collect::<Vec<_>>().await.map_err(map_imap)?;
            headers = read_headers(&fetched, &account.host)
                .into_iter()
                .map(|(header, _)| header)
                .collect();
            headers.sort_by_key(|header| std::cmp::Reverse(header.uid));
            headers.truncate(limit as usize);
        }
    }
    Ok((
        session,
        InboxSnapshot {
            uid_validity,
            folders,
            headers,
        },
    ))
}

async fn enrich_structures(
    mut session: ImapSession,
    snapshot: &mut InboxSnapshot,
    account: &ImapAccount,
    password: &str,
    options: &Options,
    deadline: Instant,
) -> Option<ImapSession> {
    let mut pending: Vec<usize> = snapshot
        .headers
        .iter()
        .enumerate()
        .filter(|(_, header)| header.body_structure_state == BodyStructureState::Pending)
        .map(|(index, _)| index)
        .collect();
    if pending.is_empty() {
        return Some(session);
    }
    let uids = pending
        .iter()
        .map(|&index| snapshot.headers[index].uid.to_string())
        .collect::<Vec<_>>()
        .join(",");
    if let Ok(Ok(structures)) = timeout_at(deadline, fetch_structures(&mut session, &uids)).await {
        for index in pending {
            apply_attachment_names(&mut snapshot.headers[index], &structures);
        }
        return Some(session);
    }
    // Prioritise likely attachment-dependent mail, without trusting subject
    // hints as authentication or elevating the classification itself.
    pending.sort_by_key(|&index| !attachment_hint(&snapshot.headers[index]));
    let mut clean = None;
    drop(session);
    let mut reconnects = 0;
    for index in pending {
        if Instant::now() >= deadline {
            break;
        }
        if clean.is_none() {
            if reconnects >= MAX_FALLBACK_RECONNECTS {
                break;
            }
            reconnects += 1;
            clean = timeout_at(
                deadline,
                reconnect_selected(account, password, options, snapshot.uid_validity),
            )
            .await
            .ok()
            .and_then(Result::ok);
            // A failed login or changed UIDVALIDITY is not a reason to hammer the server.
            clean.as_ref()?;
        }
        let header = &mut snapshot.headers[index];
        let active = clean.as_mut().unwrap();
        match timeout_at(deadline, fetch_structures(active, &header.uid.to_string())).await {
            Ok(Ok(structures)) => apply_attachment_names(header, &structures),
            _ => {
                header.body_structure_state = BodyStructureState::Unavailable;
                // Never reuse a parser after error or cancellation.
                clean = None;
            }
        }
    }
    // A final failure can leave no socket for IDLE. Restore one only within
    // the same connection and time budget, even if all headers are complete.
    if clean.is_none() && reconnects < MAX_FALLBACK_RECONNECTS && Instant::now() < deadline {
        clean = timeout_at(
            deadline,
            reconnect_selected(account, password, options, snapshot.uid_validity),
        )
        .await
        .ok()
        .and_then(Result::ok);
    }
    clean
}

fn attachment_hint(header: &MailHeader) -> bool {
    let subject = header.subject.as_deref().unwrap_or_default().to_lowercase();
    [
        "rechnung", "invoice", "beleg", "ticket", "buchung", "booking", "boarding", "vertrag",
        "contract",
    ]
    .iter()
    .any(|hint| subject.contains(hint))
}

async fn reconnect_selected(
    account: &ImapAccount,
    password: &str,
    options: &Options,
    expected_uid_validity: u32,
) -> Result<ImapSession, MailError> {
    let mut session = connect(account, password, options).await?;
    let mailbox = session.examine(&options.mailbox).await.map_err(map_imap)?;
    if mailbox.uid_validity != Some(expected_uid_validity) {
        // Never associate old headers with new UIDs after a mailbox reset.
        return Err(MailError::UidValidityChanged);
    }
    Ok(session)
}

async fn fetch_structures(session: &mut ImapSession, uids: &str) -> Result<Vec<Fetch>, MailError> {
    let stream = session
        .uid_fetch(uids, BODYSTRUCTURE_QUERY)
        .await
        .map_err(map_imap)?;
    stream.try_collect::<Vec<_>>().await.map_err(map_imap)
}

fn apply_attachment_names(header: &mut MailHeader, structures: &[Fetch]) {
    header.body_structure_state = BodyStructureState::Unavailable;
    if let Some(structure) = structures
        .iter()
        .find(|fetch| fetch.uid == Some(header.uid))
        .and_then(Fetch::bodystructure)
    {
        // Do not expose a partial result if decoding an attachment panics.
        if let Ok(mut names) = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            let mut names = Vec::new();
            collect_attachment_names(structure, &mut names, 0);
            names
        })) {
            names.sort_unstable();
            names.dedup();
            header.signals.attachment_names = names;
            header.body_structure_state = BodyStructureState::Loaded;
        }
    }
}

/// Ermittelt den UID-Bereich der neuesten `limit` Nachrichten.
///
/// Sequenznummern dienen nur als Suchschlüssel („die letzten n“); gespeichert
/// und abgerufen wird ausschliesslich über UIDs.
async fn newest_uid_range(
    session: &mut ImapSession,
    exists: u32,
    limit: u32,
) -> Result<Option<(u32, u32)>, MailError> {
    let first = exists.saturating_sub(limit).saturating_add(1);
    let uids = match session.uid_search(format!("{first}:{exists}")).await {
        Ok(uids) => uids,
        // Server ohne Sequenzbereich als Suchschlüssel: alle UIDs holen.
        Err(ImapError::No(_)) | Err(ImapError::Bad(_)) => {
            session.uid_search("ALL").await.map_err(map_imap)?
        }
        Err(other) => return Err(map_imap(other)),
    };
    let mut sorted: Vec<u32> = uids.into_iter().collect();
    sorted.sort_unstable();
    let newest = &sorted[sorted.len().saturating_sub(limit as usize)..];
    Ok(match (newest.first(), newest.last()) {
        (Some(lowest), Some(highest)) => Some((*lowest, *highest)),
        _ => None,
    })
}

/// A failed message still has a stable identity, but must not inherit any
/// classification signals (including attachment names fetched later).
fn read_headers(fetched: &[Fetch], host: &str) -> Vec<(MailHeader, bool)> {
    fetched
        .iter()
        .filter_map(|fetch| {
            let uid = fetch.uid?;
            match std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                header_from_fetch(fetch, host)
            })) {
                Ok(Some(header)) => Some((header, true)),
                Ok(None) => None,
                Err(_) => Some((
                    MailHeader {
                        uid,
                        sender_name: None,
                        sender_address: None,
                        subject: Some("Nachricht nicht lesbar".to_owned()),
                        internal_date_epoch_seconds: fetch
                            .internal_date()
                            .map(|date| date.timestamp())
                            .unwrap_or(0),
                        message_id: None,
                        seen: fetch.flags().any(|flag| matches!(flag, Flag::Seen)),
                        signals: HeaderSignals {
                            header_unreadable: true,
                            ..Default::default()
                        },
                        body_structure_state: BodyStructureState::Unavailable,
                    },
                    false,
                )),
            }
        })
        .collect()
}

#[cfg(test)]
thread_local! {
    static PANIC_HEADER_UID: std::cell::Cell<Option<u32>> = const { std::cell::Cell::new(None) };
}

fn header_from_fetch(fetch: &Fetch, host: &str) -> Option<MailHeader> {
    let uid = fetch.uid?;
    let envelope = fetch.envelope();
    let author = envelope
        .and_then(|envelope| envelope.from.as_ref())
        .and_then(|addresses| addresses.first());
    let sender_address = author.and_then(|address| {
        let mailbox = address.mailbox.as_deref()?;
        let mailbox = String::from_utf8_lossy(mailbox);
        Some(match address.host.as_deref() {
            Some(host) => format!("{mailbox}@{}", String::from_utf8_lossy(host)),
            None => mailbox.into_owned(),
        })
    });
    let signals = header_signals(fetch, host, sender_address.as_deref());
    #[cfg(test)]
    PANIC_HEADER_UID.with(|bad_uid| {
        assert_ne!(bad_uid.get(), Some(uid), "Test-Panik im Nachrichtenparser");
    });
    Some(MailHeader {
        uid,
        sender_name: author
            .and_then(|address| address.name.as_deref())
            .map(mime::decode_header_text)
            .filter(|name| !name.is_empty()),
        sender_address,
        subject: envelope
            .and_then(|envelope| envelope.subject.as_deref())
            .map(mime::decode_header_text),
        internal_date_epoch_seconds: fetch
            .internal_date()
            .map(|date| date.timestamp())
            .unwrap_or(0),
        message_id: envelope
            .and_then(|envelope| envelope.message_id.as_deref())
            .map(|id| String::from_utf8_lossy(id).into_owned()),
        seen: fetch.flags().any(|flag| matches!(flag, Flag::Seen)),
        signals,
        body_structure_state: BodyStructureState::Pending,
    })
}

fn header_signals(fetch: &Fetch, host: &str, sender: Option<&str>) -> HeaderSignals {
    let message = fetch
        .header()
        .and_then(|raw| mail_parser::MessageParser::default().parse(raw));
    let field = |name: &str| {
        message.as_ref().and_then(|message| {
            message.headers().get(name).map(|header| {
                String::from_utf8_lossy(header.raw_value())
                    .split_whitespace()
                    .collect::<Vec<_>>()
                    .join(" ")
            })
        })
    };
    let mut attachment_names = Vec::new();
    if let Some(structure) = fetch.bodystructure() {
        collect_attachment_names(structure, &mut attachment_names, 0);
    }
    attachment_names.sort_unstable();
    attachment_names.dedup();
    HeaderSignals {
        list_unsubscribe: field("list-unsubscribe"),
        list_id: field("list-id"),
        precedence: field("precedence"),
        auto_submitted: field("auto-submitted"),
        attachment_names,
        sender_auth: crate::sender_auth::evaluate(host, fetch.header().unwrap_or_default(), sender),
        header_unreadable: false,
    }
}

fn collect_attachment_names(structure: &BodyStructure<'_>, names: &mut Vec<String>, depth: usize) {
    if depth >= 32 {
        return;
    }
    let common = match structure {
        BodyStructure::Basic { common, .. }
        | BodyStructure::Text { common, .. }
        | BodyStructure::Message { common, .. }
        | BodyStructure::Multipart { common, .. } => common,
    };
    let filename = common
        .disposition
        .as_ref()
        .and_then(|disposition| disposition.params.as_ref())
        .and_then(|params| {
            params
                .iter()
                .find(|(key, _)| key.eq_ignore_ascii_case("filename"))
        })
        .or_else(|| {
            common.ty.params.as_ref().and_then(|params| {
                params
                    .iter()
                    .find(|(key, _)| key.eq_ignore_ascii_case("name"))
            })
        });
    if let Some((_, value)) = filename {
        let decoded = mime::decode_header_text(value.as_bytes());
        if !decoded.trim().is_empty() {
            names.push(decoded);
        }
    }
    if let BodyStructure::Multipart { bodies, .. } = structure {
        for body in bodies {
            collect_attachment_names(body, names, depth + 1);
        }
    }
}

async fn read_body(
    session: &mut ImapSession,
    mailbox_name: &str,
    expected_uid_validity: u32,
    uid: u32,
) -> Result<MailBody, MailError> {
    let mailbox = session.examine(mailbox_name).await.map_err(map_imap)?;
    if mailbox.uid_validity != Some(expected_uid_validity) {
        return Err(MailError::UidValidityChanged);
    }

    let sizes = collect_uid_fetch(session, uid, "(UID RFC822.SIZE)").await?;
    let size = sizes
        .iter()
        .find(|fetch| fetch.uid == Some(uid))
        .ok_or(MailError::MessageNotFound)?
        .size;
    validated_body_size(size)?;
    let query = "(UID BODY.PEEK[])";
    let messages = collect_uid_fetch(session, uid, query).await?;
    let message = messages
        .iter()
        .find(|fetch| fetch.uid == Some(uid))
        .ok_or(MailError::MessageNotFound)?;
    let raw = message.body().ok_or(MailError::Protocol)?;
    if raw.len() > MAX_BODY_BYTES as usize {
        return Err(MailError::MessageTooLarge);
    }
    Ok(mime::extract_body(raw))
}

fn validated_body_size(size: Option<u32>) -> Result<u32, MailError> {
    let size = size.ok_or(MailError::Protocol)?;
    if size > MAX_BODY_BYTES {
        return Err(MailError::MessageTooLarge);
    }
    Ok(size)
}

async fn collect_uid_fetch(
    session: &mut ImapSession,
    uid: u32,
    query: &str,
) -> Result<Vec<Fetch>, MailError> {
    let stream = session
        .uid_fetch(uid.to_string(), query)
        .await
        .map_err(map_imap)?;
    stream.try_collect::<Vec<_>>().await.map_err(map_imap)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn account(host: &str, port: u16, username: &str) -> ImapAccount {
        ImapAccount {
            host: host.to_owned(),
            port,
            username: username.to_owned(),
        }
    }

    #[tokio::test]
    async fn panic_isoliert_eine_nachricht_im_snapshot() {
        use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader};

        // Real async-imap FETCH objects, produced by a local in-memory IMAP peer.
        let (client, server) = tokio::io::duplex(8192);
        let peer = tokio::spawn(async move {
            let (read, mut write) = tokio::io::split(server);
            let mut read = BufReader::new(read);
            write.write_all(b"* OK Testserver\r\n").await.unwrap();
            let mut command = String::new();
            read.read_line(&mut command).await.unwrap();
            let tag = command.split_whitespace().next().unwrap();
            write
                .write_all(format!("{tag} OK LOGIN\r\n").as_bytes())
                .await
                .unwrap();
            command.clear();
            read.read_line(&mut command).await.unwrap();
            let tag = command.split_whitespace().next().unwrap();
            let raw = "List-ID: <list.example.org>\r\nAuthentication-Results: mx.google.com; dmarc=pass\r\n\r\n";
            for (sequence, uid) in (11..=13).enumerate() {
                let fetch = format!(
                    "* {} FETCH (UID {uid} FLAGS (\\Seen) INTERNALDATE \"12-Dec-2026 10:00:00 +0000\" ENVELOPE (NIL \"Betreff {uid}\" ((\"Sender\" NIL \"a\" \"example.org\")) NIL NIL NIL NIL NIL NIL \"<{uid}@example.org>\") RFC822.HEADER {{{}}}\r\n{raw})\r\n",
                    sequence + 1, raw.len()
                );
                write.write_all(fetch.as_bytes()).await.unwrap();
            }
            write
                .write_all(format!("{tag} OK FETCH\r\n").as_bytes())
                .await
                .unwrap();
        });
        let mut client = async_imap::Client::new(client);
        client.read_response().await.unwrap().unwrap();
        let mut session = client.login("test", "test").await.unwrap();
        let fetched: Vec<_> = session
            .uid_fetch("11:13", HEADER_QUERY)
            .await
            .unwrap()
            .try_collect()
            .await
            .unwrap();
        peer.await.unwrap();

        PANIC_HEADER_UID.with(|bad_uid| bad_uid.set(Some(12)));
        let headers = read_headers(&fetched, "imap.gmail.com");
        PANIC_HEADER_UID.with(|bad_uid| bad_uid.set(None));

        assert_eq!(headers.len(), 3);
        for (index, (header, readable)) in headers.iter().enumerate() {
            let uid = 11 + index as u32;
            assert_eq!(header.uid, uid);
            assert!(header.seen);
            assert!(header.internal_date_epoch_seconds > 0);
            if uid == 12 {
                assert!(!*readable);
                assert_eq!(header.subject.as_deref(), Some("Nachricht nicht lesbar"));
                assert_eq!(header.sender_name, None);
                assert_eq!(header.sender_address, None);
                assert_eq!(header.message_id, None);
                assert_eq!(
                    header.signals,
                    HeaderSignals {
                        header_unreadable: true,
                        ..Default::default()
                    }
                );
            } else {
                assert!(*readable);
                assert_eq!(header.subject, Some(format!("Betreff {uid}")));
                assert_eq!(header.sender_name.as_deref(), Some("Sender"));
                assert_eq!(header.sender_address.as_deref(), Some("a@example.org"));
                assert_eq!(header.message_id, Some(format!("<{uid}@example.org>")));
                assert_eq!(
                    header.signals.list_id.as_deref(),
                    Some("<list.example.org>")
                );
                assert_eq!(header.signals.sender_auth, crate::SenderAuth::Pass);
            }
        }
    }

    #[test]
    fn missing_rfc822_size_is_a_protocol_error() {
        assert_eq!(validated_body_size(None), Err(MailError::Protocol));
        assert_eq!(
            validated_body_size(Some(MAX_BODY_BYTES + 1)),
            Err(MailError::MessageTooLarge)
        );
        assert_eq!(validated_body_size(Some(42)), Ok(42));
    }

    #[test]
    fn deeply_nested_bodystructure_is_rejected_by_parser() {
        let leaf = r#"("TEXT" "PLAIN" NIL NIL NIL "7BIT" 4 1)"#;
        let raw = format!(
            "* 1 FETCH (UID 1 BODYSTRUCTURE {}{}{})\r\n",
            "(".repeat(2000),
            leaf,
            " \"MIXED\")".repeat(2000)
        );
        assert!(Response::parse(raw.as_bytes()).is_err());
    }

    #[test]
    fn implicit_tls_is_allowed_on_any_port_except_the_plaintext_port() {
        assert_eq!(
            validate(&account("imap.example.org", 993, "a"), "pw"),
            Ok(())
        );
        assert_eq!(validate(&account("localhost", 3993, "a"), "pw"), Ok(()));
        assert_eq!(
            validate(&account("imap.example.org", 143, "a"), "pw"),
            Err(MailError::PlaintextPortRejected)
        );
        assert_eq!(
            validate(&account("imap.example.org", 0, "a"), "pw"),
            Err(MailError::InvalidInput)
        );
    }

    #[test]
    fn malformed_input_is_rejected_before_any_network_use() {
        assert_eq!(
            validate(&account("", 993, "a"), "pw"),
            Err(MailError::InvalidInput)
        );
        assert_eq!(
            validate(&account("imap example.org", 993, "a"), "pw"),
            Err(MailError::InvalidInput)
        );
        assert_eq!(
            validate(&account("imap.example.org", 993, " "), "pw"),
            Err(MailError::InvalidInput)
        );
        assert_eq!(
            validate(&account("imap.example.org", 993, "a"), ""),
            Err(MailError::InvalidInput)
        );
        assert_eq!(
            validate(&account("imap.example.org", 993, "a"), "pw\r\nA1 LOGOUT"),
            Err(MailError::InvalidInput)
        );
    }

    #[tokio::test]
    async fn plaintext_port_fails_without_connecting() {
        let result = fetch_inbox(
            &account("imap.example.invalid", 143, "a"),
            "pw",
            10,
            None,
            &Options::production(),
        )
        .await;
        assert_eq!(result, Err(MailError::PlaintextPortRejected));
    }

    #[tokio::test]
    async fn limit_is_bounded() {
        let acc = account("imap.example.invalid", 993, "a");
        let options = Options::production();
        assert_eq!(
            fetch_inbox(&acc, "pw", 0, None, &options).await,
            Err(MailError::InvalidInput)
        );
        assert_eq!(
            fetch_inbox(&acc, "pw", MAX_HEADERS + 1, None, &options).await,
            Err(MailError::InvalidInput)
        );
    }
}
