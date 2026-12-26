use std::sync::Arc;
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::Duration;

use russh::client::Session;
use russh::keys::PublicKeyOrCertificate;
use tokio::io::duplex;

use super::fixtures_tests::AcceptNone;
use super::{client_config, compressed, map_connect_error, resolve_user, russh_error};
use crate::transport::{Host, TransportError, unreachable_from_io};

#[test]
fn plus_password_user_passes_through_verbatim() {
    let host = Host {
        name: "devbox".into(),
        user: Some("agent+password".into()),
        ..Default::default()
    };
    assert_eq!(resolve_user(&host).unwrap(), "agent+password");
}

#[test]
fn io_kinds_map_to_unreachable() {
    use crate::transport::UnreachableKind;
    use std::io::ErrorKind as K;
    for (io_kind, want) in [
        (K::NotFound, UnreachableKind::Dns),
        (K::ConnectionRefused, UnreachableKind::Refused),
        (K::TimedOut, UnreachableKind::Timeout),
        (K::ConnectionReset, UnreachableKind::Reset),
        (K::NetworkUnreachable, UnreachableKind::NetworkUnreachable),
        (K::PermissionDenied, UnreachableKind::Other),
    ] {
        match unreachable_from_io(std::io::Error::new(io_kind, "x")) {
            TransportError::Unreachable { kind, .. } => assert_eq!(kind, want),
            other => panic!("expected Unreachable, got {other:?}"),
        }
    }
    // The russh IO wrapper unwraps to the same classification.
    match map_connect_error(TransportError::from(russh::Error::IO(std::io::Error::new(
        K::ConnectionRefused,
        "x",
    )))) {
        TransportError::Unreachable { kind, .. } => {
            assert_eq!(kind, UnreachableKind::Refused)
        }
        other => panic!("expected Unreachable, got {other:?}"),
    }
}

#[test]
fn connect_errors_keep_non_io_and_foreign_backend_sources() {
    let error = map_connect_error(russh::Error::RequestDenied.into());
    assert!(matches!(
        russh_error(&error),
        Some(russh::Error::RequestDenied)
    ));

    let error = map_connect_error(TransportError::Backend(Box::new(std::io::Error::other(
        "another backend",
    ))));
    let TransportError::Backend(source) = error else {
        panic!("expected a backend error, got {error:?}");
    };
    assert!(source.is::<std::io::Error>());
}

#[test]
fn host_certificate_algorithms_are_not_offered() {
    assert!(client_config().preferred.host_key_certificates.is_empty());
}

#[test]
fn ssh_rsa_is_not_offered() {
    use russh::keys::Algorithm;
    let config = client_config();
    assert!(
        !config
            .preferred
            .key
            .iter()
            .any(|a| matches!(a, Algorithm::Rsa { hash: None })),
        "ssh-rsa (RSA-SHA1) must not be offered: {:?}",
        config.preferred.key
    );
    // RSA pins keep working via the SHA-2 variants (also catches
    // upstream drift if russh ever changes DEFAULT).
    assert!(
        config
            .preferred
            .key
            .iter()
            .any(|a| matches!(a, Algorithm::Rsa { hash: Some(_) })),
        "rsa-sha2-* must remain offered: {:?}",
        config.preferred.key
    );
}

#[test]
fn client_config_disables_the_ungated_builtin_keepalive() {
    let config = client_config();
    assert_eq!(config.keepalive_interval, None);
}

#[test]
fn client_config_rekeys_by_data_only() {
    let limits = client_config().limits;
    assert_eq!(limits.rekey_time_limit, Duration::MAX);
    assert_eq!(
        (limits.rekey_write_limit, limits.rekey_read_limit),
        (1 << 30, 1 << 30)
    );
}

/// Key exchanges, and how many of them negotiated compression.
struct CountKex(Arc<AtomicU64>, Arc<AtomicU64>);

impl russh::client::Handler for CountKex {
    type Error = russh::Error;

    async fn check_server_key(
        &mut self,
        _key: &PublicKeyOrCertificate,
    ) -> Result<bool, Self::Error> {
        Ok(true)
    }

    async fn kex_done(
        &mut self,
        _shared_secret: Option<&[u8]>,
        names: &russh::Names,
        _session: &mut Session,
    ) -> Result<(), Self::Error> {
        self.0.fetch_add(1, Ordering::SeqCst);
        self.1
            .fetch_add(u64::from(compressed(names)), Ordering::SeqCst);
        Ok(())
    }
}

