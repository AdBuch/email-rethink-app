//! Nur mit Feature `test-ca`: Zugänge für Integrationstests gegen einen lokalen
//! Testserver mit eigener Test-CA. App-Builds enthalten dieses Modul nicht.

use crate::{
    imap, IdleOutcome, ImapAccount, InboxSnapshot, KnownBodyStructures, MailBody, MailError,
};
use std::time::Duration;

/// Angemeldete IMAP-Sitzung über TLS.
pub type ImapSession = imap::ImapSession;

#[derive(Debug, Clone)]
pub struct TestOptions {
    /// PEM der Test-CA; `None` verwendet ausschliesslich die produktiven Vertrauensanker.
    pub ca_pem: Option<Vec<u8>>,
    pub timeout: Duration,
    pub mailbox: String,
}

impl TestOptions {
    fn into_options(self) -> imap::Options {
        imap::Options {
            timeout: self.timeout,
            mailbox: self.mailbox,
            extra_roots_pem: self.ca_pem,
        }
    }
}

pub async fn fetch_inbox_with(
    account: &ImapAccount,
    password: &str,
    limit: u32,
    options: TestOptions,
) -> Result<InboxSnapshot, MailError> {
    imap::fetch_inbox(account, password, limit, None, &options.into_options()).await
}

pub async fn fetch_body_with(
    account: &ImapAccount,
    password: &str,
    uid_validity: u32,
    uid: u32,
    options: TestOptions,
) -> Result<MailBody, MailError> {
    imap::fetch_body(
        account,
        password,
        uid_validity,
        uid,
        &options.into_options(),
    )
    .await
}

/// Angemeldete Rohsitzung, um Testdaten anzulegen (APPEND, CREATE, DELETE).
pub async fn open_session(
    account: &ImapAccount,
    password: &str,
    options: TestOptions,
) -> Result<ImapSession, MailError> {
    imap::connect(account, password, &options.into_options()).await
}

/// Runs the production IDLE implementation with a test CA and a readiness hook.
pub async fn wait_for_inbox_change_with(
    account: &ImapAccount,
    password: &str,
    max_wait_seconds: u32,
    options: TestOptions,
    on_ready: impl FnOnce(),
) -> Result<IdleOutcome, MailError> {
    imap::wait_for_inbox_change(
        account,
        password,
        max_wait_seconds,
        &options.into_options(),
        on_ready,
    )
    .await
}

pub async fn open_live_inbox_with(
    account: &ImapAccount,
    password: &str,
    limit: u32,
    options: TestOptions,
) -> Result<std::sync::Arc<crate::LiveInboxSession>, MailError> {
    crate::LiveInboxSession::open(account, password, limit, None, options.into_options()).await
}

pub async fn wait_live_with(
    session: &crate::LiveInboxSession,
    seconds: u32,
    ready: impl FnOnce(),
) -> Result<IdleOutcome, MailError> {
    session.wait_with_hook(seconds, ready).await
}

pub async fn open_live_inbox_cached_with(
    account: &ImapAccount,
    password: &str,
    limit: u32,
    known: &KnownBodyStructures,
    options: TestOptions,
) -> Result<std::sync::Arc<crate::LiveInboxSession>, MailError> {
    crate::LiveInboxSession::open(
        account,
        password,
        limit,
        Some(known),
        options.into_options(),
    )
    .await
}