/// Key exchanges (all, compressed) on an authenticated, otherwise idle
/// connection over `idle`. russh times rekeys with `std::time::Instant`,
/// so this runs in real time; paused tokio time would not reach the check.
async fn key_exchanges_while_idle(config: russh::client::Config, idle: Duration) -> (u64, u64) {
    use ssh_key::private::{Ed25519Keypair, KeypairData};
    let key = ssh_key::PrivateKey::new(
        KeypairData::Ed25519(Ed25519Keypair::from_seed(&[7; 32])),
        "",
    )
    .unwrap();
    let mut server = russh::server::Config::default();
    server.keys = vec![key];
    let server = Arc::new(server);
    let (client_io, server_io) = duplex(1 << 16);
    let _server = tntmux_testkit::spawn(async move {
        let session = russh::server::run_stream(server, server_io, AcceptNone)
            .await
            .unwrap();
        let _ = session.await;
    });
    let kex = Arc::new(AtomicU64::new(0));
    let compressed = Arc::new(AtomicU64::new(0));
    let mut handle = russh::client::connect_stream(
        Arc::new(config),
        client_io,
        CountKex(kex.clone(), compressed.clone()),
    )
    .await
    .unwrap();
    assert!(handle.authenticate_none("tim").await.unwrap().success());
    // russh's server switches its zlib@openssh.com on only at the
    // client's first packet after login; if that packet is a rekey, its
    // replies stay uncompressed, so the session desyncs. OpenSSH switches
    // at login (a local 10.2 sshd at `RekeyLimit default 2` held through
    // client- and server-initiated rekeys), and real sessions send
    // channel requests first, so this test does too.
    handle.send_ping().await.unwrap();
    tokio::time::sleep(idle).await;
    // The session loop (and its rekey timer) is still alive and answers.
    assert!(!handle.is_closed());
    handle.send_ping().await.unwrap();
    let counts = (
        kex.load(Ordering::SeqCst),
        compressed.load(Ordering::SeqCst),
    );
    drop(handle);
    counts
}

#[test]
fn client_config_offers_compression_first() {
    let names = client_config().preferred.compression;
    assert_eq!(
        names.iter().map(|name| name.as_ref()).collect::<Vec<_>>(),
        ["zlib@openssh.com", "zlib", "none"]
    );
}

struct RecordNames(Arc<std::sync::Mutex<Vec<bool>>>);

impl russh::client::Handler for RecordNames {
    type Error = russh::Error;

    async fn check_server_key(
        &mut self,
        _key: &PublicKeyOrCertificate,
    ) -> Result<bool, Self::Error> {
        Ok(true)
    }

    async fn kex_done(
        &mut self,
        _shared_secret: Option<&[u8]>,
        names: &russh::Names,
        _session: &mut Session,
    ) -> Result<(), Self::Error> {
        self.0.lock().unwrap().push(compressed(names));
        Ok(())
    }
}

/// Whether `client_config()` negotiates compression with a server
/// offering `server`, after authenticating and exchanging a ping.
async fn negotiates_compression(server: &'static [russh::compression::Name]) -> Vec<bool> {
    use ssh_key::private::{Ed25519Keypair, KeypairData};
    let key = ssh_key::PrivateKey::new(
        KeypairData::Ed25519(Ed25519Keypair::from_seed(&[9; 32])),
        "",
    )
    .unwrap();
    let mut server_config = russh::server::Config::default();
    server_config.keys = vec![key];
    server_config.preferred = russh::Preferred {
        compression: std::borrow::Cow::Borrowed(server),
        ..russh::Preferred::DEFAULT
    };
    let server = Arc::new(server_config);
    let (client_io, server_io) = duplex(1 << 16);
    let _server = tntmux_testkit::spawn(async move {
        let session = russh::server::run_stream(server, server_io, AcceptNone)
            .await
            .unwrap();
        let _ = session.await;
    });
    let seen = Arc::new(std::sync::Mutex::new(Vec::new()));
    let mut handle = russh::client::connect_stream(
        Arc::new(client_config()),
        client_io,
        RecordNames(seen.clone()),
    )
    .await
    .unwrap();
    // zlib@openssh.com switches on after authentication: the session
    // must keep working across that switch.
    assert!(handle.authenticate_none("tim").await.unwrap().success());
    handle.send_ping().await.unwrap();
    assert!(!handle.is_closed());
    drop(handle);
    seen.lock().unwrap().clone()
}

#[tokio::test]
async fn compression_is_used_when_the_server_offers_it_and_skipped_otherwise() {
    use russh::compression::{NONE, ZLIB, ZLIB_LEGACY};
    assert_eq!(
        negotiates_compression(&[NONE, ZLIB, ZLIB_LEGACY]).await,
        [true]
    );
    assert_eq!(negotiates_compression(&[ZLIB]).await, [true]);
    assert_eq!(negotiates_compression(&[NONE]).await, [false]);
}

#[tokio::test]
async fn only_the_time_limit_rekeys_an_idle_connection() {
    // The same config with a short time limit rekeys while idle, so the
    // time limit alone drives timed rekeys; the time limit in
    // `client_config()` never fires.
    let mut timed = client_config();
    // The limit counts from the first key exchange: it leaves login and the
    // ping after it well clear of the first timed rekey.
    timed.limits = russh::Limits::new(1 << 30, 1 << 30, Duration::from_millis(200));
    let idle = Duration::from_millis(1_400);
    let (rekeyed, compressed) = key_exchanges_while_idle(timed, idle).await;
    assert!(rekeyed >= 3, "a 200 ms limit rekeyed {rekeyed} times");
    assert_eq!(compressed, rekeyed, "every rekey keeps compression");
    assert_eq!(
        key_exchanges_while_idle(client_config(), idle).await,
        (1, 1)
    );
}
